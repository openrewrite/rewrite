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
using System.Runtime.CompilerServices;
using OpenRewrite.Core;
using OpenRewrite.Java;

namespace OpenRewrite.CSharp.Template;

/// <summary>
/// Makes the type names a template writes resolve in the file it is applied to. A type whose namespace the file doesn't
/// import gets a using. One whose short name means something else there, or whose using would make another name of the
/// file ambiguous, is written as <c>global::Namespace.Type</c>.
/// </summary>
internal static class TemplateUsings
{
    /// <param name="template">The template's tree before captures are substituted, as captured code stays as it is.</param>
    /// <param name="cursor">Where the template is applied.</param>
    /// <param name="dependencies">The packages of the template, which define the types it uses.</param>
    /// <param name="pending">The types the visitor already adds a using for, which the file at the cursor doesn't
    /// show yet.</param>
    /// <param name="addUsing">Adds a using for the namespace of a type. The flag says whether to do so only if the file
    /// refers to the type by its short name.</param>
    internal static J Resolve(J template, Cursor cursor, IReadOnlyDictionary<string, string> dependencies,
        IReadOnlyList<string> pending, Action<string, bool> addUsing)
    {
        if (cursor.FirstEnclosing<CompilationUnit>() is not { } cu)
        {
            return template;
        }
        var resolver = new Resolver(new Site(cu, cursor, dependencies, pending), addUsing);
        var resolved = resolver.VisitNonNull(template, 0);
        return resolver.Qualified && resolved is Expression expression && IsInInterpolationHole(cursor)
            ? CSharpPrecedences.Parenthesize(expression)
            : resolved;
    }

    /// <summary>Whether the code at the cursor is in the hole of an interpolated string, with no parentheses, argument
    /// list or block between them. The first colon there starts the format, also that of <c>global::</c>.</summary>
    private static bool IsInInterpolationHole(Cursor cursor)
    {
        for (var parent = cursor.Parent; parent != null; parent = parent.Parent)
        {
            if (parent.Value is Interpolation)
            {
                return true;
            }
            if (parent.Value is Parentheses<Expression> or Block ||
                parent.Value?.GetType() is { IsGenericType: true } type &&
                type.GetGenericTypeDefinition() == typeof(JContainer<>))
            {
                return false;
            }
        }
        return false;
    }

    private sealed class Resolver(Site site, Action<string, bool> addUsing) : CSharpVisitor<int>
    {
        internal bool Qualified { get; private set; }

        public override J VisitInterpolation(Interpolation hole, int p)
        {
            var before = Qualified;
            Qualified = false;
            hole = (Interpolation)base.VisitInterpolation(hole, p);
            if (Qualified)
            {
                hole = hole.WithExpression(CSharpPrecedences.Parenthesize(hole.Expression));
            }
            Qualified |= before;
            return hole;
        }

        public override J VisitMethodInvocation(MethodInvocation call, int p)
        {
            if (IsExtensionCall(call) && TypeUtils.GetFullyQualifiedName(call.MethodType!.DeclaringType) is { } type &&
                NamespaceOf(type) is { } ns && !site.Sees(ns))
            {
                // The call only needs the namespace, whatever the file calls Enumerable and wherever it does so
                addUsing(ns + ".*", false);
            }
            return base.VisitMethodInvocation(call, p);
        }

        private static bool IsExtensionCall(MethodInvocation call) =>
            call is { MethodType: { } method, Select.Element: { } receiver } &&
            (method.FlagsBitMap & CSharpTypeMapping.ExtensionMethodFlag) != 0 &&
            !(receiver is Identifier { FieldType: null } or FieldAccess { Name.Element.FieldType: null } &&
              TypeUtils.GetFullyQualifiedName(receiver.Type) == TypeUtils.GetFullyQualifiedName(method.DeclaringType));

