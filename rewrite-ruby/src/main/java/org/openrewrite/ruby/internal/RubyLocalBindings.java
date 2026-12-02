/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.ruby.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.marker.LocalScope;
import org.openrewrite.ruby.marker.LocalVariableBinding;
import org.openrewrite.ruby.tree.Rb;
import org.ruby_lang.prism.Nodes;

import java.nio.charset.Charset;
import java.util.*;
import java.util.function.Supplier;

import static org.openrewrite.Tree.randomId;

/** Keeps compiler local identity independent of Ruby's dynamic receiver types. */
public final class RubyLocalBindings {
    private final Charset charset;
    private final Deque<Frame> frames = new ArrayDeque<>();
    private final Set<String> expected = new HashSet<>();
    private final Set<String> attributed = new HashSet<>();

    public RubyLocalBindings(Charset charset) {
        this.charset = charset;
    }

    public void expect(Nodes.@Nullable Node node) {
        if (node == null) {
            return;
        }
        if (node instanceof Nodes.DefNode && ((Nodes.DefNode) node).isLazy()) {
            node = ((Nodes.DefNode) node).getNonLazy();
        }
        Site site = site(node);
        if (site != null) {
            expected.add(key(node, site));
        }
        if (node instanceof Nodes.CallNode) {
            expected.add(callKey((Nodes.CallNode) node));
        }
        for (Nodes.Node child : node.childNodes()) {
            expect(child);
        }
    }

    public void observeCall(Nodes.CallNode node) {
        attributed.add(callKey(node));
    }

    private String callKey(Nodes.CallNode node) {
        return "CallNode:" + node.startOffset + ':' + node.length + ':' + name(node.name);
    }

    public void enter(byte[][] locals, LocalScope.Kind kind, int startOffset, Nodes.@Nullable Node parameters) {
        Frame parent = kind == LocalScope.Kind.Block || kind == LocalScope.Kind.Lambda ? frames.peek() : null;
        Frame frame = new Frame(kind, startOffset, parent);
        for (byte[] local : locals) {
            frame.locals.put(name(local), randomId());
        }
        if (parameters instanceof Nodes.NumberedParametersNode) {
            for (int i = 1; i <= ((Nodes.NumberedParametersNode) parameters).maximum; i++) {
                String name = "_" + i;
                frame.implicit.add(name);
                frame.locals.computeIfAbsent(name, n -> randomId());
            }
        } else if (parameters instanceof Nodes.ItParametersNode) {
            frame.implicit.add("it");
            frame.locals.computeIfAbsent("it", n -> randomId());
        }
        frames.push(frame);
    }

    public <T extends J> T leave(T tree) {
        Frame frame = frames.pop();
        return tree.withMarkers(tree.getMarkers().add(new LocalScope(randomId(), frame.id,
                frame.parent == null ? null : frame.parent.id, frame.kind, frame.startOffset, frame.unresolved.size())));
    }

    /** A heredoc body can be parsed after its opener's lexical frame has already closed. */
    public Context capture() {
        return new Context(new ArrayList<>(frames));
    }

    public <T> T inContext(Context context, Supplier<T> parse) {
        List<Frame> previous = new ArrayList<>(frames);
        frames.clear();
        frames.addAll(context.frames);
        try {
            return parse.get();
        } finally {
            frames.clear();
            frames.addAll(previous);
        }
    }

    public static final class Context {
        private final List<Frame> frames;

        private Context(List<Frame> frames) {
            this.frames = frames;
        }
    }

    public void abort() {
        frames.pop();
    }

    public Rb.CompilationUnit finish(Rb.CompilationUnit cu) {
        Set<String> missing = new HashSet<>(expected);
        missing.removeAll(attributed);
        return cu.withMarkers(cu.getMarkers().computeByType(
                new LocalScope(randomId(), randomId(), null, LocalScope.Kind.Program, 0, 0),
                (old, ignored) -> old.withUnresolvedReferences(Math.max(old.getUnresolvedReferences(), missing.size()))));
    }

    public <T extends J> T bind(T tree, Nodes.Node node) {
        Site site = site(node);
        if (site == null || frames.isEmpty()) {
            return tree;
        }
        Frame owner = frames.peek();
        for (int i = 0; i < site.depth && owner != null; i++) {
            owner = owner.parent;
        }
        UUID binding = owner == null ? null : owner.locals.get(site.name);
        if (binding == null) {
            frames.peek().unresolved.add(key(node, site));
            return tree;
        }
        attributed.add(key(node, site));
        LocalVariableBinding.Role role = site.role;
        if (role == LocalVariableBinding.Role.Read && owner.implicit.contains(site.name)) {
            role = LocalVariableBinding.Role.ImplicitParameter;
        }
        return tree.withMarkers(tree.getMarkers().add(new LocalVariableBinding(
                randomId(), binding, owner.id, site.name, role, site.depth)));
    }

