/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.java.cleanup;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.ParenthesizeVisitor;
import org.openrewrite.java.search.SemanticallyEqual;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;

import static java.util.Collections.emptyList;

public class SimplifyBooleanExpressionVisitor extends JavaVisitor<ExecutionContext> {
    @Override
    public J visitAssert(J.Assert assertion, ExecutionContext ctx) {
        SourceFile source = getCursor().firstEnclosing(SourceFile.class);
        // Groovy power assertions (including Spock conditions) render the source expression
        // and record intermediate values. Preserve their input before visiting children,
        // even when a simplification would preserve the boolean result.
        // Use the tree type to avoid a dependency from rewrite-java to rewrite-groovy.
        if (source != null && "org.openrewrite.groovy.tree.G$CompilationUnit".equals(source.getClass().getName())) {
            return assertion;
        }
        return super.visitAssert(assertion, ctx);
    }

    @Override
    public J visitBinary(J.Binary binary, ExecutionContext ctx) {
        J j = super.visitBinary(binary, ctx);
        J.Binary asBinary = (J.Binary) j;
        // Replacing a primitive result with a boxed operand can remove unboxing or change overloads.
        if (getCursor().firstEnclosing(SourceFile.class) instanceof J.CompilationUnit &&
            (isBoxedBoolean(asBinary.getLeft()) || isBoxedBoolean(asBinary.getRight()))) {
            return asBinary;
        }

        if (asBinary.getOperator() == J.Binary.Type.And) {
            if (isLiteralFalse(asBinary.getLeft()) && !declaresPatternVariable(asBinary.getRight())) {
                j = asBinary.getLeft();
            } else if (isLiteralFalse(asBinary.getRight()) && shouldSimplifyShortCircuitOn(asBinary.getLeft()) &&
                       canDiscardEvaluation(asBinary.getLeft())) {
                j = asBinary.getRight().withPrefix(asBinary.getRight().getPrefix().withWhitespace(""));
            } else if (isLiteralTrue(asBinary.getLeft())) {
                j = asBinary.getRight();
            } else if (isLiteralTrue(asBinary.getRight()) && shouldSimplifyShortCircuitOn(asBinary.getLeft())) {
                j = asBinary.getLeft().withPrefix(asBinary.getLeft().getPrefix().withWhitespace(""));
            } else if (!(asBinary.getLeft() instanceof MethodCall) && shouldSimplifyShortCircuitOn(asBinary.getLeft()) &&
                       canDiscardEvaluation(asBinary.getLeft()) && SemanticallyEqual.areEqual(asBinary.getLeft(), asBinary.getRight())) {
                j = asBinary.getLeft();
            }
        } else if (asBinary.getOperator() == J.Binary.Type.Or) {
            if (isLiteralTrue(asBinary.getLeft()) && !declaresPatternVariable(asBinary.getRight())) {
                j = asBinary.getLeft();
            } else if (isLiteralTrue(asBinary.getRight()) && shouldSimplifyShortCircuitOn(asBinary.getLeft()) &&
                       canDiscardEvaluation(asBinary.getLeft())) {
                j = asBinary.getRight().withPrefix(asBinary.getRight().getPrefix().withWhitespace(""));
            } else if (isLiteralFalse(asBinary.getLeft())) {
                j = asBinary.getRight();
            } else if (isLiteralFalse(asBinary.getRight()) && shouldSimplifyShortCircuitOn(asBinary.getLeft())) {
                j = asBinary.getLeft().withPrefix(asBinary.getLeft().getPrefix().withWhitespace(""));
            } else if (!(asBinary.getLeft() instanceof MethodCall) && shouldSimplifyShortCircuitOn(asBinary.getLeft()) &&
                       canDiscardEvaluation(asBinary.getLeft()) && SemanticallyEqual.areEqual(asBinary.getLeft(), asBinary.getRight())) {
                j = asBinary.getLeft();
            }
        } else if (asBinary.getOperator() == J.Binary.Type.Equal) {
            if (isLiteralTrue(asBinary.getLeft())) {
                if (shouldSimplifyEqualsOn(asBinary.getRight())) {
                    j = asBinary.getRight().withPrefix(asBinary.getRight().getPrefix().withWhitespace(""));
                }
            } else if (isLiteralTrue(asBinary.getRight())) {
                if (shouldSimplifyEqualsOn(asBinary.getLeft())) {
                    j = asBinary.getLeft().withPrefix(asBinary.getLeft().getPrefix().withWhitespace(" "));
                }
            } else if (isLiteralFalse(asBinary.getLeft())) {
                if (shouldSimplifyEqualsOn(asBinary.getRight())) {
                    j = not(asBinary.getRight());
                }
            } else if (isLiteralFalse(asBinary.getRight())) {
                if (shouldSimplifyEqualsOn(asBinary.getLeft())) {
                    j = not(asBinary.getLeft());
                }
            } else {
                j = maybeReplaceCompareWithNull(asBinary, true);
                if (j == asBinary) {
                    // If null comparison didn't apply, try numeric comparison
                    Boolean result = compareNumericLiterals(asBinary);
                    if (result != null) {
                        j = booleanLiteral(asBinary, result);
                    }
                }
            }
        } else if (asBinary.getOperator() == J.Binary.Type.NotEqual) {
            if (isLiteralFalse(asBinary.getLeft())) {
                if (shouldSimplifyEqualsOn(asBinary.getRight())) {
                    j = asBinary.getRight().withPrefix(asBinary.getRight().getPrefix().withWhitespace(""));
                }
            } else if (isLiteralFalse(asBinary.getRight())) {
                if (shouldSimplifyEqualsOn(asBinary.getLeft())) {
                    j = asBinary.getLeft().withPrefix(asBinary.getLeft().getPrefix().withWhitespace(" "));
                }
            } else if (isLiteralTrue(asBinary.getLeft())) {
                if (shouldSimplifyEqualsOn(asBinary.getRight())) {
                    j = not(asBinary.getRight());
                }
            } else if (isLiteralTrue(asBinary.getRight())) {
                if (shouldSimplifyEqualsOn(asBinary.getLeft())) {
                    j = not(asBinary.getLeft());
                }
            } else {
                j = maybeReplaceCompareWithNull(asBinary, false);
                if (j == asBinary) {
                    // If null comparison didn't apply, try numeric comparison
                    Boolean result = compareNumericLiterals(asBinary);
                    if (result != null) {
                        j = booleanLiteral(asBinary, result);
                    }
                }
            }
        } else if (asBinary.getOperator() == J.Binary.Type.LessThan ||
                   asBinary.getOperator() == J.Binary.Type.GreaterThan ||
                   asBinary.getOperator() == J.Binary.Type.LessThanOrEqual ||
                   asBinary.getOperator() == J.Binary.Type.GreaterThanOrEqual) {
            // Simplify numeric literal comparisons
            Boolean result = compareNumericLiterals(asBinary);
            if (result != null) {
                j = booleanLiteral(asBinary, result);
            }
        }
        if (asBinary != j) {
            j = j.withPrefix(asBinary.getPrefix());
        }
        return j;
    }

