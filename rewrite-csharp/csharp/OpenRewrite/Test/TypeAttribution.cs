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
using System.Text;
using System.Text.RegularExpressions;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Microsoft.CodeAnalysis.Operations;
using Microsoft.CodeAnalysis.Text;
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using JSwitchExpression = OpenRewrite.Java.SwitchExpression;
using CsSwitchExpression = OpenRewrite.CSharp.SwitchExpression;

namespace OpenRewrite.Test;

/// <summary>
/// Finds the nodes of a tree whose types differ from what the compiler says about the text they print.
/// The expected types come from Roslyn's symbols and not from the parser's type mapping, so a mistake there shows too.
/// </summary>
internal static class TypeAttribution
{
    private static readonly Regex Whitespace = new(@"\s+");

    /// <param name="Property">The property of the node that holds the type, such as <c>MethodType</c>.</param>
    /// <param name="Text">The source text the node prints.</param>
    internal sealed record Difference(J Node, J? Parent, string Property, string Actual, string Expected, SyntaxNode? Syntax, string Text);

    private const string None = "nothing";
    private const string Unmatched = "no syntax found";
    private const string Unknown = "Unknown";
    private const string Unresolved = "<unresolved>";
    private const string Boolean = "bool";
    private const string Null = "null";

    /// <summary>
    /// What no node or type can hold. The nodes that are missing a type field and the kinds of type that
    /// <see cref="JavaType"/> lacks leave this list as they are added. A pointer or function pointer is
    /// <see cref="JavaType.Unknown"/>, and an array's type doesn't say how many dimensions it has.
    /// </summary>
    private static readonly (string Reason, Func<Difference, bool> Covers)[] Gaps =
    [
        ("an initializer's index, as in { [0] = 1 }, has no type field", d => d.Node is ImplicitElementAccess),
        ("a tuple has no type field", d => d.Node is TupleExpression),
        ("a range has no type field", d => d.Node is RangeExpression),
        ("a switch expression has no type field", d => d.Node is CsSwitchExpression),
        ("a statement in the place of an expression, as throw or a declaration in a pattern, has no type field", d => d.Node is StatementExpression),
        ("an initializer in braces has no type field", d => d.Node is InitializerExpression),
        ("an enum member has no type field", d => d.Node is EnumMemberDeclaration),
        ("a pointer type has no type field, nor has a cast to one", d => d.Node is PointerType or TypeCast { Clazz.Tree.Element: PointerType }),
        ("default without a type has no type field", d => d.Node is DefaultExpression { TypeOperator: null }),
        ("a property pattern without a type has no type field", d => d.Node is PropertyPattern { TypeQualifier: null }),
        ("a query has the type of its from clause", d => d.Node is QueryExpression),
        ("a call has the return type of its method, and nameof and a dynamic call have no method", d => d is { Node: MethodInvocation { MethodType: null }, Property: "Type" }),
        ("new has the type its constructor returns, and new T() has no constructor", d => d is { Node: NewClass { ConstructorType: null }, Property: "Type" }),
        ("a literal's type is one of Java's primitives, which have no unsigned numbers, decimals or spans", d => d is
            { Node: Literal, Expected: "System.UInt32" or "System.UInt64", Actual: "long" } or
            { Node: Literal, Expected: "System.Decimal", Actual: "double" } or
            { Node: Literal, Expected: "System.ReadOnlySpan`1<byte>", Actual: None }),
    ];

    private const int MaxPerFile = 5;
    private const int SnippetLength = 60;

    public static void AssertParsed(CompilationUnit cu, SemanticModel model)
    {
        var differences = Find(cu, model);
        if (differences.Count > 0)
        {
            Assert.Fail(
                "The parser gives nodes other types than the compiler does. This means there is a bug in the parser " +
                "implementation itself.\n" + Describe(cu, differences));
        }
    }

    /// <param name="fresh">What the compiler says about each compilation unit the recipe left, by the recipe's output.</param>
    public static void AssertRecipeOutput(Recipe recipe, IEnumerable<Result> results,
        IReadOnlyDictionary<SourceFile, RewriteTest.FreshParse> fresh)
    {
        var found = new StringBuilder();
        foreach (var (before, after) in results)
        {
            if (after is CompilationUnit cu && fresh.TryGetValue(after, out var parse) && parse is { Unit: not null, Model: { } model } &&
                Find(cu, model, owners: false, unresolved: true).Where(d => !IsMadeFromItsName(d)).ToList() is { Count: > 0 } all &&
                WithoutUnresolved(all, model, before) is { Count: > 0 } differences)
            {
                found.Append(Describe(cu, differences));
            }
        }

        if (found.Length > 0)
        {
            Assert.Fail(
                "Give the nodes the recipe makes the types the compiler resolves for them.\n" +
                $"The output of {recipe.Name} holds nodes with other types than the compiler resolves for the text they " +
                "print:\n" +
                found +
                "A recipe that runs after it, and a Java recipe that matches types, misses a node without its type. " +
                "If the output is meant to differ, opt out with " +
                "spec.SetValidations(new Validations { TypesAttributed = false }).");
        }
    }

    /// <summary>
    /// A recipe option names a generic type as <c>New.Crate`1</c>, so the type Java's <c>ChangeType</c> makes from it has
    /// no type parameters.
    /// </summary>
    private static bool IsMadeFromItsName(Difference difference) => difference.Expected.StartsWith(difference.Actual + "<~", StringComparison.Ordinal);

    /// <summary>
    /// Leaves out what the compiler can't tell of a file with an error, since a recipe can write code that needs a
    /// reference the test doesn't have. An unresolved attribute, for one, leaves its arguments without a type. What
    /// stays is a node that neither the compiler nor the recipe gives a type, unless the input has it too.
    /// </summary>
    private static List<Difference> WithoutUnresolved(List<Difference> differences, SemanticModel model, SourceFile? before)
    {
        if (!model.GetDiagnostics().Any(d => d.Severity == DiagnosticSeverity.Error))
        {
            // the compiler has no type for some code that compiles, such as a lambda or the constraint notnull
            return differences.Where(d => !IsUntyped(d)).ToList();
        }
        var untyped = differences.Any(IsUntyped) && before is CompilationUnit cu ? UntypedNodes(cu) : [];
        return differences.Where(d => IsUntyped(d)
            ? !untyped.Contains((d.Node.Id, d.Property))
            : d.Expected != None && !d.Expected.Contains(Unresolved)).ToList();
    }