    private @Nullable Site site(Nodes.Node n) {
        if (n instanceof Nodes.LocalVariableReadNode) {
            Nodes.LocalVariableReadNode v = (Nodes.LocalVariableReadNode) n;
            return new Site(name(v.name), v.depth, LocalVariableBinding.Role.Read);
        }
        if (n instanceof Nodes.LocalVariableTargetNode) {
            Nodes.LocalVariableTargetNode v = (Nodes.LocalVariableTargetNode) n;
            return new Site(name(v.name), v.depth, LocalVariableBinding.Role.Write);
        }
        if (n instanceof Nodes.LocalVariableWriteNode) {
            Nodes.LocalVariableWriteNode v = (Nodes.LocalVariableWriteNode) n;
            return new Site(name(v.name), v.depth, LocalVariableBinding.Role.Write);
        }
        if (n instanceof Nodes.LocalVariableOperatorWriteNode) {
            Nodes.LocalVariableOperatorWriteNode v = (Nodes.LocalVariableOperatorWriteNode) n;
            return new Site(name(v.name), v.depth, LocalVariableBinding.Role.ReadWrite);
        }
        if (n instanceof Nodes.LocalVariableAndWriteNode) {
            Nodes.LocalVariableAndWriteNode v = (Nodes.LocalVariableAndWriteNode) n;
            return new Site(name(v.name), v.depth, LocalVariableBinding.Role.ReadWrite);
        }
        if (n instanceof Nodes.LocalVariableOrWriteNode) {
            Nodes.LocalVariableOrWriteNode v = (Nodes.LocalVariableOrWriteNode) n;
            return new Site(name(v.name), v.depth, LocalVariableBinding.Role.ReadWrite);
        }
        if (n instanceof Nodes.ItLocalVariableReadNode) {
            return new Site("it", 0, LocalVariableBinding.Role.Read);
        }
        if (n instanceof Nodes.RequiredParameterNode) {
            return parameter(((Nodes.RequiredParameterNode) n).name, false);
        }
        if (n instanceof Nodes.OptionalParameterNode) {
            return parameter(((Nodes.OptionalParameterNode) n).name, false);
        }
        if (n instanceof Nodes.RestParameterNode) {
            return parameter(((Nodes.RestParameterNode) n).name, false);
        }
        if (n instanceof Nodes.KeywordRestParameterNode) {
            return parameter(((Nodes.KeywordRestParameterNode) n).name, false);
        }
        if (n instanceof Nodes.BlockParameterNode) {
            return parameter(((Nodes.BlockParameterNode) n).name, false);
        }
        if (n instanceof Nodes.RequiredKeywordParameterNode) {
            return parameter(((Nodes.RequiredKeywordParameterNode) n).name, true);
        }
        if (n instanceof Nodes.OptionalKeywordParameterNode) {
            return parameter(((Nodes.OptionalKeywordParameterNode) n).name, true);
        }
        if (n instanceof Nodes.BlockLocalVariableNode) {
            return new Site(name(((Nodes.BlockLocalVariableNode) n).name), 0, LocalVariableBinding.Role.BlockLocal);
        }
        return null;
    }

    private @Nullable Site parameter(byte @Nullable [] bytes, boolean keyword) {
        return bytes == null ? null : new Site(name(bytes), 0,
                keyword ? LocalVariableBinding.Role.KeywordParameter : LocalVariableBinding.Role.Parameter);
    }

    private String name(byte[] bytes) {
        return new String(bytes, charset);
    }

    // Lazy method bodies can be materialized twice by Prism. Source spans and
    // node kind, name and depth identify the same occurrence in both materializations.
    // Named regexp capture targets can share the same source span.
    private static String key(Nodes.Node node, Site site) {
        return node.getClass().getSimpleName() + ':' + node.startOffset + ':' + node.length + ':' + site.name + ':' + site.depth;
    }

    private static final class Site {
        final String name;
        final int depth;
        final LocalVariableBinding.Role role;

        Site(String name, int depth, LocalVariableBinding.Role role) {
            this.name = name;
            this.depth = depth;
            this.role = role;
        }
    }

    private static final class Frame {
        final UUID id = randomId();
        final Map<String, UUID> locals = new HashMap<>();
        final Set<String> implicit = new HashSet<>();
        final LocalScope.Kind kind;
        final int startOffset;
        final @Nullable Frame parent;
        final Set<String> unresolved = new HashSet<>();

        Frame(LocalScope.Kind kind, int startOffset, @Nullable Frame parent) {
            this.kind = kind;
            this.startOffset = startOffset;
            this.parent = parent;
        }
    }
}