        public override J VisitIdentifier(Identifier identifier, int p)
        {
            if (identifier.FieldType != null || !IsUnqualifiedReference(identifier) ||
                TypeNamed(identifier) is not { } type || NamespaceOf(type) is not { } ns)
            {
                return identifier;
            }

            var isAttribute = IsAttributeName(identifier);
            if (!site.HasOtherMeaning(identifier.SimpleName, type, isAttribute) &&
                !(IsReceiver(identifier) && site.HasMember(identifier.SimpleName, type)))
            {
                if (site.Sees(ns))
                {
                    return identifier;
                }
                if (site.CanAddUsing && !site.WouldBecomeAmbiguous(ns))
                {
                    addUsing(type, true);
                    return identifier;
                }
            }
            Qualified = true;
            return Qualify(identifier, ns);
        }

        /// <summary>Whether a member is accessed on the identifier, where members of the enclosing types win over
        /// types.</summary>
        private bool IsReceiver(Identifier identifier) => Cursor.ParentTree.Value switch
        {
            FieldAccess access => ReferenceEquals(access.Target, identifier),
            MethodInvocation call => ReferenceEquals(call.Select?.Element, identifier),
            _ => false
        };

        private bool IsUnqualifiedReference(Identifier identifier) => Cursor.ParentTree.Value switch
        {
            FieldAccess access => !ReferenceEquals(access.Name.Element, identifier),
            AliasQualifiedName => false,
            MethodInvocation call => !ReferenceEquals(call.Name, identifier),
            MethodDeclaration method => !ReferenceEquals(method.Name, identifier),
            ClassDeclaration type => !ReferenceEquals(type.Name, identifier),
            _ => true
        };

        private bool IsAttributeName(Identifier identifier) =>
            Cursor.ParentTree.Value is Annotation annotation && ReferenceEquals(annotation.AnnotationType, identifier);

        /// <summary>The fully qualified name of the type the identifier names, and null for any other name.</summary>
        private string? TypeNamed(Identifier identifier)
        {
            var name = identifier.SimpleName;
            if (identifier.Type is JavaType.Primitive)
            {
                // String or Int32, which have the type of the keyword
                return char.IsUpper(name[0]) ? "System." + name : null;
            }
            if (TypeUtils.GetFullyQualifiedName(identifier.Type) is not { } type)
            {
                return null;
            }
            var simpleName = TypeUtils.WithoutArity(type[(type.LastIndexOf('.') + 1)..]);
            return simpleName == name || IsAttributeName(identifier) && simpleName == name + "Attribute" ? type : null;
        }

        private static string? NamespaceOf(string type) =>
            type.LastIndexOf('.') is > 0 and var dot ? type[..dot] : null;

        private static J Qualify(Identifier identifier, string ns)
        {
            var parts = ns.Split('.');
            Expression target = new AliasQualifiedName(Tree.RandomId(), Space.Empty, Markers.Empty,
                new JRightPadded<Identifier>(Name("global"), Space.Empty, Markers.Empty), Name(parts[0]));
            foreach (var part in parts.Skip(1))
            {
                target = new FieldAccess(Tree.RandomId(), Space.Empty, Markers.Empty, target,
                    new JLeftPadded<Identifier>(Space.Empty, Name(part)), null);
            }
            return new FieldAccess(Tree.RandomId(), identifier.Prefix, Markers.Empty, target,
                new JLeftPadded<Identifier>(Space.Empty, identifier.WithPrefix(Space.Empty)), identifier.Type);
        }

        private static Identifier Name(string name) =>
            new(Tree.RandomId(), Space.Empty, Markers.Empty, [], name, null, null);
    }

    /// <summary>What the names mean where a template is applied.</summary>
    private sealed class Site
    {
        private readonly IReadOnlyDictionary<string, string> _dependencies;
        private readonly FileNames _names;
        private readonly HashSet<string> _imported;
        private readonly HashSet<string> _importedByAnyBranch;
        private readonly HashSet<(string Name, string? Target)> _aliases;
        private readonly IReadOnlyList<(string Name, string Type)> _pending;
        private readonly string _enclosingNamespace;
        private readonly List<JavaType.FullyQualified?> _enclosingTypes;

