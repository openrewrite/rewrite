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

import com.sun.source.tree.Tree;
import com.sun.tools.javac.code.BoundKind;
import com.sun.tools.javac.code.Flags;
import com.sun.tools.javac.code.TypeTag;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.List;
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.function.Supplier;

/**
 * What {@link HandleBuilder} and {@link HandleSuperBuilder} share: the builder's field data, the ports of Lombok's
 * {@code JavacSingularsRecipes} and its singularizers (declarations only), {@code Singulars.autoSingularize}, and the
 * naming helpers of {@code HandlerUtil} and {@code JavacHandlerUtil} that builders use.
 */
final class BuilderSupport {
    static final String BUILDER = "lombok.Builder";
    static final String BUILDER_DEFAULT = "lombok.Builder.Default";
    static final String OBTAIN_VIA = "lombok.Builder.ObtainVia";
    static final String SINGULAR = "lombok.Singular";
    static final String ACCESSORS = "lombok.experimental.Accessors";
    static final String NON_FINAL = "lombok.experimental.NonFinal";

    private BuilderSupport() {
    }

    /**
     * Lombok's {@code BuilderFieldData}.
     */
    static final class FieldData {
        final JCVariableDecl original;
        final java.util.List<JCTree> originalAncestors;
        Name rawName;
        Name name;
        Name builderFieldName;
        @Nullable Name nameOfDefaultProvider;
        @Nullable Name nameOfSetFlag;
        JCExpression type;
        List<JCAnnotation> annotations = List.nil();
        @Nullable SingularData singularData;
        @Nullable JCAnnotation obtainVia;
        final java.util.List<JCVariableDecl> createdFields = new ArrayList<>();

        FieldData(JCVariableDecl original, java.util.List<JCTree> originalAncestors) {
            this.original = original;
            this.originalAncestors = originalAncestors;
            this.rawName = original.name;
            this.name = original.name;
            this.builderFieldName = original.name;
            this.type = original.vartype;
        }
    }

    // ------------------------------------------------------------------------------------------------------------
    // Naming
    // ------------------------------------------------------------------------------------------------------------

    /**
     * {@code HandlerUtil.buildAccessorName}, with {@code lombok.accessors.capitalization}.
     */
    static String buildAccessorName(LombokContext ctx, String prefix, String suffix) {
        if (suffix.isEmpty()) {
            return prefix;
        }
        if (prefix.isEmpty()) {
            return suffix;
        }
        String strategy = ctx.getConfig().get("lombok.accessors.capitalization");
        boolean beanspec = strategy != null && "beanspec".equalsIgnoreCase(strategy.trim());
        return new StringBuilder(prefix).append(capitalize(suffix, beanspec)).toString();
    }

    private static String capitalize(String in, boolean beanspec) {
        if (in.isEmpty()) {
            return in;
        }
        char first = in.charAt(0);
        if (!Character.isLowerCase(first)) {
            return in;
        }
        boolean useUpperCase;
        if (beanspec) {
            if (in.length() > 1 && Character.isUpperCase(in.charAt(1))) {
                return in;
            }
            useUpperCase = in.length() > 2 && Character.isTitleCase(in.charAt(1));
        } else {
            useUpperCase = in.length() > 2 && (Character.isTitleCase(in.charAt(1)) || Character.isUpperCase(in.charAt(1)));
        }
        return new StringBuilder().append(useUpperCase ? Character.toUpperCase(first) : Character.toTitleCase(first))
                .append(in.substring(1)).toString();
    }

    /**
     * {@code JavacHandlerUtil.removePrefixFromField}: the field's name without the prefix {@code @Accessors(prefix)}
     * or {@code lombok.accessors.prefix} names.
     */
    static Name removePrefixFromField(LombokContext ctx, JCVariableDecl field, java.util.List<JCTree> ancestors) {
        java.util.List<String> prefixes = null;
        JCAnnotation accessors = ctx.findAnnotation(field.mods, ACCESSORS);
        if (accessors != null) {
            if (ctx.isExplicit(accessors, "prefix")) {
                prefixes = ctx.stringArrayAttribute(accessors, "prefix");
            }
        } else {
            for (int i = ancestors.size() - 1; i >= 0; i--) {
                JCTree up = ancestors.get(i);
                JCModifiers mods = up instanceof JCClassDecl ? ((JCClassDecl) up).mods :
                        up instanceof JCMethodDecl ? ((JCMethodDecl) up).mods : null;
                JCAnnotation a = ctx.findAnnotation(mods, ACCESSORS);
                if (a != null) {
                    if (ctx.isExplicit(a, "prefix")) {
                        prefixes = ctx.stringArrayAttribute(a, "prefix");
                    }
                    break;
                }
            }
        }
        if (prefixes == null) {
            prefixes = ctx.getConfig().getList("lombok.accessors.prefix");
        }
        if (!prefixes.isEmpty()) {
            String newName = removePrefix(field.name.toString(), prefixes);
            if (newName != null) {
                return ctx.toName(newName);
            }
        }
        return field.name;
    }

    private static @Nullable String removePrefix(String fieldName, java.util.List<String> prefixes) {
        outer:
        for (String prefix : prefixes) {
            if (prefix.isEmpty()) {
                return fieldName;
            }
            if (fieldName.length() <= prefix.length()) {
                continue;
            }
            for (int i = 0; i < prefix.length(); i++) {
                if (fieldName.charAt(i) != prefix.charAt(i)) {
                    continue outer;
                }
            }
            char followupChar = fieldName.charAt(prefix.length());
            if (Character.isLetter(prefix.charAt(prefix.length() - 1)) && Character.isLowerCase(followupChar)) {
                continue;
            }
            return new StringBuilder().append(Character.toLowerCase(followupChar))
                    .append(fieldName, prefix.length() + 1, fieldName.length()).toString();
        }
        return null;
    }

