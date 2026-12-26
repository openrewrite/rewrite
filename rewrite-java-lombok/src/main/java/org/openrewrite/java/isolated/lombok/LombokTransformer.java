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
    /**
     * Every handler, one instance of each.
     */
    private static final List<LombokHandler> HANDLERS = Arrays.asList(
            new HandleUtilityClass(),
            new HandleBuilder(),
            new HandleSuperBuilder(),
            new HandleData(),
            new HandleValue(),
            new HandleJacksonized(),
            new HandleConstructor(),
            new HandleGetter(),
            new HandleSetter(),
            new HandleWith(),
            new HandleWithBy(),
            new HandleToString(),
            new HandleEqualsAndHashCode(),
            new HandleFieldNameConstants(),
            new HandleLog(),
            new HandleStandardException(),
            new HandleDelegate()
    );

    private final Context context;
    private final Map<String, List<Map.Entry<String, LombokHandler>>> handlersBySimpleName = new HashMap<>();

    LombokTransformer(Context context) {
        this.context = context;
        for (LombokHandler handler : HANDLERS) {
            for (String fqn : handler.annotations()) {
                handlersBySimpleName.computeIfAbsent(fqn.substring(fqn.lastIndexOf('.') + 1), k -> new ArrayList<>())
                        .add(new AbstractMap.SimpleImmutableEntry<>(fqn, handler));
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
        Discovery discovery = new Discovery(ctx, work);
        discovery.scan(Collections.singletonList(cu), cu);
        ctx.takeInjected();
        work.sort(ORDER);
        // As Lombok traverses the file again for each priority, the annotations of what one priority's handlers
        // generate, such as an onMethod annotation copied to a getter, go to the handlers of a later priority.
        for (int i = 0; i < work.size(); ) {
            int priority = work.get(i).priority;
            for (; i < work.size() && work.get(i).priority == priority; i++) {
                run(cu, ctx, work.get(i));
            }
            List<JCTree[]> injected = ctx.takeInjected();
            if (!injected.isEmpty()) {
                int found = work.size();
                discovery.after = priority;
                for (JCTree[] typeAndMember : injected) {
                    List<JCTree> path = new ArrayList<>(ctx.ancestorsOf(typeAndMember[0]));
                    path.add(typeAndMember[0]);
                    discovery.scan(path, typeAndMember[1]);
                }
                if (work.size() > found) {
                    work.subList(i, work.size()).sort(ORDER);
                }
            }
        }
        try {
            HandleVal.handle(cu, ctx);
        } catch (Throwable t) {
            LombokEmulation.reportFailure(cu, "HandleVal", t);
        }
    }

    private static final Comparator<Work> ORDER = Comparator.comparingInt((Work w) -> w.priority).thenComparingInt(w -> w.order);

    private static void run(JCCompilationUnit cu, LombokContext ctx, Work w) {
        List<JCTree> scope = new ArrayList<>(w.ancestors);
        scope.add(w.target);
        ctx.setScope(scope);
        try {
            w.action.run();
        } catch (Throwable t) {
            // What one handler can't do leaves the rest of the file to the others, as a Lombok handler's error
            // does, and javac reports what is then missing where the source uses it.
            LombokEmulation.reportFailure(cu, w.handler, t);
        }
    }

    /**
     * Finds the Lombok annotations of a tree and what it declares, and adds the work of their handlers.
     */
    private final class Discovery extends TreeScanner {
        private final LombokContext ctx;
        private final List<Work> work;
        private final Deque<JCTree> ancestors = new ArrayDeque<>();
        private int order;
        /**
         * The priority whose handlers have run, so that only those of later priorities are added.
         */
        int after = Integer.MIN_VALUE;

        Discovery(LombokContext ctx, List<Work> work) {
            this.ctx = ctx;
            this.work = work;
        }

        void scan(List<JCTree> path, JCTree tree) {
            ancestors.clear();
            ancestors.addAll(path);
            scan(tree);
        }

        @Override
        public void visitClassDef(JCClassDecl tree) {
            List<JCTree> path = new ArrayList<>(ancestors);
            // Lombok's HandleFieldDefaults visits every type, since lombok.config can ask for field defaults of
            // types without @FieldDefaults
            add("HandleFieldDefaults", HandleFieldDefaults.PRIORITY, tree, path,
                    () -> HandleFieldDefaults.handle(tree, path, ctx));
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
        public void visitBlock(JCBlock tree) {
            if (ancestors.peekLast() instanceof JCClassDecl) {
                // an initializer, which encloses what it declares as a method does
                descend(tree, () -> super.visitBlock(tree));
            } else {
                super.visitBlock(tree);
            }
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
                        LombokHandler handler = candidate.getValue();
                        AnnotationNode node = new AnnotationNode(annotation, candidate.getKey(), target, path);
                        add(handler.getClass().getSimpleName(), handler.priority(), target, path,
                                () -> handler.handle(node, ctx));
                        break;
                    }
                }
            }
        }

        private void add(String handler, int priority, JCTree target, List<JCTree> path, Runnable action) {
            if (priority > after) {
                work.add(new Work(handler, priority, order++, target, path, action));
            }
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
        final String handler;
        final int priority;
        final int order;
        final JCTree target;
        final List<JCTree> ancestors;
        final Runnable action;

        Work(String handler, int priority, int order, JCTree target, List<JCTree> ancestors, Runnable action) {
            this.handler = handler;
            this.priority = priority;
            this.order = order;
            this.target = target;
            this.ancestors = ancestors;
            this.action = action;
        }
    }
}
