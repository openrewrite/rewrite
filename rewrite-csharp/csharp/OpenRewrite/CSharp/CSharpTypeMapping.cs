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

    /// <param name="model">Semantic model for the document being parsed.</param>
    /// <param name="sharedTypeCache">
    /// Optional symbol→JavaType cache shared across all documents in the same project
    /// (Roslyn Compilation). Symbols are interned per Compilation, so sharing this cache
    /// makes a given type resolve to a single JavaType instance across the whole project,
    /// letting the RPC layer (asRef) serialize it once instead of once per referencing file.
    /// When null, a fresh per-document cache is used (single-file parsing, tests).
    /// </param>
    public CSharpTypeMapping(SemanticModel model, Dictionary<ISymbol, JavaType>? sharedTypeCache = null)
    {
        _model = model;
        _typeCache = sharedTypeCache ?? new Dictionary<ISymbol, JavaType>(SymbolEqualityComparer.Default);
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
            ObjectCreationExpressionSyntax => _model.GetSymbolInfo(node).Symbol,
            _ => _model.GetSymbolInfo(node).Symbol
        };

        if (symbol is IMethodSymbol methodSymbol)
        {
            return MapMethod(methodSymbol);
        }
        return null;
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

        var fieldType = VariableFromSymbol(symbolInfo.Symbol);
        return (type, fieldType);
    }

    /// <summary>
    /// Gets the delegate or <c>Expression&lt;TDelegate&gt;</c> type a lambda or anonymous method converts to,
    /// falling back to its natural delegate type. Null when the target cannot be established, such as an
    /// argument of a call that did not bind to a single overload.
    /// </summary>
    public JavaType? LambdaType(AnonymousFunctionExpressionSyntax node)
    {
        var target = LambdaTargetType(node);
        return target != null ? MapType(target) : null;
    }

    private ITypeSymbol? LambdaTargetType(AnonymousFunctionExpressionSyntax node)
    {
        var typeInfo = _model.GetTypeInfo(node);
        var natural = typeInfo.Type is { TypeKind: TypeKind.Delegate } type ? type : null;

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
        if (parameter == null)
        {
            return null;
        }

        if (parameter.IsParams && name == null && position >= parameters.Length - 1 &&
            parameter.Type is IArrayTypeSymbol array && IsFunctionType(array.ElementType))
        {
            return array.ElementType;
        }

        return parameter.Type;
    }

    private static bool IsFunctionType(ITypeSymbol? type) =>
        type is INamedTypeSymbol named &&
        (named.TypeKind == TypeKind.Delegate ||
         named is { IsGenericType: true, Name: "Expression", Arity: 1 } &&
         named.ContainingNamespace.ToDisplayString() == "System.Linq.Expressions");

    private JavaType.Variable? VariableFromSymbol(ISymbol? symbol)
    {
        return symbol switch
        {
            IFieldSymbol f => MapVariable(f, f.Name, MapType(f.ContainingType), MapType(f.Type)),
            ILocalSymbol l => MapVariable(l, l.Name, null, MapType(l.Type)),
            IParameterSymbol p => MapVariable(p, p.Name,
                p.ContainingSymbol is IMethodSymbol method ? MapMethod(method) : null, MapType(p.Type)),
            IPropertySymbol prop => MapVariable(prop, prop.Name, MapType(prop.ContainingType), MapType(prop.Type)),
            IEventSymbol evt => MapVariable(evt, evt.Name, MapType(evt.ContainingType), MapType(evt.Type)),
            _ => null
        };
    }

    /// <summary>
    /// Maps a Roslyn ITypeSymbol to a JavaType.
    /// </summary>
    public JavaType? MapType(ITypeSymbol? symbol)
    {
        if (symbol == null) return null;
        if (symbol is IErrorTypeSymbol) return JavaType.Unknown.Instance;

        // Check cache first
        if (_typeCache.TryGetValue(symbol, out var cached))
            return cached;

        return symbol switch
        {
            IArrayTypeSymbol arrayType => MapArrayType(arrayType),
            ITypeParameterSymbol typeParam => MapTypeParameter(typeParam),
            INamedTypeSymbol namedType => MapNamedType(namedType),
            _ => JavaType.Unknown.Instance
        };
    }

    private JavaType MapNamedType(INamedTypeSymbol symbol)
    {
        // Check for primitive types
        var primitive = MapPrimitive(symbol);
        if (primitive != null) return primitive;

        // Check cache
        if (_typeCache.TryGetValue(symbol, out var cached))
            return cached;

        // Handle generic instantiations as Parameterized
        if (symbol.IsGenericType && !symbol.IsDefinition)
        {
            var parameterized = new JavaType.Parameterized();
            _typeCache[symbol] = parameterized;

            var rawType = MapNamedType(symbol.OriginalDefinition);

            // Guard: if rawType resolved back to the same Parameterized (cache collision
            // between symbol and OriginalDefinition) or is not a FullyQualified, fall back
            if (ReferenceEquals(rawType, parameterized) || rawType is not JavaType.FullyQualified fq)
            {
                _typeCache.Remove(symbol);
                // Fall through to create as a plain Class below
            }
            else
            {
                var typeArgs = symbol.TypeArguments.Select(MapType).ToList()!;
                parameterized.UnsafeSet(fq, typeArgs!);
                return parameterized;
            }
        }

        // Shell cache pattern: create empty shell, cache it, then populate
        var cls = new JavaType.Class();
        _typeCache[symbol] = cls;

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
                    (members ??= []).Add(MapVariable(property, property.Name, cls, MapType(property.Type)));
                    break;
                case IEventSymbol evt:
                    (members ??= []).Add(MapVariable(evt, evt.Name, cls, MapType(evt.Type)));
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

    private JavaType MapArrayType(IArrayTypeSymbol symbol)
    {
        var array = new JavaType.Array();
        _typeCache[symbol] = array;
        array.UnsafeSet(MapType(symbol.ElementType), null);
        return array;
    }

    private JavaType MapTypeParameter(ITypeParameterSymbol symbol)
    {
        var generic = new JavaType.GenericTypeVariable();
        _typeCache[symbol] = generic;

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
        if (_typeCache.TryGetValue(symbol, out var cached) && cached is JavaType.Method m)
            return m;

        var method = new JavaType.Method();
        _typeCache[symbol] = method;

        var declaringType = symbol.ContainingType != null
            ? MapType(symbol.ContainingType) as JavaType.FullyQualified
            : null;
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
            symbol.Name,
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

    private JavaType.Variable MapVariable(ISymbol symbol, string name, JavaType? owner, JavaType? type)
    {
        if (_typeCache.TryGetValue(symbol, out var cached) && cached is JavaType.Variable v)
            return v;

        var variable = new JavaType.Variable(name, owner, type, null)
        {
            FlagsBitMap = MapFlags(symbol)
        };
        _typeCache[symbol] = variable;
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
        // C#-specific: mark extension methods (bit 20, not used by Java Flag enum)
        if (symbol is IMethodSymbol { IsExtensionMethod: true }) flags |= 1L << 20;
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

    internal static string GetFullyQualifiedName(INamedTypeSymbol symbol)
    {
        if (symbol.ContainingType != null)
        {
            return GetFullyQualifiedName(symbol.ContainingType) + "$" + symbol.Name;
        }

        var ns = symbol.ContainingNamespace;
        if (ns == null || ns.IsGlobalNamespace)
        {
            return symbol.Name;
        }

        return ns.ToDisplayString() + "." + symbol.Name;
    }
}