        internal bool CanAddUsing { get; }

        internal Site(CompilationUnit cu, Cursor cursor, IReadOnlyDictionary<string, string> dependencies,
            IReadOnlyList<string> pending)
        {
            _dependencies = dependencies;
            _pending = pending.Where(type => type.Contains('.'))
                .Select(type => (TypeUtils.WithoutArity(type[(type.LastIndexOf('.') + 1)..]), type)).ToList();
            var enclosing = cursor.PathToRoot().Select(c => c.Value).OfType<NamespaceDeclaration>().Reverse().ToList();
            _enclosingNamespace = string.Join(".", enclosing.Select(ns => AddUsing.QualifiedNameOf(ns.Name.Element)));
            // The file itself carries the marker, and a branch of an #if around the cursor doesn't
            var file = cursor.PathToRoot().Prepend(cursor).Select(c => c.Value).OfType<CompilationUnit>().Last();
            var globalUsings = file.Markers.FindFirst<DotNetProject>()?.GlobalUsings ?? [];
            // The result is compiled in every branch, so a name has to mean the same in all of them
            _names = FileNames.Of(file);
            CanAddUsing = !AddUsing<int>.HasNoPlaceForUsing(file);
            _enclosingTypes = cursor.PathToRoot().Select(c => c.Value).OfType<ClassDeclaration>()
                .Select(declaration => (JavaType.FullyQualified?)declaration.Type).ToList();
            var branches = file.Members is [{ Element: ConditionalDirective directive }]
                ? directive.Branches.Select(branch => branch.Element).ToList()
                : [cu];
            _imported =
            [
                .. AddUsing.PlainUsings(cu.Usings),
                .. enclosing.SelectMany(ns => AddUsing.PlainUsings(ns.Usings)),
                .. globalUsings.Where(name => !name.Contains(' '))
            ];
            _importedByAnyBranch =
            [
                .. _imported,
                .. branches.SelectMany(branch => AddUsing.PlainUsings(branch.Usings)),
                .. _pending.Select(added => added.Type[..added.Type.LastIndexOf('.')])
            ];
            _aliases =
            [
                .. branches.Select(branch => branch.Usings).Concat(enclosing.Select(ns => ns.Usings))
                    .SelectMany(usings => usings).Select(padded => padded.Element).OfType<UsingDirective>()
                    .Where(directive => directive.Alias != null)
                    .Select(directive => (directive.Alias!.Element.SimpleName,
                        AddUsing.QualifiedNameOf(directive.NamespaceOrType))),
                .. globalUsings.Select(text => text.Split(" = ")).Where(parts => parts.Length == 2)
                    .Select(parts => (parts[0], (string?)parts[1]))
            ];
        }

        internal bool Sees(string ns) =>
            _imported.Contains(ns) || (_enclosingNamespace + ".").StartsWith(ns + ".", StringComparison.Ordinal);

        internal bool HasOtherMeaning(string name, string type, bool isAttribute)
        {
            if (_names.HasOtherMeaning(name, type, isAttribute) || IsOtherAlias(name, type, isAttribute))
            {
                return true;
            }
            var (ns, typeName) = (type[..type.LastIndexOf('.')], type[(type.LastIndexOf('.') + 1)..]);
            return _pending.Any(added => added.Name == TypeUtils.WithoutArity(typeName) &&
                                         AddUsing.IsOtherTypeOfSameArity(added.Type, type)) ||
                   !_names.Unqualified.Contains((name, type)) &&
                   _importedByAnyBranch.Any(other => other != ns && Defines(other, typeName));
        }

        /// <summary>Whether an enclosing type has or inherits a member of the name. One that has the type itself, as in
        /// <c>Color Color</c>, leaves the name usable for the type.</summary>
        internal bool HasMember(string name, string type) => _enclosingTypes.Any(enclosing =>
        {
            for (var current = ClassOf(enclosing); current != null; current = ClassOf(current.Supertype))
            {
                if (current.Methods?.Any(method => method.Name == name) == true ||
                    current.Members?.Any(member => member.Name == name && !TypeUtils.IsOfClassType(member.Type, type)) == true)
                {
                    return true;
                }
            }
            return false;
        });

