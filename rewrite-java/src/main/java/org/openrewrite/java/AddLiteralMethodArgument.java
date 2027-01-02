/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.java;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.ArrayList;
import java.util.List;

import static org.openrewrite.Tree.randomId;
import static org.openrewrite.java.tree.JavaType.Primitive;

/**
 * This recipe finds method invocations matching a method pattern and uses a zero-based argument index to determine
 * which argument is added with a literal value.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class AddLiteralMethodArgument extends Recipe {

    /**
     * A method pattern that is used to find matching method invocations.
     * See {@link  MethodMatcher} for details on the expression's syntax.
     */
    @Option(displayName = "Method pattern",
            description = MethodMatcher.METHOD_PATTERN_INVOCATIONS_DESCRIPTION,
            example = "com.yourorg.A foo(int, int)")
    String methodPattern;

    /**
     * A zero-based index indicating where to insert the new argument.
     */
    @Option(displayName = "Argument index",
            description = "A zero-based index indicating where to insert the new argument.",
            example = "0")
    int argumentIndex;

    @Option(displayName = "Literal",
            description = "The literal value to add as an argument.",
            example = "abc")
    Object literal;

    @Option(displayName = "Parameter type",
            description = "The parameter type for the added argument. Defaults to `String`.",
            required = false,
            example = "String",
            valid = {"String", "int", "short", "long", "float", "double", "boolean", "char"})
    @Nullable
    String primitiveType;

    @Override
    public String getInstanceNameSuffix() {
        return String.format("%d in methods `%s`", argumentIndex, methodPattern);
    }

    String displayName = "Add a literal method argument";

    String description = "Add a literal `String` or primitive argument to method invocations.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(MethodMatcher.validate(methodPattern));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(new UsesMethod<>(methodPattern), new AddLiteralMethodArgumentVisitor(new MethodMatcher(methodPattern)));
    }

    private class AddLiteralMethodArgumentVisitor extends JavaIsoVisitor<ExecutionContext> {
        private final MethodMatcher methodMatcher;

        public AddLiteralMethodArgumentVisitor(MethodMatcher methodMatcher) {
            this.methodMatcher = methodMatcher;
        }

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            return (J.MethodInvocation) visitMethodCall(m);
        }

        @Override
        public J.NewClass visitNewClass(J.NewClass newClass, ExecutionContext ctx) {
            J.NewClass n = super.visitNewClass(newClass, ctx);
            return (J.NewClass) visitMethodCall(n);
        }

        private MethodCall visitMethodCall(MethodCall methodCall) {
            MethodCall m = methodCall;
            List<Expression> args = new ArrayList<>(m.getArguments());
            if (args.size() == 1 && args.get(0) instanceof J.Empty) {
                args.remove(0);
            }
            if (methodMatcher.matches(m) && (long) args.size() >= argumentIndex) {
                JavaType parameterType;
                String valueSource;
                Object value;
                JavaType.Primitive literalType;
                if (StringUtils.isBlank(primitiveType) || "string".equalsIgnoreCase(primitiveType)) {
                    // a String literal has the type Primitive.String, but a String parameter has the class type
                    parameterType = JavaType.ShallowClass.build("java.lang.String");
                    valueSource = "\"" + escape(String.valueOf(getLiteral()), '"') + "\"";
                    value = String.valueOf(getLiteral());
                    literalType = Primitive.String;
                } else if("char".equalsIgnoreCase(primitiveType)){
                    parameterType = Primitive.Char;
                    valueSource = "'" + escape(String.valueOf(getLiteral()), '\'') + "'";
                    String c = String.valueOf(getLiteral());
                    value = c.length() == 1 ? (Object) c.charAt(0) : getLiteral();
                    literalType = Primitive.Char;
                }else {
                    Primitive primitive = Primitive.fromKeyword(primitiveType.toLowerCase());
                    parameterType = primitive;
                    valueSource = String.valueOf(getLiteral());
                    // the parser gives the literal the value and type its text has, whatever the parameter's type
                    Object[] parsed = parseLiteral(valueSource);
                    value = parsed == null ? getLiteral() : parsed[0];
                    literalType = parsed == null ? primitive : (JavaType.Primitive) parsed[1];
                }

                Space prefix = args.isEmpty() ? Space.EMPTY : Space.SINGLE_SPACE;
                if (argumentIndex < args.size()) {
                    prefix = args.get(argumentIndex).getPrefix();
                    args.set(argumentIndex, args.get(argumentIndex).withPrefix(Space.SINGLE_SPACE));
                }
                Expression literal = new J.Literal(randomId(), prefix, Markers.EMPTY, value, valueSource, null, literalType);
                m = m.withArguments(ListUtils.insert(args, literal, argumentIndex));

                JavaType.Method methodType = m.getMethodType();
                if (methodType != null && declaresOwnParameter(methodType)) {
                    m = m.withMethodType(methodType
                            .withParameterNames(ListUtils.insert(methodType.getParameterNames(), "arg" + argumentIndex, argumentIndex))
                            .withParameterTypes(ListUtils.insert(methodType.getParameterTypes(), parameterType, argumentIndex)));
                    if (m instanceof J.MethodInvocation && ((J.MethodInvocation) m).getName().getType() != null) {
                        m = ((J.MethodInvocation) m).withName(((J.MethodInvocation) m).getName().withType(m.getMethodType()));
                    }
                }
            }
            return m;
        }

        /**
         * Arguments beyond the declared parameters, or passed to a varargs parameter, leave the signature as it is.
         */
        private boolean declaresOwnParameter(JavaType.Method methodType) {
            int parameters = Math.min(methodType.getParameterNames().size(), methodType.getParameterTypes().size());
            int lastOwn = methodType.hasFlags(Flag.Varargs) ? parameters - 1 : parameters;
            return argumentIndex <= lastOwn;
        }

        /**
         * Escapes what would end the literal or, in Kotlin and Groovy, start a template. A backslash stays as it
         * is, since a literal can be given with its escapes.
         */
        private String escape(String text, char quote) {
            JavaSourceFile sourceFile = getCursor().firstEnclosing(JavaSourceFile.class);
            String language = sourceFile == null ? "" : sourceFile.getClass().getName();
            boolean templates = language.startsWith("org.openrewrite.kotlin.") || language.startsWith("org.openrewrite.groovy.");
            StringBuilder escaped = new StringBuilder();
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\\' && i + 1 < text.length()) {
                    escaped.append(c).append(text.charAt(++i));
                } else if (c == '\n') {
                    escaped.append("\\n");
                } else if (c == '\r') {
                    escaped.append("\\r");
                } else {
                    if (c == quote || c == '$' && templates) {
                        escaped.append('\\');
                    }
                    escaped.append(c);
                }
            }
            return escaped.toString();
        }

        /**
         * The value and type of a boolean or numeric literal written as {@code source}, or null if it isn't one.
         */
        private Object @Nullable [] parseLiteral(String source) {
            String s = source.replace("_", "");
            if ("true".equals(s) || "false".equals(s)) {
                return new Object[]{Boolean.parseBoolean(s), Primitive.Boolean};
            }
            if (s.isEmpty()) {
                return null;
            }
            char last = Character.toLowerCase(s.charAt(s.length() - 1));
            boolean hex = s.startsWith("0x") || s.startsWith("0X") || s.startsWith("-0x") || s.startsWith("-0X");
            try {
                if (last == 'l') {
                    return new Object[]{Long.decode(s.substring(0, s.length() - 1)), Primitive.Long};
                } else if (!hex && last == 'f') {
                    return new Object[]{Float.parseFloat(s), Primitive.Float};
                } else if (!hex && (last == 'd' || s.contains(".") || s.contains("e") || s.contains("E"))) {
                    return new Object[]{Double.parseDouble(s), Primitive.Double};
                }
                return new Object[]{Integer.decode(s), Primitive.Int};
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }
}