    @Override
    public <T extends J> J visitParentheses(J.Parentheses<T> parens, ExecutionContext ctx) {
        J j = super.visitParentheses(parens, ctx);
        if (j != parens && j instanceof J.Parentheses) {
            j = new UnnecessaryParenthesesVisitor<>().visit(j, ctx, getCursor().getParentOrThrow());
        }
        return j;
    }

    @Override
    public J visitUnary(J.Unary unary, ExecutionContext ctx) {
        if (unary.getOperator() == J.Unary.Type.Not &&
            unary.getExpression().unwrap() instanceof J.Unary &&
            ((J.Unary) unary.getExpression().unwrap()).getOperator() == J.Unary.Type.Not) {
            SourceFile source = getCursor().firstEnclosing(SourceFile.class);
            // Avoid a dependency from rewrite-java to rewrite-groovy. The tree type, rather than
            // the file extension, identifies Groovy even when a source path has been changed.
            if (source != null && "org.openrewrite.groovy.tree.G$CompilationUnit".equals(source.getClass().getName())) {
                // Spock's compiler uses double logical negation to disable condition rendering.
                // Preserve the whole expression before visiting children can invert a comparison.
                return unary;
            }
        }
        J j = super.visitUnary(unary, ctx);
        if (j instanceof J.Unary) {
            J.Unary asUnary = (J.Unary) j;

            if (asUnary.getOperator() == J.Unary.Type.Not) {
                j = unpackExpression(asUnary.getExpression(), asUnary);
                if (j instanceof Expression) {
                    j = ParenthesizeVisitor.maybeParenthesize((Expression) j, getCursor());
                }
            }
            if (asUnary != j) {
                j = j.withPrefix(asUnary.getPrefix());
            }
        }
        return j;
    }