    private static bool IsUntyped(Difference difference) => difference is { Actual: None or Unknown, Expected: Unresolved };

    /// <summary>The first branch of a source with an <c>#if</c>, which is the only one with types.</summary>
    private static CompilationUnit TypedBranch(CompilationUnit cu) =>
        cu.Members is [{ Element: ConditionalDirective directive }] ? directive.Branches[0].Element : cu;

    private static HashSet<(Guid, string)> UntypedNodes(CompilationUnit cu) => Print(TypedBranch(cu)).Nodes
        .SelectMany(n => TypedProperties.Of(n.Node).Where(p => p.Type is null or JavaType.Unknown).Select(p => (n.Node.Id, p.Property)))
        .ToHashSet();

    private static string Describe(CompilationUnit cu, List<Difference> differences)
    {
        var found = new StringBuilder($"  {cu.SourcePath}:\n");
        foreach (var difference in differences.Take(MaxPerFile))
        {
            var text = Whitespace.Replace(difference.Text.Trim(), " ");
            found.Append($"    {difference.Node.GetType().Name.Split('`')[0]} `{(text.Length > SnippetLength ? text[..SnippetLength] + "..." : text)}` " +
                         $"has {difference.Actual} as {difference.Property}" +
                         (IsUntyped(difference) ? ", and the compiler can't resolve it\n" : $" where the compiler has {difference.Expected}\n"));
        }
        if (differences.Count > MaxPerFile)
        {
            found.Append($"    and {differences.Count - MaxPerFile} more\n");
        }
        return found.ToString();
    }

    /// <param name="model">The semantic model of the text that <paramref name="cu"/> prints.</param>
    /// <param name="owners">
    /// Whether to compare the owner of a variable, which a recipe that changes a method's signature leaves outdated on
    /// the method's parameters.
    /// </param>
    /// <param name="unresolved">
    /// Whether to also find the nodes without a type that the compiler can't resolve. A namespace never has one.
    /// </param>
    public static List<Difference> Find(CompilationUnit cu, SemanticModel model, bool owners = true, bool unresolved = false)
    {
        var typedBranch = TypedBranch(cu);
        if (typedBranch != cu)
        {
            // its text has a comment where each directive was
            cu = typedBranch;
            var branch = CSharpSyntaxTree.ParseText(Print(cu).Printed.ToString(),
                ((CSharpParseOptions)model.SyntaxTree.Options).WithPreprocessorSymbols(Array.Empty<string>()), model.SyntaxTree.FilePath);
            model = model.Compilation.ReplaceSyntaxTree(model.SyntaxTree, branch).GetSemanticModel(branch);
        }
        var (printed, nodes) = Print(cu);
        var text = printed.ToString();
        var root = model.SyntaxTree.GetRoot();
        var differences = new List<Difference>();
        foreach (var (node, parent, start, end) in nodes)
        {
            var typed = TypedProperties.Of(node);
            if (end <= start || Source.At(root, start, end) is not { } source)
            {
                continue;
            }
            var compiler = new Compiler(model, source, owners);
            var calls = Calls(node.Markers.MarkerList.OfType<CalledMethod>().Select(m => Name(m.MethodType)));
            var expectedCalls = Calls(compiler.CalledWithoutName(node).Select(Method));
            // an expression statement has the markers of its expression
            if (calls != expectedCalls && node is not ExpressionStatement)
            {
                differences.Add(new Difference(node, parent, nameof(CalledMethod), calls, expectedCalls, source.Whole.LastOrDefault(), text[start..end]));
            }
            foreach (var (property, type) in typed)
            {
                var stored = TypedProperties.IsStored(node, property);
                var actual = type is JavaType.Variable variable ? Variable(variable, owners) : Name(type);
                var expected = compiler.Expected(node, parent, property);
                // a type that a node takes from a child is checked on the child
                if ((!Same(actual, expected) || unresolved && expected == Unresolved && !source.MayBeNamespace) && (stored || expected is not (None or Unmatched)))
                {
                    var difference = new Difference(node, parent, property, actual, expected, source.Whole.LastOrDefault(), text[start..end]);
                    if (!Gaps.Any(gap => gap.Covers(difference)))
                    {
                        differences.Add(difference);
                    }
                }
            }
        }
        return differences;
    }

    private static string Calls(IEnumerable<string> methods) =>
        string.Join(" and ", methods.Order(StringComparer.Ordinal)) is { Length: > 0 } calls ? calls : None;

    /// <summary>Where the source doesn't compile, a tree has no type or <see cref="JavaType.Unknown"/>.</summary>
    private static bool Same(string actual, string expected) => expected == Unresolved
        ? actual is None or Unknown
        : actual == expected.Replace(Unresolved, Unknown);

    private static (Printed Printed, List<(J Node, J? Parent, int Start, int End)> Nodes) Print(CompilationUnit cu)
    {
        var printed = new Printed();
        var positions = new Positions();
        positions.Visit(cu, printed);
        var nodes = positions.Nodes.Where(n => n.End > n.Start).ToList();
        var unprinted = new Unprinted(nodes);
        unprinted.Visit(cu, 0);
        return (printed, [..nodes, ..unprinted.Nodes]);
    }

    /// <summary>The syntax a node prints, found by the first and the last of its tokens.</summary>
    /// <param name="Whole">The syntax nodes that span exactly these tokens, inner ones first.</param>
    private sealed record Source(SyntaxToken First, SyntaxToken Last, List<SyntaxNode> Whole)
    {
        /// <returns>Null when there is no token between <paramref name="start"/> and <paramref name="end"/>.</returns>
        public static Source? At(SyntaxNode root, int start, int end)
        {
            var first = root.FindToken(start);
            if (first.Span.End <= start)
            {
                first = first.GetNextToken();
            }
            var last = root.FindToken(end - 1);
            if (last.SpanStart >= end)
            {
                last = last.GetPreviousToken();
            }
            if (first.Parent == null || last.Span.End <= first.SpanStart)
            {
                return null;
            }
            var whole = first.Parent.AncestorsAndSelf().TakeWhile(n => n.SpanStart == first.SpanStart && n.Span.End <= last.Span.End)
                .Where(n => n.Span.End == last.Span.End).ToList();
            return new Source(first, last, whole);
        }

