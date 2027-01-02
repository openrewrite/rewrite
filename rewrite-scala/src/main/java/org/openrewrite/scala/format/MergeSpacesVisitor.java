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
import org.openrewrite.Cursor;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.*;
import org.openrewrite.scala.tree.S;
import org.openrewrite.style.NamedStyles;

import java.util.List;

/**
 * Merges the spaces from a formatted Scala tree into its original counterpart.
 * <p>
 * Scala-specific nodes are dispatched here directly rather than adapted to a
 * {@link org.openrewrite.scala.ScalaVisitor}, whose default implementations would pass the whole
 * formatted node down as the context of each padded child.
 */
public class MergeSpacesVisitor extends org.openrewrite.java.format.MergeSpacesVisitor {

    public MergeSpacesVisitor(List<NamedStyles> styles) {
        super(styles);
    }

    @Override
    public @Nullable J visit(@Nullable Tree tree, Object o) {
        if (!(tree instanceof S) && !(tree instanceof S.For.Enumerator)) {
            if (o instanceof S.ExpressionStatement) {
                o = ((S.ExpressionStatement) o).getExpression();
            } else if (o instanceof S.StatementExpression) {
                o = ((S.StatementExpression) o).getStatement();
            }
            return super.visit(tree, o);
        }
        setCursor(new Cursor(getCursor(), tree));
        J merged = mergeScala((J) tree, o);
        setCursor(getCursor().getParent());
        return merged;
    }

    private J mergeScala(J tree, Object ctx) {
        if (tree instanceof S.ExpressionStatement) {
            S.ExpressionStatement expressionStatement = (S.ExpressionStatement) tree;
            Object newExpression = ctx instanceof S.ExpressionStatement ? ((S.ExpressionStatement) ctx).getExpression() : ctx;
            return expressionStatement.withExpression(visitAndCast(expressionStatement.getExpression(), newExpression));
        } else if (tree instanceof S.StatementExpression) {
            S.StatementExpression statementExpression = (S.StatementExpression) tree;
            Object newStatement = ctx instanceof S.StatementExpression ? ((S.StatementExpression) ctx).getStatement() : ctx;
            return statementExpression.withStatement(visitAndCast(statementExpression.getStatement(), newStatement));
        } else if (tree instanceof S.CompilationUnit) {
            return mergeCompilationUnit((S.CompilationUnit) tree, ctx);
        } else if (tree instanceof S.PackageDeclaration) {
            return mergeScalaPackageDeclaration((S.PackageDeclaration) tree, ctx);
        } else if (tree instanceof S.TuplePattern) {
            return mergeTuplePattern((S.TuplePattern) tree, ctx);
        } else if (tree instanceof S.Wildcard) {
            return mergeWildcard((S.Wildcard) tree, ctx);
        } else if (tree instanceof S.TypeAscription) {
            return mergeTypeAscription((S.TypeAscription) tree, ctx);
        } else if (tree instanceof S.TypeAlias) {
            return mergeTypeAlias((S.TypeAlias) tree, ctx);
        } else if (tree instanceof S.TypeLambda) {
            return mergeTypeLambda((S.TypeLambda) tree, ctx);
        } else if (tree instanceof S.MatchType) {
            return mergeMatchType((S.MatchType) tree, ctx);
        } else if (tree instanceof S.Export) {
            return mergeExport((S.Export) tree, ctx);
        } else if (tree instanceof S.Import) {
            return mergeSImport((S.Import) tree, ctx);
        } else if (tree instanceof S.ImportSelector) {
            return mergeImportSelector((S.ImportSelector) tree, ctx);
        } else if (tree instanceof S.PatternDefinition) {
            return mergePatternDefinition((S.PatternDefinition) tree, ctx);
        } else if (tree instanceof S.SelfType) {
            return mergeSelfType((S.SelfType) tree, ctx);
        } else if (tree instanceof S.AnonymousGiven) {
            return mergeAnonymousGiven((S.AnonymousGiven) tree, ctx);
        } else if (tree instanceof S.FunctionCall) {
            return mergeFunctionCall((S.FunctionCall) tree, ctx);
        } else if (tree instanceof S.ConstructorInvocation) {
            return mergeConstructorInvocation((S.ConstructorInvocation) tree, ctx);
        } else if (tree instanceof S.SingletonType) {
            return mergeSingletonType((S.SingletonType) tree, ctx);
        } else if (tree instanceof S.RepeatedType) {
            return mergeRepeatedType((S.RepeatedType) tree, ctx);
        } else if (tree instanceof S.SplatExpression) {
            return mergeSplatExpression((S.SplatExpression) tree, ctx);
        } else if (tree instanceof S.XmlLiteral) {
            return mergeXmlLiteral((S.XmlLiteral) tree, ctx);
        } else if (tree instanceof S.Alternative) {
            return mergeAlternative((S.Alternative) tree, ctx);
        } else if (tree instanceof S.InterpolatedString) {
            return mergeInterpolatedString((S.InterpolatedString) tree, ctx);
        } else if (tree instanceof S.Interpolation) {
            return mergeInterpolation((S.Interpolation) tree, ctx);
        } else if (tree instanceof S.Binding) {
            return mergeBinding((S.Binding) tree, ctx);
        } else if (tree instanceof S.QualifiedSuper) {
            return mergeQualifiedSuper((S.QualifiedSuper) tree, ctx);
        } else if (tree instanceof S.AnnotatedExpression) {
            return mergeAnnotatedExpression((S.AnnotatedExpression) tree, ctx);
        } else if (tree instanceof S.FunctionType) {
            return mergeFunctionType((S.FunctionType) tree, ctx);
        } else if (tree instanceof S.TupleType) {
            return mergeTupleType((S.TupleType) tree, ctx);
        } else if (tree instanceof S.UnionType) {
            return mergeUnionType((S.UnionType) tree, ctx);
        } else if (tree instanceof S.DoubleBoundedWildcard) {
            return mergeDoubleBoundedWildcard((S.DoubleBoundedWildcard) tree, ctx);
        } else if (tree instanceof S.RefinedType) {
            return mergeRefinedType((S.RefinedType) tree, ctx);
        } else if (tree instanceof S.ExistentialType) {
            return mergeExistentialType((S.ExistentialType) tree, ctx);
        } else if (tree instanceof S.Macro) {
            return mergeMacro((S.Macro) tree, ctx);
        } else if (tree instanceof S.Quote) {
            return mergeQuote((S.Quote) tree, ctx);
        } else if (tree instanceof S.Quote.Type) {
            return mergeQuoteType((S.Quote.Type) tree, ctx);
        } else if (tree instanceof S.Splice) {
            return mergeSplice((S.Splice) tree, ctx);
        } else if (tree instanceof S.ExtensionMethods) {
            return mergeExtensionMethods((S.ExtensionMethods) tree, ctx);
        } else if (tree instanceof S.For) {
            return mergeFor((S.For) tree, ctx);
        } else if (tree instanceof S.For.Enumerator) {
            return mergeForEnumerator((S.For.Enumerator) tree, ctx);
        } else if (tree instanceof S.Try) {
            return mergeSTry((S.Try) tree, ctx);
        }
        throw new IllegalStateException("Unexpected Scala tree type: " + tree.getClass().getName());
    }

