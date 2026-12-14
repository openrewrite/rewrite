/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.java.isolated.lombok;

import com.sun.source.tree.ImportTree;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeScanner;
import com.sun.tools.javac.util.Context;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * Runs the handlers over one compilation unit, in the order Lombok would: by priority, and in source order within a
 * priority.
 */
final class LombokTransformer {
    private final Context context;
    private final List<LombokHandler> handlers;
    private final Map<String, List<Map.Entry<String, LombokHandler>>> handlersBySimpleName = new HashMap<>();
    private final List<LombokHandler> typeVisitors = new ArrayList<>();

    LombokTransformer(Context context, List<LombokHandler> handlers) {
        this.context = context;
        this.handlers = handlers;
        for (LombokHandler handler : handlers) {
            for (String fqn : handler.annotations()) {
                handlersBySimpleName.computeIfAbsent(fqn.substring(fqn.lastIndexOf('.') + 1), k -> new ArrayList<>())
                        .add(new AbstractMap.SimpleImmutableEntry<>(fqn, handler));
            }
            if (handler.visitsTypes()) {
                typeVisitors.add(handler);
            }
        }
    }

    void transform(JCCompilationUnit cu) {
        LombokDiagnostics.instance(context).reset(cu.sourcefile);
        LombokConfig config = null;
        if (!mentionsLombok(cu)) {
            config = LombokContext.configFor(cu);
            if (!configAppliesWithoutAnnotations(config)) {
                return;
            }
        }
        LombokContext ctx = config == null ? new LombokContext(context, cu) : new LombokContext(context, cu, config);
        LombokDiagnostics diagnostics = LombokDiagnostics.instance(context);
        diagnostics.holdErrors(cu);
        try {
            transform(cu, ctx);
        } finally {
            diagnostics.reportPending();
        }
    }

    private void transform(JCCompilationUnit cu, LombokContext ctx) {
        List<Work> work = new ArrayList<>();
        new TreeScanner() {
            final Deque<JCTree> ancestors = new ArrayDeque<>(Collections.singleton(cu));
            int order;

            @Override
            public void visitClassDef(JCClassDecl tree) {
                List<JCTree> path = new ArrayList<>(ancestors);
                for (LombokHandler visitor : typeVisitors) {
                    work.add(new Work(visitor, order++, null, tree, path));
                }
                annotations(tree.mods, tree, path);
                descend(tree, () -> super.visitClassDef(tree));
            }

            @Override
            public void visitMethodDef(JCMethodDecl tree) {
                annotations(tree.mods, tree, new ArrayList<>(ancestors));
                descend(tree, () -> super.visitMethodDef(tree));
            }

            @Override
            public void visitVarDef(JCVariableDecl tree) {
                annotations(tree.mods, tree, new ArrayList<>(ancestors));
                descend(tree, () -> super.visitVarDef(tree));
            }

            @Override
            public void visitModifiers(JCModifiers tree) {
                // the annotations were looked at with what they annotate
            }

            private void descend(JCTree tree, Runnable visit) {
                ancestors.addLast(tree);
                try {
                    visit.run();
                } finally {
                    ancestors.removeLast();
                }
            }

            private void annotations(@Nullable JCModifiers mods, JCTree target, List<JCTree> path) {
                if (mods == null) {
                    return;
                }
                List<JCTree> scope = new ArrayList<>(path);
                scope.add(target);
                ctx.setScope(scope);
                for (JCAnnotation annotation : mods.annotations) {
                    String typeName = annotation.annotationType.toString();
                    List<Map.Entry<String, LombokHandler>> candidates =
                            handlersBySimpleName.get(typeName.substring(typeName.lastIndexOf('.') + 1));
                    if (candidates == null) {
                        continue;
                    }
                    for (Map.Entry<String, LombokHandler> candidate : candidates) {
                        if (ctx.typeMatches(candidate.getKey(), annotation.annotationType)) {
                            work.add(new Work(candidate.getValue(), order++,
                                    new AnnotationNode(annotation, candidate.getKey(), target, path), null, path));
                            break;
                        }
                    }
                }
            }
        }.scan(cu);

        work.sort(Comparator.comparingInt((Work w) -> w.handler.priority()).thenComparingInt(w -> w.order));
        for (Work w : work) {
            List<JCTree> scope = new ArrayList<>(w.ancestors);
            scope.add(w.node != null ? w.node.getTarget() : w.type);
            ctx.setScope(scope);
            try {
                if (w.node != null) {
                    w.handler.handle(w.node, ctx);
                } else if (w.type != null) {
                    w.handler.visitType(w.type, w.ancestors, ctx);
                }
            } catch (Throwable t) {
                // What one handler can't do leaves the rest of the file to the others, as a Lombok handler's error
                // does, and javac reports what is then missing where the source uses it.
                LombokEmulation.reportFailure(cu, w.handler, t);
            }
        }
        try {
            HandleVal.handle(cu, ctx);
        } catch (Throwable t) {
            LombokEmulation.reportFailure(cu, "HandleVal", t);
        }
    }

    private static boolean mentionsLombok(JCCompilationUnit cu) {
        for (JCTree def : cu.defs) {
            if (def instanceof ImportTree && ((ImportTree) def).getQualifiedIdentifier().toString().startsWith("lombok.")) {
                return true;
            }
        }
        boolean[] found = new boolean[1];
        new TreeScanner() {
            @Override
            public void visitAnnotation(JCAnnotation tree) {
                if (tree.annotationType.toString().startsWith("lombok.")) {
                    found[0] = true;
                }
            }

            @Override
            public void visitVarDef(JCVariableDecl tree) {
                // a local declared as lombok.val without an import
                if (tree.vartype != null && tree.vartype.toString().startsWith("lombok.")) {
                    found[0] = true;
                }
                super.visitVarDef(tree);
            }

            @Override
            public void scan(@Nullable JCTree tree) {
                if (!found[0]) {
                    super.scan(tree);
                }
            }
        }.scan(cu);
        return found[0];
    }

    /**
     * Whether {@code lombok.config} asks for something of every type, whether or not it is annotated, such as
     * {@code lombok.fieldDefaults.defaultPrivate}.
     */
    private static boolean configAppliesWithoutAnnotations(LombokConfig config) {
        return config.getBoolean("lombok.fieldDefaults.defaultPrivate", false) ||
               config.getBoolean("lombok.fieldDefaults.defaultFinal", false);
    }

    private static final class Work {
        final LombokHandler handler;
        final int order;
        final @Nullable AnnotationNode node;
        final @Nullable JCClassDecl type;
        final List<JCTree> ancestors;

        Work(LombokHandler handler, int order, @Nullable AnnotationNode node, @Nullable JCClassDecl type,
             List<JCTree> ancestors) {
            this.handler = handler;
            this.order = order;
            this.node = node;
            this.type = type;
            this.ancestors = ancestors;
        }
    }
}