        /// <summary>
        /// The outermost <typeparamref name="T"/> that ends with these tokens and doesn't start before them. In
        /// <c>a?.B().C()</c> the call of <c>B</c> is the syntax <c>.B()</c>, and its node prints <c>a?.B()</c>.
        /// </summary>
        public T? Ending<T>() where T : SyntaxNode =>
            Last.Parent!.AncestorsAndSelf().TakeWhile(n => n.Span.End == Last.Span.End && n.SpanStart >= First.SpanStart).OfType<T>().LastOrDefault();

        /// <summary>Whether these tokens are in a using or what a dot follows, which may be a namespace.</summary>
        public bool MayBeNamespace => First.Parent!.FirstAncestorOrSelf<UsingDirectiveSyntax>() != null ||
                                      Last.GetNextToken().IsKind(SyntaxKind.DotToken);

        /// <summary>
        /// The innermost declaration these tokens are the part of that its node prints, which leaves out the attributes
        /// before it or the semicolon after it.
        /// </summary>
        public T? Declaration<T>() where T : SyntaxNode =>
            First.Parent!.AncestorsAndSelf().OfType<T>().FirstOrDefault(n => n.Span.Contains(First.Span) && n.Span.Contains(Last.Span));
    }

    /// <summary>What the compiler says about the syntax a node prints.</summary>
    private sealed class Compiler(SemanticModel model, Source source, bool owners)
    {
        public string Expected(J node, J? parent, string property) => (node, property) switch
        {
            (ClassDeclaration, _) => source.Declaration<MemberDeclarationSyntax>() is { } type ? TypeOf(model.GetDeclaredSymbol(type)) : Unmatched,
            (MethodDeclaration or OperatorDeclaration or ConversionOperatorDeclaration, _) => DeclaredMethod(),
            (Identifier { SimpleName: "" } or NamedVariable { Name.SimpleName: "" }, _) => Unnamed(holdsVariable: node is NamedVariable || property == "FieldType"),
            (NamedVariable, "Type") => DeclaredVariable(),
            (ConstrainedTypeParameter, _) => source.First.Parent!.AncestorsAndSelf().OfType<TypeParameterSyntax>().FirstOrDefault() is { } typeParameter ? TypeOf(model.GetDeclaredSymbol(typeParameter))
                : source.First.Parent!.AncestorsAndSelf().OfType<TypeParameterConstraintClauseSyntax>().FirstOrDefault() is { } constraint ? TypeOfExpression(constraint.Name) : Unmatched,
            // the name of a primary constructor, which has no name of its own
            (Identifier, _) when parent is MethodDeclaration && parent.Markers.FindFirst<PrimaryConstructor>() != null =>
                property == "Type" ? DeclaredMethod() : None,
            // code that doesn't parse has no type
            (Empty or Erroneous, _) => None,
            // the name in f(1)(2), which has no name there
            (Identifier, _) when parent is MethodInvocation call && call.Name.Id == node.Id && call.Markers.FindFirst<DelegateInvocation>() != null =>
                property == "Type" ? Method(Called()) : None,
            // a second constraint clause for a type parameter, which doesn't compile
            (Identifier, _) when parent is TypeParameter && source.First.Parent is not TypeParameterSyntax => None,
            // in grid[0, 1] the node of grid[0 is no expression
            (ArrayAccess, _) when parent is ArrayAccess && parent.Markers.FindFirst<MultiDimensionalArray>() != null => None,
            (Identifier name, "FieldType") => Named(name, parent) is var (symbol, _) ? Variable(symbol) : DeclaresNothing ? None : Unmatched,
            (Identifier name, _) => TypeOfName(name, parent),
            (MemberReference, "VariableType") => Variable(Symbol),
            (MemberReference, "MethodType") => Method(Symbol as IMethodSymbol),
            (MethodInvocation, "MethodType") or (NewClass, "ConstructorType") => Called() is { } method ? Method(method) : NamesNothing ? Unresolved : None,
            (MethodInvocation or NewClass, _) when Called() is { } called => TypeOf(called.MethodKind == MethodKind.Constructor ? called.ContainingType : called.ReturnType),
            // the type of the node inside, which is checked there
            (NamedExpression or RefExpression or NullSafeExpression or CheckedExpression or StackAllocExpression or PositionalPattern, _) => None,
            (_, "Type") when IsParentheses(node) || IsControlParentheses(node) => None,
            (FieldAccess, _) when parent is ParameterizedType generic && generic.Clazz.Id == node.Id => RawType(),
            (SpreadExpression, _) => source.Whole.OfType<SpreadElementSyntax>().LastOrDefault() is { } spread ? TypeOfExpression(spread.Expression) : Unmatched,
            (Assignment, _) when source.Whole.OfType<AnonymousObjectMemberDeclaratorSyntax>().LastOrDefault() is { } member => TypeOf(model.GetDeclaredSymbol(member)),
            (ArrayType, _) when source.Whole.Count == 0 => InnerArray((ArrayType)node),
            (Literal, _) => TypeOfLiteral(),
            (DeconstructionPattern, _) => source.Declaration<RecursivePatternSyntax>() is { } positional ? TypeOfPattern(positional) : Unmatched,
            (PointerDereference, _) when !source.First.IsKind(SyntaxKind.AsteriskToken) =>
                Whole is { } pointer ? model.GetTypeInfo(pointer).Type is IPointerTypeSymbol { PointedAtType: var pointee } ? Name(pointee) : Unresolved : Unmatched,
            (AwaitExpression, _) when source.Whole.OfType<StatementSyntax>().Any() => None,
            (Assignment, _) when source.Ending<AttributeArgumentSyntax>() is { NameEquals.Name: var set } =>
                model.GetSymbolInfo(set).Symbol is { } named ? TypeOf(named) : Unresolved,
            (NewArray, _) when source.First.GetPreviousToken() is { RawKind: (int)SyntaxKind.StackAllocKeyword, Parent: ExpressionSyntax stackAlloc } =>
                TypeOfExpression(stackAlloc),
            // the compiler gives (Delegate)M the type Action
            (TypeCast, _) when Whole is CastExpressionSyntax cast => TypeOfExpression(cast.Type),
            (Lambda or CsLambda, _) => source.Whole.OfType<AnonymousFunctionExpressionSyntax>().LastOrDefault() is { } lambda ? TypeOfLambda(lambda, ((Expression)node).Type == null) : Unmatched,
            (RelationalPattern or ConstantPattern or ListPattern or SlicePattern or WhenClause, _) => Boolean,
            (CsUnary { Operator.Element: CsUnary.OperatorKind.Not }, _) => Boolean,
            (CsBinary { Operator.Element: CsBinary.OperatorType.And or CsBinary.OperatorType.Or }, _) => Boolean,
            (Pattern or VariableDesignation, _) => TypeOfPattern(),
            _ => TypeOfExpression()
        };

