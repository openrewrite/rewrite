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
using System.Collections.Immutable;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Microsoft.CodeAnalysis.Operations;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp;

/// <summary>
/// Maps Roslyn semantic symbols to OpenRewrite JavaType.
/// Uses a cache with shell objects to handle cyclic type references.
/// </summary>
internal class CSharpTypeMapping
{
    private readonly SemanticModel _model;
    private readonly Dictionary<ISymbol, JavaType> _typeCache;

    /// <summary>
    /// The project's compilation when <see cref="_model"/> belongs to a copy of it that parses one branch of a file's
    /// preprocessor directives. That copy's symbols are mapped as the project's own, so the copy's types are not
    /// mapped and cached once more for every such file.
    /// </summary>
    private readonly Compilation? _project;

    /// <summary>The copy's symbols that the project has none of, as its locals, mapped for this file alone.</summary>
    private readonly Dictionary<ISymbol, JavaType> _copyOnly = new(SymbolEqualityComparer.Default);

    /// <summary>Each symbol of the copy and the project's symbol it stands for, or null when it has none.</summary>
    private readonly Dictionary<ISymbol, ISymbol?> _projectSymbols = new(SymbolEqualityComparer.Default);

    /// <param name="model">Semantic model for the document being parsed.</param>
    /// <param name="sharedTypeCache">
    /// Optional symbol→JavaType cache shared across all documents in the same project
    /// (Roslyn Compilation). Symbols are interned per Compilation, so sharing this cache
    /// makes a given type resolve to a single JavaType instance across the whole project,
    /// letting the RPC layer (asRef) serialize it once instead of once per referencing file.
    /// When null, a fresh per-document cache is used (single-file parsing, tests).
    /// </param>
    /// <param name="projectCompilation">
    /// The project's compilation, when <paramref name="model"/> is of a copy of it with one of its trees replaced.
    /// </param>
    public CSharpTypeMapping(SemanticModel model, Dictionary<ISymbol, JavaType>? sharedTypeCache = null,
        Compilation? projectCompilation = null)
    {
        _model = model;
        _typeCache = sharedTypeCache ?? new Dictionary<ISymbol, JavaType>(SymbolEqualityComparer.Default);
        _project = projectCompilation != null && !ReferenceEquals(projectCompilation, model.Compilation)
            ? projectCompilation
            : null;
    }

    /// <summary>
    /// The cache <paramref name="symbol"/> belongs in, once it is replaced by the project's symbol it stands for. A
    /// symbol of the copy that the project has none of is cached for this file only, so the shared cache never
    /// holds the copy, and with it every symbol the copy made, past this file.
    /// </summary>
    private Dictionary<ISymbol, JavaType> CacheFor<T>(ref T symbol) where T : ISymbol
    {
        if (_project == null)
            return _typeCache;
        if (ProjectSymbol(symbol) is T projectSymbol)
        {
            symbol = projectSymbol;
            return _typeCache;
        }
        return _copyOnly;
    }

    private ISymbol? ProjectSymbol(ISymbol symbol)
    {
        if (!_projectSymbols.TryGetValue(symbol, out var projectSymbol))
        {
            try
            {
                projectSymbol = FindProjectSymbol(symbol);
            }
            catch (Exception)
            {
                // a shape the project's compilation cannot construct is mapped for this file alone
                projectSymbol = null;
            }
            _projectSymbols[symbol] = projectSymbol;
        }
        return projectSymbol;
    }

    private bool OfCopy(ISymbol symbol) => ReferenceEquals(symbol.ContainingAssembly, _model.Compilation.Assembly);

