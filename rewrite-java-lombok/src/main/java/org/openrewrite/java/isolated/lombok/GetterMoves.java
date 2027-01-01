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
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;

/**
 * What Lombok's {@code HandleGetter} takes from a field of the user's own and gives the getter it generates: the
 * field's {@code @Delegate}, and for {@code @Getter(lazy = true)} the field's type and initializer. Javac sees the
 * trees as Lombok leaves them, so that the symbols and the errors are Lombok's, and rewrite's parser gets the field's
 * own trees back before it maps the compilation unit (see {@link SourceTrees}), with the types javac attributed them
 * with in the getter. The field's symbol keeps what Lombok gives it, such as the {@code AtomicReference} type.
 */
final class GetterMoves {
    private static final String ATOMIC_REFERENCE = "java.util.concurrent.atomic.AtomicReference";

    private GetterMoves() {
    }

    /**
     * Whether Lombok generates a lazy getter for the field: it must be private, final, not transient and initialized.
     * Otherwise Lombok reports an error and generates no getter.
     */
    static boolean lazyQualifies(LombokContext ctx, JCVariableDecl field, JCTree source) {
        long flags = field.mods.flags;
        if ((flags & Flags.PRIVATE) == 0 || (flags & Flags.FINAL) == 0) {
            ctx.addError(source, "'lazy' requires the field to be private and final.");
            return false;
        }
        if ((flags & Flags.TRANSIENT) != 0) {
            ctx.addError(source, "'lazy' is not supported on transient fields.");
            return false;
        }
        if (field.init == null) {
            ctx.addError(source, "'lazy' requires field initialization.");
            return false;
        }
        return true;
    }

    /**
     * Lombok's {@code HandleGetter.findDelegatesAndRemoveFromField}: moves the field's {@code @Delegate} to the
     * getter, which {@link HandleDelegate} then delegates from.
     */
    static void moveDelegates(LombokContext ctx, JCVariableDecl field, JCMethodDecl getter) {
        ListBuffer<JCAnnotation> delegates = new ListBuffer<>();
        ListBuffer<JCAnnotation> others = new ListBuffer<>();
        for (JCAnnotation annotation : field.mods.annotations) {
            if (ctx.typeMatches("lombok.experimental.Delegate", annotation.annotationType) ||
                ctx.typeMatches("lombok.Delegate", annotation.annotationType)) {
                delegates.append(annotation);
            } else {
                others.append(annotation);
            }
        }
        if (delegates.isEmpty()) {
            return;
        }
        List<JCAnnotation> original = field.mods.annotations;
        JCModifiers mods = field.mods;
        mods.annotations = others.toList();
        getter.mods.annotations = getter.mods.annotations.appendList(delegates.toList());
        SourceTrees.restoreLater(ctx, () -> mods.annotations = original);
    }

    /**
     * Where a {@code @Delegate} of a field is now: on the getter {@link #moveDelegates} moved it to, or where it was.
     */
    static AnnotationNode delegateTarget(AnnotationNode node) {
        if (!(node.getTarget() instanceof JCVariableDecl) || !node.isField() ||
            ((JCVariableDecl) node.getTarget()).mods.annotations.contains(node.getAnnotation())) {
            return node;
        }
        for (JCTree def : node.getType().defs) {
            if (def instanceof JCMethodDecl && ((JCMethodDecl) def).mods.annotations.contains(node.getAnnotation())) {
                return new AnnotationNode(node.getAnnotation(), node.getFqn(), def, node.getAncestors());
            }
        }
        return node;
    }

    /**
     * Lombok's {@code HandleGetter.createLazyGetterBody}, as far as declarations and errors go: the field becomes
     * {@code private final AtomicReference<Object> x = new AtomicReference<Object>()}, and the getter attributes the
     * field's initializer as {@code final T actualValue = <initializer>;} against the field's declared type. The rest
     * of Lombok's body declares nothing and reports no error, so the getter's body otherwise stays a stub.
     *
     * @param getter the getter, already marked as generated, so that the field's trees moved into it keep the
     *               positions they have in the source
     */
    static void makeLazy(LombokContext ctx, JCVariableDecl field, JCMethodDecl getter, JCTree source) {
        JCExpression type = field.vartype;
        JCExpression init = field.init;
        TreeMaker m = ctx.maker(source);

        JCVariableDecl actualValue = m.VarDef(m.Modifiers(Flags.FINAL), ctx.toName("actualValue"), null, null);
        ctx.generated(actualValue, source);
        actualValue.vartype = type;
        actualValue.init = init;
        JCBlock body = getter.body;
        body.stats = body.stats.prepend(actualValue);

        JCExpression atomicReference = ctx.generated(m.TypeApply(ctx.typeRef(source, ATOMIC_REFERENCE),
                List.of(ctx.javaLangType(source, "Object"))), source);
        field.vartype = atomicReference;
        field.init = ctx.generated(m.NewClass(null, List.<JCExpression>nil(), ctx.copy(source, atomicReference),
                List.<JCExpression>nil(), null), source);
        SourceTrees.restoreLater(ctx, () -> {
            field.vartype = type;
            field.init = init;
        });

        // Lombok adds @SuppressWarnings({"all", "unchecked"}) before it injects the getter
        ListBuffer<JCExpression> suppressions = new ListBuffer<>();
        if (ctx.getConfig().getBoolean("lombok.addSuppressWarnings", true)) {
            suppressions.append(m.Literal("all"));
        }
        suppressions.append(m.Literal("unchecked"));
        ctx.addAnnotation(getter.mods, source, "java.lang.SuppressWarnings",
                ctx.generated(m.NewArray(null, List.<JCExpression>nil(), suppressions.toList()), source));
    }
}
