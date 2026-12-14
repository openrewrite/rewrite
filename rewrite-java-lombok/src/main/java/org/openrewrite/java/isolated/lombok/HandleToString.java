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
import com.sun.tools.javac.tree.JCTree.*;
import com.sun.tools.javac.tree.TreeMaker;
import com.sun.tools.javac.util.List;

import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleToString}. What {@code @ToString.Include} and
 * {@code @ToString.Exclude} pick changes only the body, which rewrite doesn't keep.
 */
public class HandleToString extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.ToString");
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
        JCAnnotation source = node.getAnnotation();
        boolean onlyExplicitlyIncluded = ctx.isExplicit(source, "onlyExplicitlyIncluded") ?
                ctx.booleanAttribute(source, "onlyExplicitlyIncluded", false) :
                ctx.getConfig().getBoolean("lombok.toString.onlyExplicitlyIncluded", false);
        if (!IncludeExcludeMarking.check(ctx, (JCClassDecl) node.getTarget(), source, "ToString", onlyExplicitlyIncluded)) {
            return;
        }
        generateToString(ctx, (JCClassDecl) node.getTarget(), source);
    }

    /**
     * Lombok's {@code HandleToString.generateToStringForType}, as {@code @Data} and {@code @Value} ask for.
     */
    public static void generateToStringForType(LombokContext ctx, JCClassDecl type, JCAnnotation source) {
        if (ctx.hasAnnotation(type.mods, "lombok.ToString")) {
            // the annotation makes it happen
            return;
        }
        IncludeExcludeMarking.check(ctx, type, null, "ToString",
                ctx.getConfig().getBoolean("lombok.toString.onlyExplicitlyIncluded", false));
        generateToString(ctx, type, source);
    }

    private static void generateToString(LombokContext ctx, JCClassDecl type, JCAnnotation source) {
        if (!HandleConstructor.isClassOrEnum(type)) {
            ctx.addError(source, "@ToString is only supported on a class or enum.");
            return;
        }
        if (ctx.methodExists("toString", type, 0) != MemberExists.NOT_EXISTS) {
            return;
        }
        TreeMaker m = ctx.maker(source);
        List<JCAnnotation> annotations = List.of(TypeHandlerSupport.overrideAnnotation(ctx, source));
        if (TypeHandlerSupport.checkerFrameworkVersion(ctx) > 0) {
            annotations = annotations.prependList(TypeHandlerSupport.checkerAnnotation(ctx, source, true,
                    TypeHandlerSupport.CHECKER_SIDE_EFFECT_FREE));
        }
        JCModifiers mods = m.Modifiers(Flags.PUBLIC, annotations);
        TypeHandlerSupport.addCheckReturnValue(ctx, mods, source);
        JCMethodDecl method = m.MethodDef(mods, ctx.toName("toString"), ctx.javaLangType(source, "String"),
                List.<JCTypeParameter>nil(), List.<JCVariableDecl>nil(), List.<JCExpression>nil(), ctx.stubBody(source), null);
        ctx.generated(method, source);
        ctx.addNullAnnotation(method, source, true);
        ctx.injectMethod(type, method, source);
    }
}