    @Override
    public J visitTernary(J.Ternary ternary, ExecutionContext executionContext) {
        J j = super.visitTernary(ternary, executionContext);
        if (j instanceof J.Ternary) {
            J.Ternary asTernary = (J.Ternary) j;
            if (asTernary.getCondition() instanceof J.Unary &&
                ((J.Unary) asTernary.getCondition()).getOperator() == J.Unary.Type.Not) {
                Expression negated = maybeNegate(asTernary.getCondition());
                if (negated != asTernary.getCondition()) {
                    j = asTernary
                            .withCondition(negated)
                            .withTruePart(asTernary.getFalsePart())
                            .withFalsePart(asTernary.getTruePart());
                }
            } else if (asTernary.getCondition() instanceof J.Literal) {
                if (isLiteralTrue(asTernary.getCondition())) {
                    j = asTernary.getTruePart();
                } else if (isLiteralFalse(asTernary.getCondition())) {
                    j = asTernary.getFalsePart();
                }
            } else if (asTernary.getCondition() instanceof J.Parentheses) {
                J.Parentheses<Expression> parenthesized = (J.Parentheses<Expression>) asTernary.getCondition();
                if (parenthesized.getTree() instanceof J.Literal) {
                    if (isLiteralTrue(parenthesized.getTree())) {
                        j = asTernary.getTruePart();
                    } else if (isLiteralFalse(parenthesized.getTree())) {
                        j = asTernary.getFalsePart();
                    }
                }
            }
        }
        if (j instanceof Expression && changesPrimitiveType(ternary, (Expression) j) &&
            getCursor().firstEnclosing(SourceFile.class) instanceof J.CompilationUnit) {
            return ternary;
        }
        return j;
    }

    private static boolean declaresPatternVariable(Expression expression) {
        AtomicBoolean found = new AtomicBoolean();
        new JavaVisitor<AtomicBoolean>() {
            @Override
            public J visitInstanceOf(J.InstanceOf instanceOf, AtomicBoolean found) {
                if (instanceOf.getPattern() != null) {
                    found.set(true);
                }
                return super.visitInstanceOf(instanceOf, found);
            }
        }.visit(expression, found);
        return found.get();
    }

    private static boolean contains(Expression expression, BiPredicate<J, Object> match) {
        AtomicBoolean found = new AtomicBoolean();
        new JavaVisitor<AtomicBoolean>() {
            @Override
            public J preVisit(J tree, AtomicBoolean found) {
                if (match.test(tree, getCursor().getParentOrThrow().getValue())) {
                    found.set(true);
                }
                if (found.get()) {
                    stopAfterPreVisit();
                }
                return tree;
            }
        }.visit(expression, found);
        return found.get();
    }

