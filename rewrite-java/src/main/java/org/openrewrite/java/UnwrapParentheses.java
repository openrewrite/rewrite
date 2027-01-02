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
package org.openrewrite.java;

import org.openrewrite.Cursor;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.Space;

public class UnwrapParentheses<P> extends JavaVisitor<P> {
    private final J.Parentheses<?> scope;

    public UnwrapParentheses(J.Parentheses<?> scope) {
        this.scope = scope;
    }

    @Override
    public <T extends J> J visitParentheses(J.Parentheses<T> parens, P p) {
        if (scope.isScope(parens) && isUnwrappable(getCursor()) && !(parens.getTree() instanceof J.SwitchExpression)) {
            J tree = parens.getTree().withPrefix(parens.getPrefix());
            if (tree.getPrefix().isEmpty() && joinsPrecedingToken(getCursor())) {
                tree = tree.withPrefix(Space.SINGLE_SPACE);
            }
            return tree;
        }
        return super.visitParentheses(parens, p);
    }

    /**
     * @param parensScope The cursor of parentheses with no space before them.
     * @return Whether their content would join the token before them if only the parentheses were removed, as in
     * {@code return(a) ? b : c}, {@code case(1):} and {@code a-(-1)}.
     */
    public static boolean joinsPrecedingToken(Cursor parensScope) {
        J.Parentheses<?> parens = parensScope.getValue();
        return followsToken(parens, parens.getTree(), parensScope.getParentOrThrow());
    }

    /**
     * @param expression  An expression that is replaced.
     * @param replacement The code to put in its place.
     * @param scope       The cursor of what is around the expression.
     * @return The replacement, with a space before it if it would join the keyword before the expression, as
     * {@code a} would in {@code return!(!a)}.
     */
    public static J keepKeywordApart(J expression, J replacement, Cursor scope) {
        // A return in Groovy or Kotlin can be one without the keyword
        if (replacement != expression && expression instanceof Expression && replacement.getPrefix().isEmpty() &&
            scope.firstEnclosing(JavaSourceFile.class) instanceof J.CompilationUnit &&
            followsToken(expression, replacement, scope)) {
            String source = replacement.print(scope);
            if (!source.isEmpty() && Character.isJavaIdentifierPart(source.charAt(0))) {
                return replacement.withPrefix(Space.SINGLE_SPACE);
            }
        }
        return replacement;
    }

    private static boolean followsToken(J expression, J replacement, Cursor scope) {
        J child = expression;
        for (Cursor cursor = scope; ; child = cursor.getValue(), cursor = cursor.getParentOrThrow()) {
            if (!(cursor.getValue() instanceof Tree) && cursor.getValue() != Cursor.ROOT_VALUE) {
                cursor = cursor.getParentTreeCursor();
            }
            Object parent = cursor.getValue();
            if (parent instanceof J.Return || parent instanceof J.Throw || parent instanceof J.Yield ||
                parent instanceof J.Assert || parent instanceof J.If.Else) {
                return true;
            } else if (parent instanceof J.Case) {
                J.Case c = (J.Case) parent;
                return c.getCaseLabels().stream().anyMatch(child::isScope) ||
                       c.getGuard() != null && child.isScope(c.getGuard());
            } else if (parent instanceof J.DoWhileLoop) {
                return child.isScope(((J.DoWhileLoop) parent).getBody());
            } else if (parent instanceof J.Binary && child.isScope(((J.Binary) parent).getRight())) {
                return ((J.Binary) parent).getOperator() == J.Binary.Type.Subtraction &&
                       replacement instanceof J.Literal && ((J.Literal) replacement).getValueSource() != null &&
                       ((J.Literal) replacement).getValueSource().startsWith("-");
            } else if (!(parent instanceof J) || !((J) parent).getPrefix().isEmpty() || !startsWith((J) parent, child)) {
                return false;
            }
        }
    }