        private string RawType() => source.Last.Parent is GenericNameSyntax generic && Bound(generic) is { } symbol
            ? NamedType(symbol) is { } type ? Name(type.OriginalDefinition) : TypeOf(symbol)
            : Unresolved;

        /// <summary>The type a name stands for, which the name of an attribute binds to a constructor of.</summary>
        private static INamedTypeSymbol? NamedType(ISymbol? symbol) =>
            symbol is IMethodSymbol { MethodKind: MethodKind.Constructor } constructor ? constructor.ContainingType : symbol as INamedTypeSymbol;

        /// <summary>In <c>int[][]</c> the node of <c>int[]</c> has no syntax of its own.</summary>
        private string InnerArray(ArrayType node)
        {
            if (source.Declaration<ArrayTypeSyntax>() is not { } array)
            {
                return Unmatched;
            }
            var ranks = 1;
            for (var inner = node.ElementType; inner is ArrayType next; inner = next.ElementType)
            {
                ranks++;
            }
            return model.GetTypeInfo(array.ElementType).Type is { } element
                ? Name(element) + string.Concat(Enumerable.Repeat("[]", ranks))
                : Unresolved;
        }

        private string TypeOfLiteral()
        {
            if (source.First.Parent is InterpolatedStringTextSyntax)
            {
                return "System.String";
            }
            if (source.First.IsKind(SyntaxKind.NullKeyword))
            {
                return Null;
            }
            var type = Whole != null ? model.GetTypeInfo(Whole).Type : null;
            // the compiler doesn't bind an argument of what it can't call
            type ??= source.First.Value is { } value ? model.Compilation.GetTypeByMetadataName(value.GetType().FullName!) : null;
            return type != null ? Name(type) : Unmatched;
        }

        /// <summary>The delegate or expression tree a lambda converts to, or else its own type.</summary>
        private string TypeOfLambda(AnonymousFunctionExpressionSyntax lambda, bool untyped)
        {
            var info = model.GetTypeInfo(lambda);
            var type = new[] { info.ConvertedType, info.Type }.OfType<INamedTypeSymbol>()
                .FirstOrDefault(t => t.TypeKind == TypeKind.Delegate || t is { Name: "Expression", Arity: 1 });
            // what an argument of a call that doesn't bind converts to is a guess of the compiler
            var guessed = lambda.Parent is ArgumentSyntax { Parent.Parent: { } call } && model.GetSymbolInfo(call).Symbol == null;
            return type != null && !(guessed && untyped) ? Name(type) : Unresolved;
        }

        private static bool IsParentheses(J node) => node.GetType() is { IsGenericType: true } type && type.GetGenericTypeDefinition() == typeof(Parentheses<>);

        private static bool IsControlParentheses(J node) => node.GetType() is { IsGenericType: true } type && type.GetGenericTypeDefinition() == typeof(ControlParentheses<>);

        private ExpressionSyntax? Whole => source.Whole.OfType<ExpressionSyntax>().LastOrDefault();

        private ISymbol? Symbol => Whole is { } expression ? Bound(expression) : null;

        /// <summary>The symbol a name or call binds to, the first of its overloads where it names all of them.</summary>
        private ISymbol? Bound(SyntaxNode syntax)
        {
            var info = model.GetSymbolInfo(syntax);
            return info.Symbol ??
                   (info.CandidateReason == CandidateReason.MemberGroup ? info.CandidateSymbols.FirstOrDefault() : null) ??
                   // a method that converts to Delegate or object, which only a group of one method does
                   (model.GetMemberGroup(syntax) is [IMethodSymbol only] ? only : null);
        }

        private IMethodSymbol? Called()
        {
            SyntaxNode? call = source.Ending<InvocationExpressionSyntax>() ??
                               source.Ending<BaseObjectCreationExpressionSyntax>() ??
                               source.Ending<ConstructorInitializerSyntax>() ??
                               source.Ending<PrimaryConstructorBaseTypeSyntax>() ??
                               source.Ending<WithElementSyntax>() ??
                               (SyntaxNode?)source.Declaration<ConstructorInitializerSyntax>();
            return call == null ? null
                : model.GetSymbolInfo(call).Symbol as IMethodSymbol ??
                  // the compiler reports no symbol for new Action(M)
                  (call is BaseObjectCreationExpressionSyntax && model.GetTypeInfo(call).Type is INamedTypeSymbol { TypeKind: TypeKind.Delegate } type ? type.InstanceConstructors.Single() : null);
        }

        /// <summary>
        /// Whether what is called doesn't resolve, unlike a nameof or a dynamic call, which has no method either. An error in
        /// an argument isn't one of the call.
        /// </summary>
        private bool NamesNothing =>
            (source.Ending<InvocationExpressionSyntax>()?.Expression ?? (SyntaxNode?)source.Ending<ObjectCreationExpressionSyntax>()?.Type) is { } named &&
            model.GetDiagnostics(named.Span).Any(d => d.Severity == DiagnosticSeverity.Error && named.Span.Contains(d.Location.SourceSpan));

