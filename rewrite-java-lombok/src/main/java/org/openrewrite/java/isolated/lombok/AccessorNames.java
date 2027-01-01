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
import com.sun.tools.javac.util.ListBuffer;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * How Lombok names the accessors of a field: ports of {@code HandlerUtil}'s {@code toGetterName},
 * {@code toSetterName}, {@code toWithName} and their friends, of {@code removePrefix} and {@code buildAccessorName},
 * and of {@code JavacHandlerUtil.getAccessorsForField}, which reads {@code @lombok.experimental.Accessors} from the
 * field and every type around it and falls back on the {@code lombok.accessors.*} configuration.
 */
final class AccessorNames {
    public static final String ACCESSORS = "lombok.experimental.Accessors";

    private AccessorNames() {
    }

    /**
     * The attributes of {@code @Accessors} that apply to one field: those given on the field, then those given on the
     * nearest type around it that gives them, as Lombok's {@code AnnotationValues.integrate} merges them. An
     * attribute nobody gives is {@code null}.
     */
    public static final class Accessors {
        public @Nullable Boolean fluent;
        public @Nullable Boolean chain;
        public @Nullable Boolean makeFinal;
        public java.util.@Nullable List<String> prefix;

        public boolean isExplicit(String name) {
            switch (name) {
                case "fluent":
                    return fluent != null;
                case "chain":
                    return chain != null;
                case "makeFinal":
                    return makeFinal != null;
                case "prefix":
                    return prefix != null;
                default:
                    return false;
            }
        }

        void integrate(LombokContext ctx, JCAnnotation annotation) {
            if (fluent == null && ctx.isExplicit(annotation, "fluent")) {
                fluent = ctx.booleanAttribute(annotation, "fluent", false);
            }
            if (chain == null && ctx.isExplicit(annotation, "chain")) {
                chain = ctx.booleanAttribute(annotation, "chain", false);
            }
            if (makeFinal == null && ctx.isExplicit(annotation, "makeFinal")) {
                makeFinal = ctx.booleanAttribute(annotation, "makeFinal", false);
            }
            if (prefix == null && ctx.isExplicit(annotation, "prefix")) {
                prefix = ctx.stringArrayAttribute(annotation, "prefix");
            }
        }
    }

    /**
     * The type and the types around it, the type itself first.
     */
    public static java.util.List<JCClassDecl> enclosingTypes(LombokContext ctx, JCClassDecl type) {
        java.util.List<JCClassDecl> types = new ArrayList<>();
        types.add(type);
        types.addAll(enclosingTypes(ctx.ancestorsOf(type)));
        return types;
    }

