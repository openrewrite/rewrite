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

import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ports of the {@code JavacHandlerUtil} methods the type-level handlers ({@code @XArgsConstructor}, {@code @Data},
 * {@code @Value}, {@code @ToString}, {@code @EqualsAndHashCode}, ...) share and {@link LombokContext} doesn't hold.
 */
final class TypeHandlerSupport {
    static final String CHECKER_SIDE_EFFECT_FREE = "org.checkerframework.dataflow.qual.SideEffectFree";
    static final String CHECKER_PURE = "org.checkerframework.dataflow.qual.Pure";
    static final String CHECKER_UNIQUE = "org.checkerframework.common.aliasing.qual.Unique";

    private static final Pattern CHECKER_VERSION = Pattern.compile("^(\\d+)(?:\\.(\\d+))?(?:\\.\\d+)*$");

    private TypeHandlerSupport() {
    }

    /**
     * The trees that enclose {@code target}, the compilation unit first and its direct parent last, or an empty list
     * when the compilation unit doesn't hold it.
     */
    static java.util.List<JCTree> ancestors(LombokContext ctx, JCTree target) {
        final java.util.Deque<JCTree> stack = new java.util.ArrayDeque<>();
        final java.util.List<JCTree> result = new ArrayList<>();
        final boolean[] found = {false};
        new com.sun.tools.javac.tree.TreeScanner() {
            @Override
            public void scan(@Nullable JCTree t) {
                if (t == null || found[0]) {
                    return;
                }
                if (t == target) {
                    found[0] = true;
                    result.addAll(stack);
                    return;
                }
                boolean structural = t instanceof JCCompilationUnit || t instanceof JCClassDecl ||
                                     t instanceof JCMethodDecl || t instanceof JCVariableDecl ||
                                     (t instanceof JCBlock && stack.peekLast() instanceof JCClassDecl);
                if (structural) {
                    stack.addLast(t);
                }
                try {
                    super.scan(t);
                } finally {
                    if (structural) {
                        stack.removeLast();
                    }
                }
            }
        }.scan(ctx.getCompilationUnit());
        return result;
    }

    /**
     * Lombok's {@code JavacNode.isStatic()} for a type, given what directly encloses it.
     */
    static boolean isStaticType(JCClassDecl type, @Nullable JCTree parent) {
        if ((type.mods.flags & (Flags.INTERFACE | Flags.ENUM)) != 0 || LombokContext.isRecord(type)) {
            return true;
        }
        if (parent == null || parent instanceof JCCompilationUnit) {
            return true;
        }
        if (!(parent instanceof JCClassDecl)) {
            return false;
        }
        if ((((JCClassDecl) parent).mods.flags & (Flags.INTERFACE | Flags.ENUM)) != 0) {
            return true;
        }
        return (type.mods.flags & Flags.STATIC) != 0;
    }

