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
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp;

/// <summary>
/// Parses C# source code into an LST using Roslyn.
/// </summary>
public class CSharpParser
{
    private bool _charsetBomMarked;

    public CompilationUnit Parse(string source, string sourcePath = "source.cs",
        SemanticModel? semanticModel = null, bool charsetBomMarked = false,
        Dictionary<ISymbol, JavaType>? typeCache = null) =>
        Parse(source, sourcePath, semanticModel, charsetBomMarked, typeCache, null);

    /// <summary>
    /// Parses an edited print of <paramref name="original"/>, without type attribution. The branches of its
    /// <c>#if</c> directives come in the order they have in <paramref name="original"/>.
    /// </summary>
    internal CompilationUnit Reparse(string source, CompilationUnit original) =>
        Parse(source, original.SourcePath, null, false, null, FirstBranchSymbols(original));

    private static IList<string>? FirstBranchSymbols(CompilationUnit cu) =>
        cu.Members is [{ Element: ConditionalDirective { Branches: [var first, ..] } }]
            ? first.Element.Markers.FindFirst<ConditionalBranchMarker>()?.DefinedSymbols
            : null;

    private CompilationUnit Parse(string source, string sourcePath, SemanticModel? semanticModel,
        bool charsetBomMarked, Dictionary<ISymbol, JavaType>? typeCache, IList<string>? firstBranchSymbols)
    {
        // The copies of it made below map their types as the project's own
        var project = semanticModel?.Compilation;
        if (source.StartsWith('\uFEFF'))
        {
            source = source[1..];
            charsetBomMarked = true;
            semanticModel = WithoutByteOrderMark(semanticModel);
        }
        _charsetBomMarked = charsetBomMarked;
        var masked = source;
        char? mask = null;
        if (PreprocessorSourceTransformer.GetDirectivePositions(source).Count > 0)
        {
            masked = PreprocessorSourceTransformer.MaskHashesInText(source,
                semanticModel?.SyntaxTree ?? CSharpSyntaxTree.ParseText(source), out mask);
        }
        var symbols = PreprocessorSourceTransformer.ExtractSymbols(masked);
        var directiveLines = PreprocessorSourceTransformer.GetDirectivePositions(masked);
        if (symbols.Count == 0 && directiveLines.All(d => d.Kind != PreprocessorDirectiveKind.If))
            return ParseSingle(source, sourcePath, semanticModel, typeCache, projectCompilation: project);

        var cu = ParseMulti(masked, mask, sourcePath, semanticModel, symbols, directiveLines, typeCache, project,
            firstBranchSymbols);
        return cu.WithMarkers(cu.Markers.Add(new CSharpLanguageVersion(Tree.RandomId(),
            ((CSharpParseOptions?)semanticModel?.SyntaxTree.Options ?? CSharpParseOptions.Default)
            .LanguageVersion.ToDisplayString())));
    }

    private static SemanticModel? WithoutByteOrderMark(SemanticModel? semanticModel)
    {
        if (semanticModel == null)
            return null;
        var tree = semanticModel.SyntaxTree;
        var text = tree.GetText();
        if (text.Length == 0 || text[0] != '\uFEFF')
            return semanticModel;
        var stripped = tree.WithChangedText(text.Replace(0, 1, ""));
        return semanticModel.Compilation.ReplaceSyntaxTree(tree, stripped).GetSemanticModel(stripped);
    }

    /// <summary>
    /// Parses source with configuration-derived preprocessor symbol sets.
    /// Delegates to Parse which uses full 2^N permutations of file-referenced symbols,
    /// ensuring all conditional branches (including #else) are covered.
    /// MSBuild config sets alone may not cover all branches — e.g., if all configs
    /// define DEBUG, the #else branch would be lost.
    /// </summary>
    public CompilationUnit ParseWithConfigurations(string source, string sourcePath,
        SemanticModel? semanticModel, List<HashSet<string>> configSymbolSets,
        bool charsetBomMarked = false, Dictionary<ISymbol, JavaType>? typeCache = null)
    {
        return Parse(source, sourcePath, semanticModel, charsetBomMarked, typeCache);
    }

    private CompilationUnit ParseMultiWithSymbolSets(string source, string sourcePath,
        SemanticModel? semanticModel, List<HashSet<string>> symbolSets,
        Dictionary<ISymbol, JavaType>? typeCache = null)
    {
        var directiveLines = PreprocessorSourceTransformer.GetDirectivePositions(source);

        // Build mapping from line number to directive index for ghost comment emission
        var directiveLineToIndex = new Dictionary<int, int>();
        for (int idx = 0; idx < directiveLines.Count; idx++)
            directiveLineToIndex[directiveLines[idx].LineNumber] = idx;

        // Generate permutations from the provided symbol sets
        var permutations = new List<(string CleanSource, HashSet<string> DefinedSymbols)>();
        foreach (var symbolSet in symbolSets)
        {
            var cleanSource = PreprocessorSourceTransformer.Transform(source, symbolSet, directiveLineToIndex, ignoreFileDefines: true);
            permutations.Add((cleanSource, symbolSet));
        }

        // Deduplicate by clean source
        permutations = permutations
            .GroupBy(p => p.CleanSource)
            .Select(g => g.First())
            .ToList();

        if (permutations.Count <= 1)
        {
            return ParseSingle(source, sourcePath, semanticModel, typeCache);
        }

        PreprocessorSourceTransformer.ComputeActiveBranchIndices(directiveLines, permutations);

        var branches = new List<JRightPadded<CompilationUnit>>();
        var parseOptions = (semanticModel?.SyntaxTree.Options as CSharpParseOptions)
            ?.WithPreprocessorSymbols(Array.Empty<string>());
        for (int i = 0; i < permutations.Count; i++)
        {
            var (cleanSource, definedSymbols) = permutations[i];
            bool isPrimary = i == 0;

            CompilationUnit cu;
            if (isPrimary && semanticModel != null)
            {
                var syntaxTree = CSharpSyntaxTree.ParseText(cleanSource, options: parseOptions, path: sourcePath);
                var compilation = semanticModel.Compilation.ReplaceSyntaxTree(
                    semanticModel.SyntaxTree, syntaxTree);
                var newSemanticModel = compilation.GetSemanticModel(syntaxTree);
                cu = ParseSingle(cleanSource, sourcePath, newSemanticModel, typeCache,
                    projectCompilation: semanticModel.Compilation);
            }
            else
            {
                cu = ParseSingle(cleanSource, sourcePath, null, typeCache, parseOptions);
            }

            cu = (CompilationUnit)DirectiveBoundaryInjector.Inject(cu);
            cu = cu.WithMarkers(cu.Markers.Add(new ConditionalBranchMarker(Tree.RandomId(), definedSymbols.ToList())));
            branches.Add(new JRightPadded<CompilationUnit>(cu, Space.Empty, Markers.Empty));
        }

        var directive = new ConditionalDirective(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            directiveLines,
            branches
        );

        var primaryCu = branches[0].Element;
        return new CompilationUnit(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            primaryCu.SourcePath,
            "UTF-8",
            _charsetBomMarked,
            null,
            null,
            [],
            [],
            [],
            new List<JRightPadded<Statement>> { new(directive, Space.Empty, Markers.Empty) },
            Space.Empty
        );
    }

    private CompilationUnit ParseSingle(string source, string sourcePath, SemanticModel? semanticModel,
        Dictionary<ISymbol, JavaType>? typeCache = null, CSharpParseOptions? parseOptions = null,
        Compilation? projectCompilation = null)
    {
        if (semanticModel != null)
        {
            var root = semanticModel.SyntaxTree.GetCompilationUnitRoot();
            var visitor = new CSharpParserVisitor(source, semanticModel, _charsetBomMarked, typeCache, projectCompilation);
            var cu = visitor.VisitCompilationUnit(root);
            // Override source path since the semantic model's tree has the absolute path
            // from MSBuildWorkspace, but we want the relative path
            if (cu.SourcePath != sourcePath)
                cu = cu.WithSourcePath(sourcePath);
            return cu;
        }
        else
        {
            var syntaxTree = CSharpSyntaxTree.ParseText(source, options: parseOptions, path: sourcePath);
            var root = syntaxTree.GetCompilationUnitRoot();
            var visitor = new CSharpParserVisitor(source, charsetBomMarked: _charsetBomMarked);
            return visitor.VisitCompilationUnit(root);
        }
    }

    private CompilationUnit ParseMulti(string source, char? mask, string sourcePath,
        SemanticModel? semanticModel, HashSet<string> symbols, List<DirectiveLine> directiveLines,
        Dictionary<ISymbol, JavaType>? typeCache = null, Compilation? projectCompilation = null,
        IList<string>? firstBranchSymbols = null)
    {
        // Build mapping from line number to directive index for ghost comment emission
        var directiveLineToIndex = new Dictionary<int, int>();
        for (int idx = 0; idx < directiveLines.Count; idx++)
            directiveLineToIndex[directiveLines[idx].LineNumber] = idx;

        var permutations = PreprocessorSourceTransformer.GenerateUniquePermutations(
            source, symbols, directiveLineToIndex);
        // The semantic model's tree was parsed with the symbols the build defines, so the branches it
        // compiles come first: the first branch is the one attributed, as the build compiles it.
        if (semanticModel?.SyntaxTree.Options is CSharpParseOptions buildOptions)
        {
            PreprocessorSourceTransformer.PutBuildPermutationFirst(source, buildOptions.PreprocessorSymbolNames,
                symbols, directiveLineToIndex, permutations);
        }
        else if (firstBranchSymbols != null)
        {
            PreprocessorSourceTransformer.PutPermutationFirst(source, firstBranchSymbols, symbols,
                directiveLineToIndex, permutations);
        }
        PreprocessorSourceTransformer.ComputeActiveBranchIndices(directiveLines, permutations);

        var branches = new List<JRightPadded<CompilationUnit>>();
        var parseOptions = (semanticModel?.SyntaxTree.Options as CSharpParseOptions)
            ?.WithPreprocessorSymbols(Array.Empty<string>());
        for (int i = 0; i < permutations.Count; i++)
        {
            var (cleanSource, definedSymbols) = permutations[i];
            if (mask != null)
                cleanSource = cleanSource.Replace(mask.Value, '#');
            bool isPrimary = i == 0;

            CompilationUnit cu;
            if (isPrimary && semanticModel != null)
            {
                var syntaxTree = CSharpSyntaxTree.ParseText(cleanSource, options: parseOptions, path: sourcePath);
                var compilation = semanticModel.Compilation.ReplaceSyntaxTree(
                    semanticModel.SyntaxTree, syntaxTree);
                var newSemanticModel = compilation.GetSemanticModel(syntaxTree);
                cu = ParseSingle(cleanSource, sourcePath, newSemanticModel, typeCache,
                    projectCompilation: projectCompilation ?? semanticModel.Compilation);
            }
            else
            {
                cu = ParseSingle(cleanSource, sourcePath, null, typeCache, parseOptions);
            }

            // Convert ghost comments in whitespace to DirectiveBoundaryMarker markers
            cu = (CompilationUnit)DirectiveBoundaryInjector.Inject(cu);

            // Add ConditionalBranchMarker to identify this as a branch
            cu = cu.WithMarkers(cu.Markers.Add(new ConditionalBranchMarker(Tree.RandomId(), definedSymbols.ToList())));
            branches.Add(new JRightPadded<CompilationUnit>(cu, Space.Empty, Markers.Empty));
        }

        var directive = new ConditionalDirective(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            directiveLines,
            branches
        );

        // Outer shell CompilationUnit wrapping the ConditionalDirective.
        // EOF is Space.Empty because the ConditionalDirective printer handles
        // everything including the trailing content from branch outputs.
        var primaryCu = branches[0].Element;
        return new CompilationUnit(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            primaryCu.SourcePath,
            "UTF-8",
            _charsetBomMarked,
            null,
            null,
            [],
            [],
            [],
            new List<JRightPadded<Statement>> { new(directive, Space.Empty, Markers.Empty) },
            Space.Empty
        );
    }
}

/// <summary>
/// Converts Roslyn syntax trees to OpenRewrite LST.
/// </summary>
internal class CSharpParserVisitor : CSharpSyntaxVisitor<J>
{
    private readonly string _source;
    private int _cursor;
    private readonly SemanticModel? _semanticModel;
    private readonly CSharpTypeMapping? _typeMapping;
    private readonly CrefReferences? _crefs;
    private readonly bool _charsetBomMarked;
    private readonly Dictionary<string, Space> _spaceCache = new();

    /// <summary>
    /// Space before a statement-terminating semicolon, set by statement visitors and
    /// consumed by block/container parsers into JRightPadded.After.
    /// </summary>
    private Space _pendingSemicolonSpace = Space.Empty;

    public CSharpParserVisitor(string source, SemanticModel? semanticModel = null,
        bool charsetBomMarked = false, Dictionary<ISymbol, JavaType>? sharedTypeCache = null,
        Compilation? projectCompilation = null)
    {
        _source = source;
        _cursor = 0;
        _semanticModel = semanticModel;
        _typeMapping = semanticModel != null
            ? new CSharpTypeMapping(semanticModel, sharedTypeCache, projectCompilation)
            : null;
        _crefs = semanticModel != null ? new CrefReferences(semanticModel, _typeMapping!) : null;
        _charsetBomMarked = charsetBomMarked;
    }

    /// <summary>
    /// Visits a pattern node, wrapping Statement results (e.g. VariableDeclarations from declaration patterns)
    /// in StatementExpression so they can appear in Expression/Pattern contexts.
    /// </summary>
    private Expression VisitPatternAsExpression(SyntaxNode node)
    {
        var result = Visit(node);
        if (result is Expression expr) return expr;
        if (result is Statement stmt)
            return AsExpression(stmt);
        throw new InvalidOperationException(
            $"Expected Expression or Statement from pattern but got {result?.GetType().Name} " +
            $"[node: {node.GetType().Name}, kind: {node.Kind()}, text: {node}]");
    }

    public override J? Visit(SyntaxNode? node)
    {
        if (node is StatementSyntax or MemberDeclarationSyntax && HasOwnMissingToken(node))
            return VisitErroneous(node);
        try
        {
            var result = base.Visit(node);
            // A user-defined conversion of an expression to the type its context needs calls a
            // conversion operator that no syntax names, such as op_Implicit in Point p = (1, 2);
            // Roslyn reports it on parentheses and on what they enclose alike: the parentheses carry it.
            if (node is ExpressionSyntax { Parent: not ParenthesizedExpressionSyntax } expression &&
                result is Expression && _typeMapping != null)
                result = WithCalledMethod(result, _typeMapping.ConversionMethod(expression));
            return result;
        }
        catch (InvalidOperationException e) when (e.Message.StartsWith("Expected Expression but got"))
        {
            var snippet = node?.ToString() ?? "<null>";
            if (snippet.Length > 200) snippet = snippet.Substring(0, 200) + "...";
            throw new InvalidOperationException(
                $"{e.Message} [node: {node?.GetType().Name}, kind: {node?.Kind()}, text: {snippet}]", e);
        }
    }

    private static bool HasOwnMissingToken(SyntaxNode node) =>
        node.DescendantTokens(n => n == node || n is not (StatementSyntax or MemberDeclarationSyntax))
            .Any(t => t.IsMissing);

    private Erroneous VisitErroneous(SyntaxNode node)
    {
        var prefix = ExtractPrefix(node);
        var lastToken = node.GetLastToken();
        var end = Math.Max(_cursor, lastToken == default ? node.SpanStart : lastToken.Span.End);
        var text = _source[_cursor..end];
        _cursor = end;
        return new Erroneous(Tree.RandomId(), prefix, Markers.Empty, text);
    }

    public new CompilationUnit VisitCompilationUnit(CompilationUnitSyntax node)
    {
        var members = new List<JRightPadded<Statement>>();

        // Process directives at the very start of the file (before any usings/members)
        // These would otherwise be absorbed into the CompilationUnit prefix
        var leadingDirectives = ProcessGapDirectives(node.SpanStart);

        // If leading directives were found, don't extract prefix — the trailing
        // whitespace after the last directive naturally becomes the next member's prefix
        var prefix = leadingDirectives.Count > 0 ? Space.Empty : ExtractPrefix(node);

        // Handle extern alias directives into separate list
        var externAliases = new List<JRightPadded<Statement>>();

        // Leading directives go into the first non-empty printed list so the printer
        // emits them before any real content (print order: externs → usings → members)
        if (leadingDirectives.Count > 0 && node.Externs.Count > 0)
        {
            // externAliases is the first list the printer emits, so leading directives belong
            // ahead of the extern aliases when any exist.
            foreach (var d in leadingDirectives)
                externAliases.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            leadingDirectives.Clear();
        }
        // Otherwise leadingDirectives remain and are prepended to usingDirectives below. The
        // usings list prints before attributeLists and members, so a top-of-file directive
        // (e.g. "#pragma warning disable" ahead of an "[assembly: ...]" attribute) keeps its
        // position even when there are no usings.

        foreach (var externAlias in node.Externs)
        {
            var visited = VisitExternAliasDirective(externAlias);
            if (visited is ExternAlias ea)
            {
                externAliases.Add(PadStatement(ea));
            }
        }

        // Handle using directives into separate list
        var usingDirectives = new List<JRightPadded<Statement>>();

        // Prepend any leading directives that were deferred (no externs, but usings exist)
        foreach (var d in leadingDirectives)
            usingDirectives.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));

        foreach (var usingDirective in node.Usings)
        {
            foreach (var d in ProcessGapDirectives(usingDirective.SpanStart))
                usingDirectives.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = VisitUsingDirective(usingDirective);
            if (visited is UsingDirective ud)
            {
                usingDirectives.Add(PadStatement(ud));
            }
        }

        // Handle assembly/module-level attributes into separate list
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            var visited = VisitAttributeList(attrList);
            if (visited is AttributeList al)
            {
                attributeLists.Add(al);
            }
        }

        // Handle top-level statements and type declarations
        // File-scoped namespaces are now represented as NamespaceDeclaration nodes
        // (not Package + flat members), so their children are NOT flattened here.
        foreach (var member in node.Members)
        {
            foreach (var d in ProcessGapDirectives(member.SpanStart))
                members.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = Visit(member);
            if (visited is Statement stmt)
            {
                members.Add(PadStatement(stmt));
            }
        }

        // Process trailing directives before EOF
        foreach (var d in ProcessGapDirectives(_source.Length))
            members.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));

        var eof = ExtractRemaining();

        return new CompilationUnit(
            Tree.RandomId(),
            prefix,
            Markers.Build([new CSharpLanguageVersion(Tree.RandomId(),
                ((CSharpParseOptions)node.SyntaxTree.Options).LanguageVersion.ToDisplayString())]),
            node.SyntaxTree.FilePath ?? "source.cs",
            "UTF-8",
            _charsetBomMarked,
            null,
            null,
            externAliases,
            usingDirectives,
            attributeLists,
            members,
            eof
        );
    }

    public override J VisitGlobalStatement(GlobalStatementSyntax node)
    {
        return Visit(node.Statement)!;
    }

    public new UsingDirective VisitUsingDirective(UsingDirectiveSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Handle 'global' keyword
        bool isGlobal = node.GlobalKeyword.IsKind(SyntaxKind.GlobalKeyword);
        Space globalAfter = Space.Empty;
        if (isGlobal)
        {
            _cursor = node.GlobalKeyword.Span.End;
            globalAfter = ExtractSpaceBefore(node.UsingKeyword);
        }

        // Skip 'using' keyword
        _cursor = node.UsingKeyword.Span.End;

        // Handle 'static' keyword
        bool isStatic = node.StaticKeyword.IsKind(SyntaxKind.StaticKeyword);
        Space staticBefore = Space.Empty;
        if (isStatic)
        {
            staticBefore = ExtractSpaceBefore(node.StaticKeyword);
            _cursor = node.StaticKeyword.Span.End;
        }

        // Handle 'unsafe' keyword (C# 12+)
        bool isUnsafe = node.UnsafeKeyword.IsKind(SyntaxKind.UnsafeKeyword);
        Space unsafeBefore = Space.Empty;
        if (isUnsafe)
        {
            unsafeBefore = ExtractSpaceBefore(node.UnsafeKeyword);
            _cursor = node.UnsafeKeyword.Span.End;
        }

        // Handle alias
        JRightPadded<Identifier>? alias = null;
        if (node.Alias != null)
        {
            var aliasPrefix = ExtractPrefix(node.Alias.Name);
            _cursor = node.Alias.Name.Identifier.Span.End;
            var aliasName = new Identifier(
                Tree.RandomId(),
                aliasPrefix,
                Markers.Empty,
                [],
                node.Alias.Name.Identifier.Text,
                null,
                null
            );
            var aliasAfter = ExtractSpaceBefore(node.Alias.EqualsToken);
            _cursor = node.Alias.EqualsToken.Span.End;
            alias = new JRightPadded<Identifier>(aliasName, aliasAfter, Markers.Empty);
        }

        // Parse namespace or type
        var namespaceOrType = VisitType(node.NamespaceOrType);

        // Capture space before semicolon into _pendingSemicolonSpace
        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new UsingDirective(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<bool>(isGlobal, globalAfter, Markers.Empty),
            new JLeftPadded<bool>(staticBefore, isStatic),
            new JLeftPadded<bool>(unsafeBefore, isUnsafe),
            alias,
            namespaceOrType!
        );
    }

    public override J VisitFileScopedNamespaceDeclaration(FileScopedNamespaceDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip 'namespace' keyword
        _cursor = node.NamespaceKeyword.Span.End;

        // Parse the namespace name (use VisitType to handle qualified names)
        var name = VisitType(node.Name);
        if (name is not Expression nameExpr)
        {
            throw new InvalidOperationException($"Expected Expression for namespace name but got {name?.GetType().Name}");
        }

        // Capture space before semicolon
        var nameAfter = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        // Parse extern alias directives within the file-scoped namespace
        var externAliases = new List<JRightPadded<Statement>>();
        foreach (var externAlias in node.Externs)
        {
            var visited = VisitExternAliasDirective(externAlias);
            if (visited is ExternAlias ea)
            {
                externAliases.Add(PadStatement(ea));
            }
        }

        // Parse using directives within the file-scoped namespace
        var nsUsingDirectives = new List<JRightPadded<Statement>>();
        var members = new List<JRightPadded<Statement>>();
        foreach (var usingDirective in node.Usings)
        {
            foreach (var d in ProcessGapDirectives(usingDirective.SpanStart))
                nsUsingDirectives.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = VisitUsingDirective(usingDirective);
            if (visited is UsingDirective ud)
            {
                nsUsingDirectives.Add(PadStatement(ud));
            }
        }

        // Parse member declarations (types)
        foreach (var member in node.Members)
        {
            foreach (var d in ProcessGapDirectives(member.SpanStart))
                members.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = Visit(member);
            if (visited is Statement stmt)
            {
                members.Add(PadStatement(stmt));
            }
        }

        // Process trailing directives
        foreach (var d in ProcessGapDirectives(_source.Length))
            members.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));

        // Use Semicolon marker on the Name padding to indicate file-scoped (no braces)
        var nameMarkers = new Markers(Tree.RandomId(), [new Semicolon(Tree.RandomId())]);

        return new NamespaceDeclaration(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(nameExpr, nameAfter, nameMarkers),
            externAliases,
            nsUsingDirectives,
            members,
            Space.Empty  // No closing brace
        );
    }

    public override J VisitNamespaceDeclaration(NamespaceDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip 'namespace' keyword
        _cursor = node.NamespaceKeyword.Span.End;

        // Parse the namespace name (use VisitType to handle qualified names)
        var name = VisitType(node.Name);
        if (name is not Expression nameExpr)
        {
            throw new InvalidOperationException($"Expected Expression for namespace name but got {name?.GetType().Name}");
        }

        // Get space before open brace
        var nameAfter = ExtractSpaceBefore(node.OpenBraceToken);
        _cursor = node.OpenBraceToken.Span.End;

        // Parse extern alias directives within the namespace into separate list
        var externAliases = new List<JRightPadded<Statement>>();
        foreach (var externAlias in node.Externs)
        {
            var visited = VisitExternAliasDirective(externAlias);
            if (visited is ExternAlias ea)
            {
                externAliases.Add(PadStatement(ea));
            }
        }

        // Handle using directives within the namespace into separate list
        var nsUsingDirectives = new List<JRightPadded<Statement>>();
        var members = new List<JRightPadded<Statement>>();
        foreach (var usingDirective in node.Usings)
        {
            foreach (var d in ProcessGapDirectives(usingDirective.SpanStart))
                nsUsingDirectives.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = VisitUsingDirective(usingDirective);
            if (visited is UsingDirective ud)
            {
                nsUsingDirectives.Add(PadStatement(ud));
            }
        }

        // Then handle member declarations (types, nested namespaces)
        foreach (var member in node.Members)
        {
            foreach (var d in ProcessGapDirectives(member.SpanStart))
                members.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = Visit(member);
            if (visited is Statement stmt)
            {
                members.Add(PadStatement(stmt));
            }
        }

        // Process trailing directives before close brace
        foreach (var d in ProcessGapDirectives(node.CloseBraceToken.SpanStart))
            members.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));

        // Get space before close brace
        var end = ExtractSpaceBefore(node.CloseBraceToken);
        _cursor = node.CloseBraceToken.Span.End;

        return new NamespaceDeclaration(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(nameExpr, nameAfter, Markers.Empty),
            externAliases,
            nsUsingDirectives,
            members,
            end
        );
    }

    public override J VisitBlock(BlockSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip past the open brace
        _cursor = node.OpenBraceToken.Span.End;

        var statements = new List<JRightPadded<Statement>>();
        foreach (var stmt in node.Statements)
        {
            foreach (var d in ProcessGapDirectives(stmt.SpanStart))
                statements.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = Visit(stmt);
            if (visited is Statement s)
            {
                statements.Add(PadStatement(s));
            }
        }

        // Process trailing directives before close brace
        foreach (var d in ProcessGapDirectives(node.CloseBraceToken.SpanStart))
            statements.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));

        // Extract space before close brace
        var end = ExtractSpaceBefore(node.CloseBraceToken);
        _cursor = node.CloseBraceToken.Span.End;

        return new Block(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            statements,
            end
        );
    }

    public override J VisitClassDeclaration(ClassDeclarationSyntax node)
    {
        return VisitTypeDeclaration(node);
    }

    public override J VisitInterfaceDeclaration(InterfaceDeclarationSyntax node)
    {
        return VisitTypeDeclaration(node);
    }

    public override J VisitStructDeclaration(StructDeclarationSyntax node)
    {
        return AddClassDeclMarker(VisitTypeDeclaration(node), new Struct(Tree.RandomId()));
    }

    public override J VisitRecordDeclaration(RecordDeclarationSyntax node)
    {
        return VisitTypeDeclaration(node);
    }

    /// <summary>
    /// A C# 15 union: <c>union Pet(Cat, Dog) { members }</c>.
    /// </summary>
    public override J VisitUnionDeclaration(UnionDeclarationSyntax node)
    {
        return AddClassDeclMarker(VisitTypeDeclaration(node), new Union(Tree.RandomId()));
    }

    /// <summary>
    /// A C# 14 extension block: <c>extension&lt;T&gt;(IEnumerable&lt;T&gt; source) where T : class { members }</c>.
    /// </summary>
    public override J VisitExtensionBlockDeclaration(ExtensionBlockDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        var keywordPrefix = ExtractSpaceBefore(node.Keyword);
        _cursor = node.Keyword.Span.End;
        var keyword = new Keyword(Tree.RandomId(), keywordPrefix, Markers.Empty, KeywordKind.Extension);

        JContainer<TypeParameter>? typeParameters = null;
        if (node.TypeParameterList != null)
        {
            typeParameters = ParseTypeParameterList(node.TypeParameterList);
        }

        var parameters = ParseParameterList(node.ParameterList!);

        // Constraint clauses follow the receiver parameter in source
        if (typeParameters != null && node.ConstraintClauses.Count > 0)
        {
            typeParameters = MergeConstraintClauses(typeParameters, node.ConstraintClauses);
        }

        var body = VisitClassBody(node);

        // A trailing semicolon, as in `extension(int i) { };`
        var markers = Markers.Empty;
        if (node.SemicolonToken.Span.Length > 0)
        {
            _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
            markers = Markers.Build([new Semicolon(Tree.RandomId())]);
        }

        return new ExtensionBlockDeclaration(Tree.RandomId(), prefix, markers,
            attributeLists, modifiers, keyword, typeParameters, parameters, body);
    }

    /// <summary>
    /// A parenthesized parameter list, keeping the space inside <c>( )</c> when it has no parameters.
    /// </summary>
    private JContainer<Statement> ParseParameterList(ParameterListSyntax parameterList)
    {
        var paramsPrefix = ExtractSpaceBefore(parameterList.OpenParenToken);
        _cursor = parameterList.OpenParenToken.Span.End;

        var parameters = new List<JRightPadded<Statement>>();
        for (var i = 0; i < parameterList.Parameters.Count; i++)
        {
            var paramStatement = ConvertParameter(parameterList.Parameters[i]);
            Space afterSpace;
            if (i < parameterList.Parameters.Count - 1)
            {
                var separatorToken = parameterList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(parameterList.CloseParenToken);
            }
            parameters.Add(new JRightPadded<Statement>(paramStatement, afterSpace, Markers.Empty));
        }

        if (parameters.Count == 0)
        {
            var emptySpace = ExtractSpaceBefore(parameterList.CloseParenToken);
            if (emptySpace != Space.Empty)
            {
                parameters.Add(new JRightPadded<Statement>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty), emptySpace, Markers.Empty));
            }
        }

        _cursor = parameterList.CloseParenToken.Span.End;
        return new JContainer<Statement>(paramsPrefix, parameters, Markers.Empty);
    }

    /// <summary>
    /// Adds a marker to the ClassDeclaration, handling the case where it may be
    /// wrapped in an AnnotatedStatement (when the type has attribute lists).
    /// </summary>
    private static J AddClassDeclMarker(J result, Marker marker)
    {
        if (result is AnnotatedStatement annotated)
        {
            var classDecl = (ClassDeclaration)annotated.Statement;
            return annotated.WithStatement(classDecl.WithMarkers(classDecl.Markers.Add(marker)));
        }
        var cd = (ClassDeclaration)result;
        return cd.WithMarkers(cd.Markers.Add(marker));
    }

    public override J VisitEnumDeclaration(EnumDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        // Parse modifiers
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // 'enum' keyword prefix stored as left padding of name
        var enumPrefix = ExtractSpaceBefore(node.EnumKeyword);
        _cursor = node.EnumKeyword.Span.End;

        // Parse the name
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var name = new Identifier(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            [],
            node.Identifier.Text,
            _typeMapping?.ClassType(node),
            null
        );

        // Parse base list (underlying type like : byte)
        JLeftPadded<TypeTree>? baseType = null;
        if (node.BaseList != null)
        {
            var colonPrefix = ExtractSpaceBefore(node.BaseList.ColonToken);
            _cursor = node.BaseList.ColonToken.Span.End;

            if (node.BaseList.Types.Count > 0)
            {
                var bt = (TypeTree)Visit(node.BaseList.Types[0].Type)!;
                baseType = new JLeftPadded<TypeTree>(colonPrefix, bt);
            }
        }

        // Parse members. `enum E;` has no braces.
        JContainer<Expression>? members = null;
        if (node.OpenBraceToken.Span.Length > 0)
        {
            var membersPrefix = ExtractSpaceBefore(node.OpenBraceToken);
            _cursor = node.OpenBraceToken.Span.End;

            if (node.Members.Count > 0)
            {
                var memberList = new List<JRightPadded<Expression>>();
                for (int i = 0; i < node.Members.Count; i++)
                {
                    var member = node.Members[i];
                    var memberJ = (Expression)VisitEnumMemberDeclaration(member);

                    Space afterSpace;
                    var markers = Markers.Empty;
                    if (i < node.Members.Count - 1)
                    {
                        // Non-last element: consume separator
                        var separator = node.Members.GetSeparator(i);
                        afterSpace = ExtractSpaceBefore(separator);
                        _cursor = separator.Span.End;
                    }
                    else if (node.Members.SeparatorCount > i)
                    {
                        // Last element with trailing comma
                        var separator = node.Members.GetSeparator(i);
                        afterSpace = ExtractSpaceBefore(separator);
                        _cursor = separator.Span.End;
                        var suffix = ExtractSpaceBefore(node.CloseBraceToken);
                        markers = markers.Add(new TrailingComma(Tree.RandomId(), suffix));
                    }
                    else
                    {
                        // Last element without trailing comma
                        afterSpace = ExtractSpaceBefore(node.CloseBraceToken);
                    }

                    memberList.Add(new JRightPadded<Expression>(memberJ, afterSpace, markers));
                }

                members = new JContainer<Expression>(membersPrefix, memberList, Markers.Empty);
            }
            else
            {
                // Capture space inside empty braces (e.g., `enum E {\n\n}`)
                var emptyMembers = new List<JRightPadded<Expression>>();
                var closeBraceSpace = ExtractSpaceBefore(node.CloseBraceToken);
                if (closeBraceSpace != Space.Empty)
                {
                    emptyMembers.Add(new JRightPadded<Expression>(
                        new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                        closeBraceSpace, Markers.Empty));
                }
                members = new JContainer<Expression>(membersPrefix, emptyMembers, Markers.Empty);
            }

            _cursor = node.CloseBraceToken.Span.End;
        }

        // Handle trailing semicolon (e.g., `enum Color { ... };`)
        var enumMarkers = Markers.Empty;
        if (node.SemicolonToken.Span.Length > 0)
        {
            _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
            enumMarkers = Markers.Build([new Semicolon(Tree.RandomId())]);
        }

        return new EnumDeclaration(
            Tree.RandomId(),
            prefix,
            enumMarkers,
            attributeLists.Count > 0 ? attributeLists : null,
            modifiers,
            new JLeftPadded<Identifier>(enumPrefix, name),
            baseType,
            members
        );
    }

    public override J VisitEnumMemberDeclaration(EnumMemberDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var enumMemberVarType = _typeMapping?.VariableType(node);
        var name = new Identifier(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            [],
            node.Identifier.Text,
            enumMemberVarType?.Type,
            enumMemberVarType
        );

        JLeftPadded<Expression>? initializer = null;
        if (node.EqualsValue != null)
        {
            var equalsPrefix = ExtractSpaceBefore(node.EqualsValue.EqualsToken);
            _cursor = node.EqualsValue.EqualsToken.Span.End;

            var valueExpr = Visit(node.EqualsValue.Value);
            if (valueExpr is Expression expr)
            {
                initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
            }
        }

        return new EnumMemberDeclaration(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            attributeLists,
            name,
            initializer
        );
    }

    private J VisitTypeDeclaration(TypeDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the 'class'/'interface'/'struct'/'record' keyword
        var kindPrefix = ExtractSpaceBefore(node.Keyword);
        _cursor = node.Keyword.Span.End;

        Marker? recordKeywordMarker = null;
        if (node is RecordDeclarationSyntax recordDecl &&
            !recordDecl.ClassOrStructKeyword.IsKind(SyntaxKind.None))
        {
            var recordKeywordPrefix = ExtractSpaceBefore(recordDecl.ClassOrStructKeyword);
            _cursor = recordDecl.ClassOrStructKeyword.Span.End;
            recordKeywordMarker = recordDecl.ClassOrStructKeyword.IsKind(SyntaxKind.StructKeyword)
                ? new Struct(Tree.RandomId(), recordKeywordPrefix)
                : new RecordClass(Tree.RandomId(), recordKeywordPrefix);
        }

        var kind = new ClassDeclaration.Kind(
            Tree.RandomId(),
            kindPrefix,
            Markers.Empty,
            [],
            MapClassKind(node.Keyword.Kind())
        );

        // Parse the name
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var name = new Identifier(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            [],
            node.Identifier.Text,
            _typeMapping?.ClassType(node),
            null
        );

        // Parse type parameters (generics) - just the <T, U> angle brackets
        JContainer<TypeParameter>? typeParameters = null;
        if (node.TypeParameterList != null)
        {
            typeParameters = ParseTypeParameterList(node.TypeParameterList);
        }

        // Parse primary constructor (C# 12)
        // Following Kotlin pattern: synthesize a MethodDeclaration and add it to the body
        MethodDeclaration? primaryConstructorMethod = null;
        JContainer<TypeTree>? unionCases = null;
        if (node is UnionDeclarationSyntax { ParameterList: { } cases })
        {
            unionCases = ParseUnionCases(cases);
        }
        else if (node.ParameterList != null)
        {
            primaryConstructorMethod = ParsePrimaryConstructor(node.ParameterList);
        }

        // Parse base list (inheritance)
        // In C#, the base list is: `: Base, IFoo, IBar`
        // We map this to: Extends = first type, Implements = remaining types
        JLeftPadded<TypeTree>? extends = null;
        JContainer<TypeTree>? implements = null;
        if (node.BaseList != null)
        {
            var colonPrefix = ExtractSpaceBefore(node.BaseList.ColonToken);
            _cursor = node.BaseList.ColonToken.Span.End;

            var baseTypes = node.BaseList.Types;
            if (baseTypes.Count > 0)
            {
                // First base type goes into Extends
                // colonPrefix = space before `:`, the type's prefix = space after `:`
                var firstTypeTree = (TypeTree?)Visit(baseTypes[0].Type);
                if (firstTypeTree == null)
                {
                    throw new InvalidOperationException(
                        $"Visit returned null for base type at index 0: " +
                        $"Type={baseTypes[0].Type.GetType().Name}, " +
                        $"Kind={baseTypes[0].Type.Kind()}, " +
                        $"Text='{baseTypes[0].Type}'");
                }
                firstTypeTree = WrapWithArguments(firstTypeTree, baseTypes[0]);
                extends = new JLeftPadded<TypeTree>(colonPrefix, firstTypeTree);

                // Remaining types go into Implements
                if (baseTypes.Count > 1)
                {
                    // Get space before first comma for container's Before
                    var firstSeparator = baseTypes.GetSeparator(0);
                    var containerBefore = ExtractSpaceBefore(firstSeparator);
                    _cursor = firstSeparator.Span.End;

                    var implementsList = new List<JRightPadded<TypeTree>>();
                    for (var i = 1; i < baseTypes.Count; i++)
                    {
                        var typeTree = (TypeTree?)Visit(baseTypes[i].Type);
                        if (typeTree == null)
                        {
                            throw new InvalidOperationException(
                                $"Visit returned null for base type at index {i}: " +
                                $"Type={baseTypes[i].Type.GetType().Name}, " +
                                $"Kind={baseTypes[i].Type.Kind()}, " +
                                $"Text='{baseTypes[i].Type}'");
                        }
                        typeTree = WrapWithArguments(typeTree, baseTypes[i]);

                        // After space is before the next comma, or empty for the last element
                        Space afterSpace;
                        if (i < baseTypes.Count - 1)
                        {
                            var separator = baseTypes.GetSeparator(i);
                            afterSpace = ExtractSpaceBefore(separator);
                            _cursor = separator.Span.End;
                        }
                        else
                        {
                            afterSpace = Space.Empty;
                        }

                        implementsList.Add(new JRightPadded<TypeTree>(typeTree, afterSpace, Markers.Empty));
                    }

                    implements = new JContainer<TypeTree>(containerBefore, implementsList, Markers.Empty);
                }
            }
        }

        // Now merge constraint clauses into type parameters (after base list + primary constructor
        // so cursor is in correct position since constraints appear last in source text)
        if (typeParameters != null && node.ConstraintClauses.Count > 0)
        {
            typeParameters = MergeConstraintClauses(typeParameters, node.ConstraintClauses);
        }
        else if (node.TypeParameterList == null && node.ConstraintClauses.Count > 0)
        {
            // Non-generic type with where clauses — create a synthetic empty type parameter container
            // and merge constraints into it. Mark as implicit so the printer skips <>.
            typeParameters = new JContainer<TypeParameter>(Space.Empty, [],
                Markers.Build([new ImplicitTypeParameters(Tree.RandomId())]));
            typeParameters = MergeConstraintClauses(typeParameters, node.ConstraintClauses);
        }

        // Parse the body (check for semicolon-terminated records first)
        Block body;
        bool trailingSemicolon = false;

        // Types can end with semicolon instead of braces: record Person(string Name);  interface C;
        // Check if this is a semicolon-terminated type (semicolon present AND no open brace)
        if (node.SemicolonToken.Span.Length > 0 &&
            node.OpenBraceToken.Span.Length == 0)
        {
            // Semicolon-terminated type declaration (no braces)
            var semicolonPrefix = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;

            body = new Block(
                Tree.RandomId(),
                semicolonPrefix,
                Markers.Build([new Semicolon(Tree.RandomId())]),
                new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
                [],
                Space.Empty
            );
        }
        else
        {
            body = VisitClassBody(node);

            // Record types can have both a block body AND a trailing semicolon: `record C { };`
            if (node.SemicolonToken.Span.Length > 0)
            {
                _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
                _cursor = node.SemicolonToken.Span.End;
                trailingSemicolon = true;
            }
        }

        var classMarkers = trailingSemicolon
            ? Markers.Build([new Semicolon(Tree.RandomId())])
            : Markers.Empty;
        if (recordKeywordMarker != null)
        {
            classMarkers = classMarkers.Add(recordKeywordMarker);
        }

        // If there's a primary constructor, prepend it as the first statement in the body.
        // The MethodDeclaration already carries a PrimaryConstructor marker to identify it.
        if (primaryConstructorMethod != null)
        {
            var bodyStatements = new List<JRightPadded<Statement>>();
            bodyStatements.Add(new JRightPadded<Statement>(primaryConstructorMethod, Space.Empty, Markers.Empty));
            bodyStatements.AddRange(body.Statements);
            body = body.WithStatements(bodyStatements);
        }

        var classDecl = new ClassDeclaration(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            classMarkers,
            [],
            modifiers,
            kind,
            name,
            typeParameters,
            null, // PrimaryConstructor (stored in body instead)
            extends,
            implements,
            unionCases, // Permits: the types a union's value can be, as the subtypes of a Java sealed class are
            body,
            _typeMapping?.ClassType(node)
        );

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                classDecl
            );
        }

        return classDecl;
    }

    private Block VisitClassBody(TypeDeclarationSyntax node)
    {
        var prefix = ExtractSpaceBefore(node.OpenBraceToken);
        _cursor = node.OpenBraceToken.Span.End;

        var statements = new List<JRightPadded<Statement>>();
        foreach (var member in node.Members)
        {
            foreach (var d in ProcessGapDirectives(member.SpanStart))
                statements.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));
            var visited = Visit(member);
            if (visited is Statement s)
            {
                statements.Add(PadStatement(s));
            }
        }

        // Process trailing directives before close brace
        foreach (var d in ProcessGapDirectives(node.CloseBraceToken.SpanStart))
            statements.Add(new JRightPadded<Statement>(d, Space.Empty, Markers.Empty));

        var end = ExtractSpaceBefore(node.CloseBraceToken);
        _cursor = node.CloseBraceToken.Span.End;

        return new Block(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            statements,
            end
        );
    }

    private static ClassDeclaration.KindType MapClassKind(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.ClassKeyword => ClassDeclaration.KindType.Class,
            SyntaxKind.StructKeyword => ClassDeclaration.KindType.Class, // Struct uses Class kind + Struct marker
            SyntaxKind.InterfaceKeyword => ClassDeclaration.KindType.Interface,
            SyntaxKind.RecordKeyword => ClassDeclaration.KindType.Record,
            _ => ClassDeclaration.KindType.Class
        };
    }

    public override J VisitAttributeList(AttributeListSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip open bracket
        _cursor = node.OpenBracketToken.Span.End;

        // Parse target (e.g., assembly:, return:)
        JRightPadded<Identifier>? target = null;
        if (node.Target != null)
        {
            var targetPrefix = ExtractPrefix(node.Target);
            _cursor = node.Target.Identifier.Span.End;
            var targetId = new Identifier(
                Tree.RandomId(),
                targetPrefix,
                Markers.Empty,
                [],
                node.Target.Identifier.Text,
                null,
                null
            );
            var colonSpace = ExtractSpaceBefore(node.Target.ColonToken);
            _cursor = node.Target.ColonToken.Span.End;
            target = new JRightPadded<Identifier>(targetId, colonSpace, Markers.Empty);
        }

        // Parse attributes
        var attributes = new List<JRightPadded<Annotation>>();
        for (int i = 0; i < node.Attributes.Count; i++)
        {
            var attr = node.Attributes[i];
            var annotation = VisitAttribute(attr);

            Space afterSpace;
            if (i < node.Attributes.Count - 1)
            {
                var sep = node.Attributes.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
            }
            else
            {
                // Last attribute: capture space before closing bracket
                afterSpace = ExtractSpaceBefore(node.CloseBracketToken);
            }

            attributes.Add(new JRightPadded<Annotation>(annotation, afterSpace, Markers.Empty));
        }
        _cursor = node.CloseBracketToken.Span.End;

        return new AttributeList(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            target,
            attributes
        );
    }

    private new Annotation VisitAttribute(AttributeSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the attribute name (cast to NameTree since it's always a name reference)
        var annotationType = (NameTree)VisitType(node.Name)!;

        // Parse arguments if present
        JContainer<Expression>? arguments = null;
        if (node.ArgumentList != null)
        {
            var openParenSpace = ExtractSpaceBefore(node.ArgumentList.OpenParenToken);
            _cursor = node.ArgumentList.OpenParenToken.Span.End;

            var args = new List<JRightPadded<Expression>>();
            for (int i = 0; i < node.ArgumentList.Arguments.Count; i++)
            {
                var arg = node.ArgumentList.Arguments[i];
                Expression expr;

                if (arg.NameEquals != null)
                {
                    // Named argument with equals: b = c, which sets the attribute's property or field b
                    var argPrefix = ExtractSpaceBefore(arg.NameEquals.Name.Identifier);
                    _cursor = arg.NameEquals.Name.Identifier.Span.End;
                    var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(arg.NameEquals.Name) ?? (null, null);
                    var nameIdentifier = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [],
                        arg.NameEquals.Name.Identifier.Text, memberType, memberFieldType);
                    var eqSpace = ExtractSpaceBefore(arg.NameEquals.EqualsToken);
                    _cursor = arg.NameEquals.EqualsToken.Span.End;
                    var valueExpr = (Expression)Visit(arg.Expression)!;
                    expr = new Assignment(Tree.RandomId(), argPrefix, Markers.Empty,
                        nameIdentifier, new JLeftPadded<Expression>(eqSpace, valueExpr), memberType ?? memberFieldType?.Type);
                }
                else if (arg.NameColon != null)
                {
                    // Named argument with colon: error: true, which passes the constructor's parameter error
                    var argPrefix = ExtractSpaceBefore(arg.NameColon.Name.Identifier);
                    _cursor = arg.NameColon.Name.Identifier.Span.End;
                    var (parameterType, parameter) = _typeMapping?.TypeAndFieldType(arg.NameColon.Name) ?? (null, null);
                    var nameIdentifier = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [],
                        arg.NameColon.Name.Identifier.Text, parameterType ?? parameter?.Type, parameter);
                    var colonSpace = ExtractSpaceBefore(arg.NameColon.ColonToken);
                    _cursor = arg.NameColon.ColonToken.Span.End;
                    var valueExpr = (Expression)Visit(arg.Expression)!;
                    expr = new NamedExpression(Tree.RandomId(), argPrefix, Markers.Empty,
                        new JRightPadded<Identifier>(nameIdentifier, colonSpace, Markers.Empty), valueExpr);
                }
                else
                {
                    expr = (Expression)Visit(arg.Expression)!;
                }

                Space afterSpace;
                if (i < node.ArgumentList.Arguments.Count - 1)
                {
                    var sep = node.ArgumentList.Arguments.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(sep);
                    _cursor = sep.Span.End;
                }
                else
                {
                    // Last argument: capture space before closing paren
                    afterSpace = ExtractSpaceBefore(node.ArgumentList.CloseParenToken);
                }
                args.Add(new JRightPadded<Expression>(expr, afterSpace, Markers.Empty));
            }

            // When the argument list is empty but has content between parens (e.g. comments),
            // preserve it as a J.Empty element so it round-trips correctly.
            // This branch is mutually exclusive with the last-argument branch above:
            // ExtractSpaceBefore is idempotent w.r.t. cursor position, and _cursor is
            // advanced past CloseParenToken once after both branches.
            if (args.Count == 0)
            {
                var closeParenSpace = ExtractSpaceBefore(node.ArgumentList.CloseParenToken);
                if (!closeParenSpace.IsEmpty)
                {
                    args.Add(new JRightPadded<Expression>(
                        new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                        closeParenSpace,
                        Markers.Empty
                    ));
                }
            }
            _cursor = node.ArgumentList.CloseParenToken.Span.End;

            arguments = new JContainer<Expression>(openParenSpace, args, Markers.Empty);
        }

        // The attribute names its type. The constructor its arguments choose is a method it calls though it names none.
        return WithCalledMethod(new Annotation(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            annotationType!,
            arguments
        ), _typeMapping?.MethodType(node));
    }

    public override J VisitMethodDeclaration(MethodDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        var returnType = VisitType(node.ReturnType);

        // Parse explicit interface specifier if present (e.g., IFoo.Bar)
        JRightPadded<TypeTree>? explicitInterfaceSpec = null;
        if (node.ExplicitInterfaceSpecifier != null)
        {
            var ifaceType = (TypeTree)VisitType(node.ExplicitInterfaceSpecifier.Name)!;
            var dotSpace = ExtractSpaceBefore(node.ExplicitInterfaceSpecifier.DotToken);
            _cursor = node.ExplicitInterfaceSpecifier.DotToken.Span.End;
            explicitInterfaceSpec = new JRightPadded<TypeTree>(ifaceType, dotSpace, Markers.Empty);
        }

        // Parse the method name
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var name = new Identifier(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            [],
            node.Identifier.Text,
            _typeMapping?.MethodType(node),
            null
        );

        // Parse type parameters (e.g., <T, U>)
        JContainer<TypeParameter>? typeParameters = null;
        if (node.TypeParameterList != null)
        {
            typeParameters = ParseTypeParameterList(node.TypeParameterList);
        }

        // Parse parameters
        var paramsPrefix = ExtractSpaceBefore(node.ParameterList.OpenParenToken);
        _cursor = node.ParameterList.OpenParenToken.Span.End;

        var parameters = new List<JRightPadded<Statement>>();
        for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
        {
            var p = node.ParameterList.Parameters[i];
            var paramStatement = ConvertParameter(p);
            if (paramStatement is Statement stmt)
            {
                Space afterSpace = Space.Empty;
                if (i < node.ParameterList.Parameters.Count - 1)
                {
                    var separatorToken = node.ParameterList.Parameters.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(separatorToken);
                    _cursor = separatorToken.Span.End;
                }
                else
                {
                    afterSpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
                }
                parameters.Add(new JRightPadded<Statement>(stmt, afterSpace, Markers.Empty));
            }
        }

        // If no parameters, capture space inside empty parens (e.g., `ImportBmp( )`)
        if (parameters.Count == 0)
        {
            var emptySpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
            if (emptySpace != Space.Empty)
            {
                parameters.Add(new JRightPadded<Statement>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                    emptySpace, Markers.Empty));
            }
        }

        _cursor = node.ParameterList.CloseParenToken.Span.End;

        var paramsContainer = new JContainer<Statement>(
            paramsPrefix,
            parameters,
            Markers.Empty
        );

        // Merge constraint clauses into type parameters (constraints appear after params in source)
        if (typeParameters != null && node.ConstraintClauses.Count > 0)
        {
            typeParameters = MergeConstraintClauses(typeParameters, node.ConstraintClauses);
        }

        // Parse body (if present)
        Block? body = null;
        Markers methodMarkers2 = Markers.Empty;
        if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.ExpressionBody != null)
        {
            // Expression-bodied method: syntactic sugar for a single return statement
            body = BuildExpressionBodiedBlock(node.ExpressionBody, node.SemicolonToken);
        }
        else if (node.SemicolonToken != default)
        {
            // Abstract/interface/extern method
            body = SemicolonBody(node.SemicolonToken);
        }

        var methodMarkers = methodMarkers2;
        if (node.ExpressionBody != null)
            methodMarkers = methodMarkers.Add(new ExpressionBodied(Tree.RandomId()));

        var memberPrefix = attributeLists.Count > 0 ? declarationPrefix : prefix;
        var methodDeclPrefix = explicitInterfaceSpec != null ? Space.Empty : memberPrefix;
        var methodDecl = new MethodDeclaration(
            Tree.RandomId(),
            methodDeclPrefix,
            methodMarkers,
            [],
            modifiers,
            typeParameters,
            returnType,
            name,
            paramsContainer,
            [], // DimensionsAfterName
            null, // Throws
            body,
            null, // DefaultValue
            _typeMapping?.MethodType(node)
        );

        Statement result = explicitInterfaceSpec != null
            ? new ExplicitInterfaceMember(
                Tree.RandomId(),
                memberPrefix,
                Markers.Empty,
                explicitInterfaceSpec,
                methodDecl)
            : methodDecl;

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                result
            );
        }

        return result;
    }

    public override J VisitConstructorDeclaration(ConstructorDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Constructor has no return type

        // Parse name (class name)
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var name = new Identifier(Tree.RandomId(), namePrefix, Markers.Empty, [], node.Identifier.Text, _typeMapping?.MethodType(node), null);

        var paramsContainer = ParseParameterList(node.ParameterList);

        // Parse optional initializer: `: base(args)` or `: this(args)`
        // Stored as JLeftPadded<MethodInvocation> in defaultValue
        JLeftPadded<Expression>? defaultValue = null;
        if (node.Initializer != null)
        {
            var colonPrefix = ExtractSpaceBefore(node.Initializer.ColonToken);
            _cursor = node.Initializer.ColonToken.Span.End;

            var kwPrefix = ExtractSpaceBefore(node.Initializer.ThisOrBaseKeyword);
            _cursor = node.Initializer.ThisOrBaseKeyword.Span.End;
            var kwName = node.Initializer.ThisOrBaseKeyword.IsKind(SyntaxKind.BaseKeyword)
                ? "base" : "this";

            var arguments = ParseArgumentList(node.Initializer.ArgumentList);

            var initializerType = _typeMapping?.MethodType(node.Initializer);
            var initInvocation = new MethodInvocation(
                Tree.RandomId(), kwPrefix, Markers.Empty,
                null, // select
                new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], kwName, initializerType, null),
                null, // typeParameters
                arguments,
                initializerType
            );

            defaultValue = new JLeftPadded<Expression>(colonPrefix, initInvocation);
        }

        // Parse body or expression body
        Block? body = null;
        Markers methodMarkers = Markers.Empty;
        if (node.ExpressionBody != null)
        {
            body = BuildExpressionBodiedBlock(node.ExpressionBody, node.SemicolonToken);
            methodMarkers = Markers.Build([new ExpressionBodied(Tree.RandomId())]);
        }
        else if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.SemicolonToken != default)
        {
            // An extern constructor, as String's are: public extern String(char[]? value);
            body = SemicolonBody(node.SemicolonToken);
        }

        var ctorDecl = new MethodDeclaration(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            methodMarkers,
            [],
            modifiers,
            null, // TypeParameters
            null, // ReturnTypeExpression (constructors have none)
            name,
            paramsContainer,
            [], // DimensionsAfterName
            null, // Throws
            body,
            defaultValue,
            _typeMapping?.MethodType(node)
        );

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                ctorDecl
            );
        }

        return ctorDecl;
    }

    public override J VisitDestructorDeclaration(DestructorDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers (destructors can have extern)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse ~Name: tilde is part of the name, and the space before '~' is the name's prefix
        var tildePrefix = ExtractSpaceBefore(node.TildeToken);
        _cursor = node.TildeToken.Span.End;
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var name = new Identifier(Tree.RandomId(), tildePrefix, Markers.Empty,
            [],
            "~" + node.Identifier.Text, _typeMapping?.MethodType(node),
            null
            );

        var paramsContainer = ParseParameterList(node.ParameterList);

        // Parse body
        Block? body = null;
        Markers methodMarkers = Markers.Empty;
        if (node.ExpressionBody != null)
        {
            body = BuildExpressionBodiedBlock(node.ExpressionBody, node.SemicolonToken);
            methodMarkers = Markers.Build([new ExpressionBodied(Tree.RandomId())]);
        }
        else if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.SemicolonToken != default)
        {
            // An extern finalizer: extern ~Handle();
            body = SemicolonBody(node.SemicolonToken);
        }

        var destructor = new MethodDeclaration(
            Tree.RandomId(), attributeLists.Count > 0 ? declarationPrefix : prefix, methodMarkers,
            [], modifiers,
            null, // TypeParameters
            null, // ReturnTypeExpression (destructors have none)
            name, paramsContainer,
            [], // DimensionsAfterName
            null, // Throws
            body,
            null, // DefaultValue
            _typeMapping?.MethodType(node)
        );

        return WithAttributeLists(prefix, attributeLists, destructor);
    }

    public override J VisitDelegateDeclaration(DelegateDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // 'delegate' keyword — its before-space becomes the JLeftPadded.Before for return type
        var delegatePrefix = ExtractSpaceBefore(node.DelegateKeyword);
        _cursor = node.DelegateKeyword.Span.End;

        var returnType = VisitType(node.ReturnType)!;
        var returnTypePadded = new JLeftPadded<TypeTree>(delegatePrefix, returnType);

        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var identifier = new Identifier(Tree.RandomId(), namePrefix, Markers.Empty, [], node.Identifier.Text, _typeMapping?.ClassType(node), null);

        JContainer<TypeParameter>? typeParameters = null;
        if (node.TypeParameterList != null)
        {
            typeParameters = ParseTypeParameterList(node.TypeParameterList);
        }

        var paramsContainer = ParseParameterList(node.ParameterList);

        // Merge constraint clauses into type parameters (constraints appear after params in source)
        if (typeParameters != null && node.ConstraintClauses.Count > 0)
        {
            typeParameters = MergeConstraintClauses(typeParameters, node.ConstraintClauses);
        }

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new DelegateDeclaration(Tree.RandomId(), prefix, Markers.Empty,
            attributeLists, modifiers, returnTypePadded, identifier, typeParameters, paramsContainer);
    }

    public override J VisitEventDeclaration(EventDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // 'event' keyword — its before-space becomes the JLeftPadded.Before for type
        var eventPrefix = ExtractSpaceBefore(node.EventKeyword);
        _cursor = node.EventKeyword.Span.End;

        var typeExpr = VisitType(node.Type)!;
        var typePadded = new JLeftPadded<TypeTree>(eventPrefix, typeExpr);

        JRightPadded<TypeTree>? interfaceSpecifier = null;
        if (node.ExplicitInterfaceSpecifier != null)
        {
            var ifaceType = (TypeTree)VisitType(node.ExplicitInterfaceSpecifier.Name)!;
            var dotSpace = ExtractSpaceBefore(node.ExplicitInterfaceSpecifier.DotToken);
            _cursor = node.ExplicitInterfaceSpecifier.DotToken.Span.End;
            interfaceSpecifier = new JRightPadded<TypeTree>(ifaceType, dotSpace, Markers.Empty);
        }

        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var eventVarType = _typeMapping?.VariableType(node);
        var name = new Identifier(Tree.RandomId(), namePrefix, Markers.Empty, [], node.Identifier.Text, eventVarType?.Type, eventVarType);

        JContainer<Statement>? accessors = null;
        if (node.AccessorList != null)
        {
            var accessorListPrefix = ExtractSpaceBefore(node.AccessorList.OpenBraceToken);
            _cursor = node.AccessorList.OpenBraceToken.Span.End;

            var accessorStatements = new List<JRightPadded<Statement>>();
            for (int i = 0; i < node.AccessorList.Accessors.Count; i++)
            {
                var accessor = node.AccessorList.Accessors[i];
                var accessorDecl = VisitAccessorDeclaration(accessor);

                // Last accessor gets close-brace space as its right padding
                var afterSpace = i == node.AccessorList.Accessors.Count - 1
                    ? ExtractSpaceBefore(node.AccessorList.CloseBraceToken)
                    : Space.Empty;

                accessorStatements.Add(new JRightPadded<Statement>(accessorDecl, afterSpace, Markers.Empty));
            }

            _cursor = node.AccessorList.CloseBraceToken.Span.End;

            accessors = new JContainer<Statement>(accessorListPrefix, accessorStatements, Markers.Empty);
        }

        if (node.SemicolonToken != default && node.SemicolonToken.Span.Length > 0)
        {
            _cursor = node.SemicolonToken.Span.End;
        }

        return new EventDeclaration(Tree.RandomId(), prefix, Markers.Empty,
            attributeLists, modifiers, typePadded, interfaceSpecifier, name, accessors);
    }

    public override J VisitIndexerDeclaration(IndexerDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        var typeExpr = VisitType(node.Type)!;

        JRightPadded<TypeTree>? explicitInterfaceSpecifier = null;
        if (node.ExplicitInterfaceSpecifier != null)
        {
            var ifaceType = (TypeTree)VisitType(node.ExplicitInterfaceSpecifier.Name)!;
            var dotSpace = ExtractSpaceBefore(node.ExplicitInterfaceSpecifier.DotToken);
            _cursor = node.ExplicitInterfaceSpecifier.DotToken.Span.End;
            explicitInterfaceSpecifier = new JRightPadded<TypeTree>(ifaceType, dotSpace, Markers.Empty);
        }

        var thisPrefix = ExtractSpaceBefore(node.ThisKeyword);
        _cursor = node.ThisKeyword.Span.End;
        var property = _typeMapping?.VariableType(node);
        var indexer = (Expression)new Identifier(Tree.RandomId(), thisPrefix, Markers.Empty, [], "this", property?.Type, property);

        var bracketPrefix = ExtractSpaceBefore(node.ParameterList.OpenBracketToken);
        _cursor = node.ParameterList.OpenBracketToken.Span.End;

        var parameters = new List<JRightPadded<Expression>>();
        for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
        {
            var p = node.ParameterList.Parameters[i];
            var paramStatement = ConvertParameter(p);

            Space afterSpace = Space.Empty;
            if (i < node.ParameterList.Parameters.Count - 1)
            {
                var separatorToken = node.ParameterList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.ParameterList.CloseBracketToken);
            }
            Expression paramExpr = AsExpression(paramStatement);
            parameters.Add(new JRightPadded<Expression>(paramExpr, afterSpace, Markers.Empty));
        }
        _cursor = node.ParameterList.CloseBracketToken.Span.End;

        JLeftPadded<Expression>? expressionBody = null;
        Block? accessors = null;

        if (node.ExpressionBody != null)
        {
            var arrowSpace = ExtractSpaceBefore(node.ExpressionBody.ArrowToken);
            _cursor = node.ExpressionBody.ArrowToken.Span.End;
            var expr = (Expression)Visit(node.ExpressionBody.Expression)!;
            expressionBody = new JLeftPadded<Expression>(arrowSpace, expr);
            _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
        }
        else if (node.AccessorList != null)
        {
            accessors = VisitAccessorList(node.AccessorList);
        }

        var indexerDecl = new IndexerDeclaration(Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix, Markers.Empty,
            modifiers, typeExpr, explicitInterfaceSpecifier, indexer,
            new JContainer<Expression>(bracketPrefix, parameters, Markers.Empty),
            expressionBody, accessors);

        return WithAttributeLists(prefix, attributeLists, indexerDecl);
    }

    /// <summary>
    /// A declaration with the attribute lists before it, in an <see cref="AnnotatedStatement"/> that takes over
    /// <paramref name="prefix"/>, as a method's and a property's are. The declaration itself when it has none.
    /// </summary>
    private static Statement WithAttributeLists(Space prefix, List<AttributeList> attributeLists, Statement declaration) =>
        attributeLists.Count > 0
            ? new AnnotatedStatement(Tree.RandomId(), prefix, Markers.Empty, attributeLists, declaration)
            : declaration;

    public override J VisitOperatorDeclaration(OperatorDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        var returnType = VisitType(node.ReturnType)!;

        JRightPadded<TypeTree>? explicitInterfaceSpecifier = null;
        if (node.ExplicitInterfaceSpecifier != null)
        {
            var ifaceType = (TypeTree)VisitType(node.ExplicitInterfaceSpecifier.Name)!;
            var dotSpace = ExtractSpaceBefore(node.ExplicitInterfaceSpecifier.DotToken);
            _cursor = node.ExplicitInterfaceSpecifier.DotToken.Span.End;
            explicitInterfaceSpecifier = new JRightPadded<TypeTree>(ifaceType, dotSpace, Markers.Empty);
        }

        var operatorKeywordPrefix = ExtractSpaceBefore(node.OperatorKeyword);
        _cursor = node.OperatorKeyword.Span.End;
        var operatorKeyword = new Keyword(Tree.RandomId(), operatorKeywordPrefix, Markers.Empty, KeywordKind.Operator);

        Keyword? checkedKeyword = null;
        if (node.CheckedKeyword != default && node.CheckedKeyword.Span.Length > 0)
        {
            var checkedPrefix = ExtractSpaceBefore(node.CheckedKeyword);
            _cursor = node.CheckedKeyword.Span.End;
            checkedKeyword = new Keyword(Tree.RandomId(), checkedPrefix, Markers.Empty, KeywordKind.Checked);
        }

        var opTokenPrefix = ExtractSpaceBefore(node.OperatorToken);
        _cursor = node.OperatorToken.Span.End;
        var opKind = node.OperatorToken.Kind() switch
        {
            SyntaxKind.PlusToken => OperatorDeclaration.OperatorKind.Plus,
            SyntaxKind.MinusToken => OperatorDeclaration.OperatorKind.Minus,
            SyntaxKind.AsteriskToken => OperatorDeclaration.OperatorKind.Star,
            SyntaxKind.SlashToken => OperatorDeclaration.OperatorKind.Division,
            SyntaxKind.PercentToken => OperatorDeclaration.OperatorKind.Percent,
            SyntaxKind.ExclamationToken => OperatorDeclaration.OperatorKind.Bang,
            SyntaxKind.TildeToken => OperatorDeclaration.OperatorKind.Tilde,
            SyntaxKind.PlusPlusToken => OperatorDeclaration.OperatorKind.PlusPlus,
            SyntaxKind.MinusMinusToken => OperatorDeclaration.OperatorKind.MinusMinus,
            SyntaxKind.LessThanToken => OperatorDeclaration.OperatorKind.LessThan,
            SyntaxKind.GreaterThanToken => OperatorDeclaration.OperatorKind.GreaterThan,
            SyntaxKind.LessThanEqualsToken => OperatorDeclaration.OperatorKind.LessThanEquals,
            SyntaxKind.GreaterThanEqualsToken => OperatorDeclaration.OperatorKind.GreaterThanEquals,
            SyntaxKind.EqualsEqualsToken => OperatorDeclaration.OperatorKind.Equals,
            SyntaxKind.ExclamationEqualsToken => OperatorDeclaration.OperatorKind.NotEquals,
            SyntaxKind.AmpersandToken => OperatorDeclaration.OperatorKind.Ampersand,
            SyntaxKind.BarToken => OperatorDeclaration.OperatorKind.Bar,
            SyntaxKind.CaretToken => OperatorDeclaration.OperatorKind.Caret,
            SyntaxKind.TrueKeyword => OperatorDeclaration.OperatorKind.True,
            SyntaxKind.FalseKeyword => OperatorDeclaration.OperatorKind.False,
            SyntaxKind.LessThanLessThanToken => OperatorDeclaration.OperatorKind.LeftShift,
            SyntaxKind.GreaterThanGreaterThanToken => OperatorDeclaration.OperatorKind.RightShift,
            SyntaxKind.GreaterThanGreaterThanGreaterThanToken => OperatorDeclaration.OperatorKind.UnsignedRightShift,
            SyntaxKind.PlusEqualsToken => OperatorDeclaration.OperatorKind.PlusEquals,
            SyntaxKind.MinusEqualsToken => OperatorDeclaration.OperatorKind.MinusEquals,
            SyntaxKind.AsteriskEqualsToken => OperatorDeclaration.OperatorKind.StarEquals,
            SyntaxKind.SlashEqualsToken => OperatorDeclaration.OperatorKind.DivisionEquals,
            SyntaxKind.PercentEqualsToken => OperatorDeclaration.OperatorKind.PercentEquals,
            SyntaxKind.AmpersandEqualsToken => OperatorDeclaration.OperatorKind.AmpersandEquals,
            SyntaxKind.BarEqualsToken => OperatorDeclaration.OperatorKind.BarEquals,
            SyntaxKind.CaretEqualsToken => OperatorDeclaration.OperatorKind.CaretEquals,
            SyntaxKind.LessThanLessThanEqualsToken => OperatorDeclaration.OperatorKind.LeftShiftEquals,
            SyntaxKind.GreaterThanGreaterThanEqualsToken => OperatorDeclaration.OperatorKind.RightShiftEquals,
            SyntaxKind.GreaterThanGreaterThanGreaterThanEqualsToken => OperatorDeclaration.OperatorKind.UnsignedRightShiftEquals,
            _ => throw new InvalidOperationException($"Unsupported operator token: {node.OperatorToken.Kind()}")
        };
        var operatorToken = new JLeftPadded<OperatorDeclaration.OperatorKind>(opTokenPrefix, opKind);

        var paramsPrefix = ExtractSpaceBefore(node.ParameterList.OpenParenToken);
        _cursor = node.ParameterList.OpenParenToken.Span.End;

        var parameters = new List<JRightPadded<Expression>>();
        for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
        {
            var p = node.ParameterList.Parameters[i];
            var paramStatement = ConvertParameter(p);

            Space afterSpace = Space.Empty;
            if (i < node.ParameterList.Parameters.Count - 1)
            {
                var separatorToken = node.ParameterList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
            }
            Expression paramExpr = AsExpression(paramStatement);
            parameters.Add(new JRightPadded<Expression>(paramExpr, afterSpace, Markers.Empty));
        }
        _cursor = node.ParameterList.CloseParenToken.Span.End;

        Block body;
        if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.ExpressionBody != null)
        {
            // Expression-bodied operator: => expr;
            body = BuildExpressionBodiedBlock(node.ExpressionBody, node.SemicolonToken);
        }
        else
        {
            // An abstract operator, as in static abstract TSelf operator +(TSelf left, TSelf right);
            body = SemicolonBody(node.SemicolonToken);
        }

        var opMarkers = node.ExpressionBody != null
            ? Markers.Build([new ExpressionBodied(Tree.RandomId())])
            : Markers.Empty;

        return new OperatorDeclaration(Tree.RandomId(), prefix, opMarkers,
            attributeLists, modifiers, explicitInterfaceSpecifier, operatorKeyword, checkedKeyword,
            operatorToken, returnType, new JContainer<Expression>(paramsPrefix, parameters, Markers.Empty),
            body, _typeMapping?.MethodType(node));
    }

    public override J VisitConversionOperatorDeclaration(ConversionOperatorDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        var implicitExplicitPrefix = ExtractSpaceBefore(node.ImplicitOrExplicitKeyword);
        _cursor = node.ImplicitOrExplicitKeyword.Span.End;
        var conversionKind = node.ImplicitOrExplicitKeyword.IsKind(SyntaxKind.ImplicitKeyword)
            ? ConversionOperatorDeclaration.ExplicitImplicit.Implicit
            : ConversionOperatorDeclaration.ExplicitImplicit.Explicit;
        var kindPadded = new JLeftPadded<ConversionOperatorDeclaration.ExplicitImplicit>(implicitExplicitPrefix, conversionKind);

        // Parse explicit interface specifier if present (e.g., N.I.)
        JRightPadded<TypeTree>? interfaceSpecifier = null;
        if (node.ExplicitInterfaceSpecifier != null)
        {
            var ifaceType = (TypeTree)VisitType(node.ExplicitInterfaceSpecifier.Name)!;
            var dotSpace = ExtractSpaceBefore(node.ExplicitInterfaceSpecifier.DotToken);
            _cursor = node.ExplicitInterfaceSpecifier.DotToken.Span.End;
            interfaceSpecifier = new JRightPadded<TypeTree>(ifaceType, dotSpace, Markers.Empty);
        }

        // 'operator' keyword — its before-space becomes the JLeftPadded.Before for return type
        var operatorPrefix = ExtractSpaceBefore(node.OperatorKeyword);
        _cursor = node.OperatorKeyword.Span.End;

        var returnType = VisitType(node.Type)!;
        var returnTypePadded = new JLeftPadded<TypeTree>(operatorPrefix, returnType);

        var paramsPrefix = ExtractSpaceBefore(node.ParameterList.OpenParenToken);
        _cursor = node.ParameterList.OpenParenToken.Span.End;

        var parameters = new List<JRightPadded<Statement>>();
        for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
        {
            var p = node.ParameterList.Parameters[i];
            var paramStatement = ConvertParameter(p);

            Space afterSpace = Space.Empty;
            if (i < node.ParameterList.Parameters.Count - 1)
            {
                var separatorToken = node.ParameterList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
            }
            parameters.Add(new JRightPadded<Statement>(paramStatement, afterSpace, Markers.Empty));
        }
        _cursor = node.ParameterList.CloseParenToken.Span.End;

        JLeftPadded<Expression>? expressionBody = null;
        Block? body = null;

        if (node.ExpressionBody != null)
        {
            var arrowSpace = ExtractSpaceBefore(node.ExpressionBody.ArrowToken);
            _cursor = node.ExpressionBody.ArrowToken.Span.End;
            var expr = (Expression)Visit(node.ExpressionBody.Expression)!;
            expressionBody = new JLeftPadded<Expression>(arrowSpace, expr);
            _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
        }
        else if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.SemicolonToken != default && node.SemicolonToken.Span.Length > 0)
        {
            // An abstract conversion, as in static abstract explicit operator TSelf(int value);
            body = SemicolonBody(node.SemicolonToken);
        }

        var conversion = new ConversionOperatorDeclaration(Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix, Markers.Empty,
            modifiers, kindPadded, interfaceSpecifier, returnTypePadded,
            new JContainer<Statement>(paramsPrefix, parameters, Markers.Empty),
            expressionBody, body, _typeMapping?.MethodType(node));

        return WithAttributeLists(prefix, attributeLists, conversion);
    }

    public override J VisitPropertyDeclaration(PropertyDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the type
        var typeExpr = VisitType(node.Type);

        // Parse explicit interface specifier (e.g., `IFoo.` in `void IFoo.Bar()`)
        JRightPadded<TypeTree>? interfaceSpecifier = null;
        if (node.ExplicitInterfaceSpecifier != null)
        {
            var ifaceType = (TypeTree)VisitType(node.ExplicitInterfaceSpecifier.Name)!;
            var dotSpace = ExtractSpaceBefore(node.ExplicitInterfaceSpecifier.DotToken);
            _cursor = node.ExplicitInterfaceSpecifier.DotToken.Span.End;
            interfaceSpecifier = new JRightPadded<TypeTree>(ifaceType, dotSpace, Markers.Empty);
        }

        // Parse the property name
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var propVarType = _typeMapping?.VariableType(node);
        var name = new Identifier(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            [],
            node.Identifier.Text,
            propVarType?.Type,
            propVarType
        );

        // Parse either expression body or accessor list
        Block? accessors = null;
        JLeftPadded<Expression>? expressionBody = null;

        if (node.ExpressionBody != null)
        {
            // Expression body: public int X => 42;
            var arrowSpace = ExtractSpaceBefore(node.ExpressionBody.ArrowToken);
            _cursor = node.ExpressionBody.ArrowToken.Span.End;
            var expr = Visit(node.ExpressionBody.Expression);
            expressionBody = new JLeftPadded<Expression>(arrowSpace, (Expression)expr!);
        }
        else if (node.AccessorList != null)
        {
            accessors = VisitAccessorList(node.AccessorList);
        }

        // Parse initializer (e.g., `= 10` in `public int X { get; set; } = 10;`)
        JLeftPadded<Expression>? initializer = null;
        if (node.Initializer != null)
        {
            var equalsSpace = ExtractSpaceBefore(node.Initializer.EqualsToken);
            _cursor = node.Initializer.EqualsToken.Span.End;
            var initExpr = (Expression)Visit(node.Initializer.Value)!;
            initializer = new JLeftPadded<Expression>(equalsSpace, initExpr);
        }

        // Consume trailing semicolon if present (after initializer)
        if (node.SemicolonToken.Span.Length > 0)
        {
            _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
        }

        var propertyDecl = new PropertyDeclaration(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            Markers.Empty,
            [],
            modifiers,
            typeExpr!,
            interfaceSpecifier,
            name,
            accessors,
            expressionBody,
            initializer
        );

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                propertyDecl
            );
        }

        return propertyDecl;
    }

    private new Block VisitAccessorList(AccessorListSyntax node)
    {
        var prefix = ExtractSpaceBefore(node.OpenBraceToken);
        _cursor = node.OpenBraceToken.Span.End;

        var statements = new List<JRightPadded<Statement>>();
        foreach (var accessor in node.Accessors)
        {
            var accessorDecl = VisitAccessorDeclaration(accessor);
            statements.Add(new JRightPadded<Statement>(accessorDecl, Space.Empty, Markers.Empty));
        }

        var end = ExtractSpaceBefore(node.CloseBraceToken);
        _cursor = node.CloseBraceToken.Span.End;

        return new Block(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            statements,
            end
        );
    }

    private new AccessorDeclaration VisitAccessorDeclaration(AccessorDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        // Parse modifiers (like 'private' for private set)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the keyword (get/set/init)
        var keywordPrefix = ExtractSpaceBefore(node.Keyword);
        _cursor = node.Keyword.Span.End;
        var accessorKind = MapAccessorKind(node.Keyword.Kind());
        var kind = new JLeftPadded<AccessorKind>(keywordPrefix, accessorKind);

        // Parse body, expression body, or auto-implemented (semicolon only)
        Block? body = null;
        JLeftPadded<Expression>? expressionBody = null;
        var markers = Markers.Empty;

        if (node.ExpressionBody != null)
        {
            // Expression body: get => _x;
            var arrowSpace = ExtractSpaceBefore(node.ExpressionBody.ArrowToken);
            _cursor = node.ExpressionBody.ArrowToken.Span.End;
            var expr = Visit(node.ExpressionBody.Expression);
            expressionBody = new JLeftPadded<Expression>(arrowSpace, (Expression)expr!);

            var semicolonPrefix = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
            if (!semicolonPrefix.IsEmpty)
            {
                markers = Markers.Build([new SemicolonPrefix(Tree.RandomId(), semicolonPrefix)]);
            }
        }
        else if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.SemicolonToken != default)
        {
            // Auto-implemented accessor (e.g. "get;" or "get ;"). Roslyn has no node for the
            // implicit body; we model it as J.Empty so the whitespace between the keyword and
            // the trailing ';' has a home. ExpressionBody.Element being Empty is the signal to
            // the printer to emit ';' without '=>'.
            var emptyPrefix = ExtractSpaceBefore(node.SemicolonToken);
            _cursor = node.SemicolonToken.Span.End;
            expressionBody = new JLeftPadded<Expression>(
                Space.Empty,
                new Empty(Tree.RandomId(), emptyPrefix, Markers.Empty));
        }

        return new AccessorDeclaration(
            Tree.RandomId(),
            prefix,
            markers,
            attributeLists,
            modifiers,
            kind,
            body,
            expressionBody
        );
    }

    private static AccessorKind MapAccessorKind(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.GetKeyword => AccessorKind.Get,
            SyntaxKind.SetKeyword => AccessorKind.Set,
            SyntaxKind.InitKeyword => AccessorKind.Init,
            SyntaxKind.AddKeyword => AccessorKind.Add,
            SyntaxKind.RemoveKeyword => AccessorKind.Remove,
            _ => throw new InvalidOperationException($"Unknown accessor keyword: {kind}")
        };
    }

    private Statement ConvertParameter(ParameterSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists (e.g., [Obsolete] on a parameter)
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers (ref, out, params, etc.)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        TypeTree? typeExpr = null;
        if (node.Type != null)
        {
            typeExpr = VisitType(node.Type);
        }

        // Parse the parameter name. An extension block's receiver may have none: extension(int) { ... }
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        if (!node.Identifier.IsKind(SyntaxKind.None))
        {
            _cursor = node.Identifier.Span.End;
        }
        var paramVarType = _typeMapping?.VariableType(node);
        var name = new Identifier(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [],
            node.Identifier.Text,
            paramVarType?.Type,
            paramVarType
        );

        // Parse default value if present
        JLeftPadded<Expression>? initializer = null;
        if (node.Default != null)
        {
            var equalsPrefix = ExtractSpaceBefore(node.Default.EqualsToken);
            _cursor = node.Default.EqualsToken.Span.End;

            var initExpr = Visit(node.Default.Value);
            if (initExpr is Expression expr)
            {
                initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
            }
        }

        var namedVar = new NamedVariable(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            name,
            [],
            initializer,
            paramVarType
        );

        var varDecl = new VariableDeclarations(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            Markers.Empty,
            [],
            modifiers,
            typeExpr,
            null,
            [],
            [new JRightPadded<NamedVariable>(namedVar, Space.Empty, Markers.Empty)]
        );

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                varDecl
            );
        }

        return varDecl;
    }

    public override J VisitReturnStatement(ReturnStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.ReturnKeyword.Span.End;

        Expression? expression = null;
        if (node.Expression != null)
        {
            var expr = Visit(node.Expression);
            if (expr is Expression e)
            {
                expression = e;
            }
        }

        // Capture space before semicolon into _pendingSemicolonSpace
        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new Return(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            expression
        );
    }

    public override J VisitIfStatement(IfStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.IfKeyword.Span.End;

        // Parse condition with parentheses
        var conditionPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var condExpr = Visit(node.Condition);
        if (condExpr is not Expression condExpression)
        {
            throw new InvalidOperationException($"Expected Expression but got {condExpr?.GetType().Name}");
        }

        var conditionAfter = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var condition = new ControlParentheses<Expression>(
            Tree.RandomId(),
            conditionPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(condExpression, conditionAfter, Markers.Empty)
        );

        // Parse then part
        var thenStmt = Visit(node.Statement);
        if (thenStmt is not Statement thenStatement)
        {
            throw new InvalidOperationException($"Expected Statement but got {thenStmt?.GetType().Name}");
        }
        var thenPart = PadStatement(thenStatement);

        // Parse else part if present
        If.Else? elsePart = null;
        if (node.Else != null)
        {
            var elsePrefix = ExtractSpaceBefore(node.Else.ElseKeyword);
            _cursor = node.Else.ElseKeyword.Span.End;

            var elseStmt = Visit(node.Else.Statement);
            if (elseStmt is Statement elseStatement)
            {
                elsePart = new If.Else(
                    Tree.RandomId(),
                    elsePrefix,
                    Markers.Empty,
                    PadStatement(elseStatement)
                );
            }
        }

        return new If(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            condition,
            thenPart,
            elsePart
        );
    }

    public override J VisitSwitchStatement(SwitchStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.SwitchKeyword.Span.End;

        ControlParentheses<Expression> selector;

        // Modern switch with tuple expression: parens are zero-width (owned by the tuple)
        if (node.OpenParenToken.Span.Length == 0)
        {
            var selectorPrefix = ExtractPrefix(node.Expression);
            var selectorExpr = Visit(node.Expression);
            if (selectorExpr is not Expression selectorExpression)
                throw new InvalidOperationException($"Expected Expression but got {selectorExpr?.GetType().Name}");

            selector = new ControlParentheses<Expression>(
                Tree.RandomId(),
                selectorPrefix,
                Markers.Build([OmitParentheses.Instance]),
                new JRightPadded<Expression>(selectorExpression, Space.Empty, Markers.Empty)
            );
        }
        else
        {
            // Traditional switch with explicit parentheses
            var selectorPrefix = ExtractSpaceBefore(node.OpenParenToken);
            _cursor = node.OpenParenToken.Span.End;

            var selectorExpr = Visit(node.Expression);
            if (selectorExpr is not Expression selectorExpression)
                throw new InvalidOperationException($"Expected Expression but got {selectorExpr?.GetType().Name}");

            var selectorAfter = ExtractSpaceBefore(node.CloseParenToken);
            _cursor = node.CloseParenToken.Span.End;

            selector = new ControlParentheses<Expression>(
                Tree.RandomId(),
                selectorPrefix,
                Markers.Empty,
                new JRightPadded<Expression>(selectorExpression, selectorAfter, Markers.Empty)
            );
        }

        // Parse the switch body as a block containing cases
        var blockPrefix = ExtractSpaceBefore(node.OpenBraceToken);
        _cursor = node.OpenBraceToken.Span.End;

        var cases = new List<JRightPadded<Statement>>();
        foreach (var section in node.Sections)
        {
            // Each section may produce multiple Case elements (one per label)
            foreach (var caseStmt in VisitSwitchSection(section))
            {
                cases.Add(new JRightPadded<Statement>(caseStmt, Space.Empty, Markers.Empty));
            }
        }

        var blockEndPrefix = ExtractSpaceBefore(node.CloseBraceToken);
        _cursor = node.CloseBraceToken.Span.End;

        var casesBlock = new Block(
            Tree.RandomId(),
            blockPrefix,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty), // not static
            cases,
            blockEndPrefix
        );

        return new Switch(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            selector,
            casesBlock
        );
    }

    public override J VisitSwitchExpression(SwitchExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the governing expression (selector)
        var selectorExpr = Visit(node.GoverningExpression);
        if (selectorExpr is not Expression selector)
        {
            throw new InvalidOperationException($"Expected Expression but got {selectorExpr?.GetType().Name}");
        }

        // Space before 'switch' keyword (stored as right padding of expression)
        var selectorAfter = ExtractSpaceBefore(node.SwitchKeyword);
        _cursor = node.SwitchKeyword.Span.End;

        // Space before '{' (stored as JContainer prefix for arms)
        var armsPrefix = ExtractSpaceBefore(node.OpenBraceToken);
        _cursor = node.OpenBraceToken.Span.End;

        // Parse each arm as SwitchExpressionArm
        var arms = new List<JRightPadded<SwitchExpressionArm>>();
        for (int i = 0; i < node.Arms.Count; i++)
        {
            var arm = node.Arms[i];
            var armPrefix = ExtractPrefix(arm);

            // Parse the pattern — declaration patterns produce VariableDeclarations (Statement)
            // which get wrapped in StatementExpression for Pattern contexts
            var patternNode = (J)VisitPatternAsExpression(arm.Pattern);

            // Parse when clause if present
            JLeftPadded<Expression>? whenExpression = null;
            if (arm.WhenClause != null)
            {
                var whenPrefix = ExtractSpaceBefore(arm.WhenClause.WhenKeyword);
                _cursor = arm.WhenClause.WhenKeyword.Span.End;

                var condition = Visit(arm.WhenClause.Condition);
                if (condition is Expression condExpr)
                {
                    whenExpression = new JLeftPadded<Expression>(whenPrefix, condExpr);
                }
            }

            // Space before '=>' (stored as left padding of expression)
            var beforeArrow = ExtractSpaceBefore(arm.EqualsGreaterThanToken);
            _cursor = arm.EqualsGreaterThanToken.Span.End;

            // Parse the result expression
            var resultExpr = Visit(arm.Expression);
            if (resultExpr is not Expression result)
            {
                throw new InvalidOperationException($"Expected Expression but got {resultExpr?.GetType().Name}");
            }

            var switchArm = new SwitchExpressionArm(
                Tree.RandomId(),
                armPrefix,
                Markers.Empty,
                patternNode,
                whenExpression,
                new JLeftPadded<Expression>(beforeArrow, result)
            );

            // Handle comma separator
            Space armAfter;
            var armMarkers = Markers.Empty;
            if (i < node.Arms.Count - 1)
            {
                // Non-last arm: consume separator
                var comma = node.Arms.GetSeparator(i);
                armAfter = ExtractSpaceBefore(comma);
                _cursor = comma.Span.End;
            }
            else if (node.Arms.SeparatorCount > i)
            {
                // Last arm with trailing comma
                var comma = node.Arms.GetSeparator(i);
                armAfter = ExtractSpaceBefore(comma);
                _cursor = comma.Span.End;
                var suffix = ExtractSpaceBefore(node.CloseBraceToken);
                armMarkers = armMarkers.Add(new TrailingComma(Tree.RandomId(), suffix));
            }
            else
            {
                // Last arm - no trailing comma
                armAfter = ExtractSpaceBefore(node.CloseBraceToken);
            }

            arms.Add(new JRightPadded<SwitchExpressionArm>(switchArm, armAfter, armMarkers));
        }

        _cursor = node.CloseBraceToken.Span.End;

        return new SwitchExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(selector, selectorAfter, Markers.Empty),
            new JContainer<SwitchExpressionArm>(armsPrefix, arms, Markers.Empty)
        );
    }

    /// <summary>
    /// Parses a switch section, creating one J.Case per label.
    /// In C# fallthrough like "case 1: case 2: stmt;", each case keyword becomes a separate J.Case.
    /// Only the last Case in the sequence gets the statements.
    /// </summary>
    private new IEnumerable<Case> VisitSwitchSection(SwitchSectionSyntax node)
    {
        var labels = node.Labels;
        var labelCount = labels.Count;

        // Parse all labels FIRST (in order, so cursor progresses correctly)
        var parsedLabels = new List<(Space Prefix, J Label, Space AfterLabel, Expression? Guard)>();
        for (int i = 0; i < labelCount; i++)
        {
            var label = labels[i];
            var casePrefix = ExtractPrefix(label);
            var (labelJ, afterLabel, guard) = VisitSwitchLabel(label);
            parsedLabels.Add((casePrefix, labelJ, afterLabel, guard));
        }

        // Parse statements AFTER labels (cursor is now at the right position)
        var statements = new List<JRightPadded<Statement>>();
        foreach (var stmt in node.Statements)
        {
            var stmtJ = Visit(stmt);
            if (stmtJ is Statement statement)
            {
                statements.Add(PadStatement(statement));
            }
        }
        var statementsContainer = new JContainer<Statement>(Space.Empty, statements, Markers.Empty);
        var emptyStatements = new JContainer<Statement>(Space.Empty, new List<JRightPadded<Statement>>(), Markers.Empty);

        // Create one Case per label
        for (int i = 0; i < parsedLabels.Count; i++)
        {
            var (casePrefix, labelJ, afterLabel, guard) = parsedLabels[i];

            // Only the LAST label gets the statements
            var caseStatements = (i == parsedLabels.Count - 1) ? statementsContainer : emptyStatements;

            yield return new Case(
                Tree.RandomId(),
                casePrefix,
                Markers.Empty,
                CaseType.Statement,
                new JContainer<J>(Space.Empty, [new JRightPadded<J>(labelJ, afterLabel, Markers.Empty)], Markers.Empty),
                guard,
                caseStatements,
                null  // Body (for switch expressions)
            );
        }
    }

    /// <summary>
    /// Parses a switch label and returns the label J element, the space before the colon, and optional guard.
    /// The prefix before 'case'/'default' keyword is extracted separately in VisitSwitchSection.
    /// </summary>
    private (J Label, Space ColonPrefix, Expression? Guard) VisitSwitchLabel(SwitchLabelSyntax label)
    {
        if (label is CaseSwitchLabelSyntax caseLabel)
        {
            // case expr:
            _cursor = caseLabel.Keyword.Span.End;
            var valueExpr = Visit(caseLabel.Value);
            var colonPrefix = ExtractSpaceBefore(caseLabel.ColonToken);
            _cursor = caseLabel.ColonToken.Span.End;

            if (valueExpr is J valueJ)
            {
                return (valueJ, colonPrefix, null);
            }
            throw new InvalidOperationException($"Expected J but got {valueExpr?.GetType().Name}");
        }
        else if (label is DefaultSwitchLabelSyntax defaultLabel)
        {
            // default:
            _cursor = defaultLabel.Keyword.Span.End;
            var colonPrefix = ExtractSpaceBefore(defaultLabel.ColonToken);
            _cursor = defaultLabel.ColonToken.Span.End;

            // Return an Identifier for 'default' with empty prefix (prefix is on the Case)
            var defaultId = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                "default",
                null,
                null
            );
            return (defaultId, colonPrefix, null);
        }
        else if (label is CasePatternSwitchLabelSyntax patternLabel)
        {
            // case pattern when guard:
            _cursor = patternLabel.Keyword.Span.End;
            var pattern = Visit(patternLabel.Pattern);

            // Parse when clause if present
            Expression? guard = null;
            Space afterLabel;
            if (patternLabel.WhenClause != null)
            {
                // afterLabel = space before 'when' keyword (goes in label's After padding)
                afterLabel = ExtractPrefix(patternLabel.WhenClause);
                _cursor = patternLabel.WhenClause.WhenKeyword.Span.End;

                // Parse the guard condition - its prefix is space after 'when' keyword
                var condition = Visit(patternLabel.WhenClause.Condition);
                if (condition is Expression guardExpr)
                {
                    guard = guardExpr;
                }

                // Skip past colon (space before colon is discarded for simplicity)
                _cursor = patternLabel.ColonToken.Span.End;
            }
            else
            {
                // No guard: afterLabel = space before colon
                afterLabel = ExtractSpaceBefore(patternLabel.ColonToken);
                _cursor = patternLabel.ColonToken.Span.End;
            }

            if (pattern is J patternJ)
            {
                return (patternJ, afterLabel, guard);
            }
            throw new InvalidOperationException($"Expected J but got {pattern?.GetType().Name}");
        }

        throw new InvalidOperationException($"Unknown switch label type: {label.GetType().Name}");
    }

    /// <summary>
    /// Parses an is-pattern expression (e.g., obj is string s, obj is null, obj is int n and > 0).
    /// </summary>
    public override J VisitIsPatternExpression(IsPatternExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Visit the left-hand expression
        var expression = (Expression)Visit(node.Expression)!;

        // Space before "is" keyword
        var isPrefix = ExtractSpaceBefore(node.IsKeyword);
        _cursor = node.IsKeyword.Span.End;

        // Visit the right-hand pattern. Use VisitPatternAsExpression so declaration patterns
        // (which produce Statements) get wrapped, and parenthesized patterns (J.Parentheses<Expression>)
        // are accepted via the Expression-typed IsPattern.Pattern field.
        var pattern = VisitPatternAsExpression(node.Pattern);

        return new IsPattern(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            expression,
            new JLeftPadded<Expression>(isPrefix, pattern)
        );
    }

    /// <summary>
    /// Parses a declaration pattern (e.g., case int i:) as J.VariableDeclarations
    /// following Java's approach for type patterns.
    /// </summary>
    public override J VisitDeclarationPattern(DeclarationPatternSyntax node)
    {
        // Extract the prefix before the type and hoist it to the outer StatementExpression
        var declPrefix = ExtractPrefix(node);

        // Parse the type (e.g., int, string, MyClass)
        var typeExpr = VisitType(node.Type);

        // Handle the designation (variable name or discard)
        NamedVariable? namedVar = null;
        if (node.Designation is SingleVariableDesignationSyntax varDesignation)
        {
            // Regular type pattern: case int i:
            var namePrefix = ExtractSpaceBefore(varDesignation.Identifier);
            _cursor = varDesignation.Identifier.Span.End;
            var patternVarType = _typeMapping?.VariableType(varDesignation);
            var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], varDesignation.Identifier.Text, patternVarType?.Type, patternVarType);
            namedVar = new NamedVariable(Tree.RandomId(), namePrefix, Markers.Empty, name, [], null, patternVarType);
        }
        else if (node.Designation is DiscardDesignationSyntax discardDesignation)
        {
            // Type pattern with discard: case int _:
            var namePrefix = ExtractSpaceBefore(discardDesignation.UnderscoreToken);
            _cursor = discardDesignation.UnderscoreToken.Span.End;
            var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "_", _typeMapping?.PatternType(node), null);
            namedVar = new NamedVariable(Tree.RandomId(), namePrefix, Markers.Empty, name, [], null, null);
        }

        var variables = namedVar != null
            ? new List<JRightPadded<NamedVariable>> { new JRightPadded<NamedVariable>(namedVar, Space.Empty, Markers.Empty) }
            : new List<JRightPadded<NamedVariable>>();

        var varDecl = new VariableDeclarations(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [],           // Leading annotations
            [],           // Modifiers
            typeExpr,
            null,         // Varargs
            [],           // Dimensions before name
            variables
        );

        // Wrap in StatementExpression so it implements Pattern
        return new StatementExpression(
            Tree.RandomId(),
            declPrefix,
            Markers.Empty,
            varDecl
        );
    }

    /// <summary>
    /// Parses a var pattern (e.g., var x) as J.VariableDeclarations with 'var' as the type.
    /// </summary>
    public override J VisitVarPattern(VarPatternSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.VarKeyword.Span.End;

        if (node.Designation is ParenthesizedVariableDesignationSyntax)
        {
            var type = _typeMapping?.PatternType(node.Designation);
            return new DeclarationExpression(Tree.RandomId(), prefix, Markers.Empty,
                new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "var", type, null),
                ParseVariableDesignation(node.Designation, type));
        }

        // Create 'var' as the type
        var matchedType = _typeMapping?.PatternType(node) ?? _typeMapping?.PatternType(node.Designation);
        var varType = new Identifier(Tree.RandomId(), prefix, Markers.Empty, [], "var", matchedType, null);

        // Handle the designation (variable name or discard)
        NamedVariable? namedVar = null;
        if (node.Designation is SingleVariableDesignationSyntax varDesignation)
        {
            var namePrefix = ExtractSpaceBefore(varDesignation.Identifier);
            _cursor = varDesignation.Identifier.Span.End;
            var varPatternVarType = _typeMapping?.VariableType(varDesignation);
            var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], varDesignation.Identifier.Text, varPatternVarType?.Type, varPatternVarType);
            namedVar = new NamedVariable(Tree.RandomId(), namePrefix, Markers.Empty, name, [], null, varPatternVarType);
        }
        else if (node.Designation is DiscardDesignationSyntax discardDesignation)
        {
            var namePrefix = ExtractSpaceBefore(discardDesignation.UnderscoreToken);
            _cursor = discardDesignation.UnderscoreToken.Span.End;
            var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "_", matchedType, null);
            namedVar = new NamedVariable(Tree.RandomId(), namePrefix, Markers.Empty, name, [], null, null);
        }

        var variables = namedVar != null
            ? new List<JRightPadded<NamedVariable>> { new JRightPadded<NamedVariable>(namedVar, Space.Empty, Markers.Empty) }
            : new List<JRightPadded<NamedVariable>>();

        var varDecl = new VariableDeclarations(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [],
            [],
            varType,
            null,
            [],
            variables
        );

        // Wrap in StatementExpression so it implements Pattern
        return new StatementExpression(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            varDecl
        );
    }

    public override J VisitRelationalPattern(RelationalPatternSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the operator
        var operatorPrefix = ExtractSpaceBefore(node.OperatorToken);
        var operatorType = node.OperatorToken.Kind() switch
        {
            SyntaxKind.LessThanToken => RelationalPattern.Type.LessThan,
            SyntaxKind.LessThanEqualsToken => RelationalPattern.Type.LessThanOrEqual,
            SyntaxKind.GreaterThanToken => RelationalPattern.Type.GreaterThan,
            SyntaxKind.GreaterThanEqualsToken => RelationalPattern.Type.GreaterThanOrEqual,
            _ => throw new InvalidOperationException($"Unsupported operator '{node.OperatorToken}' in RelationalPattern")
        };
        _cursor = node.OperatorToken.Span.End;

        // Parse the value expression
        var value = Visit(node.Expression);
        if (value is not Expression valueExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {value?.GetType().Name}");
        }

        return new RelationalPattern(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JLeftPadded<RelationalPattern.Type>(operatorPrefix, operatorType),
            valueExpr
        );
    }

    public override J VisitConstantPattern(ConstantPatternSyntax node)
    {
        var prefix = ExtractPrefix(node);
        var value = (Expression)Visit(node.Expression)!;
        return new ConstantPattern(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            value
        );
    }

    public override J VisitDiscardPattern(DiscardPatternSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.UnderscoreToken.Span.End;
        return new DiscardPattern(Tree.RandomId(), prefix, Markers.Empty, _typeMapping?.PatternType(node));
    }

    public override J VisitTypePattern(TypePatternSyntax node)
    {
        // Type pattern is just a type check without variable binding: case int:
        // Return the type as a type expression
        return VisitType(node.Type) ?? throw new InvalidOperationException($"Unable to parse type in TypePattern: {node.Type}");
    }

    public override J VisitPredefinedType(PredefinedTypeSyntax node)
    {
        // PredefinedType for primitive types like int, string, bool, etc.
        return VisitType(node) ?? throw new InvalidOperationException($"Unable to parse PredefinedType: {node}");
    }

    public override J VisitBinaryPattern(BinaryPatternSyntax node)
    {
        var binaryPrefix = ExtractPrefix(node);

        // Parse the left pattern, wrapping non-Expression results in StatementExpression
        var leftJ = Visit(node.Left)!;
        Expression left = leftJ is Expression leftExpr
            ? leftExpr
            : AsExpression((Statement)leftJ);

        // Parse the operator — use CsBinary with And/Or which implements Pattern
        var operatorPrefix = ExtractSpaceBefore(node.OperatorToken);
        var operatorType = node.OperatorToken.Kind() switch
        {
            SyntaxKind.AndKeyword => CsBinary.OperatorType.And,
            SyntaxKind.OrKeyword => CsBinary.OperatorType.Or,
            _ => throw new InvalidOperationException($"Unsupported operator '{node.OperatorToken}' in BinaryPattern")
        };
        _cursor = node.OperatorToken.Span.End;

        // Parse the right pattern, wrapping non-Expression results in StatementExpression
        var rightJ = Visit(node.Right)!;
        Expression right = rightJ is Expression rightExpr
            ? rightExpr
            : AsExpression((Statement)rightJ);

        return new CsBinary(
            Tree.RandomId(),
            binaryPrefix,
            Markers.Empty,
            left,
            new JLeftPadded<CsBinary.OperatorType>(operatorPrefix, operatorType),
            right,
            JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean)
        );
    }

    public override J VisitUnaryPattern(UnaryPatternSyntax node)
    {
        // Unary pattern is 'not' followed by a pattern
        var prefix = ExtractPrefix(node);

        // Skip the 'not' keyword, capturing space before
        var operatorPrefix = ExtractSpaceBefore(node.OperatorToken);
        _cursor = node.OperatorToken.Span.End;

        // Parse the nested pattern
        var pattern = Visit(node.Pattern);
        Expression patternExpr;
        if (pattern is Expression expr)
        {
            patternExpr = expr;
        }
        else if (pattern is Statement stmt)
        {
            // Declaration patterns (e.g., "not Type name") produce VariableDeclarations
            // which is a Statement, not an Expression. Wrap in StatementExpression to bridge.
            patternExpr = AsExpression(stmt);
        }
        else
        {
            throw new InvalidOperationException($"Expected Expression or Statement but got {pattern?.GetType().Name}");
        }

        return new CsUnary(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JLeftPadded<CsUnary.OperatorKind>(operatorPrefix, CsUnary.OperatorKind.Not),
            patternExpr,
            JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean)
        );
    }

    public override J VisitParenthesizedPattern(ParenthesizedPatternSyntax node)
    {
        // Parenthesized pattern wraps another pattern in parentheses for grouping
        var prefix = ExtractPrefix(node);

        // Skip the opening paren
        _cursor = node.OpenParenToken.Span.End;

        // Parse the inner pattern — declaration patterns produce VariableDeclarations (Statement)
        var innerExpr = VisitPatternAsExpression(node.Pattern);

        // Capture space before closing paren
        var afterSpace = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        return new Parentheses<Expression>(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(innerExpr, afterSpace, Markers.Empty)
        );
    }

    public override J VisitRecursivePattern(RecursivePatternSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse optional type qualifier (e.g., "string" in "string { Length: > 5 }" or "Point" in "Point(x, y)")
        TypeTree? typeQualifier = null;
        if (node.Type != null)
        {
            typeQualifier = VisitType(node.Type);
        }

        // Check for positional pattern clause (deconstruction pattern)
        if (node.PositionalPatternClause != null)
        {
            var clause = node.PositionalPatternClause;
            var containerPrefix = ExtractSpaceBefore(clause.OpenParenToken);
            _cursor = clause.OpenParenToken.Span.End;

            var elements = new List<JRightPadded<J>>();
            for (var i = 0; i < clause.Subpatterns.Count; i++)
            {
                var subpatternSyntax = clause.Subpatterns[i];
                var subpattern = VisitPositionalSubpattern(subpatternSyntax);

                // Space after: comma space for non-last, space before ) for last
                Space afterSpace;
                if (i < clause.Subpatterns.SeparatorCount)
                {
                    var separator = clause.Subpatterns.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(separator);
                    _cursor = separator.Span.End;
                }
                else
                {
                    // Last element's After holds space before close paren
                    afterSpace = ExtractSpaceBefore(clause.CloseParenToken);
                }

                elements.Add(new JRightPadded<J>(subpattern, afterSpace, Markers.Empty));
            }

            if (elements.Count == 0 && ExtractSpaceBefore(clause.CloseParenToken) is { IsEmpty: false } inside)
            {
                elements.Add(new JRightPadded<J>(new Empty(Tree.RandomId(), inside, Markers.Empty), Space.Empty, Markers.Empty));
            }

            _cursor = clause.CloseParenToken.Span.End;
            var nested = new JContainer<J>(containerPrefix, elements, Markers.Empty);

            // Deconstructor is the type qualifier, or Empty for tuple patterns like (int x, int y)
            // For tuple patterns: Empty has Space.Empty prefix (DeconstructionPattern has the prefix)
            // For typed patterns: typeQualifier has its own prefix from VisitType
            Expression deconstructor = typeQualifier is Expression te
                ? te
                : new Empty(Tree.RandomId(), Space.Empty, Markers.Empty);

            var type = _typeMapping?.PatternType(node);
            if (node.PropertyPatternClause == null && node.Designation == null)
            {
                return new DeconstructionPattern(Tree.RandomId(), prefix, Markers.Empty, deconstructor, nested, type);
            }

            return new PositionalPattern(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new DeconstructionPattern(Tree.RandomId(), Space.Empty, Markers.Empty, deconstructor, nested, type),
                node.PropertyPatternClause != null
                    ? new PropertyPattern(Tree.RandomId(), Space.Empty, Markers.Empty, null, ParseSubpatterns(node.PropertyPatternClause))
                    : null,
                ParseDesignation(node.Designation, type)
            );
        }

        // Property pattern clause (e.g., "{ Length: > 5 }"); without one there is no such pattern, but handle gracefully
        var subpatterns = node.PropertyPatternClause != null
            ? ParseSubpatterns(node.PropertyPatternClause)
            : new JContainer<Expression>(Space.Empty, [], Markers.Empty);

        // Parse optional designation (variable name after the pattern, e.g., "{ } varBlock")
        Identifier? designation = null;
        if (node.Designation is SingleVariableDesignationSyntax varDesignation)
        {
            var desigPrefix = ExtractSpaceBefore(varDesignation.Identifier);
            _cursor = varDesignation.Identifier.Span.End;
            var desigVarType = _typeMapping?.VariableType(varDesignation);
            designation = new Identifier(
                Tree.RandomId(), desigPrefix, Markers.Empty,
                [],
                varDesignation.Identifier.Text, desigVarType?.Type,
                desigVarType
                );
        }
        else if (node.Designation is DiscardDesignationSyntax discard)
        {
            var discardPrefix = ExtractSpaceBefore(discard.UnderscoreToken);
            _cursor = discard.UnderscoreToken.Span.End;
            designation = new Identifier(Tree.RandomId(), discardPrefix, Markers.Empty, [], "_", _typeMapping?.PatternType(node), null);
        }

        return new PropertyPattern(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            typeQualifier,
            subpatterns,
            designation
        );
    }

    private JContainer<Expression> ParseSubpatterns(PropertyPatternClauseSyntax clause)
    {
        var containerPrefix = ExtractSpaceBefore(clause.OpenBraceToken);
        _cursor = clause.OpenBraceToken.Span.End;

        var elements = new List<JRightPadded<Expression>>();
        for (var i = 0; i < clause.Subpatterns.Count; i++)
        {
            var subpatternSyntax = clause.Subpatterns[i];
            var subpattern = VisitSubpattern(subpatternSyntax);

            Space afterSpace;
            var elemMarkers = Markers.Empty;
            if (i < clause.Subpatterns.Count - 1)
            {
                // Non-last element: consume separator
                var separator = clause.Subpatterns.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;
            }
            else if (clause.Subpatterns.SeparatorCount > i)
            {
                // Last element with trailing comma
                var separator = clause.Subpatterns.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;
                var suffix = ExtractSpaceBefore(clause.CloseBraceToken);
                elemMarkers = elemMarkers.Add(new TrailingComma(Tree.RandomId(), suffix));
            }
            else
            {
                // Last element without trailing comma
                afterSpace = ExtractSpaceBefore(clause.CloseBraceToken);
            }

            elements.Add(new JRightPadded<Expression>(subpattern, afterSpace, elemMarkers));
        }

        // For empty property patterns like { }, use J.Empty to hold whitespace before }
        if (elements.Count == 0)
        {
            var endSpace = ExtractSpaceBefore(clause.CloseBraceToken);
            elements.Add(new JRightPadded<Expression>(
                new Empty(Tree.RandomId(), endSpace, Markers.Empty), Space.Empty, Markers.Empty));
        }
        _cursor = clause.CloseBraceToken.Span.End;
        return new JContainer<Expression>(containerPrefix, elements, Markers.Empty);
    }

    private J VisitPositionalSubpattern(SubpatternSyntax node)
    {
        // A subpattern can name the component it tests, as in (X: 1, Y: 2)
        return node.NameColon != null || node.ExpressionColon != null ? VisitSubpattern(node) : Visit(node.Pattern)!;
    }

    private new NamedExpression VisitSubpattern(SubpatternSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the property name — either simple (NameColon) or extended property pattern (ExpressionColon)
        JRightPadded<Identifier> name;
        if (node.NameColon != null)
        {
            _cursor = node.NameColon.Name.Identifier.Span.End;
            // The property or field the subpattern tests, typed as a plain access to it is
            var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(node.NameColon.Name) ?? (null, null);
            var nameIdent = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                node.NameColon.Name.Identifier.Text,
                memberType ?? memberFieldType?.Type,
                memberFieldType
            );
            var colonSpace = ExtractSpaceBefore(node.NameColon.ColonToken);
            _cursor = node.NameColon.ColonToken.Span.End;
            name = new JRightPadded<Identifier>(nameIdent, colonSpace, Markers.Empty);
        }
        else if (node.ExpressionColon != null)
        {
            // Extended property pattern (C# 10+): e.g., `A.B.C: pattern`
            // Model the dotted expression as a single identifier name for now, typed as its last member
            var exprText = node.ExpressionColon.Expression.ToString();
            _cursor = node.ExpressionColon.Expression.Span.End;
            var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(node.ExpressionColon.Expression) ?? (null, null);
            var nameIdent = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                exprText,
                memberType ?? memberFieldType?.Type,
                memberFieldType
            );
            var colonSpace = ExtractSpaceBefore(node.ExpressionColon.ColonToken);
            _cursor = node.ExpressionColon.ColonToken.Span.End;
            name = new JRightPadded<Identifier>(nameIdent, colonSpace, Markers.Empty);
        }
        else
        {
            throw new InvalidOperationException(
                $"Subpattern without name or expression colon not supported [text: {node}]");
        }

        // Parse the pattern — declaration patterns produce VariableDeclarations (Statement),
        // which need wrapping in StatementExpression for Expression/Pattern contexts
        var patternExpr = VisitPatternAsExpression(node.Pattern);

        return new NamedExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            name,
            patternExpr
        );
    }

    public override J VisitWhileStatement(WhileStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.WhileKeyword.Span.End;

        // Parse condition with parentheses
        var conditionPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var condExpr = Visit(node.Condition);
        if (condExpr is not Expression condExpression)
        {
            throw new InvalidOperationException($"Expected Expression but got {condExpr?.GetType().Name}");
        }

        var conditionAfter = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var condition = new ControlParentheses<Expression>(
            Tree.RandomId(),
            conditionPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(condExpression, conditionAfter, Markers.Empty)
        );

        // Parse body
        var bodyStmt = Visit(node.Statement);
        if (bodyStmt is not Statement bodyStatement)
        {
            throw new InvalidOperationException($"Expected Statement but got {bodyStmt?.GetType().Name}");
        }

        return new WhileLoop(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            condition,
            PadStatement(bodyStatement)
        );
    }

    public override J VisitDoStatement(DoStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.DoKeyword.Span.End;

        // Parse body
        var bodyStmt = Visit(node.Statement);
        if (bodyStmt is not Statement bodyStatement)
        {
            throw new InvalidOperationException($"Expected Statement but got {bodyStmt?.GetType().Name}");
        }
        // Padded before the loop's own ';' takes the pending slot.
        var body = PadStatement(bodyStatement);

        // Parse 'while' keyword
        var whilePrefix = ExtractSpaceBefore(node.WhileKeyword);
        _cursor = node.WhileKeyword.Span.End;

        // Parse condition with parentheses
        var conditionPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var condExpr = Visit(node.Condition);
        if (condExpr is not Expression condExpression)
        {
            throw new InvalidOperationException($"Expected Expression but got {condExpr?.GetType().Name}");
        }

        var conditionAfter = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var condition = new ControlParentheses<Expression>(
            Tree.RandomId(),
            conditionPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(condExpression, conditionAfter, Markers.Empty)
        );

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new DoWhileLoop(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            body,
            new JLeftPadded<ControlParentheses<Expression>>(whilePrefix, condition)
        );
    }

    public override J VisitLabeledStatement(LabeledStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the label identifier
        var labelName = new Identifier(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [],
            node.Identifier.Text,
            null,
            null
        );
        _cursor = node.Identifier.Span.End;

        // Parse the colon — space before it becomes the right-padding
        var colonPrefix = ExtractSpaceBefore(node.ColonToken);
        _cursor = node.ColonToken.Span.End;

        var labelPadded = new JRightPadded<Identifier>(labelName, colonPrefix, Markers.Empty);

        // Parse the statement that follows the label
        var statement = (Statement)Visit(node.Statement)!;

        return new Label(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            labelPadded,
            statement
        );
    }

    public override J VisitUnsafeStatement(UnsafeStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.UnsafeKeyword.Span.End;
        var block = (Block)Visit(node.Block)!;
        return new UnsafeStatement(Tree.RandomId(), prefix, Markers.Empty, block);
    }

    public override J VisitFixedStatement(FixedStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.FixedKeyword.Span.End;

        // Parse control parentheses with variable declaration
        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var declaration = (VariableDeclarations)Visit(node.Declaration)!;

        var closeParenAfter = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var declarations = new ControlParentheses<VariableDeclarations>(
            Tree.RandomId(),
            openParenPrefix,
            Markers.Empty,
            new JRightPadded<VariableDeclarations>(declaration, closeParenAfter, Markers.Empty)
        );

        var statement = (Statement)Visit(node.Statement)!;
        Block fixedBlock;
        if (statement is Block b)
        {
            fixedBlock = b;
        }
        else
        {
            fixedBlock = new Block(Tree.RandomId(), Space.Empty,
                Markers.Empty.Add(new OmitBraces(Tree.RandomId())),
                JRightPadded<bool>.Build(false),
                [PadStatement(statement)], Space.Empty);
        }

        return new FixedStatement(Tree.RandomId(), prefix, Markers.Empty, declarations, fixedBlock);
    }

    public override J VisitExternAliasDirective(ExternAliasDirectiveSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.ExternKeyword.Span.End;

        var aliasPrefix = ExtractSpaceBefore(node.AliasKeyword);
        _cursor = node.AliasKeyword.Span.End;

        var identifierPrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;

        var identifier = new Identifier(Tree.RandomId(), identifierPrefix, Markers.Empty,
            [],
            node.Identifier.Text, null,
            null
            );

        // Capture space before semicolon into _pendingSemicolonSpace
        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new ExternAlias(Tree.RandomId(), prefix, Markers.Empty,
            new JLeftPadded<Identifier>(aliasPrefix, identifier));
    }

    public override J VisitInitializerExpression(InitializerExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.OpenBraceToken.Span.End;

        var elements = new List<JRightPadded<Expression>>();
        for (int i = 0; i < node.Expressions.Count; i++)
        {
            var expr = (Expression)Visit(node.Expressions[i])!;
            var afterSpace = Space.Empty;
            var elemMarkers = Markers.Empty;
            if (i < node.Expressions.Count - 1)
            {
                // Non-last element: consume separator
                var sep = node.Expressions.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
            }
            else if (node.Expressions.SeparatorCount > i)
            {
                // Last element with trailing comma
                var sep = node.Expressions.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
                var suffix = ExtractSpaceBefore(node.CloseBraceToken);
                elemMarkers = elemMarkers.Add(new TrailingComma(Tree.RandomId(), suffix));
            }
            else
            {
                // Last element without trailing comma
                afterSpace = ExtractSpaceBefore(node.CloseBraceToken);
            }

            elements.Add(new JRightPadded<Expression>(expr, afterSpace, elemMarkers));
        }

        if (node.Expressions.Count == 0)
        {
            // Empty initializer: { }
            // Use a sentinel Empty element to preserve the space before close brace
            var innerSpace = ExtractSpaceBefore(node.CloseBraceToken);
            elements.Add(new JRightPadded<Expression>(
                new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                innerSpace, Markers.Empty));
        }

        _cursor = node.CloseBraceToken.Span.End;

        var containerBefore = Space.Empty; // Space before { is in prefix
        return new InitializerExpression(Tree.RandomId(), prefix, Markers.Empty,
            new JContainer<Expression>(containerBefore, elements, Markers.Empty));
    }

    public override J VisitDefaultExpression(DefaultExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        // Parse parentheses and type: (T)
        var beforeParen = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var type = (TypeTree)VisitType(node.Type)!;

        var afterType = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var typeContainer = new JContainer<TypeTree>(
            beforeParen,
            [new JRightPadded<TypeTree>(type, afterType, Markers.Empty)],
            Markers.Empty
        );

        return new DefaultExpression(Tree.RandomId(), prefix, Markers.Empty, typeContainer);
    }

    // C# `lock` maps to J.Synchronized intentionally — do NOT replace with a Cs.LockStatement.
    // The Java-side Cs model has a Cs.LockStatement but it is unused; J.Synchronized is the
    // correct mapping because lock and synchronized have identical semantics and structure
    // (keyword + parenthesized expression + block), and using the J type means existing Java
    // recipes and visitors work on C# lock statements without any extra dispatch.
    public override J VisitLockStatement(LockStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.LockKeyword.Span.End;

        // Parse control parentheses: (expression)
        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var expression = Visit(node.Expression);
        if (expression is not Expression expr)
        {
            throw new InvalidOperationException($"Expected Expression but got {expression?.GetType().Name}");
        }

        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var controlParens = new ControlParentheses<Expression>(
            Tree.RandomId(),
            openParenPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(expr, closeParenPrefix, Markers.Empty)
        );

        // Parse body — C# allows a bare statement (no braces), wrap in Block if needed
        var body = Visit(node.Statement);
        Block block;
        if (body is Block b)
        {
            block = b;
        }
        else if (body is Statement stmt)
        {
            block = new Block(Tree.RandomId(), Space.Empty,
                Markers.Empty.Add(new OmitBraces(Tree.RandomId())),
                JRightPadded<bool>.Build(false),
                [PadStatement(stmt)], Space.Empty);
        }
        else
        {
            throw new InvalidOperationException($"Expected Block or Statement but got {body?.GetType().Name}");
        }

        return new Synchronized(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            controlParens,
            block
        );
    }

    public override J VisitYieldStatement(YieldStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.YieldKeyword.Span.End;

        // Determine the kind and extract space before "return"/"break"
        var keywordPrefix = ExtractSpaceBefore(node.ReturnOrBreakKeyword);
        _cursor = node.ReturnOrBreakKeyword.Span.End;

        var kind = node.ReturnOrBreakKeyword.IsKind(SyntaxKind.ReturnKeyword)
            ? KeywordKind.Return
            : KeywordKind.Break;

        var keyword = new Keyword(Tree.RandomId(), keywordPrefix, Markers.Empty, kind);

        // Parse optional expression (only for yield return)
        Expression? expression = null;
        if (node.Expression != null)
        {
            var expr = Visit(node.Expression);
            if (expr is not Expression e)
            {
                throw new InvalidOperationException($"Expected Expression but got {expr?.GetType().Name}");
            }
            expression = e;
        }

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new Yield(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            keyword,
            expression
        );
    }

    public override J VisitCheckedStatement(CheckedStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        var kind = node.Keyword.IsKind(SyntaxKind.CheckedKeyword) ? KeywordKind.Checked : KeywordKind.Unchecked;
        var keyword = new Keyword(Tree.RandomId(), Space.Empty, Markers.Empty, kind);

        var block = (Block)Visit(node.Block)!;

        return new CheckedStatement(Tree.RandomId(), prefix, Markers.Empty, keyword, block);
    }

    public override J VisitCheckedExpression(CheckedExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        var kind = node.Keyword.IsKind(SyntaxKind.CheckedKeyword) ? KeywordKind.Checked : KeywordKind.Unchecked;
        var keyword = new Keyword(Tree.RandomId(), Space.Empty, Markers.Empty, kind);

        // Parse the parenthesized expression
        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var expr = (Expression)Visit(node.Expression)!;

        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var controlParens = new ControlParentheses<Expression>(
            Tree.RandomId(),
            openParenPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(expr, closeParenPrefix, Markers.Empty)
        );

        return new CheckedExpression(Tree.RandomId(), prefix, Markers.Empty, keyword, controlParens);
    }

    public override J VisitRangeExpression(RangeExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse optional start expression
        JRightPadded<Expression>? start = null;
        if (node.LeftOperand != null)
        {
            var startExpr = (Expression)Visit(node.LeftOperand)!;
            var afterStart = ExtractSpaceBefore(node.OperatorToken);
            start = new JRightPadded<Expression>(startExpr, afterStart, Markers.Empty);
        }

        _cursor = node.OperatorToken.Span.End;

        // Parse optional end expression
        Expression? end = null;
        if (node.RightOperand != null)
        {
            end = (Expression)Visit(node.RightOperand)!;
        }

        return new RangeExpression(Tree.RandomId(), prefix, Markers.Empty, start, end);
    }

    public override J VisitStackAllocArrayCreationExpression(StackAllocArrayCreationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.StackAllocKeyword.Span.End;

        // Parse the array type as a J.NewArray (reusing VisitArrayCreationExpression logic)
        // The type is an ArrayTypeSyntax like "int[3]"
        var arrayPrefix = ExtractPrefix(node.Type);

        TypeTree? typeExpression = null;
        var dimensions = new List<ArrayDimension>();

        if (node.Type is ArrayTypeSyntax arrayType)
        {
            typeExpression = VisitType(arrayType.ElementType);

            foreach (var rankSpec in arrayType.RankSpecifiers)
            {
                var bracketPrefix = ExtractSpaceBefore(rankSpec.OpenBracketToken);
                _cursor = rankSpec.OpenBracketToken.Span.End;

                for (int i = 0; i < rankSpec.Sizes.Count; i++)
                {
                    var size = rankSpec.Sizes[i];
                    var dimPrefix = i == 0 ? bracketPrefix : ExtractPrefix(size);

                    if (size is OmittedArraySizeExpressionSyntax)
                    {
                        var afterSpace = ExtractSpaceBefore(rankSpec.CloseBracketToken);
                        dimensions.Add(new ArrayDimension(
                            Tree.RandomId(), dimPrefix, Markers.Empty,
                            new JRightPadded<Expression>(
                                new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                                afterSpace, Markers.Empty)));
                    }
                    else
                    {
                        var sizeExpr = (Expression)Visit(size)!;
                        Space afterSpace;
                        if (i < rankSpec.Sizes.Count - 1)
                        {
                            afterSpace = ExtractSpaceBefore(rankSpec.Sizes.GetSeparator(i));
                            _cursor = rankSpec.Sizes.GetSeparator(i).Span.End;
                        }
                        else
                        {
                            afterSpace = ExtractSpaceBefore(rankSpec.CloseBracketToken);
                        }
                        dimensions.Add(new ArrayDimension(
                            Tree.RandomId(), dimPrefix, Markers.Empty,
                            new JRightPadded<Expression>(sizeExpr, afterSpace, Markers.Empty)));
                    }
                }

                _cursor = rankSpec.CloseBracketToken.Span.End;
            }
        }

        // Parse optional initializer
        JContainer<Expression>? initializer = null;
        if (node.Initializer != null)
        {
            initializer = ParseArrayInitializer(node.Initializer);
        }

        var newArray = new NewArray(
            Tree.RandomId(), arrayPrefix, Markers.Empty,
            typeExpression, dimensions, initializer, _typeMapping?.TargetType(node));

        return new StackAllocExpression(Tree.RandomId(), prefix, Markers.Empty, newArray);
    }

    public override J VisitCollectionExpression(CollectionExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.OpenBracketToken.Span.End;

        var elements = new List<JRightPadded<Expression>>();
        for (var i = 0; i < node.Elements.Count; i++)
        {
            var element = node.Elements[i];
            Expression expr;
            if (element is ExpressionElementSyntax exprElem)
            {
                expr = (Expression)Visit(exprElem.Expression)!;
            }
            else
            {
                expr = (Expression)Visit(element)!;
            }

            Space afterSpace;
            var elemMarkers = Markers.Empty;
            var isLast = i == node.Elements.Count - 1;
            if (!isLast && i < node.Elements.SeparatorCount)
            {
                // Non-last element with comma separator
                var separator = node.Elements.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;
            }
            else if (isLast && i < node.Elements.SeparatorCount)
            {
                // Last element with trailing comma
                var separator = node.Elements.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;
                var suffix = ExtractSpaceBefore(node.CloseBracketToken);
                elemMarkers = elemMarkers.Add(new TrailingComma(Tree.RandomId(), suffix));
            }
            else
            {
                // Last element without trailing comma
                afterSpace = ExtractSpaceBefore(node.CloseBracketToken);
            }

            elements.Add(new JRightPadded<Expression>(expr, afterSpace, elemMarkers));
        }

        // For empty collections with interior content (e.g., comments between [ and ]),
        // capture the interior space as an Empty element so it's preserved
        if (elements.Count == 0)
        {
            var innerSpace = ExtractSpaceBefore(node.CloseBracketToken);
            if (innerSpace != Space.Empty)
            {
                elements.Add(new JRightPadded<Expression>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                    innerSpace, Markers.Empty));
            }
        }

        _cursor = node.CloseBracketToken.Span.End;

        return new CollectionExpression(Tree.RandomId(), prefix, Markers.Empty, elements, _typeMapping?.TargetType(node));
    }

    public override J VisitForStatement(ForStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.ForKeyword.Span.End;

        // Parse open paren
        var controlPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        // Parse initializers
        var init = new List<JRightPadded<Statement>>();
        if (node.Declaration != null)
        {
            var declPrefix = ExtractPrefix(node.Declaration);
            var modifiers = new List<Modifier>();
            var typeExpr = VisitDeclarationType(node.Declaration.Type, modifiers);
            var variables = new List<JRightPadded<NamedVariable>>();

            for (int i = 0; i < node.Declaration.Variables.Count; i++)
            {
                var v = node.Declaration.Variables[i];
                var varPrefix = ExtractPrefix(v);

                var namePrefix = ExtractSpaceBefore(v.Identifier);
                _cursor = v.Identifier.Span.End;
                var forLoopVarType = _typeMapping?.VariableType(v);
                var name = new Identifier(Tree.RandomId(), namePrefix, Markers.Empty, [], v.Identifier.Text, forLoopVarType?.Type, forLoopVarType);

                JLeftPadded<Expression>? initializer = null;
                if (v.Initializer != null)
                {
                    var equalsPrefix = ExtractSpaceBefore(v.Initializer.EqualsToken);
                    _cursor = v.Initializer.EqualsToken.Span.End;
                    var initExpr = Visit(v.Initializer.Value);
                    if (initExpr is Expression expr)
                    {
                        initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
                    }
                }

                var namedVar = new NamedVariable(Tree.RandomId(), varPrefix, Markers.Empty, name, [], initializer, _typeMapping?.VariableType(v));

                Space afterSpace = Space.Empty;
                if (i < node.Declaration.Variables.Count - 1)
                {
                    var sep = node.Declaration.Variables.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(sep);
                    _cursor = sep.Span.End;
                }

                variables.Add(new JRightPadded<NamedVariable>(namedVar, afterSpace, Markers.Empty));
            }

            var varDecl = new VariableDeclarations(Tree.RandomId(), declPrefix, Markers.Empty, [], modifiers, typeExpr, null, [], variables);
            init.Add(new JRightPadded<Statement>(varDecl, Space.Empty, Markers.Empty));
        }
        else
        {
            // Parse initializer expressions
            for (int i = 0; i < node.Initializers.Count; i++)
            {
                var initNode = node.Initializers[i];
                var initExpr = Visit(initNode);
                if (initExpr is Expression expr)
                {
                    var exprStmt = new ExpressionStatement(Tree.RandomId(), expr);
                    Space afterSpace = Space.Empty;
                    if (i < node.Initializers.Count - 1)
                    {
                        var sep = node.Initializers.GetSeparator(i);
                        afterSpace = ExtractSpaceBefore(sep);
                        _cursor = sep.Span.End;
                    }
                    init.Add(new JRightPadded<Statement>(exprStmt, afterSpace, Markers.Empty));
                }
            }
        }

        // First semicolon
        var firstSemiPrefix = ExtractSpaceBefore(node.FirstSemicolonToken);
        _cursor = node.FirstSemicolonToken.Span.End;

        if (init.Count == 0)
        {
            var empty = new Empty(Tree.RandomId(), firstSemiPrefix, Markers.Empty);
            init.Add(new JRightPadded<Statement>(empty, Space.Empty, Markers.Empty));
        }
        else
        {
            init[^1] = init[^1].WithAfter(firstSemiPrefix);
        }

        // Parse condition
        Expression? condExpr = null;
        if (node.Condition != null)
        {
            var visited = Visit(node.Condition);
            if (visited is Expression e) condExpr = e;
        }
        condExpr ??= new Empty(Tree.RandomId(), Space.Empty, Markers.Empty);

        // Second semicolon
        var secondSemiPrefix = ExtractSpaceBefore(node.SecondSemicolonToken);
        _cursor = node.SecondSemicolonToken.Span.End;

        // Parse incrementors
        var update = new List<JRightPadded<Statement>>();
        if (node.Incrementors.Count == 0)
        {
            // No incrementors - create an Empty statement with any trailing space in its prefix
            var emptyPrefix = ExtractSpaceBefore(node.CloseParenToken);
            var empty = new Empty(Tree.RandomId(), emptyPrefix, Markers.Empty);
            update.Add(new JRightPadded<Statement>(empty, Space.Empty, Markers.Empty));
        }
        else
        {
            for (int i = 0; i < node.Incrementors.Count; i++)
            {
                var incNode = node.Incrementors[i];
                var incExpr = Visit(incNode);
                if (incExpr is Expression expr)
                {
                    var exprStmt = new ExpressionStatement(Tree.RandomId(), expr);
                    Space afterSpace;
                    if (i < node.Incrementors.Count - 1)
                    {
                        var sep = node.Incrementors.GetSeparator(i);
                        afterSpace = ExtractSpaceBefore(sep);
                        _cursor = sep.Span.End;
                    }
                    else
                    {
                        // Last incrementor: capture space before close paren
                        afterSpace = ExtractSpaceBefore(node.CloseParenToken);
                    }
                    update.Add(new JRightPadded<Statement>(exprStmt, afterSpace, Markers.Empty));
                }
            }
        }

        // Close paren
        _cursor = node.CloseParenToken.Span.End;

        var control = new ForLoop.Control(
            Tree.RandomId(),
            controlPrefix,
            Markers.Empty,
            init,
            new JRightPadded<Expression>(condExpr, secondSemiPrefix, Markers.Empty),
            update
        );

        // Parse body
        var bodyStmt = Visit(node.Statement);
        if (bodyStmt is not Statement bodyStatement)
        {
            throw new InvalidOperationException($"Expected Statement but got {bodyStmt?.GetType().Name}");
        }

        return new ForLoop(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            control,
            PadStatement(bodyStatement)
        );
    }

    public override J VisitForEachStatement(ForEachStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Handle 'await foreach'
        var hasAwait = node.AwaitKeyword != default;
        Space awaitSuffix = Space.Empty;
        if (hasAwait)
        {
            _cursor = node.AwaitKeyword.Span.End;
            awaitSuffix = ExtractSpaceBefore(node.ForEachKeyword);
        }

        _cursor = node.ForEachKeyword.Span.End;

        // Parse open paren
        var controlPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        // Parse variable declaration
        var modifiers = new List<Modifier>();
        var typeExpr = VisitDeclarationType(node.Type, modifiers);
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var foreachVarType = _typeMapping?.VariableType(node);
        var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], node.Identifier.Text, foreachVarType?.Type, foreachVarType);
        var namedVar = new NamedVariable(Tree.RandomId(), namePrefix, Markers.Empty, name, [], null, _typeMapping?.VariableType(node));
        var varDecl = new VariableDeclarations(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [], modifiers, typeExpr, null, [],
            [new JRightPadded<NamedVariable>(namedVar, Space.Empty, Markers.Empty)]
        );

        // Parse 'in' keyword
        var inPrefix = ExtractSpaceBefore(node.InKeyword);
        _cursor = node.InKeyword.Span.End;

        // Parse iterable expression
        var iterableExpr = Visit(node.Expression);
        if (iterableExpr is not Expression iterable)
        {
            throw new InvalidOperationException($"Expected Expression but got {iterableExpr?.GetType().Name}");
        }

        // Close paren
        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var control = new ForEachLoop.Control(
            Tree.RandomId(),
            controlPrefix,
            Markers.Empty,
            new JRightPadded<VariableDeclarations>(varDecl, inPrefix, Markers.Empty),
            new JRightPadded<Expression>(iterable, closeParenPrefix, Markers.Empty)
        );

        // Parse body
        var bodyStmt = Visit(node.Statement);
        if (bodyStmt is not Statement bodyStatement)
        {
            throw new InvalidOperationException($"Expected Statement but got {bodyStmt?.GetType().Name}");
        }

        var forEachLoop = new ForEachLoop(
            Tree.RandomId(),
            hasAwait ? Space.Empty : prefix,
            Markers.Empty,
            control,
            PadStatement(bodyStatement)
        );

        if (hasAwait)
        {
            return new AwaitExpression(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new StatementExpression(Tree.RandomId(), awaitSuffix, Markers.Empty, forEachLoop),
                null
            );
        }

        return forEachLoop;
    }

    public override J VisitTryStatement(TryStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.TryKeyword.Span.End;

        // Parse try body
        var body = (Block)VisitBlock(node.Block);

        // Parse catch clauses
        var catches = new List<Try.Catch>();
        foreach (var catchClause in node.Catches)
        {
            var catchPrefix = ExtractSpaceBefore(catchClause.CatchKeyword);
            _cursor = catchClause.CatchKeyword.Span.End;

            ControlParentheses<VariableDeclarations> parameter;
            if (catchClause.Declaration != null)
            {
                var parenPrefix = ExtractSpaceBefore(catchClause.Declaration.OpenParenToken);
                _cursor = catchClause.Declaration.OpenParenToken.Span.End;

                var typeExpr = VisitType(catchClause.Declaration.Type);

                Identifier? exName = null;
                if (catchClause.Declaration.Identifier != default)
                {
                    var exNamePrefix = ExtractSpaceBefore(catchClause.Declaration.Identifier);
                    _cursor = catchClause.Declaration.Identifier.Span.End;
                    var catchVarType = _typeMapping?.VariableType(catchClause.Declaration);
                    exName = new Identifier(Tree.RandomId(), exNamePrefix, Markers.Empty, [], catchClause.Declaration.Identifier.Text, catchVarType?.Type, catchVarType);
                }

                var closeParenPrefix = ExtractSpaceBefore(catchClause.Declaration.CloseParenToken);
                _cursor = catchClause.Declaration.CloseParenToken.Span.End;

                // Parse when clause if present — stored on the NamedVariable initializer
                JLeftPadded<Expression>? whenInitializer = catchClause.Filter != null
                    ? ParseWhenClause(catchClause.Filter)
                    : null;

                IList<JRightPadded<NamedVariable>> variables;
                if (exName != null)
                {
                    variables = [new JRightPadded<NamedVariable>(new NamedVariable(Tree.RandomId(), exName.Prefix, Markers.Empty, exName.WithPrefix(Space.Empty), [], whenInitializer, _typeMapping?.VariableType(catchClause.Declaration!)), Space.Empty, Markers.Empty)];
                }
                else if (whenInitializer != null)
                {
                    // Type-only catch with when clause: create a NamedVariable with empty name to hold the when clause
                    var emptyName = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "", null, null);
                    variables = [new JRightPadded<NamedVariable>(new NamedVariable(Tree.RandomId(), Space.Empty, Markers.Empty, emptyName, [], whenInitializer, null), Space.Empty, Markers.Empty)];
                }
                else
                {
                    variables = [];
                }

                var varDecl = new VariableDeclarations(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Empty,
                    [], [], typeExpr, null, [],
                    variables
                );

                parameter = new ControlParentheses<VariableDeclarations>(
                    Tree.RandomId(),
                    parenPrefix,
                    Markers.Empty,
                    new JRightPadded<VariableDeclarations>(varDecl, closeParenPrefix, Markers.Empty)
                );
            }
            else
            {
                // Catch-all without declaration
                // Parse when clause if present
                JLeftPadded<Expression>? whenInitializer = catchClause.Filter != null
                    ? ParseWhenClause(catchClause.Filter)
                    : null;

                IList<JRightPadded<NamedVariable>> variables;
                if (whenInitializer != null)
                {
                    // Bare catch with when clause: create a NamedVariable with empty name to hold the when clause
                    var emptyName = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "", null, null);
                    variables = [new JRightPadded<NamedVariable>(new NamedVariable(Tree.RandomId(), Space.Empty, Markers.Empty, emptyName, [], whenInitializer, null), Space.Empty, Markers.Empty)];
                }
                else
                {
                    variables = [];
                }
                var emptyVarDecl = new VariableDeclarations(
                    Tree.RandomId(), Space.Empty, Markers.Empty, [], [], null, null, [], variables
                );
                parameter = new ControlParentheses<VariableDeclarations>(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Empty,
                    new JRightPadded<VariableDeclarations>(emptyVarDecl, Space.Empty, Markers.Empty)
                );
            }

            var catchBody = (Block)VisitBlock(catchClause.Block);

            catches.Add(new Try.Catch(
                Tree.RandomId(),
                catchPrefix,
                Markers.Empty,
                parameter,
                catchBody
            ));
        }

        // Parse finally clause if present
        JLeftPadded<Block>? finallyBlock = null;
        if (node.Finally != null)
        {
            var finallyPrefix = ExtractSpaceBefore(node.Finally.FinallyKeyword);
            _cursor = node.Finally.FinallyKeyword.Span.End;
            var finallyBody = (Block)VisitBlock(node.Finally.Block);
            finallyBlock = new JLeftPadded<Block>(finallyPrefix, finallyBody);
        }

        return new Try(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            null,
            body,
            catches,
            finallyBlock
        );
    }

    private JLeftPadded<Expression> ParseWhenClause(CatchFilterClauseSyntax filter)
    {
        var whenPrefix = ExtractSpaceBefore(filter.WhenKeyword);
        _cursor = filter.WhenKeyword.Span.End;
        var openParenPrefix = ExtractSpaceBefore(filter.OpenParenToken);
        _cursor = filter.OpenParenToken.Span.End;
        var filterExpr = (Expression)Visit(filter.FilterExpression)!;
        var closeParenPrefix = ExtractSpaceBefore(filter.CloseParenToken);
        _cursor = filter.CloseParenToken.Span.End;
        var controlParens = new ControlParentheses<Expression>(
            Tree.RandomId(), openParenPrefix, Markers.Empty,
            new JRightPadded<Expression>(filterExpr, closeParenPrefix, Markers.Empty));
        var whenClause = new WhenClause(Tree.RandomId(), Space.Empty, Markers.Empty, controlParens);
        return new JLeftPadded<Expression>(whenPrefix, whenClause);
    }

    public override J VisitThrowStatement(ThrowStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.ThrowKeyword.Span.End;

        Expression exception;
        if (node.Expression != null)
        {
            var expr = Visit(node.Expression);
            if (expr is not Expression e)
            {
                throw new InvalidOperationException($"Expected Expression but got {expr?.GetType().Name}");
            }
            exception = e;
        }
        else
        {
            // Re-throw (just 'throw;')
            exception = new Empty(Tree.RandomId(), Space.Empty, Markers.Empty);
        }

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new Throw(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            exception
        );
    }

    public override J VisitRefExpression(RefExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.RefKeyword.Span.End;

        var expr = Visit(node.Expression);
        if (expr is not Expression e)
        {
            throw new InvalidOperationException($"Expected Expression but got {expr?.GetType().Name}");
        }

        return new RefExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            RefKind.Ref,
            e
        );
    }

    public override J VisitThrowExpression(ThrowExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.ThrowKeyword.Span.End;

        var expr = Visit(node.Expression);
        if (expr is not Expression e)
        {
            throw new InvalidOperationException($"Expected Expression but got {expr?.GetType().Name}");
        }

        var throwStatement = new Throw(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            e
        );

        return new StatementExpression(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            throwStatement
        );
    }

    public override J VisitTypeOfExpression(TypeOfExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        return new TypeOf(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            ParseParenthesizedType(node.OpenParenToken, node.Type, node.CloseParenToken),
            _typeMapping?.Type(node)
        );
    }

    private ControlParentheses<TypeTree> ParseParenthesizedType(SyntaxToken openParen, TypeSyntax typeSyntax, SyntaxToken closeParen)
    {
        var openParenPrefix = ExtractSpaceBefore(openParen);
        _cursor = openParen.Span.End;

        if (VisitType(typeSyntax) is not { } type)
        {
            throw new InvalidOperationException($"Expected TypeTree for {Truncate(typeSyntax.ToString())}");
        }

        var closeParenPrefix = ExtractSpaceBefore(closeParen);
        _cursor = closeParen.Span.End;

        return new ControlParentheses<TypeTree>(
            Tree.RandomId(),
            openParenPrefix,
            Markers.Empty,
            new JRightPadded<TypeTree>(type, closeParenPrefix, Markers.Empty)
        );
    }

    public override J VisitRefValueExpression(RefValueExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var expr = (Expression)Visit(node.Expression)!;
        var commaSpace = ExtractSpaceBefore(node.Comma);
        _cursor = node.Comma.Span.End;

        var typeExpr = (Expression)VisitType(node.Type)!;
        var closeParenSpace = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var args = new JContainer<Expression>(openParenPrefix, [
            new JRightPadded<Expression>(expr, commaSpace, Markers.Empty),
            new JRightPadded<Expression>(typeExpr, closeParenSpace, Markers.Empty)
        ], Markers.Empty);

        var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "__refvalue", null, null);
        return new MethodInvocation(
            Tree.RandomId(), prefix, Markers.Empty,
            null, name, null, args, null);
    }

    public override J VisitRefTypeExpression(RefTypeExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var expr = (Expression)Visit(node.Expression)!;
        var closeParenSpace = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var args = new JContainer<Expression>(openParenPrefix, [
            new JRightPadded<Expression>(expr, closeParenSpace, Markers.Empty)
        ], Markers.Empty);

        var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "__reftype", null, null);
        return new MethodInvocation(
            Tree.RandomId(), prefix, Markers.Empty,
            null, name, null, args, null);
    }

    public override J VisitMakeRefExpression(MakeRefExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var expr = (Expression)Visit(node.Expression)!;
        var closeParenSpace = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var args = new JContainer<Expression>(openParenPrefix, [
            new JRightPadded<Expression>(expr, closeParenSpace, Markers.Empty)
        ], Markers.Empty);

        var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "__makeref", null, null);
        return new MethodInvocation(
            Tree.RandomId(), prefix, Markers.Empty,
            null, name, null, args, null);
    }

    public override J VisitSizeOfExpression(SizeOfExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Keyword.Span.End;

        return new SizeOf(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            ParseParenthesizedType(node.OpenParenToken, node.Type, node.CloseParenToken),
            _typeMapping?.Type(node)
        );
    }

    public override J VisitBreakStatement(BreakStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.BreakKeyword.Span.End;

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new Break(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            null // C# doesn't have labeled breaks
        );
    }

    public override J VisitContinueStatement(ContinueStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.ContinueKeyword.Span.End;

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new Continue(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            null // C# doesn't have labeled continues
        );
    }

    public override J VisitEmptyStatement(EmptyStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.SemicolonToken.Span.End;

        return new Empty(
            Tree.RandomId(),
            prefix,
            Markers.Empty
        );
    }

    public override J VisitExpressionStatement(ExpressionStatementSyntax node)
    {
        var expr = Visit(node.Expression);
        if (expr is not Expression expression)
        {
            throw new InvalidOperationException($"Expected Expression but got {expr?.GetType().Name}");
        }

        // Capture whitespace before the semicolon into _pendingSemicolonSpace
        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        return new ExpressionStatement(Tree.RandomId(), expression);
    }

    public override J VisitLiteralExpression(LiteralExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Standalone 'default' literal (C# 7.1+)
        if (node.Kind() == SyntaxKind.DefaultLiteralExpression)
        {
            _cursor = node.Token.Span.End;
            return new DefaultExpression(Tree.RandomId(), prefix, Markers.Empty, null);
        }

        var valueSource = node.Token.Text;
        var value = node.Token.Value;

        // Skip past the literal token
        _cursor = node.Token.Span.End;

        JavaType.Primitive? type;
        if (node.Kind() == SyntaxKind.NumericLiteralExpression)
        {
            // Derive value and type together from the constant's runtime type so
            // they cannot disagree (e.g. 234.7m must not be typed Int).
            (value, type) = NormalizeNumericLiteral(value);
        }
        else
        {
            type = GetPrimitiveType(node.Kind());
        }

        return new Literal(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            value,
            valueSource,
            null,
            type
        );
    }

    public override J VisitThisExpression(ThisExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Token.Span.End;

        return new Identifier(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            [],
            node.Token.Text,
            _typeMapping?.Type(node),
            null
        );
    }

    public override J VisitBaseExpression(BaseExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Token.Span.End;

        return new Identifier(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            [],
            node.Token.Text,
            _typeMapping?.Type(node),
            null
        );
    }

    public override J VisitInterpolatedStringExpression(InterpolatedStringExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Extract the delimiter from the start token (e.g., $", $@", @$", $""")
        var delimiter = node.StringStartToken.Text;
        _cursor = node.StringStartToken.Span.End;

        // Parse contents - mix of text and interpolations
        var parts = new List<J>();
        foreach (var content in node.Contents)
        {
            var visited = Visit(content);
            if (visited is J j)
            {
                parts.Add(j);
            }
        }

        // Capture the end token text (for raw strings this includes \n + indentation before """)
        var endDelimiter = node.StringEndToken.Text;

        // Skip the closing token
        _cursor = node.StringEndToken.Span.End;

        return new InterpolatedString(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            delimiter,
            endDelimiter,
            parts
        );
    }

    public override J VisitInterpolatedStringText(InterpolatedStringTextSyntax node)
    {
        // Text portions are represented as J.Literal
        var prefix = ExtractPrefix(node);
        _cursor = node.TextToken.Span.End;

        return new Literal(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            node.TextToken.ValueText,  // Escape sequences resolved, but {{ and }} still doubled
            node.TextToken.Text,       // Source text
            null,
            JavaType.Primitive.Of(JavaType.PrimitiveKind.String)
        );
    }

    public override J VisitInterpolation(InterpolationSyntax node)
    {
        // Move past the opening brace
        _cursor = node.OpenBraceToken.Span.End;

        // Parse the expression - its prefix will contain space after '{'
        var expression = Visit(node.Expression);
        if (expression is not Expression expr)
        {
            throw new InvalidOperationException($"Expected Expression but got {expression?.GetType().Name}");
        }

        // Parse optional alignment (after comma)
        JLeftPadded<Expression>? alignment = null;
        if (node.AlignmentClause != null)
        {
            var before = ExtractSpaceBefore(node.AlignmentClause.CommaToken);
            _cursor = node.AlignmentClause.CommaToken.Span.End;
            var alignExpr = Visit(node.AlignmentClause.Value);
            if (alignExpr is Expression ae)
            {
                alignment = new JLeftPadded<Expression>(before, ae);
            }
        }

        // Parse optional format specifier (after colon)
        JLeftPadded<Identifier>? format = null;
        if (node.FormatClause != null)
        {
            var before = ExtractSpaceBefore(node.FormatClause.ColonToken);
            _cursor = node.FormatClause.ColonToken.Span.End;
            var formatText = node.FormatClause.FormatStringToken.Text;
            // Format token follows immediately after colon, extract any space before it
            var formatStart = node.FormatClause.FormatStringToken.SpanStart;
            var formatPrefix = _cursor < formatStart
                ? Space.Format(_source[_cursor..formatStart])
                : Space.Empty;
            _cursor = node.FormatClause.FormatStringToken.Span.End;
            format = new JLeftPadded<Identifier>(
                before,
                new Identifier(Tree.RandomId(), formatPrefix, Markers.Empty, [], formatText, null, null)
            );
        }

        // Space before closing brace
        var after = ExtractSpaceBefore(node.CloseBraceToken);
        _cursor = node.CloseBraceToken.Span.End;

        return new Interpolation(
            Tree.RandomId(),
            Space.Empty,  // Space after '{' is stored in expression's prefix
            Markers.Empty,
            expr,
            alignment,
            format,
            after
        );
    }

    public override J VisitIdentifierName(IdentifierNameSyntax node)
    {
        var prefix = ExtractPrefix(node);
        var name = node.Identifier.Text;

        // Skip past the identifier token
        _cursor = node.Identifier.Span.End;

        var (type, fieldType) = _typeMapping?.TypeAndFieldType(node) ?? (null, null);
        return new Identifier(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            [],
            name,
            type,
            fieldType
        );
    }

    public override J VisitFieldExpression(FieldExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.Token.Span.End;
        var (type, fieldType) = _typeMapping?.TypeAndFieldType(node) ?? (null, null);

        return new Identifier(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            [],
            "field",
            type,
            fieldType
        );
    }

    public override J VisitQualifiedName(QualifiedNameSyntax node)
    {
        var prefix = ExtractPrefix(node);
        return VisitQualifiedName(node, prefix);
    }

    public override J? VisitGenericName(GenericNameSyntax node)
    {
        // Delegate to VisitType which handles GenericNameSyntax properly
        return VisitType(node);
    }

    public override J VisitPrefixUnaryExpression(PrefixUnaryExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.OperatorToken.Span.End;

        // C#-specific prefix operators use CsUnary
        if (node.IsKind(SyntaxKind.IndexExpression))
        {
            var operand = Visit(node.Operand);
            if (operand is not Expression expr)
                throw new InvalidOperationException($"Expected Expression but got {operand?.GetType().Name} in index expression: {Truncate(node.ToString())}");
            return new CsUnary(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JLeftPadded<CsUnary.OperatorKind>(Space.Empty, CsUnary.OperatorKind.FromEnd),
                expr,
                _typeMapping?.Type(node)
            );
        }
        if (node.IsKind(SyntaxKind.PointerIndirectionExpression))
        {
            var operand = Visit(node.Operand);
            if (operand is not Expression expr)
                throw new InvalidOperationException($"Expected Expression but got {operand?.GetType().Name} in pointer indirection: {Truncate(node.ToString())}");
            return new PointerDereference(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                expr,
                _typeMapping?.Type(node)
            );
        }
        if (node.IsKind(SyntaxKind.AddressOfExpression))
        {
            var operand = Visit(node.Operand);
            if (operand is not Expression expr)
                throw new InvalidOperationException($"Expected Expression but got {operand?.GetType().Name} in address-of: {Truncate(node.ToString())}");
            return new CsUnary(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JLeftPadded<CsUnary.OperatorKind>(Space.Empty, CsUnary.OperatorKind.AddressOf),
                expr,
                _typeMapping?.Type(node)
            );
        }

        var opType = MapPrefixUnaryOperator(node.Kind());

        var operand2 = Visit(node.Operand);
        if (operand2 is not Expression expr2)
        {
            throw new InvalidOperationException($"Expected Expression but got {operand2?.GetType().Name} in prefix unary: {Truncate(node.ToString())}");
        }

        return WithCalledMethod(new Unary(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JLeftPadded<Unary.OperatorType>(Space.Empty, opType),
            expr2,
            _typeMapping?.Type(node)
        ), _typeMapping?.OperatorMethod(node));
    }

    public override J VisitPostfixUnaryExpression(PostfixUnaryExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Null-forgiving operator: expr!
        if (node.IsKind(SyntaxKind.SuppressNullableWarningExpression))
        {
            var operand = Visit(node.Operand);
            if (operand is not Expression expr)
            {
                throw new InvalidOperationException($"Expected Expression but got {operand?.GetType().Name}");
            }

            var bangPrefix = ExtractSpaceBefore(node.OperatorToken);
            _cursor = node.OperatorToken.Span.End;

            return new NullSafeExpression(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JRightPadded<Expression>(expr, bangPrefix, Markers.Empty)
            );
        }

        var operand2 = Visit(node.Operand);
        if (operand2 is not Expression expr2)
        {
            throw new InvalidOperationException($"Expected Expression but got {operand2?.GetType().Name}");
        }

        var operatorPrefix = ExtractSpaceBefore(node.OperatorToken);
        _cursor = node.OperatorToken.Span.End;

        var opType = MapPostfixUnaryOperator(node.Kind());

        return WithCalledMethod(new Unary(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JLeftPadded<Unary.OperatorType>(operatorPrefix, opType),
            expr2,
            _typeMapping?.Type(node)
        ), _typeMapping?.OperatorMethod(node));
    }

    public override J VisitAwaitExpression(AwaitExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.AwaitKeyword.Span.End;

        var expression = Visit(node.Expression);
        if (expression is not Expression expr)
        {
            throw new InvalidOperationException($"Expected Expression but got {expression?.GetType().Name}");
        }

        return new AwaitExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            expr,
            _typeMapping?.Type(node)
        );
    }

    private static string Truncate(string s, int maxLen = 120) =>
        s.Length <= maxLen ? s : s.Substring(0, maxLen) + "...";

    private static Unary.OperatorType MapPrefixUnaryOperator(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.PreIncrementExpression => Unary.OperatorType.PreIncrement,
            SyntaxKind.PreDecrementExpression => Unary.OperatorType.PreDecrement,
            SyntaxKind.UnaryPlusExpression => Unary.OperatorType.Positive,
            SyntaxKind.UnaryMinusExpression => Unary.OperatorType.Negative,
            SyntaxKind.BitwiseNotExpression => Unary.OperatorType.Complement,
            SyntaxKind.LogicalNotExpression => Unary.OperatorType.Not,
            _ => throw new InvalidOperationException($"Unsupported prefix unary operator: {kind}")
        };
    }

    private static Unary.OperatorType MapPostfixUnaryOperator(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.PostIncrementExpression => Unary.OperatorType.PostIncrement,
            SyntaxKind.PostDecrementExpression => Unary.OperatorType.PostDecrement,
            _ => throw new InvalidOperationException($"Unsupported postfix unary operator: {kind}")
        };
    }

    public override J VisitBinaryExpression(BinaryExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Visit left operand
        var left = Visit(node.Left);
        if (left is not Expression leftExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {left?.GetType().Name} in binary expression: {Truncate(node.ToString())}");
        }

        // Extract space before the operator
        var operatorPrefix = ExtractSpaceBefore(node.OperatorToken);

        // Skip past the operator token
        _cursor = node.OperatorToken.Span.End;

        // Handle 'is' type check (e.g., x is Type) as InstanceOf
        if (node.Kind() == SyntaxKind.IsExpression)
        {
            // Use VisitType for the right side since Visit() doesn't handle GenericNameSyntax
            var typeExpr = node.Right is TypeSyntax rightType
                ? (J?)VisitType(rightType)
                : Visit(node.Right);
            return new InstanceOf(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JRightPadded<Expression>(leftExpr, operatorPrefix, Markers.Empty),
                typeExpr!,
                null,
                _typeMapping?.Type(node),
                null
            );
        }

        // Handle 'as' type cast (e.g., x as Type) as CsBinary with As operator
        if (node.Kind() == SyntaxKind.AsExpression)
        {
            // Use VisitType for the right side since Visit() doesn't handle GenericNameSyntax
            var typeExpr = node.Right is TypeSyntax asRightType
                ? (Expression?)VisitType(asRightType)
                : Visit(node.Right) as Expression;
            if (typeExpr is not Expression typeExpression)
            {
                throw new InvalidOperationException($"Expected Expression but got {typeExpr?.GetType().Name} in as expression: {Truncate(node.ToString())}");
            }
            return new CsBinary(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                leftExpr,
                new JLeftPadded<CsBinary.OperatorType>(operatorPrefix, CsBinary.OperatorType.As),
                typeExpression,
                _typeMapping?.Type(node)
            );
        }

        // Handle null-coalescing as Ternary with NullCoalescing marker
        if (node.Kind() == SyntaxKind.CoalesceExpression)
        {
            // Visit right operand (the fallback value)
            var right = Visit(node.Right);
            if (right is not Expression rightExpr)
            {
                throw new InvalidOperationException($"Expected Expression but got {right?.GetType().Name} in coalesce expression: {Truncate(node.ToString())}");
            }

            // Model as Ternary with NullCoalescing marker
            // condition ?? falsePart (truePart is empty)
            return new Ternary(
                Tree.RandomId(),
                prefix,
                Markers.Build([NullCoalescing.Instance]),
                leftExpr,
                new JLeftPadded<Expression>(Space.Empty, new Empty(Tree.RandomId(), Space.Empty, Markers.Empty)),
                new JLeftPadded<Expression>(operatorPrefix, rightExpr),
                _typeMapping?.Type(node)
            );
        }

        // Map the operator
        var opType = MapBinaryOperator(node.Kind());

        // Visit right operand
        var right2 = Visit(node.Right);
        if (right2 is not Expression rightExpr2)
        {
            throw new InvalidOperationException($"Expected Expression but got {right2?.GetType().Name} in binary expression: {Truncate(node.ToString())}");
        }

        return WithCalledMethod(new Binary(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            leftExpr,
            new JLeftPadded<Binary.OperatorType>(operatorPrefix, opType),
            rightExpr2,
            _typeMapping?.Type(node)
        ), _typeMapping?.OperatorMethod(node));
    }

    public override J VisitConditionalExpression(ConditionalExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Visit condition
        var condition = Visit(node.Condition);
        if (condition is not Expression conditionExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {condition?.GetType().Name}");
        }

        // Extract space before ? and skip it
        var questionSpace = ExtractSpaceBefore(node.QuestionToken);
        _cursor = node.QuestionToken.Span.End;

        // Visit true part (when true)
        var truePart = Visit(node.WhenTrue);
        if (truePart is not Expression trueExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {truePart?.GetType().Name}");
        }

        // Extract space before : and skip it
        var colonSpace = ExtractSpaceBefore(node.ColonToken);
        _cursor = node.ColonToken.Span.End;

        // Visit false part (when false)
        var falsePart = Visit(node.WhenFalse);
        if (falsePart is not Expression falseExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {falsePart?.GetType().Name}");
        }

        return new Ternary(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            conditionExpr,
            new JLeftPadded<Expression>(questionSpace, trueExpr),
            new JLeftPadded<Expression>(colonSpace, falseExpr),
            _typeMapping?.TargetType(node)
        );
    }

    public override J VisitAssignmentExpression(AssignmentExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Visit left operand (the variable being assigned)
        var left = Visit(node.Left);
        if (left is not Expression leftExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {left?.GetType().Name}");
        }

        // Extract space before the operator
        var operatorPrefix = ExtractSpaceBefore(node.OperatorToken);

        // Skip past the operator token
        _cursor = node.OperatorToken.Span.End;

        // Visit right operand (the value being assigned)
        var right = Visit(node.Right);
        if (right is not Expression rightExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {right?.GetType().Name}");
        }

        // Simple assignment (=) vs compound assignment (+=, -=, etc.)
        if (node.Kind() == SyntaxKind.SimpleAssignmentExpression)
        {
            return new Assignment(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                leftExpr,
                new JLeftPadded<Expression>(operatorPrefix, rightExpr),
                _typeMapping?.Type(node)
            );
        }
        else
        {
            // Compound assignment
            var opType = MapAssignmentOperator(node.Kind());
            return WithCalledMethod(new AssignmentOperation(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                leftExpr,
                new JLeftPadded<AssignmentOperation.OperatorType>(operatorPrefix, opType),
                rightExpr,
                _typeMapping?.Type(node)
            ), _typeMapping?.OperatorMethod(node));
        }
    }

    private static AssignmentOperation.OperatorType MapAssignmentOperator(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.AddAssignmentExpression => AssignmentOperation.OperatorType.Addition,
            SyntaxKind.SubtractAssignmentExpression => AssignmentOperation.OperatorType.Subtraction,
            SyntaxKind.MultiplyAssignmentExpression => AssignmentOperation.OperatorType.Multiplication,
            SyntaxKind.DivideAssignmentExpression => AssignmentOperation.OperatorType.Division,
            SyntaxKind.ModuloAssignmentExpression => AssignmentOperation.OperatorType.Modulo,
            SyntaxKind.AndAssignmentExpression => AssignmentOperation.OperatorType.BitAnd,
            SyntaxKind.OrAssignmentExpression => AssignmentOperation.OperatorType.BitOr,
            SyntaxKind.ExclusiveOrAssignmentExpression => AssignmentOperation.OperatorType.BitXor,
            SyntaxKind.LeftShiftAssignmentExpression => AssignmentOperation.OperatorType.LeftShift,
            SyntaxKind.RightShiftAssignmentExpression => AssignmentOperation.OperatorType.RightShift,
            SyntaxKind.UnsignedRightShiftAssignmentExpression => AssignmentOperation.OperatorType.UnsignedRightShift,
            SyntaxKind.CoalesceAssignmentExpression => AssignmentOperation.OperatorType.Coalesce,
            _ => throw new InvalidOperationException($"Unsupported assignment operator: {kind}")
        };
    }

    public override J VisitParenthesizedExpression(ParenthesizedExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip past the open paren
        _cursor = node.OpenParenToken.Span.End;

        // Visit the inner expression
        var inner = Visit(node.Expression);
        if (inner is not Expression innerExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {inner?.GetType().Name} in parenthesized: {Truncate(node.ToString())}");
        }

        // Extract space before the close paren
        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);

        // Skip past the close paren
        _cursor = node.CloseParenToken.Span.End;

        return new Parentheses<Expression>(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(innerExpr, closeParenPrefix, Markers.Empty)
        );
    }

    public override J VisitTupleExpression(TupleExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip past the open paren
        _cursor = node.OpenParenToken.Span.End;

        var args = new List<JRightPadded<Expression>>();
        for (int i = 0; i < node.Arguments.Count; i++)
        {
            var arg = node.Arguments[i];

            Expression expr;
            if (arg.NameColon != null)
            {
                // Named tuple element: name: value
                var argPrefix = ExtractSpaceBefore(arg.NameColon.Name.Identifier);
                _cursor = arg.NameColon.Name.Identifier.Span.End;

                var (elementType, element) = _typeMapping?.TypeAndFieldType(arg.NameColon.Name) ?? (null, null);
                var nameIdentifier = new Identifier(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Empty,
                    [],
                    arg.NameColon.Name.Identifier.Text,
                    elementType ?? element?.Type,
                    element
                );

                // Space before the colon
                var colonSpace = ExtractSpaceBefore(arg.NameColon.ColonToken);
                _cursor = arg.NameColon.ColonToken.Span.End;

                // Parse the value expression
                var valueExpr = Visit(arg.Expression);
                if (valueExpr is not Expression value)
                {
                    throw new InvalidOperationException($"Expected Expression but got {valueExpr?.GetType().Name}");
                }

                expr = new NamedExpression(
                    Tree.RandomId(),
                    argPrefix,
                    Markers.Empty,
                    new JRightPadded<Identifier>(nameIdentifier, colonSpace, Markers.Empty),
                    value
                );
            }
            else
            {
                // Unnamed element
                var argExpr = Visit(arg.Expression);
                if (argExpr is not Expression e)
                {
                    throw new InvalidOperationException($"Expected Expression but got {argExpr?.GetType().Name}");
                }
                expr = e;
            }

            Space afterSpace = Space.Empty;
            if (i < node.Arguments.Count - 1)
            {
                var separatorToken = node.Arguments.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.CloseParenToken);
            }

            args.Add(new JRightPadded<Expression>(expr, afterSpace, Markers.Empty));
        }

        _cursor = node.CloseParenToken.Span.End;

        return new TupleExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JContainer<Expression>(Space.Empty, args, Markers.Empty)
        );
    }

    public override J VisitCastExpression(CastExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the (type) part
        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        var typeTree = VisitType(node.Type);
        if (typeTree is not TypeTree type)
        {
            throw new InvalidOperationException($"Expected TypeTree but got {typeTree?.GetType().Name}");
        }

        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var clazz = new ControlParentheses<TypeTree>(
            Tree.RandomId(),
            openParenPrefix,
            Markers.Empty,
            new JRightPadded<TypeTree>(type, closeParenPrefix, Markers.Empty)
        );

        // Parse the expression being cast
        var expr = Visit(node.Expression);
        if (expr is not Expression expression)
        {
            throw new InvalidOperationException($"Expected Expression but got {expr?.GetType().Name}");
        }

        return WithCalledMethod(new TypeCast(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            clazz,
            expression
        ), _typeMapping?.OperatorMethod(node));
    }

    public override J VisitElementAccessExpression(ElementAccessExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Visit the expression being indexed
        var indexed = Visit(node.Expression);
        if (indexed is not Expression indexedExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {indexed?.GetType().Name}");
        }

        // Parse the bracketed argument list (handles single and multi-dimensional)
        return WithCalledMethods(ParseBracketedArgumentList(node.ArgumentList, prefix, indexedExpr),
            _typeMapping?.IndexerAccessors(node));
    }

    private ArrayAccess ParseBracketedArgumentList(BracketedArgumentListSyntax argList, Space prefix, Expression indexed)
    {
        // Space before the '['
        var bracketPrefix = ExtractSpaceBefore(argList.OpenBracketToken);
        _cursor = argList.OpenBracketToken.Span.End;

        if (argList.Arguments.Count == 0)
        {
            throw new InvalidOperationException("Element access with no indices");
        }

        if (argList.Arguments.Count == 1)
        {
            // Single-index access: arr[i]
            var arg = argList.Arguments[0];
            var index = ParseArgumentExpression(arg);

            var closeBracketSpace = ExtractSpaceBefore(argList.CloseBracketToken);
            _cursor = argList.CloseBracketToken.Span.End;

            return new ArrayAccess(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                indexed,
                new ArrayDimension(
                    Tree.RandomId(),
                    bracketPrefix,
                    Markers.Empty,
                    new JRightPadded<Expression>(index, closeBracketSpace, Markers.Empty)
                ),
                _typeMapping?.Type(argList.Parent!)
            );
        }

        // Multi-dimensional access: matrix[i, j, k, ...]
        // Model as nested ArrayAccess with MultiDimensionalArray marker on outer ones
        // Structure: ArrayAccess(marker) -> ArrayAccess(marker) -> ... -> ArrayAccess(no marker)

        // Build from innermost to outermost
        // First index creates the innermost ArrayAccess (no marker)
        var firstArg = argList.Arguments[0];
        var firstIndexExpr = ParseArgumentExpression(firstArg);

        // Space after first index, before first comma
        var firstSeparator = argList.Arguments.GetSeparator(0);
        var currentSpaceBeforeComma = ExtractSpaceBefore(firstSeparator);
        _cursor = firstSeparator.Span.End;

        // Innermost ArrayAccess (no marker)
        // Its dimension's After is empty because comma follows, not ]
        ArrayAccess current = new ArrayAccess(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            indexed,
            new ArrayDimension(
                Tree.RandomId(),
                bracketPrefix,
                Markers.Empty,
                new JRightPadded<Expression>(firstIndexExpr, Space.Empty, Markers.Empty)
            ),
            null
        );

        // Wrap with subsequent indices, each with MultiDimensionalArray marker
        for (int i = 1; i < argList.Arguments.Count; i++)
        {
            var arg = argList.Arguments[i];
            var index = ParseArgumentExpression(arg);

            bool isLastIndex = i == argList.Arguments.Count - 1;

            if (!isLastIndex)
            {
                // Not the last index - there's another comma after
                var separator = argList.Arguments.GetSeparator(i);
                var nextSpaceBeforeComma = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;

                current = new ArrayAccess(
                    Tree.RandomId(),
                    currentSpaceBeforeComma, // Prefix = space before this comma
                    Markers.Empty.Add(MultiDimensionalArray.Instance),
                    current,
                    new ArrayDimension(
                        Tree.RandomId(),
                        Space.Empty, // Space after comma is in index expression prefix
                        Markers.Empty,
                        new JRightPadded<Expression>(index, Space.Empty, Markers.Empty)
                    ),
                    null
                );
                currentSpaceBeforeComma = nextSpaceBeforeComma;
            }
            else
            {
                // Last index - ] follows
                var closeBracketSpace = ExtractSpaceBefore(argList.CloseBracketToken);
                _cursor = argList.CloseBracketToken.Span.End;

                current = new ArrayAccess(
                    Tree.RandomId(),
                    currentSpaceBeforeComma, // Prefix = space before this comma
                    Markers.Empty.Add(MultiDimensionalArray.Instance),
                    current,
                    new ArrayDimension(
                        Tree.RandomId(),
                        Space.Empty, // Space after comma is in index expression prefix
                        Markers.Empty,
                        new JRightPadded<Expression>(index, closeBracketSpace, Markers.Empty)
                    ),
                    _typeMapping?.Type(argList.Parent!)
                );
            }
        }

        return current;
    }

    public override J VisitMemberAccessExpression(MemberAccessExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Visit the target expression (left side of the dot)
        var target = Visit(node.Expression);
        if (target is not Expression targetExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {target?.GetType().Name}");
        }

        // Space before the dot
        var dotPrefix = ExtractSpaceBefore(node.OperatorToken);
        _cursor = node.OperatorToken.Span.End;

        // Parse the member name — resolve type/fieldType from the outer member access node
        var memberType = _typeMapping?.Type(node);
        var memberFieldType = _typeMapping?.FieldType(node);
        // A method group such as s.Doubled names its method, as the name of a call does
        var methodGroup = memberType == null && memberFieldType == null ? _typeMapping?.MethodGroup(node) : null;
        var groupType = methodGroup != null ? _typeMapping?.MethodGroupType(node) : null;
        Identifier name;
        JContainer<Expression>? typeArguments = null;
        if (node.Name is GenericNameSyntax genericName)
        {
            // Generic member access (e.g., foo.Bar<T>) — in non-invocation context
            var namePrefix = ExtractSpaceBefore(genericName.Identifier);
            _cursor = genericName.Identifier.Span.End;
            name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                genericName.Identifier.Text,
                memberType ?? methodGroup,
                memberFieldType
            );
            typeArguments = ParseTypeArgumentList(genericName.TypeArgumentList);
        }
        else
        {
            // SimpleNameSyntax (non-generic)
            var simpleName = (SimpleNameSyntax)node.Name;
            var namePrefix = ExtractSpaceBefore(simpleName.Identifier);
            _cursor = simpleName.Identifier.Span.End;
            name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                simpleName.Identifier.Text,
                memberType ?? methodGroup,
                memberFieldType
            );
        }

        if (node.OperatorToken.IsKind(SyntaxKind.MinusGreaterThanToken))
        {
            var deref = new PointerDereference(
                Tree.RandomId(),
                Space.Empty,
                Markers.Build([new PointerMemberAccess(Tree.RandomId())]),
                targetExpr,
                _typeMapping?.PointedAtType(node.Expression));
            return new FieldAccess(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                deref,
                new JLeftPadded<Identifier>(dotPrefix, name),
                memberType ?? groupType
            );
        }

        if (typeArguments != null && memberType is not (null or JavaType.Unknown))
        {
            var rawType = _typeMapping?.RawType(node);
            return new ParameterizedType(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                new FieldAccess(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    targetExpr,
                    new JLeftPadded<Identifier>(dotPrefix, name.WithType(rawType)),
                    rawType
                ),
                typeArguments,
                memberType
            );
        }

        // Generic member access (e.g., obj.Method<T>) — use MemberReference
        if (typeArguments != null)
        {
            return new MemberReference(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JRightPadded<Expression>(targetExpr, dotPrefix, Markers.Empty),
                typeArguments,
                new JLeftPadded<Identifier>(Space.Empty, name),
                memberType ?? groupType,
                methodGroup,
                null
            );
        }

        return new FieldAccess(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            targetExpr,
            new JLeftPadded<Identifier>(dotPrefix, name),
            memberType ?? groupType
        );
    }

    public override J VisitInvocationExpression(InvocationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        var invocationMethodType = _typeMapping?.MethodType(node);

        JRightPadded<Expression>? select = null;
        Identifier name;
        JContainer<Expression>? typeParameters = null;

        // Parse the expression being invoked
        if (node.Expression is MemberAccessExpressionSyntax memberAccess)
        {
            // Qualified call: foo.Bar() or foo.Bar<T>()
            Expression targetExpr;
            if (memberAccess.Expression is GenericNameSyntax genericTarget)
            {
                // Handle a<b>.c() where a<b> is a generic name
                var targetPrefix = ExtractPrefix(genericTarget);
                _cursor = genericTarget.Identifier.Span.End;
                var clazz = new Identifier(
                    Tree.RandomId(), targetPrefix, Markers.Empty,
                    [],
                    genericTarget.Identifier.Text, _typeMapping?.RawType(genericTarget),
                    null
                );
                var genTypeParams = ParseTypeArgumentList(genericTarget.TypeArgumentList);
                targetExpr = new ParameterizedType(
                    Tree.RandomId(), Space.Empty, Markers.Empty,
                    clazz, genTypeParams, _typeMapping?.Type(genericTarget)
                );
            }
            else
            {
                var target = Visit(memberAccess.Expression);
                if (target is not Expression expr)
                {
                    throw new InvalidOperationException($"Expected Expression but got {target?.GetType().Name}");
                }
                targetExpr = expr;
            }

            // Space before the dot (or ->)
            var dotPrefix = ExtractSpaceBefore(memberAccess.OperatorToken);
            _cursor = memberAccess.OperatorToken.Span.End;

            Expression selectExpr = targetExpr;
            if (memberAccess.OperatorToken.IsKind(SyntaxKind.MinusGreaterThanToken))
            {
                selectExpr = new PointerDereference(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Build([new PointerMemberAccess(Tree.RandomId())]),
                    targetExpr,
                    _typeMapping?.PointedAtType(memberAccess.Expression));
            }

            select = new JRightPadded<Expression>(selectExpr, dotPrefix, Markers.Empty);

            // Parse the method name (possibly generic)
            if (memberAccess.Name is GenericNameSyntax genericName)
            {
                var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                _cursor = genericName.Identifier.Span.End;
                name = new Identifier(
                    Tree.RandomId(),
                    namePrefix,
                    Markers.Empty,
                    [],
                    genericName.Identifier.Text,
                    invocationMethodType,
                    null
                );
                typeParameters = ParseTypeArgumentList(genericName.TypeArgumentList);
            }
            else
            {
                // SimpleNameSyntax (non-generic). A name that is a field, property, event, local or parameter
                // holds a delegate the call invokes, as handler.Callback(x) does: it keeps that variable as its
                // field type, as the name of a plain access would.
                var simpleName = (SimpleNameSyntax)memberAccess.Name;
                var namePrefix = ExtractSpaceBefore(simpleName.Identifier);
                _cursor = simpleName.Identifier.Span.End;
                name = new Identifier(
                    Tree.RandomId(),
                    namePrefix,
                    Markers.Empty,
                    [],
                    simpleName.Identifier.Text,
                    invocationMethodType,
                    _typeMapping?.FieldType(simpleName)
                );
            }
        }
        else if (node.Expression is GenericNameSyntax genericName)
        {
            // Unqualified generic call: Bar<T>()
            var namePrefix = ExtractSpaceBefore(genericName.Identifier);
            _cursor = genericName.Identifier.Span.End;
            name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                genericName.Identifier.Text,
                invocationMethodType,
                null
            );
            typeParameters = ParseTypeArgumentList(genericName.TypeArgumentList);
        }
        else if (node.Expression is IdentifierNameSyntax identifierName)
        {
            // Unqualified call: Bar(), or callback() of a variable holding a delegate, which keeps the variable
            // as its field type.
            var namePrefix = ExtractSpaceBefore(identifierName.Identifier);
            _cursor = identifierName.Identifier.Span.End;
            name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                identifierName.Identifier.Text,
                invocationMethodType,
                _typeMapping?.FieldType(identifierName)
            );
        }
        else
        {
            // Delegate/lambda invocation: expr() where expr is an arbitrary expression
            // Model as MethodInvocation with Name="Invoke" and DelegateInvocation marker
            // Semantically, action() is sugar for action.Invoke()
            var target = Visit(node.Expression);
            if (target is not Expression targetExpr)
            {
                throw new InvalidOperationException($"Expected Expression but got {target?.GetType().Name}");
            }

            var delegateArgs = ParseArgumentList(node.ArgumentList);

            // Create MethodInvocation with DelegateInvocation marker to indicate syntactic sugar
            return new MethodInvocation(
                Tree.RandomId(),
                prefix,
                Markers.Build([DelegateInvocation.Instance]),
                new JRightPadded<Expression>(targetExpr, Space.Empty, Markers.Empty),
                new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], "Invoke", invocationMethodType, null),
                null,
                delegateArgs,
                invocationMethodType
            );
        }

        // Parse arguments for method invocation
        var arguments = ParseArgumentList(node.ArgumentList);

        return new MethodInvocation(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            select,
            name,
            typeParameters,
            arguments,
            _typeMapping?.MethodType(node)
        );
    }

    public override J VisitSimpleLambdaExpression(SimpleLambdaExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse modifiers (async, static)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Single parameter without parentheses: x => ...
        var param = ConvertLambdaParameter(node.Parameter);
        var paramElement = new JRightPadded<J>(param, Space.Empty, Markers.Empty);

        var parameters = new Lambda.Parameters(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            false, // Not parenthesized
            [paramElement]
        );

        // Space before =>
        var arrowSpace = ExtractSpaceBefore(node.ArrowToken);
        _cursor = node.ArrowToken.Span.End;

        // Parse body
        var body = Visit(node.Body);
        if (body is not J bodyJ)
        {
            throw new InvalidOperationException($"Expected J for lambda body but got {body?.GetType().Name}");
        }

        var jLambda = new Lambda(
            Tree.RandomId(),
            modifiers.Count > 0 ? Space.Empty : prefix, // If modifiers, prefix goes on CsLambda
            Markers.Empty,
            parameters,
            arrowSpace,
            bodyJ,
            _typeMapping?.LambdaType(node)
        );

        // Wrap in CsLambda if we have modifiers
        if (modifiers.Count > 0)
        {
            return new CsLambda(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                [],
                modifiers,
                null, // No return type for simple lambdas
                jLambda
            );
        }

        return jLambda;
    }

    public override J VisitParenthesizedLambdaExpression(ParenthesizedLambdaExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists (e.g., [return: Description("...")])
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }

        // Parse modifiers (async, static)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse optional return type (C# 10+)
        TypeTree? returnType = null;
        if (node.ReturnType != null)
        {
            returnType = VisitType(node.ReturnType);
        }

        bool hasCsLambdaFeatures = attributeLists.Count > 0 || modifiers.Count > 0 || returnType != null;

        // Capture space before open paren - this becomes Lambda.Prefix when wrapped in CsLambda
        var lambdaPrefix = hasCsLambdaFeatures
            ? ExtractSpaceBefore(node.ParameterList.OpenParenToken)
            : Space.Empty;

        // Skip open paren - it's implied by Parenthesized=true
        _cursor = node.ParameterList.OpenParenToken.Span.End;

        // For empty parens, Prefix is the space inside (after '(' and before ')')
        // For non-empty parens, Prefix is space before first element
        var paramsPrefix = Space.Empty;

        var elements = new List<JRightPadded<J>>();
        for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
        {
            var p = node.ParameterList.Parameters[i];
            var param = ConvertLambdaParameter(p);

            Space afterSpace;
            if (i < node.ParameterList.Parameters.Count - 1)
            {
                var separatorToken = node.ParameterList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
            }

            elements.Add(new JRightPadded<J>(param, afterSpace, Markers.Empty));
        }

        // If no parameters, capture the space inside the parens
        if (elements.Count == 0)
        {
            paramsPrefix = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
        }

        _cursor = node.ParameterList.CloseParenToken.Span.End;

        var parameters = new Lambda.Parameters(
            Tree.RandomId(),
            paramsPrefix,
            Markers.Empty,
            true, // Parenthesized
            elements
        );

        // Space before =>
        var arrowSpace = ExtractSpaceBefore(node.ArrowToken);
        _cursor = node.ArrowToken.Span.End;

        // Parse body
        var body = Visit(node.Body);
        if (body is not J bodyJ)
        {
            throw new InvalidOperationException($"Expected J for lambda body but got {body?.GetType().Name}");
        }

        var jLambda = new Lambda(
            Tree.RandomId(),
            hasCsLambdaFeatures ? lambdaPrefix : prefix,
            Markers.Empty,
            parameters,
            arrowSpace,
            bodyJ,
            _typeMapping?.LambdaType(node)
        );

        // Wrap in CsLambda if we have attributes, modifiers, or return type
        if (hasCsLambdaFeatures)
        {
            return new CsLambda(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                modifiers,
                returnType,
                jLambda
            );
        }

        return jLambda;
    }

    /// <summary>
    /// Converts a lambda parameter. For lambdas, parameters can be:
    /// - Just an identifier (type inferred): x
    /// - Typed: int x
    /// - With modifiers: ref int x
    /// </summary>
    private J ConvertLambdaParameter(ParameterSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // If parameter has no type and no modifiers, return just an identifier.
        // Lambda parameters can carry modifiers without a type (e.g. "(ref reader) => ..."),
        // so those must fall through to the VariableDeclarations path to preserve the modifier.
        if (node.Type == null && node.Modifiers.Count == 0)
        {
            _cursor = node.Identifier.Span.End;
            var lambdaParamVarType = _typeMapping?.VariableType(node);
            return new Identifier(
                Tree.RandomId(),
                prefix, // Use the param prefix as identifier prefix
                Markers.Empty,
                [],
                node.Identifier.Text,
                lambdaParamVarType?.Type,
                lambdaParamVarType
            );
        }

        // Otherwise, return a VariableDeclarations (same as method parameters)
        // Parse modifiers (ref, out, params, etc.)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the type (may be null for modifier-only lambda parameters like "ref reader")
        var typeExpr = node.Type != null ? VisitType(node.Type) : null;

        // Parse the parameter name
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var typedLambdaParamVarType = _typeMapping?.VariableType(node);
        var name = new Identifier(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [],
            node.Identifier.Text,
            typedLambdaParamVarType?.Type,
            typedLambdaParamVarType
        );

        // Parse default value if present (C# 12+ for lambdas)
        JLeftPadded<Expression>? initializer = null;
        if (node.Default != null)
        {
            var equalsPrefix = ExtractSpaceBefore(node.Default.EqualsToken);
            _cursor = node.Default.EqualsToken.Span.End;

            var initExpr = Visit(node.Default.Value);
            if (initExpr is Expression expr)
            {
                initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
            }
        }

        var namedVar = new NamedVariable(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            name,
            [],
            initializer,
            _typeMapping?.VariableType(node)
        );

        return new VariableDeclarations(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            [],
            modifiers,
            typeExpr,
            null,
            [],
            [new JRightPadded<NamedVariable>(namedVar, Space.Empty, Markers.Empty)]
        );
    }

    public override J VisitObjectCreationExpression(ObjectCreationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip 'new' keyword
        _cursor = node.NewKeyword.Span.End;

        // Space after 'new' keyword (before type)
        var newSpace = ExtractPrefix(node.Type);

        // Parse the type being constructed
        var clazz = VisitType(node.Type);

        // Parse arguments if present
        JContainer<Expression> arguments;
        if (node.ArgumentList != null)
        {
            arguments = ParseArgumentList(node.ArgumentList);
        }
        else
        {
            // No argument list (e.g., new Foo { X = 1 } without parens)
            // Use empty container with OmitParentheses marker
            arguments = new JContainer<Expression>(
                Space.Empty,
                [new JRightPadded<Expression>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                    Space.Empty,
                    Markers.Empty
                )],
                Markers.Build([OmitParentheses.Instance])
            );
        }

        // Parse initializer if present (e.g., new Foo { X = 1, Y = 2 })
        Block? body = null;
        if (node.Initializer != null)
        {
            body = WrapInitializerAsBlock(node.Initializer);
        }

        return new NewClass(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            null,  // enclosing
            newSpace,
            clazz,
            arguments,
            body,
            _typeMapping?.MethodType(node)
        );
    }

    public override J VisitImplicitObjectCreationExpression(ImplicitObjectCreationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip 'new' keyword
        _cursor = node.NewKeyword.Span.End;

        // No type name for implicit object creation (e.g., `new()`)
        // Space between 'new' and '(' is captured by ParseArgumentList's argsPrefix
        var arguments = ParseArgumentList(node.ArgumentList);

        // Parse initializer if present
        Block? body = null;
        if (node.Initializer != null)
        {
            body = WrapInitializerAsBlock(node.Initializer);
        }

        return new NewClass(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            null,  // enclosing
            Space.Empty,  // no type between new and args
            null,  // clazz (implicit type)
            arguments,
            body,  // body
            _typeMapping?.MethodType(node)
        );
    }

    public override J VisitArrayCreationExpression(ArrayCreationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Skip 'new' keyword
        _cursor = node.NewKeyword.Span.End;

        // Parse the array type - this includes the element type and rank specifiers
        // For "new int[10]", the type is "int[10]" (ArrayTypeSyntax)
        // We need to extract the element type and the dimensions separately

        // Parse element type (without the array rank specifiers)
        // VisitType will extract the prefix (space after 'new')
        TypeTree? typeExpression = null;
        if (node.Type.ElementType != null)
        {
            typeExpression = VisitType(node.Type.ElementType);
        }

        // Parse dimensions from rank specifiers
        var dimensions = new List<ArrayDimension>();
        foreach (var rankSpec in node.Type.RankSpecifiers)
        {
            // Get space before [
            var bracketPrefix = ExtractSpaceBefore(rankSpec.OpenBracketToken);
            _cursor = rankSpec.OpenBracketToken.Span.End;

            // Parse sizes if present (e.g., [10] or [2, 3])
            if (rankSpec.Sizes.Count > 0)
            {
                for (int i = 0; i < rankSpec.Sizes.Count; i++)
                {
                    var size = rankSpec.Sizes[i];

                    Space dimPrefix;
                    if (i == 0)
                    {
                        dimPrefix = bracketPrefix;
                    }
                    else
                    {
                        // Get space before comma (already parsed, just get space after)
                        dimPrefix = ExtractPrefix(size);
                    }

                    // Mark continuation dimensions (non-first in a multi-dimensional rank specifier)
                    var dimMarkers = i > 0
                        ? Markers.Empty.Add(MultiDimensionContinuation.Instance)
                        : Markers.Empty;

                    // Check if this is an OmittedArraySizeExpressionSyntax (e.g., new int[])
                    if (size is OmittedArraySizeExpressionSyntax)
                    {
                        // Get space after this omitted dimension (before comma or ])
                        Space afterSpace;
                        if (i < rankSpec.Sizes.Count - 1)
                        {
                            afterSpace = ExtractSpaceBefore(rankSpec.Sizes.GetSeparator(i));
                            _cursor = rankSpec.Sizes.GetSeparator(i).Span.End;
                        }
                        else
                        {
                            afterSpace = ExtractSpaceBefore(rankSpec.CloseBracketToken);
                        }

                        dimensions.Add(new ArrayDimension(
                            Tree.RandomId(),
                            dimPrefix,
                            dimMarkers,
                            new JRightPadded<Expression>(
                                new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                                afterSpace,
                                Markers.Empty
                            )
                        ));
                    }
                    else
                    {
                        var sizeExpr = Visit(size);
                        if (sizeExpr is not Expression expr)
                        {
                            throw new InvalidOperationException($"Expected Expression but got {sizeExpr?.GetType().Name}");
                        }

                        // Get space after this expression (before comma or ])
                        Space afterSpace;
                        if (i < rankSpec.Sizes.Count - 1)
                        {
                            // Space before the comma
                            afterSpace = ExtractSpaceBefore(rankSpec.Sizes.GetSeparator(i));
                            _cursor = rankSpec.Sizes.GetSeparator(i).Span.End;
                        }
                        else
                        {
                            // Space before the ]
                            afterSpace = ExtractSpaceBefore(rankSpec.CloseBracketToken);
                        }

                        dimensions.Add(new ArrayDimension(
                            Tree.RandomId(),
                            dimPrefix,
                            dimMarkers,
                            new JRightPadded<Expression>(expr, afterSpace, Markers.Empty)
                        ));
                    }
                }
            }
            else
            {
                // Empty rank specifier like int[]
                var afterSpace = ExtractSpaceBefore(rankSpec.CloseBracketToken);
                dimensions.Add(new ArrayDimension(
                    Tree.RandomId(),
                    bracketPrefix,
                    Markers.Empty,
                    new JRightPadded<Expression>(
                        new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                        afterSpace,
                        Markers.Empty
                    )
                ));
            }

            _cursor = rankSpec.CloseBracketToken.Span.End;
        }

        // Parse initializer if present: { 1, 2, 3 }
        JContainer<Expression>? initializer = null;
        if (node.Initializer != null)
        {
            initializer = ParseArrayInitializer(node.Initializer);
        }

        return new NewArray(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            typeExpression,
            dimensions,
            initializer,
            _typeMapping?.Type(node)
        );
    }

    public override J VisitImplicitArrayCreationExpression(ImplicitArrayCreationExpressionSyntax node)
    {
        // new[] { 1, 2, 3 } - implicitly typed array
        var prefix = ExtractPrefix(node);

        // Skip 'new' keyword
        _cursor = node.NewKeyword.Span.End;

        // Parse the brackets (which have no type)
        var bracketPrefix = ExtractSpaceBefore(node.OpenBracketToken);
        _cursor = node.OpenBracketToken.Span.End;

        var innerSpace = ExtractSpaceBefore(node.CloseBracketToken);
        _cursor = node.CloseBracketToken.Span.End;

        var dimensions = new List<ArrayDimension>
        {
            new ArrayDimension(
                Tree.RandomId(),
                bracketPrefix,
                Markers.Empty,
                new JRightPadded<Expression>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                    innerSpace,
                    Markers.Empty
                )
            )
        };

        // Parse initializer
        var initializer = ParseArrayInitializer(node.Initializer);

        return new NewArray(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            null,  // No type expression for implicit arrays
            dimensions,
            initializer,
            _typeMapping?.Type(node)
        );
    }

    private JContainer<Expression> ParseArrayInitializer(InitializerExpressionSyntax initializer)
    {
        var openBracePrefix = ExtractSpaceBefore(initializer.OpenBraceToken);
        _cursor = initializer.OpenBraceToken.Span.End;

        var elements = new List<JRightPadded<Expression>>();
        if (initializer.Expressions.Count == 0)
        {
            // Empty initializer: { } — use sentinel Empty to preserve inner space
            var innerSpace = ExtractSpaceBefore(initializer.CloseBraceToken);
            elements.Add(new JRightPadded<Expression>(
                new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                innerSpace, Markers.Empty));
        }
        else
        {
            for (int i = 0; i < initializer.Expressions.Count; i++)
            {
                var expr = initializer.Expressions[i];
                var element = Visit(expr);
                if (element is not Expression elementExpr)
                {
                    throw new InvalidOperationException($"Expected Expression but got {element?.GetType().Name}");
                }

                Space afterSpace;
                var elemMarkers = Markers.Empty;
                var isLast = i == initializer.Expressions.Count - 1;
                if (!isLast && i < initializer.Expressions.SeparatorCount)
                {
                    // Non-last element with comma separator
                    afterSpace = ExtractSpaceBefore(initializer.Expressions.GetSeparator(i));
                    _cursor = initializer.Expressions.GetSeparator(i).Span.End;
                }
                else if (isLast && i < initializer.Expressions.SeparatorCount)
                {
                    // Last element with trailing comma
                    var sep = initializer.Expressions.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(sep);
                    _cursor = sep.Span.End;
                    var suffix = ExtractSpaceBefore(initializer.CloseBraceToken);
                    elemMarkers = elemMarkers.Add(new TrailingComma(Tree.RandomId(), suffix));
                }
                else
                {
                    // Last element without trailing comma
                    afterSpace = ExtractSpaceBefore(initializer.CloseBraceToken);
                }

                elements.Add(new JRightPadded<Expression>(elementExpr, afterSpace, elemMarkers));
            }
        }

        _cursor = initializer.CloseBraceToken.Span.End;

        return new JContainer<Expression>(openBracePrefix, elements, Markers.Empty);
    }

    /// <summary>
    /// Creates a NullSafe marker and advances the cursor past the dot token.
    /// Captures any whitespace between the current position (after '?') and the dot
    /// when they are separated (e.g., by a newline in "?\n    .Method()").
    /// </summary>
    private NullSafe AdvancePastDotWithNullSafe(SyntaxToken dotToken)
    {
        NullSafe nullSafe;
        if (_cursor < dotToken.Span.Start)
        {
            var spacing = _source[_cursor..dotToken.Span.Start];
            nullSafe = spacing.Length > 0
                ? new NullSafe(Tree.RandomId(), Space.Format(spacing))
                : NullSafe.Instance;
        }
        else
        {
            nullSafe = NullSafe.Instance;
        }
        _cursor = dotToken.Span.End;
        return nullSafe;
    }

    public override J VisitConditionalAccessExpression(ConditionalAccessExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse the target expression (the thing being conditionally accessed)
        var target = Visit(node.Expression);
        if (target is not Expression targetExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {target?.GetType().Name}");
        }

        // Space before the ?. operator
        var operatorSpace = ExtractSpaceBefore(node.OperatorToken);
        _cursor = node.OperatorToken.Span.End;

        // The WhenNotNull part determines what we're accessing
        if (node.WhenNotNull is InvocationExpressionSyntax invocation)
        {
            // x?.Bar() - method invocation with null-safe access
            if (invocation.Expression is MemberBindingExpressionSyntax memberBinding)
            {
                // Skip the . in the member binding (it's part of ?.)
                var nullSafe = AdvancePastDotWithNullSafe(memberBinding.OperatorToken);
                var methodType = _typeMapping?.MethodType(invocation);

                // Parse the method name — NullSafe marker goes on the MethodInvocation
                Identifier name;
                JContainer<Expression>? typeParameters = null;

                if (memberBinding.Name is GenericNameSyntax genericName)
                {
                    var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                    _cursor = genericName.Identifier.Span.End;
                    name = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        genericName.Identifier.Text,
                        methodType,
                        null
                    );
                    typeParameters = ParseTypeArgumentList(genericName.TypeArgumentList);
                }
                else
                {
                    var namePrefix = ExtractSpaceBefore(memberBinding.Name.Identifier);
                    _cursor = memberBinding.Name.Identifier.Span.End;
                    name = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        memberBinding.Name.Identifier.Text,
                        methodType,
                        null
                    );
                }

                var arguments = ParseArgumentList(invocation.ArgumentList);

                return new MethodInvocation(
                    Tree.RandomId(),
                    prefix,
                    Markers.Build([nullSafe]),
                    new JRightPadded<Expression>(targetExpr, operatorSpace, Markers.Empty),
                    name,
                    typeParameters,
                    arguments,
                    methodType
                );
            }
            else if (invocation.Expression is MemberAccessExpressionSyntax memberAccess &&
                     memberAccess.Expression is ElementBindingExpressionSyntax elementBindingInMember)
            {
                // x?[0].Method() - element access followed by normal method call
                // First build the null-conditional element access
                var arrayAccess = ParseNullConditionalElementAccess(Space.Empty, targetExpr, operatorSpace, elementBindingInMember);

                // Then build the method invocation on it
                var dotSpace = ExtractSpaceBefore(memberAccess.OperatorToken);
                _cursor = memberAccess.OperatorToken.Span.End;
                var methodType = _typeMapping?.MethodType(invocation);

                Identifier methodName;
                JContainer<Expression>? typeParameters = null;

                if (memberAccess.Name is GenericNameSyntax genericMethodName)
                {
                    var namePrefix = ExtractSpaceBefore(genericMethodName.Identifier);
                    _cursor = genericMethodName.Identifier.Span.End;
                    methodName = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        genericMethodName.Identifier.Text,
                        methodType,
                        null
                    );
                    typeParameters = ParseTypeArgumentList(genericMethodName.TypeArgumentList);
                }
                else
                {
                    var namePrefix = ExtractSpaceBefore(memberAccess.Name.Identifier);
                    _cursor = memberAccess.Name.Identifier.Span.End;
                    methodName = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        memberAccess.Name.Identifier.Text,
                        methodType,
                        null
                    );
                }

                var arguments = ParseArgumentList(invocation.ArgumentList);

                return new MethodInvocation(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    new JRightPadded<Expression>(arrayAccess, dotSpace, Markers.Empty),
                    methodName,
                    typeParameters,
                    arguments,
                    methodType
                );
            }
            else if (invocation.Expression is MemberAccessExpressionSyntax memberAccessChain)
            {
                // x?.b.c() - invocation on a member access chain containing MemberBinding
                var segment = ParseConditionalAccessSegment(targetExpr, operatorSpace, invocation);
                return segment switch
                {
                    MethodInvocation mi => mi.WithPrefix(prefix),
                    _ => segment
                };
            }
        }
        else if (node.WhenNotNull is MemberBindingExpressionSyntax memberBinding)
        {
            // x?.Property - field/property access with null-safe access
            var nullSafe = AdvancePastDotWithNullSafe(memberBinding.OperatorToken);
            var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(memberBinding) ?? (null, null);

            var namePrefix = ExtractSpaceBefore(memberBinding.Name.Identifier);
            _cursor = memberBinding.Name.Identifier.Span.End;
            var name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                memberBinding.Name.Identifier.Text,
                memberType,
                memberFieldType
            );

            return new FieldAccess(
                Tree.RandomId(),
                prefix,
                Markers.Build([nullSafe]),
                targetExpr,
                new JLeftPadded<Identifier>(operatorSpace, name),
                memberType
            );
        }
        else if (node.WhenNotNull is ElementBindingExpressionSyntax elementBinding)
        {
            // x?[0] - null-conditional element access
            return ParseNullConditionalElementAccess(prefix, targetExpr, operatorSpace, elementBinding);
        }
        else if (node.WhenNotNull is MemberAccessExpressionSyntax whenMemberAccess)
        {
            // x?.b.c - member access chain (without further ?.)
            var segment = ParseConditionalAccessSegment(targetExpr, operatorSpace, whenMemberAccess);
            return ApplyConditionalAccessPrefix(segment, prefix);
        }
        else if (node.WhenNotNull is ElementAccessExpressionSyntax elementAccess)
        {
            // x?.Items[0] - member access followed by indexer in null-conditional chain
            var segment = ParseConditionalAccessSegment(targetExpr, operatorSpace, elementAccess);
            return ApplyConditionalAccessPrefix(segment, prefix);
        }
        else if (node.WhenNotNull is ConditionalAccessExpressionSyntax innerConditional)
        {
            // Chained conditional access: x?.ToUpper()?.ToLower() or x?[0]?.ToUpper()
            // The inner Expression is the first access (method or element)
            // We need to combine our target with that, then process the rest

            // First, build the access from target + inner.Expression
            Expression firstAccess;
            if (innerConditional.Expression is InvocationExpressionSyntax innerInvocation &&
                innerInvocation.Expression is MemberBindingExpressionSyntax innerMemberBinding)
            {
                // Skip the . in the member binding
                var innerNullSafe = AdvancePastDotWithNullSafe(innerMemberBinding.OperatorToken);
                var firstMethodType = _typeMapping?.MethodType(innerInvocation);

                Identifier firstName;
                JContainer<Expression>? firstTypeParams = null;

                if (innerMemberBinding.Name is GenericNameSyntax genericName)
                {
                    var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                    _cursor = genericName.Identifier.Span.End;
                    firstName = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        genericName.Identifier.Text,
                        firstMethodType,
                        null
                    );
                    firstTypeParams = ParseTypeArgumentList(genericName.TypeArgumentList);
                }
                else
                {
                    var namePrefix = ExtractSpaceBefore(innerMemberBinding.Name.Identifier);
                    _cursor = innerMemberBinding.Name.Identifier.Span.End;
                    firstName = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        innerMemberBinding.Name.Identifier.Text,
                        firstMethodType,
                        null
                    );
                }

                var firstArgs = ParseArgumentList(innerInvocation.ArgumentList);

                firstAccess = new MethodInvocation(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Build([innerNullSafe]),
                    new JRightPadded<Expression>(targetExpr, operatorSpace, Markers.Empty),
                    firstName,
                    firstTypeParams,
                    firstArgs,
                    firstMethodType
                );
            }
            else if (innerConditional.Expression is ElementBindingExpressionSyntax innerElementBinding)
            {
                // x?[0]?.Something - element access followed by more conditional access
                firstAccess = ParseNullConditionalElementAccess(Space.Empty, targetExpr, operatorSpace, innerElementBinding);
            }
            else
            {
                // Handles MemberAccessExpressionSyntax chains (e.g. .c.d in a?.c.d?[1]),
                // InvocationExpressionSyntax with MemberAccess chains, etc.
                firstAccess = ParseConditionalAccessSegment(targetExpr, operatorSpace, innerConditional.Expression);
            }

            // Now process the second ?. and beyond
            var innerOperatorSpace = ExtractSpaceBefore(innerConditional.OperatorToken);
            _cursor = innerConditional.OperatorToken.Span.End;

            // Process WhenNotNull with the firstAccess as the new target
            return ProcessConditionalWhenNotNull(prefix, firstAccess, innerOperatorSpace, innerConditional.WhenNotNull);
        }

        // For all other WhenNotNull patterns, delegate to the general segment parser
        {
            var segment = ParseConditionalAccessSegment(targetExpr, operatorSpace, node.WhenNotNull);
            return ApplyConditionalAccessPrefix(segment, prefix);
        }
    }

    // Re-applies the outer ConditionalAccessExpression's prefix to the segment returned by
    // ParseConditionalAccessSegment. The segment was built with Space.Empty prefix because
    // the actual leading whitespace lives on the outer ConditionalAccessExpression.
    private static Expression ApplyConditionalAccessPrefix(Expression segment, Space prefix) => segment switch
    {
        FieldAccess fa => fa.WithPrefix(prefix),
        MethodInvocation mi => mi.WithPrefix(prefix),
        ArrayAccess aa => aa.WithPrefix(prefix),
        Assignment a => a.WithPrefix(prefix),
        AssignmentOperation aop => aop.WithPrefix(prefix),
        CsUnary cu => cu.WithPrefix(prefix),
        _ => segment
    };

    /// <summary>
    /// Helper method to parse a null-conditional element access (x?[0]).
    /// </summary>
    private ArrayAccess ParseNullConditionalElementAccess(Space prefix, Expression target, Space operatorSpace, ElementBindingExpressionSyntax elementBinding)
    {
        var argList = elementBinding.ArgumentList;

        // For single-index, handle simply
        if (argList.Arguments.Count == 1)
        {
            // Space before '[' (which becomes ?[)
            var bracketPrefix = ExtractSpaceBefore(argList.OpenBracketToken);
            _cursor = argList.OpenBracketToken.Span.End;

            var arg = argList.Arguments[0];
            var indexExpr = Visit(arg.Expression);
            if (indexExpr is not Expression index)
            {
                throw new InvalidOperationException($"Expected Expression but got {indexExpr?.GetType().Name}");
            }

            var closeBracketSpace = ExtractSpaceBefore(argList.CloseBracketToken);
            _cursor = argList.CloseBracketToken.Span.End;

            // operatorSpace = space before ?, bracketPrefix = space between ? and [
            // NullSafe.DotPrefix stores space between ? and [ (like space between ? and . in MI)
            var singleDimNs = bracketPrefix.IsEmpty
                ? NullSafe.Instance
                : new NullSafe(Tree.RandomId(), bracketPrefix);

            return WithCalledMethods(new ArrayAccess(
                Tree.RandomId(),
                prefix,
                Markers.Build([singleDimNs]),
                target,
                new ArrayDimension(
                    Tree.RandomId(),
                    operatorSpace,
                    Markers.Empty,
                    new JRightPadded<Expression>(index, closeBracketSpace, Markers.Empty)
                ),
                _typeMapping?.Type(elementBinding)
            ), _typeMapping?.IndexerAccessors(elementBinding));
        }

        // Multi-dimensional null-conditional: x?[i, j]
        // Build nested ArrayAccess, innermost has NullSafe marker on dimension
        var firstArg = argList.Arguments[0];
        var firstIndex = Visit(firstArg.Expression);
        if (firstIndex is not Expression firstIndexExpr)
        {
            throw new InvalidOperationException($"Expected Expression but got {firstIndex?.GetType().Name}");
        }

        var firstBracketPrefix = ExtractSpaceBefore(argList.OpenBracketToken);
        _cursor = argList.OpenBracketToken.Span.End;
        // Re-parse first index since we moved cursor
        firstIndex = Visit(firstArg.Expression);
        firstIndexExpr = (Expression)firstIndex!;

        var firstSeparator = argList.Arguments.GetSeparator(0);
        var currentSpaceBeforeComma = ExtractSpaceBefore(firstSeparator);
        _cursor = firstSeparator.Span.End;

        var multiDimNs = firstBracketPrefix.IsEmpty
            ? NullSafe.Instance
            : new NullSafe(Tree.RandomId(), firstBracketPrefix);

        // Innermost ArrayAccess with NullSafe marker on the ArrayAccess
        ArrayAccess current = new ArrayAccess(
            Tree.RandomId(),
            prefix,
            Markers.Build([multiDimNs]),
            target,
            new ArrayDimension(
                Tree.RandomId(),
                operatorSpace,
                Markers.Empty,
                new JRightPadded<Expression>(firstIndexExpr, Space.Empty, Markers.Empty)
            ),
            null
        );

        // Wrap with subsequent indices
        for (int i = 1; i < argList.Arguments.Count; i++)
        {
            var arg = argList.Arguments[i];
            var indexExpr = Visit(arg.Expression);
            if (indexExpr is not Expression index)
            {
                throw new InvalidOperationException($"Expected Expression but got {indexExpr?.GetType().Name}");
            }

            bool isLastIndex = i == argList.Arguments.Count - 1;

            if (!isLastIndex)
            {
                var separator = argList.Arguments.GetSeparator(i);
                var nextSpaceBeforeComma = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;

                current = new ArrayAccess(
                    Tree.RandomId(),
                    currentSpaceBeforeComma,
                    Markers.Empty.Add(MultiDimensionalArray.Instance),
                    current,
                    new ArrayDimension(
                        Tree.RandomId(),
                        Space.Empty,
                        Markers.Empty,
                        new JRightPadded<Expression>(index, Space.Empty, Markers.Empty)
                    ),
                    null
                );
                currentSpaceBeforeComma = nextSpaceBeforeComma;
            }
            else
            {
                var closeBracketSpace = ExtractSpaceBefore(argList.CloseBracketToken);
                _cursor = argList.CloseBracketToken.Span.End;

                current = new ArrayAccess(
                    Tree.RandomId(),
                    currentSpaceBeforeComma,
                    Markers.Empty.Add(MultiDimensionalArray.Instance),
                    current,
                    new ArrayDimension(
                        Tree.RandomId(),
                        Space.Empty,
                        Markers.Empty,
                        new JRightPadded<Expression>(index, closeBracketSpace, Markers.Empty)
                    ),
                    _typeMapping?.Type(elementBinding)
                );
            }
        }

        return WithCalledMethods(current, _typeMapping?.IndexerAccessors(elementBinding));
    }

    /// <summary>
    /// Combines two spaces, preserving whitespace and comments from both.
    /// </summary>
    private static Space CombineSpaces(Space first, Space second)
    {
        if (first.IsEmpty) return second;
        if (second.IsEmpty) return first;

        var comments = new List<Comment>(first.Comments);
        comments.AddRange(second.Comments);
        return new Space(first.Whitespace + second.Whitespace, comments);
    }

    /// <summary>
    /// Helper method to process the WhenNotNull part of a conditional access with a given target.
    /// </summary>
    private Expression ProcessConditionalWhenNotNull(Space prefix, Expression target, Space operatorSpace, ExpressionSyntax whenNotNull)
    {
        if (whenNotNull is InvocationExpressionSyntax invocation &&
            invocation.Expression is MemberBindingExpressionSyntax memberBinding)
        {
            // Skip the . in the member binding
            var nullSafe = AdvancePastDotWithNullSafe(memberBinding.OperatorToken);
            var methodType = _typeMapping?.MethodType(invocation);

            Identifier name;
            JContainer<Expression>? typeParameters = null;

            if (memberBinding.Name is GenericNameSyntax genericName)
            {
                var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                _cursor = genericName.Identifier.Span.End;
                name = new Identifier(
                    Tree.RandomId(),
                    namePrefix,
                    Markers.Empty,
                    [],
                    genericName.Identifier.Text,
                    methodType,
                    null
                );
                typeParameters = ParseTypeArgumentList(genericName.TypeArgumentList);
            }
            else
            {
                var namePrefix = ExtractSpaceBefore(memberBinding.Name.Identifier);
                _cursor = memberBinding.Name.Identifier.Span.End;
                name = new Identifier(
                    Tree.RandomId(),
                    namePrefix,
                    Markers.Empty,
                    [],
                    memberBinding.Name.Identifier.Text,
                    methodType,
                    null
                );
            }

            var arguments = ParseArgumentList(invocation.ArgumentList);

            return new MethodInvocation(
                Tree.RandomId(),
                prefix,
                Markers.Build([nullSafe]),
                new JRightPadded<Expression>(target, operatorSpace, Markers.Empty),
                name,
                typeParameters,
                arguments,
                methodType
            );
        }
        else if (whenNotNull is InvocationExpressionSyntax invocationWithChain &&
                 invocationWithChain.Expression is MemberAccessExpressionSyntax)
        {
            // Terminal invocation on a member access chain: ?.b.c()
            var segment = ParseConditionalAccessSegment(target, operatorSpace, invocationWithChain);
            return segment switch
            {
                MethodInvocation mi => mi.WithPrefix(prefix),
                _ => segment
            };
        }
        else if (whenNotNull is ElementBindingExpressionSyntax elementBinding)
        {
            // x?.ToUpper()?[0] - element access after conditional method
            return ParseNullConditionalElementAccess(prefix, target, operatorSpace, elementBinding);
        }
        else if (whenNotNull is MemberBindingExpressionSyntax terminalBinding)
        {
            // Terminal field/property access: ?.f at end of chain
            var tbNullSafe = AdvancePastDotWithNullSafe(terminalBinding.OperatorToken);
            var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(terminalBinding) ?? (null, null);
            var namePrefix = ExtractSpaceBefore(terminalBinding.Name.Identifier);
            _cursor = terminalBinding.Name.Identifier.Span.End;
            var name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                terminalBinding.Name.Identifier.Text,
                memberType,
                memberFieldType
            );
            return new FieldAccess(
                Tree.RandomId(),
                prefix,
                Markers.Build([tbNullSafe]),
                target,
                new JLeftPadded<Identifier>(operatorSpace, name),
                memberType
            );
        }
        else if (whenNotNull is MemberAccessExpressionSyntax terminalMemberAccess)
        {
            // Terminal chain like ?.b.c at end
            var segment = ParseConditionalAccessSegment(target, operatorSpace, terminalMemberAccess);
            return ApplyConditionalAccessPrefix(segment, prefix);
        }
        else if (whenNotNull is ConditionalAccessExpressionSyntax innerConditional)
        {
            // More chained access - recurse
            Expression firstCall;
            if (innerConditional.Expression is InvocationExpressionSyntax innerInvocation &&
                innerInvocation.Expression is MemberBindingExpressionSyntax innerMemberBinding)
            {
                var innerNs = AdvancePastDotWithNullSafe(innerMemberBinding.OperatorToken);
                var firstMethodType = _typeMapping?.MethodType(innerInvocation);

                Identifier firstName;
                JContainer<Expression>? firstTypeParams = null;

                if (innerMemberBinding.Name is GenericNameSyntax genericName)
                {
                    var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                    _cursor = genericName.Identifier.Span.End;
                    firstName = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        genericName.Identifier.Text,
                        firstMethodType,
                        null
                    );
                    firstTypeParams = ParseTypeArgumentList(genericName.TypeArgumentList);
                }
                else
                {
                    var namePrefix = ExtractSpaceBefore(innerMemberBinding.Name.Identifier);
                    _cursor = innerMemberBinding.Name.Identifier.Span.End;
                    firstName = new Identifier(
                        Tree.RandomId(),
                        namePrefix,
                        Markers.Empty,
                        [],
                        innerMemberBinding.Name.Identifier.Text,
                        firstMethodType,
                        null
                    );
                }

                var firstArgs = ParseArgumentList(innerInvocation.ArgumentList);

                firstCall = new MethodInvocation(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Build([innerNs]),
                    new JRightPadded<Expression>(target, operatorSpace, Markers.Empty),
                    firstName,
                    firstTypeParams,
                    firstArgs,
                    firstMethodType
                );
            }
            else if (innerConditional.Expression is ElementBindingExpressionSyntax innerElementBinding)
            {
                // x?[0]?.Something - element access followed by more chained access
                firstCall = ParseNullConditionalElementAccess(Space.Empty, target, operatorSpace, innerElementBinding);
            }
            else
            {
                // Handles MemberAccessExpressionSyntax chains, invocations with MemberAccess, etc.
                firstCall = ParseConditionalAccessSegment(target, operatorSpace, innerConditional.Expression);
            }

            var innerOperatorSpace = ExtractSpaceBefore(innerConditional.OperatorToken);
            _cursor = innerConditional.OperatorToken.Span.End;

            return ProcessConditionalWhenNotNull(prefix, firstCall, innerOperatorSpace, innerConditional.WhenNotNull);
        }

        // For all other WhenNotNull patterns (ElementAccessExpression, PostfixUnary, etc.),
        // delegate to the general segment parser
        {
            var segment = ParseConditionalAccessSegment(target, operatorSpace, whenNotNull);
            return ApplyConditionalAccessPrefix(segment, prefix);
        }
    }

    /// <summary>
    /// Recursively parses an expression that appears inside a ConditionalAccessExpression context
    /// (e.g. as innerConditional.Expression). The expression may contain a MemberBindingExpressionSyntax
    /// at its root that needs the outer target wired in. Handles chains like .c.d, .c.d(), etc.
    /// Returns the result with Space.Empty prefix.
    /// </summary>
    private Expression ParseConditionalAccessSegment(Expression target, Space operatorSpace, ExpressionSyntax expression)
    {
        switch (expression)
        {
            case MemberBindingExpressionSyntax memberBinding:
            {
                var mbNs = AdvancePastDotWithNullSafe(memberBinding.OperatorToken);
                var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(memberBinding) ?? (null, null);
                Identifier name;
                if (memberBinding.Name is GenericNameSyntax genericName)
                {
                    var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                    _cursor = genericName.Identifier.Span.End;
                    name = new Identifier(
                        Tree.RandomId(), namePrefix, Markers.Empty,
                        [],
                        genericName.Identifier.Text, memberType,
                        memberFieldType
                        );
                    _cursor = genericName.TypeArgumentList.Span.End;
                }
                else
                {
                    var namePrefix = ExtractSpaceBefore(memberBinding.Name.Identifier);
                    _cursor = memberBinding.Name.Identifier.Span.End;
                    name = new Identifier(
                        Tree.RandomId(), namePrefix, Markers.Empty,
                        [],
                        memberBinding.Name.Identifier.Text, memberType,
                        memberFieldType
                        );
                }
                return new FieldAccess(
                    Tree.RandomId(), Space.Empty, Markers.Build([mbNs]),
                    target, new JLeftPadded<Identifier>(operatorSpace, name), memberType);
            }

            case MemberAccessExpressionSyntax memberAccess:
            {
                // Recursively parse the inner expression (e.g. MemberBinding or deeper MemberAccess)
                var inner = ParseConditionalAccessSegment(target, operatorSpace, memberAccess.Expression);
                var dotSpace = ExtractSpaceBefore(memberAccess.OperatorToken);
                _cursor = memberAccess.OperatorToken.Span.End;
                var (memberType, memberFieldType) = _typeMapping?.TypeAndFieldType(memberAccess) ?? (null, null);
                Identifier name;
                if (memberAccess.Name is GenericNameSyntax genericName)
                {
                    var namePrefix = ExtractSpaceBefore(genericName.Identifier);
                    _cursor = genericName.Identifier.Span.End;
                    name = new Identifier(
                        Tree.RandomId(), namePrefix, Markers.Empty,
                        [],
                        genericName.Identifier.Text, memberType,
                        memberFieldType
                        );
                    _cursor = genericName.TypeArgumentList.Span.End;
                }
                else
                {
                    var namePrefix = ExtractSpaceBefore(memberAccess.Name.Identifier);
                    _cursor = memberAccess.Name.Identifier.Span.End;
                    name = new Identifier(
                        Tree.RandomId(), namePrefix, Markers.Empty,
                        [],
                        memberAccess.Name.Identifier.Text, memberType,
                        memberFieldType
                        );
                }
                return new FieldAccess(
                    Tree.RandomId(), Space.Empty, Markers.Empty,
                    inner, new JLeftPadded<Identifier>(dotSpace, name), memberType);
            }

            case InvocationExpressionSyntax invocation:
            {
                JRightPadded<Expression> select;
                Identifier name;
                JContainer<Expression>? typeParams = null;
                NullSafe? nullSafeMarker = null;
                var methodType = _typeMapping?.MethodType(invocation);

                if (invocation.Expression is MemberBindingExpressionSyntax binding)
                {
                    nullSafeMarker = AdvancePastDotWithNullSafe(binding.OperatorToken);
                    if (binding.Name is GenericNameSyntax gn)
                    {
                        var np = ExtractSpaceBefore(gn.Identifier);
                        _cursor = gn.Identifier.Span.End;
                        name = new Identifier(
                            Tree.RandomId(), np, Markers.Empty,
                            [],
                            gn.Identifier.Text, methodType,
                            null
                            );
                        typeParams = ParseTypeArgumentList(gn.TypeArgumentList);
                    }
                    else
                    {
                        var np = ExtractSpaceBefore(binding.Name.Identifier);
                        _cursor = binding.Name.Identifier.Span.End;
                        name = new Identifier(
                            Tree.RandomId(), np, Markers.Empty,
                            [],
                            binding.Name.Identifier.Text, methodType,
                            null
                            );
                    }
                    select = new JRightPadded<Expression>(target, operatorSpace, Markers.Empty);
                }
                else if (invocation.Expression is MemberAccessExpressionSyntax memberAccess)
                {
                    var selectExpr = ParseConditionalAccessSegment(target, operatorSpace, memberAccess.Expression);
                    var dotSpace = ExtractSpaceBefore(memberAccess.OperatorToken);
                    _cursor = memberAccess.OperatorToken.Span.End;
                    if (memberAccess.Name is GenericNameSyntax gn)
                    {
                        var np = ExtractSpaceBefore(gn.Identifier);
                        _cursor = gn.Identifier.Span.End;
                        name = new Identifier(
                            Tree.RandomId(), np, Markers.Empty,
                            [],
                            gn.Identifier.Text, methodType,
                            null
                            );
                        typeParams = ParseTypeArgumentList(gn.TypeArgumentList);
                    }
                    else
                    {
                        var np = ExtractSpaceBefore(memberAccess.Name.Identifier);
                        _cursor = memberAccess.Name.Identifier.Span.End;
                        name = new Identifier(
                            Tree.RandomId(), np, Markers.Empty,
                            [],
                            memberAccess.Name.Identifier.Text, methodType,
                            null
                            );
                    }
                    select = new JRightPadded<Expression>(selectExpr, dotSpace, Markers.Empty);
                }
                else
                {
                    throw new InvalidOperationException(
                        $"Unsupported invocation expression in conditional access: {invocation.Expression.GetType().Name}");
                }

                var args = ParseArgumentList(invocation.ArgumentList);
                return new MethodInvocation(
                    Tree.RandomId(), Space.Empty,
                    nullSafeMarker != null ? Markers.Build([nullSafeMarker]) : Markers.Empty,
                    select, name, typeParams, args, methodType);
            }

            case ElementBindingExpressionSyntax elementBinding:
                return ParseNullConditionalElementAccess(Space.Empty, target, operatorSpace, elementBinding);

            case ElementAccessExpressionSyntax elemAccess:
            {
                // x?.Items[0] — member access + indexer in null-conditional chain
                // First parse the expression part (e.g., MemberBinding for Items)
                var indexed = ParseConditionalAccessSegment(target, operatorSpace, elemAccess.Expression);

                // Then parse the bracket arguments
                var bracketPrefix = ExtractSpaceBefore(elemAccess.ArgumentList.OpenBracketToken);
                _cursor = elemAccess.ArgumentList.OpenBracketToken.Span.End;

                var indexArg = (Expression)Visit(elemAccess.ArgumentList.Arguments[0].Expression)!;
                var closeBracketSpace = ExtractSpaceBefore(elemAccess.ArgumentList.CloseBracketToken);
                _cursor = elemAccess.ArgumentList.CloseBracketToken.Span.End;

                var dimension = new ArrayDimension(
                    Tree.RandomId(), bracketPrefix, Markers.Empty,
                    new JRightPadded<Expression>(indexArg, closeBracketSpace, Markers.Empty));

                return WithCalledMethods(new ArrayAccess(
                    Tree.RandomId(), Space.Empty, Markers.Empty,
                    indexed, dimension, _typeMapping?.Type(elemAccess)), _typeMapping?.IndexerAccessors(elemAccess));
            }

            case PostfixUnaryExpressionSyntax postfix:
            {
                // Null-forgiving operator: x?.Method()! — parse inner chain, then wrap
                var inner = ParseConditionalAccessSegment(target, operatorSpace, postfix.Operand);
                _cursor = postfix.OperatorToken.Span.End;
                return new CsUnary(
                    Tree.RandomId(), Space.Empty, Markers.Empty,
                    new JLeftPadded<CsUnary.OperatorKind>(Space.Empty, CsUnary.OperatorKind.SuppressNullableWarning),
                    inner, _typeMapping?.Type(postfix));
            }

            case AssignmentExpressionSyntax assignment:
            {
                // e.g., obj?.Event += handler
                var left = ParseConditionalAccessSegment(target, operatorSpace, assignment.Left);
                var opPrefix = ExtractSpaceBefore(assignment.OperatorToken);
                _cursor = assignment.OperatorToken.Span.End;
                var right = (Expression)Visit(assignment.Right)!;

                if (assignment.Kind() == SyntaxKind.SimpleAssignmentExpression)
                {
                    return new Assignment(
                        Tree.RandomId(), Space.Empty, Markers.Empty,
                        left, new JLeftPadded<Expression>(opPrefix, right),
                        _typeMapping?.Type(assignment));
                }
                else
                {
                    var opType = MapAssignmentOperator(assignment.Kind());
                    return WithCalledMethod(new AssignmentOperation(
                        Tree.RandomId(), Space.Empty, Markers.Empty,
                        left, new JLeftPadded<AssignmentOperation.OperatorType>(opPrefix, opType),
                        right, _typeMapping?.Type(assignment)), _typeMapping?.OperatorMethod(assignment));
                }
            }

            default:
                throw new InvalidOperationException(
                    $"Unsupported conditional access segment: {expression.GetType().Name}");
        }
    }

    private JContainer<Expression> ParseArgumentList(ArgumentListSyntax argList)
    {
        var argsPrefix = ExtractSpaceBefore(argList.OpenParenToken);
        _cursor = argList.OpenParenToken.Span.End;

        var args = new List<JRightPadded<Expression>>();
        for (int i = 0; i < argList.Arguments.Count; i++)
        {
            var arg = argList.Arguments[i];

            Expression expr;
            if (arg.NameColon != null)
            {
                // Named argument: name: value, which passes the parameter name
                var argPrefix = ExtractSpaceBefore(arg.NameColon.Name.Identifier);
                _cursor = arg.NameColon.Name.Identifier.Span.End;

                var (parameterType, parameter) = _typeMapping?.TypeAndFieldType(arg.NameColon.Name) ?? (null, null);
                var nameIdentifier = new Identifier(
                    Tree.RandomId(),
                    Space.Empty,
                    Markers.Empty,
                    [],
                    arg.NameColon.Name.Identifier.Text,
                    parameterType ?? parameter?.Type,
                    parameter
                );

                // Space before the colon
                var colonSpace = ExtractSpaceBefore(arg.NameColon.ColonToken);
                _cursor = arg.NameColon.ColonToken.Span.End;

                // Parse the value expression (may include ref modifier)
                var valueExpr = ParseArgumentExpression(arg);
                if (valueExpr is not Expression value)
                {
                    throw new InvalidOperationException($"Expected Expression but got {valueExpr?.GetType().Name}");
                }

                expr = new NamedExpression(
                    Tree.RandomId(),
                    argPrefix,
                    Markers.Empty,
                    new JRightPadded<Identifier>(nameIdentifier, colonSpace, Markers.Empty),
                    value
                );
            }
            else
            {
                // Positional argument (may include ref modifier)
                expr = ParseArgumentExpression(arg);
            }

            Space afterSpace = Space.Empty;
            if (i < argList.Arguments.Count - 1)
            {
                var separatorToken = argList.Arguments.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(argList.CloseParenToken);
            }
            args.Add(new JRightPadded<Expression>(expr, afterSpace, Markers.Empty));
        }

        // Handle empty argument list - capture any space before )
        if (args.Count == 0)
        {
            var emptySpace = ExtractSpaceBefore(argList.CloseParenToken);
            if (!string.IsNullOrEmpty(emptySpace.Whitespace) || emptySpace.Comments.Count > 0)
            {
                // Use an Empty element to hold the trailing space before )
                args.Add(new JRightPadded<Expression>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                    emptySpace,
                    Markers.Empty
                ));
            }
        }

        _cursor = argList.CloseParenToken.Span.End;

        return new JContainer<Expression>(argsPrefix, args, Markers.Empty);
    }

    /// <summary>
    /// Parses a type parameter list for generic types/methods, merging any constraint clauses
    /// into ConstrainedTypeParameter objects stored in J.TypeParameter.Bounds[0].
    /// Example: &lt;T, U&gt; where T : class, IDisposable where U : new()
    /// </summary>
    private JContainer<TypeParameter> ParseTypeParameterList(TypeParameterListSyntax typeParamList)
    {
        var containerPrefix = ExtractSpaceBefore(typeParamList.LessThanToken);
        _cursor = typeParamList.LessThanToken.Span.End;

        var typeParams = new List<JRightPadded<TypeParameter>>();
        for (var i = 0; i < typeParamList.Parameters.Count; i++)
        {
            var param = typeParamList.Parameters[i];
            var paramPrefix = ExtractPrefix(param);

            // Parse attribute lists on type parameter (e.g., [MaybeNull] T)
            var attrLists = new List<AttributeList>();
            foreach (var attrListSyntax in param.AttributeLists)
            {
                attrLists.Add((AttributeList)Visit(attrListSyntax)!);
            }

            // Parse variance modifier (in/out) if present
            JLeftPadded<ConstrainedTypeParameter.VarianceKind>? variance = null;
            if (param.VarianceKeyword.IsKind(SyntaxKind.InKeyword))
            {
                var varPrefix = ExtractSpaceBefore(param.VarianceKeyword);
                _cursor = param.VarianceKeyword.Span.End;
                variance = new JLeftPadded<ConstrainedTypeParameter.VarianceKind>(
                    varPrefix, ConstrainedTypeParameter.VarianceKind.In);
            }
            else if (param.VarianceKeyword.IsKind(SyntaxKind.OutKeyword))
            {
                var varPrefix = ExtractSpaceBefore(param.VarianceKeyword);
                _cursor = param.VarianceKeyword.Span.End;
                variance = new JLeftPadded<ConstrainedTypeParameter.VarianceKind>(
                    varPrefix, ConstrainedTypeParameter.VarianceKind.Out);
            }

            // Parse the type parameter name
            var namePrefix = ExtractSpaceBefore(param.Identifier);
            _cursor = param.Identifier.Span.End;
            var type = _typeMapping?.TypeParameterType(param);
            var name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                param.Identifier.Text,
                type,
                null
            );

            // After space is before the comma or closing >
            Space afterSpace;
            if (i < typeParamList.Parameters.Count - 1)
            {
                var separator = typeParamList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(typeParamList.GreaterThanToken);
            }

            // Create a ConstrainedTypeParameter without constraint data
            // (constraints will be merged later via MergeConstraintClauses)
            var ctp = new ConstrainedTypeParameter(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                attrLists,
                variance,
                name,
                null, // WhereConstraint
                null, // Constraints
                type
            );

            // Wrap in J.TypeParameter with the ConstrainedTypeParameter in Bounds[0]
            var bounds = new JContainer<TypeTree>(
                Space.Empty,
                [new JRightPadded<TypeTree>(ctp, Space.Empty, Markers.Empty)],
                Markers.Empty
            );

            var typeParam = new TypeParameter(
                Tree.RandomId(),
                paramPrefix,
                Markers.Empty,
                [],    // Annotations
                [],    // Modifiers
                name,  // Name
                bounds
            );

            typeParams.Add(new JRightPadded<TypeParameter>(typeParam, afterSpace, Markers.Empty));
        }

        _cursor = typeParamList.GreaterThanToken.Span.End;

        return new JContainer<TypeParameter>(containerPrefix, typeParams, Markers.Empty);
    }

    /// <summary>
    /// Parses constraint clauses (where T : ...) and merges them into the corresponding type parameters.
    /// Must be called after primary constructor and base list parsing to maintain correct cursor position.
    /// </summary>
    private JContainer<TypeParameter> MergeConstraintClauses(
        JContainer<TypeParameter> typeParameters,
        SyntaxList<TypeParameterConstraintClauseSyntax> constraintClauses)
    {
        if (constraintClauses.Count == 0) return typeParameters;

        var typeParams = typeParameters.Elements.Select(e => e).ToList();

        int whereOrder = 0;
        foreach (var clause in constraintClauses)
        {
            var cursorBeforeClause = _cursor;
            // Space before "where" keyword
            var wherePrefix = ExtractSpaceBefore(clause.WhereKeyword);
            _cursor = clause.WhereKeyword.Span.End;

            // Parse the constraint name identifier (e.g., T in "where T :")
            var constraintNamePrefix = ExtractSpaceBefore(clause.Name.Identifier);
            _cursor = clause.Name.Identifier.Span.End;
            var whereIdentifier = new Identifier(
                Tree.RandomId(),
                constraintNamePrefix,
                Markers.Empty,
                [],
                clause.Name.Identifier.Text,
                _typeMapping?.Type(clause.Name),
                null
            );

            // Space before colon
            var beforeColon = ExtractSpaceBefore(clause.ColonToken);
            _cursor = clause.ColonToken.Span.End;

            var whereConstraint = new JLeftPadded<Identifier>(wherePrefix, whereIdentifier);

            // Parse individual constraints
            var constraints = new List<JRightPadded<Expression>>();
            for (var i = 0; i < clause.Constraints.Count; i++)
            {
                var constraint = clause.Constraints[i];
                var constraintExpr = ParseConstraintExpression(constraint);

                Space constraintAfterSpace;
                if (i < clause.Constraints.Count - 1)
                {
                    var separator = clause.Constraints.GetSeparator(i);
                    constraintAfterSpace = ExtractSpaceBefore(separator);
                    _cursor = separator.Span.End;
                }
                else
                {
                    constraintAfterSpace = Space.Empty;
                }

                constraints.Add(new JRightPadded<Expression>(constraintExpr, constraintAfterSpace, Markers.Empty));
            }

            var constraintsContainer = new JContainer<Expression>(beforeColon, constraints, Markers.Empty);

            // Find the matching type parameter and update its ConstrainedTypeParameter
            var paramName = clause.Name.Identifier.Text;
            bool merged = false;
            for (var pi = 0; pi < typeParams.Count; pi++)
            {
                var tp = typeParams[pi];
                if (tp.Element.Bounds != null)
                {
                    var ctp = (ConstrainedTypeParameter)tp.Element.Bounds.Elements[0].Element;
                    if (ctp.Name.SimpleName == paramName)
                    {
                        if (ctp.WhereConstraint != null)
                        {
                            // Duplicate where clause for same type param — create a separate
                            // synthetic type parameter entry so both where clauses round-trip
                            var dupCtp = new ConstrainedTypeParameter(
                                Tree.RandomId(), Space.Empty, Markers.Empty,
                                [], null, whereIdentifier, whereConstraint, constraintsContainer, whereIdentifier.Type);
                            var syntheticTp = new TypeParameter(
                                Tree.RandomId(), Space.Empty, Markers.Empty, [], [],
                                new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], paramName, null, null),
                                new JContainer<TypeTree>(Space.Empty,
                                    [new JRightPadded<TypeTree>(dupCtp, Space.Empty, Markers.Empty)],
                                    Markers.Build([new ImplicitTypeParameters(Tree.RandomId())])));
                            typeParams.Add(new JRightPadded<TypeParameter>(syntheticTp, Space.Empty, Markers.Empty));
                            merged = true;
                        }
                        else
                        {
                            var updatedCtp = ctp.WithWhereConstraint(whereConstraint).WithConstraints(constraintsContainer)
                                .WithMarkers(ctp.Markers.Add(new WhereClauseOrder(Tree.RandomId(), whereOrder)));
                            var updatedBounds = new JContainer<TypeTree>(
                                tp.Element.Bounds!.Before,
                                [new JRightPadded<TypeTree>(updatedCtp, Space.Empty, Markers.Empty)],
                                tp.Element.Bounds.Markers
                            );
                            typeParams[pi] = tp.WithElement(tp.Element.WithBounds(updatedBounds));
                            merged = true;
                        }
                        break;
                    }
                }
            }
            if (!merged)
            {
                // Unmatched constraint — create a synthetic type parameter to hold it
                var ctp = new ConstrainedTypeParameter(
                    Tree.RandomId(), Space.Empty, Markers.Empty,
                    [], null, whereIdentifier, whereConstraint, constraintsContainer, whereIdentifier.Type);
                var syntheticTp = new TypeParameter(
                    Tree.RandomId(), Space.Empty, Markers.Empty, [], [],
                    new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], paramName, null, null),
                    new JContainer<TypeTree>(Space.Empty,
                        [new JRightPadded<TypeTree>(ctp, Space.Empty, Markers.Empty)],
                        Markers.Build([new ImplicitTypeParameters(Tree.RandomId())])));
                typeParams.Add(new JRightPadded<TypeParameter>(syntheticTp, Space.Empty, Markers.Empty));
            }
            whereOrder++;
        }

        return new JContainer<TypeParameter>(typeParameters.Before, typeParams, typeParameters.Markers);
    }

    /// <summary>
    /// Parses a single type parameter constraint into an Expression.
    /// Type constraints (e.g., IDisposable) are parsed as TypeTree (which extends Expression).
    /// Other constraints (class, struct, new(), default) are parsed as their respective Cs types.
    /// </summary>
    private Expression ParseConstraintExpression(TypeParameterConstraintSyntax constraint)
    {
        switch (constraint)
        {
            case TypeConstraintSyntax typeConstraint:
            {
                // Use VisitType instead of Visit to handle types like NullableTypeSyntax
                // that don't have a dedicated Roslyn visitor override
                return (Expression)VisitType(typeConstraint.Type)!;
            }

            case ClassOrStructConstraintSyntax classOrStruct:
            {
                var prefix = ExtractSpaceBefore(classOrStruct.ClassOrStructKeyword);
                _cursor = classOrStruct.ClassOrStructKeyword.Span.End;
                bool nullable = classOrStruct.QuestionToken != default;
                if (nullable)
                {
                    _cursor = classOrStruct.QuestionToken.Span.End;
                }
                var kind = classOrStruct.ClassOrStructKeyword.IsKind(SyntaxKind.ClassKeyword)
                    ? ClassOrStructConstraint.TypeKind.Class
                    : ClassOrStructConstraint.TypeKind.Struct;
                return new ClassOrStructConstraint(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    kind,
                    nullable
                );
            }

            case ConstructorConstraintSyntax newConstraint:
            {
                var prefix = ExtractSpaceBefore(newConstraint.NewKeyword);
                _cursor = newConstraint.NewKeyword.Span.End;
                var parenthesisPrefix = ExtractSpaceBefore(newConstraint.OpenParenToken);
                _cursor = newConstraint.OpenParenToken.Span.End;
                var inside = ExtractSpaceBefore(newConstraint.CloseParenToken);
                _cursor = newConstraint.CloseParenToken.Span.End;
                return new ConstructorConstraint(
                    Tree.RandomId(),
                    prefix,
                    parenthesisPrefix == Space.Empty && inside == Space.Empty
                        ? Markers.Empty
                        : Markers.Build([new ConstraintParentheses(Tree.RandomId(), parenthesisPrefix, inside)])
                );
            }

            case DefaultConstraintSyntax defaultConstraint:
            {
                var prefix = ExtractSpaceBefore(defaultConstraint.DefaultKeyword);
                _cursor = defaultConstraint.DefaultKeyword.Span.End;
                return new DefaultConstraint(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty
                );
            }

            case AllowsConstraintClauseSyntax allowsConstraint:
            {
                var prefix = ExtractSpaceBefore(allowsConstraint.AllowsKeyword);
                _cursor = allowsConstraint.AllowsKeyword.Span.End;

                var constraints = new List<JRightPadded<Expression>>();
                for (var i = 0; i < allowsConstraint.Constraints.Count; i++)
                {
                    var c = allowsConstraint.Constraints[i];
                    Expression expr;
                    switch (c)
                    {
                        case RefStructConstraintSyntax refStruct:
                        {
                            var refPrefix = ExtractSpaceBefore(refStruct.RefKeyword);
                            _cursor = refStruct.StructKeyword.Span.End;
                            expr = new RefStructConstraint(Tree.RandomId(), refPrefix, Markers.Empty);
                            break;
                        }
                        default:
                            throw new NotSupportedException($"Unknown allows constraint type: {c.GetType().Name}");
                    }

                    Space afterSpace;
                    if (i < allowsConstraint.Constraints.SeparatorCount)
                    {
                        var separator = allowsConstraint.Constraints.GetSeparator(i);
                        afterSpace = ExtractSpaceBefore(separator);
                        _cursor = separator.Span.End;
                    }
                    else
                    {
                        afterSpace = Space.Empty;
                    }

                    constraints.Add(new JRightPadded<Expression>(expr, afterSpace, Markers.Empty));
                }

                // Move the first constraint's prefix to the container's Before space,
                // so "allows <space> ref struct" prints correctly.
                var containerBefore = Space.Empty;
                if (constraints.Count > 0)
                {
                    containerBefore = constraints[0].Element.Prefix;
                    var first = constraints[0];
                    var stripped = first.Element switch
                    {
                        RefStructConstraint rsc => (Expression)rsc.WithPrefix(Space.Empty),
                        _ => first.Element
                    };
                    constraints[0] = new JRightPadded<Expression>(stripped, first.After, first.Markers);
                }

                return new AllowsConstraintClause(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    new JContainer<Expression>(containerBefore, constraints, Markers.Empty)
                );
            }

            default:
                throw new NotSupportedException($"Unknown constraint type: {constraint.GetType().Name}");
        }
    }

    /// <summary>
    /// Parses a primary constructor parameter list for C# 12 classes/structs.
    /// Returns a synthesized MethodDeclaration following the Kotlin pattern.
    /// Example: class Foo(int x, string y) { }
    /// </summary>
    private MethodDeclaration ParsePrimaryConstructor(ParameterListSyntax paramList)
    {
        var methodType = _typeMapping?.MethodType(paramList);
        var paramsContainer = ParseParameterList(paramList);

        // Create a synthesized method name with Implicit marker (following Kotlin pattern)
        var methodName = new Identifier(
            Tree.RandomId(),
            Space.Empty,
            Markers.Build([new Implicit(Tree.RandomId())]),
            [],
            "<constructor>",
            methodType,
            null
        );

        // Create the synthesized MethodDeclaration with PrimaryConstructor marker
        return new MethodDeclaration(
            Tree.RandomId(),
            Space.Empty,
            Markers.Build([new PrimaryConstructor(Tree.RandomId())]),
            [],      // LeadingAnnotations
            [],      // Modifiers
            null,    // TypeParameters
            null,    // ReturnType (constructors don't have return types)
            methodName,
            paramsContainer,
            [],      // DimensionsAfterName
            null,    // Throws
            null,    // Body
            null,    // DefaultValue
            methodType
        );
    }

    /// <summary>
    /// The types a union's value can be, <c>(Cat, Dog)</c>, which Roslyn has as parameters without names.
    /// </summary>
    private JContainer<TypeTree> ParseUnionCases(ParameterListSyntax cases)
    {
        var before = ExtractSpaceBefore(cases.OpenParenToken);
        _cursor = cases.OpenParenToken.Span.End;

        var types = new List<JRightPadded<TypeTree>>();
        for (var i = 0; i < cases.Parameters.Count; i++)
        {
            var type = VisitType(cases.Parameters[i].Type) ??
                       throw new InvalidOperationException($"Unable to parse union case: {cases.Parameters[i]}");
            var next = i < cases.Parameters.SeparatorCount ? cases.Parameters.GetSeparator(i) : cases.CloseParenToken;
            types.Add(new JRightPadded<TypeTree>(type, ExtractSpaceBefore(next), Markers.Empty));
            _cursor = next.Span.End;
        }

        _cursor = cases.CloseParenToken.Span.End;
        return new JContainer<TypeTree>(before, types, Markers.Empty);
    }

    /// <summary>
    /// Parses an argument expression, handling ref/out/in modifiers and declaration expressions.
    /// </summary>
    private Expression ParseArgumentExpression(ArgumentSyntax arg)
    {
        // Check for ref/out/in modifier
        if (!arg.RefKindKeyword.IsKind(SyntaxKind.None))
        {
            // Capture space before the ref/out/in keyword
            var refPrefix = ExtractSpaceBefore(arg.RefKindKeyword);

            var refKind = arg.RefKindKeyword.Kind() switch
            {
                SyntaxKind.OutKeyword => RefKind.Out,
                SyntaxKind.RefKeyword => RefKind.Ref,
                SyntaxKind.InKeyword => RefKind.In,
                _ => throw new InvalidOperationException($"Unexpected ref kind: {arg.RefKindKeyword.Kind()}")
            };

            // Move cursor past the ref keyword
            _cursor = arg.RefKindKeyword.Span.End;

            Expression innerExpr;
            if (arg.Expression is DeclarationExpressionSyntax declExpr)
            {
                // out var x, out int result
                innerExpr = ParseDeclarationExpression(declExpr);
            }
            else
            {
                // ref x, out result, in value
                var exprResult = Visit(arg.Expression);
                if (exprResult is not Expression e)
                {
                    throw new InvalidOperationException($"Expected Expression but got {exprResult?.GetType().Name}");
                }
                innerExpr = e;
            }

            return new RefExpression(
                Tree.RandomId(),
                refPrefix,
                Markers.Empty,
                refKind,
                innerExpr
            );
        }
        else
        {
            // Regular positional argument without ref modifier
            var argExpr = Visit(arg.Expression);
            if (argExpr is not Expression e)
            {
                throw new InvalidOperationException($"Expected Expression but got {argExpr?.GetType().Name}");
            }
            return e;
        }
    }

    /// <summary>
    /// Parses a declaration expression (e.g., "var x" in "out var x").
    /// </summary>
    private DeclarationExpression ParseDeclarationExpression(DeclarationExpressionSyntax declExpr)
    {
        var prefix = ExtractPrefix(declExpr);

        // Parse the type (var or explicit type)
        var typeExpr = VisitType(declExpr.Type);

        // Parse the variable designation
        Expression variables = ParseVariableDesignation(declExpr.Designation, _typeMapping?.Type(declExpr));

        return new DeclarationExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            typeExpr,
            variables
        );
    }

    public override J VisitDeclarationExpression(DeclarationExpressionSyntax node)
    {
        return ParseDeclarationExpression(node);
    }

    private VariableDesignation? ParseDesignation(VariableDesignationSyntax? designation, JavaType? type) =>
        designation != null ? (VariableDesignation)ParseVariableDesignation(designation, type) : null;

    /// <param name="type">The type of the whole declaration, which a discard or a list of variables has no symbol for.</param>
    private Expression ParseVariableDesignation(VariableDesignationSyntax designation, JavaType? type)
    {
        if (designation is SingleVariableDesignationSyntax singleVar)
        {
            var varPrefix = ExtractSpaceBefore(singleVar.Identifier);
            _cursor = singleVar.Identifier.Span.End;

            var variable = _typeMapping?.VariableType(singleVar);
            var varName = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                singleVar.Identifier.Text,
                variable?.Type,
                variable
            );

            return new SingleVariableDesignation(
                Tree.RandomId(),
                varPrefix,
                Markers.Empty,
                varName
            );
        }
        else if (designation is DiscardDesignationSyntax discard)
        {
            var discardPrefix = ExtractSpaceBefore(discard.UnderscoreToken);
            _cursor = discard.UnderscoreToken.Span.End;

            var discardName = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                "_",
                type,
                null
            );

            return new DiscardVariableDesignation(
                Tree.RandomId(),
                discardPrefix,
                Markers.Empty,
                discardName
            );
        }
        else if (designation is ParenthesizedVariableDesignationSyntax parenDesig)
        {
            var parenPrefix = ExtractSpaceBefore(parenDesig.OpenParenToken);
            _cursor = parenDesig.OpenParenToken.Span.End;

            var variables = new List<JRightPadded<VariableDesignation>>();
            for (int i = 0; i < parenDesig.Variables.Count; i++)
            {
                var v = parenDesig.Variables[i];
                var varExpr = (VariableDesignation)ParseVariableDesignation(v, _typeMapping?.PatternType(v));

                Space afterSpace = Space.Empty;
                if (i < parenDesig.Variables.Count - 1)
                {
                    var separator = parenDesig.Variables.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(separator);
                    _cursor = separator.Span.End;
                }
                else
                {
                    afterSpace = ExtractSpaceBefore(parenDesig.CloseParenToken);
                }
                variables.Add(new JRightPadded<VariableDesignation>(varExpr, afterSpace, Markers.Empty));
            }
            _cursor = parenDesig.CloseParenToken.Span.End;

            return new ParenthesizedVariableDesignation(
                Tree.RandomId(),
                parenPrefix,
                Markers.Empty,
                new JContainer<VariableDesignation>(Space.Empty, variables, Markers.Empty),
                type
            );
        }
        else
        {
            throw new InvalidOperationException($"Unsupported designation type: {designation.GetType().Name}");
        }
    }

    private JContainer<Expression> ParseTypeArgumentList(TypeArgumentListSyntax typeArgList)
    {
        var typeArgsPrefix = ExtractSpaceBefore(typeArgList.LessThanToken);
        _cursor = typeArgList.LessThanToken.Span.End;

        var typeArgs = new List<JRightPadded<Expression>>();
        for (int i = 0; i < typeArgList.Arguments.Count; i++)
        {
            var typeArg = typeArgList.Arguments[i];
            var typeExpr = VisitType(typeArg);
            if (typeExpr is not Expression expr)
            {
                throw new InvalidOperationException($"Expected Expression but got {typeExpr?.GetType().Name}");
            }

            Space afterSpace = Space.Empty;
            if (i < typeArgList.Arguments.Count - 1)
            {
                var separatorToken = typeArgList.Arguments.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(typeArgList.GreaterThanToken);
            }
            typeArgs.Add(new JRightPadded<Expression>(expr, afterSpace, Markers.Empty));
        }

        _cursor = typeArgList.GreaterThanToken.Span.End;

        return new JContainer<Expression>(typeArgsPrefix, typeArgs, Markers.Empty);
    }

    /// <summary>
    /// Parses a VariableDeclarationSyntax (type + variables) into a VariableDeclarations.
    /// Used by VisitLocalDeclarationStatement and VisitFixedStatement.
    /// </summary>
    public override J VisitVariableDeclaration(VariableDeclarationSyntax node)
    {
        // Don't extract prefix here — let VisitType capture any space before the type
        // as the type expression's prefix. This prevents the space between preceding
        // modifiers (e.g. "const") and the type from being assigned to the
        // VariableDeclarations prefix, which callers like VisitLocalDeclarationStatement
        // overwrite with the statement-level prefix.

        // Parse the type
        var modifiers = new List<Modifier>();
        var typeExpr = VisitDeclarationType(node.Type, modifiers);

        // Parse variables
        var variables = new List<JRightPadded<NamedVariable>>();
        for (int i = 0; i < node.Variables.Count; i++)
        {
            var v = node.Variables[i];
            var varPrefix = ExtractPrefix(v);

            // Parse the variable name
            var namePrefix = ExtractSpaceBefore(v.Identifier);
            _cursor = v.Identifier.Span.End;

            // Handle fixed buffer brackets: fixed bool _Type1[10]
            var nameText = v.Identifier.Text;
            if (v.ArgumentList != null)
            {
                nameText = _source[v.Identifier.SpanStart..v.ArgumentList.Span.End];
                _cursor = v.ArgumentList.Span.End;
            }

            var localDeclVarType = _typeMapping?.VariableType(v);
            var name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                nameText,
                localDeclVarType?.Type,
                localDeclVarType
            );

            // Parse initializer if present
            JLeftPadded<Expression>? initializer = null;
            if (v.Initializer != null)
            {
                var equalsPrefix = ExtractSpaceBefore(v.Initializer.EqualsToken);
                _cursor = v.Initializer.EqualsToken.Span.End;

                var initExpr = Visit(v.Initializer.Value);
                if (initExpr is Expression expr)
                {
                    initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
                }
            }

            var namedVar = new NamedVariable(
                Tree.RandomId(),
                varPrefix,
                Markers.Empty,
                name,
                [],
                initializer,
                _typeMapping?.VariableType(v)
            );

            // Handle comma separator for multiple variables
            Space afterSpace = Space.Empty;
            if (i < node.Variables.Count - 1)
            {
                var separatorToken = node.Variables.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }

            variables.Add(new JRightPadded<NamedVariable>(namedVar, afterSpace, Markers.Empty));
        }

        return new VariableDeclarations(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            [],
            modifiers,
            typeExpr,
            null,
            [],
            variables
        );
    }

    /// <summary>
    /// Visits the type of a local, of a <c>for</c>, <c>foreach</c> or <c>using</c> variable. Roslyn makes the
    /// <c>scoped</c> of <c>scoped Span&lt;byte&gt; buffer</c> part of the type, but it is a modifier of the
    /// declaration, as it is of a parameter, so it is added to <paramref name="modifiers"/>.
    /// </summary>
    private TypeTree? VisitDeclarationType(TypeSyntax type, List<Modifier> modifiers)
    {
        if (type is ScopedTypeSyntax scoped)
        {
            var scopedPrefix = ExtractSpaceBefore(scoped.ScopedKeyword);
            _cursor = scoped.ScopedKeyword.Span.End;
            modifiers.Add(CreateModifier(scopedPrefix, scoped.ScopedKeyword));
            type = scoped.Type;
        }
        return VisitType(type);
    }

    public override J VisitLocalDeclarationStatement(LocalDeclarationStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse await/using keywords (not included in node.Modifiers)
        var modifiers = new List<Modifier>();
        if (node.AwaitKeyword != default)
        {
            var awaitPrefix = ExtractSpaceBefore(node.AwaitKeyword);
            _cursor = node.AwaitKeyword.Span.End;
            modifiers.Add(CreateModifier(awaitPrefix, node.AwaitKeyword));
        }
        if (node.UsingKeyword != default)
        {
            var usingPrefix = ExtractSpaceBefore(node.UsingKeyword);
            _cursor = node.UsingKeyword.Span.End;
            modifiers.Add(CreateModifier(usingPrefix, node.UsingKeyword));
        }

        // Parse modifiers (const, etc.)
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the variable declaration (type + variables)
        var varDecl = (VariableDeclarations)Visit(node.Declaration)!;

        // Capture whitespace before the semicolon into _pendingSemicolonSpace
        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        // Merge modifiers and prefix from the statement level into the VariableDeclarations,
        // ahead of the declaration's own scoped
        return varDecl.WithPrefix(prefix).WithModifiers([.. modifiers, .. varDecl.Modifiers]);
    }

    public override J VisitFieldDeclaration(FieldDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the variable declaration
        var declaration = node.Declaration;

        // Parse the type
        var typeExpr = VisitType(declaration.Type);

        // Parse variables
        var variables = new List<JRightPadded<NamedVariable>>();
        for (int i = 0; i < declaration.Variables.Count; i++)
        {
            var v = declaration.Variables[i];
            var varPrefix = ExtractPrefix(v);

            // Parse the variable name
            var namePrefix = ExtractSpaceBefore(v.Identifier);
            _cursor = v.Identifier.Span.End;

            // Handle fixed buffer brackets: fixed bool _Type1[10]
            var nameText = v.Identifier.Text;
            if (v.ArgumentList != null)
            {
                nameText = _source[v.Identifier.SpanStart..v.ArgumentList.Span.End];
                _cursor = v.ArgumentList.Span.End;
            }

            var fieldDeclVarType = _typeMapping?.VariableType(v);
            var name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                nameText,
                fieldDeclVarType?.Type,
                fieldDeclVarType
            );

            // Parse initializer if present
            JLeftPadded<Expression>? initializer = null;
            if (v.Initializer != null)
            {
                var equalsPrefix = ExtractSpaceBefore(v.Initializer.EqualsToken);
                _cursor = v.Initializer.EqualsToken.Span.End;

                var initExpr = Visit(v.Initializer.Value);
                if (initExpr is Expression expr)
                {
                    initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
                }
            }

            var namedVar = new NamedVariable(
                Tree.RandomId(),
                varPrefix,
                Markers.Empty,
                name,
                [],
                initializer,
                _typeMapping?.VariableType(v)
            );

            // Handle comma separator for multiple variables
            Space afterSpace = Space.Empty;
            if (i < declaration.Variables.Count - 1)
            {
                var separatorToken = declaration.Variables.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }

            variables.Add(new JRightPadded<NamedVariable>(namedVar, afterSpace, Markers.Empty));
        }

        // Capture space before semicolon into _pendingSemicolonSpace
        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        var varDecl = new VariableDeclarations(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            Markers.Empty,
            [],
            modifiers,
            typeExpr,
            null,
            [],
            variables
        );

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                varDecl
            );
        }

        return varDecl;
    }

    public override J VisitEventFieldDeclaration(EventFieldDeclarationSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse attribute lists
        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers — includes the 'event' keyword
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse the 'event' keyword as a modifier
        var eventPrefix = ExtractSpaceBefore(node.EventKeyword);
        _cursor = node.EventKeyword.Span.End;
        modifiers.Add(new Modifier(
            Tree.RandomId(),
            eventPrefix,
            Markers.Empty,
            Modifier.ModifierType.LanguageExtension,
            [],
            "event"
        ));

        // Parse the variable declaration (same as field declaration)
        var declaration = node.Declaration;

        // Parse the type
        var typeExpr = VisitType(declaration.Type);

        // Parse variables
        var variables = new List<JRightPadded<NamedVariable>>();
        for (int i = 0; i < declaration.Variables.Count; i++)
        {
            var v = declaration.Variables[i];
            var varPrefix = ExtractPrefix(v);

            var namePrefix = ExtractSpaceBefore(v.Identifier);
            _cursor = v.Identifier.Span.End;
            var eventFieldVarType = _typeMapping?.VariableType(v);
            var name = new Identifier(
                Tree.RandomId(),
                namePrefix,
                Markers.Empty,
                [],
                v.Identifier.Text,
                eventFieldVarType?.Type,
                eventFieldVarType
            );

            JLeftPadded<Expression>? initializer = null;
            if (v.Initializer != null)
            {
                var equalsPrefix = ExtractSpaceBefore(v.Initializer.EqualsToken);
                _cursor = v.Initializer.EqualsToken.Span.End;

                var initExpr = Visit(v.Initializer.Value);
                if (initExpr is Expression expr)
                {
                    initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
                }
            }

            var namedVar = new NamedVariable(
                Tree.RandomId(),
                varPrefix,
                Markers.Empty,
                name,
                [],
                initializer,
                _typeMapping?.VariableType(v)
            );

            Space afterSpace = Space.Empty;
            if (i < declaration.Variables.Count - 1)
            {
                var separatorToken = declaration.Variables.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }

            variables.Add(new JRightPadded<NamedVariable>(namedVar, afterSpace, Markers.Empty));
        }

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;

        var varDecl = new VariableDeclarations(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            Markers.Empty,
            [],
            modifiers,
            typeExpr,
            null,
            [],
            variables
        );

        if (attributeLists.Count > 0)
        {
            return new AnnotatedStatement(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                attributeLists,
                varDecl
            );
        }

        return varDecl;
    }

    public override J VisitLocalFunctionStatement(LocalFunctionStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var attributeLists = new List<AttributeList>();
        foreach (var attrList in node.AttributeLists)
        {
            attributeLists.Add((AttributeList)Visit(attrList)!);
        }
        var declarationPrefix = ExtractPrefixAfter(node.AttributeLists);

        // Parse modifiers (async, static, etc.)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // Parse return type
        var returnType = VisitType(node.ReturnType);

        // Parse the function name
        var namePrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var name = new Identifier(
            Tree.RandomId(),
            namePrefix,
            Markers.Empty,
            [],
            node.Identifier.Text,
            _typeMapping?.MethodType(node),
            null
        );

        // Parse type parameters (e.g., <T, U>)
        JContainer<TypeParameter>? typeParameters = null;
        if (node.TypeParameterList != null)
        {
            typeParameters = ParseTypeParameterList(node.TypeParameterList);
        }

        var paramsContainer = ParseParameterList(node.ParameterList);

        // Merge constraint clauses into type parameters (constraints appear after params in source)
        if (typeParameters != null && node.ConstraintClauses.Count > 0)
        {
            typeParameters = MergeConstraintClauses(typeParameters, node.ConstraintClauses);
        }

        // Parse body
        Block? body = null;
        if (node.Body != null)
        {
            body = (Block)VisitBlock(node.Body);
        }
        else if (node.ExpressionBody != null)
        {
            body = BuildExpressionBodiedBlock(node.ExpressionBody, node.SemicolonToken);
        }
        else if (node.SemicolonToken != default)
        {
            // An extern local function: [DllImport("lib")] static extern int Native(int x);
            body = SemicolonBody(node.SemicolonToken);
        }

        var localFunction = new MethodDeclaration(
            Tree.RandomId(),
            attributeLists.Count > 0 ? declarationPrefix : prefix,
            node.ExpressionBody != null
                ? Markers.Build([new ExpressionBodied(Tree.RandomId())])
                : Markers.Empty,
            [],
            modifiers,
            typeParameters,
            returnType,
            name,
            paramsContainer,
            [], // DimensionsAfterName
            null, // Throws
            body,
            null, // DefaultValue
            _typeMapping?.MethodType(node)
        );

        return WithAttributeLists(prefix, attributeLists, localFunction);
    }

    /// <summary>
    /// Wraps an InitializerExpressionSyntax into a J.Block containing a single
    /// StatementExpression(InitializerExpression). Used for NewClass.body.
    /// </summary>
    private Block WrapInitializerAsBlock(InitializerExpressionSyntax initSyntax)
    {
        var initExpr = (InitializerExpression)VisitInitializerExpression(initSyntax);
        // Wrap InitializerExpression in a Block. The Block prefix gets the space before the initializer.
        // Move the InitializerExpression prefix to the Block prefix.
        var blockPrefix = initExpr.Prefix;
        initExpr = initExpr.WithPrefix(Space.Empty);
        return new Block(
            Tree.RandomId(),
            blockPrefix,
            Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            [new JRightPadded<Statement>(
                new ExpressionStatement(Tree.RandomId(), initExpr),
                Space.Empty,
                Markers.Empty
            )],
            Space.Empty
        );
    }

    private TypeTree? VisitType(TypeSyntax type)
    {
        var savedCursor = _cursor;
        var prefix = ExtractPrefix(type);

        if (type is PredefinedTypeSyntax predefined)
        {
            _cursor = predefined.Keyword.Span.End;

            // Types without a Java Primitive mapping — treat as Identifier
            var kind = MapPredefinedType(predefined.Keyword.Kind());
            if (kind == JavaType.PrimitiveKind.None)
            {
                return new Identifier(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    [],
                    predefined.Keyword.Text,
                    _typeMapping?.Type(predefined),
                    null
                );
            }
            return new Primitive(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                kind
            );
        }
        else if (type is IdentifierNameSyntax identifier)
        {
            // Could be 'var' or a user-defined type
            _cursor = identifier.Identifier.Span.End;
            if (identifier.Identifier.Text == "var")
            {
                return new Identifier(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    [],
                    "var",
                    _typeMapping?.Type(identifier),
                    null
                );
            }
            else
            {
                return new Identifier(
                    Tree.RandomId(),
                    prefix,
                    Markers.Empty,
                    [],
                    identifier.Identifier.Text,
                    _typeMapping?.Type(identifier),
                    _typeMapping?.FieldType(identifier)
                );
            }
        }
        else if (type is GenericNameSyntax genericName)
        {
            // Handle generic types like List<int>, Dictionary<string, int>. A method group with type arguments, as
            // Handler<int> passed as a delegate, names the method, as one without them does.
            _cursor = genericName.Identifier.Span.End;
            var clazz = new Identifier(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                [],
                genericName.Identifier.Text,
                _typeMapping?.RawType(genericName) ?? _typeMapping?.MethodGroup(genericName),
                null
            );

            var typeParams = ParseTypeArgumentList(genericName.TypeArgumentList);

            return new ParameterizedType(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                clazz,
                typeParams,
                _typeMapping?.Type(type) ?? _typeMapping?.MethodGroupType(genericName)
            );
        }
        else if (type is QualifiedNameSyntax qualified)
        {
            // Handle qualified names like System.Collections.Generic
            return VisitQualifiedName(qualified, prefix);
        }
        else if (type is ArrayTypeSyntax arrayType)
        {
            // Handle array types: int[], int[,], int[][]
            // Build nested ArrayType for each rank specifier
            var elementType = VisitType(arrayType.ElementType);
            if (elementType == null)
            {
                throw new InvalidOperationException($"Unable to parse array element type: {arrayType.ElementType}");
            }

            // C# can have multiple rank specifiers: int[][,] has two specifiers
            // Process from innermost (first) to outermost (last)
            TypeTree result = elementType;
            var types = new Stack<JavaType?>();
            for (var arrayOrElement = _typeMapping?.Type(arrayType); types.Count < arrayType.RankSpecifiers.Count; arrayOrElement = (arrayOrElement as JavaType.Array)?.ElemType)
            {
                types.Push(arrayOrElement);
            }
            foreach (var rankSpec in arrayType.RankSpecifiers)
            {
                // Get the space before the [
                var bracketPrefix = ExtractSpaceBefore(rankSpec.OpenBracketToken);
                _cursor = rankSpec.OpenBracketToken.Span.End;

                // Get the space before the ]
                var innerSpace = ExtractSpaceBefore(rankSpec.CloseBracketToken);
                _cursor = rankSpec.CloseBracketToken.Span.End;

                result = new ArrayType(
                    Tree.RandomId(),
                    result == elementType ? prefix : Space.Empty,
                    Markers.Empty,
                    result,
                    null,
                    new JLeftPadded<Space>(bracketPrefix, innerSpace),
                    types.Pop()
                );
            }

            return result;
        }
        else if (type is TupleTypeSyntax tupleType)
        {
            // Handle tuple types like (int, string) or (int x, string y)
            _cursor = tupleType.OpenParenToken.Span.End;

            var elements = new List<JRightPadded<TupleElement>>();
            for (int i = 0; i < tupleType.Elements.Count; i++)
            {
                var element = tupleType.Elements[i];
                var elemPrefix = ExtractPrefix(element);

                // Parse the type
                var elemType = VisitType(element.Type);

                // Parse the optional name
                Identifier? elemName = null;
                if (element.Identifier != default && !element.Identifier.IsMissing)
                {
                    var namePrefix = ExtractSpaceBefore(element.Identifier);
                    _cursor = element.Identifier.Span.End;
                    var field = _typeMapping?.VariableType(element);
                    elemName = new Identifier(Tree.RandomId(), namePrefix, Markers.Empty, [], element.Identifier.Text, field?.Type, field);
                }

                var tupleElement = new TupleElement(
                    Tree.RandomId(),
                    elemPrefix,
                    Markers.Empty,
                    elemType!,
                    elemName
                );

                // Get space after element (before comma or close paren)
                var afterSpace = Space.Empty;
                if (i < tupleType.Elements.Count - 1)
                {
                    var sep = tupleType.Elements.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(sep);
                    _cursor = sep.Span.End;
                }
                else
                {
                    afterSpace = ExtractSpaceBefore(tupleType.CloseParenToken);
                }

                elements.Add(new JRightPadded<TupleElement>(tupleElement, afterSpace, Markers.Empty));
            }

            _cursor = tupleType.CloseParenToken.Span.End;

            return new TupleType(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JContainer<TupleElement>(Space.Empty, elements, Markers.Empty),
                _typeMapping?.Type(tupleType)
            );
        }
        else if (type is NullableTypeSyntax nullableType)
        {
            var elementType = VisitType(nullableType.ElementType);
            if (elementType == null)
            {
                throw new InvalidOperationException($"Unable to parse nullable element type: {nullableType.ElementType}");
            }

            var questionPrefix = ExtractSpaceBefore(nullableType.QuestionToken);
            _cursor = nullableType.QuestionToken.Span.End;

            return new NullableType(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                [],
                new JRightPadded<TypeTree>(elementType, questionPrefix, Markers.Empty),
                _typeMapping?.Type(type)
            );
        }
        else if (type is PointerTypeSyntax pointerType)
        {
            var elementType = VisitType(pointerType.ElementType);
            if (elementType == null)
            {
                throw new InvalidOperationException($"Unable to parse pointer element type: {pointerType.ElementType}");
            }

            var starPrefix = ExtractSpaceBefore(pointerType.AsteriskToken);
            _cursor = pointerType.AsteriskToken.Span.End;

            return new PointerType(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new JRightPadded<TypeTree>(elementType, starPrefix, Markers.Empty)
            );
        }

        else if (type is RefTypeSyntax refType)
        {
            _cursor = refType.RefKeyword.Span.End;

            Modifier? readonlyKeyword = null;
            if (refType.ReadOnlyKeyword != default)
            {
                var readonlyPrefix = ExtractSpaceBefore(refType.ReadOnlyKeyword);
                _cursor = refType.ReadOnlyKeyword.Span.End;
                readonlyKeyword = new Modifier(Tree.RandomId(), readonlyPrefix, Markers.Empty, Modifier.ModifierType.Readonly, []);
            }

            var innerType = VisitType(refType.Type);
            if (innerType == null)
            {
                throw new InvalidOperationException($"Unable to parse ref element type: {refType.Type}");
            }

            return new RefType(Tree.RandomId(), prefix, Markers.Empty, readonlyKeyword, innerType, _typeMapping?.Type(type));
        }
        else if (type is ScopedTypeSyntax scopedType)
        {
            // 'scoped' is a modifier on the enclosing declaration, not a type wrapper: a parameter's is
            // among its modifiers, and VisitDeclarationType makes a local's one. Only a declaration
            // expression, as in 'out scoped Span<int> s', reaches here, and it has no modifiers to keep it.
            _cursor = scopedType.ScopedKeyword.Span.End;
            return VisitType(scopedType.Type);
        }
        else if (type is FunctionPointerTypeSyntax functionPointerType)
        {
            // Restore cursor so VisitFunctionPointerType can extract its own prefix
            _cursor = savedCursor;
            return (TypeTree)VisitFunctionPointerType(functionPointerType);
        }
        else if (type is AliasQualifiedNameSyntax aliasQualified)
        {
            _cursor = aliasQualified.Alias.Identifier.Span.End;
            var alias = new Identifier(Tree.RandomId(), prefix, Markers.Empty, [], aliasQualified.Alias.Identifier.Text, null, null);

            var colonColonPrefix = ExtractSpaceBefore(aliasQualified.ColonColonToken);
            _cursor = aliasQualified.ColonColonToken.Span.End;

            var name = (Expression)Visit(aliasQualified.Name)!;

            return new AliasQualifiedName(Tree.RandomId(), Space.Empty, Markers.Empty,
                new JRightPadded<Identifier>(alias, colonColonPrefix, Markers.Empty), name);
        }

        // For now, handle other types as identifiers
        _cursor = type.Span.End;
        return new Identifier(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            [],
            type.ToString(),
            null,
            null
        );
    }

    private TypeTree VisitQualifiedName(QualifiedNameSyntax qualified, Space prefix)
    {
        // Build up the qualified name as nested FieldAccess
        // System.Collections.Generic becomes FieldAccess(FieldAccess(System, Collections), Generic)
        // A generic name parameterizes the name it ends, as an unqualified one does: System.Collections.Generic.List<int>
        // becomes ParameterizedType(FieldAccess(System.Collections.Generic, List), <int>), and Outer<int>.Inner becomes
        // FieldAccess(ParameterizedType(Outer, <int>), Inner).

        // Get the left side (could be another qualified name or simple identifier)
        Expression left;
        if (qualified.Left is QualifiedNameSyntax leftQualified)
        {
            left = (Expression)VisitQualifiedName(leftQualified, Space.Empty);
        }
        else if (qualified.Left is GenericNameSyntax or AliasQualifiedNameSyntax)
        {
            left = (Expression)VisitType(qualified.Left)!;
        }
        else if (qualified.Left is IdentifierNameSyntax leftIdent)
        {
            // A type that qualifies a nested type's name, as Outer in Outer.Inner, is a use of the type. A namespace
            // has no type.
            _cursor = leftIdent.Identifier.Span.End;
            left = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                leftIdent.Identifier.Text,
                _typeMapping?.Type(leftIdent),
                null
            );
        }
        else
        {
            // Fallback for other left types
            _cursor = qualified.Left.Span.End;
            left = new Identifier(
                Tree.RandomId(),
                Space.Empty,
                Markers.Empty,
                [],
                qualified.Left.ToString(),
                null,
                null
            );
        }

        // Get space before the dot
        var dotSpace = ExtractSpaceBefore(qualified.DotToken);
        _cursor = qualified.DotToken.Span.End;

        // Get the right side identifier
        var rightPrefix = ExtractPrefix(qualified.Right);
        _cursor = qualified.Right.Identifier.Span.End;
        var generic = qualified.Right as GenericNameSyntax;
        var rightType = generic != null ? _typeMapping?.RawType(generic) : _typeMapping?.Type(qualified.Right);
        var right = new Identifier(
            Tree.RandomId(),
            rightPrefix,
            Markers.Empty,
            [],
            qualified.Right.Identifier.Text,
            rightType,
            // x is Color.Red names a constant with the syntax of a type
            _typeMapping?.FieldType(qualified.Right)
        );

        var access = new FieldAccess(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            left,
            new JLeftPadded<Identifier>(dotSpace, right),
            generic != null ? rightType : _typeMapping?.Type(qualified)
        );
        if (generic == null)
            return access;

        var typeArguments = ParseTypeArgumentList(generic.TypeArgumentList);
        return new ParameterizedType(
            Tree.RandomId(),
            Space.Empty,
            Markers.Empty,
            access,
            typeArguments,
            _typeMapping?.Type(qualified)
        );
    }

    private static JavaType.PrimitiveKind MapPredefinedType(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.IntKeyword => JavaType.PrimitiveKind.Int,
            SyntaxKind.LongKeyword => JavaType.PrimitiveKind.Long,
            SyntaxKind.ShortKeyword => JavaType.PrimitiveKind.Short,
            SyntaxKind.ByteKeyword => JavaType.PrimitiveKind.Byte,
            SyntaxKind.FloatKeyword => JavaType.PrimitiveKind.Float,
            SyntaxKind.DoubleKeyword => JavaType.PrimitiveKind.Double,
            SyntaxKind.BoolKeyword => JavaType.PrimitiveKind.Boolean,
            SyntaxKind.CharKeyword => JavaType.PrimitiveKind.Char,
            SyntaxKind.StringKeyword => JavaType.PrimitiveKind.String,
            SyntaxKind.VoidKeyword => JavaType.PrimitiveKind.Void,
            _ => JavaType.PrimitiveKind.None
        };
    }

    private static Modifier.ModifierType MapModifier(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.PublicKeyword => Modifier.ModifierType.Public,
            SyntaxKind.PrivateKeyword => Modifier.ModifierType.Private,
            SyntaxKind.ProtectedKeyword => Modifier.ModifierType.Protected,
            SyntaxKind.InternalKeyword => Modifier.ModifierType.Internal,
            SyntaxKind.StaticKeyword => Modifier.ModifierType.Static,
            SyntaxKind.AbstractKeyword => Modifier.ModifierType.Abstract,
            SyntaxKind.SealedKeyword => Modifier.ModifierType.Sealed,
            SyntaxKind.VirtualKeyword => Modifier.ModifierType.Virtual,
            SyntaxKind.OverrideKeyword => Modifier.ModifierType.Override,
            SyntaxKind.ReadOnlyKeyword => Modifier.ModifierType.Readonly,
            SyntaxKind.ConstKeyword => Modifier.ModifierType.Const,
            SyntaxKind.NewKeyword => Modifier.ModifierType.New,
            SyntaxKind.ExternKeyword => Modifier.ModifierType.Extern,
            SyntaxKind.UnsafeKeyword => Modifier.ModifierType.Unsafe,
            SyntaxKind.PartialKeyword => Modifier.ModifierType.Partial,
            SyntaxKind.AsyncKeyword => Modifier.ModifierType.Async,
            SyntaxKind.VolatileKeyword => Modifier.ModifierType.Volatile,
            SyntaxKind.RefKeyword => Modifier.ModifierType.Ref,
            SyntaxKind.OutKeyword => Modifier.ModifierType.Out,
            SyntaxKind.InKeyword => Modifier.ModifierType.In,
            _ => Modifier.ModifierType.LanguageExtension
        };
    }

    private static Modifier CreateModifier(Space prefix, SyntaxToken modToken)
    {
        var type = MapModifier(modToken.Kind());
        string? keyword = type == Modifier.ModifierType.LanguageExtension ? modToken.Text : null;
        return new Modifier(Tree.RandomId(), prefix, Markers.Empty, type, [], keyword);
    }

    #region Preprocessor Directive Processing

    /// <summary>
    /// Scans the source text between _cursor and targetPosition for preprocessor directive lines.
    /// Creates LST nodes for simple (non-conditional) directives.
    /// Stops processing when encountering conditional directives (#if, #elif, #else, #endif).
    /// </summary>
    private List<Statement> ProcessGapDirectives(int targetPosition)
    {
        var directives = new List<Statement>();

        while (_cursor < targetPosition)
        {
            var hashPos = FindDirectiveStart(_cursor, targetPosition);
            if (hashPos < 0) break;

            var keyword = GetDirectiveKeyword(_source, hashPos, targetPosition);

            // Stop at conditional directives — let them be consumed by ExtractPrefix
            if (keyword is "if" or "elif" or "else" or "endif")
                break;

            // Capture prefix (whitespace and comments before '#')
            var prefix = _cursor < hashPos ? CachedFormat(_source[_cursor..hashPos], _cursor) : Space.Empty;

            var contentEnd = FindDirectiveEnd(_source, hashPos, targetPosition, keyword);

            var directiveText = _source[hashPos..contentEnd];
            var directive = ParseDirectiveText(prefix, directiveText);
            if (directive != null)
            {
                directives.Add(directive);
                _cursor = contentEnd;
            }
            else
            {
                // Not a recognized directive — skip past '#' to avoid infinite loop
                break;
            }
        }

        return directives;
    }

    /// <summary>
    /// Finds the next '#' that starts a preprocessor directive (first non-whitespace on its line).
    /// Skips '#' characters that are inside block comments (/* ... */).
    /// </summary>
    private int FindDirectiveStart(int from, int to)
    {
        bool inBlockComment = false;
        for (int i = from; i < to; i++)
        {
            // Track block comment boundaries
            if (!inBlockComment && i + 1 < to && _source[i] == '/' && _source[i + 1] == '*')
            {
                inBlockComment = true;
                i++; // skip '*'
                continue;
            }
            if (inBlockComment)
            {
                if (i + 1 < to && _source[i] == '*' && _source[i + 1] == '/')
                {
                    inBlockComment = false;
                    i++; // skip '/'
                }
                continue;
            }

            // Skip '#' inside single-line comments
            if (i + 1 < to && _source[i] == '/' && _source[i + 1] == '/')
            {
                // Skip to end of line
                while (i < to && _source[i] != '\n') i++;
                continue;
            }

            if (_source[i] == '#')
            {
                // Check if only whitespace precedes it on this line
                var lineStart = i;
                while (lineStart > from && _source[lineStart - 1] != '\n')
                    lineStart--;
                var onlyWhitespace = true;
                for (int j = lineStart; j < i; j++)
                {
                    if (_source[j] != ' ' && _source[j] != '\t' && _source[j] != '\r')
                    {
                        onlyWhitespace = false;
                        break;
                    }
                }
                if (onlyWhitespace) return i;
            }
        }
        return -1;
    }

    private static string GetDirectiveKeyword(string text, int hashPos, int maxPos)
    {
        var pos = hashPos + 1;
        while (pos < maxPos && text[pos] is ' ' or '\t') pos++;
        var start = pos;
        while (pos < maxPos && char.IsLetter(text[pos])) pos++;
        return pos > start ? text[start..pos] : "";
    }

    private static int FindDirectiveEnd(string text, int hashPos, int maxPos, string keyword)
    {
        var contentEnd = hashPos;
        while (contentEnd < maxPos && text[contentEnd] != '\r' && text[contentEnd] != '\n')
            contentEnd++;

        if (!TakesPreprocessingMessage(keyword))
        {
            var commentStart = FindTrailingCommentStart(text, hashPos, contentEnd);
            if (commentStart >= 0) contentEnd = commentStart;
            while (contentEnd > hashPos && char.IsWhiteSpace(text[contentEnd - 1]))
                contentEnd--;
        }
        return contentEnd;
    }

    private static bool TakesPreprocessingMessage(string keyword) =>
        keyword is "region" or "error" or "warning";

    private static int FindTrailingCommentStart(string text, int from, int to)
    {
        var comments = new List<(int Start, int End)>();
        var i = from;
        while (i < to)
        {
            var c = text[i];
            if (c == '"')
            {
                i++;
                while (i < to && text[i] != '"')
                    i += text[i] == '\\' ? 2 : 1;
                i++;
            }
            else if (c == '/' && i + 1 < to && text[i + 1] == '/')
            {
                comments.Add((i, to));
                break;
            }
            else if (c == '/' && i + 1 < to && text[i + 1] == '*')
            {
                var start = i;
                i += 2;
                while (i + 1 < to && !(text[i] == '*' && text[i + 1] == '/')) i++;
                i = Math.Min(i + 2, to);
                comments.Add((start, i));
            }
            else
            {
                i++;
            }
        }

        var split = to;
        while (true)
        {
            var scan = split;
            while (scan > from && (text[scan - 1] == ' ' || text[scan - 1] == '\t')) scan--;
            var index = comments.FindLastIndex(x => x.End == scan);
            if (index < 0) break;
            split = comments[index].Start;
        }

        if (split == to) return -1;

        while (split > from && (text[split - 1] == ' ' || text[split - 1] == '\t')) split--;
        return split;
    }

    /// <summary>
    /// Parses a directive line (starting with '#') into an LST node.
    /// </summary>
    private Statement? ParseDirectiveText(Space prefix, string text)
    {
        // Capture any whitespace between '#' and keyword (e.g., "# endregion")
        var rawAfterHash = text[1..];
        var afterHash = rawAfterHash.TrimStart();
        var hashSpacing = rawAfterHash[..(rawAfterHash.Length - afterHash.Length)];

        // Extract the first keyword (letters only, stops at non-letter chars like ';')
        var kwEnd = 0;
        while (kwEnd < afterHash.Length && char.IsLetter(afterHash[kwEnd])) kwEnd++;
        var keyword = kwEnd > 0 ? afterHash[..kwEnd] : "";
        var afterKeyword = afterHash[kwEnd..];

        return keyword switch
        {
            "region" => ParseRegionDirective(prefix, afterKeyword, hashSpacing),
            "endregion" => ParseEndRegionDirective(prefix, afterKeyword, hashSpacing),
            "pragma" => ParsePragmaDirective(prefix, afterKeyword),
            "nullable" => ParseNullableDirective(prefix, afterKeyword, hashSpacing),
            "define" => ParseDefineDirective(prefix, afterKeyword),
            "undef" => ParseUndefDirective(prefix, afterKeyword),
            "error" => ParseErrorDirective(prefix, afterKeyword),
            "warning" => ParseWarningDirective(prefix, afterKeyword),
            "line" => ParseLineDirective(prefix, afterKeyword),
            _ => null
        };
    }

    private RegionDirective ParseRegionDirective(Space prefix, string afterKeyword, string hashSpacing = "")
    {
        return new RegionDirective(Tree.RandomId(), prefix, Markers.Empty,
            afterKeyword.Length > 0 ? afterKeyword : null, hashSpacing);
    }

    private EndRegionDirective ParseEndRegionDirective(Space prefix, string afterKeyword, string hashSpacing = "")
    {
        return new EndRegionDirective(Tree.RandomId(), prefix, Markers.Empty,
            afterKeyword.Length > 0 ? afterKeyword : null, hashSpacing);
    }

    private Statement? ParsePragmaDirective(Space prefix, string afterKeyword)
    {
        // Whitespace between "#pragma" and the next keyword (e.g. the two spaces in "#pragma  warning").
        var keywordSpacing = Space.Format(afterKeyword[..(afterKeyword.Length - afterKeyword.TrimStart().Length)]);
        var rest = afterKeyword.TrimStart();

        if (rest.StartsWith("checksum"))
        {
            var arguments = rest[8..]; // text after "checksum"
            return new PragmaChecksumDirective(Tree.RandomId(), prefix, Markers.Empty, keywordSpacing, arguments);
        }

        if (!rest.StartsWith("warning")) return null;

        rest = rest[7..]; // skip "warning" (keep trailing whitespace to capture action spacing)
        // Whitespace between "warning" and the action keyword (e.g. "warning  disable").
        var actionSpacing = Space.Format(rest[..(rest.Length - rest.TrimStart().Length)]);
        rest = rest.TrimStart();

        PragmaWarningAction action;
        string afterAction;
        if (rest.StartsWith("disable"))
        {
            action = PragmaWarningAction.Disable;
            afterAction = rest[7..];
        }
        else if (rest.StartsWith("restore"))
        {
            action = PragmaWarningAction.Restore;
            afterAction = rest[7..];
        }
        else
        {
            return null;
        }

        var codes = new List<JRightPadded<Expression>>();
        if (afterAction.Length > 0)
        {
            var parts = afterAction.Split(',');
            for (var i = 0; i < parts.Length; i++)
            {
                var part = parts[i];
                var nameStart = part.Length - part.TrimStart().Length;
                if (nameStart == part.Length)
                {
                    if (i == parts.Length - 1 && codes.Count > 0)
                    {
                        var last = codes[^1];
                        codes[^1] = last.WithMarkers(last.Markers.Add(new TrailingComma(Tree.RandomId(), Space.Format(part))));
                    }
                    else
                    {
                        codes.Add(new JRightPadded<Expression>(new Empty(Tree.RandomId(), Space.Format(part), Markers.Empty),
                            Space.Empty, Markers.Empty));
                    }
                    continue;
                }
                var nameEnd = part.TrimEnd().Length;
                var code = new Identifier(Tree.RandomId(), Space.Format(part[..nameStart]), Markers.Empty, [],
                    part[nameStart..nameEnd], null, null);
                codes.Add(new JRightPadded<Expression>(code, Space.Format(part[nameEnd..]), Markers.Empty));
            }
        }

        return new PragmaWarningDirective(Tree.RandomId(), prefix, Markers.Empty, action, codes, keywordSpacing, actionSpacing);
    }

    private NullableDirective ParseNullableDirective(Space prefix, string afterKeyword, string hashSpacing = "")
    {
        // Preserve the original whitespace between "nullable" and the setting keyword
        // (e.g. "  " in "#nullable  enable") so the LST round-trips byte-for-byte.
        var trimmed = afterKeyword.TrimStart();
        var keywordSpacing = afterKeyword[..(afterKeyword.Length - trimmed.Length)];
        if (keywordSpacing.Length == 0) keywordSpacing = " ";

        // Extract setting keyword
        var settingEnd = 0;
        while (settingEnd < trimmed.Length && char.IsLetter(trimmed[settingEnd])) settingEnd++;
        var settingStr = settingEnd > 0 ? trimmed[..settingEnd] : "";
        var remainder = trimmed[settingEnd..];

        var setting = settingStr switch
        {
            "enable" => NullableSetting.Enable,
            "disable" => NullableSetting.Disable,
            "restore" => NullableSetting.Restore,
            _ => NullableSetting.Enable
        };

        NullableTarget? target = null;
        var targetTrimmed = remainder.TrimStart();
        if (targetTrimmed.Length > 0 && char.IsLetter(targetTrimmed[0]))
        {
            var targetEnd = 0;
            while (targetEnd < targetTrimmed.Length && char.IsLetter(targetTrimmed[targetEnd])) targetEnd++;
            var targetStr = targetTrimmed[..targetEnd];
            target = targetStr switch
            {
                "annotations" => NullableTarget.Annotations,
                "warnings" => NullableTarget.Warnings,
                _ => null
            };
            if (target != null)
            {
                remainder = targetTrimmed[targetEnd..];
            }
        }

        // Capture any trailing comment (e.g., "// TODO: Fix this")
        var trailingComment = target != null ? remainder : (remainder.Length > 0 && settingEnd > 0 ? remainder : "");

        return new NullableDirective(Tree.RandomId(), prefix, Markers.Empty, setting, target, hashSpacing, trailingComment, keywordSpacing);
    }

    private DefineDirective ParseDefineDirective(Space prefix, string afterKeyword)
    {
        var spaceLen = afterKeyword.Length - afterKeyword.TrimStart().Length;
        var symbolPrefix = spaceLen > 0 ? Space.Format(afterKeyword[..spaceLen]) : Space.Empty;
        var symbolName = afterKeyword.TrimStart();
        return new DefineDirective(Tree.RandomId(), prefix, Markers.Empty,
            new Identifier(Tree.RandomId(), symbolPrefix, Markers.Empty, [], symbolName, null, null));
    }

    private UndefDirective ParseUndefDirective(Space prefix, string afterKeyword)
    {
        var spaceLen = afterKeyword.Length - afterKeyword.TrimStart().Length;
        var symbolPrefix = spaceLen > 0 ? Space.Format(afterKeyword[..spaceLen]) : Space.Empty;
        var symbolName = afterKeyword.TrimStart();
        return new UndefDirective(Tree.RandomId(), prefix, Markers.Empty,
            new Identifier(Tree.RandomId(), symbolPrefix, Markers.Empty, [], symbolName, null, null));
    }

    private ErrorDirective ParseErrorDirective(Space prefix, string afterKeyword)
    {
        return new ErrorDirective(Tree.RandomId(), prefix, Markers.Empty, afterKeyword.TrimStart());
    }

    private WarningDirective ParseWarningDirective(Space prefix, string afterKeyword)
    {
        return new WarningDirective(Tree.RandomId(), prefix, Markers.Empty, afterKeyword.TrimStart());
    }

    private LineDirective ParseLineDirective(Space prefix, string afterKeyword)
    {
        var rest = afterKeyword.TrimStart();

        if (rest.StartsWith("hidden"))
            return new LineDirective(Tree.RandomId(), prefix, Markers.Empty, LineKind.Hidden, null, null);
        if (rest.StartsWith("default"))
            return new LineDirective(Tree.RandomId(), prefix, Markers.Empty, LineKind.Default, null, null);

        var spaceLen = afterKeyword.Length - afterKeyword.TrimStart().Length;
        var linePrefix = spaceLen > 0 ? Space.Format(afterKeyword[..spaceLen]) : Space.Empty;

        // Span, as Razor generates: " (1,13)-(1,24) \"file.razor\"", with an optional character offset before
        // the file. The positions and the offset are kept as written.
        if (rest.StartsWith('('))
        {
            var fileStart = rest.IndexOf('"');
            var spanText = (fileStart < 0 ? rest : rest[..fileStart]).TrimEnd();
            var span = new Literal(
                Tree.RandomId(), linePrefix, Markers.Empty,
                spanText, spanText, null,
                JavaType.Primitive.Of(JavaType.PrimitiveKind.String)
            );
            return new LineDirective(Tree.RandomId(), prefix, Markers.Empty, LineKind.Span, span,
                ParseLineDirectiveFile(rest[spanText.Length..]));
        }

        // Numeric: " 200" or " 200 \"file.cs\""
        var numEnd = 0;
        while (numEnd < rest.Length && char.IsDigit(rest[numEnd])) numEnd++;
        var lineNum = rest[..numEnd];
        var line = new Literal(
            Tree.RandomId(), linePrefix, Markers.Empty,
            int.Parse(lineNum), lineNum, null,
            JavaType.Primitive.Of(JavaType.PrimitiveKind.Int)
        );

        return new LineDirective(Tree.RandomId(), prefix, Markers.Empty, LineKind.Numeric, line,
            ParseLineDirectiveFile(rest[numEnd..]));
    }

    /// <summary>
    /// The optional file name that ends a #line directive, in the text after its line or span.
    /// </summary>
    private static Literal? ParseLineDirectiveFile(string afterLine)
    {
        var fileTrimmed = afterLine.TrimStart();
        if (!fileTrimmed.StartsWith('"'))
            return null;
        var fileSpaceLen = afterLine.Length - fileTrimmed.Length;
        var filePrefix = fileSpaceLen > 0 ? Space.Format(afterLine[..fileSpaceLen]) : Space.Empty;
        return new Literal(
            Tree.RandomId(), filePrefix, Markers.Empty,
            fileTrimmed.Trim('"'), fileTrimmed, null,
            JavaType.Primitive.Of(JavaType.PrimitiveKind.String)
        );
    }

    #endregion

    #region LINQ

    public override J VisitQueryExpression(QueryExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var fromClause = (FromClause)VisitFromClause(node.FromClause);
        var body = (QueryBody)VisitQueryBody(node.Body);

        return new QueryExpression(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            fromClause,
            body
        );
    }

    public override J VisitQueryBody(QueryBodySyntax node)
    {
        var prefix = ExtractPrefix(node);

        var clauses = new List<QueryClause>();
        foreach (var clause in node.Clauses)
        {
            var visited = Visit(clause);
            if (visited is QueryClause qc)
                clauses.Add(qc);
        }

        SelectOrGroupClause? selectOrGroup = null;
        if (node.SelectOrGroup != null)
        {
            var visited = Visit(node.SelectOrGroup);
            selectOrGroup = visited as SelectOrGroupClause;
        }

        QueryContinuation? continuation = null;
        if (node.Continuation != null)
        {
            continuation = (QueryContinuation)VisitQueryContinuation(node.Continuation);
        }

        return new QueryBody(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            clauses,
            selectOrGroup,
            continuation
        );
    }

    public override J VisitFromClause(FromClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.FromKeyword.Span.End;

        // Optional type
        TypeTree? typeIdentifier = null;
        if (node.Type != null)
        {
            typeIdentifier = (TypeTree?)Visit(node.Type);
        }

        // Identifier with right padding (space before "in")
        var identPrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var variable = _typeMapping?.VariableType(node);
        var ident = new Identifier(
            Tree.RandomId(), identPrefix, Markers.Empty,
            [],
            node.Identifier.Text, variable?.Type,
            variable
        );
        var afterIdent = ExtractSpaceBefore(node.InKeyword);
        _cursor = node.InKeyword.Span.End;

        // Expression
        var expression = (Expression)Visit(node.Expression)!;

        return WithCalledMethods(new FromClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            typeIdentifier,
            new JRightPadded<Identifier>(ident, afterIdent, Markers.Empty),
            expression
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitLetClause(LetClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.LetKeyword.Span.End;

        // Identifier with right padding (space before "=")
        var identPrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var variable = _typeMapping?.VariableType(node);
        var ident = new Identifier(
            Tree.RandomId(), identPrefix, Markers.Empty,
            [],
            node.Identifier.Text, variable?.Type,
            variable
        );
        var afterIdent = ExtractSpaceBefore(node.EqualsToken);
        _cursor = node.EqualsToken.Span.End;

        var expression = (Expression)Visit(node.Expression)!;

        return WithCalledMethods(new LetClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Identifier>(ident, afterIdent, Markers.Empty),
            expression
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitJoinClause(JoinClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.JoinKeyword.Span.End;

        // Identifier
        var identPrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var variable = _typeMapping?.VariableType(node);
        var ident = new Identifier(
            Tree.RandomId(), identPrefix, Markers.Empty,
            [],
            node.Identifier.Text, variable?.Type,
            variable
        );
        var afterIdent = ExtractSpaceBefore(node.InKeyword);
        _cursor = node.InKeyword.Span.End;

        // In expression
        var inExpr = (Expression)Visit(node.InExpression)!;
        var afterInExpr = ExtractSpaceBefore(node.OnKeyword);
        _cursor = node.OnKeyword.Span.End;

        // Left expression (on)
        var leftExpr = (Expression)Visit(node.LeftExpression)!;
        var afterLeftExpr = ExtractSpaceBefore(node.EqualsKeyword);
        _cursor = node.EqualsKeyword.Span.End;

        // Right expression (equals)
        var rightExpr = (Expression)Visit(node.RightExpression)!;

        // Optional into
        JLeftPadded<JoinIntoClause>? into = null;
        if (node.Into != null)
        {
            var intoPrefix = ExtractPrefix(node.Into);
            var joinInto = (JoinIntoClause)VisitJoinIntoClause(node.Into);
            into = new JLeftPadded<JoinIntoClause>(intoPrefix, joinInto);
        }

        return WithCalledMethods(new JoinClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Identifier>(ident, afterIdent, Markers.Empty),
            new JRightPadded<Expression>(inExpr, afterInExpr, Markers.Empty),
            new JRightPadded<Expression>(leftExpr, afterLeftExpr, Markers.Empty),
            rightExpr,
            into
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitJoinIntoClause(JoinIntoClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.IntoKeyword.Span.End;

        var identPrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var variable = _typeMapping?.VariableType(node);
        var ident = new Identifier(
            Tree.RandomId(), identPrefix, Markers.Empty,
            [],
            node.Identifier.Text, variable?.Type,
            variable
        );

        return new JoinIntoClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            ident
        );
    }

    public override J VisitWhereClause(WhereClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.WhereKeyword.Span.End;

        var condition = (Expression)Visit(node.Condition)!;

        return WithCalledMethods(new WhereClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            condition
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitOrderByClause(OrderByClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.OrderByKeyword.Span.End;

        var orderings = new List<JRightPadded<Ordering>>();
        for (int i = 0; i < node.Orderings.Count; i++)
        {
            var orderingSyntax = node.Orderings[i];
            var ordering = (Ordering)VisitOrdering(orderingSyntax);

            Space after = Space.Empty;
            if (i < node.Orderings.SeparatorCount)
            {
                var separator = node.Orderings.GetSeparator(i);
                after = ExtractSpaceBefore(separator);
                _cursor = separator.Span.End;
            }

            orderings.Add(new JRightPadded<Ordering>(ordering, after, Markers.Empty));
        }

        return new OrderByClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            orderings
        );
    }

    public override J VisitOrdering(OrderingSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var expression = (Expression)Visit(node.Expression)!;

        DirectionKind? direction = null;
        Space afterExpr = Space.Empty;
        if (node.AscendingOrDescendingKeyword != default)
        {
            afterExpr = ExtractSpaceBefore(node.AscendingOrDescendingKeyword);
            _cursor = node.AscendingOrDescendingKeyword.Span.End;
            direction = node.AscendingOrDescendingKeyword.IsKind(SyntaxKind.DescendingKeyword)
                ? DirectionKind.Descending
                : DirectionKind.Ascending;
        }

        return WithCalledMethods(new Ordering(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(expression, afterExpr, Markers.Empty),
            direction
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitSelectClause(SelectClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.SelectKeyword.Span.End;

        var expression = (Expression)Visit(node.Expression)!;

        return WithCalledMethods(new SelectClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            expression
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitGroupClause(GroupClauseSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.GroupKeyword.Span.End;

        var groupExpr = (Expression)Visit(node.GroupExpression)!;
        var afterGroupExpr = ExtractSpaceBefore(node.ByKeyword);
        _cursor = node.ByKeyword.Span.End;

        var key = (Expression)Visit(node.ByExpression)!;

        return WithCalledMethods(new GroupClause(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            new JRightPadded<Expression>(groupExpr, afterGroupExpr, Markers.Empty),
            key
        ), _typeMapping?.QueryMethods(node));
    }

    public override J VisitQueryContinuation(QueryContinuationSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.IntoKeyword.Span.End;

        var identPrefix = ExtractSpaceBefore(node.Identifier);
        _cursor = node.Identifier.Span.End;
        var variable = _typeMapping?.VariableType(node);
        var ident = new Identifier(
            Tree.RandomId(), identPrefix, Markers.Empty,
            [],
            node.Identifier.Text, variable?.Type,
            variable
        );

        var body = (QueryBody)VisitQueryBody(node.Body);

        return new QueryContinuation(
            Tree.RandomId(),
            prefix,
            Markers.Empty,
            ident,
            body
        );
    }

    #endregion

    private Space ExtractSpaceBefore(SyntaxToken token)
    {
        var start = token.SpanStart;
        if (_cursor >= start)
        {
            return Space.Empty;
        }

        var from = _cursor;
        var whitespace = _source[from..start];
        _cursor = start;
        return CachedFormat(whitespace, from);
    }

    private static Binary.OperatorType MapBinaryOperator(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.AddExpression => Binary.OperatorType.Addition,
            SyntaxKind.SubtractExpression => Binary.OperatorType.Subtraction,
            SyntaxKind.MultiplyExpression => Binary.OperatorType.Multiplication,
            SyntaxKind.DivideExpression => Binary.OperatorType.Division,
            SyntaxKind.ModuloExpression => Binary.OperatorType.Modulo,
            SyntaxKind.LessThanExpression => Binary.OperatorType.LessThan,
            SyntaxKind.GreaterThanExpression => Binary.OperatorType.GreaterThan,
            SyntaxKind.LessThanOrEqualExpression => Binary.OperatorType.LessThanOrEqual,
            SyntaxKind.GreaterThanOrEqualExpression => Binary.OperatorType.GreaterThanOrEqual,
            SyntaxKind.EqualsExpression => Binary.OperatorType.Equal,
            SyntaxKind.NotEqualsExpression => Binary.OperatorType.NotEqual,
            SyntaxKind.BitwiseAndExpression => Binary.OperatorType.BitAnd,
            SyntaxKind.BitwiseOrExpression => Binary.OperatorType.BitOr,
            SyntaxKind.ExclusiveOrExpression => Binary.OperatorType.BitXor,
            SyntaxKind.LeftShiftExpression => Binary.OperatorType.LeftShift,
            SyntaxKind.RightShiftExpression => Binary.OperatorType.RightShift,
            SyntaxKind.UnsignedRightShiftExpression => Binary.OperatorType.UnsignedRightShift,
            SyntaxKind.LogicalOrExpression => Binary.OperatorType.Or,
            SyntaxKind.LogicalAndExpression => Binary.OperatorType.And,
            _ => throw new InvalidOperationException($"Unsupported binary operator: {kind}")
        };
    }

    /// <summary>
    /// Builds the synthetic Block used to model an expression-bodied member ("=&gt; expr;").
    /// The space (and any comment trivia) between the expression and the terminating semicolon
    /// is captured as the "After" of the wrapped Return statement so the LST round-trips. The
    /// cursor is advanced past the semicolon.
    /// </summary>
    private Block BuildExpressionBodiedBlock(ArrowExpressionClauseSyntax expressionBody, SyntaxToken semicolonToken)
    {
        var arrowPrefix = ExtractSpaceBefore(expressionBody.ArrowToken);
        _cursor = expressionBody.ArrowToken.Span.End;
        var expr = (Expression)Visit(expressionBody.Expression)!;

        // Trivia between the expression and the ';' (e.g. a trailing comment) lives in the
        // After space of the wrapped Return so it is not lost when round-tripping.
        var beforeSemicolon = ExtractSpaceBefore(semicolonToken);
        _cursor = semicolonToken.Span.End;

        var returnStmt = new Return(Tree.RandomId(), Space.Empty, Markers.Empty, expr);
        return new Block(Tree.RandomId(), arrowPrefix, Markers.Empty,
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty),
            [new JRightPadded<Statement>(returnStmt, beforeSemicolon, Markers.Empty)],
            Space.Empty);
    }

    /// <summary>
    /// The body of a member that ends in a semicolon in its place, as an abstract or extern one does: an
    /// empty block with a <see cref="Semicolon"/>, whose prefix is the space before the semicolon. The
    /// cursor is advanced past the semicolon.
    /// </summary>
    private Block SemicolonBody(SyntaxToken semicolonToken)
    {
        var semicolonPrefix = ExtractSpaceBefore(semicolonToken);
        _cursor = semicolonToken.Span.End;
        return new Block(Tree.RandomId(), semicolonPrefix, Markers.Build([new Semicolon(Tree.RandomId())]),
            new JRightPadded<bool>(false, Space.Empty, Markers.Empty), [], Space.Empty);
    }

    /// <summary>
    /// Wraps a statement in JRightPadded, consuming any pending semicolon space into After.
    /// </summary>
    private JRightPadded<Statement> PadStatement(Statement s)
    {
        var after = _pendingSemicolonSpace;
        _pendingSemicolonSpace = Space.Empty;
        return new JRightPadded<Statement>(s, after, Markers.Empty);
    }

    /// <summary>
    /// A statement in the place of an expression, which takes over the space before the statement.
    /// </summary>
    private static StatementExpression AsExpression(Statement statement) =>
        new(Tree.RandomId(), statement.Prefix, Markers.Empty, J.SetPrefix(statement, Space.Empty));

    /// <summary>
    /// <paramref name="tree"/> marked with a method it calls although its source names no method.
    /// </summary>
    private static T WithCalledMethod<T>(T tree, JavaType.Method? method) where T : J =>
        method == null ? tree : WithCalledMethods(tree, [method]);

    private static T WithCalledMethods<T>(T tree, IReadOnlyList<JavaType.Method>? methods) where T : J
    {
        if (methods == null || methods.Count == 0)
            return tree;
        var markers = tree.Markers.MarkerList.Count == 0 ? new Markers(Tree.RandomId(), []) : tree.Markers;
        foreach (var method in methods)
            markers = markers.Add(new CalledMethod(Tree.RandomId(), method));
        return J.SetMarkers(tree, markers);
    }

    /// <summary>
    /// The space after attribute lists belongs to the declaration they annotate, not to its first token.
    /// </summary>
    private Space ExtractPrefixAfter(SyntaxList<AttributeListSyntax> attributeLists) =>
        attributeLists.Count > 0 ? ExtractSpaceBefore(attributeLists.Last().GetLastToken().GetNextToken()) : Space.Empty;

    private Space ExtractPrefix(SyntaxNode node)
    {
        var start = node.SpanStart;
        if (_cursor >= start)
        {
            return Space.Empty;
        }

        var from = _cursor;
        var whitespace = _source[from..start];
        _cursor = start;

        return CachedFormat(whitespace, from);
    }

    private Space ExtractRemaining()
    {
        if (_cursor >= _source.Length)
        {
            return Space.Empty;
        }

        var from = _cursor;
        var remaining = _source[from..];
        _cursor = _source.Length;
        return CachedFormat(remaining, from);
    }

    /// <param name="whitespace">The source text between two tokens.</param>
    /// <param name="start">Where <paramref name="whitespace"/> starts in the source.</param>
    private Space CachedFormat(string whitespace, int start)
    {
        if (_spaceCache.TryGetValue(whitespace, out var cached))
            return cached;

        var space = whitespace.Contains('#') ? FormatWithDirectives(whitespace) : Space.FormatWithComments(whitespace);
        if (space.Comments.Count == 0)
        {
            _spaceCache[whitespace] = space;
            return space;
        }

        // Structure any /// doc comments into the CsDocComment tree via Roslyn's XML parse,
        // and give each cref the type or member it names.
        var structured = CsDocCommentParser.StructureDocComments(space);
        return _crefs == null || ReferenceEquals(structured, space)
            ? structured
            : _crefs.Resolve(structured, start, start + whitespace.Length);
    }

    private Space FormatWithDirectives(string text)
    {
        string? whitespace = null;
        var comments = new List<Comment>();
        var segmentStart = 0;
        var searchFrom = 0;
        int hashPos;
        while ((hashPos = FindDirectiveStart(text, searchFrom)) >= 0)
        {
            var keyword = GetDirectiveKeyword(text, hashPos, text.Length);
            var end = FindDirectiveEnd(text, hashPos, text.Length, keyword);
            if (ParseDirectiveText(Space.Empty, text[hashPos..end]) is not { } directive)
            {
                searchFrom = end;
                continue;
            }
            AppendSegment(text[segmentStart..hashPos]);
            comments.Add(new DirectiveComment(Tree.RandomId(), Markers.Empty, directive, ""));
            segmentStart = searchFrom = end;
        }
        AppendSegment(text[segmentStart..]);
        return comments.Count > 0 ? new Space(whitespace ?? "", comments) : Space.FormatWithComments(text);

        void AppendSegment(string segment)
        {
            var space = Space.FormatWithComments(segment);
            if (comments.Count == 0)
                whitespace = space.Whitespace;
            else
                comments[^1] = ((DirectiveComment)comments[^1]).WithSuffix(space.Whitespace);
            foreach (var comment in space.Comments)
                comments.Add(comment);
        }
    }

    /// <summary>
    /// The next '#' in <paramref name="text"/> at or after <paramref name="from"/> that starts a
    /// directive line: outside comments and preceded only by whitespace on its line.
    /// </summary>
    private static int FindDirectiveStart(string text, int from)
    {
        for (var i = from; i < text.Length; i++)
        {
            var c = text[i];
            if (c == '/' && i + 1 < text.Length && text[i + 1] == '/')
            {
                while (i < text.Length && text[i] != '\n') i++;
            }
            else if (c == '/' && i + 1 < text.Length && text[i + 1] == '*')
            {
                var close = text.IndexOf("*/", i + 2, StringComparison.Ordinal);
                if (close < 0) return -1;
                i = close + 1;
            }
            else if (c == '#')
            {
                var lineStart = i;
                while (lineStart > 0 && text[lineStart - 1] is ' ' or '\t') lineStart--;
                if (lineStart == 0 || text[lineStart - 1] is '\n' or '\r')
                    return i;
            }
        }
        return -1;
    }

    /// <summary>
    /// If the BaseTypeSyntax has an ArgumentList (e.g., Base(x, y) in primary constructor base calls),
    /// wraps the TypeTree in a TypeWithArguments node. Otherwise returns the type unchanged.
    /// The TypeWithArguments carries the base constructor it calls in a <see cref="CalledMethod"/>.
    /// </summary>
    private TypeTree WrapWithArguments(TypeTree typeTree, BaseTypeSyntax baseType)
    {
        if (baseType is not PrimaryConstructorBaseTypeSyntax pcBase)
            return typeTree;
        return WithCalledMethod(WrapWithArgumentList(typeTree, pcBase), _typeMapping?.MethodType(pcBase));
    }

    private TypeWithArguments WrapWithArgumentList(TypeTree typeTree, PrimaryConstructorBaseTypeSyntax pcBase)
    {
        var argList = pcBase.ArgumentList;

        if (argList.Arguments.Count == 0)
        {
            var openParen = ExtractSpaceBefore(argList.OpenParenToken);
            _cursor = argList.OpenParenToken.Span.End;
            var closeParen = ExtractSpaceBefore(argList.CloseParenToken);
            _cursor = argList.CloseParenToken.Span.End;

            var j = (J)typeTree;
            return new TypeWithArguments(Tree.RandomId(), j.Prefix, Markers.Empty,
                (TypeTree)((dynamic)typeTree).WithPrefix(Space.Empty),
                new JContainer<Expression>(openParen, [
                    new JRightPadded<Expression>(new Empty(Tree.RandomId(), Space.Empty, Markers.Empty), closeParen, Markers.Empty)
                ], Markers.Empty));
        }

        var argsPrefix = ExtractSpaceBefore(argList.OpenParenToken);
        _cursor = argList.OpenParenToken.Span.End;

        var args = new List<JRightPadded<Expression>>();
        for (int i = 0; i < argList.Arguments.Count; i++)
        {
            var arg = argList.Arguments[i];
            var expr = ParseArgumentExpression(arg);

            Space afterSpace;
            if (i < argList.Arguments.Count - 1)
            {
                var sep = argList.Arguments.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(argList.CloseParenToken);
            }
            args.Add(new JRightPadded<Expression>(expr, afterSpace, Markers.Empty));
        }
        _cursor = argList.CloseParenToken.Span.End;

        var jTree = (J)typeTree;
        return new TypeWithArguments(Tree.RandomId(), jTree.Prefix, Markers.Empty,
            (TypeTree)((dynamic)typeTree).WithPrefix(Space.Empty),
            new JContainer<Expression>(argsPrefix, args, Markers.Empty));
    }

    public override J VisitGotoStatement(GotoStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.GotoKeyword.Span.End;

        Keyword? caseOrDefaultKeyword = null;
        if (node.CaseOrDefaultKeyword.IsKind(SyntaxKind.CaseKeyword))
        {
            var kwPrefix = ExtractSpaceBefore(node.CaseOrDefaultKeyword);
            _cursor = node.CaseOrDefaultKeyword.Span.End;
            caseOrDefaultKeyword = new Keyword(Tree.RandomId(), kwPrefix, Markers.Empty, KeywordKind.Case);
        }
        else if (node.CaseOrDefaultKeyword.IsKind(SyntaxKind.DefaultKeyword))
        {
            var kwPrefix = ExtractSpaceBefore(node.CaseOrDefaultKeyword);
            _cursor = node.CaseOrDefaultKeyword.Span.End;
            caseOrDefaultKeyword = new Keyword(Tree.RandomId(), kwPrefix, Markers.Empty, KeywordKind.Default);
        }

        Expression? target = null;
        if (node.Expression != null)
        {
            target = (Expression)Visit(node.Expression)!;
        }

        _pendingSemicolonSpace = ExtractSpaceBefore(node.SemicolonToken);
        _cursor = node.SemicolonToken.Span.End;
        return new GotoStatement(Tree.RandomId(), prefix, Markers.Empty, caseOrDefaultKeyword, target);
    }

    public override J VisitUsingStatement(UsingStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var hasAwait = node.AwaitKeyword != default;
        Space awaitSuffix = Space.Empty;
        if (hasAwait)
        {
            _cursor = node.AwaitKeyword.Span.End;
            awaitSuffix = ExtractSpaceBefore(node.UsingKeyword);
        }

        _cursor = node.UsingKeyword.Span.End;

        var openParenPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        Expression innerExpr;
        if (node.Declaration != null)
        {
            var declPrefix = ExtractPrefix(node.Declaration);
            var modifiers = new List<Modifier>();
            var typeExpr = VisitDeclarationType(node.Declaration.Type, modifiers);

            var variables = new List<JRightPadded<NamedVariable>>();
            for (int i = 0; i < node.Declaration.Variables.Count; i++)
            {
                var v = node.Declaration.Variables[i];
                var varPrefix = ExtractPrefix(v);

                var namePrefix = ExtractSpaceBefore(v.Identifier);
                _cursor = v.Identifier.Span.End;
                var localVarType = _typeMapping?.VariableType(v);
                var name = new Identifier(Tree.RandomId(), namePrefix, Markers.Empty, [], v.Identifier.Text, localVarType?.Type, localVarType);

                JLeftPadded<Expression>? initializer = null;
                if (v.Initializer != null)
                {
                    var equalsPrefix = ExtractSpaceBefore(v.Initializer.EqualsToken);
                    _cursor = v.Initializer.EqualsToken.Span.End;
                    var initExpr = Visit(v.Initializer.Value);
                    if (initExpr is Expression expr)
                    {
                        initializer = new JLeftPadded<Expression>(equalsPrefix, expr);
                    }
                }

                var namedVar = new NamedVariable(Tree.RandomId(), varPrefix, Markers.Empty, name, [], initializer, _typeMapping?.VariableType(v));

                Space afterSpace = Space.Empty;
                if (i < node.Declaration.Variables.Count - 1)
                {
                    var separatorToken = node.Declaration.Variables.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(separatorToken);
                    _cursor = separatorToken.Span.End;
                }

                variables.Add(new JRightPadded<NamedVariable>(namedVar, afterSpace, Markers.Empty));
            }

            var varDecl = new VariableDeclarations(Tree.RandomId(), declPrefix, Markers.Empty, [], modifiers, typeExpr, null, [], variables);
            innerExpr = AsExpression(varDecl);
        }
        else
        {
            innerExpr = (Expression)Visit(node.Expression!)!;
        }

        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var expression = new ControlParentheses<Expression>(
            Tree.RandomId(),
            openParenPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(innerExpr, closeParenPrefix, Markers.Empty)
        );
        var body = (Statement)Visit(node.Statement)!;
        Block block;
        if (body is Block b)
        {
            block = b;
        }
        else
        {
            block = new Block(Tree.RandomId(), Space.Empty,
                Markers.Empty.Add(new OmitBraces(Tree.RandomId())),
                JRightPadded<bool>.Build(false),
                [PadStatement(body)], Space.Empty);
        }

        var usingStatement = new UsingStatement(Tree.RandomId(), hasAwait ? Space.Empty : prefix, Markers.Empty, expression, block);

        if (hasAwait)
        {
            return new AwaitExpression(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new StatementExpression(Tree.RandomId(), awaitSuffix, Markers.Empty, usingStatement),
                null
            );
        }

        return usingStatement;
    }

    public override J VisitImplicitElementAccess(ImplicitElementAccessSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var bracketPrefix = ExtractSpaceBefore(node.ArgumentList.OpenBracketToken);
        _cursor = node.ArgumentList.OpenBracketToken.Span.End;

        var args = new List<JRightPadded<Expression>>();
        for (int i = 0; i < node.ArgumentList.Arguments.Count; i++)
        {
            var arg = node.ArgumentList.Arguments[i];
            var argExpr = (Expression)Visit(arg.Expression)!;

            Space afterSpace;
            if (i < node.ArgumentList.Arguments.Count - 1)
            {
                var separatorToken = node.ArgumentList.Arguments.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.ArgumentList.CloseBracketToken);
            }

            args.Add(new JRightPadded<Expression>(argExpr, afterSpace, Markers.Empty));
        }

        _cursor = node.ArgumentList.CloseBracketToken.Span.End;
        return WithCalledMethods(
            new ImplicitElementAccess(Tree.RandomId(), prefix, Markers.Empty, new JContainer<Expression>(bracketPrefix, args, Markers.Empty)),
            _typeMapping?.IndexerAccessors(node));
    }

    public override J VisitSlicePattern(SlicePatternSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.DotDotToken.Span.End;
        var pattern = node.Pattern != null ? VisitPatternAsExpression(node.Pattern) : null;
        return new SlicePattern(Tree.RandomId(), prefix, Markers.Empty, pattern);
    }

    public override J VisitListPattern(ListPatternSyntax node)
    {
        var prefix = ExtractPrefix(node);

        var bracketPrefix = ExtractSpaceBefore(node.OpenBracketToken);
        _cursor = node.OpenBracketToken.Span.End;

        var patterns = new List<JRightPadded<Pattern>>();
        for (int i = 0; i < node.Patterns.Count; i++)
        {
            var pattern = (Pattern)VisitPatternAsExpression(node.Patterns[i]);

            Space afterSpace;
            var elemMarkers = Markers.Empty;
            if (i < node.Patterns.SeparatorCount)
            {
                var separatorToken = node.Patterns.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(separatorToken);
                _cursor = separatorToken.Span.End;
                if (i == node.Patterns.Count - 1)
                {
                    elemMarkers = elemMarkers.Add(new TrailingComma(Tree.RandomId(), ExtractSpaceBefore(node.CloseBracketToken)));
                }
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.CloseBracketToken);
            }

            patterns.Add(new JRightPadded<Pattern>(pattern, afterSpace, elemMarkers));
        }

        _cursor = node.CloseBracketToken.Span.End;
        return new ListPattern(Tree.RandomId(), prefix, Markers.Empty, new JContainer<Pattern>(bracketPrefix, patterns, Markers.Empty),
            ParseDesignation(node.Designation, _typeMapping?.PatternType(node)));
    }

    public override J VisitAliasQualifiedName(AliasQualifiedNameSyntax node)
    {
        return VisitType(node) ?? throw new InvalidOperationException($"Unable to parse AliasQualifiedName: {node}");
    }

    public override J VisitForEachVariableStatement(ForEachVariableStatementSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Handle 'await foreach'
        var hasAwait = node.AwaitKeyword != default;
        Space awaitSuffix = Space.Empty;
        if (hasAwait)
        {
            _cursor = node.AwaitKeyword.Span.End;
            awaitSuffix = ExtractSpaceBefore(node.ForEachKeyword);
        }

        _cursor = node.ForEachKeyword.Span.End;

        // Parse open paren
        var controlPrefix = ExtractSpaceBefore(node.OpenParenToken);
        _cursor = node.OpenParenToken.Span.End;

        // Parse the variable expression (e.g., var (x, y) or a tuple pattern)
        var variable = (Expression)Visit(node.Variable)!;

        // Parse 'in' keyword
        var inPrefix = ExtractSpaceBefore(node.InKeyword);
        _cursor = node.InKeyword.Span.End;

        // Parse iterable expression
        var iterable = (Expression)Visit(node.Expression)!;

        // Close paren
        var closeParenPrefix = ExtractSpaceBefore(node.CloseParenToken);
        _cursor = node.CloseParenToken.Span.End;

        var control = new ForEachVariableLoopControl(
            Tree.RandomId(),
            controlPrefix,
            Markers.Empty,
            new JRightPadded<Expression>(variable, inPrefix, Markers.Empty),
            new JRightPadded<Expression>(iterable, closeParenPrefix, Markers.Empty)
        );

        // Parse body
        var bodyStatement = (Statement)Visit(node.Statement)!;

        var forEachVariableLoop = new ForEachVariableLoop(
            Tree.RandomId(),
            hasAwait ? Space.Empty : prefix,
            Markers.Empty,
            control,
            PadStatement(bodyStatement)
        );

        if (hasAwait)
        {
            return new AwaitExpression(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                new StatementExpression(Tree.RandomId(), awaitSuffix, Markers.Empty, forEachVariableLoop),
                null
            );
        }

        return forEachVariableLoop;
    }

    public override J VisitAnonymousMethodExpression(AnonymousMethodExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);

        // Parse modifiers (async)
        var modifiers = new List<Modifier>();
        foreach (var mod in node.Modifiers)
        {
            var modPrefix = ExtractSpaceBefore(mod);
            _cursor = mod.Span.End;
            modifiers.Add(CreateModifier(modPrefix, mod));
        }

        // 'delegate' keyword — capture space before it (e.g., space after 'async')
        var delegateKeywordPrefix = ExtractSpaceBefore(node.DelegateKeyword);
        _cursor = node.DelegateKeyword.Span.End;

        // Parse optional parameter list
        var elements = new List<JRightPadded<J>>();
        var paramsPrefix = Space.Empty;
        var parenthesized = node.ParameterList != null;

        if (node.ParameterList != null)
        {
            paramsPrefix = ExtractSpaceBefore(node.ParameterList.OpenParenToken);
            _cursor = node.ParameterList.OpenParenToken.Span.End;

            for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
            {
                var p = node.ParameterList.Parameters[i];
                var param = ConvertLambdaParameter(p);

                Space afterSpace;
                if (i < node.ParameterList.Parameters.Count - 1)
                {
                    var separatorToken = node.ParameterList.Parameters.GetSeparator(i);
                    afterSpace = ExtractSpaceBefore(separatorToken);
                    _cursor = separatorToken.Span.End;
                }
                else
                {
                    afterSpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
                }

                elements.Add(new JRightPadded<J>(param, afterSpace, Markers.Empty));
            }

            if (elements.Count == 0)
            {
                // If there's space inside empty parens (e.g., `delegate ( )`), capture it
                // as an Empty element so we don't lose it, but do NOT overwrite paramsPrefix
                // which holds the space between `delegate` and `(`.
                var innerSpace = ExtractSpaceBefore(node.ParameterList.CloseParenToken);
                if (innerSpace != Space.Empty)
                {
                    elements.Add(new JRightPadded<J>(
                        new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                        innerSpace, Markers.Empty));
                }
            }

            _cursor = node.ParameterList.CloseParenToken.Span.End;
        }

        var parameters = new Lambda.Parameters(
            Tree.RandomId(),
            paramsPrefix,
            Markers.Empty,
            parenthesized,
            elements
        );

        // Parse body (always a block for anonymous methods)
        var body = Visit(node.Body);
        if (body is not J bodyJ)
        {
            throw new InvalidOperationException($"Expected J for anonymous method body but got {body?.GetType().Name}");
        }

        var markers = Markers.Empty.Add(new AnonymousMethod(Tree.RandomId()));

        var jLambda = new Lambda(
            Tree.RandomId(),
            modifiers.Count > 0 ? delegateKeywordPrefix : prefix,
            markers,
            parameters,
            Space.Empty, // No arrow in anonymous methods
            bodyJ,
            _typeMapping?.LambdaType(node)
        );

        if (modifiers.Count > 0)
        {
            return new CsLambda(
                Tree.RandomId(),
                prefix,
                Markers.Empty,
                [],
                modifiers,
                null,
                jLambda
            );
        }

        return jLambda;
    }

    public override J VisitImplicitStackAllocArrayCreationExpression(ImplicitStackAllocArrayCreationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.StackAllocKeyword.Span.End;

        // Advance past the [] tokens
        var arrayPrefix = ExtractSpaceBefore(node.OpenBracketToken);
        _cursor = node.CloseBracketToken.Span.End;

        // Parse initializer
        JContainer<Expression>? initializer = null;
        if (node.Initializer != null)
        {
            initializer = ParseArrayInitializer(node.Initializer);
        }

        // Create NewArray with no explicit type (implicit stackalloc[] { ... })
        var newArray = new NewArray(
            Tree.RandomId(), arrayPrefix, Markers.Empty,
            null, // No type expression for implicit stack alloc
            [new ArrayDimension(
                Tree.RandomId(), Space.Empty, Markers.Empty,
                new JRightPadded<Expression>(
                    new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                    Space.Empty, Markers.Empty))],
            initializer, _typeMapping?.TargetType(node));

        return new StackAllocExpression(Tree.RandomId(), prefix, Markers.Empty, newArray);
    }

    public override J VisitAnonymousObjectCreationExpression(AnonymousObjectCreationExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.NewKeyword.Span.End;

        // Parse the initializer block
        var beforeBrace = ExtractSpaceBefore(node.OpenBraceToken);
        _cursor = node.OpenBraceToken.Span.End;

        var elements = new List<JRightPadded<Expression>>();
        for (int i = 0; i < node.Initializers.Count; i++)
        {
            var expr = (Expression)Visit(node.Initializers[i])!;
            Space afterSpace;
            var elemMarkers = Markers.Empty;
            var isLast = i == node.Initializers.Count - 1;
            if (!isLast && i < node.Initializers.SeparatorCount)
            {
                // Non-last element with comma separator
                var sep = node.Initializers.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
            }
            else if (isLast && i < node.Initializers.SeparatorCount)
            {
                // Last element with trailing comma
                var sep = node.Initializers.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
                var suffix = ExtractSpaceBefore(node.CloseBraceToken);
                elemMarkers = elemMarkers.Add(new TrailingComma(Tree.RandomId(), suffix));
            }
            else
            {
                // Last element without trailing comma
                afterSpace = ExtractSpaceBefore(node.CloseBraceToken);
            }
            elements.Add(new JRightPadded<Expression>(expr, afterSpace, elemMarkers));
        }

        if (node.Initializers.Count == 0)
        {
            // Empty: new { } — use sentinel Empty to preserve inner space
            var innerSpace = ExtractSpaceBefore(node.CloseBraceToken);
            elements.Add(new JRightPadded<Expression>(
                new Empty(Tree.RandomId(), Space.Empty, Markers.Empty),
                innerSpace, Markers.Empty));
        }

        _cursor = node.CloseBraceToken.Span.End;

        return new AnonymousObjectCreationExpression(Tree.RandomId(), prefix, Markers.Empty,
            new JContainer<Expression>(beforeBrace, elements, Markers.Empty), _typeMapping?.Type(node));
    }

    public override J VisitAnonymousObjectMemberDeclarator(AnonymousObjectMemberDeclaratorSyntax node)
    {
        // Inside anonymous object: Name = value or just value
        if (node.NameEquals != null)
        {
            var prefix = ExtractPrefix(node);
            var property = _typeMapping?.VariableType(node);
            var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], node.NameEquals.Name.Identifier.Text, property?.Type, property);
            _cursor = node.NameEquals.Name.Span.End;

            var eqSpace = ExtractSpaceBefore(node.NameEquals.EqualsToken);
            _cursor = node.NameEquals.EqualsToken.Span.End;

            var value = (Expression)Visit(node.Expression)!;
            return new Assignment(Tree.RandomId(), prefix, Markers.Empty, name,
                new JLeftPadded<Expression>(eqSpace, value), property?.Type);
        }
        else
        {
            return (Expression)Visit(node.Expression)!;
        }
    }

    public override J VisitWithExpression(WithExpressionSyntax node)
    {
        var prefix = ExtractPrefix(node);
        var expression = (Expression)Visit(node.Expression)!;

        var withSpace = ExtractSpaceBefore(node.WithKeyword);
        _cursor = node.WithKeyword.Span.End;

        var initializer = (Expression)Visit(node.Initializer)!;

        return new WithExpression(Tree.RandomId(), prefix, Markers.Empty,
            expression, new JLeftPadded<Expression>(withSpace, initializer), _typeMapping?.Type(node));
    }

    /// <summary>
    /// The arguments of a C# 15 collection expression, as <c>with(capacity: 4)</c> in <c>[with(capacity: 4), 1, 2]</c>:
    /// a call of the constructor or the method that creates the collection.
    /// </summary>
    public override J VisitWithElement(WithElementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.WithKeyword.Span.End;

        var methodType = _typeMapping?.MethodType(node);
        var name = new Identifier(Tree.RandomId(), Space.Empty, Markers.Empty, [], node.WithKeyword.Text, methodType, null);

        return new MethodInvocation(Tree.RandomId(), prefix, Markers.Empty, null, name, null,
            ParseArgumentList(node.ArgumentList), methodType);
    }

    public override J VisitSpreadElement(SpreadElementSyntax node)
    {
        var prefix = ExtractPrefix(node);
        _cursor = node.OperatorToken.Span.End;

        var expression = (Expression)Visit(node.Expression)!;

        return new SpreadExpression(Tree.RandomId(), prefix, Markers.Empty, expression, _typeMapping?.Type(node.Expression));
    }

    public override J VisitFunctionPointerType(FunctionPointerTypeSyntax node)
    {
        var prefix = ExtractPrefix(node);
        // Advance past 'delegate' keyword
        _cursor = node.DelegateKeyword.Span.End;
        // Advance past '*'
        _cursor = node.AsteriskToken.Span.End;

        JLeftPadded<CallingConventionKind>? callingConvention = null;
        JContainer<Identifier>? unmanagedConventionTypes = null;

        if (node.CallingConvention != null)
        {
            var convSpace = ExtractSpaceBefore(node.CallingConvention.ManagedOrUnmanagedKeyword);
            _cursor = node.CallingConvention.ManagedOrUnmanagedKeyword.Span.End;

            var kind = node.CallingConvention.ManagedOrUnmanagedKeyword.Text == "managed"
                ? CallingConventionKind.Managed
                : CallingConventionKind.Unmanaged;

            callingConvention = new JLeftPadded<CallingConventionKind>(convSpace, kind);

            if (node.CallingConvention.UnmanagedCallingConventionList != null)
            {
                var bracketSpace = ExtractSpaceBefore(node.CallingConvention.UnmanagedCallingConventionList.OpenBracketToken);
                _cursor = node.CallingConvention.UnmanagedCallingConventionList.OpenBracketToken.Span.End;

                var types = new List<JRightPadded<Identifier>>();
                var callingConventionList = node.CallingConvention.UnmanagedCallingConventionList.CallingConventions;
                for (int i = 0; i < callingConventionList.Count; i++)
                {
                    var convType = callingConventionList[i];
                    var typePrefix = ExtractSpaceBefore(convType.Name);
                    _cursor = convType.Name.Span.End;
                    var id = new Identifier(Tree.RandomId(), typePrefix, Markers.Empty, [], convType.Name.Text, null, null);

                    Space afterSpace;
                    if (i < callingConventionList.SeparatorCount)
                    {
                        var sep = callingConventionList.GetSeparator(i);
                        afterSpace = ExtractSpaceBefore(sep);
                        _cursor = sep.Span.End;
                    }
                    else
                    {
                        afterSpace = ExtractSpaceBefore(node.CallingConvention.UnmanagedCallingConventionList.CloseBracketToken);
                    }
                    types.Add(new JRightPadded<Identifier>(id, afterSpace, Markers.Empty));
                }
                _cursor = node.CallingConvention.UnmanagedCallingConventionList.CloseBracketToken.Span.End;

                unmanagedConventionTypes = new JContainer<Identifier>(bracketSpace, types, Markers.Empty);
            }
        }

        // Parse parameter list: <type1, type2, ..., returnType>
        var angleBracketSpace = ExtractSpaceBefore(node.ParameterList.LessThanToken);
        _cursor = node.ParameterList.LessThanToken.Span.End;

        var paramTypes = new List<JRightPadded<TypeTree>>();
        for (int i = 0; i < node.ParameterList.Parameters.Count; i++)
        {
            var param = node.ParameterList.Parameters[i];
            var typeExpr = VisitType(param.Type)!;

            Space afterSpace;
            if (i < node.ParameterList.Parameters.SeparatorCount)
            {
                var sep = node.ParameterList.Parameters.GetSeparator(i);
                afterSpace = ExtractSpaceBefore(sep);
                _cursor = sep.Span.End;
            }
            else
            {
                afterSpace = ExtractSpaceBefore(node.ParameterList.GreaterThanToken);
            }
            paramTypes.Add(new JRightPadded<TypeTree>(typeExpr, afterSpace, Markers.Empty));
        }
        _cursor = node.ParameterList.GreaterThanToken.Span.End;

        return new FunctionPointerType(Tree.RandomId(), prefix, Markers.Empty,
            callingConvention, unmanagedConventionTypes,
            new JContainer<TypeTree>(angleBracketSpace, paramTypes, Markers.Empty), _typeMapping?.Type(node));
    }

    /// <summary>
    /// Maps a numeric literal constant to a (value, type) pair whose runtime type matches
    /// the declared primitive. decimal/uint/ulong have no Java equivalent: decimal narrows
    /// to double, uint widens to long, and ulong reinterprets its bits as a signed long;
    /// the original text is preserved in ValueSource so printing is unaffected.
    /// </summary>
    private static (object? Value, JavaType.Primitive Type) NormalizeNumericLiteral(object? value) => value switch
    {
        int i => (i, JavaType.Primitive.Of(JavaType.PrimitiveKind.Int)),
        long l => (l, JavaType.Primitive.Of(JavaType.PrimitiveKind.Long)),
        float f => (f, JavaType.Primitive.Of(JavaType.PrimitiveKind.Float)),
        double d => (d, JavaType.Primitive.Of(JavaType.PrimitiveKind.Double)),
        decimal m => ((double)m, JavaType.Primitive.Of(JavaType.PrimitiveKind.Double)),
        uint u => ((long)u, JavaType.Primitive.Of(JavaType.PrimitiveKind.Long)),
        ulong ul => (unchecked((long)ul), JavaType.Primitive.Of(JavaType.PrimitiveKind.Long)),
        short s => (s, JavaType.Primitive.Of(JavaType.PrimitiveKind.Short)),
        sbyte sb => (sb, JavaType.Primitive.Of(JavaType.PrimitiveKind.Byte)),
        ushort us => ((int)us, JavaType.Primitive.Of(JavaType.PrimitiveKind.Int)),
        byte b => ((short)b, JavaType.Primitive.Of(JavaType.PrimitiveKind.Short)), // Java byte cannot hold 128-255
        _ => (value, JavaType.Primitive.Of(JavaType.PrimitiveKind.Int))
    };

    private static JavaType.Primitive? GetPrimitiveType(SyntaxKind kind)
    {
        return kind switch
        {
            SyntaxKind.StringLiteralExpression => JavaType.Primitive.Of(JavaType.PrimitiveKind.String),
            SyntaxKind.NumericLiteralExpression => JavaType.Primitive.Of(JavaType.PrimitiveKind.Int),
            SyntaxKind.TrueLiteralExpression => JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean),
            SyntaxKind.FalseLiteralExpression => JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean),
            SyntaxKind.CharacterLiteralExpression => JavaType.Primitive.Of(JavaType.PrimitiveKind.Char),
            SyntaxKind.NullLiteralExpression => JavaType.Primitive.Of(JavaType.PrimitiveKind.Null),
            _ => null
        };
    }
}