    private J mergeCompilationUnit(S.CompilationUnit cu, @Nullable Object ctx) {
        if (cu == ctx || !(ctx instanceof S.CompilationUnit)) {
            return cu;
        }
        S.CompilationUnit newCu = (S.CompilationUnit) ctx;
        S.CompilationUnit c = cu;
        c = c.withPrefix(visitSpace(c.getPrefix(), Space.Location.COMPILATION_UNIT_PREFIX, newCu.getPrefix()));
        c = c.withMarkers(visitMarkers(c.getMarkers(), newCu.getMarkers()));
        if (c.getPadding().getPackageDeclaration() != null && newCu.getPadding().getPackageDeclaration() != null) {
            c = c.getPadding().withPackageDeclaration(visitRightPadded(c.getPadding().getPackageDeclaration(), JRightPadded.Location.PACKAGE, newCu.getPadding().getPackageDeclaration()));
        }
        List<JRightPadded<Statement>> newStatements = newCu.getPadding().getStatements();
        if (c.getPadding().getStatements().size() == newStatements.size()) {
            c = c.getPadding().withStatements(ListUtils.map(c.getPadding().getStatements(), (index, rp) ->
                    visitRightPadded(rp, rp.getElement() instanceof J.Import ? JRightPadded.Location.IMPORT : JRightPadded.Location.BLOCK_STATEMENT, newStatements.get(index))));
        }
        return c.withEof(visitSpace(c.getEof(), Space.Location.COMPILATION_UNIT_EOF, newCu.getEof()));
    }

    private J mergeScalaPackageDeclaration(S.PackageDeclaration pkg, @Nullable Object ctx) {
        if (pkg == ctx || !(ctx instanceof S.PackageDeclaration)) {
            return pkg;
        }
        S.PackageDeclaration newPkg = (S.PackageDeclaration) ctx;
        S.PackageDeclaration pd = pkg;
        pd = pd.withPrefix(visitSpace(pd.getPrefix(), Space.Location.PACKAGE_PREFIX, newPkg.getPrefix()));
        pd = pd.withMarkers(visitMarkers(pd.getMarkers(), newPkg.getMarkers()));
        pd = pd.withName(visitAndCast(pd.getName(), newPkg.getName()));
        return pd.withBody(visitAndCast(pd.getBody(), newPkg.getBody()));
    }

