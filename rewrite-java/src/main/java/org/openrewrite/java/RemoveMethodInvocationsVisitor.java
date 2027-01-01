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
package org.openrewrite.java;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.*;

import java.util.*;
import java.util.function.Predicate;

import static java.util.stream.Collectors.toMap;

/**
 * This visitor removes method calls matching some criteria.
 * Tries to intelligently remove within chains without breaking other methods in the chain.
 */
public class RemoveMethodInvocationsVisitor extends JavaVisitor<ExecutionContext> {
    /**
     * The ids of children whose visit decided they're removed, kept on their parent's cursor for its visit to act on.
     */
    private static final String TO_BE_REMOVED = RemoveMethodInvocationsVisitor.class.getName() + ".TO_BE_REMOVED";

    private final Map<MethodMatcher, Predicate<List<Expression>>> matchers;

    public RemoveMethodInvocationsVisitor(Map<MethodMatcher, Predicate<List<Expression>>> matchers) {
        this.matchers = matchers;
    }

    public RemoveMethodInvocationsVisitor(List<String> methodSignatures) {
        this(methodSignatures.stream().collect(toMap(
            MethodMatcher::new,
            signature -> args -> true
        )));
    }

    @Override
    public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
        J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

        if (inMethodCallChain()) {
            List<Expression> newArgs = ListUtils.map(m.getArguments(), arg -> (Expression) this.visit(arg, ctx));
            return m.withArguments(newArgs);
        }