    /**
     * The types around a declaration, nearest first, from an annotation's ancestors.
     */
    public static java.util.List<JCClassDecl> enclosingTypes(java.util.List<JCTree> ancestors) {
        java.util.List<JCClassDecl> types = new ArrayList<>();
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            if (ancestors.get(i) instanceof JCClassDecl) {
                types.add((JCClassDecl) ancestors.get(i));
            }
        }
        return types;
    }

    /**
     * Lombok's {@code getAccessorsForField}.
     *
     * @param types the type of the field and the types around it, nearest first
     */
    public static Accessors getAccessorsForField(LombokContext ctx, JCVariableDecl field, java.util.List<JCClassDecl> types) {
        Accessors accessors = new Accessors();
        JCAnnotation onField = ctx.findAnnotation(field.mods, ACCESSORS);
        if (onField != null) {
            accessors.integrate(ctx, onField);
        }
        for (JCClassDecl type : types) {
            JCAnnotation onType = ctx.findAnnotation(type.mods, ACCESSORS);
            if (onType != null) {
                accessors.integrate(ctx, onType);
            }
        }
        return accessors;
    }

    public static boolean isBoolean(JCVariableDecl field) {
        return field.vartype != null && field.vartype.toString().equals("boolean");
    }

    public static @Nullable String toGetterName(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        return toAccessorName(ctx, accessors, field.name.toString(), isBoolean(field), "is", "get", true);
    }

    public static @Nullable String toSetterName(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        return toAccessorName(ctx, accessors, field.name.toString(), isBoolean(field), "set", "set", true);
    }

    public static @Nullable String toWithName(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        return toAccessorName(ctx, accessors, field.name.toString(), isBoolean(field), "with", "with", false);
    }

    public static @Nullable String toWithByName(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        String name = toAccessorName(ctx, accessors, field.name.toString(), isBoolean(field), "with", "with", false);
        // as Lombok's, which appends to "null" too, though no caller gets that far with it
        return name == null ? null : name.concat("By");
    }

    public static java.util.List<String> toAllGetterNames(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        return toAllAccessorNames(ctx, accessors, field.name.toString(), isBoolean(field), "is", "get", true);
    }

    public static java.util.List<String> toAllSetterNames(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        return toAllAccessorNames(ctx, accessors, field.name.toString(), isBoolean(field), "set", "set", true);
    }

    public static java.util.List<String> toAllWithNames(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        return toAllAccessorNames(ctx, accessors, field.name.toString(), isBoolean(field), "with", "with", false);
    }

    public static java.util.List<String> toAllWithByNames(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        java.util.List<String> names = new ArrayList<>(toAllWithNames(ctx, accessors, field));
        for (int i = 0; i < names.size(); i++) {
            names.set(i, names.get(i).concat("By"));
        }
        return names;
    }

    /**
     * Lombok's {@code shouldReturnThis}: whether a setter returns {@code this}.
     */
    public static boolean shouldReturnThis(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        if ((field.mods.flags & Flags.STATIC) != 0) {
            return false;
        }
        if (accessors.chain != null) {
            return accessors.chain;
        }
        Boolean chainConfig = ctx.getConfig().getBoolean("lombok.accessors.chain");
        if (chainConfig != null) {
            return chainConfig;
        }
        boolean fluent = accessors.fluent != null && accessors.fluent;
        if (accessors.fluent == null) {
            Boolean fluentConfig = ctx.getConfig().getBoolean("lombok.accessors.fluent");
            if (fluentConfig != null) {
                fluent = fluentConfig;
            }
        }
        return fluent;
    }

    /**
     * Lombok's {@code shouldMakeFinal}.
     */
    public static boolean shouldMakeFinal(LombokContext ctx, Accessors accessors, JCVariableDecl field) {
        if ((field.mods.flags & Flags.STATIC) != 0) {
            return false;
        }
        if (accessors.makeFinal != null) {
            return accessors.makeFinal;
        }
        return ctx.getConfig().getBoolean("lombok.accessors.makeFinal", false);
    }

    /**
     * Whether accessors of the field are fluent as far as copying Jackson annotations goes, which Lombok decides
     * from whether {@code fluent} is given at all, or the configuration turns it on.
     */
    public static boolean fluentForJackson(LombokContext ctx, Accessors accessors) {
        boolean fluent = accessors.isExplicit("fluent");
        Boolean fluentConfig = ctx.getConfig().getBoolean("lombok.accessors.fluent");
        if (fluentConfig != null && fluentConfig) {
            fluent = true;
        }
        return fluent;
    }

    private static java.util.List<String> prefixes(LombokContext ctx, Accessors accessors) {
        return accessors.prefix != null ? accessors.prefix : ctx.getConfig().getList("lombok.accessors.prefix");
    }

    private static boolean fluent(LombokContext ctx, Accessors accessors) {
        return accessors.fluent != null ? accessors.fluent :
                Boolean.TRUE.equals(ctx.getConfig().getBoolean("lombok.accessors.fluent"));
    }

    private static boolean beanSpecCapitalization(LombokContext ctx) {
        String value = ctx.getConfig().get("lombok.accessors.capitalization");
        return value != null && "beanspec".equalsIgnoreCase(value.trim());
    }

    private static boolean noIsPrefix(LombokContext ctx) {
        return Boolean.TRUE.equals(ctx.getConfig().getBoolean("lombok.getter.noIsPrefix"));
    }

    private static @Nullable String toAccessorName(LombokContext ctx, Accessors accessors, String fieldName,
                                                   boolean isBoolean, String booleanPrefix, String normalPrefix,
                                                   boolean adhereToFluent) {
        if (fieldName.isEmpty()) {
            return null;
        }
        if (noIsPrefix(ctx)) {
            isBoolean = false;
        }
        String fName = removePrefix(fieldName, prefixes(ctx, accessors));
        if (fName == null) {
            return null;
        }
        if (adhereToFluent && fluent(ctx, accessors)) {
            return fName;
        }
        if (isBoolean && fName.startsWith("is") && fName.length() > 2 && !Character.isLowerCase(fName.charAt(2))) {
            return booleanPrefix + fName.substring(2);
        }
        return buildAccessorName(ctx, isBoolean ? booleanPrefix : normalPrefix, fName);
    }

    private static java.util.List<String> toAllAccessorNames(LombokContext ctx, Accessors accessors, String fieldName,
                                                             boolean isBoolean, String booleanPrefix,
                                                             String normalPrefix, boolean adhereToFluent) {
        if (noIsPrefix(ctx)) {
            isBoolean = false;
        }
        if (!isBoolean) {
            String name = toAccessorName(ctx, accessors, fieldName, false, booleanPrefix, normalPrefix, adhereToFluent);
            return name == null ? Collections.<String>emptyList() : Collections.singletonList(name);
        }
        boolean fluent = fluent(ctx, accessors);
        String fName = removePrefix(fieldName, prefixes(ctx, accessors));
        if (fName == null) {
            return Collections.emptyList();
        }
        java.util.List<String> baseNames = new ArrayList<>();
        baseNames.add(fName);
        if (fName.startsWith("is") && fName.length() > 2 && !Character.isLowerCase(fName.charAt(2))) {
            String baseName = fName.substring(2);
            baseNames.add(fluent ? Character.toLowerCase(baseName.charAt(0)) + baseName.substring(1) : baseName);
        }
        Set<String> names = new LinkedHashSet<>();
        for (String baseName : baseNames) {
            if (adhereToFluent && fluent) {
                names.add(baseName);
            } else {
                names.add(buildAccessorName(ctx, normalPrefix, baseName));
                if (!normalPrefix.equals(booleanPrefix)) {
                    names.add(buildAccessorName(ctx, booleanPrefix, baseName));
                }
            }
        }
        return new ArrayList<>(names);
    }

    /**
     * Lombok's {@code JavacHandlerUtil.removePrefixFromField}: the field's name without the prefix that
     * {@code @Accessors(prefix)} gives, on the field or else on the nearest declaration around it with
     * {@code @Accessors}, or else {@code lombok.accessors.prefix}. Constructor parameters and builder methods are named
     * so.
     *
     * @param ancestors the trees that enclose the field, the compilation unit first
     */
    static Name removePrefixFromField(LombokContext ctx, JCVariableDecl field, java.util.List<JCTree> ancestors) {
        java.util.List<String> prefixes = null;
        JCAnnotation accessors = ctx.findAnnotation(field.mods, ACCESSORS);
        if (accessors != null && ctx.isExplicit(accessors, "prefix")) {
            prefixes = ctx.stringArrayAttribute(accessors, "prefix");
        }
        if (prefixes == null) {
            // the field's @Accessors without a prefix leaves it to what is around the field, as in Lombok
            for (int i = ancestors.size() - 1; i >= 0; i--) {
                JCTree up = ancestors.get(i);
                JCModifiers mods = up instanceof JCClassDecl ? ((JCClassDecl) up).mods :
                        up instanceof JCMethodDecl ? ((JCMethodDecl) up).mods :
                                up instanceof JCVariableDecl ? ((JCVariableDecl) up).mods : null;
                JCAnnotation around = ctx.findAnnotation(mods, ACCESSORS);
                if (around != null) {
                    if (ctx.isExplicit(around, "prefix")) {
                        prefixes = ctx.stringArrayAttribute(around, "prefix");
                    }
                    break;
                }
            }
        }
        if (prefixes == null) {
            prefixes = ctx.getConfig().getList("lombok.accessors.prefix");
        }
        String name = removePrefix(field.name.toString(), prefixes);
        return name == null ? field.name : ctx.toName(name);
    }

    /**
     * Lombok's {@code removePrefix}: the field's name without the first prefix that fits it, or {@code null} when
     * prefixes are given and none fits.
     */
    public static @Nullable String removePrefix(String fieldName, java.util.List<String> prefixes) {
        if (prefixes.isEmpty()) {
            return fieldName;
        }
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
            return Character.toLowerCase(followupChar) + fieldName.substring(prefix.length() + 1);
        }
        return null;
    }

    /**
     * Lombok's {@code buildAccessorName}: the prefix and the capitalized suffix, such as {@code setRunning}.
     */
    public static String buildAccessorName(LombokContext ctx, String prefix, String suffix) {
        if (suffix.isEmpty()) {
            return prefix;
        }
        if (prefix.isEmpty()) {
            return suffix;
        }
        return prefix + capitalize(suffix, beanSpecCapitalization(ctx));
    }

    /**
     * Lombok's {@code CapitalizationStrategy}, {@code BASIC} or {@code BEANSPEC}.
     */
    public static String capitalize(String in, boolean beanSpec) {
        if (in.isEmpty()) {
            return in;
        }
        char first = in.charAt(0);
        if (!Character.isLowerCase(first)) {
            return in;
        }
        boolean useUpperCase;
        if (beanSpec) {
            if (in.length() > 1 && Character.isUpperCase(in.charAt(1))) {
                return in;
            }
            useUpperCase = in.length() > 2 && Character.isTitleCase(in.charAt(1));
        } else {
            useUpperCase = in.length() > 2 &&
                           (Character.isTitleCase(in.charAt(1)) || Character.isUpperCase(in.charAt(1)));
        }
        return (useUpperCase ? Character.toUpperCase(first) : Character.toTitleCase(first)) + in.substring(1);
    }

    /**
     * Lombok's {@code upFromAnnotationToFields}: the fields of one declaration that share an annotation, such as
     * both of {@code @Getter int a, b;}.
     */
    public static java.util.List<JCVariableDecl> fieldsSharing(JCClassDecl type, JCAnnotation annotation) {
        java.util.List<JCVariableDecl> fields = new ArrayList<>();
        for (JCTree def : type.defs) {
            if (def instanceof JCVariableDecl) {
                for (JCAnnotation a : ((JCVariableDecl) def).mods.annotations) {
                    if (a == annotation) {
                        fields.add((JCVariableDecl) def);
                        break;
                    }
                }
            }
        }
        return fields;
    }

    /**
     * The annotations every accessor of a field starts with, as Lombok's accessor handlers put them on it:
     * {@code @Deprecated} when the field is deprecated, then those {@code onMethod} names.
     */
    static ListBuffer<JCAnnotation> accessorAnnotations(LombokContext ctx, JCVariableDecl field, JCTree source,
                                                        com.sun.tools.javac.util.List<JCAnnotation> onMethod) {
        ListBuffer<JCAnnotation> annotations = new ListBuffer<>();
        if (isFieldDeprecated(ctx, field)) {
            annotations.append(ctx.maker(source).Annotation(ctx.javaLangType(source, "Deprecated"),
                    com.sun.tools.javac.util.List.<JCExpression>nil()));
        }
        annotations.appendList(ctx.copyAnnotations(source, onMethod));
        return annotations;
    }

    /**
     * Lombok's {@code isFieldDeprecated}: {@code @Deprecated} on the field, or {@code @deprecated} in its javadoc.
     */
    public static boolean isFieldDeprecated(LombokContext ctx, JCVariableDecl field) {
        if ((field.mods.flags & Flags.DEPRECATED) != 0) {
            return true;
        }
        return ctx.hasAnnotation(field.mods, "java.lang.Deprecated");
    }
}
