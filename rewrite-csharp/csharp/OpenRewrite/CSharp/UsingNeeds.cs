/*
 * Copyright 2027 the original author or authors.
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
using System.Text.RegularExpressions;
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp;

/// <summary>
/// What the code in a compilation unit or a namespace declaration may need its usings for.
/// </summary>
internal sealed partial class UsingNeeds
{
    private readonly HashSet<string> _namespaces = new(StringComparer.Ordinal);
    private readonly HashSet<string> _typesOfMembers = new(StringComparer.Ordinal);
    private readonly HashSet<string> _names = new(StringComparer.Ordinal);
    private readonly HashSet<string> _unresolvedNames = new(StringComparer.Ordinal);
    private readonly Dictionary<Guid, UsingNeeds> _nested = [];
    private HashSet<string> _aliases = new(StringComparer.Ordinal);
    private bool _unresolvedCall;
    private bool _anyNamespace;

    /// <summary>Whether the compiled code has a name or a call that the parser couldn't resolve, so that it isn't known
    /// what it needs.</summary>
    internal bool HasUnresolved { get; private set; }

    internal static UsingNeeds Of(CompilationUnit cu)
    {
        if (cu.Members is [{ Element: ConditionalDirective directive }])
        {
            return Of(directive);
        }
        var needs = new UsingNeeds();
        new Finder(needs).Visit(cu, 0);
        return needs;
    }

    /// <summary>The needs of all branches together. Only the first branch has types.</summary>
    private static UsingNeeds Of(ConditionalDirective directive)
    {
        var needs = new UsingNeeds();
        var finder = new Finder(needs);
        finder.Visit(directive.Branches[0].Element, 0);
        var known = finder.AllNames.ToHashSet();
        var hasUnresolved = needs.HasUnresolved;
        foreach (var branch in directive.Branches.Skip(1))
        {
            finder.Visit(branch.Element, 0);
        }
        needs._anyNamespace |= !finder.AllNames.IsSubsetOf(known);
        needs._nested.Clear();
        needs.HasUnresolved = hasUnresolved;
        return needs;
    }

    internal UsingNeeds In(NamespaceDeclaration ns) => _nested.GetValueOrDefault(ns.Id, this);

    /// <param name="directive">A using that is visible to the code.</param>
    /// <param name="unresolvedType">The simple name that an identifier without a type stands for, or <c>*</c> for the
    /// name of any extension method. Null when the code has no unresolved names.</param>
    internal bool MayNeed(UsingDirective directive, string? unresolvedType)
    {
        if (directive.Alias is { } alias)
        {
            return ContainsType(_names, Cs.GetValueText(alias.Element));
        }
        if (_anyNamespace || unresolvedType != null &&
            (unresolvedType == "*" ? _unresolvedCall : ContainsType(_unresolvedNames, unresolvedType)))
        {
            return true;
        }
        var name = NameOf(directive);
        if (!directive.IsStatic)
        {
            // A using inside a namespace can leave out the names of the namespaces around it, or start with an alias
            return name == null || _aliases.Contains(name.Split('.')[0]) ||
                   _namespaces.Any(ns => ns == name || ns.EndsWith("." + name, StringComparison.Ordinal));
        }
        // A static using also imports the members that the type inherits
        for (var type = TypeUtils.AsClass(directive.NamespaceOrType.Type); type != null; type = TypeUtils.AsClass(type.Supertype))
        {
            if (_typesOfMembers.Contains(WithoutVerbatim(type.FullyQualifiedName)))
            {
                return true;
            }
        }
        return name == null || _aliases.Contains(name.Split('.')[0]) || _typesOfMembers.Contains(name);
    }

    /// <summary>Whether a type's name is written, which an attribute can do without its suffix.</summary>
    private static bool ContainsType(HashSet<string> names, string type) =>
        names.Contains(type) ||
        type.EndsWith("Attribute", StringComparison.Ordinal) && names.Contains(type[..^"Attribute".Length]);

    /// <summary>The namespace or type that a using names, as <see cref="WithoutVerbatim"/> writes it.</summary>
    internal static string? NameOf(UsingDirective directive) =>
        AddUsing.QualifiedNameOf(directive.NamespaceOrType) is { } name ? WithoutVerbatim(name) : null;

    /// <summary>A name without the <c>@</c> that code can write before any identifier and the type model writes only
    /// before keywords.</summary>
    internal static string WithoutVerbatim(string name) => name.Replace("@", "");

    internal static string? NamespaceOf(string fullyQualifiedTypeName) =>
        fullyQualifiedTypeName.LastIndexOf('.') is > 0 and var dot ? fullyQualifiedTypeName[..dot] : null;

    internal static string SimpleNameOf(string fullyQualifiedTypeName) =>
        TypeUtils.WithoutArity(fullyQualifiedTypeName[(fullyQualifiedTypeName.LastIndexOfAny(['.', '$']) + 1)..]);

    [GeneratedRegex("""\bcref\s*=\s*(?:"([^"]*)"|'([^']*)')""")]
    private static partial Regex Cref();

    [GeneratedRegex(@"\w+")]
    private static partial Regex Word();

    private sealed class Finder(UsingNeeds root) : CSharpVisitor<int>
    {
        // The types of keywords such as int have no qualified name in the type model
        private static readonly HashSet<string> KeywordTypes = new(StringComparer.Ordinal)
        {
            "Boolean", "Byte", "Char", "Decimal", "Double", "Int16", "Int32", "Int64", "Object", "SByte", "Single",
            "String", "UInt16", "UInt32", "UInt64", "Void"
        };

        private readonly List<(string Name, UsingNeeds Needs)> _enclosing = [("", root)];

        /// <summary>The names with how they are written, as only a name written alike needs the same usings:
        /// <c>Encoding</c> needs one that <c>System.Text.Encoding</c> doesn't.</summary>
        internal HashSet<(string Name, NameUse Use)> AllNames { get; } = [];

        /// <summary><see cref="Implicit"/> stands for a method that the compiler calls and the code doesn't name.</summary>
        internal enum NameUse { Simple, Member, Call, Implicit }

        public override J VisitUsingDirective(UsingDirective directive, int p)
        {
            if (directive.Alias is { } alias)
            {
                root._aliases.Add(Cs.GetValueText(alias.Element));
            }
            return directive;
        }

        public override J VisitNamespaceDeclaration(NamespaceDeclaration ns, int p)
        {
            VisitSpace(ns.Prefix, p);
            // The usings of a namespace can't refer to each other, only to those outside it
            var hasUnresolved = root.HasUnresolved;
            foreach (var padded in ns.Usings)
            {
                if (padded.Element is UsingDirective directive)
                {
                    VisitUsingDirective(directive, p);
                    Visit(directive.NamespaceOrType, p);
                }
            }
            // The namespace that a using names has no type
            root.HasUnresolved = hasUnresolved;

            var name = WithoutVerbatim(AddUsing.QualifiedNameOf(ns.Name.Element) ?? "");
            var needs = new UsingNeeds { _aliases = root._aliases };
            root._nested[ns.Id] = needs;
            _enclosing.Add((_enclosing.Count > 1 ? _enclosing[^1].Name + "." + name : name, needs));
            foreach (var member in ns.Members)
            {
                Visit(member.Element, p);
            }
            _enclosing.RemoveAt(_enclosing.Count - 1);
            return ns;
        }

        public override Space VisitSpace(Space space, int p)
        {
            foreach (var comment in space.Comments)
            {
                if (comment is CsDocComment.DocComment doc)
                {
                    new CsDocCommentVisitor<int>(this) { Cursor = Cursor }.Visit(doc, p);
                }
                // The tree keeps a /** */ comment as text, so what its names resolve to isn't known
                else if (comment is TextComment { Multiline: true } block && block.Text.StartsWith('*'))
                {
                    foreach (Match cref in Cref().Matches(block.Text))
                    {
                        NeedAny();
                        foreach (Match word in Word().Matches(cref.Groups[1].Value + " " + cref.Groups[2].Value))
                        {
                            Need(needs => needs._names.Add(word.Value));
                        }
                    }
                }
            }
            return space;
        }

        public override Marker VisitMarker(Marker marker, int p)
        {
            if (marker is CalledMethod { MethodType.DeclaringType: { } type } && IsStaticClass(type))
            {
                NeedExtensionsOf(type);
            }
            return base.VisitMarker(marker, p);
        }

        public override J VisitMethodInvocation(MethodInvocation call, int p)
        {
            root.HasUnresolved |= call is { MethodType: null, Name.SimpleName: not "nameof" };
            if (call.Select is { Element: { } receiver })
            {
                if (call.MethodType is { } method)
                {
                    NeedIfExtension(method.DeclaringType, receiver);
                }
                else
                {
                    Need(needs => needs._unresolvedCall = true);
                }
            }
            else
            {
                NeedMemberOf(call.MethodType?.DeclaringType);
            }
            return base.VisitMethodInvocation(call, p);
        }

        public override J VisitIdentifier(Identifier identifier, int p)
        {
            var name = Cs.GetValueText(identifier);
            if (!IsDeclaredName(identifier))
            {
                AllNames.Add((name, UseOf(identifier)));
            }
            switch (Cursor.ParentTree.Value)
            {
                case FieldAccess access when access.Name.Element.Id == identifier.Id:
                    NeedIfExtension((identifier.Type as JavaType.Method)?.DeclaringType ?? (identifier.FieldType as JavaType.Variable)?.Owner,
                        access.Target);
                    root.HasUnresolved |= identifier is { Type: null or JavaType.Unknown, FieldType: null } &&
                                          access.Target.Type is not (null or JavaType.Unknown);
                    return identifier;
                case MemberReference reference when reference.Reference.Element.Id == identifier.Id:
                    NeedIfExtension((identifier.Type as JavaType.Method)?.DeclaringType, reference.Containing.Element);
                    return identifier;
                case AliasQualifiedName qualified when qualified.Name.Id == identifier.Id:
                case MethodInvocation { Select: not null } call when call.Name.Id == identifier.Id:
                    return identifier;
                case NamedExpression named when named.Name.Element.Id == identifier.Id:
                case Assignment assignment when assignment.Variable.Id == identifier.Id &&
                                                Cursor.ParentTree.ParentTree.Value is InitializerExpression:
                    // Only an extension property can be set or matched here and belong to a static class
                    if ((identifier.FieldType as JavaType.Variable)?.Owner is { } owner && IsStaticClass(owner))
                    {
                        NeedExtensionsOf(owner);
                    }
                    break;
            }

            Need(needs => needs._names.Add(name));
            NeedMemberOf((identifier.FieldType as JavaType.Variable)?.Owner ?? (identifier.Type as JavaType.Method)?.DeclaringType);
            if (identifier.Type is null or JavaType.Unknown)
            {
                Need(needs => needs._unresolvedNames.Add(name));
                root.HasUnresolved |= identifier.FieldType == null && !IsDeclaredName(identifier) && IsUnresolved(name);
            }
            else if (identifier is { Type: JavaType.Primitive, FieldType: null } && KeywordTypes.Contains(name))
            {
                NeedNamespace("System");
            }
            else if (TypeUtils.GetFullyQualifiedName(identifier.Type) is { } type &&
                     SimpleNameOf(type) is var simpleName && (name == simpleName || name + "Attribute" == simpleName))
            {
                if (type.LastIndexOf('$') is > 0 and var nested)
                {
                    Need(needs => needs._typesOfMembers.Add(WithoutVerbatim(type[..nested])));
                }
                else
                {
                    NeedNamespace(NamespaceOf(type));
                }
            }
            return identifier;
        }

        /// <summary>Whether a name without a type should have one. Keywords, labels, format strings and the namespaces
        /// of a qualified name never do.</summary>
        private bool IsUnresolved(string name)
        {
            var cursor = Cursor.ParentTree;
            switch (cursor.Value)
            {
                case Interpolation or Label or GotoStatement or PragmaWarningDirective or AttributeList:
                case MethodInvocation call when call.Name.SimpleName == name:
                case AliasQualifiedName when name == "global":
                case Case when name == "default":
                case DiscardVariableDesignation:
                    return false;
            }
            for (; cursor.Value is FieldAccess access; cursor = cursor.ParentTree)
            {
                if (access.Type is not (null or JavaType.Unknown) || access.Name.Element.Type is not (null or JavaType.Unknown))
                {
                    return false;
                }
            }
            return name is not ("" or "var" or "_");
        }

        private NameUse UseOf(Identifier identifier) => Cursor.ParentTree.Value switch
        {
            FieldAccess access when access.Name.Element.Id == identifier.Id => NameUse.Member,
            MemberReference reference when reference.Reference.Element.Id == identifier.Id => NameUse.Member,
            AliasQualifiedName qualified when qualified.Name.Id == identifier.Id => NameUse.Member,
            MethodInvocation { Select: not null } call when call.Name.Id == identifier.Id => NameUse.Call,
            _ => NameUse.Simple
        };

        private bool IsDeclaredName(Identifier identifier) => Cursor.ParentTree.Value switch
        {
            NamedVariable variable => variable.Name.Id == identifier.Id,
            MethodDeclaration method => method.Name.Id == identifier.Id,
            PropertyDeclaration property => property.Name.Id == identifier.Id,
            ClassDeclaration type => type.Name.Id == identifier.Id,
            _ => false
        };

        public override J VisitAwaitExpression(AwaitExpression await, int p)
        {
            // An await foreach awaits no value
            if (await.Expression is not StatementExpression)
            {
                NeedUnlessDeclared(await.Expression, "GetAwaiter");
            }
            return base.VisitAwaitExpression(await, p);
        }

        public override J VisitForEachLoop(ForEachLoop loop, int p)
        {
            NeedUnlessDeclared(loop.LoopControl.Iterable.Element, GetEnumerator);
            return base.VisitForEachLoop(loop, p);
        }

        public override J VisitForEachVariableLoop(ForEachVariableLoop loop, int p)
        {
            var iterable = loop.ControlElement.Iterable.Element;
            NeedUnlessDeclared(iterable, GetEnumerator);
            NeedToDeconstruct(ElementTypeOf(iterable.Type), loop.ControlElement.Variable.Element);
            return base.VisitForEachVariableLoop(loop, p);
        }

        public override J VisitSpreadExpression(SpreadExpression spread, int p)
        {
            NeedUnlessDeclared(spread.Expression, "GetEnumerator");
            return base.VisitSpreadExpression(spread, p);
        }

        public override J VisitQueryExpression(QueryExpression query, int p)
        {
            AllNames.Add(("from", NameUse.Implicit));
            return base.VisitQueryExpression(query, p);
        }

        private string GetEnumerator =>
            Cursor.ParentTree is { Value: StatementExpression, ParentTree.Value: AwaitExpression }
                ? "GetAsyncEnumerator"
                : "GetEnumerator";

        public override J VisitFixedStatement(FixedStatement statement, int p)
        {
            foreach (var variable in statement.Declarations.Tree.Element.Variables)
            {
                // The address of a variable, or a pointer that a cast makes, calls nothing
                if (variable.Element.Initializer?.Element is { } value and not (Unary or TypeCast))
                {
                    NeedUnlessDeclared(value, "GetPinnableReference");
                }
            }
            return base.VisitFixedStatement(statement, p);
        }

        public override J VisitDeconstructionPattern(DeconstructionPattern pattern, int p)
        {
            AllNames.Add(("Deconstruct", NameUse.Implicit));
            if (!IsTuple(pattern.Type) && !MayDeclare(pattern.Type, "Deconstruct", pattern.Nested.Elements.Count))
            {
                NeedAny();
            }
            return base.VisitDeconstructionPattern(pattern, p);
        }

        public override J VisitAssignment(Assignment assignment, int p)
        {
            var value = assignment.AssignmentValue.Element;
            NeedToDeconstruct(value.Type, assignment.Variable, value);
            NeedToAdd(assignment.Variable.Type, value);
            return base.VisitAssignment(assignment, p);
        }

        public override J VisitNewClass(NewClass newClass, int p)
        {
            if (newClass.Body?.Statements is [{ Element: ExpressionStatement { Expression: { } initializer } }])
            {
                NeedToAdd(newClass.Type, initializer);
            }
            return base.VisitNewClass(newClass, p);
        }

        private void NeedToAdd(JavaType? type, Expression value)
        {
            if (value is not InitializerExpression { Expressions.Elements: var elements })
            {
                return;
            }
            foreach (var element in elements)
            {
                if (element.Element is Assignment or Empty)
                {
                    continue;
                }
                AllNames.Add(("Add", NameUse.Implicit));
                var arguments = element.Element is InitializerExpression { Expressions.Elements: var several }
                    ? several.Select(e => e.Element.Type).ToList()
                    : [element.Element.Type];
                if (!MayDeclare(type, "Add", arguments.Count, add => Accepts(add, arguments, type)))
                {
                    NeedAny();
                }
            }
        }

        /// <summary>Whether a method may take the arguments. A conversion that the type model doesn't show makes this
        /// false, which only keeps a using that could go.</summary>
        private static bool Accepts(JavaType.Method method, List<JavaType?> arguments, JavaType? receiver)
        {
            return arguments.Zip(method.ParameterTypes!).All(pair => IsPassable(pair.First, pair.Second));

            bool IsPassable(JavaType? from, JavaType? to) => (from, to) switch
            {
                (not (JavaType.Primitive or JavaType.FullyQualified or JavaType.Array) or JavaType.Unknown, _) => true,
                (_, null or JavaType.Unknown) => true,
                (JavaType.Primitive { Kind: JavaType.PrimitiveKind.Null }, _) => true,
                (JavaType.Primitive a, JavaType.Primitive b) => a.Kind == b.Kind || IsNumeric(a) && IsNumeric(b),
                (_, JavaType.Parameterized { TypeParameters: [var inner] }) when
                    TypeUtils.GetFullyQualifiedName(to) == "System.Nullable`1" => IsPassable(from, inner),
                (_, JavaType.GenericTypeVariable) =>
                    receiver is not JavaType.Parameterized { TypeParameters: { } types } ||
                    types.Any(type => type is not JavaType.GenericTypeVariable && IsPassable(from, type)),
                _ => TypeUtils.IsObject(to) || TypeUtils.IsString(from) && TypeUtils.IsString(to) ||
                     TypeUtils.IsAssignableTo(from, to)
            };

            static bool IsNumeric(JavaType.Primitive primitive) =>
                primitive.Kind is not (JavaType.PrimitiveKind.Boolean or JavaType.PrimitiveKind.String);
        }

        /// <summary>Needs every using when a value, or a part of it, is taken apart by an extension method.</summary>
        private void NeedToDeconstruct(JavaType? type, J target, Expression? value = null)
        {
            var targets = target switch
            {
                TupleExpression tuple => tuple.Arguments.Elements.Select(e => (J)e.Element).ToList(),
                DeclarationExpression { Variables: ParenthesizedVariableDesignation variables } => PartsOf(variables),
                ParenthesizedVariableDesignation variables => PartsOf(variables),
                _ => null
            };
            if (targets == null)
            {
                return;
            }
            AllNames.Add(("Deconstruct", NameUse.Implicit));
            if (value is TupleExpression { Arguments.Elements: var values } && values.Count == targets.Count)
            {
                for (var i = 0; i < targets.Count; i++)
                {
                    var part = values[i].Element is NamedExpression named ? named.Expression : values[i].Element;
                    NeedToDeconstruct(part.Type, targets[i], part);
                }
                return;
            }

            IList<JavaType>? types = null;
            if (IsTuple(type))
            {
                types = (type as JavaType.Parameterized)?.TypeParameters;
            }
            else if (!MayDeclare(type, "Deconstruct", targets.Count, method =>
                         (types = method.ParameterTypes?.Select(t => Substitute(t, type)).ToList()) != null))
            {
                NeedAny();
                return;
            }
            for (var i = 0; i < targets.Count && i < types?.Count; i++)
            {
                NeedToDeconstruct(types[i], targets[i]);
            }

            static List<J> PartsOf(ParenthesizedVariableDesignation variables) =>
                variables.Variables.Elements.Select(e => (J)e.Element).ToList();
        }

        private static bool IsTuple(JavaType? type) =>
            TypeUtils.GetFullyQualifiedName(type)?.StartsWith("System.ValueTuple", StringComparison.Ordinal) == true;

        /// <summary>What a loop over the type iterates, null when that isn't known.</summary>
        private static JavaType? ElementTypeOf(JavaType? type)
        {
            switch (type)
            {
                case JavaType.Array array:
                    return array.ElemType;
                case JavaType.Parameterized { TypeParameters: { } arguments } parameterized:
                    if (arguments.Count == 1 && TypeUtils.GetFullyQualifiedName(parameterized) is
                            "System.Collections.Generic.IEnumerable`1" or "System.Collections.Generic.IAsyncEnumerable`1")
                    {
                        return arguments[0];
                    }
                    var element = ElementTypeOf(parameterized.Type);
                    // A type such as Span<T> is iterated without an interface
                    return element != null ? Substitute(element, parameterized)
                        : arguments.Count == 1 ? arguments[0]
                        : null;
                case JavaType.Class c and not JavaType.ShallowClass:
                    return (c.Interfaces ?? []).Append(c.Supertype).Select(ElementTypeOf).FirstOrDefault(t => t != null);
                default:
                    return null;
            }
        }

        /// <summary>A type that a generic type's declaration mentions, with the arguments of the type given.</summary>
        private static JavaType Substitute(JavaType type, JavaType? generic)
        {
            if (generic is not JavaType.Parameterized { TypeParameters: { } arguments } ||
                TypeUtils.AsClass(generic)?.TypeParameters is not { } parameters)
            {
                return type;
            }
            return type switch
            {
                JavaType.GenericTypeVariable variable => parameters.Zip(arguments)
                    .FirstOrDefault(pair => pair.First is JavaType.GenericTypeVariable v && v.Name == variable.Name)
                    .Second ?? type,
                JavaType.Parameterized { TypeParameters: { } nested } parameterized =>
                    new JavaType.Parameterized(parameterized.Type, nested.Select(t => Substitute(t, generic)).ToList()),
                _ => type
            };
        }

        /// <summary>Needs every using when an extension method, which the tree doesn't name, has to stand in for a
        /// method that the value's type doesn't declare.</summary>
        private void NeedUnlessDeclared(Expression value, string method)
        {
            AllNames.Add((method, NameUse.Implicit));
            // The tree has no type for a tuple or a range, and neither declares any of the methods
            if (value is TupleExpression or RangeExpression || !MayDeclare(value.Type, method))
            {
                NeedAny();
            }
        }

        private void NeedAny() => Need(needs => needs._anyNamespace = true);

        /// <summary>Whether a type has a method, true for a type that isn't known.</summary>
        private static bool MayDeclare(JavaType? type, string name, int? parameters = null,
            Func<JavaType.Method, bool>? accepts = null)
        {
            // Only a loop also uses a method that an interface declares or that implements one explicitly
            var isEnumerator = name is "GetEnumerator" or "GetAsyncEnumerator";
            return Declares(type);

            bool Declares(JavaType? candidate) => candidate switch
            {
                JavaType.Primitive primitive => primitive.Kind == JavaType.PrimitiveKind.String &&
                                                name is "GetEnumerator" or "GetPinnableReference",
                JavaType.Array => name is "GetEnumerator" or "GetPinnableReference",
                JavaType.GenericTypeVariable variable => variable.Bounds?.Any(Declares) == true,
                JavaType.Parameterized parameterized => Declares(parameterized.Type),
                JavaType.Class c and not JavaType.ShallowClass =>
                    c.Methods?.Any(IsMatch) == true ||
                    c.Supertype != null && Declares(c.Supertype) ||
                    (isEnumerator || c.ClassKind == JavaType.FullyQualified.FullyQualifiedKind.Interface) &&
                    c.Interfaces?.Any(Declares) == true,
                _ => true
            };

            bool IsMatch(JavaType.Method method) =>
                (isEnumerator ? method.Name[(method.Name.LastIndexOf('.') + 1)..] : method.Name) == name &&
                (parameters == null || (method.ParameterTypes?.Count ?? 0) == parameters) &&
                (accepts == null || accepts(method));
        }

        private void NeedIfExtension(JavaType? declaringType, Expression receiver)
        {
            // The receiver of a static class's member that isn't an extension is the class itself
            if (IsStaticClass(declaringType) &&
                TypeUtils.GetFullyQualifiedName(receiver.Type) != TypeUtils.GetFullyQualifiedName(declaringType))
            {
                NeedExtensionsOf(declaringType);
            }
        }

        private static bool IsStaticClass(JavaType? type) => TypeUtils.AsClass(type) is { } c && (c.FlagsBitMap & 8) != 0;

        private void NeedExtensionsOf(JavaType? type)
        {
            NeedNamespace(NamespaceOf(TypeUtils.GetFullyQualifiedName(type)!));
            NeedMemberOf(type);
        }

        private void NeedMemberOf(JavaType? type)
        {
            if (TypeUtils.GetFullyQualifiedName(type) is { } name)
            {
                Need(needs => needs._typesOfMembers.Add(WithoutVerbatim(name)));
            }
        }

        private void NeedNamespace(string? name)
        {
            name = name == null ? null : WithoutVerbatim(name);
            // A namespace sees its own types and those of the namespaces around it
            if (name != null && !(_enclosing[^1].Name + ".").StartsWith(name + ".", StringComparison.Ordinal))
            {
                Need(needs => needs._namespaces.Add(name));
            }
        }

        private void Need(Action<UsingNeeds> add)
        {
            foreach (var (_, needs) in _enclosing)
            {
                add(needs);
            }
        }
    }
}
