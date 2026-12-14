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
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.ListBuffer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleSetter}.
 */
public class HandleSetter extends LombokHandler {
    private static final String SETTER_NODE_NOT_SUPPORTED_ERR = "@Setter is only supported on a class or a field.";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.Setter");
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
        com.sun.tools.javac.util.List<JCAnnotation> onMethod = OnX.unbox(ctx, source, "onMethod", "@Setter(onMethod");
        com.sun.tools.javac.util.List<JCAnnotation> onParam = OnX.unbox(ctx, source, "onParam", "@Setter(onParam");
        if (node.isField()) {
            JCClassDecl type = node.getType();
            List<JCClassDecl> types = AccessorNames.enclosingTypes(node.getAncestors());
            for (JCVariableDecl field : AccessorNames.fieldsSharing(type, source)) {
                createSetterForField(ctx, level, field, type, types, source, onMethod, onParam);
            }
        } else if (target instanceof JCClassDecl) {
            generateSetterForType(ctx, (JCClassDecl) target, AccessorNames.enclosingTypes(node.getAncestors()), source,
                    level, onMethod, onParam);
        }
    }

    /**
     * Lombok's {@code HandleSetter.generateSetterForType}, as {@code @Setter} on the type and {@code @Data} ask for.
     */
    public static void generateSetterForType(LombokContext ctx, JCClassDecl type, JCAnnotation source, AccessLevel level,
                                             boolean checkForTypeLevelSetter,
                                             com.sun.tools.javac.util.List<JCAnnotation> onMethod,
                                             com.sun.tools.javac.util.List<JCAnnotation> onParam) {
        if (checkForTypeLevelSetter && ctx.hasAnnotation(type.mods, "lombok.Setter")) {
            // the annotation will make it happen
            return;
        }
        List<JCClassDecl> types = AccessorNames.enclosingTypes(ctx, type);
        generateSetterForType(ctx, type, types.subList(1, types.size()), source, level, onMethod, onParam);
    }

    /**
     * @param outer the types around {@code type}, nearest first
     */
    private static void generateSetterForType(LombokContext ctx, JCClassDecl type, List<JCClassDecl> outer,
                                              JCAnnotation source, AccessLevel level,
                                              com.sun.tools.javac.util.List<JCAnnotation> onMethod,
                                              com.sun.tools.javac.util.List<JCAnnotation> onParam) {
        if (!LombokContext.isClass(type)) {
            ctx.addError(source, SETTER_NODE_NOT_SUPPORTED_ERR);
            return;
        }
        List<JCClassDecl> types = new ArrayList<>();
        types.add(type);
        types.addAll(outer);
        for (JCTree def : new ArrayList<>(type.defs)) {
            if (!(def instanceof JCVariableDecl)) {
                continue;
            }
            JCVariableDecl field = (JCVariableDecl) def;
            if (field.name.toString().startsWith("$") || (field.mods.flags & (Flags.STATIC | Flags.FINAL)) != 0) {
                continue;
            }
            if (ctx.hasAnnotation(field.mods, "lombok.Setter")) {
                // the annotation on the field will make it happen
                continue;
            }
            createSetterForField(ctx, level, field, type, types, source, onMethod, onParam);
        }
    }

    /**
     * Lombok's {@code createSetterForField}.
     *
     * @param types    the type of the field and the types around it, nearest first
     * @param onMethod the annotations {@code onMethod} names, for the setter
     * @param onParam  the annotations {@code onParam} names, for the setter's parameter
     */
    static void createSetterForField(LombokContext ctx, AccessLevel level, JCVariableDecl field, JCClassDecl type,
                                     List<JCClassDecl> types, JCTree source,
                                     com.sun.tools.javac.util.List<JCAnnotation> onMethod,
                                     com.sun.tools.javac.util.List<JCAnnotation> onParam) {
        AccessorNames.Accessors accessors = AccessorNames.getAccessorsForField(ctx, field, types);
        String methodName = AccessorNames.toSetterName(ctx, accessors, field);
        if (methodName == null) {
            // "Not generating setter for this field: It does not fit your @Accessors prefix list."
            return;
        }
        if ((field.mods.flags & Flags.FINAL) != 0) {
            // "Not generating setter for this field: Setters cannot be generated for final fields."
            return;
        }
        for (String altName : AccessorNames.toAllSetterNames(ctx, accessors, field)) {
            if (ctx.methodExists(altName, type, false, 1) != MemberExists.NOT_EXISTS) {
                return;
            }
        }
        long access = level.toFlags() | (field.mods.flags & Flags.STATIC);
        boolean returnThis = AccessorNames.shouldReturnThis(ctx, accessors, field);
        ctx.injectMethod(type, createSetter(ctx, access, field, type, accessors, methodName, returnThis, source,
                onMethod, onParam), source);
    }

    private static JCMethodDecl createSetter(LombokContext ctx, long access, JCVariableDecl field, JCClassDecl type,
                                             AccessorNames.Accessors accessors, String methodName, boolean returnThis,
                                             JCTree source, com.sun.tools.javac.util.List<JCAnnotation> onMethod,
                                             com.sun.tools.javac.util.List<JCAnnotation> onParam) {
        TreeMaker m = ctx.maker(source);
        JCVariableDecl param = m.VarDef(m.Modifiers(Flags.PARAMETER, ctx.copyAnnotations(source, onParam)
                        .appendList(ctx.findCopyableAnnotations(source, field))),
                field.name, ctx.cloneType(source, field.vartype), null);

        JCExpression returnType = returnThis ? ctx.selfType(source, type) : m.TypeIdent(TypeTag.VOID);

        ListBuffer<JCAnnotation> annotations = new ListBuffer<>();
        if (AccessorNames.isFieldDeprecated(ctx, field)) {
            annotations.append(m.Annotation(ctx.javaLangType(source, "Deprecated"),
                    com.sun.tools.javac.util.List.<JCExpression>nil()));
        }
        annotations.appendList(ctx.copyAnnotations(source, onMethod));
        annotations.appendList(ctx.findCopyableToSetterAnnotations(source, field,
                AccessorNames.fluentForJackson(ctx, accessors)));
        if (AccessorNames.shouldMakeFinal(ctx, accessors, field)) {
            access |= Flags.FINAL;
        }
        JCMethodDecl setter = m.MethodDef(m.Modifiers(access, annotations.toList()), ctx.toName(methodName), returnType,
                com.sun.tools.javac.util.List.<JCTypeParameter>nil(), com.sun.tools.javac.util.List.of(param),
                com.sun.tools.javac.util.List.<JCExpression>nil(), ctx.stubBody(source), null);
        ctx.generated(setter, source);
        if (returnThis) {
            ctx.addNullAnnotation(setter, source, true);
        }
        return setter;
    }
}