    private ISymbol? FindProjectSymbol(ISymbol symbol)
    {
        switch (symbol)
        {
            case IErrorTypeSymbol:
                return null;
            case IArrayTypeSymbol array:
                return ProjectSymbol(array.ElementType) is ITypeSymbol element
                    ? ReferenceEquals(element, array.ElementType)
                        ? array
                        : _project!.CreateArrayTypeSymbol(element, array.Rank, array.ElementNullableAnnotation)
                    : null;
            case IPointerTypeSymbol pointer:
                return ProjectSymbol(pointer.PointedAtType) is ITypeSymbol pointedAt
                    ? ReferenceEquals(pointedAt, pointer.PointedAtType) ? pointer : _project!.CreatePointerTypeSymbol(pointedAt)
                    : null;
            case ITypeParameterSymbol typeParameter:
                return typeParameter.TypeParameterKind switch
                {
                    TypeParameterKind.Type when typeParameter.DeclaringType != null =>
                        (ProjectSymbol(typeParameter.DeclaringType) as INamedTypeSymbol)?.TypeParameters
                        .ElementAtOrDefault(typeParameter.Ordinal),
                    TypeParameterKind.Method when typeParameter.DeclaringMethod != null =>
                        (ProjectSymbol(typeParameter.DeclaringMethod) as IMethodSymbol)?.TypeParameters
                        .ElementAtOrDefault(typeParameter.Ordinal),
                    _ => null
                };
            case INamedTypeSymbol { IsTupleType: true, TupleUnderlyingType: { } underlyingTuple } tuple
                when !ReferenceEquals(underlyingTuple, tuple):
                return ProjectSymbol(underlyingTuple) is INamedTypeSymbol underlying
                    ? ReferenceEquals(underlying, underlyingTuple)
                        ? tuple
                        : _project!.CreateTupleTypeSymbol(underlying, tuple.TupleElements
                            .Select(e => e.IsExplicitlyNamedTupleElement ? e.Name : null).ToImmutableArray())
                    : null;
            case INamedTypeSymbol { IsDefinition: false } constructed:
            {
                // List<T> or Outer<T>.Inner with type arguments: the project's definition, constructed alike
                if (ProjectSymbol(constructed.OriginalDefinition) is not INamedTypeSymbol definition)
                    return null;
                var containing = constructed.ContainingType;
                var projectContaining = containing == null ? null : ProjectSymbol(containing) as INamedTypeSymbol;
                if (containing != null && projectContaining == null)
                    return null;
                var typeArguments = new ITypeSymbol[constructed.TypeArguments.Length];
                var same = ReferenceEquals(definition, constructed.OriginalDefinition) &&
                           ReferenceEquals(projectContaining, containing);
                for (var i = 0; i < typeArguments.Length; i++)
                {
                    if (ProjectSymbol(constructed.TypeArguments[i]) is not ITypeSymbol argument)
                        return null;
                    typeArguments[i] = argument;
                    same &= ReferenceEquals(argument, constructed.TypeArguments[i]);
                }
                if (same)
                    return constructed;
                var member = projectContaining == null || projectContaining.IsDefinition
                    ? definition
                    : projectContaining.GetTypeMembers(definition.Name, definition.Arity)
                        .FirstOrDefault(t => SymbolEqualityComparer.Default.Equals(t.OriginalDefinition, definition));
                if (member == null)
                    return null;
                return typeArguments.Length == 0 || member.IsUnboundGenericType
                    ? member
                    : member.Construct([..typeArguments], constructed.TypeArgumentNullableAnnotations);
            }
            case IMethodSymbol { IsDefinition: false } method:
            {
                // a method of a constructed type, or a generic method given its type arguments
                if (ProjectSymbol(method.OriginalDefinition) is not IMethodSymbol definition)
                    return null;
                IMethodSymbol? member = definition;
                if (!SymbolEqualityComparer.Default.Equals(method.ContainingType, method.OriginalDefinition.ContainingType))
                {
                    if (ProjectSymbol(method.ContainingType) is not INamedTypeSymbol projectContaining)
                        return null;
                    member = projectContaining.GetMembers(definition.Name).OfType<IMethodSymbol>()
                        .FirstOrDefault(m => SymbolEqualityComparer.Default.Equals(m.OriginalDefinition, definition));
                }
                if (member == null || method.TypeArguments.Length == 0 || ReferenceEquals(method.ConstructedFrom, method))
                    return member;
                var typeArguments = new ITypeSymbol[method.TypeArguments.Length];
                for (var i = 0; i < typeArguments.Length; i++)
                {
                    if (ProjectSymbol(method.TypeArguments[i]) is not ITypeSymbol argument)
                        return null;
                    typeArguments[i] = argument;
                }
                var constructedFrom = SymbolEqualityComparer.Default.Equals(member.ConstructedFrom, member)
                    ? member
                    : member.ConstructedFrom;
                return constructedFrom.Construct([..typeArguments], method.TypeArgumentNullableAnnotations);
            }
            case IFieldSymbol or IPropertySymbol or IEventSymbol when !symbol.IsDefinition:
            {
                // a member of a constructed type, by its own name, which is a tuple element's name too
                if (ProjectSymbol(symbol.OriginalDefinition) is not { } definition ||
                    ProjectSymbol(symbol.ContainingType) is not INamedTypeSymbol projectContaining)
                    return null;
                return projectContaining.GetMembers(symbol.Name)
                    .FirstOrDefault(m => SymbolEqualityComparer.Default.Equals(m.OriginalDefinition, definition));
            }
            case IParameterSymbol { ContainingSymbol: IMethodSymbol { MethodKind: MethodKind.ReducedExtension } reduced } parameter:
                // without its receiver parameter, a method can have the signature of another overload
                return reduced.GetConstructedReducedFrom() is { } extension
                    ? ProjectSymbol(extension.Parameters[parameter.Ordinal + 1])
                    : null;
            case IParameterSymbol parameter:
                return ProjectSymbol(parameter.ContainingSymbol) switch
                {
                    IMethodSymbol m => m.Parameters.ElementAtOrDefault(parameter.Ordinal),
                    IPropertySymbol p => p.Parameters.ElementAtOrDefault(parameter.Ordinal),
                    _ => null
                };
            case INamedTypeSymbol or IMethodSymbol or IFieldSymbol or IPropertySymbol or IEventSymbol:
            {
                // a declaration: the project's declaration of the same documentation id
                if (!OfCopy(symbol))
                    return symbol;
                if (symbol is IMethodSymbol { MethodKind: MethodKind.LocalFunction or MethodKind.AnonymousFunction })
                    return null;
                var id = DocumentationCommentId.CreateDeclarationId(symbol);
                if (string.IsNullOrEmpty(id))
                    return null;
                ISymbol? found = null;
                foreach (var candidate in DocumentationCommentId.GetSymbolsForDeclarationId(id, _project!))
                {
                    if (candidate.Kind != symbol.Kind ||
                        !ReferenceEquals(candidate.ContainingAssembly, _project!.Assembly))
                        continue;
                    if (found != null)
                        return null; // two declarations of one id cannot be told apart by it
                    found = candidate;
                }
                return found;
            }
            default:
                // a local, a lambda's parameter or a dynamic or function pointer type: the project has none of the
                // copy's, and anything else is the project's own
                return OfCopy(symbol) || symbol.ContainingAssembly == null && symbol is not ITypeSymbol ? null : symbol;
        }
    }

    /// <summary>
    /// Gets the type for a syntax node, or null if unavailable.
    /// </summary>
    public JavaType? Type(SyntaxNode node)
    {
        var typeInfo = _model.GetTypeInfo(node);
        if (typeInfo.Type != null)
        {
            return MapType(typeInfo.Type);
        }

        // For type references (e.g., in `new X()` or type constraints),
        // GetTypeInfo may return null. Fall back to GetSymbolInfo.
        var symbolInfo = _model.GetSymbolInfo(node);
        if (symbolInfo.Symbol is INamedTypeSymbol namedType)
        {
            return MapType(namedType);
        }

        return null;
    }

    /// <summary>
    /// Gets the type of an expression that takes it from what it is converted to where it has none of its own, such as
    /// <c>[1, 2]</c> or <c>found ? 1 : null</c>.
    /// </summary>
    public JavaType? TargetType(ExpressionSyntax node) => Type(node) ?? MapType(_model.GetTypeInfo(node).ConvertedType);

    /// <summary>Gets the type that <paramref name="pointer"/> points to, as <c>*p</c> and <c>p->X</c> read it.</summary>
    public JavaType? PointedAtType(ExpressionSyntax pointer) =>
        _model.GetTypeInfo(pointer).Type is IPointerTypeSymbol type ? MapType(type.PointedAtType) : null;

    /// <summary>
    /// Gets the fully-qualified type for a type declaration (class, struct, interface, etc.).
    /// </summary>
    public JavaType.FullyQualified? ClassType(SyntaxNode node)
    {
        var symbol = _model.GetDeclaredSymbol(node);
        if (symbol is INamedTypeSymbol namedType)
        {
            return MapType(namedType) as JavaType.FullyQualified;
        }
        return null;
    }