    private static boolean startsWith(J tree, J child) {
        J first = null;
        if (tree instanceof J.Ternary) {
            first = ((J.Ternary) tree).getCondition();
        } else if (tree instanceof J.Binary) {
            first = ((J.Binary) tree).getLeft();
        } else if (tree instanceof J.InstanceOf) {
            first = ((J.InstanceOf) tree).getExpression();
        } else if (tree instanceof J.MethodInvocation) {
            first = ((J.MethodInvocation) tree).getSelect();
        } else if (tree instanceof J.FieldAccess) {
            first = ((J.FieldAccess) tree).getTarget();
        } else if (tree instanceof J.ArrayAccess) {
            first = ((J.ArrayAccess) tree).getIndexed();
        } else if (tree instanceof J.MemberReference) {
            first = ((J.MemberReference) tree).getContaining();
        } else if (tree instanceof J.Assignment) {
            first = ((J.Assignment) tree).getVariable();
        } else if (tree instanceof J.AssignmentOperation) {
            first = ((J.AssignmentOperation) tree).getVariable();
        } else if (tree instanceof J.Unary) {
            J.Unary.Type operator = ((J.Unary) tree).getOperator();
            if (operator == J.Unary.Type.PostIncrement || operator == J.Unary.Type.PostDecrement) {
                first = ((J.Unary) tree).getExpression();
            }
        }
        return first != null && child.isScope(first);
    }

    public static boolean isUnwrappable(Cursor parensScope) {
        if (!(parensScope.getValue() instanceof J.Parentheses)) {
            return false;
        }
        Tree parent = parensScope.getParentTreeCursor().getValue();
        if (parent instanceof J.If ||
            parent instanceof J.Switch ||
            parent instanceof J.Synchronized ||
            parent instanceof J.Try.Catch ||
            parent instanceof J.TypeCast ||
            parent instanceof J.WhileLoop) {
            return false;
        } else if (parent instanceof J.InstanceOf) {
            // `(a)instanceof B` has no space that would keep `a` and `instanceof` apart
            return !((J.InstanceOf) parent).getPadding().getExpression().getAfter().isEmpty();
        } else if (parent instanceof J.DoWhileLoop) {
            return !(parensScope.getValue() == ((J.DoWhileLoop) parent).getWhileCondition());
        } else if (parent instanceof J.Ternary && ((J.Parentheses<?>) parensScope.getValue()).isScope(((J.Ternary) parent).getCondition())) {
            // `(a = b) ? c : d` and `(a ? b : c) ? d : e` mean something else without the parentheses
            J condition = ((J.Parentheses<?>) parensScope.getValue()).getTree();
            return !(condition instanceof J.Assignment) &&
                   !(condition instanceof J.AssignmentOperation) &&
                   !(condition instanceof J.Ternary);
        } else if (parent instanceof J.Unary) {
            J innerJ = ((J.Parentheses<?>) parensScope.getValue()).getTree();
            J.Unary.Type operator = ((J.Unary) parent).getOperator();
            if (innerJ instanceof J.Unary) {
                J.Unary.Type innerOperator = ((J.Unary) innerJ).getOperator();
                // Joining these tokens would produce ++ or -- instead of two unary operations.
                if (operator == J.Unary.Type.Positive &&
                        (innerOperator == J.Unary.Type.Positive || innerOperator == J.Unary.Type.PreIncrement) ||
                    operator == J.Unary.Type.Negative &&
                        (innerOperator == J.Unary.Type.Negative || innerOperator == J.Unary.Type.PreDecrement)) {
                    return false;
                }
            } else if (operator == J.Unary.Type.Negative && innerJ instanceof J.Literal) {
                String source = ((J.Literal) innerJ).getValueSource();
                if (source != null && source.startsWith("-")) {
                    return false;
                }
            }
            return !(innerJ instanceof J.Assignment) &&
                   !(innerJ instanceof J.AssignmentOperation) &&
                   !(innerJ instanceof J.Binary) &&
                   !(innerJ instanceof J.Ternary) &&
                   !(innerJ instanceof J.InstanceOf);
        }
        return true;
    }
}