        private static JavaType.Class? ClassOf(JavaType? type) =>
            type is JavaType.Parameterized parameterized ? ClassOf(parameterized.Type) : type as JavaType.Class;

        /// <summary>A generic name never refers to an alias, as those have no type parameters.</summary>
        private bool IsOtherAlias(string name, string type, bool isAttribute) =>
            !type.Contains('`') && _aliases.Any(alias =>
                (alias.Name == name || isAttribute && alias.Name == name + "Attribute") && alias.Target != type);

        /// <summary>Whether <paramref name="ns"/> has a type of a name the file uses for another type.</summary>
        internal bool WouldBecomeAmbiguous(string ns) => _names.Unqualified.Concat(_pending).Any(use =>
        {
            var dot = use.Type.LastIndexOf('.');
            var simpleName = TypeUtils.WithoutArity(use.Type[(dot + 1)..]);
            return (dot < 0 || use.Type[..dot] != ns) &&
                   (simpleName == use.Name || simpleName == use.Name + "Attribute") &&
                   Defines(ns, use.Type[(dot + 1)..]);
        });

        private bool Defines(string ns, string typeName) =>
            DependencyWorkspace.DefinesType(ns + "." + typeName, _dependencies);
    }

    /// <summary>The names a file uses, with what each of them means.</summary>
    private sealed class FileNames : CSharpVisitor<int>
    {
        // Every template applied to a file looks at the same names
        private static readonly ConditionalWeakTable<CompilationUnit, FileNames> Cache = [];

        private readonly HashSet<(string Name, string Type)> _all = [];

        // Only one #if branch has types, so the others may declare a type that it doesn't show
        private readonly HashSet<string> _declaredWithType = [], _declaredWithoutType = [];

        internal HashSet<(string Name, string Type)> Unqualified { get; } = [];

        internal static FileNames Of(CompilationUnit cu) => Cache.GetValue(cu, static cu =>
        {
            var names = new FileNames();
            names.Visit(cu, 0);
            return names;
        });

        internal bool HasOtherMeaning(string name, string type, bool isAttribute) =>
            IsDeclaredWithoutType(isAttribute ? name + "Attribute" : name) || (isAttribute
            // An attribute's short name only competes with other attributes
            ? _all.Any(use => (use.Name == name || use.Name == name + "Attribute") && use.Type != type &&
                              use.Type.EndsWith("Attribute", StringComparison.Ordinal))
            : _all.Any(use => use.Name == name && AddUsing.IsOtherTypeOfSameArity(use.Type, type)));

        private bool IsDeclaredWithoutType(string name) =>
            _declaredWithoutType.Contains(name) && !_declaredWithType.Contains(name);

        public override J VisitUsingDirective(UsingDirective directive, int p) => directive;

        public override J VisitClassDeclaration(ClassDeclaration declaration, int p)
        {
            (declaration.Type == null ? _declaredWithoutType : _declaredWithType).Add(declaration.Name.SimpleName);
            Add(declaration.Name.SimpleName, declaration.Type, false);
            return base.VisitClassDeclaration(declaration, p);
        }

        public override J VisitIdentifier(Identifier identifier, int p)
        {
            Add(identifier.SimpleName, identifier.Type,
                Cursor.ParentTree.Value is FieldAccess parent && ReferenceEquals(parent.Name.Element, identifier));
            return identifier;
        }

        private void Add(string name, JavaType? type, bool qualified)
        {
            if (TypeUtils.GetFullyQualifiedName(type) is not { Length: > 0 } resolved)
            {
                return;
            }
            _all.Add((name, resolved));
            if (!qualified)
            {
                Unqualified.Add((name, resolved));
            }
        }
    }
}
