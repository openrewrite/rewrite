/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.scala.format;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.OmitParentheses;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.marker.*;
import org.openrewrite.scala.tree.S;

import java.util.List;

/**
 * Normalizes the spaces around operators, commas, type annotations, arrows and braces. Spaces that
 * contain a line break or a comment are never touched.
 */
public class SpacesVisitor<P> extends ScalaIsoVisitor<P> {
    private final SpacesStyle style;

    @Nullable
    private final Tree stopAfter;

    public SpacesVisitor(SpacesStyle style, @Nullable Tree stopAfter) {
        this.style = style;
        this.stopAfter = stopAfter;
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, P p) {
        if (getCursor().getNearestMessage("stop") != null) {
            return (J) tree;
        }
        return super.visit(tree, p);
    }

    @Override
    public @Nullable J postVisit(J tree, P p) {
        if (stopAfter != null && stopAfter.isScope(tree)) {
            getCursor().putMessageOnFirstEnclosing(JavaSourceFile.class, "stop", true);
        }
        return super.postVisit(tree, p);
    }

    @Override
    public J.Binary visitBinary(J.Binary binary, P p) {
        J.Binary b = super.visitBinary(binary, p);
        boolean around = aroundOperator(b.getOperator());
        b = b.getPadding().withOperator(b.getPadding().getOperator().withBefore(space(b.getPadding().getOperator().getBefore(), around)));
        return b.withRight(spaceBeforeOperand(b.getRight(), around));
    }

    @Override
    public J.Assignment visitAssignment(J.Assignment assignment, P p) {
        J.Assignment a = super.visitAssignment(assignment, p);
        boolean around = style.getAroundOperators().getAssignment();
        a = a.getPadding().withAssignment(a.getPadding().getAssignment().withBefore(space(a.getPadding().getAssignment().getBefore(), around)));
        return a.withAssignment(spaceBeforeOperand(a.getAssignment(), around));
    }

    @Override
    public J.AssignmentOperation visitAssignmentOperation(J.AssignmentOperation assignOp, P p) {
        J.AssignmentOperation a = super.visitAssignmentOperation(assignOp, p);
        boolean around = style.getAroundOperators().getAssignment();
        a = a.getPadding().withOperator(a.getPadding().getOperator().withBefore(space(a.getPadding().getOperator().getBefore(), around)));
        return a.withAssignment(spaceBeforeOperand(a.getAssignment(), around));
    }

