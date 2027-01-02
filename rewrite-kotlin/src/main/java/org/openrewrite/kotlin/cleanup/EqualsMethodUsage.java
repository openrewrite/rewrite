/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.kotlin.cleanup;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.java.tree.TypedTree;
import org.openrewrite.kotlin.KotlinParenthesizeVisitor;
import org.openrewrite.kotlin.KotlinParser;
import org.openrewrite.kotlin.KotlinVisitor;
import org.openrewrite.kotlin.marker.IsNullSafe;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.kotlin.tree.KotlinTypeUtils;
import org.openrewrite.marker.Markers;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Collections.singleton;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.Tree.randomId;

@Value
@EqualsAndHashCode(callSuper = false)
public class EqualsMethodUsage extends Recipe {
    private static final Set<String> BASIC_TYPES = new HashSet<>(Arrays.asList(
            "Boolean", "Byte", "Char", "Double", "Float", "Int", "Long", "Short", "String"));

    @SuppressWarnings("ALL")
    private static J.@Nullable Binary equalsBinaryTemplate;

    String displayName = "Structural equality tests should use `==` or `!=`";

    String description = "In Kotlin, `==` means structural equality and `!=` structural inequality and both map to the left-side " +
               "term’s `equals()` function. It is, therefore, redundant to call `equals()` as a function. Also, `==` and `!=` " +
               "are more general than `equals()` and `!equals()` because it allows either of both operands to be `null`.\n" +
               "Developers using `equals()` instead of `==` or `!=` is often the result of adapting styles from other " +
               "languages like Java, where `==` means reference equality and `!=` means reference inequality.\n" +
               "The `==` and `!=` operators are a more concise and elegant way to test structural equality than calling a function.";

    Set<String> tags = singleton("RSPEC-S6519");