    /// <summary>
    /// Gets the type of the values a pattern, or a designation within a <c>var</c> pattern, matches, such as
    /// <c>Point</c> for <c>Point(1, 2)</c>.
    /// </summary>
    public JavaType? PatternType(SyntaxNode node) =>
        MapType(_model.GetTypeInfo(node).ConvertedType ?? (_model.GetOperation(node) as IPatternOperation)?.NarrowedType);

    /// <summary>Gets the type variable a type parameter declares.</summary>
    public JavaType? TypeParameterType(TypeParameterSyntax node) => MapType(_model.GetDeclaredSymbol(node));

    /// <summary>
    /// Gets the raw (unparameterized) type for a generic name, e.g., List for List&lt;int&gt;.
    /// Returns the type itself if it's not a generic instantiation.
    /// </summary>
    public JavaType? RawType(SyntaxNode node)
    {
        var typeInfo = _model.GetTypeInfo(node);
        var typeSymbol = typeInfo.Type ?? (_model.GetSymbolInfo(node).Symbol as INamedTypeSymbol);
        if (typeSymbol is INamedTypeSymbol named && named.IsGenericType && !named.IsDefinition)
        {
            return MapType(named.OriginalDefinition);
        }
        return typeSymbol != null ? MapType(typeSymbol) : null;
    }

    /// <summary>
    /// Gets the method type for a method, constructor, destructor or operator declaration, or for an invocation.
    /// A primary constructor is identified by its parameter list and exact declaring syntax.
    /// </summary>
    public JavaType.Method? MethodType(SyntaxNode node)
    {
        ISymbol? symbol = node switch
        {
            BaseMethodDeclarationSyntax => _model.GetDeclaredSymbol(node),
            LocalFunctionStatementSyntax => _model.GetDeclaredSymbol(node),
            ParameterListSyntax { Parent: TypeDeclarationSyntax declaration } =>
                (_model.GetDeclaredSymbol(declaration) as INamedTypeSymbol)?.InstanceConstructors
                    .SingleOrDefault(c => c.DeclaringSyntaxReferences.Any(r =>
                        r.SyntaxTree == declaration.SyntaxTree && r.Span == declaration.Span)),
            InvocationExpressionSyntax => _model.GetSymbolInfo(node).Symbol,
            BaseObjectCreationExpressionSyntax => _model.GetSymbolInfo(node).Symbol ?? DelegateConstructor(node),
            _ => _model.GetSymbolInfo(node).Symbol
        };

        if (symbol is IMethodSymbol methodSymbol)
        {
            return MapMethod(methodSymbol);
        }
        return null;
    }

    /// <summary>The constructor that <c>new Action(M)</c> calls, which the compiler doesn't report as its symbol.</summary>
    private ISymbol? DelegateConstructor(SyntaxNode node) =>
        _model.GetTypeInfo(node).Type is INamedTypeSymbol { TypeKind: TypeKind.Delegate, InstanceConstructors: [var constructor] } ? constructor : null;

    /// <summary>
    /// The user-defined operator that <paramref name="node"/> calls, such as <c>op_Addition</c> for a binary,
    /// unary or compound assignment, or <c>op_Explicit</c> for a cast. Null for a built-in operator.
    /// </summary>
    public JavaType.Method? OperatorMethod(SyntaxNode node) =>
        _model.GetSymbolInfo(node).Symbol is IMethodSymbol
        {
            MethodKind: MethodKind.UserDefinedOperator or MethodKind.Conversion
        } method
            ? MapMethod(method)
            : null;

    /// <summary>
    /// The user-defined conversion that turns <paramref name="expression"/> into the type its context needs,
    /// such as <c>op_Implicit</c> in <c>Point p = (1, 2);</c>. Null when no user-defined conversion applies.
    /// </summary>
    public JavaType.Method? ConversionMethod(ExpressionSyntax expression)
    {
        var conversion = _model.GetConversion(expression);
        return conversion.IsUserDefined && conversion.MethodSymbol is { } method ? MapMethod(method) : null;
    }

    /// <summary>
    /// The accessors an indexer access calls: the getter where <paramref name="access"/> is read, the setter
    /// where it is assigned, and both where it is updated in place, as in <c>a[i] += 1</c> or <c>a[i]++</c>.
    /// Empty when <paramref name="access"/> indexes an array or a pointer rather than an indexer.
    /// </summary>
    public IReadOnlyList<JavaType.Method> IndexerAccessors(ExpressionSyntax access)
    {
        if (_model.GetSymbolInfo(access).Symbol is not IPropertySymbol { IsIndexer: true } indexer)
            return [];

        var (reads, writes) = AccessKind(access);
        var accessors = new List<JavaType.Method>(2);
        if (reads && indexer.GetMethod is { } getter)
            accessors.Add(MapMethod(getter));
        if (writes && indexer.SetMethod is { } setter)
            accessors.Add(MapMethod(setter));
        // An indexer that returns by reference has only a getter, which an assignment calls too.
        if (accessors.Count == 0 && (indexer.GetMethod ?? indexer.SetMethod) is { } only)
            accessors.Add(MapMethod(only));
        return accessors;
    }

    /// <summary>
    /// The methods a query clause calls: <c>Where</c> for a <c>where</c> clause, <c>OrderBy</c> or
    /// <c>ThenBy</c> for an ordering, <c>Select</c> or <c>GroupBy</c> for the clause that ends a query,
    /// <c>SelectMany</c> for a <c>from</c> after the first, and <c>Cast</c> for a <c>from</c> or <c>join</c>
    /// that names its range variable's type.
    /// </summary>
    public IReadOnlyList<JavaType.Method> QueryMethods(SyntaxNode clause)
    {
        var methods = new List<JavaType.Method>(2);
        switch (clause)
        {
            case QueryClauseSyntax queryClause:
                var info = _model.GetQueryClauseInfo(queryClause);
                if (info.CastInfo.Symbol is IMethodSymbol cast)
                    methods.Add(MapMethod(cast));
                if (info.OperationInfo.Symbol is IMethodSymbol operation)
                    methods.Add(MapMethod(operation));
                break;
            case SelectOrGroupClauseSyntax selectOrGroup:
                if (_model.GetSymbolInfo(selectOrGroup).Symbol is IMethodSymbol selector)
                    methods.Add(MapMethod(selector));
                break;
            case OrderingSyntax ordering:
                if (_model.GetSymbolInfo(ordering).Symbol is IMethodSymbol orderBy)
                    methods.Add(MapMethod(orderBy));
                break;
        }
        return methods;
    }

