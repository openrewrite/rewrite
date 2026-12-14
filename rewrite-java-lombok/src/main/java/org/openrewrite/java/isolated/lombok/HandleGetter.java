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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleGetter}, with {@code lazy} and the {@code @Delegate} it moves
 * from the field to the getter (see {@link GetterMoves}).
 */
public class HandleGetter extends LombokHandler {
    private static final String GETTER_NODE_NOT_SUPPORTED_ERR = "@Getter is only supported on a class, an enum, or a field.";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.Getter");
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
        com.sun.tools.javac.util.List<JCAnnotation> onMethod = OnX.unbox(ctx, source, "onMethod", "@Getter(onMethod");
        if (node.isField()) {
            JCClassDecl type = node.getType();
            List<JCClassDecl> types = AccessorNames.enclosingTypes(node.getAncestors());
            boolean lazy = ctx.booleanAttribute(source, "lazy", false);
            for (JCVariableDecl field : AccessorNames.fieldsSharing(type, source)) {
                createGetterForField(ctx, level, field, type, types, source, lazy, onMethod);
            }
        } else if (target instanceof JCClassDecl) {
            generateGetterForType(ctx, (JCClassDecl) target, AccessorNames.enclosingTypes(node.getAncestors()), level,
                    source, onMethod);
        }
    }

    /**
     * Lombok's {@code HandleGetter.generateGetterForType}: getters for every field of the type that should get one,
     * as {@code @Getter} on the type, {@code @Data} and {@code @Value} ask for.
     */
    public static void generateGetterForType(LombokContext ctx, JCClassDecl type, JCAnnotation source, AccessLevel level,
                                             boolean checkForTypeLevelGetter, com.sun.tools.javac.util.List<JCAnnotation> onMethod) {
        if (checkForTypeLevelGetter && ctx.hasAnnotation(type.mods, "lombok.Getter")) {
            // the annotation will make it happen
            return;
        }
        java.util.List<JCClassDecl> types = AccessorNames.enclosingTypes(ctx, type);
        java.util.List<JCClassDecl> outer = types.subList(1, types.size());
        generateGetterForType(ctx, type, outer, level, source, onMethod);
    }

    /**
     * @param outer the types around {@code type}, nearest first
     */
    private static void generateGetterForType(LombokContext ctx, JCClassDecl type, List<JCClassDecl> outer,
                                              AccessLevel level, JCAnnotation errorNode,
                                              com.sun.tools.javac.util.List<JCAnnotation> onMethod) {
        if (LombokContext.isInterface(type) || LombokContext.isAnnotationType(type) || LombokContext.isRecord(type)) {
            ctx.addError(errorNode, GETTER_NODE_NOT_SUPPORTED_ERR);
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
            if (!fieldQualifiesForGetterGeneration(field)) {
                continue;
            }
            if (ctx.hasAnnotation(field.mods, "lombok.Getter")) {
                // the annotation on the field will make it happen
                continue;
            }
            createGetterForField(ctx, level, field, type, types, field, false, onMethod);
        }
    }

    public static boolean fieldQualifiesForGetterGeneration(JCVariableDecl field) {
        return !field.name.toString().startsWith("$") && (field.mods.flags & Flags.STATIC) == 0;
    }

    /**
     * Lombok's {@code createGetterForField}.
     *
     * @param types  the type of the field and the types around it, nearest first
     * @param source what the getter is generated for: the annotation, or the field for a getter that {@code @Getter}
     *               on the type asks for
     */
    static void createGetterForField(LombokContext ctx, AccessLevel level, JCVariableDecl field, JCClassDecl type,
                                     List<JCClassDecl> types, JCTree source, boolean lazy,
                                     com.sun.tools.javac.util.List<JCAnnotation> onMethod) {
        if (LombokContext.isEnumConstant(field)) {
            ctx.addError(source, GETTER_NODE_NOT_SUPPORTED_ERR);
            return;
        }
        if (lazy && !GetterMoves.lazyQualifies(ctx, field, source)) {
            return;
        }
        AccessorNames.Accessors accessors = AccessorNames.getAccessorsForField(ctx, field, types);
        String methodName = AccessorNames.toGetterName(ctx, accessors, field);
        if (methodName == null) {
            // "Not generating getter for this field: It does not fit your @Accessors prefix list."
            return;
        }
        for (String altName : AccessorNames.toAllGetterNames(ctx, accessors, field)) {
            if (ctx.methodExists(altName, type, false, 0) != MemberExists.NOT_EXISTS) {
                return;
            }
        }
        long access = level.toFlags() | (field.mods.flags & Flags.STATIC);
        JCMethodDecl getter = createGetter(ctx, access, field, accessors, methodName, source, onMethod);
        GetterMoves.moveDelegates(ctx, field, getter);
        if (lazy) {
            GetterMoves.makeLazy(ctx, field, getter, source);
        }
        ctx.injectMethod(type, getter, source);
    }

    private static JCMethodDecl createGetter(LombokContext ctx, long access, JCVariableDecl field,
                                             AccessorNames.Accessors accessors, String methodName, JCTree source,
                                             com.sun.tools.javac.util.List<JCAnnotation> onMethod) {
        TreeMaker m = ctx.maker(source);
        JCExpression methodType = ctx.cloneType(source, field.vartype);

        ListBuffer<JCAnnotation> annotations = new ListBuffer<>();
        if (AccessorNames.isFieldDeprecated(ctx, field)) {
            annotations.append(ctx.generated(m.Annotation(ctx.javaLangType(source, "Deprecated"),
                    com.sun.tools.javac.util.List.<JCExpression>nil()), source));
        }
        annotations.appendList(ctx.copyAnnotations(source, onMethod));
        annotations.appendList(ctx.findCopyableAnnotations(source, field));
        annotations.appendList(ctx.findCopyableToGetterAnnotations(source, field,
                AccessorNames.fluentForJackson(ctx, accessors)));
        // Lombok computes makeFinal for getters, but sets it on the access flags only after it made the modifiers,
        // so its getters are never final.
        JCModifiers getterMods = m.Modifiers(access, annotations.toList());
        ctx.addCheckReturnValue(getterMods, source);
        JCMethodDecl getter = m.MethodDef(getterMods, ctx.toName(methodName), methodType,
                com.sun.tools.javac.util.List.<JCTypeParameter>nil(), com.sun.tools.javac.util.List.<JCVariableDecl>nil(),
                com.sun.tools.javac.util.List.<JCExpression>nil(), ctx.stubBody(source), null);
        return ctx.generated(getter, source);
    }
}
