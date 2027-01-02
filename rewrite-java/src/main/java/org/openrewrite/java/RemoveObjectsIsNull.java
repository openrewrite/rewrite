/*
 * Copyright 2022 the original author or authors.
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

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.cleanup.SimplifyBooleanExpressionVisitor;
import org.openrewrite.java.cleanup.UnnecessaryParenthesesVisitor;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Loop;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.Markers;

import java.util.concurrent.atomic.AtomicBoolean;

public class RemoveObjectsIsNull extends Recipe {
    private static final MethodMatcher IS_NULL = new MethodMatcher("java.util.Objects isNull(..)");
    private static final MethodMatcher NON_NULL = new MethodMatcher("java.util.Objects nonNull(..)");

    @Getter
    final String displayName = "Transform calls to `Objects.isNull(..)` and `Objects.nonNull(..)`";

    @Getter
    final String description = "Replace calls to `Objects.isNull(..)` and `Objects.nonNull(..)` with a simple null check. " +
        "Using these methods outside of stream predicates is not idiomatic.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return Preconditions.check(Preconditions.or(new UsesMethod<>(IS_NULL), new UsesMethod<>(NON_NULL)), new JavaVisitor<ExecutionContext>() {
            @Override
            public Expression visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                if (isStatement(method)) {
                    return m;
                }
                if (IS_NULL.matches(m)) {
                    return replace(m, "(#{any()}) == null", ctx);
                } else if (NON_NULL.matches(m)) {
                    return replace(m, "(#{any()}) != null", ctx);
                }
                return m;
            }

            private Expression replace(J.MethodInvocation m, String pattern, ExecutionContext ctx) {
                Expression argument = m.getArguments().get(0);
                JavaType type = argument.getType();
                boolean primitive = type instanceof JavaType.Primitive &&
                                    JavaType.Primitive.String != type && JavaType.Primitive.Null != type;
                if (primitive && !canDiscard(argument)) {
                    return m;
                }

                maybeRemoveImport("java.util.Objects");
                maybeRemoveImport("java.util.Objects." + m.getSimpleName());

                // Upcasted primitives are never null; simplify logic for use in SimplifyConstantIfBranchExecution
                if (primitive) {
                    boolean replacementValue = NON_NULL.matches(m);
                    return new J.Literal(Tree.randomId(), m.getPrefix(), Markers.EMPTY, replacementValue, String.valueOf(replacementValue), null, JavaType.Primitive.Boolean);
                }

                // Replace the method invocation with a simple null check
                Cursor parentTreeCursor = getCursor().getParentTreeCursor();
                if (!(parentTreeCursor.getValue() instanceof J.ControlParentheses) &&
                    !(parentTreeCursor.getValue() instanceof J.Parentheses)) {
                    pattern = '(' + pattern + ')';
                }
                parentTreeCursor.putMessage("SIMPLIFY_BOOLEAN_EXPRESSION", true);
                parentTreeCursor.putMessage("REMOVE_UNNECESSARY_PARENTHESES", true);
                return JavaTemplate.apply(pattern, getCursor(), m.getCoordinates().replace(), argument);
            }

            // A call can be a statement, but a comparison cannot
            private boolean isStatement(J.MethodInvocation method) {
                Cursor parentCursor = getCursor().getParentTreeCursor();
                Object parent = parentCursor.getValue();
                if (parent instanceof J.Case) {
                    J.Case c = (J.Case) parent;
                    boolean value = c.getType() == J.Case.Type.Rule &&
                                    parentCursor.getParentTreeCursor().getParentTreeCursor().getValue() instanceof J.SwitchExpression;
                    return !value && (c.getGuard() == null || !method.isScope(c.getGuard()));
                }
                if (parent instanceof J.Lambda) {
                    JavaType.FullyQualified type = TypeUtils.asFullyQualified(((J.Lambda) parent).getType());
                    return type != null && type.getMethods().stream()
                            .anyMatch(it -> it.hasFlags(Flag.Abstract) && it.getReturnType() == JavaType.Primitive.Void);
                }
                return parent instanceof J.Block || parent instanceof J.If || parent instanceof J.If.Else ||
                       parent instanceof Loop || parent instanceof J.Label ||
                       parent instanceof J.ForLoop.Control && !method.isScope(((J.ForLoop.Control) parent).getCondition());
            }

            // Evaluating the argument has no effect that the literal would lose
            private boolean canDiscard(Expression expression) {
                Expression e = expression.unwrap();
                if (e instanceof J.Binary) {
                    J.Binary binary = (J.Binary) e;
                    return binary.getOperator() != J.Binary.Type.Division && binary.getOperator() != J.Binary.Type.Modulo &&
                           canDiscard(binary.getLeft()) && canDiscard(binary.getRight());
                }
                if (e instanceof J.Unary) {
                    J.Unary unary = (J.Unary) e;
                    return !unary.getOperator().isModifying() && canDiscard(unary.getExpression());
                }
                return e instanceof J.Literal || e instanceof J.Identifier;
            }

            private boolean hasNullCheck(@Nullable J tree) {
                AtomicBoolean found = new AtomicBoolean();
                new JavaVisitor<AtomicBoolean>() {
                    @Override
                    public J visitLiteral(J.Literal literal, AtomicBoolean found) {
                        Object parent = getCursor().getParentTreeCursor().getValue();
                        if (literal.getType() == JavaType.Primitive.Null && parent instanceof J.Binary &&
                            literal.isScope(((J.Binary) parent).getRight())) {
                            found.set(true);
                        }
                        return literal;
                    }
                }.visit(tree, found);
                return found.get();
            }

            @Override
            public J postVisit(J tree, ExecutionContext ctx) {
                J j = super.postVisit(tree, ctx);
                if (Boolean.TRUE.equals(getCursor().pollMessage("SIMPLIFY_BOOLEAN_EXPRESSION"))) {
                    J simplified = new SimplifyBooleanExpressionVisitor() {
                        @Override
                        public J visitBlock(J.Block block, ExecutionContext ctx) {
                            return block;
                        }

                        @Override
                        public J visitCase(J.Case case_, ExecutionContext ctx) {
                            // The guard has nothing to do with a call behind the arrow
                            return case_;
                        }
                    }.visit(j, ctx, getCursor().getParentOrThrow());
                    // Without a null check, the condition of a loop or a guard can have become a constant, which
                    // can make other code unreachable
                    if (hasNullCheck(simplified)) {
                        j = simplified;
                    }
                }
                if (Boolean.TRUE.equals(getCursor().pollMessage("REMOVE_UNNECESSARY_PARENTHESES"))) {
                    j = new UnnecessaryParenthesesVisitor<>().visit(j, ctx, getCursor().getParentOrThrow());
                }
                // `return!Objects.isNull(a)` has no space that would keep `return` and `a` apart
                return j == null ? null : UnwrapParentheses.keepKeywordApart(tree, j, getCursor().getParentOrThrow());
            }
        });
    }
}