    /**
     * {@code JavacHandlerUtil.isFieldDeprecated}: {@code @Deprecated}, or {@code @deprecated} in its javadoc.
     */
    static boolean isDeprecated(LombokContext ctx, JCVariableDecl field) {
        if ((field.mods.flags & Flags.DEPRECATED) != 0) {
            return true;
        }
        for (JCAnnotation annotation : field.mods.annotations) {
            String name = annotation.annotationType.toString();
            if ("Deprecated".equals(name) || "java.lang.Deprecated".equals(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lombok's {@code checkName}: whether the name can be a Java identifier.
     */
    static boolean isValidName(String name) {
        if (name.isEmpty() || !Character.isJavaIdentifierStart(name.charAt(0))) {
            return false;
        }
        for (int i = 1; i < name.length(); i++) {
            if (!Character.isJavaIdentifierPart(name.charAt(i))) {
                return false;
            }
        }
        return !KEYWORDS.contains(name);
    }

    /**
     * Lombok's {@code checkName}, which reports what is wrong with the name.
     *
     * @param nameSpec the annotation attribute the name comes from, such as {@code builderMethodName}
     */
    static boolean checkName(LombokContext ctx, String nameSpec, String identifier, JCTree errorNode) {
        if (identifier.isEmpty()) {
            ctx.addError(errorNode, nameSpec + " cannot be the empty string.");
            return false;
        }
        if (!isValidName(identifier)) {
            ctx.addError(errorNode, nameSpec + " must be a valid java identifier.");
            return false;
        }
        return true;
    }

    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const", "continue",
            "default", "do", "double", "else", "enum", "extends", "false", "final", "finally", "float", "for", "goto",
            "if", "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "null", "package",
            "private", "protected", "public", "return", "short", "static", "strictfp", "super", "switch",
            "synchronized", "this", "throw", "throws", "transient", "true", "try", "void", "volatile", "while"));

    /**
     * {@code BuilderJob.getBuilderClassNameTemplate}.
     */
    static String builderClassNameTemplate(LombokContext ctx, @Nullable String override) {
        if (override != null && !override.isEmpty()) {
            return override;
        }
        String configured = ctx.getConfig().get("lombok.builder.className");
        if (configured != null && !configured.isEmpty()) {
            return configured;
        }
        return "*Builder";
    }

    static String replaceBuilderClassName(String name, String template) {
        if (template.indexOf('*') == -1) {
            return template;
        }
        return template.replace("*", name);
    }

    /**
     * {@code checkBuilderClassNameAnnotationConflict}: a builder can't be named for the annotation when the annotation
     * is written by its simple name.
     */
    static boolean builderClassNameConflicts(String annotationName, String builderClassName, JCAnnotation ast) {
        return annotationName.equals(builderClassName) && !(ast.annotationType instanceof JCFieldAccess);
    }

    /**
     * {@code checkBuilderClassNameAnnotationConflict}, which reports the conflict.
     *
     * @return whether the name is fine
     */
    static boolean checkBuilderClassNameAnnotationConflict(LombokContext ctx, String annotationName,
                                                           String qualifiedAnnotationName, String builderClassName,
                                                           JCAnnotation ast) {
        if (builderClassNameConflicts(annotationName, builderClassName, ast)) {
            ctx.addError(ast, String.format("builderClassName cannot be \"%s\" when using @%s; use @%s or choose " +
                                            "another builder class name.", builderClassName, annotationName,
                    qualifiedAnnotationName));
            return false;
        }
        return true;
    }

    /**
     * {@code JavacHandlerUtil.INVALID_ON_BUILDERS}: the annotations that generate methods, which Lombok rejects on a
     * builder class the user wrote.
     */
    private static final String[] INVALID_ON_BUILDERS = {
            "lombok.Getter", "lombok.Setter", "lombok.With", "lombok.experimental.Wither", "lombok.ToString",
            "lombok.EqualsAndHashCode", "lombok.RequiredArgsConstructor", "lombok.AllArgsConstructor",
            "lombok.NoArgsConstructor", "lombok.Data", "lombok.Value", "lombok.experimental.Value",
            "lombok.experimental.FieldDefaults"
    };

    /**
     * {@code JavacHandlerUtil.sanityCheckForMethodGeneratingAnnotationsOnBuilderClass}.
     */
    static void sanityCheckForMethodGeneratingAnnotationsOnBuilderClass(LombokContext ctx, JCClassDecl builderType,
                                                                       JCTree errorNode) {
        java.util.List<String> disallowed = new ArrayList<>();
        for (JCAnnotation annotation : builderType.mods.annotations) {
            for (String annType : INVALID_ON_BUILDERS) {
                if (ctx.typeMatches(annType, annotation.annotationType)) {
                    disallowed.add(annType.substring(annType.lastIndexOf('.') + 1));
                }
            }
        }
        if (disallowed.isEmpty()) {
            return;
        }
        if (disallowed.size() == 1) {
            ctx.addError(errorNode, "@" + disallowed.get(0) + " is not allowed on builder classes.");
            return;
        }
        StringBuilder out = new StringBuilder();
        for (String a : disallowed) {
            out.append('@').append(a).append(", ");
        }
        out.setLength(out.length() - 2);
        ctx.addError(errorNode, out.append(" are not allowed on builder classes.").toString());
    }

    // ------------------------------------------------------------------------------------------------------------
    // Types
    // ------------------------------------------------------------------------------------------------------------

    /**
     * {@code JavacNode.isStatic} for a type, given what directly encloses it.
     */
    static boolean isStaticType(JCClassDecl type, @Nullable JCTree directUp) {
        if ((type.mods.flags & (Flags.INTERFACE | Flags.ENUM)) != 0 || LombokContext.isRecord(type)) {
            return true;
        }
        if (directUp == null || directUp instanceof JCCompilationUnit) {
            return true;
        }
        if (!(directUp instanceof JCClassDecl)) {
            return LombokContext.isStatic(type.mods);
        }
        if ((((JCClassDecl) directUp).mods.flags & (Flags.INTERFACE | Flags.ENUM)) != 0) {
            return true;
        }
        return LombokContext.isStatic(type.mods);
    }

    static @Nullable JCTree last(java.util.List<JCTree> ancestors) {
        return ancestors.isEmpty() ? null : ancestors.get(ancestors.size() - 1);
    }

    /**
     * {@code JavacHandlerUtil.isStaticAllowed}.
     */
    static boolean isStaticAllowed(JCClassDecl type, java.util.List<JCTree> typeAncestors) {
        JCTree up = last(typeAncestors);
        return isStaticType(type, up) || up == null || up instanceof JCCompilationUnit || LombokContext.isRecord(type);
    }

    /**
     * {@code JavacHandlerUtil.namePlusTypeParamsToTypeReference}: a reference to the type of that name, qualified by
     * the types that enclose it, such as {@code Outer.Foo.FooBuilder<T>}.
     *
     * @param enclosing what encloses the named type, the compilation unit first and the direct parent last
     */
    static JCExpression typeReference(LombokContext ctx, JCTree source, java.util.List<JCTree> enclosing, Name typeName,
                                      boolean instance, List<JCTypeParameter> params) {
        TreeMaker m = ctx.maker(source);
        JCExpression r = null;
        JCTree parent = last(enclosing);
        if (parent instanceof JCClassDecl && ((JCClassDecl) parent).name.length() > 0) {
            JCClassDecl td = (JCClassDecl) parent;
            java.util.List<JCTree> outer = enclosing.subList(0, enclosing.size() - 1);
            boolean outerInstance = instance && !isStaticType(td, last(outer));
            List<JCTypeParameter> outerParams = instance ? td.typarams : List.<JCTypeParameter>nil();
            r = typeReference(ctx, source, outer, td.name, outerInstance, outerParams);
        }
        r = r == null ? m.Ident(typeName) : m.Select(r, typeName);
        if (!params.isEmpty()) {
            r = m.TypeApply(r, typeParameterNames(ctx, source, params));
        }
        return ctx.generated(r, source);
    }

    /**
     * A reference to the type itself with its type parameters, as {@code namePlusTypeParamsToTypeReference(type,
     * type.typarams)} and {@code cloneSelfType} make it.
     */
    static JCExpression selfReference(LombokContext ctx, JCTree source, JCClassDecl type, java.util.List<JCTree> typeAncestors) {
        return typeReference(ctx, source, typeAncestors, type.name, !isStaticType(type, last(typeAncestors)), type.typarams);
    }

    static List<JCExpression> typeParameterNames(LombokContext ctx, JCTree source, List<JCTypeParameter> params) {
        TreeMaker m = ctx.maker(source);
        ListBuffer<JCExpression> args = new ListBuffer<>();
        for (JCTypeParameter param : params) {
            args.append(ctx.generated(m.Ident(param.name), source));
        }
        return args.toList();
    }

    static java.util.List<JCTree> append(java.util.List<JCTree> ancestors, JCTree tree) {
        java.util.List<JCTree> path = new ArrayList<>(ancestors);
        path.add(tree);
        return path;
    }

    static @Nullable JCClassDecl findInnerClass(JCClassDecl parent, String name) {
        for (JCTree def : parent.defs) {
            if (def instanceof JCClassDecl && ((JCClassDecl) def).name.contentEquals(name)) {
                return (JCClassDecl) def;
            }
        }
        return null;
    }

    static JCExpression voidType(LombokContext ctx, JCTree source) {
        return ctx.primitive(source, TypeTag.VOID);
    }

    static JCVariableDecl param(LombokContext ctx, JCTree source, Name name, JCExpression type, List<JCAnnotation> annotations) {
        TreeMaker m = ctx.maker(source);
        return ctx.generated(m.VarDef(m.Modifiers(Flags.PARAMETER | Flags.FINAL, annotations), name, type, null), source);
    }

    static JCMethodDecl method(LombokContext ctx, JCTree source, JCModifiers mods, Name name, @Nullable JCExpression returnType,
                               List<JCTypeParameter> typeParams, List<JCVariableDecl> params, List<JCExpression> thrown) {
        TreeMaker m = ctx.maker(source);
        return ctx.generated(m.MethodDef(mods, name, returnType, typeParams, params, thrown, ctx.stubBody(source), null), source);
    }

    static JCAnnotation javaLangAnnotation(LombokContext ctx, JCTree source, String simpleName) {
        return ctx.generated(ctx.maker(source).Annotation(ctx.javaLangType(source, simpleName), List.<JCExpression>nil()), source);
    }

    /**
     * Copies of the thrown types of a method or constructor.
     */
    static List<JCExpression> cloneTypes(LombokContext ctx, JCTree source, List<JCExpression> types) {
        ListBuffer<JCExpression> copies = new ListBuffer<>();
        for (JCExpression type : types) {
            copies.append(ctx.cloneType(source, type));
        }
        return copies.toList();
    }

    // ------------------------------------------------------------------------------------------------------------
    // @Singular
    // ------------------------------------------------------------------------------------------------------------

    enum Singularizer {
        JAVA_LIST("add", 1, "java.util.Collection"),
        JAVA_SET("add", 1, "java.util.Collection"),
        JAVA_MAP("put", 2, "java.util.Map"),
        GUAVA_LIST_SET("add", 1, "java.lang.Iterable"),
        GUAVA_MAP("put", 2, "java.util.Map"),
        GUAVA_TABLE("put", 3, "com.google.common.collect.Table");

        final String addMethodName;
        final int typeArgumentsCount;
        final String pluralParamType;

        Singularizer(String addMethodName, int typeArgumentsCount, String pluralParamType) {
            this.addMethodName = addMethodName;
            this.typeArgumentsCount = typeArgumentsCount;
            this.pluralParamType = pluralParamType;
        }

        boolean isGuava() {
            return this == GUAVA_LIST_SET || this == GUAVA_MAP || this == GUAVA_TABLE;
        }

        Singularizer guavaInstead() {
            switch (this) {
                case JAVA_LIST:
                case JAVA_SET:
                    return GUAVA_LIST_SET;
                case JAVA_MAP:
                    return GUAVA_MAP;
                default:
                    return this;
            }
        }

        String[] argumentSuffixes() {
            switch (this) {
                case GUAVA_MAP:
                    return new String[]{"key", "value"};
                case GUAVA_TABLE:
                    return new String[]{"rowKey", "columnKey", "value"};
                default:
                    return new String[]{""};
            }
        }
    }

    private static final Map<String, String> SINGULARIZABLE = new HashMap<>();
    private static final Map<String, Singularizer> SINGULARIZERS = new HashMap<>();
    private static final Map<String, String> GUAVA_TYPES = new HashMap<>();

    static {
        register(Singularizer.JAVA_LIST, "java.util.List", "java.util.Collection", "java.lang.Iterable");
        register(Singularizer.JAVA_SET, "java.util.Set", "java.util.SortedSet", "java.util.NavigableSet");
        register(Singularizer.JAVA_MAP, "java.util.Map", "java.util.SortedMap", "java.util.NavigableMap");
        register(Singularizer.GUAVA_LIST_SET, "com.google.common.collect.ImmutableCollection",
                "com.google.common.collect.ImmutableList", "com.google.common.collect.ImmutableSet",
                "com.google.common.collect.ImmutableSortedSet");
        register(Singularizer.GUAVA_MAP, "com.google.common.collect.ImmutableMap",
                "com.google.common.collect.ImmutableBiMap", "com.google.common.collect.ImmutableSortedMap");
        register(Singularizer.GUAVA_TABLE, "com.google.common.collect.ImmutableTable");

        GUAVA_TYPES.put("java.util.NavigableSet", "ImmutableSortedSet");
        GUAVA_TYPES.put("java.util.NavigableMap", "ImmutableSortedMap");
        GUAVA_TYPES.put("java.util.SortedSet", "ImmutableSortedSet");
        GUAVA_TYPES.put("java.util.SortedMap", "ImmutableSortedMap");
        GUAVA_TYPES.put("java.util.Set", "ImmutableSet");
        GUAVA_TYPES.put("java.util.Map", "ImmutableMap");
        GUAVA_TYPES.put("java.util.Collection", "ImmutableList");
        GUAVA_TYPES.put("java.util.List", "ImmutableList");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableSet", "ImmutableSet");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableSortedSet", "ImmutableSortedSet");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableMap", "ImmutableMap");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableBiMap", "ImmutableBiMap");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableSortedMap", "ImmutableSortedMap");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableList", "ImmutableList");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableCollection", "ImmutableList");
        GUAVA_TYPES.put("com.google.common.collect.ImmutableTable", "ImmutableTable");
    }

    private static void register(Singularizer singularizer, String... fqns) {
        for (String fqn : fqns) {
            SINGULARIZABLE.put(fqn, fqn);
            SINGULARIZABLE.put(fqn.substring(fqn.lastIndexOf('.') + 1), fqn);
            SINGULARIZERS.put(fqn, singularizer);
        }
    }

    /**
     * Lombok's {@code SingularData}.
     */
    static final class SingularData {
        final Name singularName;
        final Name pluralName;
        final List<JCExpression> typeArgs;
        final String targetFqn;
        final Singularizer singularizer;
        final boolean ignoreNullCollections;
        final String setterPrefix;
        final JCVariableDecl original;

        SingularData(Name singularName, Name pluralName, List<JCExpression> typeArgs, String targetFqn,
                     Singularizer singularizer, boolean ignoreNullCollections, String setterPrefix, JCVariableDecl original) {
            this.singularName = singularName;
            this.pluralName = pluralName;
            this.typeArgs = typeArgs;
            this.targetFqn = targetFqn;
            this.singularizer = singularizer;
            this.ignoreNullCollections = ignoreNullCollections;
            this.setterPrefix = setterPrefix;
            this.original = original;
        }

        String guavaTypeName() {
            String name = GUAVA_TYPES.get(targetFqn);
            return name == null ? "ImmutableList" : name;
        }
    }

    /**
     * {@code HandleBuilder.getSingularData}: what {@code @Singular} on the field or parameter asks for, or
     * {@code null} when it has none, or when Lombok can't singularize its type.
     */
    static @Nullable SingularData singularData(LombokContext ctx, JCVariableDecl node, boolean isField,
                                               java.util.List<JCTree> ancestors, String setterPrefix) {
        JCAnnotation singular = ctx.findAnnotation(node.mods, SINGULAR);
        if (singular == null) {
            return null;
        }
        Name pluralName = isField ? removePrefixFromField(ctx, node, ancestors) : node.name;
        String explicitSingular = ctx.stringAttribute(singular, "value", "");
        if (explicitSingular == null || explicitSingular.isEmpty()) {
            Boolean auto = ctx.getConfig().getBoolean("lombok.singular.auto");
            if (Boolean.FALSE.equals(auto)) {
                ctx.addError(node, "The singular must be specified explicitly (e.g. @Singular(\"task\")) because auto " +
                                   "singularization is disabled.");
                explicitSingular = pluralName.toString();
            } else {
                explicitSingular = autoSingularize(pluralName.toString());
                if (explicitSingular == null) {
                    ctx.addError(node, "Can't singularize this name; please specify the singular explicitly (i.e. " +
                                       "@Singular(\"sheep\"))");
                    explicitSingular = pluralName.toString();
                }
            }
        }
        Name singularName = ctx.toName(explicitSingular);

        JCExpression type = node.vartype;
        List<JCExpression> typeArgs = List.nil();
        if (type instanceof JCTypeApply) {
            typeArgs = ((JCTypeApply) type).arguments;
            type = ((JCTypeApply) type).clazz;
        }
        if (type == null) {
            return null;
        }
        String targetFqn = SINGULARIZABLE.get(type.toString());
        if (targetFqn == null) {
            ctx.addError(node, "Lombok does not know how to create the singular-form builder methods for type '" +
                               type + "'; they won't be generated.");
            return null;
        }
        Singularizer singularizer = SINGULARIZERS.get(targetFqn);
        if (ctx.getConfig().getBoolean("lombok.singular.useGuava", false)) {
            singularizer = singularizer.guavaInstead();
        }
        boolean ignoreNullCollections = ctx.booleanAttribute(singular, "ignoreNullCollections", false);
        return new SingularData(singularName, pluralName, typeArgs, targetFqn, singularizer, ignoreNullCollections,
                setterPrefix, node);
    }

    // @formatter:off
    private static final String[] SINGULARS = {
            "quizzes", "quiz", "matrices", "matrix", "indices", "index", "vertices", "vertex", "statuses", "status",
            "aliases", "alias", "alias", "!", "species", "!", "Axes", "!", "-axes", "axe", "sexes", "sex",
            "Testes", "testis", "movies", "movie", "octopodes", "octopus", "buses", "bus", "Mice", "mouse",
            "Lice", "louse", "News", "!", "Men", "man", "Women", "woman", "minutiae", "minutia", "shoes", "shoe",
            "synopses", "synopsis", "prognoses", "prognosis", "theses", "thesis", "diagnoses", "diagnosis",
            "bases", "base", "analyses", "analysis", "Crises", "crisis", "children", "child", "moves", "move",
            "zombies", "zombie", "-quies", "quy", "-us", "!", "-is", "!", "series", "!", "-ies", "y", "-oes", "o",
            "hives", "hive", "-tives", "tive", "-sses", "ss", "-ches", "ch", "-xes", "x", "-shes", "sh",
            "-lves", "lf", "-rves", "rf", "saves", "save", "Leaves", "leaf", "-ves", "!", "-ss", "!", "-us", "!",
            "-s", ""
    };
    // @formatter:on

    /**
     * Lombok's {@code Singulars.autoSingularize}, with the rules of its {@code singulars.txt}.
     */
    static @Nullable String autoSingularize(String in) {
        int inLen = in.length();
        for (int i = 0; i < SINGULARS.length; i += 2) {
            String lastPart = SINGULARS[i];
            boolean wholeWord = Character.isUpperCase(lastPart.charAt(0));
            int endingOnly = lastPart.charAt(0) == '-' ? 1 : 0;
            int len = lastPart.length();
            if (inLen < len) {
                continue;
            }
            if (!in.regionMatches(true, inLen - len + endingOnly, lastPart, endingOnly, len - endingOnly)) {
                continue;
            }
            if (wholeWord && inLen != len && !Character.isUpperCase(in.charAt(inLen - len))) {
                continue;
            }
            String replacement = SINGULARS[i + 1];
            if ("!".equals(replacement)) {
                return null;
            }
            boolean capitalizeFirst = !replacement.isEmpty() && Character.isUpperCase(in.charAt(inLen - len + endingOnly));
            String pre = in.substring(0, inLen - len + endingOnly);
            String post = capitalizeFirst ? new StringBuilder().append(Character.toUpperCase(replacement.charAt(0)))
                    .append(replacement.substring(1)).toString() : replacement;
            return pre.concat(post);
        }
        return null;
    }

    /**
     * {@code JavacSingularizer.listFieldsToBeGenerated}.
     */
    static java.util.List<Name> fieldsToBeGenerated(LombokContext ctx, SingularData data) {
        if (data.singularizer == Singularizer.JAVA_MAP) {
            String p = data.pluralName.toString();
            return Arrays.asList(ctx.toName(p.concat("$key")), ctx.toName(p.concat("$value")));
        }
        return Collections.singletonList(data.pluralName);
    }

    /**
     * {@code JavacSingularizer.listMethodsToBeGenerated}.
     */
    static java.util.List<Name> methodsToBeGenerated(SingularData data) {
        if (data.pluralName.equals(data.singularName)) {
            return Collections.singletonList(data.pluralName);
        }
        return Arrays.asList(data.pluralName, data.singularName);
    }

    /**
     * {@code JavacSingularizer.checkForAlreadyExistingNodesAndGenerateError}: whether the user wrote, in their own
     * builder class, a field or method that {@code @Singular} would generate, which Lombok rejects.
     */
    static boolean alreadyExists(LombokContext ctx, JCClassDecl builderType, SingularData data) {
        for (JCTree def : builderType.defs) {
            if (ctx.isGenerated(def)) {
                continue;
            }
            if (def instanceof JCVariableDecl) {
                for (Name n : fieldsToBeGenerated(ctx, data)) {
                    if (n.equals(((JCVariableDecl) def).name)) {
                        ctx.addError(def, "Manually adding a field that @Singular @Builder would generate is not " +
                                          "supported. If you want to manually manage the builder aspect for this " +
                                          "field/parameter, don't use @Singular.");
                        return true;
                    }
                }
            } else if (def instanceof JCMethodDecl) {
                for (Name n : methodsToBeGenerated(data)) {
                    if (n.equals(((JCMethodDecl) def).name)) {
                        ctx.addError(def, "Manually adding a method that @Singular @Builder would generate is not " +
                                          "supported. If you want to manually manage the builder aspect for this " +
                                          "field/parameter, don't use @Singular.");
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * {@code JavacSingularizer.createTypeArgs}.
     */
    static List<JCExpression> createTypeArgs(LombokContext ctx, JCTree source, int count, boolean addExtends,
                                             @Nullable List<JCExpression> typeArgs) {
        TreeMaker m = ctx.maker(source);
        ListBuffer<JCExpression> arguments = new ListBuffer<>();
        if (count == 0) {
            return List.nil();
        }
        if (typeArgs != null) {
            for (JCExpression orig : typeArgs) {
                Tree.Kind kind = orig.getKind();
                if (!addExtends) {
                    if (kind == Tree.Kind.UNBOUNDED_WILDCARD || kind == Tree.Kind.SUPER_WILDCARD) {
                        arguments.append(ctx.javaLangType(source, "Object"));
                    } else if (kind == Tree.Kind.EXTENDS_WILDCARD) {
                        JCTree inner = ((JCWildcard) orig).inner;
                        arguments.append(inner instanceof JCExpression ? ctx.cloneType(source, (JCExpression) inner) :
                                ctx.javaLangType(source, "Object"));
                    } else {
                        arguments.append(ctx.cloneType(source, orig));
                    }
                } else {
                    if (kind == Tree.Kind.UNBOUNDED_WILDCARD || kind == Tree.Kind.SUPER_WILDCARD) {
                        arguments.append(ctx.wildcard(source, BoundKind.UNBOUND, null));
                    } else if (kind == Tree.Kind.EXTENDS_WILDCARD) {
                        arguments.append(ctx.cloneType(source, orig));
                    } else {
                        arguments.append(ctx.wildcard(source, BoundKind.EXTENDS, ctx.cloneType(source, orig)));
                    }
                }
                if (--count == 0) {
                    break;
                }
            }
        }
        while (count-- > 0) {
            if (addExtends) {
                arguments.append(ctx.wildcard(source, BoundKind.UNBOUND, null));
            } else {
                arguments.append(ctx.javaLangType(source, "Object"));
            }
        }
        return arguments.toList();
    }

    private static JCExpression addTypeArgs(LombokContext ctx, JCTree source, int count, boolean addExtends,
                                            JCExpression type, @Nullable List<JCExpression> typeArgs) {
        return ctx.generated(ctx.maker(source).TypeApply(type, createTypeArgs(ctx, source, count, addExtends, typeArgs)), source);
    }

    /**
     * {@code JavacSingularizer.cloneParamType}.
     */
    private static JCExpression cloneParamType(LombokContext ctx, JCTree source, int index, @Nullable List<JCExpression> typeArgs) {
        if (typeArgs == null || typeArgs.size() <= index) {
            return ctx.javaLangType(source, "Object");
        }
        JCExpression originalType = typeArgs.get(index);
        Tree.Kind kind = originalType.getKind();
        if (kind == Tree.Kind.UNBOUNDED_WILDCARD || kind == Tree.Kind.SUPER_WILDCARD) {
            return ctx.javaLangType(source, "Object");
        } else if (kind == Tree.Kind.EXTENDS_WILDCARD) {
            JCTree inner = ((JCWildcard) originalType).inner;
            return inner instanceof JCExpression ? ctx.cloneType(source, (JCExpression) inner) : ctx.javaLangType(source, "Object");
        }
        return ctx.cloneType(source, originalType);
    }

    private static List<JCExpression> tail(@Nullable List<JCExpression> typeArgs) {
        return typeArgs != null && typeArgs.size() > 1 ? typeArgs.tail : List.<JCExpression>nil();
    }

    /**
     * {@code JavacSingularizer.generateFields}, injecting the builder's fields for the singular field.
     */
    static java.util.List<JCVariableDecl> generateSingularFields(LombokContext ctx, JCTree source, SingularData data,
                                                                 JCClassDecl builderType) {
        TreeMaker m = ctx.maker(source);
        java.util.List<JCVariableDecl> fields = new ArrayList<>();
        switch (data.singularizer) {
            case JAVA_LIST:
            case JAVA_SET: {
                JCExpression type = addTypeArgs(ctx, source, 1, false, ctx.typeRef(source, "java.util.ArrayList"), data.typeArgs);
                fields.add(ctx.generated(m.VarDef(m.Modifiers(Flags.PRIVATE), data.pluralName, type, null), source));
                break;
            }
            case JAVA_MAP: {
                JCExpression keyType = addTypeArgs(ctx, source, 1, false, ctx.typeRef(source, "java.util.ArrayList"), data.typeArgs);
                fields.add(ctx.generated(m.VarDef(m.Modifiers(Flags.PRIVATE),
                        ctx.toName(data.pluralName.toString().concat("$key")), keyType, null), source));
                JCExpression valueType = addTypeArgs(ctx, source, 1, false, ctx.typeRef(source, "java.util.ArrayList"), tail(data.typeArgs));
                fields.add(ctx.generated(m.VarDef(m.Modifiers(Flags.PRIVATE),
                        ctx.toName(data.pluralName.toString().concat("$value")), valueType, null), source));
                break;
            }
            default: {
                JCExpression type = ctx.typeRef(source, String.format("com.google.common.collect.%s.Builder", data.guavaTypeName()));
                type = addTypeArgs(ctx, source, data.singularizer.typeArgumentsCount, false, type, data.typeArgs);
                fields.add(ctx.generated(m.VarDef(m.Modifiers(Flags.PRIVATE), data.pluralName, type, null), source));
            }
        }
        for (JCVariableDecl field : fields) {
            ctx.injectField(builderType, field, source, true);
        }
        return fields;
    }

    /**
     * {@code JavacSingularizer.generateMethods}: the singular adder, the plural adder and the clearer.
     *
     * @param returnType makes the return type of each, or {@code null} for {@code void}
     */
    static void generateSingularMethods(LombokContext ctx, JCTree source, SingularData data, JCClassDecl builderType,
                                        boolean deprecate, boolean fluent, @Nullable Supplier<JCExpression> returnType,
                                        AccessLevel access) {
        TreeMaker m = ctx.maker(source);

        // the singular adder
        {
            ListBuffer<JCVariableDecl> params = new ListBuffer<>();
            if (data.singularizer == Singularizer.JAVA_MAP) {
                params.append(singularParam(ctx, source, 0, data,
                        ctx.toName(data.singularName.toString().concat("Key"))));
                params.append(singularParam(ctx, source, 1, data,
                        ctx.toName(data.singularName.toString().concat("Value"))));
            } else {
                String[] suffixes = data.singularizer.argumentSuffixes();
                for (int i = 0; i < suffixes.length; i++) {
                    Name n = suffixes[i].isEmpty() ? data.singularName : ctx.toName(suffixes[i]);
                    params.append(singularParam(ctx, source, i, data, n));
                }
            }
            Name name = data.singularName;
            String setterPrefix = data.setterPrefix;
            if (setterPrefix.isEmpty() && !fluent) {
                setterPrefix = data.singularizer.addMethodName;
            }
            if (!setterPrefix.isEmpty()) {
                name = ctx.toName(buildAccessorName(ctx, setterPrefix, name.toString()));
            }
            List<JCAnnotation> methodAnnotations = ctx.findAnnotationsInList(source, data.original,
                    LombokAnnotationLists.JACKSON_COPY_TO_BUILDER_SINGULAR_SETTER_ANNOTATIONS);
            finishAndInjectMethod(ctx, source, builderType, deprecate, access, name, returnType, params.toList(),
                    methodAnnotations, null);
        }

        // the plural adder
        {
            Name name = data.pluralName;
            String setterPrefix = data.setterPrefix;
            if (setterPrefix.isEmpty() && !fluent) {
                setterPrefix = data.singularizer.addMethodName.concat("All");
            }
            if (!setterPrefix.isEmpty()) {
                name = ctx.toName(buildAccessorName(ctx, setterPrefix, name.toString()));
            }
            JCExpression paramType = addTypeArgs(ctx, source, data.singularizer.typeArgumentsCount, true,
                    ctx.typeRef(source, data.singularizer.pluralParamType), data.typeArgs);
            JCVariableDecl param = ctx.generated(m.VarDef(m.Modifiers(Flags.PARAMETER | Flags.FINAL), data.pluralName,
                    paramType, null), source);
            List<JCAnnotation> methodAnnotations = ctx.findCopyableToSetterAnnotations(source, data.original, true);
            finishAndInjectMethod(ctx, source, builderType, deprecate, access, name, returnType, List.of(param),
                    methodAnnotations, data.ignoreNullCollections);
        }

        // the clearer
        {
            Name name = ctx.toName(buildAccessorName(ctx, "clear", data.pluralName.toString()));
            finishAndInjectMethod(ctx, source, builderType, deprecate, access, name, returnType,
                    List.<JCVariableDecl>nil(), List.<JCAnnotation>nil(), null);
        }
    }

    private static JCVariableDecl singularParam(LombokContext ctx, JCTree source, int typeIndex, SingularData data, Name name) {
        TreeMaker m = ctx.maker(source);
        JCExpression type = cloneParamType(ctx, source, typeIndex, data.typeArgs);
        List<JCAnnotation> typeUseAnns = List.nil();
        if (type instanceof JCAnnotatedType) {
            typeUseAnns = ((JCAnnotatedType) type).annotations;
            type = ((JCAnnotatedType) type).underlyingType;
        }
        return ctx.generated(m.VarDef(m.Modifiers(Flags.PARAMETER | Flags.FINAL, typeUseAnns), name, type, null), source);
    }

    private static void finishAndInjectMethod(LombokContext ctx, JCTree source, JCClassDecl builderType, boolean deprecate,
                                              AccessLevel access, Name name, @Nullable Supplier<JCExpression> returnType,
                                              List<JCVariableDecl> params, List<JCAnnotation> methodAnnotations,
                                              @Nullable Boolean ignoreNullCollections) {
        TreeMaker m = ctx.maker(source);
        List<JCAnnotation> annotations = methodAnnotations;
        if (deprecate) {
            annotations = annotations.prepend(javaLangAnnotation(ctx, source, "Deprecated"));
        }
        if (ignoreNullCollections != null) {
            for (JCVariableDecl param : params) {
                ctx.addNullAnnotation(param, source, !ignoreNullCollections);
            }
        }
        JCExpression type = returnType == null ? voidType(ctx, source) : returnType.get();
        JCMethodDecl method = method(ctx, source, m.Modifiers(access.toFlags(), annotations), name, type,
                List.<JCTypeParameter>nil(), params, List.<JCExpression>nil());
        if (returnType != null) {
            ctx.addNullAnnotation(method, source, true);
        }
        ctx.injectMethod(builderType, method, source);
    }

    // ------------------------------------------------------------------------------------------------------------
    // The builder's fields and setters
    // ------------------------------------------------------------------------------------------------------------

    /**
     * What Lombok's builders make of a {@code @Builder.Default} field: the builder holds its value in {@code x$value}
     * with the flag {@code x$set}, and the type gets {@code private static T $default$x()}, which Lombok moves the
     * field's initializer into, so that the field has none. The handlers that run after the builder, such as those of
     * the constructors and of {@code @With}, see the field without it, as Lombok's do, and javac attributes the
     * initializer in {@code $default$x()} against the field's type. Rewrite's parser puts it back on the field before
     * it maps the compilation unit (see {@link SourceTrees}).
     */
    static void builderDefault(LombokContext ctx, JCClassDecl type, FieldData bfd) {
        bfd.nameOfDefaultProvider = ctx.toName("$default$" + bfd.name);
        bfd.nameOfSetFlag = ctx.toName(bfd.name + "$set");
        bfd.builderFieldName = ctx.toName(bfd.name + "$value");
        // HandleBuilder.generateDefaultProvider, which builds it at the field and keeps the initializer's positions
        JCVariableDecl field = bfd.original;
        JCExpression init = field.init;
        TreeMaker m = ctx.maker(field);
        JCReturn ret = m.Return(null);
        JCMethodDecl provider = ctx.generated(m.MethodDef(m.Modifiers(Flags.PRIVATE | Flags.STATIC),
                bfd.nameOfDefaultProvider, ctx.cloneType(field, field.vartype),
                ctx.copyTypeParameters(field, type.typarams), List.<JCVariableDecl>nil(), List.<JCExpression>nil(),
                m.Block(0, List.<JCStatement>of(ret)), null), field);
        if (init != null) {
            // a short array initializer, {1, 2}, is new int[]{1, 2} as an expression
            if (init instanceof JCNewArray && field.vartype instanceof JCArrayTypeTree &&
                ((JCNewArray) init).elemtype == null) {
                JCNewArray array = (JCNewArray) init;
                array.elemtype = ctx.cloneType(field, ((JCArrayTypeTree) field.vartype).elemtype);
                SourceTrees.restoreLater(ctx, () -> array.elemtype = null);
            }
            ret.expr = init;
            field.init = null;
            SourceTrees.restoreLater(ctx, () -> field.init = init);
        }
        ctx.injectMethod(type, provider, field);
    }

    /**
     * {@code HandleBuilder.generateBuilderFields}: the builder's fields for each builder field, those the user wrote
     * in their own builder class kept.
     */
    static void generateBuilderFields(LombokContext ctx, JCTree source, JCClassDecl builderType,
                                      java.util.List<FieldData> builderFields) {
        java.util.List<JCVariableDecl> existing = new ArrayList<>();
        for (JCTree def : builderType.defs) {
            if (def instanceof JCVariableDecl) {
                existing.add((JCVariableDecl) def);
            }
        }
        TreeMaker m = ctx.maker(source);
        // Lombok injects them last to first, each in front of the others; injectField here puts each after those
        // injected before it, so first to last gives the same order
        for (FieldData bfd : builderFields) {
            if (bfd.singularData != null) {
                bfd.createdFields.addAll(generateSingularFields(ctx, source, bfd.singularData, builderType));
            } else {
                JCVariableDecl field = null;
                JCVariableDecl setFlag = null;
                for (JCVariableDecl exists : existing) {
                    if (exists.name.equals(bfd.builderFieldName)) {
                        field = exists;
                    }
                    if (exists.name.equals(bfd.nameOfSetFlag)) {
                        setFlag = exists;
                    }
                }
                // Lombok injects the field and then its set flag, each in front, so the flag comes first
                if (setFlag == null && bfd.nameOfSetFlag != null) {
                    setFlag = ctx.generated(m.VarDef(m.Modifiers(Flags.PRIVATE), bfd.nameOfSetFlag,
                            m.TypeIdent(TypeTag.BOOLEAN), null), source);
                    ctx.injectField(builderType, setFlag, source, true);
                }
                if (field == null) {
                    field = ctx.generated(m.VarDef(m.Modifiers(Flags.PRIVATE), bfd.builderFieldName,
                            ctx.cloneType(source, bfd.type), null), source);
                    ctx.injectField(builderType, field, source, true);
                }
                bfd.createdFields.add(field);
            }
        }
    }

    /**
     * {@code makePrefixedSetterMethodForBuilder} with {@code HandleSetter.createSetter}: the builder's setter for a
     * builder field that is not {@code @Singular}.
     *
     * @param returnType makes the setter's return type, or {@code null} for {@code void}
     */
    static void generateSimpleSetter(LombokContext ctx, JCTree source, JCClassDecl builderType, java.util.List<JCTree> builderAncestors,
                                     FieldData bfd, boolean deprecate, String setterName, long access,
                                     @Nullable Supplier<JCExpression> returnType) {
        Name name = ctx.toName(setterName);
        for (JCTree def : builderType.defs) {
            if (def instanceof JCMethodDecl && ((JCMethodDecl) def).name.equals(name) && !ctx.isTolerate((JCMethodDecl) def)) {
                return;
            }
        }
        TreeMaker m = ctx.maker(source);
        List<JCAnnotation> paramAnnotations = ctx.copyAnnotations(source, bfd.annotations);
        JCVariableDecl param = ctx.generated(m.VarDef(m.Modifiers(Flags.PARAMETER | Flags.FINAL, paramAnnotations),
                bfd.name, ctx.cloneType(source, bfd.type), null), source);
        List<JCAnnotation> methodAnnotations = ctx.findCopyableToSetterAnnotations(source, bfd.original, true);
        if (deprecate) {
            methodAnnotations = methodAnnotations.prepend(javaLangAnnotation(ctx, source, "Deprecated"));
        }
        if (makeFinal(ctx, builderAncestors)) {
            access |= Flags.FINAL;
        }
        JCMethodDecl setter = method(ctx, source, m.Modifiers(access, methodAnnotations), name,
                returnType == null ? voidType(ctx, source) : returnType.get(), List.<JCTypeParameter>nil(),
                List.of(param), List.<JCExpression>nil());
        if (returnType != null) {
            ctx.addNullAnnotation(setter, source, true);
        }
        ctx.injectMethod(builderType, setter, source);
    }

    /**
     * {@code shouldMakeFinal} for a field of the builder: {@code @Accessors(makeFinal)} on a type that encloses it,
     * or {@code lombok.accessors.makeFinal}.
     */
    private static boolean makeFinal(LombokContext ctx, java.util.List<JCTree> builderAncestors) {
        for (int i = builderAncestors.size() - 1; i >= 0; i--) {
            JCTree up = builderAncestors.get(i);
            if (up instanceof JCClassDecl) {
                JCAnnotation accessors = ctx.findAnnotation(((JCClassDecl) up).mods, ACCESSORS);
                if (accessors != null) {
                    if (ctx.isExplicit(accessors, "makeFinal")) {
                        return ctx.booleanAttribute(accessors, "makeFinal", false);
                    }
                    break;
                }
            }
        }
        return ctx.getConfig().getBoolean("lombok.accessors.makeFinal", false);
    }

    /**
     * The builder's {@code toString()}, as {@code HandleToString.createToString} makes it.
     */
    static JCMethodDecl toStringMethod(LombokContext ctx, JCTree source) {
        TreeMaker m = ctx.maker(source);
        JCMethodDecl method = method(ctx, source, m.Modifiers(Flags.PUBLIC, List.of(javaLangAnnotation(ctx, source, "Override"))),
                ctx.toName("toString"), ctx.javaLangType(source, "String"), List.<JCTypeParameter>nil(),
                List.<JCVariableDecl>nil(), List.<JCExpression>nil());
        // Lombok makes it with HandleToString.createToString, which adds the check-return-value annotation
        ctx.addCheckReturnValue(method.mods, source);
        ctx.addNullAnnotation(method, source, true);
        return method;
    }

    /**
     * {@code @Builder.ObtainVia} on the field or parameter, which only shapes {@code toBuilder()}'s body, but whose
     * misuse stops Lombok from generating the builder at all.
     */
    static boolean obtainViaIsValid(LombokContext ctx, @Nullable JCAnnotation obtainVia) {
        if (obtainVia == null) {
            return true;
        }
        String field = ctx.stringAttribute(obtainVia, "field", "");
        String method = ctx.stringAttribute(obtainVia, "method", "");
        boolean fieldEmpty = field == null || field.isEmpty();
        boolean methodEmpty = method == null || method.isEmpty();
        if (fieldEmpty == methodEmpty) {
            ctx.addError(obtainVia, "The syntax is either @ObtainVia(field = \"fieldName\") or @ObtainVia(method = " +
                                    "\"methodName\").");
            return false;
        }
        if (methodEmpty && ctx.booleanAttribute(obtainVia, "isStatic", false)) {
            ctx.addError(obtainVia, "@ObtainVia(isStatic = true) is not valid unless 'method' has been set.");
            return false;
        }
        return true;
    }
}