    /**
     * Lombok's {@code isLocalType}: whether a type is declared in a method, an initializer or an anonymous class body,
     * or nested in such a type.
     */
    static boolean isLocalType(java.util.List<JCTree> ancestors) {
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            JCTree t = ancestors.get(i);
            if (t instanceof JCCompilationUnit) {
                return false;
            }
            if (!(t instanceof JCClassDecl)) {
                return true;
            }
        }
        return false;
    }

    static boolean isDirectDescendantOfObject(JCClassDecl type) {
        JCExpression extending = type.extending;
        if (extending == null) {
            return true;
        }
        String p = extending.toString();
        return "Object".equals(p) || "java.lang.Object".equals(p);
    }

    /**
     * Lombok's {@code namePlusTypeParamsToTypeReference}: the type, qualified by the types that enclose it, with its
     * type parameters (and those of the enclosing types it is an inner class of) as type arguments.
     */
    static JCExpression namePlusTypeParams(LombokContext ctx, JCTree source, JCClassDecl type,
                                           java.util.List<JCTree> ancestors, List<JCTypeParameter> params) {
        JCTree parent = ancestors.isEmpty() ? null : ancestors.get(ancestors.size() - 1);
        return namePlusTypeParams(ctx, source, ancestors.subList(0, Math.max(0, ancestors.size() - 1)), parent,
                type.name, !isStaticType(type, parent), params);
    }

    private static JCExpression namePlusTypeParams(LombokContext ctx, JCTree source, java.util.List<JCTree> parentAncestors,
                                                   @Nullable JCTree parentType, Name typeName, boolean instance,
                                                   List<JCTypeParameter> params) {
        TreeMaker m = ctx.maker(source);
        JCExpression r = null;
        if (parentType instanceof JCClassDecl && ((JCClassDecl) parentType).name.length() > 0) {
            JCClassDecl td = (JCClassDecl) parentType;
            JCTree grandParent = parentAncestors.isEmpty() ? null : parentAncestors.get(parentAncestors.size() - 1);
            boolean outerInstance = instance && !isStaticType(td, grandParent);
            List<JCTypeParameter> outerParams = instance ? td.typarams : List.<JCTypeParameter>nil();
            r = namePlusTypeParams(ctx, source, parentAncestors.subList(0, Math.max(0, parentAncestors.size() - 1)),
                    grandParent, td.name, outerInstance, outerParams);
        }
        r = r == null ? m.Ident(typeName) : m.Select(r, typeName);
        if (!params.isEmpty()) {
            ListBuffer<JCExpression> args = new ListBuffer<>();
            for (JCTypeParameter tp : params) {
                args.append(m.Ident(tp.name));
            }
            r = m.TypeApply(r, args.toList());
        }
        return ctx.generated(r, source);
    }

    /**
     * Lombok's {@code removePrefixFromField}: the field's name without the prefix {@code @Accessors(prefix)} or
     * {@code lombok.accessors.prefix} gives, as constructor parameters are named.
     */
    static Name removePrefixFromField(LombokContext ctx, JCVariableDecl field, java.util.List<JCTree> fieldAncestors) {
        java.util.List<String> prefixes = null;
        JCAnnotation accessors = ctx.findAnnotation(field.mods, "lombok.experimental.Accessors");
        if (accessors != null) {
            if (ctx.isExplicit(accessors, "prefix")) {
                prefixes = ctx.stringArrayAttribute(accessors, "prefix");
            }
        } else {
            for (int i = fieldAncestors.size() - 1; i >= 0; i--) {
                JCTree t = fieldAncestors.get(i);
                JCModifiers mods = t instanceof JCClassDecl ? ((JCClassDecl) t).mods :
                        t instanceof JCMethodDecl ? ((JCMethodDecl) t).mods :
                                t instanceof JCVariableDecl ? ((JCVariableDecl) t).mods : null;
                JCAnnotation a = ctx.findAnnotation(mods, "lombok.experimental.Accessors");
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

    /**
     * Lombok's {@code HandlerUtil.removePrefix}.
     */
    static @Nullable String removePrefix(String fieldName, java.util.List<String> prefixes) {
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
     * The version {@code checkerframework} configures, as Lombok's {@code CheckerFrameworkVersion} numbers it:
     * {@code major * 1000 + minor}, and 0 when not configured.
     */
    static int checkerFrameworkVersion(LombokContext ctx) {
        String v = ctx.getConfig().get("checkerframework");
        if (v == null) {
            return 0;
        }
        v = v.trim();
        if (v.equalsIgnoreCase("false") || v.equals("0") || v.isEmpty()) {
            return 0;
        }
        if (v.equalsIgnoreCase("true")) {
            return 3200;
        }
        Matcher m = CHECKER_VERSION.matcher(v);
        if (!m.matches()) {
            return 0;
        }
        int major = Integer.parseInt(m.group(1));
        int minor = m.group(2) != null && !m.group(2).isEmpty() ? Integer.parseInt(m.group(2)) : 0;
        int version = major * 1000 + minor;
        return minor > 999 || version > 4000 ? 0 : version;
    }

    static List<JCAnnotation> checkerAnnotation(LombokContext ctx, JCTree source, boolean add, String fqn) {
        if (!add) {
            return List.nil();
        }
        return List.of(ctx.generated(ctx.maker(source).Annotation(ctx.typeRef(source, fqn), List.<JCExpression>nil()), source));
    }

    /**
     * Lombok's {@code addCheckReturnValue}, which {@code lombok.checkReturnValueAnnotation} configures.
     */
    static void addCheckReturnValue(LombokContext ctx, JCModifiers mods, JCTree source) {
        ctx.addCheckReturnValue(mods, source);
    }

    static JCAnnotation overrideAnnotation(LombokContext ctx, JCTree source) {
        return ctx.generated(ctx.maker(source).Annotation(ctx.javaLangType(source, "Override"), List.<JCExpression>nil()), source);
    }

    /**
     * The type's name qualified by the named types that enclose it, as Lombok's {@code HandleToString.getTypeName}
     * gives it.
     */
    static String qualifiedTypeName(JCClassDecl type, java.util.List<JCTree> ancestors) {
        StringBuilder name = new StringBuilder(type.name.toString());
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            JCTree t = ancestors.get(i);
            if (!(t instanceof JCClassDecl) || ((JCClassDecl) t).name.length() == 0) {
                break;
            }
            name.insert(0, '.').insert(0, ((JCClassDecl) t).name.toString());
        }
        return name.toString();
    }
}
