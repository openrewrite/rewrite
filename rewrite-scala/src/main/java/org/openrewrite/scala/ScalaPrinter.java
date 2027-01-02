/*
 * Copyright 2025 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.scala;

import org.jspecify.annotations.Nullable;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaPrinter;
import org.openrewrite.java.marker.ImplicitReturn;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.marker.Quoted;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JLeftPadded;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeTree;
import org.openrewrite.marker.Marker;
import org.openrewrite.scala.marker.AmpersandIntersection;
import org.openrewrite.scala.marker.AsInstanceOfPrefix;
import org.openrewrite.scala.marker.EndMarker;
import org.openrewrite.scala.marker.BlockArgument;
import org.openrewrite.scala.marker.ChainedPackage;
import org.openrewrite.scala.marker.CommaSeparatedParents;
import org.openrewrite.scala.marker.DottedMatch;
import org.openrewrite.scala.marker.Given;
import org.openrewrite.scala.marker.GivenConditionArrow;
import org.openrewrite.scala.marker.GivenWith;
import org.openrewrite.scala.marker.Implicit;
import org.openrewrite.scala.marker.IndentedSyntax;
import org.openrewrite.scala.marker.InfixNotation;
import org.openrewrite.scala.marker.InfixTypeNotation;
import org.openrewrite.scala.marker.OmitName;
import org.openrewrite.scala.marker.ParameterClause;
import org.openrewrite.scala.marker.SObject;
import org.openrewrite.scala.marker.Semicolon;
import org.openrewrite.scala.marker.TrailingComma;
import org.openrewrite.scala.marker.UsingArguments;
import org.openrewrite.scala.marker.TypeParameterVariance;
import org.openrewrite.scala.marker.TypeProjection;
import org.openrewrite.scala.marker.ScalaForLoop;
import org.openrewrite.scala.marker.TypeAscription;
import org.openrewrite.scala.marker.PartialFunctionLiteral;
import org.openrewrite.scala.marker.ContextFunctionArrow;
import org.openrewrite.scala.marker.UnderscorePlaceholderLambda;
import org.openrewrite.scala.marker.UnderscoreWildcard;
import org.openrewrite.scala.marker.UnicodeArrow;
import org.openrewrite.scala.marker.ValVarKeyword;
import org.openrewrite.scala.marker.PackageSemicolon;
import org.openrewrite.scala.marker.ProcedureSyntax;
import org.openrewrite.scala.tree.S;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * ScalaPrinter is responsible for converting the Scala LST back to source code.
 * It extends JavaPrinter to reuse most of the Java printing logic.
 */
public class ScalaPrinter<P> extends JavaPrinter<P> {

