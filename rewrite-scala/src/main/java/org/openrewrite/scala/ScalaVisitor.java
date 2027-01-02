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

import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.lang.Nullable;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JLeftPadded;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.marker.Marker;
import org.openrewrite.scala.marker.EndMarker;
import org.openrewrite.scala.tree.S;

/**
 * ScalaVisitor extends JavaVisitor to support visiting both Java (J) and Scala (S) AST elements.
 * This allows Scala code to be processed by Java-focused recipes while also supporting
 * Scala-specific transformations.
 */
public class ScalaVisitor<P> extends JavaVisitor<P> {

    @Override
    public boolean isAcceptable(SourceFile sourceFile, P p) {
        return sourceFile instanceof S.CompilationUnit;
    }

    @Override
    public String getLanguage() {
        return "scala";
    }

    public J visitCompilationUnit(S.CompilationUnit cu, P p) {
        S.CompilationUnit c = cu;
        c = c.withPrefix(visitSpace(c.getPrefix(), Space.Location.COMPILATION_UNIT_PREFIX, p));
        c = c.withMarkers(visitMarkers(c.getMarkers(), p));

        c = c.getPadding().withPackageDeclaration(
                visitRightPadded(c.getPadding().getPackageDeclaration(), JRightPadded.Location.PACKAGE, p));

        c = c.getPadding().withStatements(ListUtils.map(c.getPadding().getStatements(), rp -> {
            if (rp.getElement() instanceof J.Import) {
                return visitRightPadded(rp, JRightPadded.Location.IMPORT, p);
            }
            Statement s = toStatement(visit(rp.getElement(), p));
            return s == null ? null : rp.withElement(s);
        }));
        c = c.withEof(visitSpace(c.getEof(), Space.Location.COMPILATION_UNIT_EOF, p));

        return c;
    }

    @Override
    public <M extends Marker> M visitMarker(Marker marker, P p) {
        Marker m = super.visitMarker(marker, p);
        if (m instanceof EndMarker) {
            EndMarker end = (EndMarker) m;
            end = end.withBeforeEnd(visitSpace(end.getBeforeEnd(), Space.Location.LANGUAGE_EXTENSION, p));
            m = end.withBeforeName(visitSpace(end.getBeforeName(), Space.Location.LANGUAGE_EXTENSION, p));
        }
        //noinspection unchecked
        return (M) m;
    }

    @Override
    public J visitCompilationUnit(J.CompilationUnit cu, P p) {
        throw new UnsupportedOperationException("Scala has a different structure for its compilation unit. See S.CompilationUnit.");
    }

    @Override
    public <T> @Nullable JRightPadded<T> visitRightPadded(@Nullable JRightPadded<T> right, JRightPadded.Location loc, P p) {
        JRightPadded<T> r = super.visitRightPadded(right, loc, p);
        if (r != null && isStatementLocation(loc) &&
            r.getElement() instanceof Expression && !(r.getElement() instanceof Statement)) {
            //noinspection unchecked
            return r.withElement((T) new S.ExpressionStatement(Tree.randomId(), (Expression) r.getElement()));
        }
        return r;
    }

    private static boolean isStatementLocation(JRightPadded.Location loc) {
        switch (loc) {
            case BLOCK_STATEMENT:
            case IF_THEN:
            case IF_ELSE:
            case FOR_BODY:
            case WHILE_BODY:
                return true;
            default:
                return false;
        }
    }

    private static @Nullable Statement toStatement(@Nullable J j) {
        if (j instanceof Expression && !(j instanceof Statement)) {
            return new S.ExpressionStatement(Tree.randomId(), (Expression) j);
        }
        return (Statement) j;
    }

    // Additional visit methods for Scala-specific constructs will be added here
    // as we implement more S types (e.g., visitTrait, visitObject, visitMatch, etc.)

    public J visitTuplePattern(S.TuplePattern tuplePattern, P p) {
        S.TuplePattern t = tuplePattern;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        Expression temp = (Expression) visitExpression(t, p);
        if (!(temp instanceof S.TuplePattern)) {
            return temp;
        }
        t = (S.TuplePattern) temp;
        t = t.getPadding().withElements(visitContainer(t.getPadding().getElements(), JContainer.Location.LANGUAGE_EXTENSION, p));
        return t;
    }

