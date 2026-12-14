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
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleConstructor}.
 */
public class HandleConstructor extends LombokHandler {
    private static final String NO_ARGS = "lombok.NoArgsConstructor";
    private static final String REQUIRED_ARGS = "lombok.RequiredArgsConstructor";
    private static final String ALL_ARGS = "lombok.AllArgsConstructor";

    @Override
    public Collection<String> annotations() {
        return Arrays.asList(NO_ARGS, REQUIRED_ARGS, ALL_ARGS);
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
        JCClassDecl type = (JCClassDecl) node.getTarget();
        JCAnnotation source = node.getAnnotation();
        String name = node.getFqn().substring("lombok.".length());
        if (!isClassOrEnum(type)) {
            ctx.addError(source, name + " is only supported on a class or an enum.");
            return;
        }
        List<JCAnnotation> onConstructor = OnX.unbox(ctx, source, "onConstructor", "@" + name + "(onConstructor");
        AccessLevel level = ctx.accessLevel(source, "access", AccessLevel.PUBLIC);
        if (level == AccessLevel.NONE) {
            return;
        }
        String staticName = ctx.stringAttribute(source, "staticName", "");
        java.util.List<JCVariableDecl> fields;
        boolean force = false;
        switch (node.getFqn()) {
            case NO_ARGS:
                fields = new ArrayList<>();
                force = ctx.booleanAttribute(source, "force", false);
                break;
            case REQUIRED_ARGS:
                fields = findRequiredFields(ctx, type);
                break;
            default:
                fields = findAllFields(ctx, type, false);
                break;
        }
        generate(ctx, type, node.getAncestors(), source, level, onConstructor, fields, force, staticName,
                SkipIfConstructorExists.NO, false);
    }

    static boolean isClassOrEnum(JCClassDecl type) {
        return (type.mods.flags & (Flags.INTERFACE | Flags.ANNOTATION)) == 0 && !LombokContext.isRecord(type);
    }

    /**
     * Lombok's {@code HandleConstructor.SkipIfConstructorExists}.
     */
    public enum SkipIfConstructorExists {
        YES, NO, I_AM_BUILDER
    }

    /**
     * Lombok's {@code HandleConstructor.generateRequiredArgsConstructor}, as {@code @Data} asks for.
     */
    public static void generateRequiredArgsConstructor(LombokContext ctx, JCClassDecl type, JCAnnotation source,
                                                       AccessLevel level, @Nullable String staticName,
                                                       SkipIfConstructorExists skipIfConstructorExists) {
        generateConstructor(ctx, type, source, level, findRequiredFields(ctx, type), false, staticName, skipIfConstructorExists);
    }

    /**
     * Lombok's {@code HandleConstructor.generateAllArgsConstructor}, as {@code @Value} asks for.
     */
    public static void generateAllArgsConstructor(LombokContext ctx, JCClassDecl type, JCAnnotation source,
                                                  AccessLevel level, @Nullable String staticName,
                                                  SkipIfConstructorExists skipIfConstructorExists) {
        generateConstructor(ctx, type, source, level, findAllFields(ctx, type, false), false, staticName, skipIfConstructorExists);
    }

    /**
     * Lombok's {@code HandleConstructor.generateConstructor}, which {@code @Builder} also uses with
     * {@link SkipIfConstructorExists#I_AM_BUILDER}.
     */
    public static void generateConstructor(LombokContext ctx, JCClassDecl type, JCAnnotation source, AccessLevel level,
                                           java.util.List<JCVariableDecl> fields, boolean allToDefault,
                                           @Nullable String staticName, SkipIfConstructorExists skipIfConstructorExists) {
        generate(ctx, type, TypeHandlerSupport.ancestors(ctx, type), source, level, List.<JCAnnotation>nil(), fields,
                allToDefault, staticName, skipIfConstructorExists, false);
    }

    /**
     * Lombok's {@code HandleConstructor.generateExtraNoArgsConstructor}, which {@code @Data} and {@code @Value} ask
     * for: a private no-args constructor when {@code lombok.noArgsConstructor.extraPrivate} is set.
     */
    public static void generateExtraNoArgsConstructor(LombokContext ctx, JCClassDecl type, JCAnnotation source) {
        if (!TypeHandlerSupport.isDirectDescendantOfObject(type)) {
            return;
        }
        if (!ctx.getConfig().getBoolean("lombok.noArgsConstructor.extraPrivate", false)) {
            return;
        }
        generate(ctx, type, TypeHandlerSupport.ancestors(ctx, type), source, AccessLevel.PRIVATE,
                List.<JCAnnotation>nil(), new ArrayList<JCVariableDecl>(), true, null, SkipIfConstructorExists.NO, true);
    }

