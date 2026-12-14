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
import com.sun.tools.javac.util.ListBuffer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleWith}.
 */
public class HandleWith extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.With", "lombok.experimental.Wither");
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        JCAnnotation source = node.getAnnotation();
        AccessLevel level = ctx.accessLevel(source, "value", AccessLevel.PUBLIC);
        if (level == AccessLevel.NONE) {
            return;
        }
        JCTree target = node.getTarget();
        com.sun.tools.javac.util.List<JCAnnotation> onMethod = OnX.unbox(ctx, source, "onMethod", "@With(onMethod");
        com.sun.tools.javac.util.List<JCAnnotation> onParam = OnX.unbox(ctx, source, "onParam", "@With(onParam");
        if (node.isField()) {
            JCClassDecl type = node.getType();
            List<JCClassDecl> types = AccessorNames.enclosingTypes(node.getAncestors());
            for (JCVariableDecl field : AccessorNames.fieldsSharing(type, source)) {
                createWithForField(ctx, level, field, type, types, source, onMethod, onParam);
            }
        } else if (target instanceof JCClassDecl) {
            if (!onMethod.isEmpty()) {
                ctx.addError(source, "'onMethod' is not supported for @With on a type.");
            }
            if (!onParam.isEmpty()) {
                ctx.addError(source, "'onParam' is not supported for @With on a type.");
            }
            List<JCClassDecl> types = new ArrayList<>();
            types.add((JCClassDecl) target);
            types.addAll(AccessorNames.enclosingTypes(node.getAncestors()));
            generateWithForType(ctx, (JCClassDecl) target, types, level, source);
        }
    }

    /**
     * Lombok's {@code HandleWith.generateWithForType}.
     */
    public static void generateWithForType(LombokContext ctx, JCClassDecl type, AccessLevel level,
                                           boolean checkForTypeLevelWith) {
        if (checkForTypeLevelWith && (ctx.hasAnnotation(type.mods, "lombok.With") ||
                                      ctx.hasAnnotation(type.mods, "lombok.experimental.Wither"))) {
            return;
        }
        generateWithForType(ctx, type, AccessorNames.enclosingTypes(ctx, type), level, null);
    }

    /**
     * @param types     the type and the types around it, nearest first
     * @param errorNode where to report that the type can't have with methods
     */
    private static void generateWithForType(LombokContext ctx, JCClassDecl type, List<JCClassDecl> types,
                                            AccessLevel level, @Nullable JCAnnotation errorNode) {
        if ((type.mods.flags & (Flags.INTERFACE | Flags.ANNOTATION | Flags.ENUM)) != 0) {
            if (errorNode != null) {
                ctx.addError(errorNode, "@With is only supported on a class or a field.");
            }
            return;
        }
        for (JCTree def : new ArrayList<>(type.defs)) {
            if (!(def instanceof JCVariableDecl)) {
                continue;
            }
            JCVariableDecl field = (JCVariableDecl) def;
            if (!qualifies(field)) {
                continue;
            }
            if (ctx.hasAnnotation(field.mods, "lombok.With") ||
                ctx.hasAnnotation(field.mods, "lombok.experimental.Wither")) {
                continue;
            }
            createWithForField(ctx, level, field, type, types, field, com.sun.tools.javac.util.List.<JCAnnotation>nil(),
                    com.sun.tools.javac.util.List.<JCAnnotation>nil());
        }
    }

    /**
     * Whether a field takes part in a {@code withX} method: neither static, nor final and initialized, nor named with
     * a leading {@code $}. Such fields are the arguments of the constructor the method calls.
     */
    static boolean qualifies(JCVariableDecl field) {
        return !field.name.toString().startsWith("$") && (field.mods.flags & Flags.STATIC) == 0 &&
               !((field.mods.flags & Flags.FINAL) != 0 && field.init != null);
    }

    /**
     * @param onMethod the annotations {@code onMethod} names, for the method
     * @param onParam  the annotations {@code onParam} names, for its parameter
     */
    static void createWithForField(LombokContext ctx, AccessLevel level, JCVariableDecl field, JCClassDecl type,
                                   List<JCClassDecl> types, JCTree source,
                                   com.sun.tools.javac.util.List<JCAnnotation> onMethod,
                                   com.sun.tools.javac.util.List<JCAnnotation> onParam) {
        if (LombokContext.isEnumConstant(field)) {
            return;
        }
        boolean makeAbstract = (type.mods.flags & Flags.ABSTRACT) != 0;
        AccessorNames.Accessors accessors = AccessorNames.getAccessorsForField(ctx, field, types);
        String methodName = AccessorNames.toWithName(ctx, accessors, field);
        if (methodName == null || !qualifies(field)) {
            return;
        }
        for (String altName : AccessorNames.toAllWithNames(ctx, accessors, field)) {
            if (ctx.methodExists(altName, type, false, 1) != MemberExists.NOT_EXISTS) {
                return;
            }
        }
        long access = level.toFlags();
        TreeMaker m = ctx.maker(source);
        JCVariableDecl param = m.VarDef(m.Modifiers(Flags.PARAMETER, ctx.copyAnnotations(source, onParam)
                        .appendList(ctx.findCopyableAnnotations(source, field))),
                field.name, ctx.cloneType(source, field.vartype), null);
        ListBuffer<JCAnnotation> annotations = new ListBuffer<>();
        if (AccessorNames.isFieldDeprecated(ctx, field)) {
            annotations.append(m.Annotation(ctx.javaLangType(source, "Deprecated"),
                    com.sun.tools.javac.util.List.<JCExpression>nil()));
        }
        annotations.appendList(ctx.copyAnnotations(source, onMethod));
        if (makeAbstract) {
            access |= Flags.ABSTRACT;
        }
        if (AccessorNames.shouldMakeFinal(ctx, accessors, field)) {
            access |= Flags.FINAL;
        }
        JCMethodDecl with = m.MethodDef(m.Modifiers(access, annotations.toList()), ctx.toName(methodName),
                ctx.selfType(source, type), com.sun.tools.javac.util.List.<JCTypeParameter>nil(),
                com.sun.tools.javac.util.List.of(param), com.sun.tools.javac.util.List.<JCExpression>nil(),
                makeAbstract ? null : ctx.stubBody(source), null);
        ctx.generated(with, source);
        ctx.addCheckReturnValue(with.mods, source);
        ctx.addNullAnnotation(with, source, true);
        ctx.injectMethod(type, with, source);
    }
}