    public J visitWildcard(S.Wildcard wildcard, P p) {
        S.Wildcard w = wildcard;
        w = w.withPrefix(visitSpace(w.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        w = w.withMarkers(visitMarkers(w.getMarkers(), p));
        Expression temp = (Expression) visitExpression(w, p);
        if (!(temp instanceof S.Wildcard)) {
            return temp;
        }
        w = (S.Wildcard) temp;
        return w;
    }

    public J visitStatementExpression(S.StatementExpression statementExpression, P p) {
        // Transparent — just visit the inner statement
        return statementExpression.acceptScala(this, p);
    }

    public J visitExpressionStatement(S.ExpressionStatement expressionStatement, P p) {
        // Transparent — just visit the inner expression
        return expressionStatement.acceptScala(this, p);
    }

    public J visitTypeAscription(S.TypeAscription typeAscription, P p) {
        S.TypeAscription t = typeAscription;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        Expression temp = (Expression) visitExpression(t, p);
        if (!(temp instanceof S.TypeAscription)) {
            return temp;
        }
        t = (S.TypeAscription) temp;
        t = t.withExpression(visitAndCast(t.getExpression(), p));
        t = t.withTypeTree(visitAndCast(t.getTypeTree(), p));
        return t;
    }

    public J visitTypeAlias(S.TypeAlias typeAlias, P p) {
        S.TypeAlias t = typeAlias;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        Statement temp = (Statement) visitStatement(t, p);
        if (!(temp instanceof S.TypeAlias)) {
            return temp;
        }
        t = (S.TypeAlias) temp;
        t = t.withLeadingAnnotations(ListUtils.map(t.getLeadingAnnotations(), a -> visitAndCast(a, p)));
        t = t.withModifiers(ListUtils.map(t.getModifiers(), m -> visitAndCast(m, p)));
        t = t.withName(visitAndCast(t.getName(), p));
        if (t.getPadding().getTypeParameters() != null) {
            t = t.getPadding().withTypeParameters(visitContainer(t.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, p));
        }
        if (t.getPadding().getLowerBound() != null) {
            t = t.getPadding().withLowerBound(visitLeftPadded(t.getPadding().getLowerBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        if (t.getPadding().getUpperBound() != null) {
            t = t.getPadding().withUpperBound(visitLeftPadded(t.getPadding().getUpperBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        if (t.getPadding().getInitializer() != null) {
            t = t.getPadding().withInitializer(visitLeftPadded(t.getPadding().getInitializer(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        return t.withType(visitType(t.getType(), p));
    }

    public J visitTypeLambda(S.TypeLambda typeLambda, P p) {
        S.TypeLambda t = typeLambda;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        Expression temp = (Expression) visitExpression(t, p);
        if (!(temp instanceof S.TypeLambda)) {
            return temp;
        }
        t = (S.TypeLambda) temp;
        t = t.getPadding().withTypeParameters(visitContainer(t.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, p));
        t = t.getPadding().withBody(visitLeftPadded(t.getPadding().getBody(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        return t.withType(visitType(t.getType(), p));
    }

    public J visitMatchType(S.MatchType matchType, P p) {
        S.MatchType m = matchType;
        m = m.withPrefix(visitSpace(m.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        m = m.withMarkers(visitMarkers(m.getMarkers(), p));
        Expression temp = (Expression) visitExpression(m, p);
        if (!(temp instanceof S.MatchType)) {
            return temp;
        }
        m = (S.MatchType) temp;
        m = m.getPadding().withSelector(visitRightPadded(m.getPadding().getSelector(), JRightPadded.Location.LANGUAGE_EXTENSION, p));
        m = m.withCases(visitAndCast(m.getCases(), p));
        return m.withType(visitType(m.getType(), p));
    }

    public J visitExport(S.Export export, P p) {
        S.Export e = export;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        e = e.withMarkers(visitMarkers(e.getMarkers(), p));
        Statement temp = (Statement) visitStatement(e, p);
        if (!(temp instanceof S.Export)) {
            return temp;
        }
        e = (S.Export) temp;
        e = e.withExportClause(visitAndCast(e.getExportClause(), p));
        if (e.getBeforeBrace() != null) {
            e = e.withBeforeBrace(visitSpace(e.getBeforeBrace(), Space.Location.LANGUAGE_EXTENSION, p));
        }
        if (e.getPadding().getSelectors() != null) {
            e = e.getPadding().withSelectors(visitContainer(e.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, p));
        }
        return e;
    }

    public J visitSImport(S.Import sImport, P p) {
        S.Import i = sImport;
        i = i.withPrefix(visitSpace(i.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        i = i.withMarkers(visitMarkers(i.getMarkers(), p));
        Statement temp = (Statement) visitStatement(i, p);
        if (!(temp instanceof S.Import)) {
            return temp;
        }
        i = (S.Import) temp;
        i = i.getPadding().withQualifier(visitRightPadded(i.getPadding().getQualifier(), JRightPadded.Location.LANGUAGE_EXTENSION, p));
        i = i.withBeforeBrace(visitSpace(i.getBeforeBrace(), Space.Location.LANGUAGE_EXTENSION, p));
        i = i.getPadding().withSelectors(visitContainer(i.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, p));
        return i;
    }

    public J visitImportSelector(S.ImportSelector selector, P p) {
        S.ImportSelector s = selector;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        s = s.withMarkers(visitMarkers(s.getMarkers(), p));
        if (s.getGivenType() != null) {
            s = s.withGivenType(visitAndCast(s.getGivenType(), p));
        }
        if (s.getName() != null) {
            s = s.withName(visitAndCast(s.getName(), p));
        }
        if (s.getPadding().getAlias() != null) {
            s = s.getPadding().withAlias(visitLeftPadded(s.getPadding().getAlias(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        return s;
    }

    @SuppressWarnings("deprecation")
    public J visitPatternDefinition(S.PatternDefinition patDef, P p) {
        S.PatternDefinition pd = patDef;
        pd = pd.withPrefix(visitSpace(pd.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        pd = pd.withMarkers(visitMarkers(pd.getMarkers(), p));
        Statement temp = (Statement) visitStatement(pd, p);
        if (!(temp instanceof S.PatternDefinition)) {
            return temp;
        }
        pd = (S.PatternDefinition) temp;
        if (pd.getText() != null) {
            return pd;
        }
        pd = pd.withLeadingAnnotations(ListUtils.map(pd.getLeadingAnnotations(), a -> visitAndCast(a, p)));
        pd = pd.withModifiers(ListUtils.map(pd.getModifiers(), m -> visitAndCast(m, p)));
        pd = pd.getPadding().withPatterns(visitContainer(pd.getPadding().getPatterns(), JContainer.Location.LANGUAGE_EXTENSION, p));
        if (pd.getPadding().getTypeExpression() != null) {
            pd = pd.getPadding().withTypeExpression(visitLeftPadded(pd.getPadding().getTypeExpression(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        if (pd.getPadding().getInitializer() != null) {
            pd = pd.getPadding().withInitializer(visitLeftPadded(pd.getPadding().getInitializer(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        return pd;
    }

    public J visitSelfType(S.SelfType selfType, P p) {
        S.SelfType s = selfType;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        s = s.withMarkers(visitMarkers(s.getMarkers(), p));
        Statement temp = (Statement) visitStatement(s, p);
        if (!(temp instanceof S.SelfType)) {
            return temp;
        }
        s = (S.SelfType) temp;
        return s.getPadding().withDeclaration(visitRightPadded(s.getPadding().getDeclaration(), JRightPadded.Location.LANGUAGE_EXTENSION, p));
    }

    public J visitAnonymousGiven(S.AnonymousGiven anonymousGiven, P p) {
        S.AnonymousGiven g = anonymousGiven;
        g = g.withPrefix(visitSpace(g.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        g = g.withMarkers(visitMarkers(g.getMarkers(), p));
        Statement temp = (Statement) visitStatement(g, p);
        if (!(temp instanceof S.AnonymousGiven)) {
            return temp;
        }
        g = (S.AnonymousGiven) temp;
        g = g.withLeadingAnnotations(ListUtils.map(g.getLeadingAnnotations(), a -> visitAndCast(a, p)));
        g = g.withModifiers(ListUtils.map(g.getModifiers(), m -> visitAndCast(m, p)));
        g = g.withType(visitAndCast(g.getType(), p));
        if (g.getInitializer() != null) {
            g = g.withInitializer(visitLeftPadded(g.getInitializer(), JLeftPadded.Location.VARIABLE_INITIALIZER, p));
        }
        return g;
    }

    public J visitFunctionCall(S.FunctionCall functionCall, P p) {
        S.FunctionCall f = functionCall;
        f = f.withPrefix(visitSpace(f.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        f = f.withMarkers(visitMarkers(f.getMarkers(), p));
        Statement tempStatement = (Statement) visitStatement(f, p);
        if (!(tempStatement instanceof S.FunctionCall)) {
            return tempStatement;
        }
        f = (S.FunctionCall) tempStatement;
        Expression tempExpression = (Expression) visitExpression(f, p);
        if (!(tempExpression instanceof S.FunctionCall)) {
            return tempExpression;
        }
        f = (S.FunctionCall) tempExpression;
        f = f.getPadding().withFunction(visitRightPadded(f.getPadding().getFunction(), JRightPadded.Location.LANGUAGE_EXTENSION, p));
        f = f.getPadding().withArguments(visitContainer(f.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, p));
        return f;
    }

    public J visitConstructorInvocation(S.ConstructorInvocation constructorInvocation, P p) {
        S.ConstructorInvocation c = constructorInvocation;
        c = c.withPrefix(visitSpace(c.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        c = c.withMarkers(visitMarkers(c.getMarkers(), p));
        c = c.withTypeTree(visitAndCast(c.getTypeTree(), p));
        c = c.getPadding().withArguments(visitContainer(c.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, p));
        return c;
    }

    public J visitSingletonType(S.SingletonType singletonType, P p) {
        S.SingletonType s = singletonType;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        s = s.withMarkers(visitMarkers(s.getMarkers(), p));
        Expression temp = (Expression) visitExpression(s, p);
        if (!(temp instanceof S.SingletonType)) {
            return temp;
        }
        s = (S.SingletonType) temp;
        s = s.withQualifier(visitAndCast(s.getQualifier(), p));
        s = s.withBeforeType(visitSpace(s.getBeforeType(), Space.Location.LANGUAGE_EXTENSION, p));
        return s;
    }

    public J visitRepeatedType(S.RepeatedType repeatedType, P p) {
        S.RepeatedType r = repeatedType;
        r = r.withPrefix(visitSpace(r.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        r = r.withMarkers(visitMarkers(r.getMarkers(), p));
        Expression temp = (Expression) visitExpression(r, p);
        if (!(temp instanceof S.RepeatedType)) {
            return temp;
        }
        r = (S.RepeatedType) temp;
        r = r.withElementType(visitAndCast(r.getElementType(), p));
        r = r.withBeforeStar(visitSpace(r.getBeforeStar(), Space.Location.LANGUAGE_EXTENSION, p));
        return r;
    }

    public J visitSplatExpression(S.SplatExpression splatExpression, P p) {
        S.SplatExpression s = splatExpression;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        s = s.withMarkers(visitMarkers(s.getMarkers(), p));
        Expression temp = (Expression) visitExpression(s, p);
        if (!(temp instanceof S.SplatExpression)) {
            return temp;
        }
        s = (S.SplatExpression) temp;
        s = s.withExpression(visitAndCast(s.getExpression(), p));
        if (s.getBeforeColon() != null) {
            s = s.withBeforeColon(visitSpace(s.getBeforeColon(), Space.Location.LANGUAGE_EXTENSION, p));
        }
        if (s.getAfterColon() != null) {
            s = s.withAfterColon(visitSpace(s.getAfterColon(), Space.Location.LANGUAGE_EXTENSION, p));
        }
        s = s.withBeforeStar(visitSpace(s.getBeforeStar(), Space.Location.LANGUAGE_EXTENSION, p));
        return s;
    }

    public J visitXmlLiteral(S.XmlLiteral xmlLiteral, P p) {
        S.XmlLiteral x = xmlLiteral;
        x = x.withPrefix(visitSpace(x.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        x = x.withMarkers(visitMarkers(x.getMarkers(), p));
        Statement tempStatement = (Statement) visitStatement(x, p);
        if (!(tempStatement instanceof S.XmlLiteral)) {
            return tempStatement;
        }
        x = (S.XmlLiteral) tempStatement;
        Expression tempExpression = (Expression) visitExpression(x, p);
        if (!(tempExpression instanceof S.XmlLiteral)) {
            return tempExpression;
        }
        x = (S.XmlLiteral) tempExpression;
        return x;
    }

    public J visitAlternative(S.Alternative alternative, P p) {
        S.Alternative a = alternative;
        a = a.withPrefix(visitSpace(a.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        a = a.withMarkers(visitMarkers(a.getMarkers(), p));
        Expression temp = (Expression) visitExpression(a, p);
        if (!(temp instanceof S.Alternative)) {
            return temp;
        }
        a = (S.Alternative) temp;
        a = a.getPadding().withPatterns(visitContainer(a.getPadding().getPatterns(), JContainer.Location.LANGUAGE_EXTENSION, p));
        return a;
    }

    public J visitInterpolatedString(S.InterpolatedString interpolatedString, P p) {
        S.InterpolatedString i = interpolatedString;
        i = i.withPrefix(visitSpace(i.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        i = i.withMarkers(visitMarkers(i.getMarkers(), p));
        Expression temp = (Expression) visitExpression(i, p);
        if (!(temp instanceof S.InterpolatedString)) {
            return temp;
        }
        i = (S.InterpolatedString) temp;
        i = i.withInterpolator(visitAndCast(i.getInterpolator(), p));
        i = i.withParts(ListUtils.map(i.getParts(), e -> visitAndCast(e, p)));
        return i;
    }

    public J visitInterpolation(S.Interpolation interpolation, P p) {
        S.Interpolation i = interpolation;
        i = i.withPrefix(visitSpace(i.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        i = i.withMarkers(visitMarkers(i.getMarkers(), p));
        Expression temp = (Expression) visitExpression(i, p);
        if (!(temp instanceof S.Interpolation)) {
            return temp;
        }
        i = (S.Interpolation) temp;
        i = i.withExpression(visitAndCast(i.getExpression(), p));
        i = i.withAfterExpression(visitSpace(i.getAfterExpression(), Space.Location.LANGUAGE_EXTENSION, p));
        return i;
    }

    public J visitBinding(S.Binding binding, P p) {
        S.Binding b = binding;
        b = b.withPrefix(visitSpace(b.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        b = b.withMarkers(visitMarkers(b.getMarkers(), p));
        Expression temp = (Expression) visitExpression(b, p);
        if (!(temp instanceof S.Binding)) {
            return temp;
        }
        b = (S.Binding) temp;
        b = b.withName(visitAndCast(b.getName(), p));
        b = b.withBeforeAt(visitSpace(b.getBeforeAt(), Space.Location.LANGUAGE_EXTENSION, p));
        b = b.withPattern(visitAndCast(b.getPattern(), p));
        return b;
    }

    public J visitQualifiedSuper(S.QualifiedSuper qualifiedSuper, P p) {
        S.QualifiedSuper q = qualifiedSuper;
        q = q.withPrefix(visitSpace(q.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        q = q.withMarkers(visitMarkers(q.getMarkers(), p));
        Expression temp = (Expression) visitExpression(q, p);
        if (!(temp instanceof S.QualifiedSuper)) {
            return temp;
        }
        q = (S.QualifiedSuper) temp;
        if (q.getQualifier() != null) {
            q = q.withQualifier(visitAndCast(q.getQualifier(), p));
        }
        if (q.getMixName() != null) {
            q = q.withMixName(visitAndCast(q.getMixName(), p));
        }
        return q;
    }

    public J visitAnnotatedExpression(S.AnnotatedExpression annotatedExpression, P p) {
        S.AnnotatedExpression a = annotatedExpression;
        a = a.withPrefix(visitSpace(a.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        a = a.withMarkers(visitMarkers(a.getMarkers(), p));
        Expression temp = (Expression) visitExpression(a, p);
        if (!(temp instanceof S.AnnotatedExpression)) {
            return temp;
        }
        a = (S.AnnotatedExpression) temp;
        a = a.withExpression(visitAndCast(a.getExpression(), p));
        a = a.withBeforeColon(visitSpace(a.getBeforeColon(), Space.Location.LANGUAGE_EXTENSION, p));
        a = a.withAnnotation(visitAndCast(a.getAnnotation(), p));
        return a;
    }

    public J visitFunctionType(S.FunctionType functionType, P p) {
        S.FunctionType f = functionType;
        f = f.withPrefix(visitSpace(f.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        f = f.withMarkers(visitMarkers(f.getMarkers(), p));
        Expression temp = (Expression) visitExpression(f, p);
        if (!(temp instanceof S.FunctionType)) {
            return temp;
        }
        f = (S.FunctionType) temp;
        f = f.getPadding().withParameters(visitContainer(f.getPadding().getParameters(), JContainer.Location.LANGUAGE_EXTENSION, p));
        f = f.getPadding().withReturnType(visitLeftPadded(f.getPadding().getReturnType(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        return f;
    }

    public J visitTupleType(S.TupleType tupleType, P p) {
        S.TupleType t = tupleType;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        Expression temp = (Expression) visitExpression(t, p);
        if (!(temp instanceof S.TupleType)) {
            return temp;
        }
        t = (S.TupleType) temp;
        t = t.getPadding().withElements(visitContainer(t.getPadding().getElements(), JContainer.Location.LANGUAGE_EXTENSION, p));
        return t;
    }

    public J visitUnionType(S.UnionType unionType, P p) {
        S.UnionType u = unionType;
        u = u.withPrefix(visitSpace(u.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        u = u.withMarkers(visitMarkers(u.getMarkers(), p));
        Expression temp = (Expression) visitExpression(u, p);
        if (!(temp instanceof S.UnionType)) {
            return temp;
        }
        u = (S.UnionType) temp;
        u = u.getPadding().withTypes(visitContainer(u.getPadding().getTypes(), JContainer.Location.LANGUAGE_EXTENSION, p));
        return u;
    }

    public J visitDoubleBoundedWildcard(S.DoubleBoundedWildcard wildcard, P p) {
        S.DoubleBoundedWildcard w = wildcard;
        w = w.withPrefix(visitSpace(w.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        w = w.withMarkers(visitMarkers(w.getMarkers(), p));
        Expression temp = (Expression) visitExpression(w, p);
        if (!(temp instanceof S.DoubleBoundedWildcard)) {
            return temp;
        }
        w = (S.DoubleBoundedWildcard) temp;
        w = w.getPadding().withLowerBound(visitLeftPadded(w.getPadding().getLowerBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        w = w.getPadding().withUpperBound(visitLeftPadded(w.getPadding().getUpperBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        return w;
    }

    public J visitRefinedType(S.RefinedType refinedType, P p) {
        S.RefinedType r = refinedType;
        r = r.withPrefix(visitSpace(r.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        r = r.withMarkers(visitMarkers(r.getMarkers(), p));
        Expression temp = (Expression) visitExpression(r, p);
        if (!(temp instanceof S.RefinedType)) {
            return temp;
        }
        r = (S.RefinedType) temp;
        if (r.getParent() != null) {
            r = r.withParent(visitAndCast(r.getParent(), p));
        }
        r = r.withRefinements(visitAndCast(r.getRefinements(), p));
        return r;
    }

    public J visitExistentialType(S.ExistentialType existentialType, P p) {
        S.ExistentialType e = existentialType;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        e = e.withMarkers(visitMarkers(e.getMarkers(), p));
        Expression temp = (Expression) visitExpression(e, p);
        if (!(temp instanceof S.ExistentialType)) {
            return temp;
        }
        e = (S.ExistentialType) temp;
        e = e.withUnderlying(visitAndCast(e.getUnderlying(), p));
        e = e.getPadding().withClause(visitLeftPadded(e.getPadding().getClause(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        return e;
    }

    public J visitMacro(S.Macro macro, P p) {
        S.Macro m = macro;
        m = m.withPrefix(visitSpace(m.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        m = m.withMarkers(visitMarkers(m.getMarkers(), p));
        Expression temp = (Expression) visitExpression(m, p);
        if (!(temp instanceof S.Macro)) {
            return temp;
        }
        m = (S.Macro) temp;
        m = m.withExpression(visitAndCast(m.getExpression(), p));
        return m;
    }

    public J visitQuote(S.Quote quote, P p) {
        S.Quote q = quote;
        q = q.withPrefix(visitSpace(q.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        q = q.withMarkers(visitMarkers(q.getMarkers(), p));
        Expression temp = (Expression) visitExpression(q, p);
        if (!(temp instanceof S.Quote)) {
            return temp;
        }
        q = (S.Quote) temp;
        q = q.withBody(visitAndCast(q.getBody(), p));
        return q;
    }

    public J visitQuoteType(S.Quote.Type type, P p) {
        S.Quote.Type t = type;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        t = t.getPadding().withDefinitions(ListUtils.map(t.getPadding().getDefinitions(),
                d -> visitRightPadded(d, JRightPadded.Location.LANGUAGE_EXTENSION, p)));
        t = t.getPadding().withTypeExpression(visitRightPadded(t.getPadding().getTypeExpression(), JRightPadded.Location.LANGUAGE_EXTENSION, p));
        return t;
    }

    public J visitSplice(S.Splice splice, P p) {
        S.Splice s = splice;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        s = s.withMarkers(visitMarkers(s.getMarkers(), p));
        Expression temp = (Expression) visitExpression(s, p);
        if (!(temp instanceof S.Splice)) {
            return temp;
        }
        s = (S.Splice) temp;
        s = s.withBody(visitAndCast(s.getBody(), p));
        return s;
    }

    public J visitExtensionMethods(S.ExtensionMethods ext, P p) {
        S.ExtensionMethods e = ext;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        e = e.withMarkers(visitMarkers(e.getMarkers(), p));
        Statement temp = (Statement) visitStatement(e, p);
        if (!(temp instanceof S.ExtensionMethods)) {
            return temp;
        }
        e = (S.ExtensionMethods) temp;
        e = e.withTypeParameters(visitAndCast(e.getTypeParameters(), p));
        e = e.getPadding().withParameters(visitContainer(e.getPadding().getParameters(), JContainer.Location.LANGUAGE_EXTENSION, p));
        e = e.withBody(visitAndCast(e.getBody(), p));
        return e;
    }

    public J visitScalaPackageDeclaration(S.PackageDeclaration pkg, P p) {
        S.PackageDeclaration pd = pkg;
        pd = pd.withPrefix(visitSpace(pd.getPrefix(), Space.Location.PACKAGE_PREFIX, p));
        pd = pd.withMarkers(visitMarkers(pd.getMarkers(), p));
        Statement temp = (Statement) visitStatement(pd, p);
        if (!(temp instanceof S.PackageDeclaration)) {
            return temp;
        }
        pd = (S.PackageDeclaration) temp;
        pd = pd.withName(visitAndCast(pd.getName(), p));
        pd = pd.withBody(visitAndCast(pd.getBody(), p));
        return pd;
    }

    public J visitFor(S.For forLoop, P p) {
        S.For f = forLoop;
        f = f.withPrefix(visitSpace(f.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        f = f.withMarkers(visitMarkers(f.getMarkers(), p));
        Statement tempStatement = (Statement) visitStatement(f, p);
        if (!(tempStatement instanceof S.For)) {
            return tempStatement;
        }
        f = (S.For) tempStatement;
        Expression tempExpression = (Expression) visitExpression(f, p);
        if (!(tempExpression instanceof S.For)) {
            return tempExpression;
        }
        f = (S.For) tempExpression;
        f = f.getPadding().withEnumerators(visitContainer(f.getPadding().getEnumerators(), JContainer.Location.LANGUAGE_EXTENSION, p));
        f = f.withBeforeBody(visitSpace(f.getBeforeBody(), Space.Location.LANGUAGE_EXTENSION, p));
        f = f.withBody(visitAndCast(f.getBody(), p));
        return f;
    }

    public J visitSTry(S.Try tryable, P p) {
        S.Try t = tryable;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.TRY_PREFIX, p));
        t = t.withMarkers(visitMarkers(t.getMarkers(), p));
        Statement tempStatement = (Statement) visitStatement(t, p);
        if (!(tempStatement instanceof S.Try)) {
            return tempStatement;
        }
        t = (S.Try) tempStatement;
        Expression tempExpression = (Expression) visitExpression(t, p);
        if (!(tempExpression instanceof S.Try)) {
            return tempExpression;
        }
        t = (S.Try) tempExpression;
        t = t.withBody(visitAndCast(t.getBody(), p));
        if (t.getPadding().getCatches() != null) {
            t = t.getPadding().withCatches(visitLeftPadded(t.getPadding().getCatches(), JLeftPadded.Location.LANGUAGE_EXTENSION, p));
        }
        if (t.getPadding().getFinalizer() != null) {
            t = t.getPadding().withFinalizer(visitLeftPadded(t.getPadding().getFinalizer(), JLeftPadded.Location.TRY_FINALLY, p));
        }
        return t;
    }

    public J visitForEnumerator(S.For.Enumerator enumerator, P p) {
        S.For.Enumerator e = enumerator;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, p));
        e = e.withMarkers(visitMarkers(e.getMarkers(), p));
        if (e.getLhs() != null) {
            e = e.withLhs(visitAndCast(e.getLhs(), p));
        }
        e = e.withBeforeOp(visitSpace(e.getBeforeOp(), Space.Location.LANGUAGE_EXTENSION, p));
        e = e.withRhs(visitAndCast(e.getRhs(), p));
        return e;
    }
}