    private static boolean isGroovyPropertyRead(J tree, Object parent) {
        if (tree instanceof J.Identifier) {
            if (parent instanceof J.MethodInvocation && ((J.MethodInvocation) parent).getName() == tree) {
                return false;
            }
            JavaType.Variable variable = ((J.Identifier) tree).getFieldType();
            return variable == null || !(variable.getOwner() instanceof JavaType.Method);
        }
        return tree instanceof J.FieldAccess;
    }

    private boolean isKotlinSmartCastCheck(J tree) {
        if (tree instanceof J.Binary) {
            J.Binary binary = (J.Binary) tree;
            return (binary.getOperator() == J.Binary.Type.Equal || binary.getOperator() == J.Binary.Type.NotEqual) &&
                   (isNullLiteral(binary.getLeft().unwrap()) || isNullLiteral(binary.getRight().unwrap()));
        }
        return tree instanceof J.InstanceOf;
    }

    private boolean canDiscardEvaluation(Expression expression) {
        SourceFile source = getCursor().firstEnclosing(SourceFile.class);
        if (!(source instanceof J.CompilationUnit)) {
            if (source != null && "org.openrewrite.groovy.tree.G$CompilationUnit".equals(source.getClass().getName())) {
                // A Groovy property read can invoke a getter.
                return !contains(expression, SimplifyBooleanExpressionVisitor::isGroovyPropertyRead);
            }
            if (source != null && "org.openrewrite.kotlin.tree.K$CompilationUnit".equals(source.getClass().getName())) {
                // Kotlin type and null checks can establish smart casts outside the condition.
                return !contains(expression, (tree, parent) -> isKotlinSmartCastCheck(tree));
            }
            return true;
        }
        expression = expression.unwrap();
        if (expression instanceof J.Literal) {
            return true;
        }
        if (expression instanceof J.Identifier) {
            JavaType.Variable variable = ((J.Identifier) expression).getFieldType();
            return variable != null && !variable.hasFlags(Flag.Volatile) && !variable.hasFlags(Flag.Static);
        }
        if (expression instanceof J.Binary) {
            J.Binary binary = (J.Binary) expression;
            return binary.getOperator() != J.Binary.Type.Division && binary.getOperator() != J.Binary.Type.Modulo &&
                   isPrimitiveOperand(binary.getLeft()) && isPrimitiveOperand(binary.getRight()) &&
                   canDiscardEvaluation(binary.getLeft()) && canDiscardEvaluation(binary.getRight());
        }
        if (expression instanceof J.Unary) {
            J.Unary unary = (J.Unary) expression;
            return (unary.getOperator() == J.Unary.Type.Not || unary.getOperator() == J.Unary.Type.Positive ||
                    unary.getOperator() == J.Unary.Type.Negative || unary.getOperator() == J.Unary.Type.Complement) &&
                   isPrimitiveOperand(unary.getExpression()) && canDiscardEvaluation(unary.getExpression());
        }
        // Calls, field/array access, casts and assignments can have effects or throw.
        return false;
    }

    private static boolean isPrimitiveOperand(Expression expression) {
        return expression.getType() instanceof JavaType.Primitive && expression.getType() != JavaType.Primitive.String;
    }

    /**
     * `true ? 1 : 2.0` is the double 1.0, and `true ? boxed : 0` unboxes, so the operand alone is not the same value.
     */
    private static boolean changesPrimitiveType(J.Ternary ternary, Expression replacement) {
        JavaType type = ternary.getType();
        return type instanceof JavaType.Primitive && type != JavaType.Primitive.String && type != JavaType.Primitive.Null &&
               replacement.getType() != null && replacement.getType() != type;
    }

    private static boolean isBoxedBoolean(Expression expression) {
        return TypeUtils.isAssignableTo("java.lang.Boolean", expression.getType());
    }