    /// <summary>The <c>GetAwaiter</c> that an <c>await</c> calls.</summary>
    public JavaType.Method? AwaiterMethod(AwaitExpressionSyntax await) =>
        _model.GetAwaitExpressionInfo(await).GetAwaiterMethod is { } method ? MapMethod(method) : null;

    /// <summary>
    /// The <c>GetEnumerator</c> or <c>GetAsyncEnumerator</c> that a loop calls, and each <c>Deconstruct</c> that takes
    /// its elements apart.
    /// </summary>
    public IReadOnlyList<JavaType.Method> LoopMethods(CommonForEachStatementSyntax loop)
    {
        var methods = new List<JavaType.Method>(1);
        if (_model.GetForEachStatementInfo(loop).GetEnumeratorMethod is { } method)
            methods.Add(MapMethod(method));
        if (loop is ForEachVariableStatementSyntax variables)
            AddDeconstructMethods(_model.GetDeconstructionInfo(variables), methods);
        return methods;
    }

    /// <summary>Each <c>Deconstruct</c> that an assignment calls, none when it only takes tuples apart.</summary>
    public IReadOnlyList<JavaType.Method> DeconstructMethods(AssignmentExpressionSyntax assignment)
    {
        if (assignment.Left is not (TupleExpressionSyntax or DeclarationExpressionSyntax))
            return [];
        var methods = new List<JavaType.Method>();
        AddDeconstructMethods(_model.GetDeconstructionInfo(assignment), methods);
        return methods;
    }

    /// <summary>The <c>Deconstruct</c> that a positional pattern calls.</summary>
    public JavaType.Method? DeconstructMethod(RecursivePatternSyntax pattern) =>
        _model.GetOperation(pattern) is IRecursivePatternOperation { DeconstructSymbol: IMethodSymbol method } ? MapMethod(method) : null;

    private void AddDeconstructMethods(DeconstructionInfo deconstruction, List<JavaType.Method> methods)
    {
        if (deconstruction.Method is { } method)
            methods.Add(MapMethod(method));
        foreach (var nested in deconstruction.Nested)
            AddDeconstructMethods(nested, methods);
    }

    /// <summary>The overloads of <c>Add</c> that a collection initializer calls, each once.</summary>
    public IReadOnlyList<JavaType.Method> AddMethods(InitializerExpressionSyntax initializer) =>
        initializer.IsKind(SyntaxKind.CollectionInitializerExpression)
            ? initializer.Expressions.Select(element => _model.GetCollectionInitializerSymbolInfo(element).Symbol)
                .OfType<IMethodSymbol>().Distinct<IMethodSymbol>(SymbolEqualityComparer.Default).Select(MapMethod).ToList()
            : [];

    private static (bool Reads, bool Writes) AccessKind(ExpressionSyntax access)
    {
        SyntaxNode node = access;
        while (node.Parent is ParenthesizedExpressionSyntax)
            node = node.Parent;

        // A deconstruction such as (a[0], a[1]) = pair assigns each element of the tuple it assigns.
        var target = node;
        while (target.Parent is ArgumentSyntax { Parent: TupleExpressionSyntax tuple })
            target = tuple;

        return target.Parent switch
        {
            AssignmentExpressionSyntax assignment when assignment.Left == target =>
                assignment.IsKind(SyntaxKind.SimpleAssignmentExpression) ? (false, true) : (true, true),
            PrefixUnaryExpressionSyntax unary when node == target &&
                unary.Kind() is SyntaxKind.PreIncrementExpression or SyntaxKind.PreDecrementExpression => (true, true),
            PostfixUnaryExpressionSyntax unary when node == target &&
                unary.Kind() is SyntaxKind.PostIncrementExpression or SyntaxKind.PostDecrementExpression => (true, true),
            _ => (true, false)
        };
    }

    /// <summary>
    /// Gets the variable type for a variable declarator.
    /// </summary>
    public JavaType.Variable? VariableType(SyntaxNode node)
    {
        var symbol = _model.GetDeclaredSymbol(node);
        return VariableFromSymbol(symbol);
    }

    /// <summary>
    /// Gets the variable type for an identifier reference (not a declaration).
    /// Returns null if the identifier doesn't reference a field, local, parameter, or property.
    /// </summary>
    public JavaType.Variable? FieldType(SyntaxNode node)
    {
        var symbol = _model.GetSymbolInfo(node).Symbol;
        return VariableFromSymbol(symbol);
    }

    /// <summary>
    /// Resolves both the type and fieldType for an identifier reference in a single
    /// GetSymbolInfo call, avoiding redundant Roslyn API queries.
    /// </summary>
    public (JavaType? type, JavaType.Variable? fieldType) TypeAndFieldType(SyntaxNode node)
    {
        var typeInfo = _model.GetTypeInfo(node);
        var type = typeInfo.Type != null ? MapType(typeInfo.Type) : null;

        var symbolInfo = _model.GetSymbolInfo(node);

        // If Type() didn't resolve via GetTypeInfo, fall back to symbol
        if (type == null && symbolInfo.Symbol is INamedTypeSymbol namedType)
        {
            type = MapType(namedType);
        }

        // A method group, such as Twice in Func<int, int> f = Twice, has no type of its own. It names a
        // method, as the name of a call does, so it takes the method's type as a call's name does.
        type ??= MethodGroup(node);

        var fieldType = VariableFromSymbol(symbolInfo.Symbol);
        return (type, fieldType);
    }

    /// <summary>
    /// Gets the delegate or <c>Expression&lt;TDelegate&gt;</c> type a lambda or anonymous method converts to,
    /// falling back to its natural type, as for a target such as <c>Delegate</c> or <c>LambdaExpression</c>. Null when
    /// the target cannot be established, such as an argument of a call that did not bind to a single overload.
    /// </summary>
    public JavaType? LambdaType(AnonymousFunctionExpressionSyntax node)
    {
        var target = LambdaTargetType(node);
        return target != null ? MapType(target) : null;
    }

