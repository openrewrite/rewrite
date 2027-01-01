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
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.util.regex.Pattern;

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
            J.@Nullable Literal literal;

            @Override
            public J visitFieldAccess(J.FieldAccess fieldAccess, ExecutionContext ctx) {
                if (isConstant(fieldAccess.getName().getFieldType()) && isEvaluated(fieldAccess.getTarget())) {
                    return fieldAccess.withTarget((Expression) visitNonNull(fieldAccess.getTarget(), ctx));
                }
                if (isConstant(fieldAccess.getName().getFieldType())) {
                    maybeRemoveImport(owningType);
                    return buildLiteral().withPrefix(fieldAccess.getPrefix());
                }
                return super.visitFieldAccess(fieldAccess, ctx);
            }

            @Override
            public J visitIdentifier(J.Identifier ident, ExecutionContext ctx) {
                JavaType.Variable fieldType = ident.getFieldType();
                if (isConstant(fieldType) && !isDeclaredName(ident)) {
                    // The subtype it is statically imported through, where that is how the file reaches it
                    maybeRemoveImport(TypeUtils.asFullyQualified(fieldType.getOwner()));
                    return buildLiteral().withPrefix(ident.getPrefix());
                }
                return super.visitIdentifier(ident, ctx);
            }

            private boolean isConstant(JavaType.@Nullable Variable varType) {
                return TypeUtils.isFieldDeclaredBy(varType, owningType, constantName);
            }

            /**
             * Java evaluates what is before the dot, unless it is only a name, and a literal would drop what that does.
             */
            private boolean isEvaluated(Expression target) {
                return !(target instanceof J.Identifier ||
                         target instanceof J.FieldAccess && ((J.FieldAccess) target).getName().getFieldType() == null);
            }

            private boolean isDeclaredName(J.Identifier ident) {
                Object parent = getCursor().getParentTreeCursor().getValue();
                return parent instanceof J.VariableDeclarations.NamedVariable &&
                       ((J.VariableDeclarations.NamedVariable) parent).getName() == ident;
            }

            private J.Literal buildLiteral() {
                if (literal == null) {
                    JavaParser parser = JavaParser.fromJavaVersion().build();
                    J.CompilationUnit result = parser.parse("class $ { Object o = " + literalValue + "; }")
                            .findFirst()
                            .map(J.CompilationUnit.class::cast)
                            .orElseThrow(() -> new IllegalStateException("Expected to have one parsed compilation unit."));

                    J j = ((J.VariableDeclarations) result.getClasses().get(0).getBody().getStatements().get(0)).getVariables().get(0).getInitializer();
                    if (!(j instanceof J.Literal)) {
                        throw new IllegalArgumentException("Unknown literal type for literal value: " + literalValue);
                    }

                    J.Literal parsedLiteral = (J.Literal) j;
                    literal = parsedLiteral.withId(Tree.randomId());
                }
                return literal;
            }
        };
        return Preconditions.check(
                new UsesType<>(owningType, true),
                replacementVisitor
        );
    }
}
