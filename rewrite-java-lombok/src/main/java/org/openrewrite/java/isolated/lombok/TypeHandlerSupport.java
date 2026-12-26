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

    static @Nullable JCTree last(java.util.List<JCTree> ancestors) {
        return ancestors.isEmpty() ? null : ancestors.get(ancestors.size() - 1);
    }

    /**
     * {@code JavacHandlerUtil.isStaticAllowed}, given what directly encloses the type.
     */
    static boolean isStaticAllowed(JCClassDecl type, @Nullable JCTree parent) {
        return isStaticType(type, parent) || parent == null || parent instanceof JCCompilationUnit ||
               LombokContext.isRecord(type);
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

    static JCAnnotation overrideAnnotation(LombokContext ctx, JCTree source) {
        return ctx.generated(ctx.maker(source).Annotation(ctx.javaLangType(source, "Override"), List.<JCExpression>nil()), source);
    }

}