    private ITypeSymbol? LambdaTargetType(AnonymousFunctionExpressionSyntax node)
    {
        var typeInfo = _model.GetTypeInfo(node);
        var natural = IsFunctionType(typeInfo.Type) ? typeInfo.Type : null;

        ExpressionSyntax outer = node;
        while (outer.Parent is ParenthesizedExpressionSyntax parenthesized)
        {
            outer = parenthesized;
        }

        if (outer.Parent is CastExpressionSyntax cast)
        {
            var castType = _model.GetTypeInfo(cast.Type).Type;
            return IsFunctionType(castType) ? castType : natural;
        }

        if (!IsFunctionType(typeInfo.ConvertedType))
        {
            return natural;
        }

        return IsTargetEstablished(outer, typeInfo.ConvertedType!) ? typeInfo.ConvertedType : null;
    }

    private bool IsTargetEstablished(ExpressionSyntax expression, ITypeSymbol target)
    {
        SymbolInfo symbolInfo;
        int position;
        string? name = null;
        switch (expression.Parent)
        {
            case ArgumentSyntax { Parent: BaseArgumentListSyntax { Parent: { } invoker } list } argument:
                symbolInfo = _model.GetSymbolInfo(invoker);
                position = list.Arguments.IndexOf(argument);
                name = argument.NameColon?.Name.Identifier.ValueText;
                break;
            case InitializerExpressionSyntax initializer
                when initializer.IsKind(SyntaxKind.CollectionInitializerExpression):
                symbolInfo = _model.GetCollectionInitializerSymbolInfo(expression);
                position = 0;
                break;
            case InitializerExpressionSyntax initializer
                when initializer.IsKind(SyntaxKind.ComplexElementInitializerExpression):
                symbolInfo = _model.GetCollectionInitializerSymbolInfo(initializer);
                position = initializer.Expressions.IndexOf(expression);
                break;
            default:
                return true;
        }

        if (symbolInfo.Symbol != null)
        {
            return true;
        }

        return symbolInfo.CandidateSymbols is [IMethodSymbol candidate] &&
               SymbolEqualityComparer.Default.Equals(ParameterType(candidate, position, name), target);
    }

    private static ITypeSymbol? ParameterType(IMethodSymbol method, int position, string? name)
    {
        var parameters = method.Parameters;
        var parameter = name != null
            ? parameters.FirstOrDefault(p => p.Name == name)
            : position < parameters.Length ? parameters[position]
            : parameters.Length > 0 && parameters[^1].IsParams ? parameters[^1]
            : null;
        return parameter is { IsParams: true, Type: IArrayTypeSymbol array } ? array.ElementType : parameter?.Type;
    }

    private static bool IsFunctionType(ITypeSymbol? type) =>
        type is INamedTypeSymbol named &&
        (named.TypeKind == TypeKind.Delegate ||
         named is { IsGenericType: true, Name: "Expression", Arity: 1 } &&
         named.ContainingNamespace.ToDisplayString() == "System.Linq.Expressions");

    /// <summary>The method type of <paramref name="method"/>, as a declaration or a call of it has.</summary>
    public JavaType.Method Method(IMethodSymbol method) => MapMethod(method);

    /// <summary>
    /// The variable type of a field, property, event, local or parameter, as a reference to it has. Null for
    /// any other symbol.
    /// </summary>
    public JavaType.Variable? Variable(ISymbol? symbol) => VariableFromSymbol(symbol);

    /// <summary>
    /// The method a method group such as <c>s.Doubled</c> in <c>Func&lt;int, int&gt; f = s.Doubled</c> names,
    /// or null when <paramref name="node"/> is not a method group.
    /// </summary>
    public JavaType.Method? MethodGroup(SyntaxNode node) =>
        _model.GetTypeInfo(node).Type == null && (MethodOf(_model.GetSymbolInfo(node)) ?? OnlyMethod(node)) is { } method
            ? MapMethod(method)
            : null;

    /// <summary>
    /// The type of the value a method group stands for, which is the delegate its conversion creates: the
    /// <c>Action&lt;string&gt;</c> of <c>Action&lt;string&gt; a = Console.WriteLine</c>, or <c>Func&lt;int, int&gt;</c> for a
    /// method passed as a <c>Delegate</c>. A group that nothing converts, as in <c>nameof(C.M)</c>, stands for its method.
    /// </summary>
    public JavaType? MethodGroupType(SyntaxNode node) =>
        _model.GetOperation(node) is IMethodReferenceOperation { Parent: IDelegateCreationOperation { Type: { } created } }
            ? MapType(created)
            : MethodGroup(node);

    /// <summary>
    /// The method of a group that converts to <c>Delegate</c> or <c>object</c>, which name no signature to choose an
    /// overload by. The compiler accepts that only for a single method, and doesn't report it as the group's symbol.
    /// </summary>
    private IMethodSymbol? OnlyMethod(SyntaxNode node) =>
        _model.GetMemberGroup(node) is [IMethodSymbol method] ? method : null;

    /// <summary>
    /// The method a name binds to. A method group nothing converts, as the name in <c>nameof(Execute)</c>, binds to no
    /// one method: the compiler lists its overloads as candidates, and the first of them stands for the group.
    /// </summary>
    private static IMethodSymbol? MethodOf(SymbolInfo info) =>
        info.Symbol as IMethodSymbol ??
        (info.CandidateReason == CandidateReason.MemberGroup ? info.CandidateSymbols.OfType<IMethodSymbol>().FirstOrDefault() : null);

    private JavaType.Variable? VariableFromSymbol(ISymbol? symbol)
    {
        return symbol switch
        {
            IFieldSymbol f => MapVariable(f, f.Name, DeclaringType(f.ContainingType), MapType(f.Type)),
            ILocalSymbol l => MapVariable(l, l.Name, null, MapType(l.Type)),
            IRangeVariableSymbol v => MapRangeVariable(v),
            IParameterSymbol p => MapVariable(p, p.Name, Declarer(p), MapType(p.Type)),
            IPropertySymbol prop => MapVariable(prop, MemberName(prop), DeclaringType(prop.ContainingType), MapType(prop.Type)),
            IEventSymbol evt => MapVariable(evt, MemberName(evt), DeclaringType(evt.ContainingType), MapType(evt.Type)),
            _ => null
        };
    }

