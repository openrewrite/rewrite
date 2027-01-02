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
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp;

/// <summary>
/// What the code in a compilation unit or a namespace declaration may need its usings for.
/// </summary>
internal sealed class UsingNeeds
{
    private readonly HashSet<string> _namespaces = new(StringComparer.Ordinal);
    private readonly HashSet<string> _typesOfMembers = new(StringComparer.Ordinal);
    private readonly HashSet<string> _names = new(StringComparer.Ordinal);
    private readonly HashSet<string> _unresolvedNames = new(StringComparer.Ordinal);
    private readonly Dictionary<Guid, UsingNeeds> _nested = [];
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
        var known = finder.AllNames.ToHashSet(StringComparer.Ordinal);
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
        var name = AddUsing.QualifiedNameOf(directive.NamespaceOrType);
        if (!directive.IsStatic)
        {
            // A using inside a namespace can leave out the names of the namespaces around it
            return name == null || _namespaces.Any(ns => ns == name || ns.EndsWith("." + name, StringComparison.Ordinal));
        }
        // A static using also imports the members that the type inherits
        for (var type = TypeUtils.AsClass(directive.NamespaceOrType.Type); type != null; type = TypeUtils.AsClass(type.Supertype))
        {
            if (_typesOfMembers.Contains(type.FullyQualifiedName))
            {
                return true;
            }
        }
        return name == null || _typesOfMembers.Contains(name);
    }

    /// <summary>Whether a type's name is written, which an attribute can do without its suffix.</summary>
    private static bool ContainsType(HashSet<string> names, string type) =>
        names.Contains(type) ||
        type.EndsWith("Attribute", StringComparison.Ordinal) && names.Contains(type[..^"Attribute".Length]);

    internal static string? NamespaceOf(string fullyQualifiedTypeName) =>
        fullyQualifiedTypeName.LastIndexOf('.') is > 0 and var dot ? fullyQualifiedTypeName[..dot] : null;

    internal static string SimpleNameOf(string fullyQualifiedTypeName) =>
        TypeUtils.WithoutArity(fullyQualifiedTypeName[(fullyQualifiedTypeName.LastIndexOfAny(['.', '$']) + 1)..]);

    private sealed class Finder(UsingNeeds root) : CSharpVisitor<int>
    {
        // The types of keywords such as int have no qualified name in the type model
        private static readonly HashSet<string> KeywordTypes = new(StringComparer.Ordinal)
        {
            "Boolean", "Byte", "Char", "Decimal", "Double", "Int16", "Int32", "Int64", "Object", "SByte", "Single",
            "String", "UInt16", "UInt32", "UInt64", "Void"
        };

        private readonly List<(string Name, UsingNeeds Needs)> _enclosing = [("", root)];

        internal HashSet<string> AllNames { get; } = new(StringComparer.Ordinal);

        public override J VisitUsingDirective(UsingDirective directive, int p) => directive;

        public override J VisitNamespaceDeclaration(NamespaceDeclaration ns, int p)
        {
            VisitSpace(ns.Prefix, p);
            // The usings of a namespace can't refer to each other, only to those outside it
            var hasUnresolved = root.HasUnresolved;
            foreach (var padded in ns.Usings)
            {
                if (padded.Element is UsingDirective directive)
                {
                    Visit(directive.NamespaceOrType, p);
                }
            }
            // The namespace that a using names has no type
            root.HasUnresolved = hasUnresolved;

            var name = AddUsing.QualifiedNameOf(ns.Name.Element) ?? "";
            var needs = new UsingNeeds();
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
                AllNames.Add(name);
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
                    Need(needs => needs._typesOfMembers.Add(type[..nested]));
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
            NeedUnlessDeclared(await.Expression.Type, "GetAwaiter");
            return base.VisitAwaitExpression(await, p);
        }

        public override J VisitForEachLoop(ForEachLoop loop, int p)
        {
            NeedUnlessDeclared(loop.LoopControl.Iterable.Element.Type, "GetEnumerator", "GetAsyncEnumerator");
            return base.VisitForEachLoop(loop, p);
        }

        public override J VisitForEachVariableLoop(ForEachVariableLoop loop, int p)
        {
            var iterable = loop.ControlElement.Iterable.Element.Type;
            NeedUnlessDeclared(iterable, "GetEnumerator", "GetAsyncEnumerator");
            NeedUnlessDeclared(iterable switch
            {
                JavaType.Array array => array.ElemType,
                JavaType.Parameterized { TypeParameters: [var element] } => element,
                _ => null
            }, "Deconstruct");
            return base.VisitForEachVariableLoop(loop, p);
        }

        public override J VisitDeconstructionPattern(DeconstructionPattern pattern, int p)
        {
            NeedUnlessDeclared(pattern.Type, "Deconstruct");
            return base.VisitDeconstructionPattern(pattern, p);
        }

        public override J VisitAssignment(Assignment assignment, int p)
        {
            if (assignment.Variable is TupleExpression or DeclarationExpression { Variables: ParenthesizedVariableDesignation })
            {
                NeedUnlessDeclared(assignment.AssignmentValue.Element.Type, "Deconstruct");
            }
            if (AddsElements(assignment.AssignmentValue.Element))
            {
                NeedUnlessDeclared(assignment.Variable.Type, "Add");
            }
            return base.VisitAssignment(assignment, p);
        }

        public override J VisitNewClass(NewClass newClass, int p)
        {
            if (newClass.Body?.Statements is [{ Element: ExpressionStatement { Expression: { } initializer } }] && AddsElements(initializer))
            {
                NeedUnlessDeclared(newClass.Type, "Add");
            }
            return base.VisitNewClass(newClass, p);
        }

        private static bool AddsElements(Expression value) =>
            value is InitializerExpression { Expressions.Elements: var elements } &&
            elements.Any(e => e.Element is not (Assignment or Empty));

        /// <summary>Needs every using when an extension method, which the tree doesn't name, has to stand in for a
        /// method that the type doesn't declare.</summary>
        private void NeedUnlessDeclared(JavaType? type, params string[] methods)
        {
            if (!MayDeclare(type, methods))
            {
                Need(needs => needs._anyNamespace = true);
            }
        }

        private static bool MayDeclare(JavaType? type, string[] methods) => type switch
        {
            JavaType.Primitive primitive =>
                primitive.Kind == JavaType.Primitive.PrimitiveKind.String && methods.Contains("GetEnumerator"),
            JavaType.Parameterized parameterized => MayDeclare(parameterized.Type, methods),
            JavaType.Class c and not JavaType.ShallowClass =>
                c.FullyQualifiedName.StartsWith("System.ValueTuple", StringComparison.Ordinal) ||
                c.Methods?.Any(m => methods.Contains(m.Name[(m.Name.LastIndexOf('.') + 1)..])) == true ||
                c.Supertype != null && MayDeclare(c.Supertype, methods) ||
                c.Interfaces?.Any(i => MayDeclare(i, methods)) == true,
            _ => true
        };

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
                Need(needs => needs._typesOfMembers.Add(name));
            }
        }

        private void NeedNamespace(string? name)
        {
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
