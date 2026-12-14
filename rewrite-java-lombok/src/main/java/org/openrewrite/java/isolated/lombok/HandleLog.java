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
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Emulates Lombok's {@code lombok.javac.handlers.HandleLog}: the logger field of every logging annotation, and of
 * {@code @CustomLog} as {@code lombok.log.custom.declaration} declares it.
 */
public class HandleLog extends LombokHandler {
    private static final Map<String, String> DECLARATIONS = new HashMap<>();

    static {
        DECLARATIONS.put("lombok.extern.apachecommons.CommonsLog", "org.apache.commons.logging.Log org.apache.commons.logging.LogFactory.getLog(TYPE)(TOPIC)");
        DECLARATIONS.put("lombok.extern.java.Log", "java.util.logging.Logger java.util.logging.Logger.getLogger(NAME)(TOPIC)");
        DECLARATIONS.put("lombok.extern.log4j.Log4j", "org.apache.log4j.Logger org.apache.log4j.Logger.getLogger(TYPE)(TOPIC)");
        DECLARATIONS.put("lombok.extern.log4j.Log4j2", "org.apache.logging.log4j.Logger org.apache.logging.log4j.LogManager.getLogger(TYPE)(TOPIC)");
        DECLARATIONS.put("lombok.extern.slf4j.Slf4j", "org.slf4j.Logger org.slf4j.LoggerFactory.getLogger(TYPE)(TOPIC)");
        DECLARATIONS.put("lombok.extern.slf4j.XSlf4j", "org.slf4j.ext.XLogger org.slf4j.ext.XLoggerFactory.getXLogger(TYPE)(TOPIC)");
        DECLARATIONS.put("lombok.extern.jbosslog.JBossLog", "org.jboss.logging.Logger org.jboss.logging.Logger.getLogger(TYPE)(TOPIC)");
        DECLARATIONS.put("lombok.extern.flogger.Flogger", "com.google.common.flogger.FluentLogger com.google.common.flogger.FluentLogger.forEnclosingClass()");
    }

    @Override
    public Collection<String> annotations() {
        return Arrays.asList("lombok.extern.apachecommons.CommonsLog", "lombok.extern.java.Log", "lombok.extern.log4j.Log4j", "lombok.extern.log4j.Log4j2", "lombok.extern.slf4j.Slf4j", "lombok.extern.slf4j.XSlf4j", "lombok.extern.jbosslog.JBossLog", "lombok.extern.flogger.Flogger", "lombok.CustomLog");
    }

    @Override
    public int priority() {
        return 0;
    }