    /**
     * @param onConstructor the annotations {@code onConstructor} names, for the constructor
     */
    private static void generate(LombokContext ctx, JCClassDecl type, java.util.List<JCTree> typeAncestors,
                                 JCAnnotation source, AccessLevel level, List<JCAnnotation> onConstructor,
                                 java.util.List<JCVariableDecl> fields,
                                 boolean allToDefault, @Nullable String staticName,
                                 SkipIfConstructorExists skipIfConstructorExists, boolean noArgs) {
        boolean staticConstrRequired = staticName != null && !staticName.isEmpty();

        if (skipIfConstructorExists != SkipIfConstructorExists.NO) {
            for (JCAnnotation annotation : type.mods.annotations) {
                boolean skipGeneration = ctx.typeMatches(NO_ARGS, annotation.annotationType) ||
                                         ctx.typeMatches(ALL_ARGS, annotation.annotationType) ||
                                         ctx.typeMatches(REQUIRED_ARGS, annotation.annotationType);
                if (!skipGeneration && skipIfConstructorExists == SkipIfConstructorExists.YES) {
                    skipGeneration = ctx.typeMatches("lombok.Builder", annotation.annotationType);
                }
                if (skipGeneration) {
                    return;
                }
            }
        }

        if (noArgs && noArgsConstructorExists(ctx, type)) {
            return;
        }

        if (!(skipIfConstructorExists != SkipIfConstructorExists.NO && ctx.constructorExists(type) != MemberExists.NOT_EXISTS)) {
            JCMethodDecl constr = createConstructor(ctx, type, typeAncestors, staticConstrRequired ? AccessLevel.PRIVATE : level,
                    onConstructor, fields, allToDefault, source);
            ctx.injectMethod(type, constr, source);
        }
        if (staticConstrRequired) {
            JCMethodDecl staticConstr = createStaticConstructor(ctx, type, typeAncestors, staticName, level,
                    allToDefault ? new ArrayList<JCVariableDecl>() : fields, source);
            ctx.injectMethod(type, staticConstr, source);
        }
    }

