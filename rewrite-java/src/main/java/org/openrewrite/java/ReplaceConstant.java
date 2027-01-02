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
                // `a-MAX` would become `a--5`
                if (prefix.isEmpty() && replacement instanceof J.Literal && isNegative((J.Literal) replacement) && followsMinus()) {
                    replacement = new J.Parentheses<>(Tree.randomId(), Space.EMPTY, Markers.EMPTY, JRightPadded.build(replacement.withPrefix(Space.EMPTY)));
                }
                return replacement.withPrefix(prefix);
            }

            private boolean isKotlin() {
                return "org.openrewrite.kotlin.tree.K$CompilationUnit".equals(
                        getCursor().firstEnclosingOrThrow(JavaSourceFile.class).getClass().getName());
            }

            private boolean isNegative(J.Literal literal) {
                return literal.getValueSource() != null && literal.getValueSource().startsWith("-");
            }

            /**
             * Whether a minus is right before the constant, which can also start the operand, as in {@code a-MAX*2}.
             */
            private boolean followsMinus() {
                Cursor cursor = getCursor();
                Cursor parent = cursor.getParentTreeCursor();
                while (parent.getValue() instanceof J.Binary && ((J.Binary) parent.getValue()).getLeft() == cursor.getValue() &&
                       ((J.Binary) parent.getValue()).getPrefix().isEmpty()) {
                    cursor = parent;
                    parent = cursor.getParentTreeCursor();
                }
                Object tree = parent.getValue();
                return tree instanceof J.Unary && ((J.Unary) tree).getOperator() == J.Unary.Type.Negative ||
                       tree instanceof J.Binary && ((J.Binary) tree).getOperator() == J.Binary.Type.Subtraction &&
                       ((J.Binary) tree).getRight() == cursor.getValue();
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