    private Expression unpackExpression(Expression expr, Expression j) {
        if (isLiteralTrue(expr)) {
            j = ((J.Literal) expr).withValue(false).withValueSource("false");
        } else if (isLiteralFalse(expr)) {
            j = ((J.Literal) expr).withValue(true).withValueSource("true");
        } else if (expr instanceof J.Unary && ((J.Unary) expr).getOperator() == J.Unary.Type.Not) {
            if (canSimplifyDoubleNegation(((J.Unary) expr).getExpression())) {
                j = ((J.Unary) expr).getExpression();
            }
        } else if (expr instanceof J.Parentheses) {
            J parenthesized = ((J.Parentheses<?>) expr).getTree();
            if (parenthesized instanceof J.Binary) {
                J.Binary binary = (J.Binary) parenthesized;
                if (isComparison(binary.getLeft()) || isComparison(binary.getRight())) {
                    return j;
                }
                J.Binary.Type negated = maybeNegate(binary);
                if (negated != binary.getOperator()) {
                    j = binary.withOperator(negated).withPrefix(j.getPrefix());
                }
            } else if (parenthesized instanceof J.Unary) {
                J.Unary unary1 = (J.Unary) parenthesized;
                J.Unary.Type operator = unary1.getOperator();
                if (operator == J.Unary.Type.Not && canSimplifyDoubleNegation(unary1.getExpression())) {
                    j = unary1.getExpression().withPrefix(j.getPrefix());
                }
            } else if (parenthesized instanceof J.Ternary) {
                J.Ternary ternary = (J.Ternary) parenthesized;
                j = ternary
                        .withTruePart(maybeNegate(ternary.getTruePart()))
                        .withFalsePart(maybeNegate(ternary.getFalsePart()))
                        .withPrefix(j.getPrefix());
            } else if (parenthesized instanceof Expression) {
                j = unpackExpression((Expression) parenthesized, j);
            }
        }
        return j;
    }

    private Expression maybeNegate(Expression expr) {
        if (expr instanceof J.Binary) {
            J.Binary binary = (J.Binary) expr;
            if (!isComparison(binary.getLeft()) && !isComparison(binary.getRight())) {
                J.Binary.Type negated = maybeNegate(binary);
                if (negated != binary.getOperator()) {
                    return binary.withOperator(negated).withPrefix(expr.getPrefix());
                }
            }
        } else if (expr instanceof J.Unary && ((J.Unary) expr).getOperator() == J.Unary.Type.Not) {
            return ((J.Unary) expr).getExpression().withPrefix(expr.getPrefix());
        } else if (expr instanceof J.Ternary) {
            // The negation of `c ? t : f` is `c ? !t : !f`. Flipping the condition and swapping the
            // branches instead would preserve the ternary's value rather than negate it.
            J.Ternary ternary = (J.Ternary) expr;
            return ternary
                    .withTruePart(maybeNegate(ternary.getTruePart()))
                    .withFalsePart(maybeNegate(ternary.getFalsePart()))
                    .withPrefix(expr.getPrefix());
        } else if (isLiteralTrue(expr)) {
            return ((J.Literal) expr).withValue(false).withValueSource("false");
        } else if (isLiteralFalse(expr)) {
            return ((J.Literal) expr).withValue(true).withValueSource("true");
        }
        return not(expr).withPrefix(expr.getPrefix());
    }

    private static boolean isKnownIntegral(@Nullable JavaType type) {
        return type == JavaType.Primitive.Byte || type == JavaType.Primitive.Short ||
               type == JavaType.Primitive.Int || type == JavaType.Primitive.Long ||
               type == JavaType.Primitive.Char ||
               TypeUtils.isOfClassType(type, "java.lang.Byte") ||
               TypeUtils.isOfClassType(type, "java.lang.Short") ||
               TypeUtils.isOfClassType(type, "java.lang.Integer") ||
               TypeUtils.isOfClassType(type, "java.lang.Long") ||
               TypeUtils.isOfClassType(type, "java.lang.Character");
    }

