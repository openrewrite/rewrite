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
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleUtilityClass}: makes the class final, and static when nested,
 * makes its fields, methods and nested types static, and adds a private constructor that throws.
 */
public class HandleUtilityClass extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.experimental.UtilityClass");
    }

    @Override
    public int priority() {
        return -4096;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        if (!(node.getTarget() instanceof JCClassDecl)) {
            return;
        }
        JCClassDecl type = (JCClassDecl) node.getTarget();
        java.util.List<JCTree> ancestors = node.getAncestors();
        if (!LombokContext.isClass(type)) {
            ctx.addError(node.getAnnotation(), "@UtilityClass is only supported on a class.");
            return;
        }
        String illegal = checkLegality(ancestors);
        if (illegal != null) {
            ctx.addError(node.getAnnotation(), illegal);
            return;
        }

        type.mods.flags |= Flags.FINAL;
        JCTree parent = ancestors.isEmpty() ? null : ancestors.get(ancestors.size() - 1);
        boolean markStatic = parent instanceof JCClassDecl &&
                             (((JCClassDecl) parent).mods.flags & (Flags.INTERFACE | Flags.ANNOTATION)) == 0;
        if (markStatic) {
            type.mods.flags |= Flags.STATIC;
        }

        boolean makeConstructor = true;
        for (JCTree def : type.defs) {
            if (def instanceof JCVariableDecl) {
                ((JCVariableDecl) def).mods.flags |= Flags.STATIC;
            } else if (def instanceof JCMethodDecl) {
                JCMethodDecl method = (JCMethodDecl) def;
                if (method.name.contentEquals("<init>") && !ctx.isGenerated(method) &&
                    (method.mods.flags & Flags.GENERATEDCONSTR) == 0) {
                    ctx.addError(method, "@UtilityClasses cannot have declared constructors.");
                    makeConstructor = false;
                    continue;
                }
                method.mods.flags |= Flags.STATIC;
            } else if (def instanceof JCClassDecl) {
                ((JCClassDecl) def).mods.flags |= Flags.STATIC;
            }
        }

        if (makeConstructor) {
            TreeMaker m = ctx.maker(type);
            JCExpression exception = m.NewClass(null, List.<JCExpression>nil(),
                    ctx.javaLangType(type, "UnsupportedOperationException"),
                    List.<JCExpression>of(m.Literal("This is a utility class and cannot be instantiated")), null);
            JCMethodDecl constructor = m.MethodDef(m.Modifiers(Flags.PRIVATE), ctx.toName("<init>"), null,
                    List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil(),
                    m.Block(0L, List.<JCStatement>of(m.Throw(exception))), null);
            ctx.generated(constructor, type);
            ctx.injectMethod(type, constructor, type);
        }
    }

    /**
     * Why the class can't be made static, as Lombok reports it, or {@code null} when it is, or can be made, static:
     * every type that encloses it is static, an interface, an enum or an annotation, or is top-level, and none of
     * them is local or anonymous.
     */
    private static @Nullable String checkLegality(java.util.List<JCTree> ancestors) {
        for (int i = ancestors.size() - 1; i >= 0; i--) {
            JCTree t = ancestors.get(i);
            if (t instanceof JCCompilationUnit) {
                return null;
            }
            if (!(t instanceof JCClassDecl)) {
                return "@UtilityClass cannot be placed on a method local or anonymous inner class, or any class " +
                       "nested in such a class.";
            }
            JCClassDecl typeDef = (JCClassDecl) t;
            if ((typeDef.mods.flags & (Flags.STATIC | Flags.ANNOTATION | Flags.ENUM | Flags.INTERFACE)) != 0) {
                continue;
            }
            if (i - 1 >= 0 && ancestors.get(i - 1) instanceof JCCompilationUnit) {
                return null;
            }
            return "@UtilityClass automatically makes the class static, however, this class cannot be made static.";
        }
        return null;
    }
}