        /// <summary>The operators, conversions, indexers and constructors that a node calls and its source doesn't name.</summary>
        public IEnumerable<IMethodSymbol> CalledWithoutName(J node)
        {
            switch (node)
            {
                case Annotation when source.Whole.OfType<AttributeSyntax>().FirstOrDefault() is { } attribute:
                    return model.GetSymbolInfo(attribute).Symbol is IMethodSymbol constructor ? [constructor] : [];
                case TypeWithArguments when source.Whole.OfType<PrimaryConstructorBaseTypeSyntax>().FirstOrDefault() is { } type:
                    return model.GetSymbolInfo(type).Symbol is IMethodSymbol baseConstructor ? [baseConstructor] : [];
                case FromClause or LetClause or JoinClause or WhereClause when source.Whole.OfType<QueryClauseSyntax>().FirstOrDefault() is { } clause:
                    var info = model.GetQueryClauseInfo(clause);
                    return new[] { info.CastInfo.Symbol, info.OperationInfo.Symbol }.OfType<IMethodSymbol>();
                case Ordering or SelectClause or GroupClause when source.Whole.FirstOrDefault(n => n is OrderingSyntax or SelectOrGroupClauseSyntax) is { } part:
                    return model.GetSymbolInfo(part).Symbol is IMethodSymbol query ? [query] : [];
                case ForEachLoop or ForEachVariableLoop when source.First.Parent is CommonForEachStatementSyntax loop:
                    return new[] { model.GetForEachStatementInfo(loop).GetEnumeratorMethod }.OfType<IMethodSymbol>()
                        .Concat(loop is ForEachVariableStatementSyntax variables ? Deconstructs(model.GetDeconstructionInfo(variables)) : []);
                case DeconstructionPattern when source.First.Parent!.FirstAncestorOrSelf<RecursivePatternSyntax>() is { } pattern:
                    return model.GetOperation(pattern) is IRecursivePatternOperation { DeconstructSymbol: IMethodSymbol deconstruct } ? [deconstruct] : [];
                case Expression when node is Empty || IsControlParentheses(node):
                    return [];
                case Expression when (Whole ?? source.Ending<ElementBindingExpressionSyntax>() ?? (ExpressionSyntax?)source.Ending<ElementAccessExpressionSyntax>()) is { } expression:
                    return [..Conversion(expression), ..OperatorOrIndexer(expression), ..AwaitedAssignedOrAdded(node, expression)];
                default:
                    return [];
            }
        }

        private IEnumerable<IMethodSymbol> AwaitedAssignedOrAdded(J node, ExpressionSyntax expression) => (node, expression) switch
        {
            (AwaitExpression, AwaitExpressionSyntax awaited) => new[] { model.GetAwaitExpressionInfo(awaited).GetAwaiterMethod }.OfType<IMethodSymbol>(),
            (Assignment, AssignmentExpressionSyntax { Left: TupleExpressionSyntax or DeclarationExpressionSyntax } assignment) =>
                Deconstructs(model.GetDeconstructionInfo(assignment)),
            (InitializerExpression, InitializerExpressionSyntax { RawKind: (int)SyntaxKind.CollectionInitializerExpression } initializer) =>
                initializer.Expressions.Select(e => model.GetCollectionInitializerSymbolInfo(e).Symbol).OfType<IMethodSymbol>()
                    .Distinct<IMethodSymbol>(SymbolEqualityComparer.Default),
            _ => []
        };

        private static IEnumerable<IMethodSymbol> Deconstructs(DeconstructionInfo deconstruction) =>
            (deconstruction.Method is { } method ? [method] : Enumerable.Empty<IMethodSymbol>())
            .Concat(deconstruction.Nested.SelectMany(Deconstructs));

        /// <summary>The compiler reports a conversion of <c>(a.B)</c> on <c>a.B</c> and <c>B</c> too, and the outermost node has it.</summary>
        private IEnumerable<IMethodSymbol> Conversion(ExpressionSyntax expression) =>
            expression.Parent is not ParenthesizedExpressionSyntax &&
            !(expression.Parent is MemberAccessExpressionSyntax access && access.Name == expression) &&
            model.GetConversion(expression) is { IsUserDefined: true, MethodSymbol: { } conversion }
                ? [conversion]
                : [];

        private IEnumerable<IMethodSymbol> OperatorOrIndexer(ExpressionSyntax expression)
        {
            expression = Accessed(expression);
            // the compiler sees through parentheses and !, and the node inside them has the call
            return expression is ParenthesizedExpressionSyntax or PostfixUnaryExpressionSyntax { RawKind: (int)SyntaxKind.SuppressNullableWarningExpression }
                ? []
                : model.GetSymbolInfo(expression).Symbol switch
                {
                    IMethodSymbol { MethodKind: MethodKind.UserDefinedOperator or MethodKind.Conversion } called => [called],
                    IPropertySymbol { IsIndexer: true } indexer => Accessors(expression, indexer),
                    _ => []
                };
        }

        /// <summary>The node of <c>a?.B</c> is the access of <c>B</c>, which has the type of <c>B</c>.</summary>
        private static ExpressionSyntax Accessed(ExpressionSyntax expression)
        {
            while (expression is ConditionalAccessExpressionSyntax conditional)
            {
                expression = conditional.WhenNotNull;
            }
            return expression;
        }

        /// <summary>The getter of an indexer where its value is read, the setter where it is assigned, and both in <c>a[i]++</c>.</summary>
        private IEnumerable<IMethodSymbol> Accessors(ExpressionSyntax access, IPropertySymbol indexer)
        {
            if (indexer.SetMethod == null || indexer.GetMethod == null)
            {
                return [indexer.GetMethod ?? indexer.SetMethod!];
            }
            var target = model.GetOperation(access);
            while (target?.Parent is ITupleOperation)
            {
                target = target.Parent;
            }
            return target?.Parent switch
            {
                ISimpleAssignmentOperation assignment when assignment.Target == target => [indexer.SetMethod],
                IDeconstructionAssignmentOperation assignment when assignment.Target == target => [indexer.SetMethod],
                ICompoundAssignmentOperation assignment when assignment.Target == target => [indexer.GetMethod, indexer.SetMethod],
                ICoalesceAssignmentOperation assignment when assignment.Target == target => [indexer.GetMethod, indexer.SetMethod],
                IIncrementOrDecrementOperation => [indexer.GetMethod, indexer.SetMethod],
                _ => [indexer.GetMethod]
            };
        }