        J j = removeMethods(m, 0, isLambdaBody(), new Stack<>());
        if (j == null && needsBody()) {
            j = J.Block.createEmptyBlock();
        } else if (j != null && !(j instanceof Statement) && holdsStatement()) {
            return m;
        }
        //noinspection DataFlowIssue allow returning null to remove the element
        return j == null ? null : j.withPrefix(m.getPrefix());
    }

    private @Nullable J removeMethods(@Nullable Expression expression, int depth, boolean isLambdaBody, Stack<Space> selectAfter) {
        if (!(expression instanceof J.MethodInvocation) || ((J.MethodInvocation) expression).getMethodType() == null) {
            return expression;
        }

        J.MethodInvocation m = (J.MethodInvocation) expression;
        boolean isStatic = m.getMethodType().hasFlags(Flag.Static);

        if (isStatic && !isStatementInParentBlock(m)) {
            return expression;
        }

        boolean isStatement = isStatement();

        if (matchers.entrySet().stream().anyMatch(entry -> matches(m, entry.getKey(), entry.getValue()))) {
            boolean hasSameReturnType = m.getSelect() != null && TypeUtils.isAssignableTo(m.getMethodType().getReturnType(), m.getSelect().getType());
            boolean isVoidLambdaBody = isLambdaBody && m.getMethodType().getReturnType() == JavaType.Primitive.Void;
            boolean removable = ((isStatement || isStatic || isVoidLambdaBody) && depth == 0) || hasSameReturnType;
            if (!removable) {
                return expression;
            }

            maybeRemoveImport(m.getMethodType().getDeclaringType());

            if (m.getSelect() == null) {
                return null;
            } else if (m.getSelect() instanceof J.Identifier || m.getSelect() instanceof J.FieldAccess ||
                       m.getSelect() instanceof J.NewClass) {
                boolean keepSelect = depth != 0;
                if (keepSelect) {
                    selectAfter.add(getSelectAfter(m));
                    return m.getSelect();
                } else {
                    if (isStatement) {
                        return null;
                    } else if (isLambdaBody && !isLambdaWithValue()) {
                        return J.Block.createEmptyBlock();
                    } else {
                        return m.getSelect();
                    }
                }
            } else if (m.getSelect() instanceof J.MethodInvocation) {
                return removeMethods(m.getSelect(), depth, isLambdaBody, selectAfter);
            }
        }

        J.MethodInvocation method = m.withSelect((Expression) removeMethods(m.getSelect(), depth + 1, isLambdaBody, selectAfter));

        // inherit prefix
        if (!selectAfter.isEmpty()) {
            method = inheritSelectAfter(method, selectAfter);
        }

        return method;
    }

    private boolean matches(J.MethodInvocation m, MethodMatcher matcher, Predicate<List<Expression>> argsMatches) {
        return matcher.matches(m) && argsMatches.test(m.getArguments());
    }

    private boolean isStatement() {
        return getCursor().dropParentUntil(p -> p instanceof J.Block ||
                                                p instanceof J.Assignment ||
                                                p instanceof J.VariableDeclarations.NamedVariable ||
                                                p instanceof J.Return ||
                                                p instanceof JContainer ||
                                                p == Cursor.ROOT_VALUE
        ).getValue() instanceof J.Block && isStatementPosition();
    }

    /**
     * Whether the call stands where a statement does, so that nothing uses its value. A condition is
     * also below a block, but can't be removed from it.
     */
    private boolean isStatementPosition() {
        Object parent = getCursor().getParentTreeCursor().getValue();
        if (parent instanceof J.ForLoop.Control) {
            return ((J.ForLoop.Control) parent).getCondition() != getCursor().getValue();
        }
        if (parent instanceof J.Case) {
            return ((J.Case) parent).getGuard() != getCursor().getValue() && !isSwitchExpressionRule();
        }
        if (parent instanceof J.Block) {
            JavaType.Method method = getCursor().<J.MethodInvocation>getValue().getMethodType();
            return method == null || method.getReturnType() == JavaType.Primitive.Void || !isValueOfBlock(getCursor());
        }
        return needsBody();
    }

    /**
     * Whether a statement is the value of a Kotlin lambda, or of a Kotlin `if`, `when` or `try` that is itself used as a value.
     */
    private static boolean isValueOfBlock(Cursor statement) {
        Cursor parent = statement.getParentTreeCursor();
        if (!(parent.getValue() instanceof J.Block)) {
            return !(parent.getValue() instanceof JavaSourceFile || parent.getValue() instanceof Loop ||
                     parent.getValue() instanceof J.Label || parent.getValue() instanceof J.Case);
        }
        List<Statement> statements = parent.<J.Block>getValue().getStatements();
        if (statements.isEmpty() || !statements.get(statements.size() - 1).isScope(statement.getValue())) {
            return false;
        }
        Cursor owner = parent.getParentTreeCursor();
        if (owner.getValue() instanceof J.Lambda) {
            return !(statement.firstEnclosing(JavaSourceFile.class) instanceof J.CompilationUnit) &&
                   !returnsUnit(targetType(owner));
        }
        if (owner.getValue() instanceof J.If.Else || owner.getValue() instanceof J.Try.Catch) {
            owner = owner.getParentTreeCursor();
        } else if (owner.getValue() instanceof J.Try && owner.<J.Try>getValue().getFinally() == parent.getValue()) {
            return false;
        }
        while (owner.getValue() instanceof J.If && owner.getParentTreeCursor().getValue() instanceof J.If.Else) {
            owner = owner.getParentTreeCursor().getParentTreeCursor();
        }
        if (owner.getValue() instanceof J.If || owner.getValue() instanceof J.Try) {
            return isValueOfBlock(owner);
        }
        // A branch of Kotlin's `when`, which holds its branches in a block
        return !owner.getValue().getClass().getName().startsWith(J.class.getName()) &&
               isValueOfBlock(owner.getParentTreeCursor().getParentTreeCursor());
    }

    /**
     * The type of the parameter or variable that a Kotlin lambda is for. The lambda itself has no type.
     */
    private static @Nullable JavaType targetType(Cursor lambda) {
        Object parent = lambda.getParentTreeCursor().getValue();
        if (parent instanceof J.VariableDeclarations.NamedVariable) {
            return ((J.VariableDeclarations.NamedVariable) parent).getType();
        }
        if (parent instanceof MethodCall && ((MethodCall) parent).getMethodType() != null) {
            List<Expression> arguments = ((MethodCall) parent).getArguments();
            List<JavaType> parameters = ((MethodCall) parent).getMethodType().getParameterTypes();
            if (!parameters.isEmpty() && arguments.get(arguments.size() - 1).isScope(lambda.getValue())) {
                return parameters.get(parameters.size() - 1);
            }
        }
        return null;
    }

    private static boolean returnsUnit(@Nullable JavaType function) {
        if (function instanceof JavaType.Parameterized &&
            ((JavaType.Parameterized) function).getFullyQualifiedName().startsWith("kotlin.")) {
            List<JavaType> types = ((JavaType.Parameterized) function).getTypeParameters();
            JavaType returned = types.get(types.size() - 1);
            return returned == JavaType.Primitive.Void || TypeUtils.isOfClassType(returned, "kotlin.Unit");
        }
        JavaType.FullyQualified type = TypeUtils.asFullyQualified(function);
        return type != null && !type.getMethods().isEmpty() && !returnsValue(type);
    }

    /**
     * Whether the parent holds its children as statements, so that an expression can't take the call's place.
     */
    private boolean holdsStatement() {
        Object parent = getCursor().getParentTreeCursor().getValue();
        return parent instanceof J.Block || parent instanceof J.If || parent instanceof J.If.Else ||
               parent instanceof J.Label || parent instanceof Loop;
    }

    /**
     * Whether the call is the whole body of a tree. Without a body, that tree would take the next statement as its own.
     */
    private boolean needsBody() {
        Object parent = getCursor().getParentTreeCursor().getValue();
        return parent instanceof J.If || parent instanceof J.If.Else || parent instanceof J.Label ||
               parent instanceof J.Lambda || parent instanceof Loop ||
               parent instanceof J.Case && ((J.Case) parent).getType() == J.Case.Type.Rule;
    }

    private boolean isSwitchExpressionRule() {
        Cursor parent = getCursor().getParentTreeCursor();
        return ((J.Case) parent.getValue()).getType() == J.Case.Type.Rule &&
               parent.getParentTreeCursor().getParentTreeCursor().getValue() instanceof J.SwitchExpression;
    }

    private boolean isLambdaWithValue() {
        return returnsValue(TypeUtils.asFullyQualified(
                getCursor().getParentTreeCursor().<J.Lambda>getValue().getType()));
    }

    private static boolean returnsValue(JavaType.@Nullable FullyQualified functionalInterface) {
        if (functionalInterface == null) {
            return false;
        }
        for (JavaType.Method method : functionalInterface.getMethods()) {
            // A default method has both flags
            if (method.hasFlags(Flag.Abstract) && !method.hasFlags(Flag.Default)) {
                return method.getReturnType() != JavaType.Primitive.Void;
            }
        }
        return functionalInterface.getInterfaces().stream().anyMatch(RemoveMethodInvocationsVisitor::returnsValue);
    }

    private boolean isStatementInParentBlock(Statement method) {
        J.Block parentBlock = getCursor().firstEnclosing(J.Block.class);
        return parentBlock == null || parentBlock.getStatements().contains(method);
    }

    private boolean isLambdaBody() {
        if (getCursor().getParent() == null) {
            return false;
        }
        Object parent = getCursor().getParent().getValue();
        return parent instanceof J.Lambda && ((J.Lambda) parent).getBody() == getCursor().getValue();
    }

    private boolean inMethodCallChain() {
        return getCursor().dropParentUntil(p -> !(p instanceof JRightPadded)).getValue() instanceof J.MethodInvocation;
    }

    private J.MethodInvocation inheritSelectAfter(J.MethodInvocation method, Stack<Space> prefix) {
        return (J.MethodInvocation) new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public <T> @Nullable JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right,
                    JRightPadded.Location loc,
                    ExecutionContext executionContext) {
                if (right == null) return null;
                return prefix.isEmpty() ? right : right.withAfter(prefix.pop());
            }
        }.visitNonNull(method, new InMemoryExecutionContext());
    }

    private Space getSelectAfter(J.MethodInvocation method) {
        return new JavaIsoVisitor<List<Space>>() {
            @Override
            public <T> @Nullable JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right,
                    JRightPadded.Location loc,
                    List<Space> selectAfter) {
                if (selectAfter.isEmpty()) {
                    selectAfter.add(right == null ? Space.EMPTY : right.getAfter());
                }
                return right;
            }
        }.reduce(method, new ArrayList<>()).get(0);
    }

    @SuppressWarnings("unused") // used in rewrite-spring / convenient for consumers
    public static Predicate<List<Expression>> isTrueArgument() {
        return args -> args.size() == 1 && isTrue(args.get(0));
    }

    @SuppressWarnings("unused") // used in rewrite-spring / convenient for consumers
    public static Predicate<List<Expression>> isFalseArgument() {
        return args -> args.size() == 1 && isFalse(args.get(0));
    }

    public static boolean isTrue(Expression expression) {
        return isBoolean(expression, Boolean.TRUE);
    }

    public static boolean isFalse(Expression expression) {
        return isBoolean(expression, Boolean.FALSE);
    }

    private static boolean isBoolean(Expression expression, Boolean b) {
        if (expression instanceof J.Literal) {
            return expression.getType() == JavaType.Primitive.Boolean && b.equals(((J.Literal) expression).getValue());
        }
        return false;
    }

    @Override
    public J.Block visitBlock(J.Block block, ExecutionContext ctx) {
        int statementsCount = block.getStatements().size();

        block = (J.Block) super.visitBlock(block, ctx);
        block = block.withStatements(ListUtils.filter(block.getStatements(), s -> !isToBeRemoved(s)));
        return statementsCount > 0 && block.getStatements().isEmpty() ? toBeRemoved(block) : block;
    }

    /**
     * Asks the visit of the parent of the tree being visited to remove {@code j}, which takes that tree's place.
     */
    private <J2 extends J> J2 toBeRemoved(J2 j) {
        getCursor().getParentTreeCursor().<Set<UUID>>computeMessageIfAbsent(TO_BE_REMOVED, k -> new HashSet<>()).add(j.getId());
        return j;
    }

    /**
     * Whether the visit of {@code j}, a child of the tree being visited, asked to remove it.
     */
    private boolean isToBeRemoved(J j) {
        Set<UUID> removed = getCursor().getMessage(TO_BE_REMOVED);
        return removed != null && removed.contains(j.getId());
    }
}