    @Override
    public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, P p) {
        J.VariableDeclarations v = super.visitVariableDeclarations(multiVariable, p);
        if (v.getTypeExpression() != null && v.getVariables().size() == 1 &&
            !v.getVariables().get(0).getMarkers().findFirst(OmitName.class).isPresent()) {
            if (v.getVarargs() != null && endsWithLetterOrDigit(v.getVariables().get(0).getSimpleName())) {
                v = v.withVarargs(space(v.getVarargs(), false));
            }
            v = v.withTypeExpression(spaceBefore(v.getTypeExpression(), true));
        }
        return v;
    }

    @Override
    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, P p) {
        J.VariableDeclarations.NamedVariable v = super.visitVariable(variable, p);
        JLeftPadded<Expression> initializer = v.getPadding().getInitializer();
        if (initializer == null) {
            return v;
        }
        boolean around = style.getAroundOperators().getAssignment();
        return v.getPadding().withInitializer(initializer
                .withBefore(space(initializer.getBefore(), around))
                .withElement(spaceBeforeOperand(initializer.getElement(), around)));
    }

    @Override
    public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, P p) {
        J.MethodDeclaration m = super.visitMethodDeclaration(method, p);
        TypeTree returnType = m.getReturnTypeExpression();
        if (returnType != null) {
            ReturnTypeColonPrefix colon = returnType.getMarkers().findFirst(ReturnTypeColonPrefix.class).orElse(null);
            if (colon != null && (m.getPadding().getParameters().getMarkers().findFirst(OmitParentheses.class).isPresent() ?
                    endsWithLetterOrDigit(m.getSimpleName()) : true)) {
                returnType = returnType.withMarkers(returnType.getMarkers().setByType(colon.withPrefix(space(colon.getPrefix(), false))));
            }
            m = m.withReturnTypeExpression(spaceBefore(returnType, true));
        }
        m = m.getPadding().withParameters(commas(m.getPadding().getParameters()));
        if (m.getBody() == null || m.getMarkers().findFirst(Curried.class).isPresent() ||
            m.getMarkers().findFirst(ProcedureSyntax.class).isPresent() || m.getMarkers().findFirst(OmitBraces.class).isPresent()) {
            return m;
        }
        J.Block body = m.getBody();
        if (body.getStatements().isEmpty() && body.getMarkers().findFirst(OmitBraces.class).isPresent()) {
            return m;
        }
        boolean around = style.getAroundOperators().getAssignment();
        MethodBodyEqualsPrefix equals = m.getMarkers().findFirst(MethodBodyEqualsPrefix.class).orElse(null);
        if (equals != null) {
            m = m.withMarkers(m.getMarkers().setByType(equals.withPrefix(space(equals.getPrefix(), around))));
        }
        return m.withBody(spaceAfterArrowOrEquals(body, around, equals == null));
    }

    /**
     * The space following {@code =} or {@code =>} is either the prefix of the body or, for a
     * braceless body, the prefix of its first statement. A method body without a
     * {@link MethodBodyEqualsPrefix} prints its prefix on both sides of {@code =}, so there the
     * space has to live in the body's prefix.
     */
    private static J.Block spaceAfterArrowOrEquals(J.Block body, boolean spaced, boolean prefixAlsoBeforeEquals) {
        if (!isBraced(body) && body.getMarkers().findFirst(OmitBraces.class).isPresent() && !body.getStatements().isEmpty()) {
            Statement first = body.getStatements().get(0);
            if (!isPlainSpace(body.getPrefix()) || !isPlainSpace(first.getPrefix())) {
                return body;
            }
            if (body.getPrefix().isEmpty() && !prefixAlsoBeforeEquals) {
                return body.withStatements(ListUtils.mapFirst(body.getStatements(), st -> spaceBefore(st, spaced)));
            }
            return body.withStatements(ListUtils.mapFirst(body.getStatements(), st -> st.getPrefix().isEmpty() ? st : st.withPrefix(Space.EMPTY)))
                    .withPrefix(space(body.getPrefix(), spaced));
        }
        return isBraced(body) ? spaceBefore(body, spaced) : body;
    }

    private static boolean isPlainSpace(Space space) {
        return space.getComments().isEmpty() && space.getWhitespace().trim().isEmpty() && space.getWhitespace().indexOf('\n') < 0;
    }

    @Override
    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, P p) {
        J.MethodInvocation m = super.visitMethodInvocation(method, p);
        Markers markers = m.getMarkers();
        if (markers.findFirst(InfixNotation.class).isPresent() || markers.findFirst(BlockArgument.class).isPresent() ||
            markers.findFirst(IndentedSyntax.class).isPresent() || markers.findFirst(ImplicitArguments.class).isPresent()) {
            return m;
        }
        JContainer<Expression> args = m.getPadding().getArguments();
        if (args.getMarkers().findFirst(OmitParentheses.class).isPresent()) {
            return m;
        }
        args = args.withBefore(space(args.getBefore(), style.getBeforeParentheses().getMethodCall()));
        args = commas(args);
        args = within(args, style.getWithin().getMethodCallParentheses());
        m = m.getPadding().withArguments(args);
        if (m.getPadding().getTypeParameters() != null) {
            m = m.getPadding().withTypeParameters(commas(m.getPadding().getTypeParameters()));
        }
        return m;
    }

    @Override
    public J.NewClass visitNewClass(J.NewClass newClass, P p) {
        J.NewClass n = super.visitNewClass(newClass, p);
        if (n.getPadding().getArguments() != null && !n.getPadding().getArguments().getMarkers().findFirst(OmitParentheses.class).isPresent()) {
            n = n.getPadding().withArguments(commas(n.getPadding().getArguments()));
        }
        if (n.getBody() != null && isBraced(n.getBody())) {
            n = n.withBody(spaceBefore(n.getBody(), style.getBeforeLeftBrace().getClassLeftBrace()));
        }
        return n;
    }

    @Override
    public J visitTypeParameters(J.TypeParameters typeParameters, P p) {
        J.TypeParameters t = (J.TypeParameters) super.visitTypeParameters(typeParameters, p);
        return t.getPadding().withTypeParameters(commas(t.getPadding().getTypeParameters()));
    }

    @Override
    public J.ParameterizedType visitParameterizedType(J.ParameterizedType type, P p) {
        J.ParameterizedType t = super.visitParameterizedType(type, p);
        if (t.getPadding().getTypeParameters() == null || t.getMarkers().findFirst(InfixTypeNotation.class).isPresent()) {
            return t;
        }
        return t.getPadding().withTypeParameters(commas(t.getPadding().getTypeParameters()));
    }

    @Override
    public J.Lambda visitLambda(J.Lambda lambda, P p) {
        J.Lambda l = super.visitLambda(lambda, p);
        Markers markers = l.getMarkers();
        if (markers.findFirst(UnderscorePlaceholderLambda.class).isPresent() ||
            markers.findFirst(PartialFunctionLiteral.class).isPresent() ||
            markers.findFirst(Curried.class).isPresent() ||
            getCursor().getParentTreeCursor().getValue() instanceof J.MethodDeclaration) {
            return l;
        }
        if (l.getParameters().isParenthesized()) {
            l = l.withParameters(l.getParameters().getPadding().withParameters(commas(l.getParameters().getPadding().getParameters())));
        }
        return l.withArrow(space(l.getArrow(), style.getAroundOperators().getLambdaArrow()));
    }

    @Override
    public J.If visitIf(J.If iff, P p) {
        J.If i = super.visitIf(iff, p);
        if (!i.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            i = i.withIfCondition(spaceBefore(i.getIfCondition(), style.getBeforeParentheses().getIfParentheses()));
        }
        if (isBraced(i.getThenPart())) {
            i = i.withThenPart(spaceBefore(i.getThenPart(), style.getBeforeLeftBrace().getIfLeftBrace()));
        }
        return i;
    }

    @Override
    public J.If.Else visitElse(J.If.Else else_, P p) {
        J.If.Else e = super.visitElse(else_, p);
        if (isBraced(e.getBody())) {
            e = e.withBody(spaceBefore(e.getBody(), style.getBeforeLeftBrace().getElseLeftBrace()));
        }
        return e;
    }

    @Override
    public J.WhileLoop visitWhileLoop(J.WhileLoop whileLoop, P p) {
        J.WhileLoop w = super.visitWhileLoop(whileLoop, p);
        if (!w.getMarkers().findFirst(IndentedSyntax.class).isPresent()) {
            w = w.withCondition(spaceBefore(w.getCondition(), style.getBeforeParentheses().getWhileParentheses()));
        }
        if (isBraced(w.getBody())) {
            w = w.withBody(spaceBefore(w.getBody(), style.getBeforeLeftBrace().getWhileLeftBrace()));
        }
        return w;
    }

    @Override
    public J.Switch visitSwitch(J.Switch switch_, P p) {
        J.Switch s = super.visitSwitch(switch_, p);
        if (!s.getMarkers().findFirst(DottedMatch.class).isPresent()) {
            J.ControlParentheses<Expression> selector = s.getSelector();
            s = s.withSelector(selector.getPadding().withTree(selector.getPadding().getTree()
                    .withAfter(space(selector.getPadding().getTree().getAfter(), true))));
        }
        if (isBraced(s.getCases())) {
            s = s.withCases(spaceBefore(s.getCases(), style.getBeforeLeftBrace().getSwitchLeftBrace()));
        }
        return s;
    }

    @Override
    public J.Case visitCase(J.Case case_, P p) {
        J.Case c = super.visitCase(case_, p);
        List<JRightPadded<J>> labels = c.getPadding().getCaseLabels().getPadding().getElements();
        if (labels.isEmpty()) {
            return c;
        }
        List<JRightPadded<J>> spaced = ListUtils.mapLast(labels, l -> l.withAfter(space(l.getAfter(), true)));
        c = c.getPadding().withCaseLabels(c.getPadding().getCaseLabels().getPadding().withElements(spaced));
        if (c.getGuard() != null) {
            c = c.withGuard(spaceBefore(c.getGuard(), true));
            c = c.getPadding().withStatements(c.getPadding().getStatements()
                    .withBefore(space(c.getPadding().getStatements().getBefore(), true)));
        }
        if (c.getBody() instanceof J.Block) {
            c = c.withBody(spaceAfterArrowOrEquals((J.Block) c.getBody(), true, false));
        }
        return c;
    }

    @Override
    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, P p) {
        J.ClassDeclaration c = super.visitClassDeclaration(classDecl, p);
        if (c.getBody() != null && isBraced(c.getBody())) {
            c = c.withBody(spaceBefore(c.getBody(), style.getBeforeLeftBrace().getClassLeftBrace()));
        }
        if (c.getPadding().getPrimaryConstructor() != null) {
            c = c.getPadding().withPrimaryConstructor(commas(c.getPadding().getPrimaryConstructor()));
        }
        if (c.getPadding().getTypeParameters() != null) {
            c = c.getPadding().withTypeParameters(commas(c.getPadding().getTypeParameters()));
        }
        return c;
    }

    @Override
    public S.TuplePattern visitTuplePattern(S.TuplePattern tuplePattern, P p) {
        S.TuplePattern t = super.visitTuplePattern(tuplePattern, p);
        return t.getPadding().withElements(commas(t.getPadding().getElements()));
    }

    @Override
    public J visitTupleType(S.TupleType tupleType, P p) {
        J j = super.visitTupleType(tupleType, p);
        if (!(j instanceof S.TupleType)) {
            return j;
        }
        S.TupleType t = (S.TupleType) j;
        return t.getPadding().withElements(commas(t.getPadding().getElements()));
    }

    private boolean aroundOperator(J.Binary.Type operator) {
        SpacesStyle.AroundOperators around = style.getAroundOperators();
        switch (operator) {
            case And:
            case Or:
                return around.getLogical();
            case Equal:
            case NotEqual:
                return around.getEquality();
            case LessThan:
            case LessThanOrEqual:
            case GreaterThan:
            case GreaterThanOrEqual:
                return around.getRelational();
            case BitAnd:
            case BitOr:
            case BitXor:
                return around.getBitwise();
            case Addition:
            case Subtraction:
                return around.getAdditive();
            case Multiplication:
            case Division:
            case Modulo:
                return around.getMultiplicative();
            case LeftShift:
            case RightShift:
            case UnsignedRightShift:
                return around.getShift();
            default:
                return true;
        }
    }

    private <T extends J> JContainer<T> commas(JContainer<T> container) {
        return container.getPadding().withElements(commas(container.getPadding().getElements()));
    }

    private <T extends J> List<JRightPadded<T>> commas(List<JRightPadded<T>> elements) {
        boolean beforeComma = style.getOther().getBeforeComma();
        boolean afterComma = style.getOther().getAfterComma();
        int lastIndex = elements.size() - 1;
        return ListUtils.map(elements, (i, e) -> {
            JRightPadded<T> r = e;
            if (i > 0 && !startsParameterClause(r.getElement())) {
                r = r.withElement(spaceBefore(r.getElement(), afterComma));
            }
            if (i < lastIndex) {
                r = r.withAfter(space(r.getAfter(), beforeComma));
            }
            return r;
        });
    }

    private <T extends J> JContainer<T> within(JContainer<T> container, boolean within) {
        List<JRightPadded<T>> elements = container.getPadding().getElements();
        if (elements.isEmpty() || elements.size() == 1 && elements.get(0).getElement() instanceof J.Empty) {
            return container;
        }
        int lastIndex = elements.size() - 1;
        UsingArguments using = container.getMarkers().findFirst(UsingArguments.class).orElse(null);
        if (using != null) {
            container = container.withMarkers(container.getMarkers().setByType(
                    using.withPrefix(space(using.getPrefix(), within)).withSuffix(space(using.getSuffix(), true))));
        }
        return container.getPadding().withElements(ListUtils.map(elements, (i, e) -> {
            JRightPadded<T> r = e;
            if (i == 0 && !startsParameterClause(r.getElement())) {
                r = r.withElement(spaceBefore(r.getElement(), within && using == null));
            }
            if (i == lastIndex && !r.getMarkers().findFirst(TrailingComma.class).isPresent()) {
                r = r.withAfter(space(r.getAfter(), within));
            }
            return r;
        }));
    }

    private static boolean startsParameterClause(J element) {
        return element.getMarkers().findFirst(ParameterClause.class).isPresent();
    }

    private static boolean isBraced(@Nullable Statement statement) {
        if (!(statement instanceof J.Block)) {
            return false;
        }
        Markers markers = statement.getMarkers();
        return !markers.findFirst(OmitBraces.class).isPresent() &&
               !markers.findFirst(IndentedSyntax.class).isPresent() &&
               !markers.findFirst(GivenWith.class).isPresent();
    }

    private static boolean endsWithLetterOrDigit(String name) {
        return !name.isEmpty() && Character.isLetterOrDigit(name.charAt(name.length() - 1));
    }

    /**
     * Keeps the space before an operand that starts with an operator character, which would
     * otherwise fuse with the preceding operator into a different one, like {@code *-} or {@code =-}.
     */
    private static <J2 extends J> J2 spaceBeforeOperand(J2 operand, boolean spaced) {
        return spaceBefore(operand, spaced || startsWithOperatorCharacter(operand));
    }

    private static boolean startsWithOperatorCharacter(J j) {
        if (j instanceof J.Unary) {
            switch (((J.Unary) j).getOperator()) {
                case Negative:
                case Positive:
                case Not:
                case Complement:
                    return true;
                default:
                    return false;
            }
        }
        if (j instanceof J.Literal) {
            String valueSource = ((J.Literal) j).getValueSource();
            return valueSource != null && (valueSource.startsWith("-") || valueSource.startsWith("+"));
        }
        return false;
    }

    private static <J2 extends J> J2 spaceBefore(J2 j, boolean spaced) {
        Space prefix = j.getPrefix();
        Space s = space(prefix, spaced);
        return s == prefix ? j : j.withPrefix(s);
    }

    private static Space space(Space space, boolean spaced) {
        String whitespace = space.getWhitespace();
        if (!space.getComments().isEmpty() || whitespace.indexOf('\n') >= 0 || !whitespace.trim().isEmpty()) {
            return space;
        }
        String target = spaced ? " " : "";
        return target.equals(space.getWhitespace()) ? space : space.withWhitespace(target);
    }
}
