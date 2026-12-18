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

import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeScanner;
import com.sun.tools.javac.util.List;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleVal}: a local variable declared as {@code val} or {@code var}
 * takes the type of its initializer, and {@code val} makes it final.
 * <p>
 * Lombok does this for a source level of 10 or later by declaring the variable as javac's own {@code var}, so that
 * javac infers its type, and below that by attributing the initializer itself. Every javac from 10 on infers the type
 * of a local declared without one whatever the source level, so the emulation declares it that way whenever the
 * running javac can, and puts the {@code val} the source holds back before the LST is mapped, with the type javac
 * inferred. Javac 8 cannot infer it, so there a {@code val} is left as written.
 */
final class HandleVal {
    private static final boolean JAVAC_INFERS_LOCAL_TYPES = javacInfersLocalTypes();
    private static final @Nullable Field DECLARED_USING_VAR = declaredUsingVar();

    private HandleVal() {
    }

    static void handle(JCCompilationUnit cu, LombokContext ctx) {
        if (!JAVAC_INFERS_LOCAL_TYPES) {
            return;
        }
        new TreeScanner() {
            final Deque<JCTree> ancestors = new ArrayDeque<>(Collections.singleton(cu));
            /** How many method, initializer or lambda bodies the scan is in, since the nearest class. */
            int bodies;
            @Nullable JCForLoop oldStyleFor;
            @Nullable JCEnhancedForLoop enhancedFor;

            @Override
            public void visitClassDef(JCClassDecl tree) {
                int outer = bodies;
                bodies = 0;
                ancestors.addLast(tree);
                try {
                    super.visitClassDef(tree);
                } finally {
                    ancestors.removeLast();
                    bodies = outer;
                }
            }

            @Override
            public void visitMethodDef(JCMethodDecl tree) {
                ancestors.addLast(tree);
                try {
                    scan(tree.mods);
                    scan(tree.restype);
                    scan(tree.typarams);
                    scan(tree.params);
                    scan(tree.thrown);
                    scan(tree.defaultValue);
                    inBody(tree.body);
                } finally {
                    ancestors.removeLast();
                }
            }

            @Override
            public void visitBlock(JCBlock tree) {
                if (ancestors.peekLast() instanceof JCClassDecl && bodies == 0) {
                    // an initializer
                    inBody(tree.stats);
                } else {
                    super.visitBlock(tree);
                }
            }

            @Override
            public void visitLambda(JCLambda tree) {
                // a lambda's parameters are no locals Lombok types, only what its body declares
                inBody(tree.body);
            }

            @Override
            public void visitCatch(JCCatch tree) {
                scan(tree.body);
            }

            @Override
            public void visitForLoop(JCForLoop tree) {
                JCForLoop outer = oldStyleFor;
                oldStyleFor = tree;
                try {
                    scan(tree.init);
                } finally {
                    oldStyleFor = outer;
                }
                scan(tree.cond);
                scan(tree.step);
                scan(tree.body);
            }

            @Override
            public void visitForeachLoop(JCEnhancedForLoop tree) {
                JCEnhancedForLoop outer = enhancedFor;
                enhancedFor = tree;
                try {
                    scan(tree.var);
                } finally {
                    enhancedFor = outer;
                }
                scan(tree.expr);
                scan(tree.body);
            }

            @Override
            public void visitVarDef(JCVariableDecl tree) {
                if (bodies > 0) {
                    JCForLoop forLoop = oldStyleFor;
                    JCEnhancedForLoop foreach = enhancedFor;
                    oldStyleFor = null;
                    enhancedFor = null;
                    try {
                        local(tree, forLoop, foreach != null && foreach.var == tree);
                        super.visitVarDef(tree);
                    } finally {
                        oldStyleFor = forLoop;
                        enhancedFor = foreach;
                    }
                } else {
                    super.visitVarDef(tree);
                }
            }

            private void inBody(@Nullable Object body) {
                bodies++;
                try {
                    if (body instanceof JCTree) {
                        scan((JCTree) body);
                    } else if (body instanceof List) {
                        //noinspection unchecked
                        scan((List<JCTree>) body);
                    }
                } finally {
                    bodies--;
                }
            }

            private void local(JCVariableDecl local, @Nullable JCForLoop forLoop, boolean enhancedForVariable) {
                JCExpression type = local.vartype;
                if (type == null) {
                    return;
                }
                String name = type.toString();
                if (!(name.endsWith("val") || name.endsWith("var"))) {
                    return;
                }
                ctx.setScope(new ArrayList<>(ancestors));
                boolean isVal = ctx.typeMatches("lombok.val", type);
                boolean isVar = !isVal && (ctx.typeMatches("lombok.var", type) ||
                                           ctx.typeMatches("lombok.experimental.var", type));
                if (!isVal && !isVar) {
                    return;
                }
                if (forLoop != null && (isVal || forLoop.init.size() > 1)) {
                    ctx.addError(local, isVal ? "'val' is not allowed in old-style for loops" :
                            "'var' is not allowed in old-style for loops if there is more than 1 initializer");
                    return;
                }
                if (local.init == null && !enhancedForVariable) {
                    ctx.addError(local, "'" + name + "' on a local variable requires an initializer expression");
                    return;
                }
                if (local.init instanceof JCNewArray && ((JCNewArray) local.init).elemtype == null) {
                    ctx.addError(local, "'" + name + "' is not compatible with array initializer expressions. " +
                                        "Use the full form (new int[] { ... } instead of just { ... })");
                    return;
                }
                declareAsVar(local, type, isVal, ctx);
            }
        }.scan(cu);
    }

    private static void declareAsVar(JCVariableDecl local, JCExpression type, boolean isVal, LombokContext ctx) {
        long flags = local.mods.flags;
        List<JCAnnotation> annotations = local.mods.annotations;
        if (isVal) {
            local.mods.flags |= Flags.FINAL;
        }
        // Lombok marks the variable with its val or var as an annotation
        JCAnnotation marker = ctx.maker(type).Annotation(ctx.copy(type, type), List.nil());
        local.mods.annotations = annotations.append(marker);
        local.vartype = null;
        setDeclaredUsingVar(local, true);
        SourceTrees.restoreLater(ctx, () -> {
            local.vartype = type;
            local.mods.annotations = annotations;
            setDeclaredUsingVar(local, false);
            // the LST maps the val as the source writes it, with the type javac inferred for the variable
            Type inferred = local.sym != null ? local.sym.type : local.type;
            if (type.type == null && inferred != null) {
                type.type = inferred;
                if (type instanceof JCIdent) {
                    ((JCIdent) type).sym = inferred.tsym;
                } else if (type instanceof JCFieldAccess) {
                    ((JCFieldAccess) type).sym = inferred.tsym;
                }
            }
        });
        // the modifiers javac's symbol holds are Lombok's, but the LST maps those the source writes
        if (flags != local.mods.flags) {
            SourceTrees.restoreLater(ctx, () -> local.mods.flags = flags);
        }
    }

    private static boolean javacInfersLocalTypes() {
        try {
            JCVariableDecl.class.getMethod("isImplicitlyTyped");
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static @Nullable Field declaredUsingVar() {
        try {
            Field field = JCVariableDecl.class.getDeclaredField("declaredUsingVar");
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static void setDeclaredUsingVar(JCVariableDecl local, boolean value) {
        if (DECLARED_USING_VAR != null) {
            try {
                DECLARED_USING_VAR.setBoolean(local, value);
            } catch (IllegalAccessException ignored) {
                // javac infers the type all the same; only some of its messages read this
            }
        }
    }
}
