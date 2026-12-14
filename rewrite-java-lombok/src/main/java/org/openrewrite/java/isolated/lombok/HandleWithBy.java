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

import com.sun.tools.javac.code.BoundKind;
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
 * Emulates Lombok's {@code lombok.javac.handlers.HandleWithBy}.
 */
public class HandleWithBy extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.experimental.WithBy");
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
        com.sun.tools.javac.util.List<JCAnnotation> onMethod = OnX.unbox(ctx, source, "onMethod", "@WithBy(onMethod");
        if (node.isField()) {
            JCClassDecl type = node.getType();
            List<JCClassDecl> types = AccessorNames.enclosingTypes(node.getAncestors());
            for (JCVariableDecl field : AccessorNames.fieldsSharing(type, source)) {
                createWithByForField(ctx, level, field, type, types, source, onMethod);
            }
        } else if (target instanceof JCClassDecl) {
            JCClassDecl type = (JCClassDecl) target;
            if (!onMethod.isEmpty()) {
                ctx.addError(source, "'onMethod' is not supported for @WithBy on a type.");
            }
            if ((type.mods.flags & (Flags.INTERFACE | Flags.ANNOTATION | Flags.ENUM)) != 0) {
                ctx.addError(source, "@WithBy is only supported on a class or a field.");
                return;
            }
            List<JCClassDecl> types = new ArrayList<>();
            types.add(type);
            types.addAll(AccessorNames.enclosingTypes(node.getAncestors()));
            for (JCTree def : new ArrayList<>(type.defs)) {
                if (!(def instanceof JCVariableDecl)) {
                    continue;
                }
                JCVariableDecl field = (JCVariableDecl) def;
                if (!HandleWith.qualifies(field) || ctx.hasAnnotation(field.mods, "lombok.experimental.WithBy")) {
                    continue;
                }
                createWithByForField(ctx, level, field, type, types, field,
                        com.sun.tools.javac.util.List.<JCAnnotation>nil());
            }
        }
    }

    /**
     * @param onMethod the annotations {@code onMethod} names, for the method
     */
    private static void createWithByForField(LombokContext ctx, AccessLevel level, JCVariableDecl field,
                                             JCClassDecl type, List<JCClassDecl> types, JCTree source,
                                             com.sun.tools.javac.util.List<JCAnnotation> onMethod) {
        if (LombokContext.isEnumConstant(field)) {
            return;
        }
        boolean makeAbstract = (type.mods.flags & Flags.ABSTRACT) != 0;
        AccessorNames.Accessors accessors = AccessorNames.getAccessorsForField(ctx, field, types);
        String methodName = AccessorNames.toWithByName(ctx, accessors, field);
        if (methodName == null || !HandleWith.qualifies(field)) {
            return;
        }
        for (String altName : AccessorNames.toAllWithByNames(ctx, accessors, field)) {
            if (ctx.methodExists(altName, type, false, 1) != MemberExists.NOT_EXISTS) {
                return;
            }
        }
        long access = level.toFlags();
        TreeMaker m = ctx.maker(source);

        String functionalInterface = null;
        JCExpression parameterizer = null;
        boolean superExtendsStyle = true;
        if (field.vartype instanceof JCPrimitiveTypeTree) {
            switch (((JCPrimitiveTypeTree) field.vartype).getPrimitiveTypeKind()) {
                case CHAR:
                case SHORT:
                case BYTE:
                case INT:
                    functionalInterface = "java.util.function.IntUnaryOperator";
                    break;
                case LONG:
                    functionalInterface = "java.util.function.LongUnaryOperator";
                    break;
                case FLOAT:
                case DOUBLE:
                    functionalInterface = "java.util.function.DoubleUnaryOperator";
                    break;
                case BOOLEAN:
                    functionalInterface = "java.util.function.UnaryOperator";
                    parameterizer = ctx.javaLangType(source, "Boolean");
                    superExtendsStyle = false;
                    break;
                default:
                    break;
            }
        }
        if (functionalInterface == null) {
            functionalInterface = "java.util.function.Function";
            parameterizer = ctx.cloneType(source, field.vartype);
        }
        JCExpression paramType = ctx.typeRef(source, functionalInterface);
        if (parameterizer != null && superExtendsStyle) {
            paramType = m.TypeApply(paramType, com.sun.tools.javac.util.List.of(
                    ctx.wildcard(source, BoundKind.SUPER, parameterizer),
                    ctx.wildcard(source, BoundKind.EXTENDS, ctx.cloneType(source, parameterizer))));
        } else if (parameterizer != null) {
            paramType = m.TypeApply(paramType, com.sun.tools.javac.util.List.of(parameterizer));
        }
        JCVariableDecl param = m.VarDef(m.Modifiers(Flags.PARAMETER), ctx.toName("transformer"), paramType, null);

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
        ctx.generated(param, source);
        ctx.addNullAnnotation(param, source, true);
        JCMethodDecl withBy = m.MethodDef(m.Modifiers(access, annotations.toList()), ctx.toName(methodName),
                ctx.selfType(source, type), com.sun.tools.javac.util.List.<JCTypeParameter>nil(),
                com.sun.tools.javac.util.List.of(param), com.sun.tools.javac.util.List.<JCExpression>nil(),
                makeAbstract ? null : ctx.stubBody(source), null);
        ctx.generated(withBy, source);
        ctx.addCheckReturnValue(withBy.mods, source);
        ctx.addNullAnnotation(withBy, source, true);
        ctx.injectMethod(type, withBy, source);
    }
}