    private J.Binary.Type maybeNegate(J.Binary binary) {
        switch (binary.getOperator()) {
            case LessThan:
            case GreaterThan:
            case LessThanOrEqual:
            case GreaterThanOrEqual:
                // Ordered floating-point comparisons are not complementary when either operand is NaN.
                if (!isKnownIntegral(binary.getLeft().getType()) || !isKnownIntegral(binary.getRight().getType())) {
                    return binary.getOperator();
                }
                break;
        }
        switch (binary.getOperator()) {
            case LessThan:
                return J.Binary.Type.GreaterThanOrEqual;
            case GreaterThan:
                return J.Binary.Type.LessThanOrEqual;
            case LessThanOrEqual:
                return J.Binary.Type.GreaterThan;
            case GreaterThanOrEqual:
                return J.Binary.Type.LessThan;
            case Equal:
                return J.Binary.Type.NotEqual;
            case NotEqual:
                return J.Binary.Type.Equal;
            default:
                return binary.getOperator();
        }
    }

    private boolean isComparison(Expression expr) {
        if (expr instanceof J.Binary) {
            switch (((J.Binary) expr).getOperator()) {
                case LessThan:
                case GreaterThan:
                case LessThanOrEqual:
                case GreaterThanOrEqual:
                case Equal:
                case NotEqual:
                    return true;
            }
        }
        return false;
    }

    private static final MethodMatcher IS_EMPTY = new MethodMatcher("java.lang.String isEmpty()");
    private static final MethodMatcher EQUALS = new MethodMatcher("java.lang.String equals(java.lang.Object)");

