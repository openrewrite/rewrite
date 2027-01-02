/*
 * Copyright 2021 the original author or authors.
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
import org.openrewrite.java.search.UsesType;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class ReplaceConstant extends Recipe {
    private static final Pattern PACKAGE_QUALIFIER = Pattern.compile("^(?:[a-z_][\\w$]*\\.)+(?=[A-Z])");

    @Option(displayName = "Owning type of the constant",
            description = "The target type in which the constant to be replaced is defined.",
            example = "com.google.common.base.Charsets")
    String owningType;

    @Option(displayName = "Constant name",
            description = "The name of the constant field to replace.",
            example = "UTF_8")
    String constantName;

    @Option(displayName = "Literal value",
            description = "The literal value to replace.",
            example = "UTF_8")
    String literalValue;

    String displayName = "Replace constant with literal value";

    @Override
    public String getInstanceName() {
        if (owningType == null || constantName == null || literalValue == null) {
            return getDisplayName();
        }
        return String.format("Replace `%s.%s` with `%s`", withoutPackage(owningType), constantName, literalValue);
    }

    private static String withoutPackage(String fullyQualifiedName) {
        return PACKAGE_QUALIFIER.matcher(fullyQualifiedName).replaceFirst("").replace('$', '.');
    }

    String description = "Replace a named constant with a literal value when you wish to remove the old constant. A `String` literal must include escaped quotes.";

    private static final String DECIMAL = "-?\\d+\\.\\d+";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        JavaVisitor<ExecutionContext> replacementVisitor = new JavaVisitor<ExecutionContext>() {
            @Nullable
            Expression literal;

            @Override
            public J visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                if (isConstant(fieldAccess.getName().getFieldType()) && isEvaluated(fieldAccess.getTarget())) {
                    return fieldAccess.withTarget(visitAndCast(fieldAccess.getTarget(), ctx));
                }
                if (isConstant(fieldAccess.getName().getFieldType())) {
                    maybeRemoveImport(owningType);
                    return replacement(fieldAccess, fieldAccess.getName().getFieldType());
                }
                return super.visitFieldAccess(fieldAccess, ctx);
            }

            @Override
            public J visitIdentifier(J.Identifier ident, ExecutionContext ctx) {
                JavaType.Variable fieldType = ident.getFieldType();
                if (isConstant(fieldType) && !isDeclaredName(ident)) {
                    // The subtype it is statically imported through, where that is how the file reaches it
                    maybeRemoveImport(TypeUtils.asFullyQualified(fieldType.getOwner()));
                    return replacement(ident, fieldType);
                }
                return super.visitIdentifier(ident, ctx);
            }

            private boolean isConstant(JavaType.@Nullable Variable varType) {
                return TypeUtils.isFieldDeclaredBy(varType, owningType, constantName);
            }

            /**
             * Java evaluates what is before the dot, unless it is only a name, and a literal would drop what that does.
             */
            private boolean isEvaluated(J target) {
                return !(target instanceof J.Identifier ||
                         target instanceof J.FieldAccess && ((J.FieldAccess) target).getName().getFieldType() == null);
            }

            private boolean isDeclaredName(J.Identifier ident) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                return parent instanceof J.VariableDeclarations.NamedVariable &&
                       ((J.VariableDeclarations.NamedVariable) parent).getName() == ident;
            }

            private J replacement(Expression reference, JavaType.Variable constant) {
                Space prefix = reference.getPrefix();
                if (literal == null) {
                    literal = buildLiteral(constant.getType());
                }
                if (!(literal instanceof J.Literal) && isKotlin()) {
                    // Kotlin has no cast of a primitive value
                    return reference;
                }
                Expression replacement = literal;
                if (replacement instanceof J.Literal && (isKotlin() || isGroovy())) {
                    J.Literal l = (J.Literal) replacement;
                    String source = isKotlin() ? kotlinSource(l) : groovySource(l);
                    if (source == null) {
                        return reference;
                    }
                    replacement = l.withValueSource(source);
                }
                // `a-MAX` would become `a--5`
                if (prefix.isEmpty() && replacement instanceof J.Literal && isNegative((J.Literal) replacement) && followsMinus()) {
                    replacement = new J.Parentheses<>(Tree.randomId(), Space.EMPTY, Markers.EMPTY, JRightPadded.build(replacement.withPrefix(Space.EMPTY)));
                }
                return replacement.withPrefix(prefix);
            }

            private boolean isKotlin() {
                return isIn("org.openrewrite.kotlin.tree.K$CompilationUnit");
            }

            private boolean isGroovy() {
                return isIn("org.openrewrite.groovy.tree.G$CompilationUnit");
            }

            private boolean isIn(String sourceFileType) {
                return sourceFileType.equals(getCursor().firstEnclosingOrThrow(JavaSourceFile.class).getClass().getName());
            }

            /**
             * The literal as Kotlin writes the same value, or null where it has no literal for it. Kotlin reads `$name`
             * in a string as a variable, and has no octal escapes or numbers and no suffix for a `double`.
             */
            private @Nullable String kotlinSource(J.Literal literal) {
                String source = requireNonNull(literal.getValueSource());
                Object value = literal.getValue();
                if (value instanceof String || value instanceof Character) {
                    return quotedSource(source);
                } else if (value instanceof Double) {
                    return source.matches(DECIMAL) ? source : value.toString();
                } else if (value instanceof Float) {
                    return source.matches(DECIMAL + "[fF]") ? source : value + "f";
                } else if (value instanceof Long) {
                    return value + "L";
                }
                return value instanceof Integer ? value.toString() : source;
            }

            /**
             * The literal as Groovy writes the same value, or null where it has no literal for it. Groovy reads `$name`
             * in a string as a variable, `'a'` as a string and `1.5` as a `BigDecimal`.
             */
            private @Nullable String groovySource(J.Literal literal) {
                String source = requireNonNull(literal.getValueSource());
                Object value = literal.getValue();
                if (value instanceof Character) {
                    return null;
                } else if (value instanceof String) {
                    return quotedSource(source);
                } else if (value instanceof Double) {
                    return (source.matches(DECIMAL) ? source : value) + "d";
                }
                return source;
            }

            private @Nullable String quotedSource(String source) {
                if (source.startsWith("\"\"\"")) {
                    return null;
                }
                StringBuilder quoted = new StringBuilder();
                for (int i = 0; i < source.length(); i++) {
                    char c = source.charAt(i);
                    if (c == '$') {
                        quoted.append("\\$");
                    } else if (c != '\\') {
                        quoted.append(c);
                    } else {
                        char escaped = source.charAt(++i);
                        if (escaped == 'f') {
                            quoted.append("\\u000c");
                        } else if (escaped == 's') {
                            quoted.append(' ');
                        } else if (escaped >= '0' && escaped <= '7') {
                            int end = i + 1;
                            while (end < i + (escaped <= '3' ? 3 : 2) && source.charAt(end) >= '0' && source.charAt(end) <= '7') {
                                end++;
                            }
                            quoted.append(String.format("\\u%04x", Integer.parseInt(source.substring(i, end), 8)));
                            i = end - 1;
                        } else {
                            quoted.append(c).append(escaped);
                        }
                    }
                }
                return quoted.toString();
            }

            private boolean isNegative(J.Literal literal) {
                return literal.getValueSource() != null && literal.getValueSource().startsWith("-");
            }

            private boolean followsMinus() {
                Object parent = getCursor().getParentTreeCursor().getValue();
                return parent instanceof J.Unary && ((J.Unary) parent).getOperator() == J.Unary.Type.Negative ||
                       parent instanceof J.Binary && ((J.Binary) parent).getOperator() == J.Binary.Type.Subtraction &&
                       ((J.Binary) parent).getRight() == getCursor().getValue();
            }

            /**
             * The literal as an expression of the constant's type. An `int` in place of a `long` could overflow or pick
             * another overload.
             */
            private Expression buildLiteral(@Nullable JavaType constantType) {
                Expression parsed = parse(literalValue);
                if (!(parsed instanceof J.Literal)) {
                    throw new IllegalArgumentException("Unknown literal type for literal value: " + literalValue);
                }
                if (constantType == parsed.getType() || !isNumeric(constantType) || !isNumeric(parsed.getType())) {
                    return parsed;
                }
                // In `0xFFFFFFFF`, the suffix would change the value
                return constantType == JavaType.Primitive.Long && parsed.getType() == JavaType.Primitive.Int &&
                       literalValue.matches("-?[1-9][\\d_]*|0") ?
                        parse(literalValue + "L") :
                        parse("(" + ((JavaType.Primitive) constantType).getKeyword() + ") " + literalValue);
            }

            private boolean isNumeric(@Nullable JavaType type) {
                return type == JavaType.Primitive.Byte || type == JavaType.Primitive.Char ||
                       type == JavaType.Primitive.Short || type == JavaType.Primitive.Int ||
                       type == JavaType.Primitive.Long || type == JavaType.Primitive.Float ||
                       type == JavaType.Primitive.Double;
            }

            private Expression parse(String expression) {
                J.CompilationUnit result = JavaParser.fromJavaVersion().build()
                        .parse("class $ { Object o = " + expression + "; }")
                        .findFirst()
                        .map(J.CompilationUnit.class::cast)
                        .orElseThrow(() -> new IllegalStateException("Expected to have one parsed compilation unit."));
                Expression initializer = ((J.VariableDeclarations) result.getClasses().get(0).getBody().getStatements().get(0))
                        .getVariables().get(0).getInitializer();
                return requireNonNull(initializer).withId(Tree.randomId());
            }
        };
        return Preconditions.check(
                new UsesType<>(owningType, true),
                replacementVisitor
        );
    }
}
