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
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.function.Supplier;

import static org.openrewrite.java.isolated.lombok.BuilderSupport.*;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleSuperBuilder}: the abstract {@code FooBuilder<C, B>} that
 * extends the builder of the superclass, named from the {@code extends} clause as Lombok names it, the
 * {@code FooBuilderImpl}, the constructor that takes the builder, and {@code builder()} and {@code toBuilder()}.
 * <p>
 * {@code @Builder.Default} is handled as {@link HandleBuilder} handles it.
 */
public class HandleSuperBuilder extends LombokHandler {
    private static final String SELF_METHOD = "self";
    private static final String FILL_VALUES_METHOD_NAME = "$fillValuesFrom";
    private static final String STATIC_FILL_VALUES_METHOD_NAME = "$fillValuesFromInstanceIntoBuilder";
    private static final String INSTANCE_VARIABLE_NAME = "instance";
    private static final String BUILDER_VARIABLE_NAME = "b";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.experimental.SuperBuilder", "lombok.SuperBuilder");
    }

    @Override
    public int priority() {
        return -1024;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        JCAnnotation ast = node.getAnnotation();
        if (!(node.getTarget() instanceof JCClassDecl)) {
            return;
        }
        JCClassDecl td = (JCClassDecl) node.getTarget();
        java.util.List<JCTree> parentAncestors = node.getAncestors();

        String builderMethodName = ctx.stringAttribute(ast, "builderMethodName", "builder");
        String buildMethodName = ctx.stringAttribute(ast, "buildMethodName", "build");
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

        if (!LombokContext.isClass(td)) {
            ctx.addError(ast, "@SuperBuilder is only supported on classes.");
            return;
        }
        if (!isStaticAllowed(td, parentAncestors)) {
            ctx.addError(ast, "@SuperBuilder is not supported on non-static nested classes.");
            return;
        }

        String builderClassNameTemplate = builderClassNameTemplate(ctx, null);
        String builderClassName = replaceBuilderClassName(td.name.toString(), builderClassNameTemplate);
        if (!checkName(ctx, "builderClassName", builderClassName, ast) ||
            !checkBuilderClassNameAnnotationConflict(ctx, "SuperBuilder", "lombok.SuperBuilder",
                    builderClassName, ast)) {
            return;
        }

        java.util.List<FieldData> builderFields = new ArrayList<>();
        boolean valuePresent = ctx.hasAnnotation(td.mods, "lombok.Value") ||
                               ctx.hasAnnotation(td.mods, "lombok.experimental.Value");
        java.util.List<JCTree> fieldAncestors = append(parentAncestors, td);
        for (JCVariableDecl fd : HandleConstructor.findAllFields(ctx, td, true)) {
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
                builderDefault(ctx, td, bfd);
            }
            bfd.obtainVia = ctx.findAnnotation(fd.mods, OBTAIN_VIA);
            builderFields.add(bfd);
        }

        List<JCTypeParameter> typeParams = td.typarams;

        // <C, B> are the type parameters of the builder, named to not clash with what the class uses
        Set<String> usedNames = gatherUsedTypeNames(typeParams, td);
        String classGenericName = generateNonclashingNameFor("C", usedNames);
        String builderGenericName = generateNonclashingNameFor("B", usedNames);

        JCTree extendsClause = td.extending;
        List<JCExpression> superclassTypeParams = List.nil();
        JCExpression superclassBuilderClass = null;
        if (extendsClause instanceof JCTypeApply) {
            superclassTypeParams = ((JCTypeApply) extendsClause).arguments;
            extendsClause = ((JCTypeApply) extendsClause).clazz;
        }
        if (extendsClause instanceof JCFieldAccess) {
            Name superclassName = ((JCFieldAccess) extendsClause).name;
            String superclassBuilderClassName = replaceBuilderClassName(superclassName.toString(), builderClassNameTemplate);
            superclassBuilderClass = ctx.generated(ctx.maker(ast).Select(ctx.cloneType(ast, (JCFieldAccess) extendsClause),
                    ctx.toName(superclassBuilderClassName)), ast);
        } else if (extendsClause != null) {
            String superclassBuilderClassName = replaceBuilderClassName(extendsClause.toString(), builderClassNameTemplate);
            superclassBuilderClass = ctx.typeRef(ast, String.format("%s.%s", extendsClause, superclassBuilderClassName));
        }
        boolean inherited = superclassBuilderClass != null;

        for (FieldData bfd : builderFields) {
            if (!obtainViaIsValid(ctx, bfd.obtainVia)) {
                return;
            }
        }

        String builderImplClassName = builderClassName.concat("Impl");
        Name builderName = ctx.toName(builderClassName);
        Name builderImplName = ctx.toName(builderImplClassName);
        java.util.List<JCTree> builderAncestors = append(parentAncestors, td);

        // the abstract builder
        JCClassDecl builderType = findInnerClass(td, builderClassName);
        if (builderType == null) {
            builderType = generateBuilderAbstractClass(ctx, ast, td, parentAncestors, builderName, typeParams,
                    superclassBuilderClass, superclassTypeParams, classGenericName, builderGenericName);
        } else {
            if (!LombokContext.isStatic(builderType.mods) || (builderType.mods.flags & Flags.ABSTRACT) == 0) {
                ctx.addError(ast, "Existing Builder must be an abstract static inner class.");
                return;
            }
            sanityCheckForMethodGeneratingAnnotationsOnBuilderClass(ctx, builderType, ast);
            for (FieldData bfd : builderFields) {
                if (bfd.singularData != null && alreadyExists(ctx, builderType, bfd.singularData)) {
                    bfd.singularData = null;
                }
            }
        }

        generateBuilderFields(ctx, ast, builderType, builderFields);

        TreeMaker m = ctx.maker(ast);
        if (toBuilder) {
            // protected B $fillValuesFrom(final C instance)
            List<JCAnnotation> annotations = inherited ? List.of(javaLangAnnotation(ctx, ast, "Override")) : List.<JCAnnotation>nil();
            JCVariableDecl instance = param(ctx, ast, ctx.toName(INSTANCE_VARIABLE_NAME),
                    ctx.generated(m.Ident(ctx.toName(classGenericName)), ast), List.<JCAnnotation>nil());
            ctx.injectMethod(builderType, method(ctx, ast, m.Modifiers(Flags.PROTECTED, annotations),
                    ctx.toName(FILL_VALUES_METHOD_NAME), ctx.generated(m.Ident(ctx.toName(builderGenericName)), ast),
                    List.<JCTypeParameter>nil(), List.of(instance), List.<JCExpression>nil()), ast);

            // private static void $fillValuesFromInstanceIntoBuilder(final Foo instance, final FooBuilder<?, ?> b)
            JCVariableDecl paramInstance = param(ctx, ast, ctx.toName(INSTANCE_VARIABLE_NAME),
                    selfReference(ctx, ast, td, parentAncestors), List.<JCAnnotation>nil());
            JCVariableDecl paramBuilder = param(ctx, ast, ctx.toName(BUILDER_VARIABLE_NAME),
                    builderWithWildcards(ctx, ast, builderAncestors, builderName, typeParams), List.<JCAnnotation>nil());
            ctx.injectMethod(builderType, method(ctx, ast, m.Modifiers(Flags.PRIVATE | Flags.STATIC),
                    ctx.toName(STATIC_FILL_VALUES_METHOD_NAME), voidType(ctx, ast), ctx.copyTypeParameters(ast, typeParams),
                    List.of(paramInstance, paramBuilder), List.<JCExpression>nil()), ast);
        }

        // the setters
        Supplier<JCExpression> returnB = () -> ctx.generated(ctx.maker(ast).Ident(ctx.toName(builderGenericName)), ast);
        for (FieldData bfd : builderFields) {
            boolean deprecate = isDeprecated(ctx, bfd.original);
            if (bfd.singularData == null) {
                String setterName = buildAccessorName(ctx, setterPrefix, bfd.name.toString());
                generateSimpleSetter(ctx, ast, builderType, builderAncestors, bfd, deprecate, setterName, Flags.PUBLIC, returnB);
            } else {
                generateSingularMethods(ctx, ast, bfd.singularData, builderType, deprecate, true, returnB, AccessLevel.PUBLIC);
            }
        }

        // protected abstract B self();
        {
            List<JCAnnotation> annotations = inherited ? List.of(javaLangAnnotation(ctx, ast, "Override")) : List.<JCAnnotation>nil();
            ctx.injectMethod(builderType, abstractMethod(ctx, ast, m.Modifiers(Flags.PROTECTED | Flags.ABSTRACT, annotations),
                    ctx.toName(SELF_METHOD), ctx.generated(m.Ident(ctx.toName(builderGenericName)), ast)), ast);
        }
        // public abstract C build();
        {
            List<JCAnnotation> annotations = inherited ? List.of(javaLangAnnotation(ctx, ast, "Override")) : List.<JCAnnotation>nil();
            JCMethodDecl abstractBuild = abstractMethod(ctx, ast, m.Modifiers(Flags.PUBLIC | Flags.ABSTRACT, annotations),
                    ctx.toName(buildMethodName), ctx.generated(m.Ident(ctx.toName(classGenericName)), ast));
            ctx.addCheckReturnValue(abstractBuild.mods, ast);
            ctx.injectMethod(builderType, abstractBuild, ast);
        }
        ctx.injectMethod(builderType, toStringMethod(ctx, ast), ast);

        boolean isAbstract = (td.mods.flags & Flags.ABSTRACT) != 0;
        if (!isAbstract) {
            JCClassDecl builderImplType = findInnerClass(td, builderImplClassName);
            if (builderImplType == null) {
                builderImplType = generateBuilderImplClass(ctx, ast, td, parentAncestors, builderName, builderImplName, typeParams);
            } else if (!LombokContext.isStatic(builderImplType.mods) || (builderImplType.mods.flags & Flags.ABSTRACT) != 0) {
                ctx.addError(ast, "Existing BuilderImpl must be a non-abstract static inner class.");
                return;
            } else {
                sanityCheckForMethodGeneratingAnnotationsOnBuilderClass(ctx, builderImplType, ast);
            }

            // private FooBuilderImpl()
            ctx.injectMethod(builderImplType, method(ctx, ast, m.Modifiers(Flags.PRIVATE), ctx.toName("<init>"), null,
                    List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil()), ast);

            // @Override protected FooBuilderImpl self()
            ctx.injectMethod(builderImplType, method(ctx, ast,
                    m.Modifiers(Flags.PROTECTED, List.of(javaLangAnnotation(ctx, ast, "Override"))), ctx.toName(SELF_METHOD),
                    typeReference(ctx, ast, builderAncestors, builderImplName, false, typeParams),
                    List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil()), ast);

            // @Override public Foo build()
            if (ctx.methodExists(buildMethodName, builderImplType, -1) == MemberExists.NOT_EXISTS) {
                JCMethodDecl build = method(ctx, ast, m.Modifiers(Flags.PUBLIC, List.of(javaLangAnnotation(ctx, ast, "Override"))),
                        ctx.toName(buildMethodName), selfReference(ctx, ast, td, parentAncestors),
                        List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil());
                ctx.addCheckReturnValue(build.mods, ast);
                ctx.addNullAnnotation(build, ast, true);
                ctx.injectMethod(builderImplType, build, ast);
            }
        }

        // protected Foo(final FooBuilder<?, ?> b)
        if (!builderConstructorExists(ctx, td, builderClassName)) {
            JCVariableDecl param = param(ctx, ast, ctx.toName(BUILDER_VARIABLE_NAME),
                    builderWithWildcards(ctx, ast, builderAncestors, builderName, typeParams), List.<JCAnnotation>nil());
            ListBuffer<JCStatement> statements = new ListBuffer<>();
            if (inherited) {
                // the superclass has no constructor without arguments to call implicitly
                statements.append(m.Exec(m.Apply(List.<JCExpression>nil(), m.Ident(ctx.toName("super")),
                        List.<JCExpression>of(m.Ident(ctx.toName(BUILDER_VARIABLE_NAME))))));
            }
            statements.appendList(ctx.stubBody(ast).stats);
            JCMethodDecl constructor = ctx.generated(m.MethodDef(m.Modifiers(Flags.PROTECTED), ctx.toName("<init>"), null,
                    List.<JCTypeParameter>nil(), List.of(param), List.<JCExpression>nil(),
                    m.Block(0, statements.toList()), null), ast);
            ctx.injectMethod(td, constructor, ast);
        }

        if (!isAbstract) {
            if (generateBuilderMethod && ctx.methodExists(builderMethodName, td, -1) != MemberExists.NOT_EXISTS) {
                generateBuilderMethod = false;
            }
            if (generateBuilderMethod) {
                JCMethodDecl builder = method(ctx, ast, m.Modifiers(Flags.PUBLIC | Flags.STATIC), ctx.toName(builderMethodName),
                        builderWithWildcards(ctx, ast, builderAncestors, builderName, typeParams),
                        ctx.copyTypeParameters(ast, typeParams), List.<JCVariableDecl>nil(), List.<JCExpression>nil());
                ctx.addNullAnnotation(builder, ast, true);
                ctx.injectMethod(td, builder, ast);
            }
            if (toBuilder && ctx.methodExists("toBuilder", td, 0) == MemberExists.NOT_EXISTS) {
                JCMethodDecl method = method(ctx, ast, m.Modifiers(Flags.PUBLIC), ctx.toName("toBuilder"),
                        builderWithWildcards(ctx, ast, builderAncestors, builderName, typeParams),
                        List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil());
                ctx.addNullAnnotation(method, ast, true);
                ctx.injectMethod(td, method, ast);
            }
        }
    }

    /**
     * {@code public static abstract class FooBuilder<T, C extends Foo<T>, B extends FooBuilder<T, C, B>>}, extending
     * the superclass's builder when the class extends another.
     */
    private static JCClassDecl generateBuilderAbstractClass(LombokContext ctx, JCAnnotation source, JCClassDecl td,
                                                            java.util.List<JCTree> parentAncestors, Name builderName,
                                                            List<JCTypeParameter> typeParams,
                                                            @Nullable JCExpression superclassBuilderClass,
                                                            List<JCExpression> superclassTypeParams,
                                                            String classGenericName, String builderGenericName) {
        TreeMaker m = ctx.maker(source);
        java.util.List<JCTree> builderAncestors = append(parentAncestors, td);
        ListBuffer<JCTypeParameter> allTypeParams = new ListBuffer<>();
        allTypeParams.appendList(ctx.copyTypeParameters(source, typeParams));
        JCExpression annotatedClass = selfReference(ctx, source, td, parentAncestors);
        allTypeParams.append(ctx.generated(m.TypeParameter(ctx.toName(classGenericName), List.of(annotatedClass)), source));

        ListBuffer<JCExpression> typeArgsForBuilder = typeParamExpressions(ctx, source, typeParams);
        typeArgsForBuilder.append(ctx.generated(m.Ident(ctx.toName(classGenericName)), source));
        typeArgsForBuilder.append(ctx.generated(m.Ident(ctx.toName(builderGenericName)), source));
        JCExpression bound = ctx.generated(m.TypeApply(typeReference(ctx, source, builderAncestors, builderName, false,
                List.<JCTypeParameter>nil()), typeArgsForBuilder.toList()), source);
        allTypeParams.append(ctx.generated(m.TypeParameter(ctx.toName(builderGenericName), List.of(bound)), source));

        JCExpression extending = null;
        if (superclassBuilderClass != null) {
            ListBuffer<JCExpression> superArgs = typeParamExpressions(ctx, source, superclassTypeParams);
            superArgs.append(ctx.generated(m.Ident(ctx.toName(classGenericName)), source));
            superArgs.append(ctx.generated(m.Ident(ctx.toName(builderGenericName)), source));
            extending = ctx.generated(m.TypeApply(superclassBuilderClass, superArgs.toList()), source);
        }

        JCClassDecl builder = ctx.generated(m.ClassDef(m.Modifiers(Flags.STATIC | Flags.ABSTRACT | Flags.PUBLIC), builderName,
                allTypeParams.toList(), extending, List.<JCExpression>nil(), List.<JCTree>nil()), source);
        ctx.injectType(td, builder, source);
        return builder;
    }

    /**
     * {@code private static final class FooBuilderImpl<T> extends FooBuilder<T, Foo<T>, FooBuilderImpl<T>>}.
     */
    private static JCClassDecl generateBuilderImplClass(LombokContext ctx, JCAnnotation source, JCClassDecl td,
                                                        java.util.List<JCTree> parentAncestors, Name builderName,
                                                        Name builderImplName, List<JCTypeParameter> typeParams) {
        TreeMaker m = ctx.maker(source);
        java.util.List<JCTree> builderAncestors = append(parentAncestors, td);
        ListBuffer<JCExpression> typeArgs = typeParamExpressions(ctx, source, typeParams);
        typeArgs.append(selfReference(ctx, source, td, parentAncestors));
        typeArgs.append(typeReference(ctx, source, builderAncestors, builderImplName, false, typeParams));
        JCExpression extending = ctx.generated(m.TypeApply(typeReference(ctx, source, builderAncestors, builderName, false,
                List.<JCTypeParameter>nil()), typeArgs.toList()), source);
        JCClassDecl impl = ctx.generated(m.ClassDef(m.Modifiers(Flags.STATIC | Flags.PRIVATE | Flags.FINAL), builderImplName,
                ctx.copyTypeParameters(source, typeParams), extending, List.<JCExpression>nil(), List.<JCTree>nil()), source);
        ctx.injectType(td, impl, source);
        return impl;
    }

    /**
     * {@code FooBuilder<T, ?, ?>}.
     */
    private static JCExpression builderWithWildcards(LombokContext ctx, JCTree source, java.util.List<JCTree> builderAncestors,
                                                     Name builderName, List<JCTypeParameter> typeParams) {
        ListBuffer<JCExpression> args = typeParamExpressions(ctx, source, typeParams);
        args.append(ctx.wildcard(source, BoundKind.UNBOUND, null));
        args.append(ctx.wildcard(source, BoundKind.UNBOUND, null));
        return ctx.generated(ctx.maker(source).TypeApply(typeReference(ctx, source, builderAncestors, builderName, false,
                List.<JCTypeParameter>nil()), args.toList()), source);
    }

    private static JCMethodDecl abstractMethod(LombokContext ctx, JCTree source, JCModifiers mods, Name name, JCExpression returnType) {
        return ctx.generated(ctx.maker(source).MethodDef(mods, name, returnType, List.<JCTypeParameter>nil(),
                List.<JCVariableDecl>nil(), List.<JCExpression>nil(), null, null), source);
    }

    /**
     * {@code getTypeParamExpressions}: type arguments naming the type parameters, or copying the type arguments.
     */
    private static ListBuffer<JCExpression> typeParamExpressions(LombokContext ctx, JCTree source, List<? extends JCTree> typeParams) {
        TreeMaker m = ctx.maker(source);
        ListBuffer<JCExpression> args = new ListBuffer<>();
        for (JCTree typeParam : typeParams) {
            if (typeParam instanceof JCTypeParameter) {
                args.append(ctx.generated(m.Ident(((JCTypeParameter) typeParam).name), source));
            } else if (typeParam instanceof JCIdent || typeParam instanceof JCFieldAccess ||
                       typeParam instanceof JCTypeApply || typeParam instanceof JCArrayTypeTree ||
                       typeParam instanceof JCAnnotatedType) {
                args.append(ctx.cloneType(source, (JCExpression) typeParam));
            }
        }
        return args;
    }

    private static Set<String> gatherUsedTypeNames(List<JCTypeParameter> typeParams, JCClassDecl td) {
        Set<String> usedNames = new HashSet<>();
        for (JCTypeParameter typeParam : typeParams) {
            usedNames.add(typeParam.name.toString());
        }
        usedNames.add(td.name.toString());
        for (JCTree member : td.defs) {
            if (member instanceof JCVariableDecl && ((JCVariableDecl) member).vartype instanceof JCIdent) {
                usedNames.add(((JCIdent) ((JCVariableDecl) member).vartype).name.toString());
            }
        }
        addFirstToken(usedNames, td.extending);
        for (JCExpression impl : td.implementing) {
            addFirstToken(usedNames, impl);
        }
        return usedNames;
    }

    private static void addFirstToken(Set<String> usedNames, @Nullable JCTree type) {
        if (type == null) {
            return;
        }
        if (type instanceof JCTypeApply) {
            type = ((JCTypeApply) type).clazz;
        }
        while (type instanceof JCFieldAccess && ((JCFieldAccess) type).selected != null) {
            type = ((JCFieldAccess) type).selected;
        }
        usedNames.add(type.toString());
    }

    private static String generateNonclashingNameFor(String name, Set<String> used) {
        if (!used.contains(name)) {
            return name;
        }
        int counter = 2;
        while (used.contains(name + counter)) {
            counter++;
        }
        return name + counter;
    }

    /**
     * Whether the user wrote a constructor that takes the builder, as Lombok's {@code constructorExists} decides it.
     */
    private static boolean builderConstructorExists(LombokContext ctx, JCClassDecl type, String builderClassName) {
        String wanted = String.format("%s<?, ?>", builderClassName);
        for (JCTree def : type.defs) {
            if (def instanceof JCMethodDecl) {
                JCMethodDecl md = (JCMethodDecl) def;
                if (ctx.isTolerate(md)) {
                    continue;
                }
                if (md.name.contentEquals("<init>") && md.params != null && md.params.length() == 1) {
                    String typeName = md.params.get(0).vartype.toString();
                    int lastIndexOfDot = typeName.lastIndexOf('.');
                    if (lastIndexOfDot >= 0) {
                        typeName = typeName.substring(lastIndexOfDot + 1);
                    }
                    if (wanted.equals(typeName)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