        private string DeclaredMethod()
        {
            var declaration = source.First.Parent!.AncestorsAndSelf().FirstOrDefault(n =>
                n is BaseMethodDeclarationSyntax or LocalFunctionStatementSyntax or TypeDeclarationSyntax && n.Span.Contains(source.Last.Span));
            return declaration switch
            {
                null => Unmatched,
                TypeDeclarationSyntax type => Method(PrimaryConstructor(type)),
                _ => Method(model.GetDeclaredSymbol(declaration) as IMethodSymbol)
            };
        }

        private IMethodSymbol? PrimaryConstructor(TypeDeclarationSyntax type) =>
            (model.GetDeclaredSymbol(type) as INamedTypeSymbol)?.InstanceConstructors.FirstOrDefault(c =>
                c.DeclaringSyntaxReferences.Any(r => r.SyntaxTree == type.SyntaxTree && r.Span == type.Span));

        /// <summary>The receiver of <c>extension(int)</c> is a parameter without a name. A catch clause without a name has no variable.</summary>
        private string Unnamed(bool holdsVariable)
        {
            var receiver = source.First.Parent is ExtensionBlockDeclarationSyntax { ParameterList.Parameters: [var parameter, ..] } ? model.GetDeclaredSymbol(parameter) : null;
            return holdsVariable ? Variable(receiver) : TypeOf(receiver);
        }

        private string DeclaredVariable()
        {
            if (Declares(source.First) is { } symbol)
            {
                return Variable(symbol);
            }
            return DeclaresNothing ? None : Unmatched;
        }

        /// <summary>The symbol whose declaration <paramref name="name"/> names.</summary>
        private ISymbol? Declares(SyntaxToken name) => name.Parent!.AncestorsAndSelf().TakeWhile(n => n is not StatementSyntax || n is ForEachStatementSyntax or LocalFunctionStatementSyntax or LabeledStatementSyntax)
            .Select(n => model.GetDeclaredSymbol(n)).FirstOrDefault(s => s != null && s.Locations.Any(l => l.SourceTree == name.SyntaxTree && l.SourceSpan.IntersectsWith(name.Span)));

        /// <summary>
        /// The first token is where a name or a type would be, and is a discard or a word of the language.
        /// </summary>
        private bool DeclaresNothing => source.First.Parent is DiscardDesignationSyntax or DiscardPatternSyntax or AttributeTargetSpecifierSyntax
            or ExternAliasDirectiveSyntax or InterpolationFormatClauseSyntax or VarPatternSyntax or FunctionPointerUnmanagedCallingConventionSyntax or ParameterSyntax
            or MakeRefExpressionSyntax or RefTypeExpressionSyntax or RefValueExpressionSyntax || source.First.IsKind(SyntaxKind.ArgListKeyword);

        /// <summary>The symbol a name declares or refers to, and the name's syntax where it is an expression.</summary>
        private (ISymbol? Symbol, SyntaxNode? Reference)? Named(Identifier name, J? parent)
        {
            if (Declares(source.First) is { } declared && source.First.Parent is not (SimpleNameSyntax or TypeSyntax or InstanceExpressionSyntax))
            {
                return (declared, null);
            }
            if (Reference is { } reference)
            {
                return (Bound(reference), reference);
            }
            return null;
        }

        /// <summary>The expression a name is, which for the name in <c>a?.B</c> or <c>B&lt;int&gt;</c> is the syntax around it.</summary>
        private SyntaxNode? Reference => source.First != source.Last && source.Whole.LastOrDefault() is MemberAccessExpressionSyntax path
            // Name.Length in a property pattern
            ? path.Name
            : source.First.Parent switch
        {
            SimpleNameSyntax name => name,
            InstanceExpressionSyntax instance => instance,
            ConstructorInitializerSyntax initializer => initializer,
            WithElementSyntax with => with,
            FieldExpressionSyntax backingField => backingField,
            PredefinedTypeSyntax keyword => keyword,
            _ => null
        };

        private string TypeOfName(Identifier name, J? parent)
        {
            if (Named(name, parent) is not var (symbol, reference))
            {
                return !DeclaresNothing ? Unmatched :
                    source.First.Parent is DiscardDesignationSyntax or DiscardPatternSyntax or VarPatternSyntax ? TypeOfPattern(source.First.Parent) : None;
            }
            if (parent is MethodInvocation call && call.Name.Id == name.Id)
            {
                // the name of a call has the type of the method it calls, as in Java
                return Method(Call(source.First));
            }
            if (reference is GenericNameSyntax && NamedType(symbol) is { } generic)
            {
                return Name(generic.OriginalDefinition);
            }
            if (reference == null)
            {
                return TypeOf(symbol);
            }
            var type = model.GetTypeInfo(reference).Type;
            return type != null ? Name(type) : TypeOf(symbol);
        }

        private IMethodSymbol? Call(SyntaxToken name) =>
            name.Parent!.AncestorsAndSelf().FirstOrDefault(n =>
                n is InvocationExpressionSyntax or ConstructorInitializerSyntax or PrimaryConstructorBaseTypeSyntax or WithElementSyntax) is { } call
                ? model.GetSymbolInfo(call).Symbol as IMethodSymbol
                : null;

        private string TypeOfPattern() => TypeOfPattern((SyntaxNode?)source.Whole.OfType<PatternSyntax>().LastOrDefault() ?? source.Whole.OfType<VariableDesignationSyntax>().LastOrDefault());

        private string TypeOfPattern(SyntaxNode? syntax)
        {
            switch (syntax)
            {
                case VariableDesignationSyntax { Parent: DeclarationExpressionSyntax declaration }:
                    return TypeOfExpression(declaration);
                case VarPatternSyntax { Designation: var designation }:
                    syntax = designation;
                    break;
                case DiscardDesignationSyntax { Parent: PatternSyntax and not VarPatternSyntax and var pattern }:
                    syntax = pattern;
                    break;
            }
            if (syntax == null)
            {
                return TypeOfExpression();
            }
            var type = model.GetTypeInfo(syntax).ConvertedType ?? (model.GetOperation(syntax) as IPatternOperation)?.NarrowedType;
            return type != null ? Name(type) : TypeOf(model.GetDeclaredSymbol(syntax));
        }

