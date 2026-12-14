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
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import javax.lang.model.type.TypeKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.function.Supplier;

import static org.openrewrite.java.isolated.lombok.BuilderSupport.*;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleBuilder}: {@code @Builder} on a class, a record, a constructor
 * or a method, with {@code @Singular} and {@code @Builder.ObtainVia}.
 * <p>
 * {@code @Builder.Default} gets what Lombok generates for it, {@code $default$x()} on the type, which the field's
 * initializer moves into for javac, and {@code x$value} and {@code x$set} on the builder (see
 * {@link BuilderSupport#builderDefault}).
 */
public class HandleBuilder extends LombokHandler {
    private static final String BUILDER_NODE_NOT_SUPPORTED_ERR =
            "@Builder is only supported on classes, records, constructors, and methods.";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.Builder", "lombok.experimental.Builder");
    }

    @Override
    public int priority() {
        return -1024;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        JCAnnotation ast = node.getAnnotation();
        JCTree target = node.getTarget();

        AccessLevel accessOuters = ctx.accessLevel(ast, "access", AccessLevel.PUBLIC);
        if (accessOuters == AccessLevel.NONE) {
            ctx.addError(ast, "AccessLevel.NONE is not valid here");
            accessOuters = AccessLevel.PUBLIC;
        }
        AccessLevel accessInners = accessOuters == AccessLevel.PROTECTED ? AccessLevel.PUBLIC : accessOuters;
        // the old lombok.experimental.Builder's attributes
        boolean oldFluent = ctx.booleanAttribute(ast, "fluent", true);
        boolean oldChain = ctx.booleanAttribute(ast, "chain", true);
        String builderMethodName = ctx.stringAttribute(ast, "builderMethodName", "builder");
        String buildMethodName = ctx.stringAttribute(ast, "buildMethodName", "build");
        String builderClassName = builderClassNameTemplate(ctx, ctx.stringAttribute(ast, "builderClassName", ""));
        boolean toBuilder = ctx.booleanAttribute(ast, "toBuilder", false);
        String setterPrefix = ctx.stringAttribute(ast, "setterPrefix", "");
        if (builderMethodName == null || buildMethodName == null || setterPrefix == null) {
            return;
        }

        boolean generateBuilderMethod;
        if (builderMethodName.isEmpty()) {
            generateBuilderMethod = false;
        } else if (!checkName(ctx, "builderMethodName", builderMethodName, ast)) {
            return;
        } else {
            generateBuilderMethod = true;
        }
        if (!checkName(ctx, "buildMethodName", buildMethodName, ast)) {
            return;
        }

        JCClassDecl parentType;
        java.util.List<JCTree> parentAncestors;
        java.util.List<JCTree> ancestors = node.getAncestors();
        if (target instanceof JCClassDecl) {
            parentType = (JCClassDecl) target;
            parentAncestors = ancestors;
        } else if (target instanceof JCMethodDecl && last(ancestors) instanceof JCClassDecl) {
            parentType = (JCClassDecl) last(ancestors);
            parentAncestors = ancestors.subList(0, ancestors.size() - 1);
        } else {
            ctx.addError(ast, BUILDER_NODE_NOT_SUPPORTED_ERR);
            return;
        }
        if (!isStaticAllowed(parentType, parentAncestors)) {
            ctx.addError(ast, "@Builder is not supported on non-static nested classes.");
            return;
        }

        boolean isStatic = true;
        java.util.List<FieldData> builderFields = new ArrayList<>();
        JCExpression buildMethodReturnType;
        List<JCTypeParameter> typeParams;
        List<JCTypeParameter> builderTypeParams;
        List<JCExpression> buildMethodThrownExceptions;
        Name nameOfBuilderMethod;
        JCMethodDecl fillParametersFrom = target instanceof JCMethodDecl ? (JCMethodDecl) target : null;
        java.util.List<Name> typeArgsForToBuilder = null;

        if (target instanceof JCClassDecl) {
            if (!LombokContext.isClass(parentType) && !LombokContext.isRecord(parentType)) {
                ctx.addError(ast, BUILDER_NODE_NOT_SUPPORTED_ERR);
                return;
            }
            builderClassName = replaceBuilderClassName(parentType.name.toString(), builderClassName);
            if (!checkName(ctx, "builderClassName", builderClassName, ast) ||
                !checkBuilderClassNameAnnotationConflict(ctx, "Builder", "lombok.Builder", builderClassName, ast)) {
                return;
            }

            java.util.List<JCVariableDecl> allFields = new ArrayList<>();
            boolean valuePresent = ctx.hasAnnotation(parentType.mods, "lombok.Value") ||
                                   ctx.hasAnnotation(parentType.mods, "lombok.experimental.Value");
            java.util.List<JCTree> fieldAncestors = append(parentAncestors, parentType);
            for (JCVariableDecl fd : HandleConstructor.findAllFields(ctx, parentType, true)) {
                boolean isDefault = ctx.hasAnnotation(fd.mods, BUILDER_DEFAULT);
                boolean isFinal = (fd.mods.flags & Flags.FINAL) != 0 ||
                                  (valuePresent && !ctx.hasAnnotation(fd.mods, NON_FINAL));

                FieldData bfd = new FieldData(fd, fieldAncestors);
                bfd.name = removePrefixFromField(ctx, fd, fieldAncestors);
                bfd.builderFieldName = bfd.name;
                bfd.annotations = ctx.findCopyableAnnotations(ast, fd);
                bfd.singularData = singularData(ctx, fd, true, fieldAncestors, setterPrefix);

                if (bfd.singularData != null && isDefault) {
                    ctx.addError(ctx.findAnnotation(fd.mods, BUILDER_DEFAULT), "@Builder.Default and @Singular cannot be mixed.");
                    isDefault = false;
                }
                if (fd.init == null && isDefault) {
                    isDefault = false;
                }
                if (fd.init != null && !isDefault && isFinal) {
                    continue;
                }
                if (isDefault) {
                    builderDefault(ctx, parentType, bfd);
                }
                bfd.obtainVia = ctx.findAnnotation(fd.mods, OBTAIN_VIA);
                builderFields.add(bfd);
                allFields.add(fd);
            }

            if (!LombokContext.isRecord(parentType)) {
                // a record's canonical constructor is the one the builder calls
                HandleConstructor.generateConstructor(ctx, parentType, ast, AccessLevel.PACKAGE, allFields, false, null,
                        HandleConstructor.SkipIfConstructorExists.I_AM_BUILDER);
            }

            buildMethodReturnType = selfReference(ctx, ast, parentType, parentAncestors);
            typeParams = builderTypeParams = parentType.typarams;
            buildMethodThrownExceptions = List.nil();
            nameOfBuilderMethod = null;
        } else if (fillParametersFrom.name.contentEquals("<init>")) {
            if (!fillParametersFrom.typarams.isEmpty()) {
                ctx.addError(ast, "@Builder is not supported on constructors with constructor type parameters.");
                return;
            }
            typeParams = builderTypeParams = parentType.typarams;
            buildMethodReturnType = selfReference(ctx, ast, parentType, parentAncestors);
            buildMethodThrownExceptions = fillParametersFrom.thrown;
            nameOfBuilderMethod = null;
            builderClassName = replaceBuilderClassName(parentType.name.toString(), builderClassName);
            if (!checkName(ctx, "builderClassName", builderClassName, ast)) {
                return;
            }
        } else {
            isStatic = LombokContext.isStatic(fillParametersFrom.mods);
            JCExpression fullReturnType = fillParametersFrom.restype;
            buildMethodReturnType = fullReturnType;
            typeParams = builderTypeParams = fillParametersFrom.typarams;
            buildMethodThrownExceptions = fillParametersFrom.thrown;
            nameOfBuilderMethod = fillParametersFrom.name;
            if (builderClassName.indexOf('*') > -1) {
                String replacement = returnTypeToBuilderClassName(parentType, buildMethodReturnType, typeParams);
                if (replacement == null) {
                    ctx.addError(ast, "@Builder requires specifying 'builderClassName' if used on methods with a type " +
                                      "parameter as return type.");
                    return;
                }
                builderClassName = builderClassName.replace("*", replacement);
            }
            if (toBuilder) {
                typeArgsForToBuilder = typeArgsForToBuilder(ctx, ast, parentType, fillParametersFrom);
                if (typeArgsForToBuilder == null) {
                    return;
                }
            }
        }

        if (!checkName(ctx, "builderClassName", builderClassName, ast) ||
            !checkBuilderClassNameAnnotationConflict(ctx, "Builder", "lombok.Builder", builderClassName, ast)) {
            return;
        }

        if (fillParametersFrom != null) {
            java.util.List<JCTree> paramAncestors = append(append(parentAncestors, parentType), fillParametersFrom);
            for (JCVariableDecl raw : fillParametersFrom.params) {
                FieldData bfd = new FieldData(raw, paramAncestors);
                bfd.annotations = ctx.findCopyableAnnotations(ast, raw);
                bfd.singularData = singularData(ctx, raw, false, paramAncestors, setterPrefix);
                bfd.obtainVia = ctx.findAnnotation(raw.mods, OBTAIN_VIA);
                builderFields.add(bfd);
            }
        }

        java.util.List<JCTree> builderAncestors = append(parentAncestors, parentType);
        JCClassDecl builderType = findInnerClass(parentType, builderClassName);
        if (builderType == null) {
            TreeMaker m = ctx.maker(ast);
            long modifiers = accessOuters.toFlags() | (isStatic ? Flags.STATIC : 0);
            builderType = ctx.generated(m.ClassDef(m.Modifiers(modifiers), ctx.toName(builderClassName),
                    ctx.copyTypeParameters(ast, builderTypeParams), null, List.<JCExpression>nil(), List.<JCTree>nil()), ast);
            ctx.injectType(parentType, builderType, ast);
        } else {
            boolean builderIsStatic = LombokContext.isStatic(builderType.mods);
            if (isStatic && !builderIsStatic) {
                ctx.addError(ast, "Existing Builder must be a static inner class.");
                return;
            } else if (!isStatic && builderIsStatic) {
                ctx.addError(ast, "Existing Builder must be a non-static inner class.");
                return;
            }
            sanityCheckForMethodGeneratingAnnotationsOnBuilderClass(ctx, builderType, ast);
            for (FieldData bfd : builderFields) {
                if (bfd.singularData != null && alreadyExists(ctx, builderType, bfd.singularData)) {
                    bfd.singularData = null;
                }
            }
        }

        for (FieldData bfd : builderFields) {
            if (!obtainViaIsValid(ctx, bfd.obtainVia)) {
                return;
            }
        }

        generateBuilderFields(ctx, ast, builderType, builderFields);

        if (ctx.constructorExists(builderType) == MemberExists.NOT_EXISTS) {
            TreeMaker m = ctx.maker(ast);
            JCMethodDecl constructor = method(ctx, ast, m.Modifiers(AccessLevel.PACKAGE.toFlags()), ctx.toName("<init>"),
                    null, List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil());
            ctx.injectMethod(builderType, constructor, ast);
        }

        JCClassDecl finalBuilderType = builderType;
        Supplier<JCExpression> chainType = oldChain ?
                () -> selfReference(ctx, ast, finalBuilderType, builderAncestors) : null;
        for (FieldData bfd : builderFields) {
            boolean deprecate = isDeprecated(ctx, bfd.original);
            if (bfd.singularData == null) {
                String prefix = !setterPrefix.isEmpty() ? setterPrefix : oldFluent ? "" : "set";
                String setterName = buildAccessorName(ctx, prefix, bfd.name.toString());
                generateSimpleSetter(ctx, ast, builderType, builderAncestors, bfd, deprecate, setterName,
                        accessInners.toFlags(), chainType);
            } else {
                generateSingularMethods(ctx, ast, bfd.singularData, builderType, deprecate, oldFluent, chainType,
                        accessInners);
            }
        }

        MemberExists buildExists = ctx.methodExists(buildMethodName, builderType, -1);
        if (buildExists == MemberExists.EXISTS_BY_LOMBOK) {
            buildExists = ctx.methodExists(buildMethodName, builderType, 0);
        }
        if (buildExists == MemberExists.NOT_EXISTS) {
            TreeMaker m = ctx.maker(ast);
            JCMethodDecl build = method(ctx, ast, m.Modifiers(accessInners.toFlags()), ctx.toName(buildMethodName),
                    ctx.cloneType(ast, buildMethodReturnType), List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(),
                    cloneTypes(ctx, ast, buildMethodThrownExceptions));
            boolean checkReturnValue = fillParametersFrom == null || fillParametersFrom.name.contentEquals("<init>") ||
                                       !(LombokContext.isVoid(fillParametersFrom.restype)) &&
                                       ctx.hasCheckReturnValueImplicatingAnnotations(fillParametersFrom.mods.annotations);
            if (checkReturnValue) {
                ctx.addCheckReturnValue(build.mods, ast);
            }
            if (nameOfBuilderMethod == null) {
                ctx.addNullAnnotation(build, ast, true);
            }
            ctx.injectMethod(builderType, build, ast);
        }

        if (ctx.methodExists("toString", builderType, 0) == MemberExists.NOT_EXISTS) {
            ctx.injectMethod(builderType, toStringMethod(ctx, ast), ast);
        }

        if (generateBuilderMethod && ctx.methodExists(builderMethodName, parentType, -1) != MemberExists.NOT_EXISTS) {
            generateBuilderMethod = false;
        }
        Name builderName = ctx.toName(builderClassName);
        if (generateBuilderMethod) {
            TreeMaker m = ctx.maker(ast);
            long modifiers = accessOuters.toFlags() | (isStatic ? Flags.STATIC : 0);
            JCExpression returnType = typeReference(ctx, ast, builderAncestors, builderName, !isStatic, builderTypeParams);
            JCMethodDecl builder = method(ctx, ast, m.Modifiers(modifiers), ctx.toName(builderMethodName), returnType,
                    ctx.copyTypeParameters(ast, typeParams), List.<JCVariableDecl>nil(), List.<JCExpression>nil());
            ctx.addNullAnnotation(builder, ast, true);
            ctx.injectMethod(parentType, builder, ast);
        }

        if (toBuilder && ctx.methodExists("toBuilder", parentType, 0) == MemberExists.NOT_EXISTS) {
            TreeMaker m = ctx.maker(ast);
            List<JCTypeParameter> tps = typeParams;
            if (typeArgsForToBuilder != null) {
                ListBuffer<JCTypeParameter> lb = new ListBuffer<>();
                for (Name n : typeArgsForToBuilder) {
                    lb.append(ctx.generated(m.TypeParameter(n, List.<JCExpression>nil()), ast));
                }
                tps = lb.toList();
            }
            JCExpression returnType = typeReference(ctx, ast, builderAncestors, builderName, !isStatic, tps);
            JCMethodDecl method = method(ctx, ast, m.Modifiers(accessOuters.toFlags()), ctx.toName("toBuilder"),
                    returnType, List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil());
            ctx.addNullAnnotation(method, ast, true);
            ctx.injectMethod(parentType, method, ast);
        }
    }

    /**
     * {@code HandleBuilder.returnTypeToBuilderClassName}: what replaces the {@code *} of the builder class name of a
     * builder on a method.
     */
    static @Nullable String returnTypeToBuilderClassName(JCClassDecl td, JCExpression returnType, List<JCTypeParameter> typeParams) {
        String replacement = null;
        if (returnType instanceof JCFieldAccess) {
            replacement = ((JCFieldAccess) returnType).name.toString();
        } else if (returnType instanceof JCIdent) {
            Name n = ((JCIdent) returnType).name;
            for (JCTypeParameter tp : typeParams) {
                if (tp.name.equals(n)) {
                    return null;
                }
            }
            replacement = n.toString();
        } else if (returnType instanceof JCPrimitiveTypeTree) {
            replacement = returnType.toString();
            if (Character.isLowerCase(replacement.charAt(0))) {
                replacement = new StringBuilder().append(Character.toTitleCase(replacement.charAt(0)))
                        .append(replacement.substring(1)).toString();
            }
        } else if (returnType instanceof JCTypeApply) {
            JCExpression clazz = ((JCTypeApply) returnType).clazz;
            if (clazz instanceof JCFieldAccess) {
                replacement = ((JCFieldAccess) clazz).name.toString();
            } else if (clazz instanceof JCIdent) {
                replacement = ((JCIdent) clazz).name.toString();
            }
        }
        if (replacement == null || replacement.isEmpty()) {
            replacement = td.name.toString();
        }
        return replacement;
    }

    /**
     * The checks Lombok makes of {@code toBuilder} on a static method, and the names of the type's type parameters
     * that the method's type parameters stand for. {@code null} when Lombok rejects it, after reporting why.
     */
    private static java.util.@Nullable List<Name> typeArgsForToBuilder(LombokContext ctx, JCAnnotation ast,
                                                                      JCClassDecl parentType, JCMethodDecl method) {
        JCExpression fullReturnType = method.restype;
        if (fullReturnType instanceof JCArrayTypeTree) {
            ctx.addError(ast, TO_BUILDER_NOT_SUPPORTED);
            return null;
        }
        List<JCExpression> tpOnRet = List.nil();
        JCExpression namingType = fullReturnType;
        if (fullReturnType instanceof JCTypeApply) {
            tpOnRet = ((JCTypeApply) fullReturnType).arguments;
            namingType = ((JCTypeApply) fullReturnType).clazz;
        }
        Name simpleName;
        String pkg;
        if (namingType instanceof JCIdent) {
            simpleName = ((JCIdent) namingType).name;
            pkg = null;
        } else if (namingType instanceof JCFieldAccess) {
            JCFieldAccess fa = (JCFieldAccess) namingType;
            simpleName = fa.name;
            StringBuilder sb = new StringBuilder();
            String err = unpack(sb, fa.selected);
            if (err != null) {
                ctx.addError(ast, err);
                return null;
            }
            pkg = sb.toString();
        } else {
            ctx.addError(ast, "Expected a (parameterized) type here instead of a " +
                              (namingType == null ? "null" : namingType.getClass().getName()));
            return null;
        }
        if (pkg != null && !ctx.getPackageName().equals(pkg)) {
            ctx.addError(ast, TO_BUILDER_NOT_SUPPORTED);
            return null;
        }
        if (!parentType.name.equals(simpleName)) {
            ctx.addError(ast, TO_BUILDER_NOT_SUPPORTED);
            return null;
        }
        java.util.List<Name> names = new ArrayList<>();
        for (JCTypeParameter tp : method.typarams) {
            int pos = -1;
            int idx = -1;
            for (JCExpression onRet : tpOnRet) {
                idx++;
                if (onRet instanceof JCIdent && ((JCIdent) onRet).name.equals(tp.name)) {
                    pos = idx;
                }
            }
            if (pos == -1 || parentType.typarams.size() <= pos) {
                ctx.addError(ast, "@Builder(toBuilder=true) requires that each type parameter on the static method " +
                                  "is part of the typeargs of the return value. Type parameter " + tp.name +
                                  " is not part of the return type.");
                return null;
            }
            names.add(parentType.typarams.get(pos).name);
        }
        return names;
    }

    private static final String TO_BUILDER_NOT_SUPPORTED =
            "@Builder(toBuilder=true) is only supported if you return your own type.";

    /**
     * {@code HandleBuilder.unpack}: the qualified name, or the error Lombok reports instead.
     */
    private static @Nullable String unpack(StringBuilder sb, JCExpression expr) {
        if (expr instanceof JCIdent) {
            sb.append(((JCIdent) expr).name);
            return null;
        }
        if (expr instanceof JCFieldAccess) {
            String err = unpack(sb, ((JCFieldAccess) expr).selected);
            if (err != null) {
                return err;
            }
            sb.append('.').append(((JCFieldAccess) expr).name);
            return null;
        }
        if (expr instanceof JCTypeApply) {
            return "@Builder(toBuilder=true) is not supported if returning a type with generics applied to an " +
                   "intermediate.";
        }
        return "Expected a type of some sort, not a " + expr.getClass().getName();
    }
}
