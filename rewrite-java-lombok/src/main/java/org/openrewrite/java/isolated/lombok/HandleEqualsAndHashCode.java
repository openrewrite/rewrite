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
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.List;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleEqualsAndHashCode}. What {@code @EqualsAndHashCode.Include}
 * and {@code @EqualsAndHashCode.Exclude} pick changes only the bodies, which rewrite doesn't keep.
 */
public class HandleEqualsAndHashCode extends LombokHandler {
    private static final String HASH_CODE_CACHE_NAME = "$hashCodeCache";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.EqualsAndHashCode");
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        if (!(node.getTarget() instanceof JCClassDecl)) {
            return;
        }
        JCAnnotation source = node.getAnnotation();
        if (!IncludeExcludeMarking.check(ctx, (JCClassDecl) node.getTarget(), source, "EqualsAndHashCode",
                ctx.booleanAttribute(source, "onlyExplicitlyIncluded", false))) {
            // Lombok's handler fails then
            return;
        }
        List<JCAnnotation> onParam = OnX.unbox(ctx, source, "onParam", "@EqualsAndHashCode(onParam");
        Boolean callSuper = ctx.isExplicit(source, "callSuper") ? ctx.booleanAttribute(source, "callSuper", false) : null;
        boolean cacheHashCode = "LAZY".equals(ctx.enumAttribute(source, "cacheStrategy"));
        generateMethods(ctx, (JCClassDecl) node.getTarget(), source, callSuper, cacheHashCode, onParam);
    }

    /**
     * Lombok's {@code HandleEqualsAndHashCode.generateEqualsAndHashCodeForType}, as {@code @Data} and {@code @Value}
     * ask for.
     */
    public static void generateEqualsAndHashCodeForType(LombokContext ctx, JCClassDecl type, JCAnnotation source) {
        if (ctx.hasAnnotation(type.mods, "lombok.EqualsAndHashCode")) {
            // the annotation makes it happen
            return;
        }
        IncludeExcludeMarking.check(ctx, type, null, "EqualsAndHashCode", false);
        generateMethods(ctx, type, source, null, false, List.<JCAnnotation>nil());
    }

    private static void generateMethods(LombokContext ctx, JCClassDecl type, JCAnnotation source,
                                        @Nullable Boolean callSuper, boolean cacheHashCode, List<JCAnnotation> onParam) {
        if (!LombokContext.isClass(type)) {
            ctx.addError(source, "@EqualsAndHashCode is only supported on a class.");
            return;
        }
        boolean isDirectDescendantOfObject = TypeHandlerSupport.isDirectDescendantOfObject(type);
        boolean isFinal = (type.mods.flags & Flags.FINAL) != 0;
        boolean needsCanEqual = !isFinal || !isDirectDescendantOfObject;
        MemberExists equalsExists = ctx.methodExists("equals", type, 1);
        MemberExists hashCodeExists = ctx.methodExists("hashCode", type, 0);
        MemberExists canEqualExists = ctx.methodExists("canEqual", type, 1);
        if (equalsExists != MemberExists.NOT_EXISTS || hashCodeExists != MemberExists.NOT_EXISTS) {
            return;
        }
        if (isDirectDescendantOfObject && Boolean.TRUE.equals(callSuper)) {
            ctx.addError(source, "Generating equals/hashCode with a supercall to java.lang.Object is pointless.");
            return;
        }

        int checker = TypeHandlerSupport.checkerFrameworkVersion(ctx);
        ctx.injectMethod(type, createEquals(ctx, source, checker, onParam), source);
        if (needsCanEqual && canEqualExists == MemberExists.NOT_EXISTS) {
            ctx.injectMethod(type, createCanEqual(ctx, source, checker, onParam), source);
        }
        if (cacheHashCode) {
            if (ctx.fieldExists(HASH_CODE_CACHE_NAME, type) != MemberExists.NOT_EXISTS) {
                cacheHashCode = false;
            } else {
                TreeMaker m = ctx.maker(source);
                JCVariableDecl cache = m.VarDef(m.Modifiers(Flags.PRIVATE | Flags.TRANSIENT),
                        ctx.toName(HASH_CODE_CACHE_NAME), m.TypeIdent(TypeTag.INT), null);
                ctx.injectField(type, ctx.generated(cache, source), source, true);
            }
        }
        ctx.injectMethod(type, createHashCode(ctx, source, checker, cacheHashCode), source);
    }

    private static JCMethodDecl createHashCode(LombokContext ctx, JCAnnotation source, int checker, boolean cacheHashCode) {
        TreeMaker m = ctx.maker(source);
        List<JCAnnotation> annotations = List.of(TypeHandlerSupport.overrideAnnotation(ctx, source));
        if (cacheHashCode && checker > 0) {
            annotations = annotations.prependList(TypeHandlerSupport.checkerAnnotation(ctx, source, true, TypeHandlerSupport.CHECKER_PURE));
        } else if (checker > 0) {
            annotations = annotations.prependList(TypeHandlerSupport.checkerAnnotation(ctx, source, true, TypeHandlerSupport.CHECKER_SIDE_EFFECT_FREE));
        }
        JCModifiers mods = m.Modifiers(Flags.PUBLIC, annotations);
        TypeHandlerSupport.addCheckReturnValue(ctx, mods, source);
        return ctx.generated(m.MethodDef(mods, ctx.toName("hashCode"), m.TypeIdent(TypeTag.INT),
                List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil(), ctx.stubBody(source), null), source);
    }

    private static JCMethodDecl createEquals(LombokContext ctx, JCAnnotation source, int checker,
                                             List<JCAnnotation> onParam) {
        TreeMaker m = ctx.maker(source);
        List<JCAnnotation> annotations = List.of(TypeHandlerSupport.overrideAnnotation(ctx, source));
        if (checker > 0) {
            annotations = annotations.prependList(TypeHandlerSupport.checkerAnnotation(ctx, source, true, TypeHandlerSupport.CHECKER_SIDE_EFFECT_FREE));
        }
        JCModifiers mods = m.Modifiers(Flags.PUBLIC, annotations);
        TypeHandlerSupport.addCheckReturnValue(ctx, mods, source);
        JCVariableDecl param = m.VarDef(m.Modifiers(Flags.PARAMETER, ctx.copyAnnotations(source, onParam)), ctx.toName("o"),
                ctx.javaLangType(source, "Object"), null);
        ctx.generated(param, source);
        ctx.addNullAnnotation(param, source, false);
        return ctx.generated(m.MethodDef(mods, ctx.toName("equals"), m.TypeIdent(TypeTag.BOOLEAN),
                List.<JCTypeParameter>nil(), List.of(param), List.<JCExpression>nil(), ctx.stubBody(source), null), source);
    }

    private static JCMethodDecl createCanEqual(LombokContext ctx, JCAnnotation source, int checker,
                                               List<JCAnnotation> onParam) {
        TreeMaker m = ctx.maker(source);
        JCModifiers mods = m.Modifiers(Flags.PROTECTED,
                TypeHandlerSupport.checkerAnnotation(ctx, source, checker > 0, TypeHandlerSupport.CHECKER_PURE));
        JCVariableDecl param = m.VarDef(m.Modifiers(Flags.PARAMETER, ctx.copyAnnotations(source, onParam)),
                ctx.toName("other"), ctx.javaLangType(source, "Object"), null);
        ctx.generated(param, source);
        ctx.addNullAnnotation(param, source, false);
        return ctx.generated(m.MethodDef(mods, ctx.toName("canEqual"), m.TypeIdent(TypeTag.BOOLEAN),
                List.<JCTypeParameter>nil(), List.of(param), List.<JCExpression>nil(), ctx.stubBody(source), null), source);
    }
}