    @Override
    public void handle(AnnotationNode node, LombokContext ctx) {
        JCAnnotation source = node.getAnnotation();
        LogDeclaration declaration = LogDeclaration.parse("lombok.CustomLog".equals(node.getFqn()) ?
                ctx.getConfig().get("lombok.log.custom.declaration") : DECLARATIONS.get(node.getFqn()));
        if (declaration == null) {
            ctx.addError(source, "The @CustomLog is not configured; please set lombok.log.custom.declaration in lombok.config.");
            return;
        }
        if (!(node.getTarget() instanceof JCClassDecl)) {
            ctx.addError(source, "@Log is legal only on types.");
            return;
        }
        JCClassDecl type = (JCClassDecl) node.getTarget();
        String annotationAsString = "@" + node.getFqn().substring(node.getFqn().lastIndexOf('.') + 1);
        AccessLevel access = ctx.accessLevel(source, "access", AccessLevel.PRIVATE);

        String fieldName = ctx.getConfig().get("lombok.log.fieldName");
        if (fieldName == null || fieldName.trim().isEmpty()) {
            fieldName = "log";
        }
        fieldName = fieldName.trim();
        boolean useStatic = !Boolean.FALSE.equals(ctx.getConfig().getBoolean("lombok.log.fieldIsStatic"));

        if (LombokContext.isInterface(type)) {
            ctx.addError(source, annotationAsString + " is legal only on classes and enums.");
            return;
        }
        if (ctx.fieldExists(fieldName, type) != MemberExists.NOT_EXISTS) {
            return;
        }
        boolean isRecord = LombokContext.isRecord(type);
        if (isRecord && !useStatic) {
            ctx.addError(source, "Logger fields must be static in records.");
            return;
        }
        JCTree parent = node.getParent();
        if (useStatic && !(TypeHandlerSupport.isStaticType(type, parent) || parent == null ||
                           parent instanceof JCCompilationUnit)) {
            ctx.addError(source, annotationAsString + " is not supported on non-static nested classes.");
            return;
        }

        JCExpression topic = ctx.attribute(source, "topic");
        if (topic instanceof JCLiteral && ((JCLiteral) topic).value instanceof String &&
            ((String) ((JCLiteral) topic).value).trim().isEmpty()) {
            topic = null;
        }
        if (declaration.parametersWithTopic == null && topic != null) {
            ctx.addError(source, annotationAsString + " does not allow a topic.");
            topic = null;
        }
        if (declaration.parametersWithoutTopic == null && topic == null) {
            ctx.addError(source, annotationAsString + " requires a topic.");
            topic = ctx.maker(source).Literal("");
        }
        if (access == AccessLevel.NONE) {
            return;
        }

        TreeMaker m = ctx.maker(source);
        JCExpression loggingType = m.Select(m.Ident(type.name), ctx.toName("class"));
        java.util.List<String> parameters = topic != null ? declaration.parametersWithTopic : declaration.parametersWithoutTopic;
        ListBuffer<JCExpression> args = new ListBuffer<>();
        for (String parameter : parameters) {
            switch (parameter) {
                case "TYPE":
                    args.append(ctx.copy(source, loggingType));
                    break;
                case "NAME":
                    args.append(m.Apply(List.<JCExpression>nil(), m.Select(ctx.copy(source, loggingType),
                            ctx.toName("getName")), List.<JCExpression>nil()));
                    break;
                case "TOPIC":
                    args.append(ctx.copy(source, topic));
                    break;
                default:
                    args.append(m.Literal(TypeTag.BOT, null));
                    break;
            }
        }
        JCExpression factoryCall = m.Apply(List.<JCExpression>nil(),
                ctx.typeRef(source, declaration.loggerFactoryType + "." + declaration.loggerFactoryMethod), args.toList());
        JCVariableDecl field = m.VarDef(m.Modifiers(access.toFlags() | Flags.FINAL | (useStatic ? Flags.STATIC : 0)),
                ctx.toName(fieldName), ctx.typeRef(source, declaration.loggerType), factoryCall);
        ctx.generated(field, source);
        ctx.injectField(type, field, source, true);
    }

    /**
     * Lombok's {@code LogDeclaration}: {@code [LoggerType ]LoggerFactoryType.loggerFactoryMethod(params)[(params)]}.
     */
    static final class LogDeclaration {
        private static final Pattern PARAMETERS_PATTERN = Pattern.compile("(?:\\(([A-Z,]*)\\))");
        private static final Pattern DECLARATION_PATTERN = Pattern.compile("^(?:([^ ]+) )?([^(]+)\\.([^(]+)(" + PARAMETERS_PATTERN.pattern() + "+)$");

        final String loggerType;
        final String loggerFactoryType;
        final String loggerFactoryMethod;
        java.util.@Nullable List<String> parametersWithoutTopic;
        java.util.@Nullable List<String> parametersWithTopic;

        private LogDeclaration(String loggerType, String loggerFactoryType, String loggerFactoryMethod) {
            this.loggerType = loggerType;
            this.loggerFactoryType = loggerFactoryType;
            this.loggerFactoryMethod = loggerFactoryMethod;
        }

        static @Nullable LogDeclaration parse(@Nullable String declaration) {
            if (declaration == null) {
                return null;
            }
            Matcher matcher = DECLARATION_PATTERN.matcher(declaration.trim());
            if (!matcher.matches()) {
                return null;
            }
            String factoryType = matcher.group(2);
            String loggerType = matcher.group(1) == null ? factoryType : matcher.group(1);
            LogDeclaration d = new LogDeclaration(loggerType, factoryType, matcher.group(3));
            Matcher params = PARAMETERS_PATTERN.matcher(matcher.group(4));
            while (params.find()) {
                java.util.List<String> parameters = new ArrayList<>();
                String definition = params.group(1);
                if (!definition.isEmpty()) {
                    for (String parameter : definition.split(",")) {
                        if (!Arrays.asList("TYPE", "NAME", "TOPIC", "NULL").contains(parameter)) {
                            return null;
                        }
                        parameters.add(parameter);
                    }
                }
                if (parameters.contains("TOPIC")) {
                    if (d.parametersWithTopic != null) {
                        return null;
                    }
                    d.parametersWithTopic = parameters;
                } else {
                    if (d.parametersWithoutTopic != null) {
                        return null;
                    }
                    d.parametersWithoutTopic = parameters;
                }
            }
            return d.parametersWithTopic == null && d.parametersWithoutTopic == null ? null : d;
        }
    }
}