    @Override
    protected void visitContainer(String before, @Nullable JContainer<? extends J> container,
                                  JContainer.Location location, String suffixBetween,
                                  @Nullable String after, PrintOutputCapture<P> p) {
        if (location == JContainer.Location.TYPE_PARAMETERS) {
            // For type parameters, check if we're being called with explicit brackets
            // If so, use them; otherwise default to Scala-style square brackets
            String openBracket = before.isEmpty() ? "[" : before;
            String closeBracket = (after == null || after.isEmpty()) ? "]" : after;

            if (container != null) {
                visitSpace(container.getBefore(), location.getBeforeLocation(), p);
                p.append(openBracket);
                visitRightPadded(container.getPadding().getElements(), location.getElementLocation(), suffixBetween, p);
                p.append(closeBracket);
            }
        } else if (container != null && container.getMarkers().findFirst(UsingArguments.class).isPresent() &&
                   !container.getElements().stream().allMatch(J.Empty.class::isInstance)) {
            // `using` needs an argument after it, so a list whose arguments were all removed prints as `()`
            UsingArguments using = container.getMarkers().findFirst(UsingArguments.class).get();
            visitSpace(container.getBefore(), location.getBeforeLocation(), p);
            p.append(before);
            visitSpace(using.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append("using");
            visitRightPadded(container.getPadding().getElements(), location.getElementLocation(), suffixBetween, p);
            p.append(after);
        } else {
            // Delegate to superclass for other container types
            super.visitContainer(before, container, location, suffixBetween, after, p);
        }
    }

    @Override
    protected void visitRightPadded(List<? extends JRightPadded<? extends J>> nodes, JRightPadded.Location location, String suffixBetween, PrintOutputCapture<P> p) {
        for (int i = 0; i < nodes.size(); i++) {
            JRightPadded<? extends J> node = nodes.get(i);
            visit(node.getElement(), p);
            boolean isLast = i == nodes.size() - 1;
            Optional<TrailingComma> trailingComma = node.getMarkers().findFirst(TrailingComma.class);
            // An element that a recipe moved off the last position still owns the comments in the marker
            trailingComma.ifPresent(t -> visitSpace(t.getPrefix(), location.getAfterLocation(), p));
            if (isLast && trailingComma.isPresent()) {
                p.append(suffixBetween);
                visitSpace(node.getAfter(), location.getAfterLocation(), p);
                visitMarkers(node.getMarkers(), p);
            } else {
                visitSpace(node.getAfter(), location.getAfterLocation(), p);
                visitMarkers(node.getMarkers(), p);
                if (!isLast) {
                    p.append(suffixBetween);
                }
            }
        }
    }

    /**
     * Emit the separator following a comma-separated list element, honoring a
     * {@link TrailingComma} marker on the last element so a source trailing comma
     * round-trips. Used by the hand-written parameter/type-parameter print loops
     * that don't go through {@link #visitRightPadded}.
     */
    private void visitListElementSuffix(JRightPadded<? extends J> node, boolean isLast, Space.Location afterLocation, PrintOutputCapture<P> p) {
        Optional<TrailingComma> trailingComma = node.getMarkers().findFirst(TrailingComma.class);
        trailingComma.ifPresent(t -> visitSpace(t.getPrefix(), afterLocation, p));
        if (isLast && trailingComma.isPresent()) {
            p.append(',');
            visitSpace(node.getAfter(), afterLocation, p);
        } else {
            visitSpace(node.getAfter(), afterLocation, p);
            if (!isLast) {
                p.append(',');
            }
        }
    }

    private static String arrow(Tree tree, String asciiArrow) {
        if (!tree.getMarkers().findFirst(UnicodeArrow.class).isPresent()) {
            return asciiArrow;
        }
        return "<-".equals(asciiArrow) ? "\u2190" : "\u21D2";
    }

    @Override
    public J visitTypeParameters(J.TypeParameters typeParams, PrintOutputCapture<P> p) {
        // Use Scala-style square brackets instead of angle brackets
        beforeSyntax(typeParams, Space.Location.TYPE_PARAMETERS, p);
        visit(typeParams.getAnnotations(), p);
        p.append('[');
        visitRightPadded(typeParams.getPadding().getTypeParameters(), JRightPadded.Location.TYPE_PARAMETER, ",", p);
        p.append(']');
        afterSyntax(typeParams, p);
        return typeParams;
    }

    @Override
    public J visitTypeParameter(J.TypeParameter typeParam, PrintOutputCapture<P> p) {
        // Print type parameter, but bounds use Scala syntax
        beforeSyntax(typeParam, Space.Location.TYPE_PARAMETERS_PREFIX, p);
        visit(typeParam.getAnnotations(), p);
        visit(typeParam.getName(), p);

        // Print bounds if present using Scala syntax.
        // Each bound element may be a J.TypeBound (with explicit Kind) or a plain
        // TypeTree (context bound, printed with `:`).
        if (typeParam.getPadding().getBounds() != null) {
            List<JRightPadded<TypeTree>> boundElems = typeParam.getPadding().getBounds().getPadding().getElements();
            for (int i = 0; i < boundElems.size(); i++) {
                JRightPadded<TypeTree> elem = boundElems.get(i);
                TypeTree boundTree = elem.getElement();
                if (boundTree instanceof J.TypeBound) {
                    visit(boundTree, p);
                } else {
                    // Context bound or plain type — use `:`
                    visitSpace(typeParam.getPadding().getBounds().getBefore(), Space.Location.TYPE_BOUNDS, p);
                    p.append(":");
                    visit(boundTree, p);
                }
            }
        }

        afterSyntax(typeParam, p);
        return typeParam;
    }

    @Override
    public J visitTypeBound(J.TypeBound typeBound, PrintOutputCapture<P> p) {
        beforeSyntax(typeBound, Space.Location.TYPE_BOUND_PREFIX, p);
        p.append(typeBound.getKind() == J.TypeBound.Kind.Lower ? ">:" : "<:");
        visit(typeBound.getBoundedType(), p);
        afterSyntax(typeBound, p);
        return typeBound;
    }

    @Override
    public J visitFieldAccess(J.FieldAccess fieldAccess, PrintOutputCapture<P> p) {
        // Skip compiler-synthetic _root_.scala.Predef.??? chain (from procedure syntax desugaring)
        if (isSyntheticPredefChain(fieldAccess)) {
            return fieldAccess;
        }
        // Type projection: Foo#Bar uses # instead of .
        if (fieldAccess.getMarkers().findFirst(TypeProjection.class).isPresent()) {
            beforeSyntax(fieldAccess, Space.Location.FIELD_ACCESS_PREFIX, p);
            visit(fieldAccess.getTarget(), p);
            p.append('#');
            visit(fieldAccess.getName(), p);
            afterSyntax(fieldAccess, p);
            return fieldAccess;
        }
        if (fieldAccess.getMarkers().findFirst(ChainedPackage.class).isPresent()) {
            beforeSyntax(fieldAccess, Space.Location.FIELD_ACCESS_PREFIX, p);
            visit(fieldAccess.getTarget(), p);
            if (fieldAccess.getMarkers().findFirst(PackageSemicolon.class).isPresent()) {
                p.append(';');
            }
            visitLeftPadded("package", fieldAccess.getPadding().getName(), JLeftPadded.Location.FIELD_ACCESS_NAME, p);
            afterSyntax(fieldAccess, p);
            return fieldAccess;
        }
        // Empty target (import qualids): skip the dot
        if (fieldAccess.getTarget() instanceof J.Empty) {
            beforeSyntax(fieldAccess, Space.Location.FIELD_ACCESS_PREFIX, p);
            visit(fieldAccess.getName(), p);
            afterSyntax(fieldAccess, p);
            return fieldAccess;
        }
        return super.visitFieldAccess(fieldAccess, p);
    }

    @Override
    public J visitAssignment(J.Assignment assignment, PrintOutputCapture<P> p) {
        beforeSyntax(assignment, Space.Location.ASSIGNMENT_PREFIX, p);
        visit(assignment.getVariable(), p);
        visitLeftPadded("=", assignment.getPadding().getAssignment(), JLeftPadded.Location.ASSIGNMENT, p);
        afterSyntax(assignment, p);
        return assignment;
    }

    @Override
    public J visitAssignmentOperation(J.AssignmentOperation assignOp, PrintOutputCapture<P> p) {
        String keyword = "";
        switch (assignOp.getOperator()) {
            case Addition:
                keyword = "+=";
                break;
            case Subtraction:
                keyword = "-=";
                break;
            case Multiplication:
                keyword = "*=";
                break;
            case Division:
                keyword = "/=";
                break;
            case Modulo:
                keyword = "%=";
                break;
            case BitAnd:
                keyword = "&=";
                break;
            case BitOr:
                keyword = "|=";
                break;
            case BitXor:
                keyword = "^=";
                break;
            case LeftShift:
                keyword = "<<=";
                break;
            case RightShift:
                keyword = ">>=";
                break;
            case UnsignedRightShift:
                keyword = ">>>=";
                break;
        }
        beforeSyntax(assignOp, Space.Location.ASSIGNMENT_OPERATION_PREFIX, p);
        visit(assignOp.getVariable(), p);
        visitSpace(assignOp.getPadding().getOperator().getBefore(), Space.Location.ASSIGNMENT_OPERATION_OPERATOR, p);
        p.append(keyword);
        visit(assignOp.getAssignment(), p);
        afterSyntax(assignOp, p);
        return assignOp;
    }

    @Override
    public J visitWhileLoop(J.WhileLoop whileLoop, PrintOutputCapture<P> p) {
        if (!whileLoop.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            return super.visitWhileLoop(whileLoop, p);
        }
        // Scala 3 paren-less form: `while cond do body`
        beforeSyntax(whileLoop, Space.Location.WHILE_PREFIX, p);
        p.append("while");
        J.ControlParentheses<Expression> cp = whileLoop.getCondition();
        beforeSyntax(cp, Space.Location.WHILE_CONDITION, p);
        JRightPadded<Expression> condPadded = cp.getPadding().getTree();
        visit(condPadded.getElement(), p);
        visitSpace(condPadded.getAfter(), Space.Location.CONTROL_PARENTHESES_PREFIX, p);
        afterSyntax(cp, p);
        p.append("do");
        visit(whileLoop.getBody(), p);
        afterSyntax(whileLoop, p);
        return whileLoop;
    }

    @Override
    public J visitIf(J.If iff, PrintOutputCapture<P> p) {
        if (!iff.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            return super.visitIf(iff, p);
        }
        // Scala 3 paren-less form: `if cond then thenp [else elsep]`
        beforeSyntax(iff, Space.Location.IF_PREFIX, p);
        p.append("if");
        J.ControlParentheses<Expression> cp = iff.getIfCondition();
        beforeSyntax(cp, Space.Location.IF_PREFIX, p);
        JRightPadded<Expression> condPadded = cp.getPadding().getTree();
        visit(condPadded.getElement(), p);
        visitSpace(condPadded.getAfter(), Space.Location.CONTROL_PARENTHESES_PREFIX, p);
        afterSyntax(cp, p);
        p.append("then");
        visit(iff.getThenPart(), p);
        if (iff.getElsePart() != null) {
            visit(iff.getElsePart(), p);
        }
        afterSyntax(iff, p);
        return iff;
    }

    @Override
    public J visitTry(J.Try tryable, PrintOutputCapture<P> p) {
        beforeSyntax(tryable, Space.Location.TRY_PREFIX, p);
        p.append("try");
        visit(tryable.getBody(), p);
        boolean indentedCatch = tryable.getMarkers().findFirst(IndentedSyntax.class).isPresent();
        if (!tryable.getCatches().isEmpty()) {
            // Print catch block with cases from AST whitespace
            for (int i = 0; i < tryable.getCatches().size(); i++) {
                J.Try.Catch aCatch = tryable.getCatches().get(i);
                J.ControlParentheses<J.VariableDeclarations> parameter = aCatch.getParameter();
                JRightPadded<J.VariableDeclarations> paramPadded = parameter.getPadding().getTree();
                J.VariableDeclarations varDecl = paramPadded.getElement();
                if (i == 0) {
                    // First catch — prefix is the space before "catch"
                    beforeSyntax(aCatch, Space.Location.CATCH_PREFIX, p);
                    p.append("catch");
                    if (!indentedCatch) {
                        beforeSyntax(parameter, Space.Location.CONTROL_PARENTHESES_PREFIX, p);
                        p.append("{");
                    }
                }
                // The `case` keyword of every later catch is preceded by its own whitespace, so
                // markers on those catches are printed after it, just before `case`.
                visitSpace(varDecl.getPrefix(), Space.Location.VARIABLE_DECLARATIONS_PREFIX, p);
                if (i > 0) {
                    beforeSyntax(aCatch.getPrefix(), aCatch.getMarkers(), null, p);
                }
                if (i > 0 || indentedCatch) {
                    beforeSyntax(parameter.getPrefix(), parameter.getMarkers(), null, p);
                }
                beforeSyntax(varDecl.getPrefix(), varDecl.getMarkers(), null, p);
                p.append("case");
                if (!varDecl.getVariables().isEmpty()) {
                    printVariableName(varDecl.getVariables().get(0), p);
                }
                if (varDecl.getTypeExpression() != null) {
                    if (varDecl.getVarargs() != null) {
                        visitSpace(varDecl.getVarargs(), Space.Location.VARARGS, p);
                    }
                    p.append(":");
                    visit(varDecl.getTypeExpression(), p);
                }
                afterSyntax(varDecl, p);
                visitSpace(paramPadded.getAfter(), Space.Location.CONTROL_PARENTHESES_PREFIX, p);
                afterSyntax(parameter, p);
                p.append(arrow(aCatch, "=>"));
                // Catch case body is a J.Block with OmitBraces — delegate to visitBlock
                // so the block prefix, inter-statement padding (incl. Semicolon markers),
                // and end space are all printed correctly.
                visit(aCatch.getBody(), p);
                afterSyntax(aCatch, p);
            }
            if (!indentedCatch) {
                p.append("}");
            }
        }
        if (tryable.getPadding().getFinally() != null) {
            visitSpace(tryable.getPadding().getFinally().getBefore(), Space.Location.TRY_FINALLY, p);
            p.append("finally");
            visit(tryable.getPadding().getFinally().getElement(), p);
        }
        afterSyntax(tryable, p);
        return tryable;
    }

    public J visitSTry(S.Try tryable, PrintOutputCapture<P> p) {
        beforeSyntax(tryable, Space.Location.TRY_PREFIX, p);
        p.append("try");
        visit(tryable.getBody(), p);
        JLeftPadded<J.Block> catches = tryable.getPadding().getCatches();
        if (catches != null) {
            visitSpace(catches.getBefore(), Space.Location.CATCH_PREFIX, p);
            p.append("catch");
            J.Block cases = catches.getElement();
            boolean omitBraces = cases.getMarkers().findFirst(org.openrewrite.scala.marker.OmitBraces.class).isPresent();
            beforeSyntax(cases, Space.Location.BLOCK_PREFIX, p);
            if (!omitBraces) {
                p.append("{");
            }
            for (JRightPadded<Statement> rp : cases.getPadding().getStatements()) {
                visit(rp.getElement(), p);
                visitSpace(rp.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
                if (rp.getMarkers().findFirst(Semicolon.class).isPresent()) {
                    p.append(';');
                }
            }
            visitSpace(cases.getEnd(), Space.Location.BLOCK_END, p);
            if (!omitBraces) {
                p.append("}");
            }
            afterSyntax(cases, p);
        }
        JLeftPadded<J.Block> finalizer = tryable.getPadding().getFinalizer();
        if (finalizer != null) {
            visitSpace(finalizer.getBefore(), Space.Location.TRY_FINALLY, p);
            p.append("finally");
            visit(finalizer.getElement(), p);
        }
        afterSyntax(tryable, p);
        return tryable;
    }

    @Override
    public J visitSwitch(J.Switch switch_, PrintOutputCapture<P> p) {
        beforeSyntax(switch_, Space.Location.SWITCH_PREFIX, p);
        J.ControlParentheses<Expression> selectorParens = switch_.getSelector();
        beforeSyntax(selectorParens.getPrefix(), selectorParens.getMarkers(), null, p);
        JRightPadded<Expression> selector = selectorParens.getPadding().getTree();
        visit(selector.getElement(), p);
        visitSpace(selector.getAfter(), Space.Location.CONTROL_PARENTHESES_PREFIX, p);
        afterSyntax(selectorParens, p);
        if (switch_.getMarkers().findFirst(DottedMatch.class).isPresent()) {
            p.append(".");
        }
        p.append("match");
        printCases(switch_.getCases(), switch_.getMarkers().findFirst(IndentedSyntax.class).isPresent(), p);
        afterSyntax(switch_, p);
        return switch_;
    }

    private void printCases(J.Block casesBlock, boolean indented, PrintOutputCapture<P> p) {
        if (indented) {
            beforeSyntax(casesBlock.getPrefix(), casesBlock.getMarkers(), null, p);
        } else {
            beforeSyntax(casesBlock, Space.Location.BLOCK_PREFIX, p);
            p.append("{");
        }
        List<JRightPadded<Statement>> casePadding = casesBlock.getPadding().getStatements();
        for (int i = 0; i < casePadding.size(); i++) {
            JRightPadded<Statement> rp = casePadding.get(i);
            visit(rp.getElement(), p);
            visitSpace(rp.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
            // Preserve explicit `;` between cases on the same line.
            if (rp.getMarkers().findFirst(Semicolon.class).isPresent()) {
                p.append(';');
            }
        }
        visitSpace(casesBlock.getEnd(), Space.Location.BLOCK_END, p);
        if (!indented) {
            p.append("}");
        }
        afterSyntax(casesBlock, p);
    }

    @Override
    public J visitCase(J.Case case_, PrintOutputCapture<P> p) {
        beforeSyntax(case_, Space.Location.CASE_PREFIX, p);
        p.append("case");
        List<JRightPadded<J>> labelPadding = case_.getPadding().getCaseLabels().getPadding().getElements();
        for (int li = 0; li < labelPadding.size(); li++) {
            JRightPadded<J> lp = labelPadding.get(li);
            visit(lp.getElement(), p);
            // The last label's after space is the space before "if" guard, or
            // the space before "=>" when there is no guard.
            if (li == labelPadding.size() - 1) {
                visitSpace(lp.getAfter(), JRightPadded.Location.CASE.getAfterLocation(), p);
            }
        }
        if (case_.getGuard() != null) {
            p.append("if");
            visit(case_.getGuard(), p);
            visitSpace(case_.getPadding().getStatements().getBefore(), Space.Location.CASE, p);
        }
        p.append(arrow(case_, "=>"));
        if (case_.getPadding().getBody() != null) {
            visit(case_.getPadding().getBody().getElement(), p);
        }
        afterSyntax(case_, p);
        return case_;
    }

    // Earlier parser versions marked both of these with OmitBraces, and their LSTs still reach this printer.
    private static boolean isProcedureSyntax(J.MethodDeclaration method) {
        return method.getMarkers().findFirst(ProcedureSyntax.class).isPresent() ||
               method.getMarkers().findFirst(org.openrewrite.scala.marker.OmitBraces.class).isPresent();
    }

    private static boolean omitsParentheses(JContainer<Statement> params) {
        return params.getMarkers().findFirst(OmitParentheses.class).isPresent() ||
               params.getMarkers().findFirst(org.openrewrite.scala.marker.OmitBraces.class).isPresent();
    }

    @Override
    public J visitMethodDeclaration(J.MethodDeclaration method, PrintOutputCapture<P> p) {
        // A recipe that renames the class can rename its constructors too, but the class still holds this one.
        // The name identifies a constructor that is printed on its own.
        if (getCursor().getParentTreeCursor().getValue() instanceof J.ClassDeclaration ||
            "<constructor>".equals(method.getSimpleName())) {
            beforeSyntax(method, Space.Location.METHOD_DECLARATION_PREFIX, p);
            visit(method.getLeadingAnnotations(), p);
            visit(method.getModifiers(), p);
            visitPrimaryConstructor(method.getPadding().getParameters(), p);
            afterSyntax(method, p);
            return method;
        }
        beforeSyntax(method, Space.Location.METHOD_DECLARATION_PREFIX, p);
        visit(method.getLeadingAnnotations(), p);
        boolean defAlreadyPrinted = false;
        String defaultKeyword = "def";
        for (J.Modifier m : method.getModifiers()) {
            if (m.getType() == J.Modifier.Type.LanguageExtension &&
                    ("def".equals(m.getKeyword()) || "given".equals(m.getKeyword()))) {
                beforeSyntax(m, Space.Location.MODIFIER_PREFIX, p);
                p.append(m.getKeyword());
                afterSyntax(m, p);
                defAlreadyPrinted = true;
            } else {
                visit(m, p);
            }
        }
        if (!defAlreadyPrinted) {
            p.append(defaultKeyword);
        }
        visit(method.getName(), p);

        if (method.getPadding().getTypeParameters() != null) {
            visit(method.getPadding().getTypeParameters(), p);
        }

        JContainer<Statement> params = method.getPadding().getParameters();
        boolean hasParens = !omitsParentheses(params);
        if (hasParens) {
            visitSpace(params.getBefore(), Space.Location.METHOD_DECLARATION_PARAMETERS, p);
            p.append('(');
        }
        List<JRightPadded<Statement>> paramList = params.getPadding().getElements();
        for (int i = 0; i < paramList.size(); i++) {
            JRightPadded<Statement> param = paramList.get(i);
            Statement element = param.getElement();
            if (element instanceof J.VariableDeclarations) {
                printParameter((J.VariableDeclarations) element, p);
            } else {
                visit(element, p);
            }
            visitListElementSuffix(param, i == paramList.size() - 1, JRightPadded.Location.METHOD_DECLARATION_PARAMETER.getAfterLocation(), p);
        }
        if (hasParens) {
            p.append(')');
        }

        // For curried methods, walk the lambda chain in the body to print additional param lists
        boolean isCurried = method.getMarkers().findFirst(
                org.openrewrite.scala.marker.Curried.class).isPresent();
        J actualBody = null;
        List<J> curriedChain = new ArrayList<>();
        if (isCurried && method.getBody() != null) {
            // Body is an OmitBraces block containing the lambda chain
            J.Block wrapperBlock = method.getBody();
            if (!wrapperBlock.getStatements().isEmpty() && wrapperBlock.getStatements().get(0) instanceof J.Lambda) {
                beforeSyntax(wrapperBlock.getPrefix(), wrapperBlock.getMarkers(), null, p);
                curriedChain.add(wrapperBlock);
                J current = wrapperBlock.getStatements().get(0);
                // Walk the lambda chain, printing each lambda's params as curried param lists
                while (current instanceof J.Lambda) {
                    J.Lambda lambda = (J.Lambda) current;
                    beforeSyntax(lambda.getPrefix(), lambda.getMarkers(), null, p);
                    curriedChain.add(lambda);
                    printLambdaParamsAsCurried(lambda.getParameters(), p);
                    boolean lambdaCurried = lambda.getMarkers().findFirst(
                            org.openrewrite.scala.marker.Curried.class).isPresent();
                    if (lambdaCurried && lambda.getBody() instanceof J.Lambda) {
                        current = lambda.getBody();
                    } else {
                        actualBody = lambda.getBody();
                        break;
                    }
                }
            }
        }

        if (method.getReturnTypeExpression() != null) {
            method.getReturnTypeExpression().getMarkers()
                    .findFirst(org.openrewrite.scala.marker.ReturnTypeColonPrefix.class)
                    .ifPresent(m -> visitSpace(m.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
            p.append(':');
            visit(method.getReturnTypeExpression(), p);
        }

        if (isCurried && actualBody != null) {
            // Curried method: body comes from innermost lambda.
            // If body is an empty OmitBraces block, it's an abstract method — skip body printing.
            boolean isAbstract = (actualBody instanceof J.Block) &&
                    ((J.Block) actualBody).getStatements().isEmpty() &&
                    ((J.Block) actualBody).getMarkers().findFirst(
                            org.openrewrite.scala.marker.OmitBraces.class).isPresent();
            if (!isAbstract) {
                if (!isProcedureSyntax(method)) {
                    final J finalActualBody = actualBody;
                    Space beforeEquals = method.getMarkers()
                            .findFirst(org.openrewrite.scala.marker.MethodBodyEqualsPrefix.class)
                            .map(org.openrewrite.scala.marker.MethodBodyEqualsPrefix::getPrefix)
                            .orElseGet(() -> finalActualBody instanceof J.Block ?
                                    ((J.Block) finalActualBody).getPrefix() : Space.SINGLE_SPACE);
                    visitSpace(beforeEquals, Space.Location.BLOCK_PREFIX, p);
                    p.append("=");
                }
                // If body is OmitBraces block with single statement, print just the statement
                if (actualBody instanceof J.Block) {
                    J.Block bodyBlock = (J.Block) actualBody;
                    boolean omit = bodyBlock.getMarkers().findFirst(
                            org.openrewrite.scala.marker.OmitBraces.class).isPresent();
                    if (omit && bodyBlock.getStatements().size() == 1) {
                        beforeSyntax(bodyBlock, Space.Location.BLOCK_PREFIX, p);
                        visit(bodyBlock.getStatements().get(0), p);
                        afterSyntax(bodyBlock, p);
                    } else {
                        visit(actualBody, p);
                    }
                } else {
                    visit(actualBody, p);
                }
            }
        } else if (method.getBody() != null) {
            // Normal method body
            J.Block body = method.getBody();
            boolean omitBodyBraces = body.getMarkers().findFirst(
                    org.openrewrite.scala.marker.OmitBraces.class).isPresent();
            if (!isProcedureSyntax(method)) {
                Space beforeEquals = method.getMarkers()
                        .findFirst(org.openrewrite.scala.marker.MethodBodyEqualsPrefix.class)
                        .map(org.openrewrite.scala.marker.MethodBodyEqualsPrefix::getPrefix)
                        .orElse(body.getPrefix());
                visitSpace(beforeEquals, Space.Location.BLOCK_PREFIX, p);
                p.append("=");
            }
            if (omitBodyBraces && body.getStatements().size() == 1) {
                beforeSyntax(body, Space.Location.BLOCK_PREFIX, p);
                visit(body.getStatements().get(0), p);
                afterSyntax(body, p);
            } else {
                visit(body, p);
            }
        }
        for (int i = curriedChain.size() - 1; i >= 0; i--) {
            afterSyntax(curriedChain.get(i), p);
        }

        afterSyntax(method, p);
        return method;
    }

    @Override
    protected void printStatementTerminator(Statement s, PrintOutputCapture<P> p) {
        // In Scala, semicolons are optional. An explicit ';' found in the source
        // is preserved via a Semicolon marker on the JRightPadded and emitted by
        // visitMarker below. No default terminator is printed here.
        return;
    }

    @Override
    public <M extends Marker> M visitMarker(Marker marker, PrintOutputCapture<P> p) {
        if (marker instanceof Semicolon) {
            p.append(';');
        }
        return super.visitMarker(marker, p);
    }

    /**
     * Print a J.Lambda.Parameters as a curried parameter list: (param1, param2)
     */
    private void printLambdaParamsAsCurried(J.Lambda.Parameters lambdaParams, PrintOutputCapture<P> p) {
        beforeSyntax(lambdaParams.getPrefix(), lambdaParams.getMarkers(), Space.Location.LAMBDA_PARAMETERS_PREFIX, p);
        if (lambdaParams.isParenthesized()) {
            p.append('(');
        }
        List<JRightPadded<J>> lps = lambdaParams.getPadding().getParameters();
        for (int j = 0; j < lps.size(); j++) {
            JRightPadded<J> lp = lps.get(j);
            J elem = lp.getElement();
            if (elem instanceof J.VariableDeclarations) {
                printParameter((J.VariableDeclarations) elem, p);
            } else {
                visit(elem, p);
            }
            visitListElementSuffix(lp, j == lps.size() - 1, JRightPadded.Location.METHOD_DECLARATION_PARAMETER.getAfterLocation(), p);
        }
        if (lambdaParams.isParenthesized()) {
            p.append(')');
        }
        afterSyntax(lambdaParams.getMarkers(), p);
    }

    // Unlike visitVariableDeclarations, a parameter never gets an implied `val`/`var` keyword.
    private void printParameter(J.VariableDeclarations varDecl, PrintOutputCapture<P> p) {
        beforeSyntax(varDecl, Space.Location.VARIABLE_DECLARATIONS_PREFIX, p);
        visit(varDecl.getLeadingAnnotations(), p);
        visit(varDecl.getModifiers(), p);
        J.VariableDeclarations.NamedVariable variable = varDecl.getVariables().isEmpty() ? null : varDecl.getVariables().get(0);
        boolean omitName = variable != null && variable.getMarkers().findFirst(OmitName.class).isPresent();
        if (variable != null) {
            if (omitName) {
                beforeSyntax(variable.getPrefix(), variable.getMarkers(), null, p);
            } else {
                printNameAfterVariableMarkers(variable, p);
            }
        }
        if (varDecl.getTypeExpression() != null) {
            if (varDecl.getVarargs() != null) {
                visitSpace(varDecl.getVarargs(), Space.Location.VARARGS, p);
            }
            if (!omitName) {
                p.append(":");
            }
            visit(varDecl.getTypeExpression(), p);
        }
        if (variable != null) {
            visitLeftPadded("=", variable.getPadding().getInitializer(), JLeftPadded.Location.VARIABLE_INITIALIZER, p);
            afterSyntax(variable, p);
        }
        afterSyntax(varDecl, p);
    }

    private void printVariableName(J.VariableDeclarations.NamedVariable variable, PrintOutputCapture<P> p) {
        printNameAfterVariableMarkers(variable, p);
        afterSyntax(variable, p);
    }

    // The whitespace before a variable lives on its name, so print it ahead of the variable's
    // markers to keep them next to the name.
    private void printNameAfterVariableMarkers(J.VariableDeclarations.NamedVariable variable, PrintOutputCapture<P> p) {
        J.Identifier name = variable.getName();
        visitSpace(name.getPrefix(), Space.Location.IDENTIFIER_PREFIX, p);
        beforeSyntax(variable.getPrefix(), variable.getMarkers(), null, p);
        visit(name.withPrefix(Space.EMPTY), p);
    }

    @Override
    public J visit(@Nullable Tree tree, PrintOutputCapture<P> p) {
        if (tree instanceof S.CompilationUnit) {
            return visitScalaCompilationUnit((S.CompilationUnit) tree, p);
        } else if (tree instanceof S.PackageDeclaration) {
            return visitScalaPackageDeclaration((S.PackageDeclaration) tree, p);
        } else if (tree instanceof S.Wildcard) {
            return visitWildcard((S.Wildcard) tree, p);
        } else if (tree instanceof S.DoubleBoundedWildcard) {
            return visitDoubleBoundedWildcard((S.DoubleBoundedWildcard) tree, p);
        } else if (tree instanceof S.TuplePattern) {
            return visitTuplePattern((S.TuplePattern) tree, p);
        } else if (tree instanceof S.StatementExpression) {
            // Transparent — visit the inner statement
            return visit(((S.StatementExpression) tree).getStatement(), p);
        } else if (tree instanceof S.ExpressionStatement) {
            // Transparent — visit the inner expression
            return visit(((S.ExpressionStatement) tree).getExpression(), p);
        } else if (tree instanceof S.TypeAscription) {
            return visitTypeAscription((S.TypeAscription) tree, p);
        } else if (tree instanceof S.TypeAlias) {
            return visitTypeAlias((S.TypeAlias) tree, p);
        } else if (tree instanceof S.TypeLambda) {
            return visitTypeLambda((S.TypeLambda) tree, p);
        } else if (tree instanceof S.MatchType) {
            return visitMatchType((S.MatchType) tree, p);
        } else if (tree instanceof S.Export) {
            return visitExport((S.Export) tree, p);
        } else if (tree instanceof S.Import) {
            return visitSImport((S.Import) tree, p);
        } else if (tree instanceof S.ImportSelector) {
            return visitImportSelector((S.ImportSelector) tree, p);
        } else if (tree instanceof S.PatternDefinition) {
            return visitPatternDefinition((S.PatternDefinition) tree, p);
        } else if (tree instanceof S.AnonymousGiven) {
            return visitAnonymousGiven((S.AnonymousGiven) tree, p);
        } else if (tree instanceof S.SelfType) {
            return visitSelfType((S.SelfType) tree, p);
        } else if (tree instanceof S.FunctionCall) {
            return visitFunctionCall((S.FunctionCall) tree, p);
        } else if (tree instanceof S.ConstructorInvocation) {
            return visitConstructorInvocation((S.ConstructorInvocation) tree, p);
        } else if (tree instanceof S.SingletonType) {
            return visitSingletonType((S.SingletonType) tree, p);
        } else if (tree instanceof S.RepeatedType) {
            return visitRepeatedType((S.RepeatedType) tree, p);
        } else if (tree instanceof S.SplatExpression) {
            return visitSplatExpression((S.SplatExpression) tree, p);
        } else if (tree instanceof S.XmlLiteral) {
            return visitXmlLiteral((S.XmlLiteral) tree, p);
        } else if (tree instanceof S.Alternative) {
            return visitAlternative((S.Alternative) tree, p);
        } else if (tree instanceof S.InterpolatedString) {
            return visitInterpolatedString((S.InterpolatedString) tree, p);
        } else if (tree instanceof S.Interpolation) {
            return visitInterpolation((S.Interpolation) tree, p);
        } else if (tree instanceof S.Binding) {
            return visitBinding((S.Binding) tree, p);
        } else if (tree instanceof S.QualifiedSuper) {
            return visitQualifiedSuper((S.QualifiedSuper) tree, p);
        } else if (tree instanceof S.AnnotatedExpression) {
            return visitAnnotatedExpression((S.AnnotatedExpression) tree, p);
        } else if (tree instanceof S.RefinedType) {
            return visitRefinedType((S.RefinedType) tree, p);
        } else if (tree instanceof S.ExistentialType) {
            return visitExistentialType((S.ExistentialType) tree, p);
        } else if (tree instanceof S.FunctionType) {
            return visitFunctionType((S.FunctionType) tree, p);
        } else if (tree instanceof S.TupleType) {
            return visitTupleType((S.TupleType) tree, p);
        } else if (tree instanceof S.UnionType) {
            return visitUnionType((S.UnionType) tree, p);
        } else if (tree instanceof S.Macro) {
            return visitMacro((S.Macro) tree, p);
        } else if (tree instanceof S.Quote) {
            return visitQuote((S.Quote) tree, p);
        } else if (tree instanceof S.Quote.Type) {
            return visitQuoteType((S.Quote.Type) tree, p);
        } else if (tree instanceof S.Splice) {
            return visitSplice((S.Splice) tree, p);
        } else if (tree instanceof S.ExtensionMethods) {
            return visitExtensionMethods((S.ExtensionMethods) tree, p);
        } else if (tree instanceof S.For) {
            return visitFor((S.For) tree, p);
        } else if (tree instanceof S.For.Enumerator) {
            return visitForEnumerator((S.For.Enumerator) tree, p);
        } else if (tree instanceof S.Try) {
            return visitSTry((S.Try) tree, p);
        }
        return super.visit(tree, p);
    }

    public J visitScalaCompilationUnit(S.CompilationUnit scu, PrintOutputCapture<P> p) {
        beforeSyntax(scu, Space.Location.COMPILATION_UNIT_PREFIX, p);

        if (scu.getPackageDeclaration() != null) {
            visit(scu.getPackageDeclaration(), p);
        }

        visitStatements(scu.getPadding().getStatements(), JRightPadded.Location.BLOCK_STATEMENT, p);
        if (scu.getPackageDeclaration() != null) {
            visitEndMarker(scu.getPackageDeclaration(), p);
        }

        visitSpace(scu.getEof(), Space.Location.COMPILATION_UNIT_EOF, p);
        afterSyntax(scu, p);
        return scu;
    }

    public J visitScalaPackageDeclaration(S.PackageDeclaration pkg, PrintOutputCapture<P> p) {
        beforeSyntax(pkg, Space.Location.PACKAGE_PREFIX, p);
        visit(pkg.getName(), p);
        visit(pkg.getBody(), p);
        afterSyntax(pkg, p);
        return pkg;
    }

    @Override
    public J visitPackage(J.Package pkg, PrintOutputCapture<P> p) {
        beforeSyntax(pkg, Space.Location.PACKAGE_PREFIX, p);
        p.append("package");
        visit(pkg.getExpression(), p);
        if (pkg.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            p.append(':');
        }
        if (pkg.getMarkers().findFirst(PackageSemicolon.class).isPresent()) {
            p.append(';');
        }
        // Note: No semicolon in Scala package declarations
        afterSyntax(pkg, p);
        return pkg;
    }

    @Override
    public J visitIdentifier(J.Identifier ident, PrintOutputCapture<P> p) {
        // A Quoted marker means the simple name is the bare identifier and the
        // source form is backtick-quoted (e.g. a `trait` package segment).
        if (ident.getMarkers().findFirst(Quoted.class).isPresent()) {
            visitSpace(Space.EMPTY, Space.Location.ANNOTATIONS, p);
            visit(ident.getAnnotations(), p);
            beforeSyntax(ident, Space.Location.IDENTIFIER_PREFIX, p);
            p.append('`').append(ident.getSimpleName()).append('`');
            afterSyntax(ident, p);
            return ident;
        }
        return super.visitIdentifier(ident, p);
    }

    @Override
    public J visitImport(J.Import import_, PrintOutputCapture<P> p) {
        beforeSyntax(import_, Space.Location.IMPORT_PREFIX, p);
        // For the continuation in a comma-separated import (e.g. the second
        // `b._` in `import a._, b._`), the parser emits a `J.Import` with a
        // CommaContinuation marker. The prefix carries any whitespace before
        // the `,`; the qualifier's prefix carries whitespace after.
        if (import_.getMarkers().findFirst(org.openrewrite.scala.marker.CommaContinuation.class).isPresent()) {
            p.append(',');
        } else {
            p.append("import ");
        }

        // Visit the import expression
        // Wildcard imports: Scala 2 uses `._`, Scala 3 uses `.*`
        // The name field preserves which was used in source.
        J.FieldAccess qualid = import_.getQualid();
        if (isWildcardImport(qualid)) {
            visitWildcardSelection(qualid, p);
        } else {
            visit(qualid, p);
        }

        afterSyntax(import_, p);
        return import_;
    }

    private boolean isSyntheticPredefChain(J.FieldAccess fa) {
        // Detect compiler-synthetic _root_.scala.Predef.??? chains from procedure-syntax
        // desugaring. Require both the `???` leaf and the `_root_` root so that real
        // user-written `_root_.foo.bar` imports/qualifiers aren't suppressed.
        String leaf = fa.getSimpleName();
        if (!"???".equals(leaf) && !"$qmark$qmark$qmark".equals(leaf)) {
            return false;
        }
        return chainStartsAtRoot(fa);
    }

    private boolean chainStartsAtRoot(J.FieldAccess fa) {
        if (fa.getTarget() instanceof J.FieldAccess) {
            return chainStartsAtRoot((J.FieldAccess) fa.getTarget());
        }
        if (fa.getTarget() instanceof J.Identifier) {
            return "_root_".equals(((J.Identifier) fa.getTarget()).getSimpleName());
        }
        return false;
    }

    private boolean isWildcardImport(J.FieldAccess qualid) {
        J.Identifier name = qualid.getName();
        String n = name.getSimpleName();
        // Scala 2 (`._`), Scala 3 (`.*`), and the Scala 3 given form (`.given`) are all
        // wildcard-style selectors. Printing routes through the wildcard path so the
        // selector name (preserved verbatim by the parser) is appended as-is.
        return "*".equals(n) || "_".equals(n) || "given".equals(n);
    }

    private void visitWildcardSelection(J.FieldAccess qualid, PrintOutputCapture<P> p) {
        beforeSyntax(qualid.getPrefix(), qualid.getMarkers(), null, p);
        visit(qualid.getTarget(), p);
        p.append('.');
        J.Identifier wildcard = qualid.getName();
        beforeSyntax(wildcard.getPrefix(), wildcard.getMarkers(), null, p);
        p.append(wildcard.getSimpleName());
        afterSyntax(wildcard, p);
        afterSyntax(qualid, p);
    }

    @Override
    public J visitClassDeclaration(J.ClassDeclaration classDecl, PrintOutputCapture<P> p) {
        if (classDecl.getMarkers().findFirst(Given.class).isPresent()) {
            return visitStructuralGiven(classDecl, p);
        }

        // Check if this is a Scala object declaration
        boolean isObject = classDecl.getMarkers().findFirst(SObject.class).isPresent();

        // For Scala classes, we need special handling for extends/with clauses
        // Use custom handling only if this is actually a Scala class
        boolean needsScalaHandling = isObject;

        // Check if this is a trait (Interface kind in Scala)
        if (classDecl.getKind() == J.ClassDeclaration.Kind.Type.Interface) {
            needsScalaHandling = true;
        }

        // Check if we have Scala-style "with" clauses
        if (classDecl.getImplements() != null && !classDecl.getImplements().isEmpty()) {
            needsScalaHandling = true;
        }

        // Or if we have a primary constructor at all — Scala distinguishes
        // `class Foo`, `class Foo()`, and `class Foo(x)` via container presence,
        // emptiness, and an OmitParentheses marker on the container.
        if (classDecl.getPadding().getPrimaryConstructor() != null) {
            needsScalaHandling = true;
        }

        // Or if we have type parameters (to ensure square brackets in Scala)
        if (classDecl.getPadding().getTypeParameters() != null &&
            !classDecl.getPadding().getTypeParameters().getElements().isEmpty()) {
            needsScalaHandling = true;
        }

        if (needsScalaHandling) {
            // Custom handling for Scala classes
            beforeSyntax(classDecl, Space.Location.CLASS_DECLARATION_PREFIX, p);
            visit(classDecl.getLeadingAnnotations(), p);

            // For objects, skip the final modifier only when it's implicit (synthesized
            // because objects are implicitly final). An explicitly written `final` carries
            // no Implicit marker and must be printed to round-trip faithfully.
            for (J.Modifier m : classDecl.getModifiers()) {
                if (!(isObject && m.getType() == J.Modifier.Type.Final &&
                      m.getMarkers().findFirst(Implicit.class).isPresent())) {
                    visit(m, p);
                }
            }

            visit(classDecl.getPadding().getKind().getAnnotations(), p);
            visitSpace(classDecl.getPadding().getKind().getPrefix(), Space.Location.CLASS_KIND, p);

            // Print the appropriate keyword
            String kind = "";
            if (isObject && classDecl.getKind() == J.ClassDeclaration.Kind.Type.Enum) {
                // Enum case: `case Red extends Color`
                kind = "case";
            } else if (isObject) {
                kind = "object";
            } else {
                switch (classDecl.getKind()) {
                    case Class:
                        kind = "class";
                        break;
                    case Enum:
                        kind = "enum";
                        break;
                    case Interface:
                        kind = "trait";  // Scala uses trait, not interface
                        break;
                    case Annotation:
                        kind = "@interface";
                        break;
                    case Record:
                        kind = "record";
                        break;
                }
            }
            p.append(kind);

            visit(classDecl.getName(), p);
            visitTypeParameters(classDecl.getPadding().getTypeParameters(), p);

            visitPrimaryConstructor(classDecl.getPadding().getPrimaryConstructor(), p);

            if (classDecl.getPadding().getExtends() != null) {
                visitSpace(classDecl.getPadding().getExtends().getBefore(), Space.Location.EXTENDS, p);
                p.append("extends");
                visit(classDecl.getPadding().getExtends().getElement(), p);
            }

            // Without an extends clause, the first trait follows "extends"
            visitWithParents(classDecl.getPadding().getImplements(),
                    classDecl.getPadding().getExtends() != null ? "with" : "extends", p);

            if (classDecl.getPadding().getPermits() != null) {
                visitContainer(" permits", classDecl.getPadding().getPermits(), JContainer.Location.PERMITS, ",", "", p);
            }

            visit(classDecl.getBody(), p);
            afterSyntax(classDecl, p);
            return classDecl;
        } else {
            // No Scala-specific structure (no primary constructor, no object/trait/with/type-params).
            // Fall through to default Java printing.
            return super.visitClassDeclaration(classDecl, p);
        }
    }

    /**
     * A {@code given} that defines what it implements, such as {@code given intOrd: Ord[Int] with { ... }}.
     * What it implements follows a colon when the given has a name, type parameters or a using clause, and
     * follows {@code =>} in the {@link GivenConditionArrow} form.
     */
    private J visitStructuralGiven(J.ClassDeclaration given, PrintOutputCapture<P> p) {
        beforeSyntax(given, Space.Location.CLASS_DECLARATION_PREFIX, p);
        visit(given.getLeadingAnnotations(), p);
        for (J.Modifier m : given.getModifiers()) {
            if (!m.getMarkers().findFirst(Implicit.class).isPresent()) {
                visit(m, p);
            }
        }
        visit(given.getPadding().getKind().getAnnotations(), p);
        visitSpace(given.getPadding().getKind().getPrefix(), Space.Location.CLASS_KIND, p);
        p.append("given");
        visit(given.getName(), p);

        GivenConditionArrow arrow = given.getMarkers().findFirst(GivenConditionArrow.class).orElse(null);
        if (arrow != null && arrow.getBeforeNameColon() != null) {
            visitSpace(arrow.getBeforeNameColon(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append(':');
        }
        visitTypeParameters(given.getPadding().getTypeParameters(), p);
        if (arrow != null && arrow.getBeforeTypeParametersArrow() != null) {
            visitSpace(arrow.getBeforeTypeParametersArrow(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append("=>");
        }
        JContainer<Statement> primaryConstructor = given.getPadding().getPrimaryConstructor();
        visitPrimaryConstructor(primaryConstructor, p);

        JLeftPadded<TypeTree> extends_ = given.getPadding().getExtends();
        if (extends_ != null) {
            visitSpace(extends_.getBefore(), Space.Location.EXTENDS, p);
            if (arrow != null) {
                p.append("=>");
            } else if (!given.getSimpleName().isEmpty() || given.getTypeParameters() != null ||
                       primaryConstructor != null && !primaryConstructor.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
                p.append(':');
            }
            visit(extends_.getElement(), p);
        }
        visitWithParents(given.getPadding().getImplements(), "with", p);
        visit(given.getBody(), p);
        afterSyntax(given, p);
        return given;
    }

    private void visitWithParents(@Nullable JContainer<TypeTree> parents, String firstKeyword, PrintOutputCapture<P> p) {
        if (parents == null) {
            return;
        }
        visitSpace(parents.getBefore(), Space.Location.IMPLEMENTS, p);
        String separator = parents.getMarkers().findFirst(CommaSeparatedParents.class).isPresent() ? "," : "with";
        p.append("with".equals(firstKeyword) ? separator : firstKeyword);
        List<JRightPadded<TypeTree>> elements = parents.getPadding().getElements();
        for (int i = 0; i < elements.size(); i++) {
            visit(elements.get(i).getElement(), p);
            if (i < elements.size() - 1) {
                visitSpace(elements.get(i).getAfter(), Space.Location.IMPLEMENTS_SUFFIX, p);
                p.append(separator);
            }
        }
    }

    /**
     * An {@link OmitParentheses} container prints its elements without parens, for a
     * given's bare-type condition such as {@code given Ord[Int] => Foo}.
     */
    private void visitPrimaryConstructor(@Nullable JContainer<Statement> primaryConstructor, PrintOutputCapture<P> p) {
        if (primaryConstructor == null) {
            return;
        }
        boolean parens = !primaryConstructor.getMarkers().findFirst(OmitParentheses.class).isPresent();
        if (!parens && primaryConstructor.getElements().isEmpty()) {
            return;
        }
        visitSpace(primaryConstructor.getBefore(), Space.Location.RECORD_STATE_VECTOR, p);
        if (parens) {
            p.append('(');
        }
        List<JRightPadded<Statement>> ctorElements = primaryConstructor.getPadding().getElements();
        for (int i = 0; i < ctorElements.size(); i++) {
            JRightPadded<Statement> rp = ctorElements.get(i);
            Statement element = rp.getElement();
            ParameterClause clause = element.getMarkers().findFirst(ParameterClause.class).orElse(null);
            if (clause != null) {
                if (parens) {
                    p.append(')');
                }
                if (clause.getBeforeArrow() != null) {
                    visitSpace(clause.getBeforeArrow(), Space.Location.LANGUAGE_EXTENSION, p);
                    p.append("=>");
                }
                parens = clause.isParenthesized();
                if (parens) {
                    visitSpace(clause.getPrefix(), Space.Location.RECORD_STATE_VECTOR, p);
                    p.append('(');
                }
            }
            if (element instanceof J.VariableDeclarations) {
                printParameter((J.VariableDeclarations) element, p);
            } else {
                visit(element, p);
            }
            boolean lastOfClause = i == ctorElements.size() - 1 ||
                                   ctorElements.get(i + 1).getElement().getMarkers().findFirst(ParameterClause.class).isPresent();
            visitListElementSuffix(rp, lastOfClause, Space.Location.RECORD_STATE_VECTOR_SUFFIX, p);
        }
        if (parens) {
            p.append(')');
        }
        // An LST written before ParameterClause holds the later clauses as text.
        primaryConstructor.getMarkers()
            .findFirst(org.openrewrite.scala.marker.ExtraConstructorParamLists.class)
            .ifPresent(m -> p.append(m.text()));
    }

    private void visitTypeParameters(@Nullable JContainer<J.TypeParameter> typeParams, PrintOutputCapture<P> p) {
        if (typeParams != null && !typeParams.getElements().isEmpty()) {
            // In Scala, type parameters use square brackets, not angle brackets
            visitSpace(typeParams.getBefore(), Space.Location.TYPE_PARAMETERS, p);
            p.append('[');
            List<JRightPadded<J.TypeParameter>> elements = typeParams.getPadding().getElements();
            for (int i = 0; i < elements.size(); i++) {
                visit(elements.get(i).getElement(), p);
                visitListElementSuffix(elements.get(i), i == elements.size() - 1, Space.Location.TYPE_PARAMETER_SUFFIX, p);
            }
            p.append(']');
        }
    }

    @Override
    public J visitBlock(J.Block block, PrintOutputCapture<P> p) {
        // OmitBraces blocks print statements without { } — used for braceless bodies,
        // synthetic lambda body blocks, and expression-position blocks
        if (block.getMarkers().findFirst(org.openrewrite.scala.marker.OmitBraces.class).isPresent()) {
            beforeSyntax(block, Space.Location.BLOCK_PREFIX, p);
            visitStatements(block.getPadding().getStatements(), JRightPadded.Location.BLOCK_STATEMENT, p);
            visitSpace(block.getEnd(), Space.Location.BLOCK_END, p);
            afterSyntax(block, p);
            return block;
        }
        GivenWith givenWith = block.getMarkers().findFirst(GivenWith.class).orElse(null);
        if (givenWith != null) {
            beforeSyntax(block, Space.Location.BLOCK_PREFIX, p);
            p.append("with");
            boolean braces = !block.getMarkers().findFirst(IndentedSyntax.class).isPresent();
            if (braces) {
                visitSpace(givenWith.getBeforeBrace(), Space.Location.BLOCK_PREFIX, p);
                p.append('{');
            }
            visitStatements(block.getPadding().getStatements(), JRightPadded.Location.BLOCK_STATEMENT, p);
            visitSpace(block.getEnd(), Space.Location.BLOCK_END, p);
            if (braces) {
                p.append('}');
            }
            afterSyntax(block, p);
            return block;
        }
        // Scala 3 braceless (indentation-based) blocks use `:` instead of `{}`
        if (block.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            beforeSyntax(block, Space.Location.BLOCK_PREFIX, p);
            p.append(':');
            visitStatements(block.getPadding().getStatements(), JRightPadded.Location.BLOCK_STATEMENT, p);
            visitSpace(block.getEnd(), Space.Location.BLOCK_END, p);
            afterSyntax(block, p);
            return block;
        }
        return super.visitBlock(block, p);
    }

    @Override
    public J visitReturn(J.Return return_, PrintOutputCapture<P> p) {
        // Check if this is an implicit return (last expression in a block)
        if (return_.getMarkers().findFirst(ImplicitReturn.class).isPresent()) {
            // Print only the expression, not the return keyword
            beforeSyntax(return_, Space.Location.RETURN_PREFIX, p);
            visit(return_.getExpression(), p);
            afterSyntax(return_, p);
            return return_;
        }
        // Otherwise use the default Java printing
        return super.visitReturn(return_, p);
    }

    @Override
    public J visitForEachLoop(J.ForEachLoop forEachLoop, PrintOutputCapture<P> p) {
        if (forEachLoop.getMarkers().findFirst(ScalaForLoop.class).isPresent()) {
            // Scala for-comprehension: for (x <- iterable) body
            beforeSyntax(forEachLoop, Space.Location.FOR_EACH_LOOP_PREFIX, p);
            p.append("for");
            J.ForEachLoop.Control ctrl = forEachLoop.getControl();
            beforeSyntax(ctrl, Space.Location.FOR_EACH_CONTROL_PREFIX, p);
            p.append('(');

            // Print the variable (just the name, no type)
            JRightPadded<Statement> variable = ctrl.getPadding().getVariable();
            Statement varStmt = variable.getElement();
            if (varStmt instanceof J.VariableDeclarations) {
                J.VariableDeclarations varDecl = (J.VariableDeclarations) varStmt;
                beforeSyntax(varDecl, Space.Location.VARIABLE_DECLARATIONS_PREFIX, p);
                if (!varDecl.getVariables().isEmpty()) {
                    printVariableName(varDecl.getVariables().get(0), p);
                }
                afterSyntax(varDecl, p);
            } else {
                visit(varStmt, p);
            }

            // Print "<-" with spaces from the padding
            visitSpace(variable.getAfter(), JRightPadded.Location.FOREACH_VARIABLE.getAfterLocation(), p);
            p.append(arrow(forEachLoop, "<-"));

            // Print the iterable
            JRightPadded<Expression> iterable = ctrl.getPadding().getIterable();
            visit(iterable.getElement(), p);
            visitSpace(iterable.getAfter(), JRightPadded.Location.FOREACH_ITERABLE.getAfterLocation(), p);
            p.append(')');
            afterSyntax(ctrl, p);

            // Print the body
            visitStatement(forEachLoop.getPadding().getBody(), JRightPadded.Location.FOR_BODY, p);
            afterSyntax(forEachLoop, p);
            return forEachLoop;
        }
        return super.visitForEachLoop(forEachLoop, p);
    }

    public J visitTypeAscription(S.TypeAscription typeAscription, PrintOutputCapture<P> p) {
        beforeSyntax(typeAscription, Space.Location.LANGUAGE_EXTENSION, p);
        visit(typeAscription.getExpression(), p);
        typeAscription.getMarkers()
                .findFirst(org.openrewrite.scala.marker.TypeAscriptionColonPrefix.class)
                .ifPresent(m -> visitSpace(m.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        p.append(':');
        visit(typeAscription.getTypeTree(), p);
        afterSyntax(typeAscription, p);
        return typeAscription;
    }

    public J visitFunctionCall(S.FunctionCall fc, PrintOutputCapture<P> p) {
        beforeSyntax(fc, Space.Location.LANGUAGE_EXTENSION, p);
        visitRightPadded(fc.getPadding().getFunction(), JRightPadded.Location.LANGUAGE_EXTENSION, "", p);
        if (fc.getMarkers().findFirst(BlockArgument.class).isPresent()) {
            // Trailing block argument: `foo(1) { ... }`. The block prints its own braces,
            // so we skip the parentheses and delimiters entirely.
            for (Expression arg : fc.getArguments()) {
                visit(arg, p);
            }
        } else if (fc.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            // Colon-indented arg list: `foo(x):\n  ...`. The arg's prefix carries the indent.
            p.append(':');
            for (Expression arg : fc.getArguments()) {
                visit(arg, p);
            }
        } else {
            visitContainer("(", fc.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", ")", p);
        }
        afterSyntax(fc, p);
        return fc;
    }

    public J visitConstructorInvocation(S.ConstructorInvocation ci, PrintOutputCapture<P> p) {
        beforeSyntax(ci, Space.Location.LANGUAGE_EXTENSION, p);
        visit(ci.getTypeTree(), p);
        visitContainer("(", ci.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", ")", p);
        afterSyntax(ci, p);
        return ci;
    }

    @Override
    public J visitTypeCast(J.TypeCast typeCast, PrintOutputCapture<P> p) {
        // asInstanceOf handling
        beforeSyntax(typeCast, Space.Location.TYPE_CAST_PREFIX, p);
        visit(typeCast.getExpression(), p);
        Optional<AsInstanceOfPrefix> asInstanceOfPrefix = typeCast.getMarkers().findFirst(AsInstanceOfPrefix.class);
        if (asInstanceOfPrefix.isPresent()) {
            visitSpace(asInstanceOfPrefix.get().getPrefix(), Space.Location.LANGUAGE_EXTENSION, p);
        }
        p.append(".asInstanceOf");
        if (typeCast.getClazz() instanceof J.ControlParentheses) {
            J.ControlParentheses<?> controlParens = (J.ControlParentheses<?>) typeCast.getClazz();
            beforeSyntax(controlParens, Space.Location.CONTROL_PARENTHESES_PREFIX, p);
            p.append('[');
            visitRightPadded(controlParens.getPadding().getTree(), JRightPadded.Location.PARENTHESES, "", p);
            p.append(']');
            afterSyntax(controlParens, p);
        }
        afterSyntax(typeCast, p);
        return typeCast;
    }

    @Override
    public J visitVariableDeclarations(J.VariableDeclarations multiVariable, PrintOutputCapture<P> p) {
        beforeSyntax(multiVariable, Space.Location.VARIABLE_DECLARATIONS_PREFIX, p);
        visit(multiVariable.getLeadingAnnotations(), p);

        // Check if this is a lambda parameter - if so, don't print val/var
        boolean isLambdaParam = multiVariable.getMarkers().findFirst(
            org.openrewrite.scala.marker.LambdaParameter.class).isPresent();

        // Print modifiers, but handle Final specially since Scala uses val/var.
        // The implicit Final modifier (keyword=null) marks val (or given, when a Given marker
        // is present on the declaration). Its prefix carries the source whitespace between the
        // last visible modifier (or annotations) and the val/given keyword.
        // An explicit "final" modifier prints normally.
        boolean isGiven = multiVariable.getMarkers().findFirst(
            org.openrewrite.scala.marker.Given.class).isPresent();
        boolean hasVisibleModifier = false;
        String valVarKeyword = isGiven ? "given" : "var";
        J.Modifier valVarModifier = null;
        Optional<ValVarKeyword> valVarKeywordMarker = multiVariable.getMarkers().findFirst(ValVarKeyword.class);
        boolean annotationGapBridged = false;
        for (J.Modifier m : multiVariable.getModifiers()) {
            if (m.getType() == J.Modifier.Type.Final && !"final".equals(m.getKeyword())) {
                // Implicit Final marking val/given — capture prefix, don't visit.
                if (!isGiven) {
                    valVarKeyword = "val";
                }
                valVarModifier = m;
            } else {
                if (m.getType() == J.Modifier.Type.Final && "final".equals(m.getKeyword())) {
                    // Explicit "final" keyword still implies val (Scala val is implicitly final).
                    valVarKeyword = "val";
                }
                if (!hasVisibleModifier && !multiVariable.getLeadingAnnotations().isEmpty() && m.getPrefix().isEmpty()) {
                    p.append(" ");
                    annotationGapBridged = true;
                }
                visit(m, p);
                hasVisibleModifier = true;
            }
        }

        // Print val/var/given (unless it's a lambda parameter)
        if (!isLambdaParam) {
            if (valVarModifier != null) {
                beforeSyntax(valVarModifier, Space.Location.MODIFIER_PREFIX, p);
            } else if (valVarKeywordMarker.isPresent()) {
                p.append(valVarKeywordMarker.get().beforeKeyword());
            } else if (hasVisibleModifier) {
                p.append(" ");
            } else if (!annotationGapBridged && !multiVariable.getLeadingAnnotations().isEmpty()) {
                p.append(" ");
            }
            p.append(valVarKeyword);
            if (valVarModifier != null) {
                afterSyntax(valVarModifier, p);
            }
        }

        // In Scala, variable declarations don't have a type at the declaration level
        // Each variable has its own type annotation

        // Visit each variable (the variable's prefix already contains the space)
        visitRightPadded(multiVariable.getPadding().getVariables(), JRightPadded.Location.NAMED_VARIABLE, ",", p);

        afterSyntax(multiVariable, p);
        return multiVariable;
    }

    @Override
    public J visitVariable(J.VariableDeclarations.NamedVariable variable, PrintOutputCapture<P> p) {
        beforeSyntax(variable, Space.Location.VARIABLE_PREFIX, p);

        // Print the variable name unless it's a synthesized name suppressed by OmitName
        // (e.g. anonymous `using` parameters: `def f(using Ord[T])`).
        boolean omitName = variable.getMarkers().findFirst(
            org.openrewrite.scala.marker.OmitName.class).isPresent();
        if (!omitName) {
            visit(variable.getName(), p);
        }

        // In Scala, type annotation comes after the name
        J.VariableDeclarations parent = getCursor().firstEnclosing(J.VariableDeclarations.class);
        if (parent != null && parent.getTypeExpression() != null) {
            // Print space before colon if present (e.g., `given IntSchema : SchemaFor[Int]`)
            // Stored in varargs field (repurposed, unused in Scala)
            if (parent.getVarargs() != null) {
                visitSpace(parent.getVarargs(), Space.Location.VARARGS, p);
            }
            // Skip the colon when the name is omitted (anonymous `using` param).
            if (!omitName) {
                p.append(":");
            }
            visit(parent.getTypeExpression(), p);

            // If there's an initializer, use visitLeftPadded to handle it properly
            visitLeftPadded("=", variable.getPadding().getInitializer(), JLeftPadded.Location.VARIABLE_INITIALIZER, p);
        } else {
            // No type annotation, handle initializer normally
            visitLeftPadded("=", variable.getPadding().getInitializer(), JLeftPadded.Location.VARIABLE_INITIALIZER, p);
        }

        afterSyntax(variable, p);
        return variable;
    }

    @Override
    public J visitNewClass(J.NewClass newClass, PrintOutputCapture<P> p) {
        beforeSyntax(newClass, Space.Location.NEW_CLASS_PREFIX, p);
        if (newClass.getPadding().getEnclosing() != null) {
            visitRightPadded(newClass.getPadding().getEnclosing(), JRightPadded.Location.NEW_CLASS_ENCLOSING, ".", p);
        }
        p.append("new");
        JContainer<Expression> arguments = newClass.getPadding().getArguments();
        boolean printArguments = arguments != null &&
                (!arguments.getMarkers().findFirst(OmitParentheses.class).isPresent() ||
                 !arguments.getElements().stream().allMatch(J.Empty.class::isInstance));
        if (newClass.getClazz() instanceof J.IntersectionType && printArguments) {
            J.IntersectionType intersectionType = (J.IntersectionType) newClass.getClazz();
            beforeSyntax(intersectionType, Space.Location.INTERSECTION_TYPE_PREFIX, p);
            visitSpace(intersectionType.getPadding().getBounds().getBefore(), Space.Location.TYPE_BOUNDS, p);

            List<JRightPadded<TypeTree>> bounds = intersectionType.getPadding().getBounds().getPadding().getElements();
            if (!bounds.isEmpty()) {
                JRightPadded<TypeTree> first = bounds.get(0);
                visit(first.getElement(), p);
                visitContainer("(", arguments, JContainer.Location.NEW_CLASS_ARGUMENTS, ",", ")", p);
                newClass.getMarkers()
                        .findFirst(org.openrewrite.scala.marker.ExtraConstructorParamLists.class)
                        .ifPresent(m -> p.append(m.text()));
                for (int i = 1; i < bounds.size(); i++) {
                    visitSpace(bounds.get(i - 1).getAfter(), Space.Location.TYPE_BOUND_SUFFIX, p);
                    p.append("with");
                    JRightPadded<TypeTree> bound = bounds.get(i);
                    visit(bound.getElement(), p);
                }
            }
            afterSyntax(intersectionType, p);
        } else {
            visit(newClass.getClazz(), p);
            if (printArguments) {
                visitContainer("(", arguments, JContainer.Location.NEW_CLASS_ARGUMENTS, ",", ")", p);
            }
            newClass.getMarkers()
                    .findFirst(org.openrewrite.scala.marker.ExtraConstructorParamLists.class)
                    .ifPresent(m -> p.append(m.text()));
        }
        visit(newClass.getBody(), p);
        afterSyntax(newClass, p);
        return newClass;
    }

    @Override
    public J visitIntersectionType(J.IntersectionType intersectionType, PrintOutputCapture<P> p) {
        // Scala joins intersections with `with` (anonymous-class parents and the `A with B`
        // form) or with `&` (the Scala 3 operator form, flagged by AmpersandIntersection).
        beforeSyntax(intersectionType, Space.Location.INTERSECTION_TYPE_PREFIX, p);
        String separator = intersectionType.getMarkers().findFirst(AmpersandIntersection.class).isPresent() ? "&" : "with";
        visitContainer("", intersectionType.getPadding().getBounds(), JContainer.Location.TYPE_BOUNDS, separator, "", p);
        afterSyntax(intersectionType, p);
        return intersectionType;
    }

    public J visitUnionType(S.UnionType unionType, PrintOutputCapture<P> p) {
        beforeSyntax(unionType, Space.Location.LANGUAGE_EXTENSION, p);
        JContainer<Expression> types = unionType.getPadding().getTypes();
        visitSpace(types.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        List<JRightPadded<Expression>> padded = types.getPadding().getElements();
        for (int i = 0; i < padded.size(); i++) {
            JRightPadded<Expression> element = padded.get(i);
            visit(element.getElement(), p);
            visitSpace(element.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
            if (i < padded.size() - 1) {
                p.append('|');
            }
        }
        afterSyntax(unionType, p);
        return unionType;
    }

    @Override
    public J visitParameterizedType(J.ParameterizedType type, PrintOutputCapture<P> p) {
        beforeSyntax(type, Space.Location.PARAMETERIZED_TYPE_PREFIX, p);

        // Type-level infix operators (`A op B`) are modeled as `op[A, B]` flagged with
        // InfixTypeNotation; re-emit them in source order as `left op right` rather than
        // as a bracketed type application.
        if (type.getMarkers().findFirst(InfixTypeNotation.class).isPresent() &&
                type.getPadding().getTypeParameters() != null &&
                type.getPadding().getTypeParameters().getPadding().getElements().size() == 2) {
            List<JRightPadded<Expression>> operands = type.getPadding().getTypeParameters().getPadding().getElements();
            JRightPadded<Expression> left = operands.get(0);
            visit(left.getElement(), p);
            visitSpace(left.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
            visit(type.getClazz(), p);
            visit(operands.get(1).getElement(), p);
            afterSyntax(type, p);
            return type;
        }

        visit(type.getClazz(), p);

        // Use Scala-style square brackets for type parameters
        visitContainer("[", type.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, ",", "]", p);

        afterSyntax(type, p);
        return type;
    }

    @Override
    public J visitArrayAccess(J.ArrayAccess arrayAccess, PrintOutputCapture<P> p) {
        beforeSyntax(arrayAccess, Space.Location.ARRAY_ACCESS_PREFIX, p);
        visit(arrayAccess.getIndexed(), p);

        // In Scala, array access uses parentheses, not square brackets
        J.ArrayDimension dimension = arrayAccess.getDimension();
        visitSpace(dimension.getPrefix(), Space.Location.DIMENSION_PREFIX, p);
        p.append('(');
        visitRightPadded(dimension.getPadding().getIndex(), JRightPadded.Location.ARRAY_INDEX, "", p);
        p.append(')');

        afterSyntax(arrayAccess, p);
        return arrayAccess;
    }

    @Override
    public J visitInstanceOf(J.InstanceOf instanceOf, PrintOutputCapture<P> p) {
        beforeSyntax(instanceOf, Space.Location.INSTANCEOF_PREFIX, p);

        // In Scala, instanceof is written as expression.isInstanceOf[Type]
        visitRightPadded(instanceOf.getPadding().getExpression(), JRightPadded.Location.INSTANCEOF, "", p);
        p.append(".isInstanceOf");

        // Extract the type and wrap in square brackets
        p.append('[');
        visit(instanceOf.getClazz(), p);
        p.append(']');

        afterSyntax(instanceOf, p);
        return instanceOf;
    }

    // visitFieldAccess is defined above with TypeProjection and Empty target handling

    @Override
    public J visitModifier(J.Modifier mod, PrintOutputCapture<P> p) {
        // For Private and Protected, use the keyword field which may contain
        // scope qualifiers like private[testing] or protected[this]
        if ((mod.getType() == J.Modifier.Type.Private || mod.getType() == J.Modifier.Type.Protected)
                && mod.getKeyword() != null && mod.getKeyword().contains("[")) {
            visit(mod.getAnnotations(), p);
            beforeSyntax(mod, Space.Location.MODIFIER_PREFIX, p);
            p.append(mod.getKeyword());
            afterSyntax(mod, p);
            return mod;
        }
        // The `val` of a pattern definition is Final by type and prints as written
        if (mod.getType() == J.Modifier.Type.Final && "val".equals(mod.getKeyword())) {
            visit(mod.getAnnotations(), p);
            beforeSyntax(mod, Space.Location.MODIFIER_PREFIX, p);
            p.append("val");
            afterSyntax(mod, p);
            return mod;
        }
        return super.visitModifier(mod, p);
    }

    @Override
    public J visitNewArray(J.NewArray newArray, PrintOutputCapture<P> p) {
        beforeSyntax(newArray, Space.Location.NEW_ARRAY_PREFIX, p);

        // In Scala, array creation uses Array(elements) or Array[Type](elements) syntax
        p.append("Array");

        // Print type parameter if present
        if (newArray.getTypeExpression() != null) {
            p.append('[');
            visit(newArray.getTypeExpression(), p);
            p.append(']');
        }

        // If we have an initializer, print the elements
        if (newArray.getInitializer() != null) {
            // The initializer container already has the proper parentheses spacing
            visitContainer("", newArray.getPadding().getInitializer(), JContainer.Location.NEW_ARRAY_INITIALIZER, ",", "", p);
        } else {
            // Empty array
            p.append("()");
        }

        afterSyntax(newArray, p);
        return newArray;
    }

    @Override
    public J visitMethodInvocation(J.MethodInvocation method, PrintOutputCapture<P> p) {
        // Colon-indented argument: `f: arg`, `obj.method: arg`, or `obj.method[T]: arg`.
        // The arg's prefix carries the indent; we emit `:` in place of `(...)`.
        if (method.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);

            if (method.getMarkers().findFirst(org.openrewrite.scala.marker.FunctionApplication.class).isPresent()) {
                // Function application: `f: arg` — skip the `.apply` name
                visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, "", p);
            } else {
                if (method.getPadding().getSelect() != null) {
                    visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, ".", p);
                }
                visit(method.getName(), p);
            }

            if (method.getTypeParameters() != null && !method.getTypeParameters().isEmpty()) {
                visitContainer("[", method.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, ",", "]", p);
            }

            JContainer<Expression> colonArgs = method.getPadding().getArguments();
            if (colonArgs != null) {
                visitSpace(colonArgs.getBefore(), Space.Location.METHOD_INVOCATION_ARGUMENTS, p);
                p.append(':');
                for (Expression arg : method.getArguments()) {
                    visit(arg, p);
                }
            }

            afterSyntax(method, p);
            return method;
        }

        // Check block argument BEFORE function application — when both are present
        // (e.g. `Seq { 1 }`), the block-arg path should win.
        if (method.getMarkers().findFirst(BlockArgument.class).isPresent()) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);

            if (method.getMarkers().findFirst(org.openrewrite.scala.marker.FunctionApplication.class).isPresent()) {
                // Function application with block arg: `Seq { 1 }`
                // Print select (function name), skip ".apply", print args directly
                visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, "", p);
            } else {
                // Dot-notation with block arg: `list.foreach { x => ... }`
                if (method.getPadding().getSelect() != null) {
                    visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, ".", p);
                }
                visit(method.getName(), p);
            }

            // Type arguments: `intercept[T] { ... }` or `list.foreach[T] { ... }`
            if (method.getTypeParameters() != null && !method.getTypeParameters().isEmpty()) {
                visitContainer("[", method.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, ",", "]", p);
            }

            // Print the block argument — it's typically an S.StatementExpression(J.Block)
            // The J.Block contains the lambda. visitBlock prints the { } braces.
            if (method.getArguments() != null) {
                for (Expression arg : method.getArguments()) {
                    visit(arg, p);
                }
            }

            afterSyntax(method, p);
            return method;
        }

        // Check if this is function application syntax (arr(0) instead of arr.apply(0))
        if (method.getMarkers().findFirst(org.openrewrite.scala.marker.FunctionApplication.class).isPresent()) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);

            // Print the select (e.g., "arr" or "f")
            visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, "", p);

            // Print arguments directly with parentheses (no ".apply")
            visitContainer("(", method.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", ")", p);

            afterSyntax(method, p);
            return method;
        }

        // Check if this is infix notation (list map func instead of list.map(func))
        if (method.getMarkers().findFirst(org.openrewrite.scala.marker.InfixNotation.class).isPresent()) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);

            boolean rightAssoc = method.getMarkers().findFirst(org.openrewrite.scala.marker.RightAssociative.class).isPresent();

            if (rightAssoc) {
                // AST stores right-associative ops semantically (select = right, arg = left).
                // Restore source order on output: <argument> <name> <select>.
                if (method.getArguments() != null) {
                    for (Expression arg : method.getArguments()) {
                        visit(arg, p);
                    }
                }
                visit(method.getName(), p);
                visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, "", p);
            } else {
                visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, "", p);
                visit(method.getName(), p);
                if (method.getArguments() != null) {
                    for (Expression arg : method.getArguments()) {
                        visit(arg, p);
                    }
                }
            }

            afterSyntax(method, p);
            return method;
        }

        // In Scala, method-level type arguments go AFTER the name (e.g., `foo.bar[T](x)`)
        // and use square brackets. Also honor OmitParentheses on the arguments container
        // for parenless calls like `List.newBuilder[Instant]`.
        if (method.getTypeParameters() != null && !method.getTypeParameters().isEmpty()) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);
            visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, ".", p);
            visit(method.getName(), p);
            visitContainer("[", method.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, ",", "]", p);
            JContainer<Expression> args = method.getPadding().getArguments();
            if (args == null || !args.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
                visitContainer("(", args, JContainer.Location.METHOD_INVOCATION_ARGUMENTS, ",", ")", p);
            }
            afterSyntax(method, p);
            return method;
        }

        // If arguments have OmitParentheses (no type args path), suppress the `()` too.
        JContainer<Expression> args = method.getPadding().getArguments();
        if (args != null && args.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
            beforeSyntax(method, Space.Location.METHOD_INVOCATION_PREFIX, p);
            visitRightPadded(method.getPadding().getSelect(), JRightPadded.Location.METHOD_SELECT, ".", p);
            visit(method.getName(), p);
            afterSyntax(method, p);
            return method;
        }

        // For regular method calls, use the default Java printing
        return super.visitMethodInvocation(method, p);
    }

    @Override
    public J visitMemberReference(J.MemberReference memberRef, PrintOutputCapture<P> p) {
        beforeSyntax(memberRef, Space.Location.MEMBER_REFERENCE_PREFIX, p);

        // Print the containing object
        visitRightPadded(memberRef.getPadding().getContaining(), JRightPadded.Location.MEMBER_REFERENCE_CONTAINING, p);

        // In Scala, member references use space + underscore instead of ::
        // e.g., "greet _" instead of "greet::apply"
        visit(memberRef.getPadding().getReference().getElement(), p);

        afterSyntax(memberRef, p);
        return memberRef;
    }

    public J visitLambda(J.Lambda lambda, PrintOutputCapture<P> p) {
        beforeSyntax(lambda, Space.Location.LAMBDA_PREFIX, p);

        // Check if this is an underscore placeholder lambda
        if (lambda.getMarkers().findFirst(UnderscorePlaceholderLambda.class).isPresent()) {
            // For underscore placeholder lambdas, just print the body
            // The underscores in the body will be printed as S.Wildcard
            visit(lambda.getBody(), p);
            afterSyntax(lambda, p);
            return lambda;
        }

        // Partial-function literal: brace form `{ case pat => ... }` or indented form
        // (after a colon-arg call) where braces are absent.
        if (lambda.getMarkers().findFirst(PartialFunctionLiteral.class).isPresent() &&
                lambda.getBody() instanceof J.Block) {
            boolean indented = lambda.getMarkers().findFirst(IndentedSyntax.class).isPresent();
            J.Block cases = (J.Block) lambda.getBody();
            if (!indented) {
                p.append('{');
            }
            beforeSyntax(cases.getPrefix(), cases.getMarkers(), null, p);
            for (JRightPadded<Statement> rp : cases.getPadding().getStatements()) {
                visit(rp.getElement(), p);
                visitSpace(rp.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
                if (rp.getMarkers().findFirst(Semicolon.class).isPresent()) {
                    p.append(';');
                }
            }
            visitSpace(cases.getEnd(), Space.Location.BLOCK_END, p);
            afterSyntax(cases, p);
            if (!indented) {
                p.append('}');
            }
            afterSyntax(lambda, p);
            return lambda;
        }

        // Print lambda parameters
        J.Lambda.Parameters params = lambda.getParameters();
        beforeSyntax(params.getPrefix(), params.getMarkers(), Space.Location.LAMBDA_PARAMETERS_PREFIX, p);

        if (params.isParenthesized()) {
            p.append('(');
        }

        visitRightPadded(params.getPadding().getParameters(), JRightPadded.Location.LAMBDA_PARAM, ",", p);

        if (params.isParenthesized()) {
            p.append(')');
        }
        afterSyntax(params.getMarkers(), p);

        // Print arrow with spacing
        visitSpace(lambda.getArrow(), Space.Location.LAMBDA_ARROW_PREFIX, p);
        if (lambda.getMarkers().findFirst(ContextFunctionArrow.class).isPresent()) {
            p.append("?=>");
        } else {
            p.append(arrow(lambda, "=>"));
        }

        // Print lambda body
        visit(lambda.getBody(), p);

        afterSyntax(lambda, p);
        return lambda;
    }

    public J visitTuplePattern(S.TuplePattern tuplePattern, PrintOutputCapture<P> p) {
        beforeSyntax(tuplePattern, Space.Location.LANGUAGE_EXTENSION, p);
        p.append('(');
        visitContainer("", tuplePattern.getPadding().getElements(), JContainer.Location.LANGUAGE_EXTENSION, ",", "", p);
        p.append(')');
        afterSyntax(tuplePattern, p);
        return tuplePattern;
    }

    @Override
    public J visitWildcard(J.Wildcard wildcard, PrintOutputCapture<P> p) {
        beforeSyntax(wildcard, Space.Location.WILDCARD_PREFIX, p);
        p.append(wildcard.getMarkers().findFirst(UnderscoreWildcard.class).isPresent() ? '_' : '?');
        JLeftPadded<J.Wildcard.Bound> bound = wildcard.getPadding().getBound();
        if (bound != null) {
            visitSpace(bound.getBefore(), Space.Location.WILDCARD_BOUND, p);
            p.append(bound.getElement() == J.Wildcard.Bound.Extends ? "<:" : ">:");
        }
        visit(wildcard.getBoundedType(), p);
        afterSyntax(wildcard, p);
        return wildcard;
    }

    public J visitDoubleBoundedWildcard(S.DoubleBoundedWildcard wildcard, PrintOutputCapture<P> p) {
        beforeSyntax(wildcard, Space.Location.LANGUAGE_EXTENSION, p);
        p.append(wildcard.getMarkers().findFirst(UnderscoreWildcard.class).isPresent() ? '_' : '?');
        visitLeftPadded(">:", wildcard.getPadding().getLowerBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p);
        visitLeftPadded("<:", wildcard.getPadding().getUpperBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p);
        afterSyntax(wildcard, p);
        return wildcard;
    }

    public J visitWildcard(S.Wildcard wildcard, PrintOutputCapture<P> p) {
        beforeSyntax(wildcard, Space.Location.LANGUAGE_EXTENSION, p);
        wildcard.getMarkers().findFirst(TypeParameterVariance.class).ifPresent(variance -> {
            p.append(variance.isCovariant() ? '+' : '-');
            visitSpace(variance.getSuffix(), Space.Location.LANGUAGE_EXTENSION, p);
        });
        p.append('_');
        afterSyntax(wildcard, p);
        return wildcard;
    }

    public J visitTypeAlias(S.TypeAlias typeAlias, PrintOutputCapture<P> p) {
        beforeSyntax(typeAlias, Space.Location.LANGUAGE_EXTENSION, p);
        visit(typeAlias.getLeadingAnnotations(), p);
        for (J.Modifier modifier : typeAlias.getModifiers()) {
            visit(modifier, p);
        }
        visit(typeAlias.getName(), p);
        visitTypeParameters(typeAlias.getPadding().getTypeParameters(), p);
        visitLeftPadded(">:", typeAlias.getPadding().getLowerBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p);
        visitLeftPadded("<:", typeAlias.getPadding().getUpperBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p);
        visitLeftPadded("=", typeAlias.getPadding().getInitializer(), JLeftPadded.Location.LANGUAGE_EXTENSION, p);
        afterSyntax(typeAlias, p);
        return typeAlias;
    }

    public J visitTypeLambda(S.TypeLambda typeLambda, PrintOutputCapture<P> p) {
        beforeSyntax(typeLambda, Space.Location.LANGUAGE_EXTENSION, p);
        visitTypeParameters(typeLambda.getPadding().getTypeParameters(), p);
        visitLeftPadded("=>>", typeLambda.getPadding().getBody(), JLeftPadded.Location.LANGUAGE_EXTENSION, p);
        afterSyntax(typeLambda, p);
        return typeLambda;
    }

    public J visitMatchType(S.MatchType matchType, PrintOutputCapture<P> p) {
        beforeSyntax(matchType, Space.Location.LANGUAGE_EXTENSION, p);
        JRightPadded<TypeTree> selector = matchType.getPadding().getSelector();
        visit(selector.getElement(), p);
        visitSpace(selector.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append("match");
        printCases(matchType.getCases(), matchType.getMarkers().findFirst(IndentedSyntax.class).isPresent(), p);
        afterSyntax(matchType, p);
        return matchType;
    }

    public J visitExport(S.Export export, PrintOutputCapture<P> p) {
        beforeSyntax(export, Space.Location.LANGUAGE_EXTENSION, p);
        if (export.getMarkers().findFirst(org.openrewrite.scala.marker.CommaContinuation.class).isPresent()) {
            p.append(',');
        } else {
            p.append("export ");
        }
        Expression clause = export.getExportClause();
        if (export.getPadding().getSelectors() != null) {
            visit(clause, p);
            p.append('.');
            if (export.getBeforeBrace() != null) {
                visitSpace(export.getBeforeBrace(), Space.Location.LANGUAGE_EXTENSION, p);
            }
            if (export.getMarkers().findFirst(org.openrewrite.scala.marker.OmitImportBraces.class).isPresent()) {
                visitContainer("", export.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, ",", "", p);
            } else {
                visitContainer("{", export.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, ",", "}", p);
            }
        } else if (clause instanceof J.FieldAccess && isWildcardImport((J.FieldAccess) clause)) {
            visitWildcardSelection((J.FieldAccess) clause, p);
        } else {
            visit(clause, p);
        }
        afterSyntax(export, p);
        return export;
    }

    public J visitSImport(S.Import sImport, PrintOutputCapture<P> p) {
        beforeSyntax(sImport, Space.Location.LANGUAGE_EXTENSION, p);
        if (sImport.getMarkers().findFirst(org.openrewrite.scala.marker.CommaContinuation.class).isPresent()) {
            p.append(',');
        } else {
            p.append("import ");
        }
        visitRightPadded(sImport.getPadding().getQualifier(), JRightPadded.Location.LANGUAGE_EXTENSION, p);
        p.append('.');
        visitSpace(sImport.getBeforeBrace(), Space.Location.LANGUAGE_EXTENSION, p);
        if (sImport.getMarkers().findFirst(org.openrewrite.scala.marker.OmitImportBraces.class).isPresent()) {
            visitContainer("", sImport.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, ",", "", p);
        } else {
            visitContainer("{", sImport.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, ",", "}", p);
        }
        afterSyntax(sImport, p);
        return sImport;
    }

    public J visitImportSelector(S.ImportSelector selector, PrintOutputCapture<P> p) {
        beforeSyntax(selector, Space.Location.LANGUAGE_EXTENSION, p);
        if (selector.isGiven()) {
            p.append("given");
            if (selector.getGivenType() != null) {
                visit(selector.getGivenType(), p);
            }
        } else if (selector.isWildcard()) {
            p.append(selector.isLegacyUnderscore() ? "_" : "*");
        } else if (selector.getName() != null) {
            visit(selector.getName(), p);
            JLeftPadded<J.Identifier> alias = selector.getPadding().getAlias();
            if (alias != null) {
                visitSpace(alias.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
                p.append(selector.isUseAsKeyword() ? "as" : arrow(selector, "=>"));
                visit(alias.getElement(), p);
            }
        }
        afterSyntax(selector, p);
        return selector;
    }

    @SuppressWarnings("deprecation")
    public J visitPatternDefinition(S.PatternDefinition patDef, PrintOutputCapture<P> p) {
        beforeSyntax(patDef, Space.Location.LANGUAGE_EXTENSION, p);
        if (patDef.getText() != null) {
            p.append(patDef.getText());
            afterSyntax(patDef, p);
            return patDef;
        }
        visit(patDef.getLeadingAnnotations(), p);
        for (J.Modifier modifier : patDef.getModifiers()) {
            visit(modifier, p);
        }
        List<JRightPadded<J>> patterns = patDef.getPadding().getPatterns().getPadding().getElements();
        for (int i = 0; i < patterns.size(); i++) {
            visit(patterns.get(i).getElement(), p);
            visitSpace(patterns.get(i).getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
            if (i < patterns.size() - 1) {
                p.append(',');
            }
        }
        JLeftPadded<TypeTree> type = patDef.getPadding().getTypeExpression();
        if (type != null) {
            visitSpace(type.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append(':');
            visit(type.getElement(), p);
        }
        JLeftPadded<Expression> initializer = patDef.getPadding().getInitializer();
        if (initializer != null) {
            visitSpace(initializer.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append('=');
            visit(initializer.getElement(), p);
        }
        afterSyntax(patDef, p);
        return patDef;
    }

    public J visitSelfType(S.SelfType selfType, PrintOutputCapture<P> p) {
        beforeSyntax(selfType, Space.Location.LANGUAGE_EXTENSION, p);
        JRightPadded<J.VariableDeclarations> declaration = selfType.getPadding().getDeclaration();
        printParameter(declaration.getElement(), p);
        visitSpace(declaration.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append("=>");
        afterSyntax(selfType, p);
        return selfType;
    }

    public J visitAnonymousGiven(S.AnonymousGiven g, PrintOutputCapture<P> p) {
        beforeSyntax(g, Space.Location.LANGUAGE_EXTENSION, p);
        visit(g.getLeadingAnnotations(), p);
        for (J.Modifier m : g.getModifiers()) {
            visit(m, p);
        }
        // Whitespace between the last modifier (or annotations) and `given`. Captured by
        // the visitor when a modifier precedes the keyword.
        g.getMarkers().findFirst(ValVarKeyword.class)
                .ifPresent(m -> p.append(m.beforeKeyword()));
        p.append("given");
        visit(g.getType(), p);
        JLeftPadded<Expression> init = g.getInitializer();
        if (init != null) {
            visitSpace(init.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append("=");
            visit(init.getElement(), p);
        }
        afterSyntax(g, p);
        return g;
    }

    public J visitSingletonType(S.SingletonType singletonType, PrintOutputCapture<P> p) {
        beforeSyntax(singletonType, Space.Location.LANGUAGE_EXTENSION, p);
        visit(singletonType.getQualifier(), p);
        if (!(singletonType.getQualifier() instanceof J.Literal)) {
            visitSpace(singletonType.getBeforeType(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append(".type");
        }
        afterSyntax(singletonType, p);
        return singletonType;
    }

    public J visitRepeatedType(S.RepeatedType repeatedType, PrintOutputCapture<P> p) {
        beforeSyntax(repeatedType, Space.Location.LANGUAGE_EXTENSION, p);
        visit(repeatedType.getElementType(), p);
        visitSpace(repeatedType.getBeforeStar(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append('*');
        afterSyntax(repeatedType, p);
        return repeatedType;
    }

    public J visitSplatExpression(S.SplatExpression splatExpression, PrintOutputCapture<P> p) {
        beforeSyntax(splatExpression, Space.Location.LANGUAGE_EXTENSION, p);
        visit(splatExpression.getExpression(), p);
        if (splatExpression.getBeforeColon() != null) {
            visitSpace(splatExpression.getBeforeColon(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append(':');
            visitSpace(splatExpression.getAfterColon(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append('_');
        }
        visitSpace(splatExpression.getBeforeStar(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append('*');
        afterSyntax(splatExpression, p);
        return splatExpression;
    }

    public J visitXmlLiteral(S.XmlLiteral xmlLiteral, PrintOutputCapture<P> p) {
        beforeSyntax(xmlLiteral, Space.Location.LANGUAGE_EXTENSION, p);
        p.append(xmlLiteral.getSource());
        afterSyntax(xmlLiteral, p);
        return xmlLiteral;
    }

    public J visitAlternative(S.Alternative alternative, PrintOutputCapture<P> p) {
        beforeSyntax(alternative, Space.Location.LANGUAGE_EXTENSION, p);
        visitContainer("", alternative.getPadding().getPatterns(), JContainer.Location.LANGUAGE_EXTENSION, "|", "", p);
        afterSyntax(alternative, p);
        return alternative;
    }

    public J visitInterpolatedString(S.InterpolatedString interpolatedString, PrintOutputCapture<P> p) {
        beforeSyntax(interpolatedString, Space.Location.LANGUAGE_EXTENSION, p);
        visit(interpolatedString.getInterpolator(), p);
        p.append(interpolatedString.getDelimiter());
        for (Expression part : interpolatedString.getParts()) {
            visit(part, p);
        }
        p.append(interpolatedString.getDelimiter());
        afterSyntax(interpolatedString, p);
        return interpolatedString;
    }

    public J visitInterpolation(S.Interpolation interpolation, PrintOutputCapture<P> p) {
        beforeSyntax(interpolation, Space.Location.LANGUAGE_EXTENSION, p);
        p.append('$');
        if (interpolation.isBraces()) {
            p.append('{');
        }
        visit(interpolation.getExpression(), p);
        visitSpace(interpolation.getAfterExpression(), Space.Location.LANGUAGE_EXTENSION, p);
        if (interpolation.isBraces()) {
            p.append('}');
        }
        afterSyntax(interpolation, p);
        return interpolation;
    }

    @Override
    public J visitDeconstructionPattern(J.DeconstructionPattern deconstructionPattern, PrintOutputCapture<P> p) {
        List<JRightPadded<J>> operands = deconstructionPattern.getPadding().getNested().getPadding().getElements();
        if (operands.size() != 2 || !deconstructionPattern.getMarkers().findFirst(InfixNotation.class).isPresent()) {
            return super.visitDeconstructionPattern(deconstructionPattern, p);
        }
        beforeSyntax(deconstructionPattern, Space.Location.DECONSTRUCTION_PATTERN_PREFIX, p);
        visitRightPadded(operands.subList(0, 1), JContainer.Location.DECONSTRUCTION_PATTERN_NESTED.getElementLocation(), "", p);
        visit(deconstructionPattern.getDeconstructor(), p);
        visitRightPadded(operands.subList(1, 2), JContainer.Location.DECONSTRUCTION_PATTERN_NESTED.getElementLocation(), "", p);
        afterSyntax(deconstructionPattern, p);
        return deconstructionPattern;
    }

    public J visitBinding(S.Binding binding, PrintOutputCapture<P> p) {
        beforeSyntax(binding, Space.Location.LANGUAGE_EXTENSION, p);
        visit(binding.getName(), p);
        visitSpace(binding.getBeforeAt(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append('@');
        visit(binding.getPattern(), p);
        afterSyntax(binding, p);
        return binding;
    }

    public J visitQualifiedSuper(S.QualifiedSuper qualifiedSuper, PrintOutputCapture<P> p) {
        beforeSyntax(qualifiedSuper, Space.Location.LANGUAGE_EXTENSION, p);
        if (qualifiedSuper.getQualifier() != null) {
            visit(qualifiedSuper.getQualifier(), p);
            p.append('.');
        }
        p.append("super");
        if (qualifiedSuper.getMixName() != null) {
            p.append('[');
            visit(qualifiedSuper.getMixName(), p);
            p.append(']');
        }
        afterSyntax(qualifiedSuper, p);
        return qualifiedSuper;
    }

    public J visitAnnotatedExpression(S.AnnotatedExpression annotatedExpression, PrintOutputCapture<P> p) {
        beforeSyntax(annotatedExpression, Space.Location.LANGUAGE_EXTENSION, p);
        visit(annotatedExpression.getExpression(), p);
        visitSpace(annotatedExpression.getBeforeColon(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append(':');
        visit(annotatedExpression.getAnnotation(), p);
        afterSyntax(annotatedExpression, p);
        return annotatedExpression;
    }

    @Override
    public J visitAnnotatedType(J.AnnotatedType annotatedType, PrintOutputCapture<P> p) {
        // Scala writes annotated types as `T @ann` (type first), the reverse of Java's
        // `@ann T`. Scala syntax never produces prefix-form annotated types, so every
        // J.AnnotatedType in a Scala LST is the postfix flavor.
        beforeSyntax(annotatedType, Space.Location.ANNOTATED_TYPE_PREFIX, p);
        visit(annotatedType.getTypeExpression(), p);
        visit(annotatedType.getAnnotations(), p);
        afterSyntax(annotatedType, p);
        return annotatedType;
    }

    public J visitFunctionType(S.FunctionType functionType, PrintOutputCapture<P> p) {
        beforeSyntax(functionType, Space.Location.LANGUAGE_EXTENSION, p);
        JContainer<TypeTree> params = functionType.getPadding().getParameters();
        visitSpace(params.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        if (functionType.isParenthesized()) {
            p.append('(');
        }
        List<JRightPadded<TypeTree>> elements = params.getPadding().getElements();
        for (int i = 0; i < elements.size(); i++) {
            JRightPadded<TypeTree> element = elements.get(i);
            visit(element.getElement(), p);
            visitListElementSuffix(element, i == elements.size() - 1, Space.Location.LANGUAGE_EXTENSION, p);
        }
        if (functionType.isParenthesized()) {
            p.append(')');
        }
        JLeftPadded<TypeTree> rt = functionType.getPadding().getReturnType();
        visitSpace(rt.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        if (functionType.getMarkers().findFirst(ContextFunctionArrow.class).isPresent()) {
            p.append("?=>");
        } else {
            p.append(arrow(functionType, "=>"));
        }
        visit(rt.getElement(), p);
        afterSyntax(functionType, p);
        return functionType;
    }

    public J visitTupleType(S.TupleType tupleType, PrintOutputCapture<P> p) {
        beforeSyntax(tupleType, Space.Location.LANGUAGE_EXTENSION, p);
        JContainer<TypeTree> elements = tupleType.getPadding().getElements();
        visitSpace(elements.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append('(');
        List<JRightPadded<TypeTree>> padded = elements.getPadding().getElements();
        for (int i = 0; i < padded.size(); i++) {
            JRightPadded<TypeTree> element = padded.get(i);
            visit(element.getElement(), p);
            visitListElementSuffix(element, i == padded.size() - 1, Space.Location.LANGUAGE_EXTENSION, p);
        }
        p.append(')');
        afterSyntax(tupleType, p);
        return tupleType;
    }

    public J visitRefinedType(S.RefinedType refinedType, PrintOutputCapture<P> p) {
        beforeSyntax(refinedType, Space.Location.LANGUAGE_EXTENSION, p);
        if (refinedType.getParent() != null) {
            visit(refinedType.getParent(), p);
        }
        visit(refinedType.getRefinements(), p);
        afterSyntax(refinedType, p);
        return refinedType;
    }

    public J visitExistentialType(S.ExistentialType existentialType, PrintOutputCapture<P> p) {
        beforeSyntax(existentialType, Space.Location.LANGUAGE_EXTENSION, p);
        visit(existentialType.getUnderlying(), p);
        JLeftPadded<J.Block> clause = existentialType.getPadding().getClause();
        visitSpace(clause.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append("forSome");
        visit(clause.getElement(), p);
        afterSyntax(existentialType, p);
        return existentialType;
    }

    public J visitMacro(S.Macro macro, PrintOutputCapture<P> p) {
        beforeSyntax(macro, Space.Location.LANGUAGE_EXTENSION, p);
        p.append("macro");
        visit(macro.getExpression(), p);
        afterSyntax(macro, p);
        return macro;
    }

    public J visitQuote(S.Quote quote, PrintOutputCapture<P> p) {
        beforeSyntax(quote, Space.Location.LANGUAGE_EXTENSION, p);
        p.append('\'');
        printStaged(quote.getBody(), isKeywordLiteral(quote.getBody()), p);
        afterSyntax(quote, p);
        return quote;
    }

    public J visitQuoteType(S.Quote.Type type, PrintOutputCapture<P> p) {
        beforeSyntax(type, Space.Location.LANGUAGE_EXTENSION, p);
        p.append('[');
        visitStatements(type.getPadding().getDefinitions(), JRightPadded.Location.LANGUAGE_EXTENSION, p);
        visitRightPadded(type.getPadding().getTypeExpression(), JRightPadded.Location.LANGUAGE_EXTENSION, p);
        p.append(']');
        afterSyntax(type, p);
        return type;
    }

    public J visitSplice(S.Splice splice, PrintOutputCapture<P> p) {
        beforeSyntax(splice, Space.Location.LANGUAGE_EXTENSION, p);
        p.append('$');
        printStaged(splice.getBody(), splice.getBody() instanceof S.Wildcard, p);
        afterSyntax(splice, p);
        return splice;
    }

    /** {@code 'true}, {@code 'false} and {@code 'null} need no braces, but {@code '1} is not valid. */
    private static boolean isKeywordLiteral(J body) {
        if (!(body instanceof J.Literal)) {
            return false;
        }
        String source = ((J.Literal) body).getValueSource();
        return "true".equals(source) || "false".equals(source) || "null".equals(source);
    }

    private void printStaged(J body, boolean singleToken, PrintOutputCapture<P> p) {
        boolean braces = !(singleToken || body instanceof J.Block || body instanceof J.Identifier ||
                           body instanceof S.Quote.Type);
        if (braces) {
            p.append('{');
        }
        visit(body, p);
        if (braces) {
            p.append('}');
        }
    }

    public J visitExtensionMethods(S.ExtensionMethods ext, PrintOutputCapture<P> p) {
        beforeSyntax(ext, Space.Location.LANGUAGE_EXTENSION, p);
        p.append("extension");
        if (ext.getTypeParameters() != null) {
            visit(ext.getTypeParameters(), p);
        }
        JContainer<Statement> params = ext.getPadding().getParameters();
        visitSpace(params.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        p.append('(');
        List<JRightPadded<Statement>> paramList = params.getPadding().getElements();
        for (int i = 0; i < paramList.size(); i++) {
            JRightPadded<Statement> param = paramList.get(i);
            Statement element = param.getElement();
            if (element instanceof J.VariableDeclarations) {
                printParameter((J.VariableDeclarations) element, p);
            } else {
                visit(element, p);
            }
            visitListElementSuffix(param, i == paramList.size() - 1, JRightPadded.Location.METHOD_DECLARATION_PARAMETER.getAfterLocation(), p);
        }
        p.append(')');
        visit(ext.getBody(), p);
        afterSyntax(ext, p);
        return ext;
    }

    public J visitFor(S.For forLoop, PrintOutputCapture<P> p) {
        beforeSyntax(forLoop, Space.Location.LANGUAGE_EXTENSION, p);
        p.append("for");
        char open = forLoop.getOpenBracket();
        boolean parenless = open == ' ';  // Scala 3 indented form: no '(' or '{'
        char close = open == '(' ? ')' : '}';
        JContainer<S.For.Enumerator> enums = forLoop.getPadding().getEnumerators();
        visitSpace(enums.getBefore(), Space.Location.LANGUAGE_EXTENSION, p);
        if (!parenless) {
            p.append(open);
        }
        List<JRightPadded<S.For.Enumerator>> elems = enums.getPadding().getElements();
        for (int i = 0; i < elems.size(); i++) {
            JRightPadded<S.For.Enumerator> rp = elems.get(i);
            visit(rp.getElement(), p);
            visitSpace(rp.getAfter(), Space.Location.LANGUAGE_EXTENSION, p);
            // An explicit ';' separator is preserved via a Semicolon marker on the
            // JRightPadded. Newline-separated generators have no marker and no ';'.
            if (rp.getMarkers().findFirst(Semicolon.class).isPresent()) {
                p.append(';');
            }
        }
        if (!parenless) {
            p.append(close);
        }
        visitSpace(forLoop.getBeforeBody(), Space.Location.LANGUAGE_EXTENSION, p);
        if (forLoop.isYielding()) {
            p.append("yield");
        } else if (parenless) {
            p.append("do");
        }
        visit(forLoop.getBody(), p);
        afterSyntax(forLoop, p);
        return forLoop;
    }

    public J visitForEnumerator(S.For.Enumerator enumerator, PrintOutputCapture<P> p) {
        beforeSyntax(enumerator.getPrefix(), enumerator.getMarkers(), Space.Location.LANGUAGE_EXTENSION, p);
        switch (enumerator.getKind()) {
            case Generator:
                if (enumerator.getLhs() != null) visit(enumerator.getLhs(), p);
                visitSpace(enumerator.getBeforeOp(), Space.Location.LANGUAGE_EXTENSION, p);
                p.append(arrow(enumerator, "<-"));
                visit(enumerator.getRhs(), p);
                break;
            case Guard:
                p.append("if");
                visitSpace(enumerator.getBeforeOp(), Space.Location.LANGUAGE_EXTENSION, p);
                visit(enumerator.getRhs(), p);
                break;
            case Assignment:
                if (enumerator.getLhs() != null) visit(enumerator.getLhs(), p);
                visitSpace(enumerator.getBeforeOp(), Space.Location.LANGUAGE_EXTENSION, p);
                p.append("=");
                visit(enumerator.getRhs(), p);
                break;
        }
        afterSyntax(enumerator.getMarkers(), p);
        return enumerator;
    }

    @Override
    protected void afterSyntax(J j, PrintOutputCapture<P> p) {
        // A file-level package's end marker closes the whole file, so the compilation unit prints it.
        if (!(j instanceof J.Package)) {
            visitEndMarker(j, p);
        }
        super.afterSyntax(j, p);
    }

    private void visitEndMarker(J j, PrintOutputCapture<P> p) {
        EndMarker endMarker = j.getMarkers().findFirst(EndMarker.class).orElse(null);
        if (endMarker == null) {
            return;
        }
        String name = EndMarker.nameOf(j);
        // A recipe can turn the element into a kind no end marker closes, which then prints without one.
        if (name != null) {
            visitSpace(endMarker.getBeforeEnd(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append("end");
            visitSpace(endMarker.getBeforeName(), Space.Location.LANGUAGE_EXTENSION, p);
            p.append(name);
        }
    }
}