        private string TypeOfExpression()
        {
            var expression = Whole ?? (ExpressionSyntax?)source.Ending<ElementBindingExpressionSyntax>() ??
                source.Ending<ElementAccessExpressionSyntax>() ?? (ExpressionSyntax?)source.Ending<MemberBindingExpressionSyntax>() ?? (ExpressionSyntax?)source.Ending<MemberAccessExpressionSyntax>() ??
                source.Ending<PostfixUnaryExpressionSyntax>();
            return expression != null ? TypeOfExpression(expression) : Unmatched;
        }

        private string TypeOfExpression(ExpressionSyntax expression)
        {
            expression = Accessed(expression);
            var info = model.GetTypeInfo(expression);
            if (info.Type != null)
            {
                return Name(info.Type);
            }
            if (model.GetOperation(expression) is IMethodReferenceOperation { Parent: IDelegateCreationOperation { Type: { } created } })
            {
                return Name(created);
            }
            return Bound(expression) is { } symbol and not IMethodSymbol { MethodKind: MethodKind.AnonymousFunction }
                ? TypeOf(symbol)
                : info.ConvertedType != null ? Name(info.ConvertedType) : None;
        }

        private string Variable(ISymbol? symbol) =>
            TypeAttribution.Variable(symbol, symbol is IRangeVariableSymbol variable ? RangeType(variable) : null, owners);

        /// <summary>
        /// The type of a query's variable, which its symbol doesn't have. Its uses have it, and without one so does the
        /// parameter of the lambda that the query passes it to.
        /// </summary>
        private ITypeSymbol? RangeType(IRangeVariableSymbol variable)
        {
            var declaration = variable.DeclaringSyntaxReferences[0].GetSyntax();
            var query = declaration.AncestorsAndSelf().OfType<QueryExpressionSyntax>().First();
            return query.DescendantNodes().OfType<IdentifierNameSyntax>()
                       .Where(name => name.Identifier.ValueText == variable.Name && SymbolEqualityComparer.Default.Equals(model.GetSymbolInfo(name).Symbol, variable))
                       .Select(name => model.GetTypeInfo(name).Type).FirstOrDefault()
                   ?? (declaration is LetClauseSyntax let ? model.GetTypeInfo(let.Expression).Type : null)
                   ?? model.GetOperation(query)?.Descendants().OfType<IAnonymousFunctionOperation>().SelectMany(lambda => lambda.Symbol.Parameters)
                       .FirstOrDefault(parameter => parameter.Name == variable.Name && parameter.Locations.SequenceEqual(variable.Locations))?.Type;
        }

        private string TypeOf(ISymbol? symbol) => symbol switch
        {
            ITypeSymbol t => Name(t),
            IMethodSymbol m => Method(m),
            IFieldSymbol f => Name(f.Type),
            ILocalSymbol l => Name(l.Type),
            IParameterSymbol p => Name(p.Type),
            IPropertySymbol p => Name(p.Type),
            IEventSymbol e => Name(e.Type),
            IRangeVariableSymbol v => RangeType(v) is { } type ? Name(type) : Unresolved,
            _ => None
        };
    }

    /// <param name="rangeType">The type of a query's variable.</param>
    private static string Variable(ISymbol? symbol, ITypeSymbol? rangeType, bool owners)
    {
        var (type, owner) = symbol switch
        {
            IFieldSymbol f => (f.Type, Owner(f)),
            IPropertySymbol p => (p.Type, Owner(p)),
            IEventSymbol e => (e.Type, Owner(e)),
            ILocalSymbol l => (l.Type, None),
            IRangeVariableSymbol => (rangeType, None),
            IParameterSymbol { IsThis: false } p => (p.Type, Declarer(p)),
            _ => ((ITypeSymbol?)null, None)
        };
        return type == null ? None : $"{Name(type)} {(owners && owner != None ? owner + "." : "")}{NameOf(symbol!)}";
    }

    /// <summary>
    /// The method, lambda or accessor that declares a parameter. The parameters of an indexer are those of its getter,
    /// or else of its setter.
    /// </summary>
    private static string Declarer(IParameterSymbol parameter) => parameter.ContainingSymbol switch
    {
        IMethodSymbol method => Method(method),
        IPropertySymbol indexer => Method(indexer.GetMethod ?? indexer.SetMethod),
        _ => None
    };

    private static string Variable(JavaType.Variable variable, bool owners) =>
        $"{Name(variable.Type)} {(owners && variable.Owner != null ? Name(variable.Owner) + "." : "")}{variable.Name}";

    private static string Method(IMethodSymbol? method)
    {
        if (method == null)
        {
            return None;
        }
        method = method.ReducedFrom != null ? method.GetConstructedReducedFrom() ?? method : method;
        method = method.ContainingType is { IsExtension: true } ? Implementation(method) : method;
        var result = method.MethodKind == MethodKind.Constructor ? method.ContainingType : method.ReturnType;
        return $"{Name(result)} {Owner(method)}.{NameOf(method)}({string.Join(", ", method.Parameters.Select(p => Name(p.Type)))})";
    }

    /// <summary>The name of a member, which starts with the interface when it implements that explicitly.</summary>
    private static string NameOf(ISymbol member)
    {
        var implemented = member switch
        {
            IMethodSymbol m => m.ExplicitInterfaceImplementations.FirstOrDefault(),
            IPropertySymbol p => p.ExplicitInterfaceImplementations.FirstOrDefault(),
            IEventSymbol e => (ISymbol?)e.ExplicitInterfaceImplementations.FirstOrDefault(),
            _ => null
        };
        return implemented != null && member.Name.Contains('.') ? $"{QualifiedName(implemented.ContainingType)}.{implemented.Name}" : member.Name;
    }

    /// <summary>A member of an extension block is a static method of the class around the block, which takes the receiver first.</summary>
    private static IMethodSymbol Implementation(IMethodSymbol member)
    {
        if (member.OriginalDefinition.AssociatedExtensionImplementation?.OriginalDefinition is not { } implementation)
        {
            return member;
        }
        var arguments = member.ContainingType.TypeArguments.AddRange(member.TypeArguments);
        return arguments.Length > 0 && arguments.Length == implementation.Arity && !SymbolEqualityComparer.Default.Equals(member, member.OriginalDefinition)
            ? implementation.Construct(arguments.ToArray())
            : implementation;
    }