    /// <summary>
    /// The method, lambda or accessor that declares a parameter. An indexer's parameter belongs to its accessor, as its
    /// uses in the accessor's body do.
    /// </summary>
    private JavaType? Declarer(IParameterSymbol parameter) => parameter.ContainingSymbol switch
    {
        IMethodSymbol method => MapMethod(method),
        IPropertySymbol indexer when (indexer.GetMethod ?? indexer.SetMethod) is { } accessor => MapMethod(accessor),
        _ => null
    };

    /// <summary>
    /// The variable of a query, such as <c>w</c> in <c>from w in words</c>, whose symbol has no type. The query
    /// translates to method calls. There a <c>let</c> variable holds its expression, and every other one is a lambda
    /// parameter declared where the variable is.
    /// </summary>
    private JavaType.Variable MapRangeVariable(IRangeVariableSymbol symbol)
    {
        if (_rangeVariables.TryGetValue(symbol, out var cached))
            return cached;
        var declaration = symbol.DeclaringSyntaxReferences[0].GetSyntax();
        var type = declaration is LetClauseSyntax let
            ? _model.GetTypeInfo(let.Expression).Type
            : _model.GetOperation(declaration.FirstAncestorOrSelf<QueryExpressionSyntax>()!)?.Descendants()
                .OfType<IAnonymousFunctionOperation>()
                .SelectMany(lambda => lambda.Symbol.Parameters)
                .FirstOrDefault(parameter => parameter.Locations.SequenceEqual(symbol.Locations))?.Type;
        return _rangeVariables[symbol] = MapVariable(symbol, symbol.Name, null, MapType(type));
    }

    private readonly Dictionary<IRangeVariableSymbol, JavaType.Variable> _rangeVariables = new(SymbolEqualityComparer.Default);

    /// <summary>
    /// Maps a Roslyn ITypeSymbol to a JavaType.
    /// </summary>
    public JavaType? MapType(ITypeSymbol? symbol)
    {
        if (symbol == null) return null;
        if (symbol is IErrorTypeSymbol) return JavaType.Unknown.Instance;
        // A dynamic value is an object whose members are bound when the code runs, and metadata says it is one.
        if (symbol is IDynamicTypeSymbol) return MapType(_model.Compilation.GetSpecialType(SpecialType.System_Object));

        // A built-in type such as int is a primitive. The cache holds its System type, such as System.Int32,
        // as the type that declares its members (see DeclaringType).
        if (symbol is INamedTypeSymbol named && MapPrimitive(named) is { } primitive)
            return primitive;

        // Check cache first
        var cache = CacheFor(ref symbol);
        if (cache.TryGetValue(symbol, out var cached))
            return cached;

        return symbol switch
        {
            IArrayTypeSymbol arrayType => MapArrayType(arrayType, cache),
            ITypeParameterSymbol typeParam => MapTypeParameter(typeParam, cache),
            INamedTypeSymbol namedType => MapNamedType(namedType, cache),
            _ => JavaType.Unknown.Instance
        };
    }

    private JavaType MapNamedType(INamedTypeSymbol symbol, Dictionary<ISymbol, JavaType> cache)
    {
        // Check for primitive types
        var primitive = MapPrimitive(symbol);
        if (primitive != null) return primitive;

        // Check cache
        if (cache.TryGetValue(symbol, out var cached))
            return cached;

        // Dictionary<,> in typeof names the definition, and has error symbols for its type arguments
        if (symbol.IsUnboundGenericType)
            return MapType(symbol.OriginalDefinition)!;

        // Handle generic instantiations as Parameterized
        if (symbol.IsGenericType && !symbol.IsDefinition)
        {
            var parameterized = new JavaType.Parameterized();
            cache[symbol] = parameterized;

            var definition = symbol.OriginalDefinition;
            var rawType = MapNamedType(definition, CacheFor(ref definition));

            // Guard: if rawType resolved back to the same Parameterized (cache collision
            // between symbol and OriginalDefinition) or is not a FullyQualified, fall back
            if (ReferenceEquals(rawType, parameterized) || rawType is not JavaType.FullyQualified fq)
            {
                cache.Remove(symbol);
                // Fall through to create as a plain Class below
            }
            else
            {
                var typeArgs = symbol.TypeArguments.Select(MapType).ToList()!;
                parameterized.UnsafeSet(fq, typeArgs!);
                return parameterized;
            }
        }

        return MapClass(symbol, cache);
    }

    /// <summary>
    /// The type that declares a member. A built-in type such as <c>int</c> maps to a primitive, which declares
    /// nothing, so its members are declared by its System type, such as <c>System.Int32</c>.
    /// </summary>
    private JavaType.FullyQualified? DeclaringType(INamedTypeSymbol? symbol)
    {
        if (symbol == null) return null;
        // An extension block declares its members on behalf of the static class that encloses it.
        if (symbol.IsExtension) return DeclaringType(symbol.ContainingType);
        if (MapPrimitive(symbol) == null) return MapType(symbol) as JavaType.FullyQualified;
        var cache = CacheFor(ref symbol);
        return cache.TryGetValue(symbol, out var cached)
            ? cached as JavaType.FullyQualified
            : MapClass(symbol, cache);
    }

    private JavaType.Class MapClass(INamedTypeSymbol symbol, Dictionary<ISymbol, JavaType> cache)
    {
        // Shell cache pattern: create empty shell, cache it, then populate
        var cls = new JavaType.Class();
        cache[symbol] = cls;

        var flags = MapFlags(symbol);
        var kind = MapClassKind(symbol);
        var fqn = GetFullyQualifiedName(symbol);
        var typeParameters = symbol.TypeParameters.Length > 0
            ? symbol.TypeParameters.Select(tp => MapType(tp)!).ToList()
            : null;
        var supertype = symbol.BaseType != null
            ? MapType(symbol.BaseType) as JavaType.FullyQualified
            : null;
        var owningClass = symbol.ContainingType != null
            ? MapType(symbol.ContainingType) as JavaType.FullyQualified
            : null;
        var interfaces = symbol.Interfaces.Length > 0
            ? symbol.Interfaces.Select(i => (JavaType.FullyQualified)MapType(i)!).ToList()
            : null;

        cls.UnsafeSet(flags, kind, fqn, typeParameters, supertype, owningClass,
            null, interfaces, null, null);

        _memberQueue.Enqueue((symbol, cls));
        DrainMemberQueue();

        return cls;
    }