    private J mergeTuplePattern(S.TuplePattern tuplePattern, @Nullable Object ctx) {
        if (tuplePattern == ctx || !(ctx instanceof S.TuplePattern)) {
            return tuplePattern;
        }
        S.TuplePattern newTuple = (S.TuplePattern) ctx;
        S.TuplePattern t = tuplePattern;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newTuple.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newTuple.getMarkers()));
        return t.getPadding().withElements(visitContainer(t.getPadding().getElements(), JContainer.Location.LANGUAGE_EXTENSION, newTuple.getPadding().getElements()));
    }

    private J mergeWildcard(S.Wildcard wildcard, @Nullable Object ctx) {
        if (wildcard == ctx || !(ctx instanceof S.Wildcard)) {
            return wildcard;
        }
        S.Wildcard newWildcard = (S.Wildcard) ctx;
        S.Wildcard w = wildcard;
        w = w.withPrefix(visitSpace(w.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newWildcard.getPrefix()));
        return w.withMarkers(visitMarkers(w.getMarkers(), newWildcard.getMarkers()));
    }

    private J mergeTypeAscription(S.TypeAscription typeAscription, @Nullable Object ctx) {
        if (typeAscription == ctx || !(ctx instanceof S.TypeAscription)) {
            return typeAscription;
        }
        S.TypeAscription newAscription = (S.TypeAscription) ctx;
        S.TypeAscription t = typeAscription;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newAscription.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newAscription.getMarkers()));
        t = t.withExpression(visitAndCast(t.getExpression(), newAscription.getExpression()));
        return t.withTypeTree(visitAndCast(t.getTypeTree(), newAscription.getTypeTree()));
    }

    private J mergeTypeAlias(S.TypeAlias typeAlias, @Nullable Object ctx) {
        if (typeAlias == ctx || !(ctx instanceof S.TypeAlias)) {
            return typeAlias;
        }
        S.TypeAlias newAlias = (S.TypeAlias) ctx;
        S.TypeAlias t = typeAlias;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newAlias.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newAlias.getMarkers()));
        t = t.withLeadingAnnotations(ListUtils.map(t.getLeadingAnnotations(), (index, a) -> visitAndCast(a, newAlias.getLeadingAnnotations().get(index))));
        t = t.withModifiers(ListUtils.map(t.getModifiers(), (index, m) -> visitAndCast(m, newAlias.getModifiers().get(index))));
        t = t.withName(visitAndCast(t.getName(), newAlias.getName()));
        if (t.getPadding().getTypeParameters() != null && newAlias.getPadding().getTypeParameters() != null) {
            t = t.getPadding().withTypeParameters(visitContainer(t.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, newAlias.getPadding().getTypeParameters()));
        }
        if (t.getPadding().getLowerBound() != null && newAlias.getPadding().getLowerBound() != null) {
            t = t.getPadding().withLowerBound(visitLeftPadded(t.getPadding().getLowerBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, newAlias.getPadding().getLowerBound()));
        }
        if (t.getPadding().getUpperBound() != null && newAlias.getPadding().getUpperBound() != null) {
            t = t.getPadding().withUpperBound(visitLeftPadded(t.getPadding().getUpperBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, newAlias.getPadding().getUpperBound()));
        }
        if (t.getPadding().getInitializer() != null && newAlias.getPadding().getInitializer() != null) {
            t = t.getPadding().withInitializer(visitLeftPadded(t.getPadding().getInitializer(), JLeftPadded.Location.LANGUAGE_EXTENSION, newAlias.getPadding().getInitializer()));
        }
        return t;
    }

    private J mergeTypeLambda(S.TypeLambda typeLambda, @Nullable Object ctx) {
        if (typeLambda == ctx || !(ctx instanceof S.TypeLambda)) {
            return typeLambda;
        }
        S.TypeLambda newLambda = (S.TypeLambda) ctx;
        S.TypeLambda t = typeLambda;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newLambda.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newLambda.getMarkers()));
        t = t.getPadding().withTypeParameters(visitContainer(t.getPadding().getTypeParameters(), JContainer.Location.TYPE_PARAMETERS, newLambda.getPadding().getTypeParameters()));
        return t.getPadding().withBody(visitLeftPadded(t.getPadding().getBody(), JLeftPadded.Location.LANGUAGE_EXTENSION, newLambda.getPadding().getBody()));
    }

    private J mergeMatchType(S.MatchType matchType, @Nullable Object ctx) {
        if (matchType == ctx || !(ctx instanceof S.MatchType)) {
            return matchType;
        }
        S.MatchType newMatchType = (S.MatchType) ctx;
        S.MatchType m = matchType;
        m = m.withPrefix(visitSpace(m.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newMatchType.getPrefix()));
        m = m.withMarkers(visitMarkers(m.getMarkers(), newMatchType.getMarkers()));
        m = m.getPadding().withSelector(visitRightPadded(m.getPadding().getSelector(), JRightPadded.Location.LANGUAGE_EXTENSION, newMatchType.getPadding().getSelector()));
        return m.withCases(visitAndCast(m.getCases(), newMatchType.getCases()));
    }

    private J mergeExport(S.Export export, @Nullable Object ctx) {
        if (export == ctx || !(ctx instanceof S.Export)) {
            return export;
        }
        S.Export newExport = (S.Export) ctx;
        S.Export e = export;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newExport.getPrefix()));
        e = e.withMarkers(visitMarkers(e.getMarkers(), newExport.getMarkers()));
        e = e.withExportClause(visitAndCast(e.getExportClause(), newExport.getExportClause()));
        if (e.getBeforeBrace() != null && newExport.getBeforeBrace() != null) {
            e = e.withBeforeBrace(visitSpace(e.getBeforeBrace(), Space.Location.LANGUAGE_EXTENSION, newExport.getBeforeBrace()));
        }
        if (e.getPadding().getSelectors() != null && newExport.getPadding().getSelectors() != null) {
            e = e.getPadding().withSelectors(visitContainer(e.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, newExport.getPadding().getSelectors()));
        }
        return e;
    }

    private J mergeSImport(S.Import sImport, @Nullable Object ctx) {
        if (sImport == ctx || !(ctx instanceof S.Import)) {
            return sImport;
        }
        S.Import newImport = (S.Import) ctx;
        S.Import i = sImport;
        i = i.withPrefix(visitSpace(i.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newImport.getPrefix()));
        i = i.withMarkers(visitMarkers(i.getMarkers(), newImport.getMarkers()));
        i = i.getPadding().withQualifier(visitRightPadded(i.getPadding().getQualifier(), JRightPadded.Location.LANGUAGE_EXTENSION, newImport.getPadding().getQualifier()));
        i = i.withBeforeBrace(visitSpace(i.getBeforeBrace(), Space.Location.LANGUAGE_EXTENSION, newImport.getBeforeBrace()));
        return i.getPadding().withSelectors(visitContainer(i.getPadding().getSelectors(), JContainer.Location.LANGUAGE_EXTENSION, newImport.getPadding().getSelectors()));
    }

    private J mergeImportSelector(S.ImportSelector selector, @Nullable Object ctx) {
        if (selector == ctx || !(ctx instanceof S.ImportSelector)) {
            return selector;
        }
        S.ImportSelector newSelector = (S.ImportSelector) ctx;
        S.ImportSelector s = selector;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newSelector.getPrefix()));
        s = s.withMarkers(visitMarkers(s.getMarkers(), newSelector.getMarkers()));
        if (s.getGivenType() != null) {
            s = s.withGivenType(visitAndCast(s.getGivenType(), newSelector.getGivenType()));
        }
        if (s.getName() != null) {
            s = s.withName(visitAndCast(s.getName(), newSelector.getName()));
        }
        if (s.getPadding().getAlias() != null && newSelector.getPadding().getAlias() != null) {
            s = s.getPadding().withAlias(visitLeftPadded(s.getPadding().getAlias(), JLeftPadded.Location.LANGUAGE_EXTENSION, newSelector.getPadding().getAlias()));
        }
        return s;
    }

    @SuppressWarnings("deprecation")
    private J mergePatternDefinition(S.PatternDefinition patDef, @Nullable Object ctx) {
        if (patDef == ctx || !(ctx instanceof S.PatternDefinition)) {
            return patDef;
        }
        S.PatternDefinition newPatDef = (S.PatternDefinition) ctx;
        S.PatternDefinition pd = patDef;
        pd = pd.withPrefix(visitSpace(pd.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newPatDef.getPrefix()));
        pd = pd.withMarkers(visitMarkers(pd.getMarkers(), newPatDef.getMarkers()));
        if (pd.getText() != null) {
            return pd;
        }
        pd = pd.withLeadingAnnotations(ListUtils.map(pd.getLeadingAnnotations(), (index, a) -> visitAndCast(a, newPatDef.getLeadingAnnotations().get(index))));
        pd = pd.withModifiers(ListUtils.map(pd.getModifiers(), (index, m) -> visitAndCast(m, newPatDef.getModifiers().get(index))));
        pd = pd.getPadding().withPatterns(visitContainer(pd.getPadding().getPatterns(), JContainer.Location.LANGUAGE_EXTENSION, newPatDef.getPadding().getPatterns()));
        if (pd.getPadding().getTypeExpression() != null && newPatDef.getPadding().getTypeExpression() != null) {
            pd = pd.getPadding().withTypeExpression(visitLeftPadded(pd.getPadding().getTypeExpression(), JLeftPadded.Location.LANGUAGE_EXTENSION, newPatDef.getPadding().getTypeExpression()));
        }
        if (pd.getPadding().getInitializer() != null && newPatDef.getPadding().getInitializer() != null) {
            pd = pd.getPadding().withInitializer(visitLeftPadded(pd.getPadding().getInitializer(), JLeftPadded.Location.LANGUAGE_EXTENSION, newPatDef.getPadding().getInitializer()));
        }
        return pd;
    }

    private J mergeSelfType(S.SelfType selfType, @Nullable Object ctx) {
        if (selfType == ctx || !(ctx instanceof S.SelfType)) {
            return selfType;
        }
        S.SelfType newSelfType = (S.SelfType) ctx;
        S.SelfType s = selfType;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newSelfType.getPrefix()));
        s = s.withMarkers(visitMarkers(s.getMarkers(), newSelfType.getMarkers()));
        return s.getPadding().withDeclaration(visitRightPadded(s.getPadding().getDeclaration(), JRightPadded.Location.LANGUAGE_EXTENSION, newSelfType.getPadding().getDeclaration()));
    }

    private J mergeAnonymousGiven(S.AnonymousGiven anonymousGiven, @Nullable Object ctx) {
        if (anonymousGiven == ctx || !(ctx instanceof S.AnonymousGiven)) {
            return anonymousGiven;
        }
        S.AnonymousGiven newGiven = (S.AnonymousGiven) ctx;
        S.AnonymousGiven g = anonymousGiven;
        g = g.withPrefix(visitSpace(g.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newGiven.getPrefix()));
        g = g.withMarkers(visitMarkers(g.getMarkers(), newGiven.getMarkers()));
        g = g.withLeadingAnnotations(ListUtils.map(g.getLeadingAnnotations(), (index, a) -> visitAndCast(a, newGiven.getLeadingAnnotations().get(index))));
        g = g.withModifiers(ListUtils.map(g.getModifiers(), (index, m) -> visitAndCast(m, newGiven.getModifiers().get(index))));
        g = g.withType(visitAndCast(g.getType(), newGiven.getType()));
        if (g.getInitializer() != null && newGiven.getInitializer() != null) {
            g = g.withInitializer(visitLeftPadded(g.getInitializer(), JLeftPadded.Location.VARIABLE_INITIALIZER, newGiven.getInitializer()));
        }
        return g;
    }

    private J mergeFunctionCall(S.FunctionCall functionCall, @Nullable Object ctx) {
        if (functionCall == ctx || !(ctx instanceof S.FunctionCall)) {
            return functionCall;
        }
        S.FunctionCall newCall = (S.FunctionCall) ctx;
        S.FunctionCall f = functionCall;
        f = f.withPrefix(visitSpace(f.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newCall.getPrefix()));
        f = f.withMarkers(visitMarkers(f.getMarkers(), newCall.getMarkers()));
        f = f.getPadding().withFunction(visitRightPadded(f.getPadding().getFunction(), JRightPadded.Location.LANGUAGE_EXTENSION, newCall.getPadding().getFunction()));
        return f.getPadding().withArguments(visitContainer(f.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, newCall.getPadding().getArguments()));
    }

    private J mergeConstructorInvocation(S.ConstructorInvocation constructorInvocation, @Nullable Object ctx) {
        if (constructorInvocation == ctx || !(ctx instanceof S.ConstructorInvocation)) {
            return constructorInvocation;
        }
        S.ConstructorInvocation newInvocation = (S.ConstructorInvocation) ctx;
        S.ConstructorInvocation c = constructorInvocation;
        c = c.withPrefix(visitSpace(c.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newInvocation.getPrefix()));
        c = c.withMarkers(visitMarkers(c.getMarkers(), newInvocation.getMarkers()));
        c = c.withTypeTree(visitAndCast(c.getTypeTree(), newInvocation.getTypeTree()));
        return c.getPadding().withArguments(visitContainer(c.getPadding().getArguments(), JContainer.Location.METHOD_INVOCATION_ARGUMENTS, newInvocation.getPadding().getArguments()));
    }

    private J mergeSingletonType(S.SingletonType singletonType, @Nullable Object ctx) {
        if (singletonType == ctx || !(ctx instanceof S.SingletonType)) {
            return singletonType;
        }
        S.SingletonType newSingleton = (S.SingletonType) ctx;
        S.SingletonType s = singletonType;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newSingleton.getPrefix()));
        s = s.withMarkers(visitMarkers(s.getMarkers(), newSingleton.getMarkers()));
        s = s.withQualifier(visitAndCast(s.getQualifier(), newSingleton.getQualifier()));
        return s.withBeforeType(visitSpace(s.getBeforeType(), Space.Location.LANGUAGE_EXTENSION, newSingleton.getBeforeType()));
    }

    private J mergeRepeatedType(S.RepeatedType repeatedType, @Nullable Object ctx) {
        if (repeatedType == ctx || !(ctx instanceof S.RepeatedType)) {
            return repeatedType;
        }
        S.RepeatedType newRepeated = (S.RepeatedType) ctx;
        S.RepeatedType r = repeatedType;
        r = r.withPrefix(visitSpace(r.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newRepeated.getPrefix()));
        r = r.withMarkers(visitMarkers(r.getMarkers(), newRepeated.getMarkers()));
        r = r.withElementType(visitAndCast(r.getElementType(), newRepeated.getElementType()));
        return r.withBeforeStar(visitSpace(r.getBeforeStar(), Space.Location.LANGUAGE_EXTENSION, newRepeated.getBeforeStar()));
    }

    private J mergeSplatExpression(S.SplatExpression splatExpression, @Nullable Object ctx) {
        if (splatExpression == ctx || !(ctx instanceof S.SplatExpression)) {
            return splatExpression;
        }
        S.SplatExpression newSplat = (S.SplatExpression) ctx;
        S.SplatExpression s = splatExpression;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newSplat.getPrefix()));
        s = s.withMarkers(visitMarkers(s.getMarkers(), newSplat.getMarkers()));
        s = s.withExpression(visitAndCast(s.getExpression(), newSplat.getExpression()));
        if (s.getBeforeColon() != null && newSplat.getBeforeColon() != null) {
            s = s.withBeforeColon(visitSpace(s.getBeforeColon(), Space.Location.LANGUAGE_EXTENSION, newSplat.getBeforeColon()));
        }
        if (s.getAfterColon() != null && newSplat.getAfterColon() != null) {
            s = s.withAfterColon(visitSpace(s.getAfterColon(), Space.Location.LANGUAGE_EXTENSION, newSplat.getAfterColon()));
        }
        return s.withBeforeStar(visitSpace(s.getBeforeStar(), Space.Location.LANGUAGE_EXTENSION, newSplat.getBeforeStar()));
    }

    private J mergeXmlLiteral(S.XmlLiteral xmlLiteral, @Nullable Object ctx) {
        if (xmlLiteral == ctx || !(ctx instanceof S.XmlLiteral)) {
            return xmlLiteral;
        }
        S.XmlLiteral newXml = (S.XmlLiteral) ctx;
        S.XmlLiteral x = xmlLiteral;
        x = x.withPrefix(visitSpace(x.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newXml.getPrefix()));
        return x.withMarkers(visitMarkers(x.getMarkers(), newXml.getMarkers()));
    }

    private J mergeAlternative(S.Alternative alternative, @Nullable Object ctx) {
        if (alternative == ctx || !(ctx instanceof S.Alternative)) {
            return alternative;
        }
        S.Alternative newAlternative = (S.Alternative) ctx;
        S.Alternative a = alternative;
        a = a.withPrefix(visitSpace(a.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newAlternative.getPrefix()));
        a = a.withMarkers(visitMarkers(a.getMarkers(), newAlternative.getMarkers()));
        return a.getPadding().withPatterns(visitContainer(a.getPadding().getPatterns(), JContainer.Location.LANGUAGE_EXTENSION, newAlternative.getPadding().getPatterns()));
    }

    private J mergeInterpolatedString(S.InterpolatedString interpolatedString, @Nullable Object ctx) {
        if (interpolatedString == ctx || !(ctx instanceof S.InterpolatedString)) {
            return interpolatedString;
        }
        S.InterpolatedString newString = (S.InterpolatedString) ctx;
        S.InterpolatedString i = interpolatedString;
        i = i.withPrefix(visitSpace(i.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newString.getPrefix()));
        i = i.withMarkers(visitMarkers(i.getMarkers(), newString.getMarkers()));
        i = i.withInterpolator(visitAndCast(i.getInterpolator(), newString.getInterpolator()));
        return i.withParts(ListUtils.map(i.getParts(), (index, part) -> visitAndCast(part, newString.getParts().get(index))));
    }

    private J mergeInterpolation(S.Interpolation interpolation, @Nullable Object ctx) {
        if (interpolation == ctx || !(ctx instanceof S.Interpolation)) {
            return interpolation;
        }
        S.Interpolation newInterpolation = (S.Interpolation) ctx;
        S.Interpolation i = interpolation;
        i = i.withPrefix(visitSpace(i.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newInterpolation.getPrefix()));
        i = i.withMarkers(visitMarkers(i.getMarkers(), newInterpolation.getMarkers()));
        i = i.withExpression(visitAndCast(i.getExpression(), newInterpolation.getExpression()));
        return i.withAfterExpression(visitSpace(i.getAfterExpression(), Space.Location.LANGUAGE_EXTENSION, newInterpolation.getAfterExpression()));
    }

    private J mergeBinding(S.Binding binding, @Nullable Object ctx) {
        if (binding == ctx || !(ctx instanceof S.Binding)) {
            return binding;
        }
        S.Binding newBinding = (S.Binding) ctx;
        S.Binding b = binding;
        b = b.withPrefix(visitSpace(b.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newBinding.getPrefix()));
        b = b.withMarkers(visitMarkers(b.getMarkers(), newBinding.getMarkers()));
        b = b.withName(visitAndCast(b.getName(), newBinding.getName()));
        b = b.withBeforeAt(visitSpace(b.getBeforeAt(), Space.Location.LANGUAGE_EXTENSION, newBinding.getBeforeAt()));
        return b.withPattern(visitAndCast(b.getPattern(), newBinding.getPattern()));
    }

    private J mergeQualifiedSuper(S.QualifiedSuper qualifiedSuper, @Nullable Object ctx) {
        if (qualifiedSuper == ctx || !(ctx instanceof S.QualifiedSuper)) {
            return qualifiedSuper;
        }
        S.QualifiedSuper newSuper = (S.QualifiedSuper) ctx;
        S.QualifiedSuper q = qualifiedSuper;
        q = q.withPrefix(visitSpace(q.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newSuper.getPrefix()));
        q = q.withMarkers(visitMarkers(q.getMarkers(), newSuper.getMarkers()));
        if (q.getQualifier() != null) {
            q = q.withQualifier(visitAndCast(q.getQualifier(), newSuper.getQualifier()));
        }
        if (q.getMixName() != null) {
            q = q.withMixName(visitAndCast(q.getMixName(), newSuper.getMixName()));
        }
        return q;
    }

    private J mergeAnnotatedExpression(S.AnnotatedExpression annotatedExpression, @Nullable Object ctx) {
        if (annotatedExpression == ctx || !(ctx instanceof S.AnnotatedExpression)) {
            return annotatedExpression;
        }
        S.AnnotatedExpression newAnnotated = (S.AnnotatedExpression) ctx;
        S.AnnotatedExpression a = annotatedExpression;
        a = a.withPrefix(visitSpace(a.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newAnnotated.getPrefix()));
        a = a.withMarkers(visitMarkers(a.getMarkers(), newAnnotated.getMarkers()));
        a = a.withExpression(visitAndCast(a.getExpression(), newAnnotated.getExpression()));
        a = a.withBeforeColon(visitSpace(a.getBeforeColon(), Space.Location.LANGUAGE_EXTENSION, newAnnotated.getBeforeColon()));
        return a.withAnnotation(visitAndCast(a.getAnnotation(), newAnnotated.getAnnotation()));
    }

    private J mergeFunctionType(S.FunctionType functionType, @Nullable Object ctx) {
        if (functionType == ctx || !(ctx instanceof S.FunctionType)) {
            return functionType;
        }
        S.FunctionType newFunctionType = (S.FunctionType) ctx;
        S.FunctionType f = functionType;
        f = f.withPrefix(visitSpace(f.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newFunctionType.getPrefix()));
        f = f.withMarkers(visitMarkers(f.getMarkers(), newFunctionType.getMarkers()));
        f = f.getPadding().withParameters(visitContainer(f.getPadding().getParameters(), JContainer.Location.LANGUAGE_EXTENSION, newFunctionType.getPadding().getParameters()));
        return f.getPadding().withReturnType(visitLeftPadded(f.getPadding().getReturnType(), JLeftPadded.Location.LANGUAGE_EXTENSION, newFunctionType.getPadding().getReturnType()));
    }

    private J mergeTupleType(S.TupleType tupleType, @Nullable Object ctx) {
        if (tupleType == ctx || !(ctx instanceof S.TupleType)) {
            return tupleType;
        }
        S.TupleType newTupleType = (S.TupleType) ctx;
        S.TupleType t = tupleType;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newTupleType.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newTupleType.getMarkers()));
        return t.getPadding().withElements(visitContainer(t.getPadding().getElements(), JContainer.Location.LANGUAGE_EXTENSION, newTupleType.getPadding().getElements()));
    }

    private J mergeUnionType(S.UnionType unionType, @Nullable Object ctx) {
        if (unionType == ctx || !(ctx instanceof S.UnionType)) {
            return unionType;
        }
        S.UnionType newUnionType = (S.UnionType) ctx;
        S.UnionType u = unionType;
        u = u.withPrefix(visitSpace(u.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newUnionType.getPrefix()));
        u = u.withMarkers(visitMarkers(u.getMarkers(), newUnionType.getMarkers()));
        return u.getPadding().withTypes(visitContainer(u.getPadding().getTypes(), JContainer.Location.LANGUAGE_EXTENSION, newUnionType.getPadding().getTypes()));
    }

    private J mergeDoubleBoundedWildcard(S.DoubleBoundedWildcard wildcard, @Nullable Object ctx) {
        if (wildcard == ctx || !(ctx instanceof S.DoubleBoundedWildcard)) {
            return wildcard;
        }
        S.DoubleBoundedWildcard newWildcard = (S.DoubleBoundedWildcard) ctx;
        S.DoubleBoundedWildcard w = wildcard;
        w = w.withPrefix(visitSpace(w.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newWildcard.getPrefix()));
        w = w.withMarkers(visitMarkers(w.getMarkers(), newWildcard.getMarkers()));
        w = w.getPadding().withLowerBound(visitLeftPadded(w.getPadding().getLowerBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, newWildcard.getPadding().getLowerBound()));
        return w.getPadding().withUpperBound(visitLeftPadded(w.getPadding().getUpperBound(), JLeftPadded.Location.LANGUAGE_EXTENSION, newWildcard.getPadding().getUpperBound()));
    }

    private J mergeRefinedType(S.RefinedType refinedType, @Nullable Object ctx) {
        if (refinedType == ctx || !(ctx instanceof S.RefinedType)) {
            return refinedType;
        }
        S.RefinedType newRefined = (S.RefinedType) ctx;
        S.RefinedType r = refinedType;
        r = r.withPrefix(visitSpace(r.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newRefined.getPrefix()));
        r = r.withMarkers(visitMarkers(r.getMarkers(), newRefined.getMarkers()));
        if (r.getParent() != null) {
            r = r.withParent(visitAndCast(r.getParent(), newRefined.getParent()));
        }
        return r.withRefinements(visitAndCast(r.getRefinements(), newRefined.getRefinements()));
    }

    private J mergeExistentialType(S.ExistentialType existentialType, @Nullable Object ctx) {
        if (existentialType == ctx || !(ctx instanceof S.ExistentialType)) {
            return existentialType;
        }
        S.ExistentialType newExistential = (S.ExistentialType) ctx;
        S.ExistentialType e = existentialType;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newExistential.getPrefix()));
        e = e.withMarkers(visitMarkers(e.getMarkers(), newExistential.getMarkers()));
        e = e.withUnderlying(visitAndCast(e.getUnderlying(), newExistential.getUnderlying()));
        return e.getPadding().withClause(visitLeftPadded(e.getPadding().getClause(), JLeftPadded.Location.LANGUAGE_EXTENSION, newExistential.getPadding().getClause()));
    }

    private J mergeMacro(S.Macro macro, @Nullable Object ctx) {
        if (macro == ctx || !(ctx instanceof S.Macro)) {
            return macro;
        }
        S.Macro newMacro = (S.Macro) ctx;
        S.Macro m = macro;
        m = m.withPrefix(visitSpace(m.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newMacro.getPrefix()));
        m = m.withMarkers(visitMarkers(m.getMarkers(), newMacro.getMarkers()));
        return m.withExpression(visitAndCast(m.getExpression(), newMacro.getExpression()));
    }

    private J mergeQuote(S.Quote quote, @Nullable Object ctx) {
        if (quote == ctx || !(ctx instanceof S.Quote)) {
            return quote;
        }
        S.Quote newQuote = (S.Quote) ctx;
        S.Quote q = quote;
        q = q.withPrefix(visitSpace(q.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newQuote.getPrefix()));
        q = q.withMarkers(visitMarkers(q.getMarkers(), newQuote.getMarkers()));
        return q.withBody(visitAndCast(q.getBody(), newQuote.getBody()));
    }

    private J mergeQuoteType(S.Quote.Type type, @Nullable Object ctx) {
        if (type == ctx || !(ctx instanceof S.Quote.Type)) {
            return type;
        }
        S.Quote.Type newType = (S.Quote.Type) ctx;
        S.Quote.Type t = type;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newType.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newType.getMarkers()));
        t = t.getPadding().withDefinitions(ListUtils.map(t.getPadding().getDefinitions(), (index, d) ->
                visitRightPadded(d, JRightPadded.Location.LANGUAGE_EXTENSION, newType.getPadding().getDefinitions().get(index))));
        return t.getPadding().withTypeExpression(visitRightPadded(t.getPadding().getTypeExpression(), JRightPadded.Location.LANGUAGE_EXTENSION, newType.getPadding().getTypeExpression()));
    }

    private J mergeSplice(S.Splice splice, @Nullable Object ctx) {
        if (splice == ctx || !(ctx instanceof S.Splice)) {
            return splice;
        }
        S.Splice newSplice = (S.Splice) ctx;
        S.Splice s = splice;
        s = s.withPrefix(visitSpace(s.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newSplice.getPrefix()));
        s = s.withMarkers(visitMarkers(s.getMarkers(), newSplice.getMarkers()));
        return s.withBody(visitAndCast(s.getBody(), newSplice.getBody()));
    }

    private J mergeExtensionMethods(S.ExtensionMethods ext, @Nullable Object ctx) {
        if (ext == ctx || !(ctx instanceof S.ExtensionMethods)) {
            return ext;
        }
        S.ExtensionMethods newExt = (S.ExtensionMethods) ctx;
        S.ExtensionMethods e = ext;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newExt.getPrefix()));
        e = e.withMarkers(visitMarkers(e.getMarkers(), newExt.getMarkers()));
        e = e.withTypeParameters(visitAndCast(e.getTypeParameters(), newExt.getTypeParameters()));
        e = e.getPadding().withParameters(visitContainer(e.getPadding().getParameters(), JContainer.Location.LANGUAGE_EXTENSION, newExt.getPadding().getParameters()));
        return e.withBody(visitAndCast(e.getBody(), newExt.getBody()));
    }

    private J mergeFor(S.For forLoop, @Nullable Object ctx) {
        if (forLoop == ctx || !(ctx instanceof S.For)) {
            return forLoop;
        }
        S.For newFor = (S.For) ctx;
        S.For f = forLoop;
        f = f.withPrefix(visitSpace(f.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newFor.getPrefix()));
        f = f.withMarkers(visitMarkers(f.getMarkers(), newFor.getMarkers()));
        f = f.getPadding().withEnumerators(visitContainer(f.getPadding().getEnumerators(), JContainer.Location.LANGUAGE_EXTENSION, newFor.getPadding().getEnumerators()));
        f = f.withBeforeBody(visitSpace(f.getBeforeBody(), Space.Location.LANGUAGE_EXTENSION, newFor.getBeforeBody()));
        return f.withBody(visitAndCast(f.getBody(), newFor.getBody()));
    }

    private J mergeForEnumerator(S.For.Enumerator enumerator, @Nullable Object ctx) {
        if (enumerator == ctx || !(ctx instanceof S.For.Enumerator)) {
            return enumerator;
        }
        S.For.Enumerator newEnumerator = (S.For.Enumerator) ctx;
        S.For.Enumerator e = enumerator;
        e = e.withPrefix(visitSpace(e.getPrefix(), Space.Location.LANGUAGE_EXTENSION, newEnumerator.getPrefix()));
        e = e.withMarkers(visitMarkers(e.getMarkers(), newEnumerator.getMarkers()));
        if (e.getLhs() != null) {
            e = e.withLhs(visitAndCast(e.getLhs(), newEnumerator.getLhs()));
        }
        e = e.withBeforeOp(visitSpace(e.getBeforeOp(), Space.Location.LANGUAGE_EXTENSION, newEnumerator.getBeforeOp()));
        return e.withRhs(visitAndCast(e.getRhs(), newEnumerator.getRhs()));
    }

    private J mergeSTry(S.Try tryable, @Nullable Object ctx) {
        if (tryable == ctx || !(ctx instanceof S.Try)) {
            return tryable;
        }
        S.Try newTry = (S.Try) ctx;
        S.Try t = tryable;
        t = t.withPrefix(visitSpace(t.getPrefix(), Space.Location.TRY_PREFIX, newTry.getPrefix()));
        t = t.withMarkers(visitMarkers(t.getMarkers(), newTry.getMarkers()));
        t = t.withBody(visitAndCast(t.getBody(), newTry.getBody()));
        if (t.getPadding().getCatches() != null && newTry.getPadding().getCatches() != null) {
            t = t.getPadding().withCatches(visitLeftPadded(t.getPadding().getCatches(), JLeftPadded.Location.LANGUAGE_EXTENSION, newTry.getPadding().getCatches()));
        }
        if (t.getPadding().getFinalizer() != null && newTry.getPadding().getFinalizer() != null) {
            t = t.getPadding().withFinalizer(visitLeftPadded(t.getPadding().getFinalizer(), JLeftPadded.Location.TRY_FINALLY, newTry.getPadding().getFinalizer()));
        }
        return t;
    }
}
