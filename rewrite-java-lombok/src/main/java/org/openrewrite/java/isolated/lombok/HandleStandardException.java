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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleStandardException}: the four constructors of an exception,
 * {@code ()}, {@code (String message)}, {@code (Throwable cause)} and {@code (String message, Throwable cause)}, each
 * unless one with those parameter types exists. Their bodies are Lombok's, since they must call another constructor.
 */
public class HandleStandardException extends LombokHandler {
    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.experimental.StandardException");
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
        if (!LombokContext.isClass(type)) {
            ctx.addError(source, "@StandardException is only supported on a class");
            return;
        }
        if (type.extending == null) {
            ctx.addError(source, "@StandardException requires that you extend a Throwable type");
            return;
        }
        AccessLevel access = ctx.accessLevel(source, "access", AccessLevel.PUBLIC);
        if (access == AccessLevel.NONE) {
            ctx.addError(source, "AccessLevel.NONE is not valid here");
            access = AccessLevel.PUBLIC;
        }
        boolean local = TypeHandlerSupport.isLocalType(node.getAncestors());
        TreeMaker m = ctx.maker(source);

        if (!hasConstructor(ctx, type)) {
            JCExpression msg = m.TypeCast(ctx.javaLangType(source, "String"), m.Literal(TypeTag.BOT, null));
            JCExpression cause = m.TypeCast(ctx.javaLangType(source, "Throwable"), m.Literal(TypeTag.BOT, null));
            inject(ctx, type, source, access, local, false, false, List.<JCStatement>of(thisCall(ctx, m, msg, cause)));
        }
        if (!hasConstructor(ctx, type, "java.lang.String")) {
            JCExpression cause = m.TypeCast(ctx.javaLangType(source, "Throwable"), m.Literal(TypeTag.BOT, null));
            inject(ctx, type, source, access, local, true, false,
                    List.<JCStatement>of(thisCall(ctx, m, m.Ident(ctx.toName("message")), cause)));
        }
        if (!hasConstructor(ctx, type, "java.lang.Throwable")) {
            JCExpression msg = m.Conditional(m.Binary(JCTree.Tag.NE, m.Ident(ctx.toName("cause")), m.Literal(TypeTag.BOT, null)),
                    m.Apply(List.<JCExpression>nil(), m.Select(m.Ident(ctx.toName("cause")), ctx.toName("getMessage")),
                            List.<JCExpression>nil()), m.Literal(TypeTag.BOT, null));
            inject(ctx, type, source, access, local, false, true,
                    List.<JCStatement>of(thisCall(ctx, m, msg, m.Ident(ctx.toName("cause")))));
        }
        if (!hasConstructor(ctx, type, "java.lang.String", "java.lang.Throwable")) {
            JCStatement superCall = m.Exec(m.Apply(List.<JCExpression>nil(), m.Ident(ctx.toName("super")),
                    List.<JCExpression>of(m.Ident(ctx.toName("message")))));
            JCStatement initCause = m.If(m.Binary(JCTree.Tag.NE, m.Ident(ctx.toName("cause")), m.Literal(TypeTag.BOT, null)),
                    m.Exec(m.Apply(List.<JCExpression>nil(), m.Select(m.Ident(ctx.toName("super")), ctx.toName("initCause")),
                            List.<JCExpression>of(m.Ident(ctx.toName("cause"))))), null);
            inject(ctx, type, source, access, local, true, true, List.of(superCall, initCause));
        }
    }

    private static JCStatement thisCall(LombokContext ctx, TreeMaker m, JCExpression msg, JCExpression cause) {
        return m.Exec(m.Apply(List.<JCExpression>nil(), m.Ident(ctx.toName("this")), List.of(msg, cause)));
    }

    private static boolean hasConstructor(LombokContext ctx, JCClassDecl type, String... paramTypes) {
        for (JCTree def : type.defs) {
            if (!(def instanceof JCMethodDecl)) {
                continue;
            }
            JCMethodDecl md = (JCMethodDecl) def;
            if (!md.name.contentEquals("<init>") || (md.mods.flags & Flags.GENERATEDCONSTR) != 0) {
                continue;
            }
            if (md.params.size() != paramTypes.length) {
                continue;
            }
            boolean match = true;
            for (int i = 0; i < paramTypes.length; i++) {
                if (!ctx.typeMatches(paramTypes[i], md.params.get(i).vartype)) {
                    match = false;
                    break;
                }
            }
            if (match) {
                return true;
            }
        }
        return false;
    }

    private static void inject(LombokContext ctx, JCClassDecl type, JCAnnotation source, AccessLevel level,
                               boolean local, boolean msgParam, boolean causeParam, List<JCStatement> statements) {
        TreeMaker m = ctx.maker(source);
        ListBuffer<JCVariableDecl> params = new ListBuffer<>();
        java.util.List<String> names = new ArrayList<>();
        if (msgParam) {
            params.append(m.VarDef(m.Modifiers(Flags.PARAMETER), ctx.toName("message"), ctx.javaLangType(source, "String"), null));
            names.add("message");
        }
        if (causeParam) {
            params.append(m.VarDef(m.Modifiers(Flags.PARAMETER), ctx.toName("cause"), ctx.javaLangType(source, "Throwable"), null));
            names.add("cause");
        }
        JCModifiers mods = m.Modifiers(level.toFlags(), TypeHandlerSupport.checkerAnnotation(ctx, source,
                TypeHandlerSupport.checkerFrameworkVersion(ctx) > 0, TypeHandlerSupport.CHECKER_SIDE_EFFECT_FREE));
        if (!names.isEmpty() && !local && HandleConstructor.addConstructorProperties(ctx)) {
            HandleConstructor.addConstructorPropertiesAnnotation(ctx, mods, source, names);
        }
        JCMethodDecl constructor = m.MethodDef(mods, ctx.toName("<init>"), null, List.<JCTypeParameter>nil(),
                params.toList(), List.<JCExpression>nil(), m.Block(0L, statements), null);
        ctx.generated(constructor, source);
        ctx.injectMethod(type, constructor, source);
    }
}