    @Override
    public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext executionContext) {
        J j = super.visitMethodInvocation(method, executionContext);
        J.MethodInvocation asMethod = (J.MethodInvocation) j;
        Object parent = getCursor().getParentTreeCursor().getValue();
        // A method invocation can be a statement, but a boolean literal cannot. Visit the children
        // first so that expressions in the select and arguments can still be simplified.
        if (parent instanceof J.Block || parent instanceof J.If || parent instanceof J.If.Else ||
            parent instanceof Loop || parent instanceof J.Label ||
            parent instanceof J.ForLoop.Control &&
            !method.isScope(((J.ForLoop.Control) parent).getCondition()) ||
            parent instanceof J.Case && ((J.Case) parent).getStatements().stream().anyMatch(method::isScope)) {
            return asMethod;
        }
        Expression select = asMethod.getSelect();
        if (IS_EMPTY.matches(asMethod) &&
            select instanceof J.Literal &&
            select.getType() == JavaType.Primitive.String) {
            return booleanLiteral(method, J.Literal.isLiteralValue(select, ""));
        } else if (EQUALS.matches(asMethod)) {
            Expression arg = asMethod.getArguments().get(0);
            if (arg instanceof J.Literal && select instanceof J.Literal) {
                return booleanLiteral(method, ((J.Literal) select).getValue().equals(((J.Literal) arg).getValue()));
            }
        }
        return j;
    }

    private boolean isLiteralTrue(@Nullable Expression expression) {
        return expression instanceof J.Literal && ((J.Literal) expression).getValue() == Boolean.valueOf(true);
    }

    private boolean isLiteralFalse(@Nullable Expression expression) {
        return expression instanceof J.Literal && ((J.Literal) expression).getValue() == Boolean.valueOf(false);
    }

    private boolean isNullLiteral(Expression expression) {
        return expression instanceof J.Literal && ((J.Literal) expression).getType() == JavaType.Primitive.Null;
    }

    private boolean isNonNullLiteral(Expression expression) {
        return expression instanceof J.Literal && ((J.Literal) expression).getType() != JavaType.Primitive.Null;
    }

    private static boolean isNumericLiteral(Expression expression) {
        return expression instanceof J.Literal &&
                expression.getType() instanceof JavaType.Primitive &&
                ((JavaType.Primitive) expression.getType()).isNumeric();
    }

    private static boolean isIntegralType(Expression expression) {
        if (!(expression instanceof J.Literal)) {
            return false;
        }
        JavaType type = expression.getType();
        return type == JavaType.Primitive.Byte ||
               type == JavaType.Primitive.Short ||
               type == JavaType.Primitive.Int ||
               type == JavaType.Primitive.Long;
    }

    private @Nullable Boolean compareNumericLiterals(J.Binary binary) {
        if (!isNumericLiteral(binary.getLeft()) || !isNumericLiteral(binary.getRight())) {
            return null;
        }

        Object leftValue = ((J.Literal) binary.getLeft()).getValue();
        Object rightValue = ((J.Literal) binary.getRight()).getValue();

        if (!(leftValue instanceof Number) || !(rightValue instanceof Number)) {
            return null;
        }

        // If both operands are integral types, compare as long to avoid precision loss
        if (isIntegralType(binary.getLeft()) && isIntegralType(binary.getRight())) {
            long left = ((Number) leftValue).longValue();
            long right = ((Number) rightValue).longValue();

            switch (binary.getOperator()) {
                case LessThan:
                    return left < right;
                case GreaterThan:
                    return left > right;
                case LessThanOrEqual:
                    return left <= right;
                case GreaterThanOrEqual:
                    return left >= right;
                case Equal:
                    return left == right;
                case NotEqual:
                    return left != right;
                default:
                    return null;
            }
        } else {
            // Java promotes to float unless one operand is double. Widen the rounded float
            // values to double only after promotion, so integral operands keep float's rounding.
            boolean promoteToFloat = binary.getLeft().getType() != JavaType.Primitive.Double &&
                    binary.getRight().getType() != JavaType.Primitive.Double;
            double left = promoteToFloat ? ((Number) leftValue).floatValue() : ((Number) leftValue).doubleValue();
            double right = promoteToFloat ? ((Number) rightValue).floatValue() : ((Number) rightValue).doubleValue();

            switch (binary.getOperator()) {
                case LessThan:
                    return left < right;
                case GreaterThan:
                    return left > right;
                case LessThanOrEqual:
                    return left <= right;
                case GreaterThanOrEqual:
                    return left >= right;
                case Equal:
                    return Double.compare(left, right) == 0;
                case NotEqual:
                    return Double.compare(left, right) != 0;
                default:
                    return null;
            }
        }
    }

    private J maybeReplaceCompareWithNull(J.Binary asBinary, boolean valueIfEqual) {
        Expression left = asBinary.getLeft();
        Expression right = asBinary.getRight();

        boolean leftIsNull = isNullLiteral(left);
        boolean rightIsNull = isNullLiteral(right);
        if (leftIsNull && rightIsNull) {
            return booleanLiteral(asBinary, valueIfEqual);
        }
        boolean leftIsNonNullLiteral = isNonNullLiteral(left);
        boolean rightIsNonNullLiteral = isNonNullLiteral(right);
        if ((leftIsNull && rightIsNonNullLiteral) || (rightIsNull && leftIsNonNullLiteral)) {
            return booleanLiteral(asBinary, !valueIfEqual);
        }

        return asBinary;
    }

    private static J.Literal booleanLiteral(J j, boolean value) {
        return new J.Literal(Tree.randomId(),
                j.getPrefix(),
                j.getMarkers(),
                value,
                String.valueOf(value),
                emptyList(),
                JavaType.Primitive.Boolean);
    }

    private static J.Unary not(Expression sideRetained) {
        if (!(sideRetained instanceof J.FieldAccess) &&
            !(sideRetained instanceof J.Identifier) &&
            !(sideRetained instanceof J.Literal) &&
            !(sideRetained instanceof J.MethodInvocation) &&
            !(sideRetained instanceof J.Parentheses) &&
            !(sideRetained instanceof J.Unary)) {
            sideRetained = new J.Parentheses<>(Tree.randomId(),
                    sideRetained.getPrefix(),
                    Markers.EMPTY,
                    JRightPadded.build(sideRetained.withPrefix(Space.EMPTY)));
        }
        return new J.Unary(Tree.randomId(),
                sideRetained.getPrefix(),
                sideRetained.getMarkers(),
                JLeftPadded.build(J.Unary.Type.Not),
                sideRetained
                        .withPrefix(Space.EMPTY)
                        .withMarkers(Markers.EMPTY),
                JavaType.Primitive.Boolean);
    }

    /**
     * A boxed Java {@code Boolean} must still be unboxed, so {@code !!x} can only become
     * {@code x} when the operand is primitive boolean. In JavaScript/TypeScript and Groovy,
     * {@code !!x} is an idiomatic boolean coercion that converts any truthy/falsy value
     * to a strict boolean. In those cases, simplifying {@code !!x} to {@code x} changes
     * semantics when {@code x} is not boolean-typed.
     */
    private boolean canSimplifyDoubleNegation(Expression innerExpression) {
        return isBooleanValued(innerExpression);
    }

    /**
     * Determines whether an equals comparison with a boolean literal can be simplified.
     * <p>
     * For primitive Java booleans, {@code x == true} can be simplified to {@code x}.
     * In Kotlin and other languages, nullable types like {@code Boolean?} compared
     * with {@code == true} have different semantics than using the value directly,
     * e.g. {@code nullableBoolean == true} evaluates to {@code false} when null,
     * whereas using {@code nullableBoolean} directly would be a type error.
     * <p>
     * For non-Java languages, simplification is only allowed when the expression
     * type is primitive boolean (non-nullable).
     *
     * @param j the expression to simplify
     * @return true if the equals comparison can be safely simplified
     */
    protected boolean shouldSimplifyEqualsOn(J j) {
        if (getCursor().firstEnclosing(SourceFile.class) instanceof J.CompilationUnit) {
            return true;
        }
        return j instanceof Expression && ((Expression) j).getType() == JavaType.Primitive.Boolean;
    }

    /**
     * Determines whether a short-circuit expression with a boolean literal operand can be simplified,
     * e.g. {@code x && true}, {@code x && false}, {@code x || true}, or {@code x || false}.
     * <p>
     * In Java, {@code &&} and {@code ||} are boolean-only, so these always simplify to {@code x} or the
     * literal. In JavaScript/TypeScript, {@code &&}/{@code ||} return one of
     * their operands unchanged based on truthiness, so {@code x || false} yields {@code false} when
     * {@code x} is falsy (e.g. {@code undefined}) rather than the original value. Simplifying then
     * changes semantics unless {@code x} is boolean-typed. Groovy also coerces non-boolean operands,
     * so replacing a boolean result with an operand can change its type and value.
     *
     * @param nonLiteralOperand the operand that is not the boolean literal
     * @return true if the short-circuit expression can be safely simplified
     */
    protected boolean shouldSimplifyShortCircuitOn(J nonLiteralOperand) {
        if (getCursor().firstEnclosing(SourceFile.class) instanceof J.CompilationUnit) {
            return true;
        }
        return nonLiteralOperand instanceof Expression && isBooleanValued((Expression) nonLiteralOperand);
    }

    private boolean isBooleanValued(Expression expression) {
        if (expression instanceof J.Binary) {
            J.Binary binary = (J.Binary) expression;
            switch (binary.getOperator()) {
                case LessThan:
                case GreaterThan:
                case LessThanOrEqual:
                case GreaterThanOrEqual:
                case Equal:
                case NotEqual:
                    return true;
                case And:
                case Or:
                    return isBooleanValued(binary.getLeft()) && isBooleanValued(binary.getRight());
                default:
                    return false;
            }
        }
        if (expression instanceof J.Parentheses) {
            J tree = ((J.Parentheses<?>) expression).getTree();
            return tree instanceof Expression && isBooleanValued((Expression) tree);
        }
        if (expression instanceof J.Unary) {
            return ((J.Unary) expression).getOperator() == J.Unary.Type.Not;
        }
        if (expression instanceof J.Literal) {
            return ((J.Literal) expression).getValue() instanceof Boolean;
        }
        return expression.getType() == JavaType.Primitive.Boolean;
    }
}