    private static string Owner(ISymbol member) =>
        member.ContainingType is { } type ? Name(type.IsExtension ? type.ContainingType : type, declaring: true) : None;

    private static string Name(ITypeSymbol type, bool declaring = false) => type switch
    {
        IErrorTypeSymbol => Unresolved,
        IDynamicTypeSymbol => "System.Object",
        IArrayTypeSymbol array => Name(array.ElementType) + "[]",
        ITypeParameterSymbol parameter => "~" + parameter.Name,
        IPointerTypeSymbol or IFunctionPointerTypeSymbol => Unknown,
        INamedTypeSymbol named when !declaring && Keyword(named.SpecialType) is { } keyword => keyword,
        // typeof(List<>)
        INamedTypeSymbol { IsUnboundGenericType: true } unbound => Name(unbound.OriginalDefinition),
        INamedTypeSymbol named => QualifiedName(named) + (named.TypeArguments.Length > 0
            ? $"<{string.Join(", ", named.TypeArguments.Select(a => Name(a)))}>"
            : ""),
        _ => type.ToString()!
    };

    private static string QualifiedName(INamedTypeSymbol type) =>
        (type.ContainingType != null ? QualifiedName(type.ContainingType) + "$"
            : type.ContainingNamespace is { IsGlobalNamespace: false } ns ? ns.ToDisplayString() + "." : "") +
        type.Name + (type.Arity > 0 ? "`" + type.Arity : "");

    private static string? Keyword(SpecialType type) => type switch
    {
        SpecialType.System_Boolean => Boolean,
        SpecialType.System_Byte => "byte",
        SpecialType.System_Char => "char",
        SpecialType.System_Double => "double",
        SpecialType.System_Single => "float",
        SpecialType.System_Int32 => "int",
        SpecialType.System_Int64 => "long",
        SpecialType.System_Int16 => "short",
        SpecialType.System_Void => "void",
        _ => null
    };

    /// <summary>The type as it reads in a failure, in the same words for a type of an LST and one of the compiler.</summary>
    private static string Name(JavaType? type) => type switch
    {
        null => None,
        JavaType.Unknown => Unknown,
        JavaType.Primitive { Kind: JavaType.PrimitiveKind.String } => "System.String",
        JavaType.Primitive primitive => primitive.Kind switch
        {
            JavaType.PrimitiveKind.Boolean => Boolean,
            JavaType.PrimitiveKind.Null => Null,
            _ => primitive.Kind.ToString().ToLowerInvariant()
        },
        JavaType.Array array => Name(array.ElemType) + "[]",
        JavaType.GenericTypeVariable variable => "~" + variable.Name,
        JavaType.Parameterized parameterized => Name(parameterized.Type, parameterized.TypeParameters),
        JavaType.Class cls => Name(cls, cls.TypeParameters),
        JavaType.Method method => $"{Name(method.ReturnType)} {Name(method.DeclaringType)}.{method.Name}" +
                                  $"({string.Join(", ", (method.ParameterTypes ?? []).Select(Name))})",
        JavaType.Variable variable => Variable(variable, owners: true),
        _ => type.ToString()!
    };

    private static string Name(JavaType.FullyQualified? type, IList<JavaType>? arguments) =>
        TypeUtils.GetFullyQualifiedName(type) + (arguments is { Count: > 0 } ? $"<{string.Join(", ", arguments.Select(Name))}>" : "");

    private sealed class Printed() : PrintOutputCapture<int>(0, Core.MarkerPrinter.Sanitized)
    {
        public int Length { get; private set; }

        public override PrintOutputCapture<int> Append(string? text)
        {
            Length += text?.Length ?? 0;
            return base.Append(text);
        }

        public override PrintOutputCapture<int> Append(char c)
        {
            Length++;
            return base.Append(c);
        }
    }

    /// <summary>
    /// Finds the nodes that the printer never visits, because it prints their parts on its own or they print nothing. The
    /// position of such a node is that of its parts, or else of the node it is in.
    /// </summary>
    private sealed class Unprinted(List<(J Node, J? Parent, int Start, int End)> printed) : CSharpVisitor<int>
    {
        private readonly Dictionary<Guid, (int Start, int End)> _printed = printed.DistinctBy(n => n.Node.Id).ToDictionary(n => n.Node.Id, n => (n.Start, n.End));
        private readonly Stack<(J Node, List<(int Start, int End)> Parts)> _enclosing = new();

        public List<(J Node, J? Parent, int Start, int End)> Nodes { get; } = [];

        public override J? Visit(Tree? tree, int p)
        {
            if (tree is not J node)
            {
                return base.Visit(tree, p);
            }
            _enclosing.Push((node, []));
            var result = base.Visit(tree, p);
            var parts = _enclosing.Pop().Parts;
            if (!_printed.TryGetValue(node.Id, out var position))
            {
                position = parts.Count > 0
                    ? (parts.Min(part => part.Start), parts.Max(part => part.End))
                    : _enclosing.Select(e => _printed.GetValueOrDefault(e.Node.Id)).FirstOrDefault(e => e.End > 0);
                Nodes.Add((node, _enclosing.TryPeek(out var enclosing) ? enclosing.Node : null, position.Start, position.End));
            }
            else if (_enclosing.TryPeek(out var enclosing))
            {
                enclosing.Parts.Add(position);
            }
            return result;
        }
    }

    /// <summary>Prints a tree and notes where each node starts and ends.</summary>
    private sealed class Positions : CSharpPrinter<int>
    {
        private readonly Stack<J> _enclosing = new();

        public List<(J Node, J? Parent, int Start, int End)> Nodes { get; } = [];

        public override J? Visit(Tree? tree, PrintOutputCapture<int> p)
        {
            if (tree is not J node)
            {
                return base.Visit(tree, p);
            }
            var start = ((Printed)p).Length;
            var parent = _enclosing.TryPeek(out var enclosing) ? enclosing : null;
            _enclosing.Push(node);
            var result = base.Visit(tree, p);
            _enclosing.Pop();
            Nodes.Add((node, parent, start, ((Printed)p).Length));
            return result;
        }
    }
}