    private static boolean noArgsConstructorExists(LombokContext ctx, JCClassDecl type) {
        for (JCTree def : type.defs) {
            if (def instanceof JCMethodDecl) {
                JCMethodDecl md = (JCMethodDecl) def;
                if (md.name.contentEquals("<init>") && md.params.isEmpty()) {
                    return true;
                }
            }
        }
        for (JCAnnotation annotation : type.mods.annotations) {
            if (ctx.typeMatches(NO_ARGS, annotation.annotationType)) {
                return true;
            }
            if (ctx.typeMatches(REQUIRED_ARGS, annotation.annotationType) && findRequiredFields(ctx, type).isEmpty()) {
                return true;
            }
            if (ctx.typeMatches(ALL_ARGS, annotation.annotationType) && findAllFields(ctx, type, false).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code lombok.anyConstructor.addConstructorProperties} asks for {@code @java.beans.ConstructorProperties}.
     */
    static boolean addConstructorProperties(LombokContext ctx) {
        Boolean v = ctx.getConfig().getBoolean("lombok.anyConstructor.addConstructorProperties");
        if (v != null) {
            return v;
        }
        return Boolean.FALSE.equals(ctx.getConfig().getBoolean("lombok.anyConstructor.suppressConstructorProperties"));
    }

    static void addConstructorPropertiesAnnotation(LombokContext ctx, JCModifiers mods, JCTree source,
                                                   java.util.List<String> names) {
        if (names.isEmpty()) {
            return;
        }
        TreeMaker m = ctx.maker(source);
        ListBuffer<JCExpression> literals = new ListBuffer<>();
        for (String name : names) {
            literals.append(m.Literal(name));
        }
        JCExpression array = m.NewArray(null, List.<JCExpression>nil(), literals.toList());
        JCAnnotation annotation = m.Annotation(ctx.typeRef(source, "java.beans.ConstructorProperties"), List.of(array));
        mods.annotations = mods.annotations.append(ctx.generated(annotation, source));
    }

    private static JCMethodDecl createConstructor(LombokContext ctx, JCClassDecl type, java.util.List<JCTree> typeAncestors,
                                                  AccessLevel level, List<JCAnnotation> onConstructor,
                                                  java.util.List<JCVariableDecl> fieldsToParam,
                                                  boolean forceDefaults, JCAnnotation source) {
        TreeMaker m = ctx.maker(source);
        if (LombokContext.isEnum(type)) {
            level = AccessLevel.PRIVATE;
        }
        java.util.List<JCTree> fieldAncestors = new ArrayList<>(typeAncestors);
        fieldAncestors.add(type);

        ListBuffer<JCStatement> assigns = new ListBuffer<>();
        ListBuffer<JCVariableDecl> params = new ListBuffer<>();
        java.util.List<String> paramNames = new ArrayList<>();
        for (JCVariableDecl field : fieldsToParam) {
            Name fieldName = TypeHandlerSupport.removePrefixFromField(ctx, field, fieldAncestors);
            paramNames.add(fieldName.toString());
            List<JCAnnotation> copyable = ctx.findCopyableAnnotations(source, field);
            JCVariableDecl param = m.VarDef(m.Modifiers(Flags.PARAMETER, copyable), fieldName,
                    ctx.cloneType(source, field.vartype), null);
            params.append(param);
            assigns.append(m.Exec(m.Assign(m.Select(m.Ident(ctx.toName("this")), field.name), m.Ident(fieldName))));
        }
        if (forceDefaults) {
            for (JCVariableDecl field : fieldsNeedingExplicitDefaults(ctx, type, fieldsToParam)) {
                assigns.append(m.Exec(m.Assign(m.Select(m.Ident(ctx.toName("this")), field.name),
                        defaultExpr(m, field.vartype))));
            }
        }
        for (JCVariableDecl field : fieldsNeedingBuilderDefaults(ctx, type, fieldsToParam)) {
            // this.x = Type.$default$x(), as Lombok assigns a @Builder.Default field a constructor leaves out
            Name fieldName = TypeHandlerSupport.removePrefixFromField(ctx, field, fieldAncestors);
            JCExpression provider = m.Select(m.Ident(type.name), ctx.toName("$default$" + fieldName));
            assigns.append(m.Exec(m.Assign(m.Select(m.Ident(ctx.toName("this")), field.name),
                    m.Apply(List.<JCExpression>nil(), provider, List.<JCExpression>nil()))));
        }

        JCModifiers mods = m.Modifiers(level.toFlags(), TypeHandlerSupport.checkerAnnotation(ctx, source,
                TypeHandlerSupport.checkerFrameworkVersion(ctx) > 0, TypeHandlerSupport.CHECKER_SIDE_EFFECT_FREE));
        if (!fieldsToParam.isEmpty() && addConstructorProperties(ctx) && !TypeHandlerSupport.isLocalType(typeAncestors)) {
            addConstructorPropertiesAnnotation(ctx, mods, source, paramNames);
        }
        mods.annotations = mods.annotations.appendList(ctx.copyAnnotations(source, onConstructor));
        // Lombok's body also null-checks @NonNull parameters, which nothing in the declarations depends on
        JCMethodDecl constructor = m.MethodDef(mods, ctx.toName("<init>"), null, List.<JCTypeParameter>nil(),
                params.toList(), List.<JCExpression>nil(), m.Block(0L, assigns.toList()), null);
        return ctx.generated(constructor, source);
    }

    private static java.util.List<JCVariableDecl> fieldsNeedingBuilderDefaults(LombokContext ctx, JCClassDecl type,
                                                                              java.util.List<JCVariableDecl> fieldsToParam) {
        java.util.List<JCVariableDecl> out = new ArrayList<>();
        for (JCVariableDecl field : ctx.fields(type)) {
            if ((field.mods.flags & Flags.STATIC) != 0 || containsIdentity(fieldsToParam, field)) {
                continue;
            }
            if (ctx.hasAnnotation(field.mods, "lombok.Builder.Default")) {
                out.add(field);
            }
        }
        return out;
    }

    private static java.util.List<JCVariableDecl> fieldsNeedingExplicitDefaults(LombokContext ctx, JCClassDecl type,
                                                                               java.util.List<JCVariableDecl> fieldsToParam) {
        java.util.List<JCVariableDecl> out = new ArrayList<>();
        for (JCVariableDecl field : ctx.fields(type)) {
            if (field.init != null || (field.mods.flags & Flags.FINAL) == 0 || (field.mods.flags & Flags.STATIC) != 0) {
                continue;
            }
            if (containsIdentity(fieldsToParam, field) || ctx.hasAnnotation(field.mods, "lombok.Builder.Default")) {
                continue;
            }
            out.add(field);
        }
        return out;
    }

    private static boolean containsIdentity(java.util.List<JCVariableDecl> list, JCVariableDecl item) {
        for (JCVariableDecl v : list) {
            if (v == item) {
                return true;
            }
        }
        return false;
    }

    private static JCExpression defaultExpr(TreeMaker m, JCExpression type) {
        if (type instanceof JCPrimitiveTypeTree) {
            switch (((JCPrimitiveTypeTree) type).getPrimitiveTypeKind()) {
                case BOOLEAN:
                    return m.Literal(TypeTag.BOOLEAN, 0);
                case CHAR:
                    return m.Literal(TypeTag.CHAR, 0);
                case LONG:
                    return m.Literal(TypeTag.LONG, 0L);
                case FLOAT:
                    return m.Literal(TypeTag.FLOAT, 0F);
                case DOUBLE:
                    return m.Literal(TypeTag.DOUBLE, 0D);
                default:
                    return m.Literal(TypeTag.INT, 0);
            }
        }
        return m.Literal(TypeTag.BOT, null);
    }

    private static JCMethodDecl createStaticConstructor(LombokContext ctx, JCClassDecl type, java.util.List<JCTree> typeAncestors,
                                                        String name, AccessLevel level, java.util.List<JCVariableDecl> fields,
                                                        JCAnnotation source) {
        TreeMaker m = ctx.maker(source);
        java.util.List<JCTree> fieldAncestors = new ArrayList<>(typeAncestors);
        fieldAncestors.add(type);

        ListBuffer<JCTypeParameter> typeParams = new ListBuffer<>();
        for (JCTypeParameter param : type.typarams) {
            ListBuffer<JCExpression> bounds = new ListBuffer<>();
            for (JCExpression bound : param.bounds) {
                bounds.append(ctx.cloneType(source, bound));
            }
            typeParams.append(m.TypeParameter(param.name, bounds.toList()));
        }
        JCExpression returnType = TypeHandlerSupport.namePlusTypeParams(ctx, source, type, typeAncestors, type.typarams);
        if (TypeHandlerSupport.checkerFrameworkVersion(ctx) > 2899) {
            returnType = m.AnnotatedType(TypeHandlerSupport.checkerAnnotation(ctx, source, true,
                    TypeHandlerSupport.CHECKER_UNIQUE), returnType);
        }

        ListBuffer<JCVariableDecl> params = new ListBuffer<>();
        for (JCVariableDecl field : fields) {
            Name fieldName = TypeHandlerSupport.removePrefixFromField(ctx, field, fieldAncestors);
            List<JCAnnotation> copyable = ctx.findCopyableAnnotations(source, field);
            params.append(m.VarDef(m.Modifiers(Flags.PARAMETER, copyable), fieldName, ctx.cloneType(source, field.vartype), null));
        }
        JCModifiers mods = m.Modifiers(Flags.STATIC | level.toFlags(), TypeHandlerSupport.checkerAnnotation(ctx, source,
                TypeHandlerSupport.checkerFrameworkVersion(ctx) > 0, TypeHandlerSupport.CHECKER_SIDE_EFFECT_FREE));
        JCMethodDecl method = m.MethodDef(mods, ctx.toName(name), returnType, typeParams.toList(), params.toList(),
                List.<JCExpression>nil(), ctx.stubBody(source), null);
        ctx.generated(method, source);
        ctx.addNullAnnotation(method, source, true);
        return method;
    }

    /**
     * Lombok's {@code HandleConstructor.findRequiredFields}: the final fields without an initializer and the
     * {@code @NonNull} ones without one, leaving out static fields and those whose name starts with {@code $}.
     */
    public static java.util.List<JCVariableDecl> findRequiredFields(LombokContext ctx, JCClassDecl type) {
        java.util.List<JCVariableDecl> fields = new ArrayList<>();
        for (JCVariableDecl field : ctx.fields(type)) {
            if (field.name.toString().startsWith("$") || (field.mods.flags & Flags.STATIC) != 0) {
                continue;
            }
            boolean isFinal = (field.mods.flags & Flags.FINAL) != 0;
            if ((isFinal || ctx.hasNonNullAnnotations(field)) && field.init == null) {
                fields.add(field);
            }
        }
        return fields;
    }

    /**
     * Lombok's {@code HandleConstructor.findAllFields}.
     */
    public static java.util.List<JCVariableDecl> findAllFields(LombokContext ctx, JCClassDecl type, boolean evenFinalInitialized) {
        java.util.List<JCVariableDecl> fields = new ArrayList<>();
        for (JCVariableDecl field : ctx.fields(type)) {
            if (field.name.toString().startsWith("$") || (field.mods.flags & Flags.STATIC) != 0) {
                continue;
            }
            boolean isFinal = (field.mods.flags & Flags.FINAL) != 0;
            if (evenFinalInitialized || !isFinal || field.init == null) {
                fields.add(field);
            }
        }
        return fields;
    }
}