    /// <summary>
    /// Types whose <see cref="JavaType.Class.Members"/>/<see cref="JavaType.Class.Methods"/>
    /// still need filling in. Populating a type's members maps the member signature types, which
    /// in turn queues those types; draining iteratively keeps the recursion depth bounded by the
    /// supertype/interface/type-argument graph rather than by the member graph.
    /// </summary>
    private readonly Queue<(INamedTypeSymbol Symbol, JavaType.Class Class)> _memberQueue = new();

    private bool _draining;

    private void DrainMemberQueue()
    {
        if (_draining) return;
        _draining = true;
        try
        {
            while (_memberQueue.Count > 0)
            {
                var (symbol, cls) = _memberQueue.Dequeue();
                PopulateMembers(symbol, cls);
            }
        }
        finally
        {
            _draining = false;
        }
    }

    /// <summary>
    /// Maps the members a type <em>declares</em> (inherited members stay reachable through
    /// <see cref="JavaType.Class.Supertype"/>/<see cref="JavaType.Class.Interfaces"/>, matching
    /// the Java type mapping). Compiler-generated members (auto-property backing fields, property
    /// and event accessors, static initializers, and anything with a mangled name) are skipped.
    /// </summary>
    private void PopulateMembers(INamedTypeSymbol symbol, JavaType.Class cls)
    {
        cls.Annotations = ListAnnotations(symbol);

        List<JavaType.Variable>? members = null;
        List<JavaType.Method>? methods = null;

        foreach (var member in symbol.GetMembers())
        {
            if (IsCompilerGenerated(member)) continue;

            switch (member)
            {
                case IFieldSymbol field:
                    (members ??= []).Add(MapVariable(field, field.Name, cls, MapType(field.Type)));
                    break;
                case IPropertySymbol property:
                    (members ??= []).Add(MapVariable(property, MemberName(property), cls, MapType(property.Type)));
                    break;
                case IEventSymbol evt:
                    (members ??= []).Add(MapVariable(evt, MemberName(evt), cls, MapType(evt.Type)));
                    break;
                case IMethodSymbol method:
                    (methods ??= []).Add(MapMethod(method));
                    break;
            }
        }

        cls.Members = members;
        cls.Methods = methods;
    }

    private static bool IsCompilerGenerated(ISymbol member)
    {
        if (member.Name.Length == 0 || member.Name[0] == '<') return true;

        return member switch
        {
            IFieldSymbol field => field.AssociatedSymbol != null,
            IMethodSymbol method => method.AssociatedSymbol != null ||
                                    method.MethodKind == MethodKind.StaticConstructor,
            INamedTypeSymbol => true,
            _ => false
        };
    }

    private JavaType MapArrayType(IArrayTypeSymbol symbol, Dictionary<ISymbol, JavaType> cache)
    {
        var array = new JavaType.Array();
        cache[symbol] = array;
        array.UnsafeSet(MapType(symbol.ElementType), null);
        return array;
    }

    private JavaType MapTypeParameter(ITypeParameterSymbol symbol, Dictionary<ISymbol, JavaType> cache)
    {
        var generic = new JavaType.GenericTypeVariable();
        cache[symbol] = generic;

        var variance = symbol.Variance switch
        {
            VarianceKind.Out => JavaType.GenericTypeVariable.VarianceKind.Covariant,
            VarianceKind.In => JavaType.GenericTypeVariable.VarianceKind.Contravariant,
            _ => JavaType.GenericTypeVariable.VarianceKind.Invariant
        };

        var bounds = symbol.ConstraintTypes.Length > 0
            ? symbol.ConstraintTypes.Select(MapType).ToList()!
            : null;

        generic.UnsafeSet(symbol.Name, variance, bounds!);
        return generic;
    }

    private JavaType.Method MapMethod(IMethodSymbol symbol)
    {
        // A call in receiver form, x.M(), binds to the extension method with its receiver parameter
        // removed. Ext.M(x) and the declaration both take the receiver, so x.M() takes it too.
        if (symbol.MethodKind == MethodKind.ReducedExtension)
            symbol = symbol.GetConstructedReducedFrom() ?? symbol;
        // A member of a C# 14 extension block is implemented by a static method of the enclosing class, which
        // takes the receiver as its first parameter. Its declaration and its calls name that method, as a
        // classic extension method's do.
        if (symbol.ContainingType is { IsExtension: true } && ExtensionImplementation(symbol) is { } implementation)
            symbol = implementation;

        var cache = CacheFor(ref symbol);
        if (cache.TryGetValue(symbol, out var cached) && cached is JavaType.Method m)
            return m;

        var method = new JavaType.Method();
        cache[symbol] = method;

        var declaringType = DeclaringType(symbol.ContainingType);
        // In Roslyn, constructor ReturnType is void, but the Java model expects
        // the declaring type as the return type for constructors
        var returnType = symbol.MethodKind == MethodKind.Constructor && symbol.ContainingType != null
            ? MapType(symbol.ContainingType)
            : MapType(symbol.ReturnType);
        var parameterNames = symbol.Parameters.Length > 0
            ? symbol.Parameters.Select(p => p.Name).ToList()
            : null;
        var parameterTypes = symbol.Parameters.Length > 0
            ? symbol.Parameters.Select(p => MapType(p.Type)!).ToList()
            : null;

        method.UnsafeSet(
            MemberName(symbol),
            MapFlags(symbol),
            declaringType,
            returnType,
            parameterNames,
            parameterTypes,
            null, // thrownExceptions (C# doesn't have checked exceptions)
            null, // annotations
            null, // defaultValue
            symbol.TypeParameters.Length > 0
                ? symbol.TypeParameters.Select(tp => tp.Name).ToList()
                : null
        );

        method.Annotations = ListAnnotations(symbol);

        return method;
    }

    /// <summary>
    /// The static method that implements a member of an extension block. A call binds to the member constructed
    /// with its receiver's type arguments and its own, and the implementation takes the extension block's type
    /// parameters first, then the member's.
    /// </summary>
    private static IMethodSymbol? ExtensionImplementation(IMethodSymbol member)
    {
        var definition = member.OriginalDefinition;
        if (definition.AssociatedExtensionImplementation is not { } implementation)
            return null;
        if (SymbolEqualityComparer.Default.Equals(member, definition))
            return implementation;
        var typeArguments = member.ContainingType.TypeArguments.AddRange(member.TypeArguments);
        var generic = implementation.ConstructedFrom;
        return generic.Arity == typeArguments.Length && typeArguments.Length > 0
            ? generic.Construct(typeArguments.ToArray())
            : implementation;
    }