    Duration estimatedEffortPerOccurrence = Duration.ofMinutes(3);

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        // `equals` can be a non-override overload on any type, so match it on any receiver.
        return Preconditions.check(new UsesMethod<>("*..* equals(..)"), new KotlinVisitor<ExecutionContext>() {
            @Override
            public J visitUnary(J.Unary unary, ExecutionContext ctx) {
                if (unary.getOperator() == J.Unary.Type.Not) {
                    Expression negated = unary.getExpression().unwrap();
                    if (negated instanceof J.MethodInvocation && isReplaceable((J.MethodInvocation) negated, getCursor())) {
                        Cursor unaryCursor = getCursor();
                        setCursor(new Cursor(unaryCursor, negated));
                        J.MethodInvocation method = (J.MethodInvocation) super.visitMethodInvocation((J.MethodInvocation) negated, ctx);
                        setCursor(unaryCursor);
                        return replace(method, J.Binary.Type.NotEqual, unary.getPrefix());
                    }
                }
                return super.visitUnary(unary, ctx);
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                boolean replaceable = isReplaceable(method, getCursor());
                method = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                return replaceable ? replace(method, J.Binary.Type.Equal, method.getPrefix()) : method;
            }

            private J replace(J.MethodInvocation method, J.Binary.Type operator, Space prefix) {
                J.Binary binary = buildEqualsBinary(requireNonNull(method.getSelect()), method.getArguments().get(0))
                        .withOperator(operator)
                        .withPrefix(prefix);
                return getCursor().getParentTreeCursor().getValue() instanceof J.Block ?
                        new K.ExpressionStatement(randomId(), binary) :
                        KotlinParenthesizeVisitor.maybeParenthesize(binary, getCursor());
            }
        });
    }

    private static boolean isReplaceable(J.MethodInvocation method, Cursor cursor) {
        // Don't transform safe-call method invocations (obj?.equals(other)) because
        // they have different null semantics than obj == other:
        // - obj?.equals(other) returns Boolean? (null if obj is null)
        // - obj == other returns Boolean (false if obj is null)
        if (!"equals".equals(method.getSimpleName()) ||
            method.getMethodType() == null ||
            method.getArguments().size() != 1 ||
            !KotlinTypeUtils.isOfClassType(method.getMethodType().getReturnType(), "kotlin.Boolean") ||
            method.getSelect() == null ||
            method.getMarkers().findFirst(IsNullSafe.class).isPresent()) {
            return false;
        }
        Expression left = method.getSelect();
        Expression right = method.getArguments().get(0);
        // `super` is no operand, and `equals(other = x)` names its argument
        if (left instanceof J.Identifier && "super".equals(((J.Identifier) left).getSimpleName()) ||
            right instanceof J.Assignment) {
            return false;
        }
        // `==` calls `equals(Any?)`, not an overload. Kotlin's own `String?.equals(String?)` gives the same result as `==`.
        JavaType.Method type = method.getMethodType();
        return (isAny(type.getParameterTypes().get(0)) || TypeUtils.isOfClassType(type.getDeclaringType(), "kotlin.text.StringsKt")) &&
               isComparable(left.getType(), right) &&
               !(mayBeFloatingPoint(left.getType()) && mayBeFloatingPoint(right.getType()) && narrowsToFloatingPoint(cursor));
    }

    private static boolean mayBeFloatingPoint(@Nullable JavaType type) {
        return isAny(type) || type instanceof JavaType.GenericTypeVariable || isFloatingPoint(type) ||
               TypeUtils.isOfClassType(type, "kotlin.Number") || TypeUtils.isOfClassType(type, "java.lang.Number") ||
               TypeUtils.isOfClassType(type, "kotlin.Comparable") || TypeUtils.isOfClassType(type, "java.lang.Comparable");
    }

    private static boolean isFloatingPoint(@Nullable JavaType type) {
        String basic = basicType(type);
        return "Double".equals(basic) || "Float".equals(basic);
    }

    /**
     * Whether the file checks for or casts to `Double` or `Float`. After `x is Double`, Kotlin compares an `x` of
     * type `Any` as a floating-point number, and its declared type doesn't show that.
     */
    private static boolean narrowsToFloatingPoint(Cursor cursor) {
        JavaSourceFile cu = cursor.firstEnclosingOrThrow(JavaSourceFile.class);
        return new KotlinVisitor<AtomicBoolean>() {
            @Override
            public J visitInstanceOf(J.InstanceOf instanceOf, AtomicBoolean found) {
                check(instanceOf.getClazz(), found);
                return super.visitInstanceOf(instanceOf, found);
            }

            @Override
            public J visitTypeCast(J.TypeCast typeCast, AtomicBoolean found) {
                check(typeCast.getClazz().getTree(), found);
                return super.visitTypeCast(typeCast, found);
            }

            private void check(J type, AtomicBoolean found) {
                J named = type instanceof J.NullableType ? ((J.NullableType) type).getTypeTree() : type;
                if (named instanceof TypedTree && isFloatingPoint(((TypedTree) named).getType())) {
                    found.set(true);
                }
            }
        }.reduce(cu, new AtomicBoolean()).get();
    }

    /**
     * Whether Kotlin accepts `==` between the two, and gives the result of `equals`. It rejects types that can't have
     * a value in common, such as `Int` and `Long`. Between two floating-point numbers, `==` follows IEEE 754, where
     * `NaN` is not equal to itself, and `0.0` equals `-0.0`.
     */
    private static boolean isComparable(@Nullable JavaType left, Expression right) {
        if (J.Literal.isLiteralValue(right, null)) {
            return true;
        }
        JavaType rightType = right.getType();
        if (isAny(left) || isAny(rightType)) {
            return true;
        }
        String leftBasic = basicType(left);
        String rightBasic = basicType(rightType);
        if (leftBasic != null && rightBasic != null) {
            return leftBasic.equals(rightBasic) && !isFloatingPoint(left);
        }
        // A basic type is final, so only its own supertypes can hold it, and those of other types are left alone
        return leftBasic == null && rightBasic == null &&
               (TypeUtils.isAssignableTo(left, rightType) || TypeUtils.isAssignableTo(rightType, left));
    }

    private static boolean isAny(@Nullable JavaType type) {
        return TypeUtils.isObject(type) || TypeUtils.isOfClassType(type, "kotlin.Any");
    }

    /**
     * The simple Kotlin name of a number, `Char`, `Boolean` or `String`, which the type model holds as a primitive,
     * a Java class or a Kotlin class.
     */
    private static @Nullable String basicType(@Nullable JavaType type) {
        JavaType.Primitive primitive = type instanceof JavaType.Primitive ? (JavaType.Primitive) type : null;
        if (primitive == null && type instanceof JavaType.FullyQualified) {
            String name = ((JavaType.FullyQualified) type).getFullyQualifiedName();
            if (name.startsWith("kotlin.") && BASIC_TYPES.contains(name.substring("kotlin.".length()))) {
                return name.substring("kotlin.".length());
            }
            primitive = JavaType.Primitive.fromClassName(name);
        }
        if (primitive == null || primitive == JavaType.Primitive.Null ||
            primitive == JavaType.Primitive.None || primitive == JavaType.Primitive.Void) {
            return null;
        }
        return primitive.name();
    }

    /**
     * Whether an expression ends in an `if`, `throw` or `return`, which would take in what follows the comparison.
     */
    private static boolean endsOpen(Expression e) {
        if (e instanceof K.StatementExpression) {
            Statement statement = ((K.StatementExpression) e).getStatement();
            return statement instanceof J.If || statement instanceof J.Throw || statement instanceof K.Return ||
                   statement instanceof J.Return;
        }
        return e instanceof J.Binary && endsOpen(((J.Binary) e).getRight()) ||
               e instanceof K.Binary && endsOpen(((K.Binary) e).getRight()) ||
               e instanceof J.Unary && endsOpen(((J.Unary) e).getExpression());
    }

    @SuppressWarnings("all")
    private static J.Binary buildEqualsBinary(Expression left, Expression right) {
        if (equalsBinaryTemplate == null) {
            K.CompilationUnit kcu = KotlinParser.builder().build()
                    .parse("fun method(a : String, b : String) {val isSame = a == b}")
                    .map(K.CompilationUnit.class::cast)
                    .findFirst()
                    .get();

            equalsBinaryTemplate = new KotlinVisitor<AtomicReference<J.Binary>>() {
                @Override
                public J visitBinary(J.Binary binary, AtomicReference<J.Binary> target) {
                    target.set(binary);
                    return binary;
                }
            }.reduce(kcu, new AtomicReference<J.Binary>()).get();
        }

        Space rhsPrefix = right.getPrefix();
        if (rhsPrefix.getWhitespace().isEmpty()) {
            rhsPrefix = rhsPrefix.withWhitespace(" ");
        }
        J.Binary binary = equalsBinaryTemplate.withId(randomId()).withLeft(left);
        if (endsOpen(right)) {
            return binary.withRight(new J.Parentheses<>(randomId(), rhsPrefix, Markers.EMPTY,
                    JRightPadded.build(right.<Expression>withPrefix(Space.EMPTY))));
        }
        right = right.withPrefix(rhsPrefix);
        Cursor rightCursor = new Cursor(new Cursor(new Cursor(null, Cursor.ROOT_VALUE), binary.withRight(right)), right);
        return binary.withRight(KotlinParenthesizeVisitor.maybeParenthesize(right, rightCursor));
    }
}