    private JavaType.Variable MapVariable(ISymbol symbol, string name, JavaType? owner, JavaType? type)
    {
        var cache = CacheFor(ref symbol);
        if (cache.TryGetValue(symbol, out var cached) && cached is JavaType.Variable v)
            return v;

        var variable = new JavaType.Variable(name, owner, type, null)
        {
            FlagsBitMap = MapFlags(symbol)
        };
        cache[symbol] = variable;
        variable.Annotations = ListAnnotations(symbol);
        return variable;
    }

    /// <summary>
    /// Maps the attributes applied to a symbol onto <c>Annotations</c>. The type and member
    /// mappings passed in are this mapper's, so an attribute's type resolves to the same instance
    /// every other reference to it does.
    /// </summary>
    private IList<JavaType.FullyQualified>? ListAnnotations(ISymbol symbol) =>
        AttributeMapping.ListAnnotations(symbol, MapType, MapVariable, MapMethod);

    internal static JavaType.Primitive? MapPrimitive(INamedTypeSymbol symbol)
    {
        // System.String is intentionally omitted: it is a reference type with interfaces
        // (IEnumerable<char>, IComparable<string>, etc.) that TypeUtils.IsAssignableTo needs
        // to walk. Mapping it as JavaType.Class preserves the full type hierarchy.
        // J.Literal and J.Primitive (the syntax node for the `string` keyword) still use
        // JavaType.Primitive(String) directly — they don't go through this method.
        return symbol.SpecialType switch
        {
            SpecialType.System_Boolean => JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean),
            SpecialType.System_Byte => JavaType.Primitive.Of(JavaType.PrimitiveKind.Byte),
            SpecialType.System_Char => JavaType.Primitive.Of(JavaType.PrimitiveKind.Char),
            SpecialType.System_Double => JavaType.Primitive.Of(JavaType.PrimitiveKind.Double),
            SpecialType.System_Single => JavaType.Primitive.Of(JavaType.PrimitiveKind.Float),
            SpecialType.System_Int32 => JavaType.Primitive.Of(JavaType.PrimitiveKind.Int),
            SpecialType.System_Int64 => JavaType.Primitive.Of(JavaType.PrimitiveKind.Long),
            SpecialType.System_Int16 => JavaType.Primitive.Of(JavaType.PrimitiveKind.Short),
            SpecialType.System_Void => JavaType.Primitive.Of(JavaType.PrimitiveKind.Void),
            _ => null
        };
    }

    /// <summary>Marks an extension method, with a bit that Java's Flag enum doesn't use.</summary>
    internal const long ExtensionMethodFlag = 1L << 20;

    internal static long MapFlags(ISymbol symbol)
    {
        long flags = 0;
        // Map accessibility
        flags |= (long)(symbol.DeclaredAccessibility switch
        {
            Accessibility.Public => 1,       // Flag.Public
            Accessibility.Private => 2,      // Flag.Private
            Accessibility.Protected => 4,    // Flag.Protected
            _ => 0
        });
        if (symbol.IsStatic) flags |= 8;     // Flag.Static
        if (symbol.IsAbstract) flags |= 1024; // Flag.Abstract
        if (symbol.IsSealed) flags |= 16;     // Flag.Final (sealed ~ final)
        if (symbol is IMethodSymbol { IsExtensionMethod: true }) flags |= ExtensionMethodFlag;
        return flags;
    }

    internal static JavaType.FullyQualified.FullyQualifiedKind MapClassKind(INamedTypeSymbol symbol)
    {
        return symbol.TypeKind switch
        {
            TypeKind.Enum => JavaType.FullyQualified.FullyQualifiedKind.Enum,
            TypeKind.Interface => JavaType.FullyQualified.FullyQualifiedKind.Interface,
            TypeKind.Struct => JavaType.FullyQualified.FullyQualifiedKind.Value,
            _ when symbol.IsRecord => JavaType.FullyQualified.FullyQualifiedKind.Record,
            _ => JavaType.FullyQualified.FullyQualifiedKind.Class
        };
    }

    /// <summary>
    /// A member's name, as <c>GetEnumerator</c>. An explicit implementation's is its interface's, as types are named,
    /// then the member's: <c>System.Collections.Generic.IEnumerable`1.GetEnumerator</c>, where the compiler writes the
    /// interface with its type arguments, as <c>System.Collections.Generic.IEnumerable&lt;T&gt;.GetEnumerator</c>.
    /// </summary>
    private static string MemberName(ISymbol member)
    {
        ISymbol? implemented = member switch
        {
            IMethodSymbol { ExplicitInterfaceImplementations: { Length: > 0 } methods } => methods[0],
            IPropertySymbol { ExplicitInterfaceImplementations: { Length: > 0 } properties } => properties[0],
            IEventSymbol { ExplicitInterfaceImplementations: { Length: > 0 } events } => events[0],
            _ => null
        };
        // A public member can be listed as an implementation too, as those of the number types are. Only an explicit
        // implementation's own name has the interface in it.
        return implemented == null || !member.Name.Contains('.')
            ? member.Name
            : GetFullyQualifiedName(implemented.ContainingType) + "." + implemented.Name;
    }

    /// <summary>
    /// A generic type's name ends in its arity, as in .NET metadata (<c>List`1</c>), so that
    /// <c>ResultBase</c> and <c>ResultBase&lt;T&gt;</c> in one namespace are distinct types.
    /// </summary>
    internal static string GetFullyQualifiedName(INamedTypeSymbol symbol)
    {
        var name = symbol.Arity > 0 ? symbol.Name + "`" + symbol.Arity : symbol.Name;
        if (symbol.ContainingType != null)
        {
            return GetFullyQualifiedName(symbol.ContainingType) + "$" + name;
        }

        var ns = symbol.ContainingNamespace;
        if (ns == null || ns.IsGlobalNamespace)
        {
            return name;
        }

        return ns.ToDisplayString() + "." + name;
    }
}
