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
    /// <param name="addUsing">Adds a using for the namespace of a type. The flag says whether to do so only if the file
    /// refers to the type by its short name.</param>
    internal static J Resolve(J template, Cursor cursor, IReadOnlyDictionary<string, string> dependencies,
        Action<string, bool> addUsing) =>
        cursor.FirstEnclosing<CompilationUnit>() is { } cu
            ? new Resolver(new Site(cu, cursor, dependencies), addUsing).VisitNonNull(template, 0)
            : template;

    private sealed class Resolver(Site site, Action<string, bool> addUsing) : CSharpVisitor<int>
    {
        public override J VisitMethodInvocation(MethodInvocation call, int p)
        {
            if (IsExtensionCall(call) && TypeUtils.GetFullyQualifiedName(call.MethodType!.DeclaringType) is { } type &&
                NamespaceOf(type) is { } ns && !site.Sees(ns))
            {
                addUsing(type, false);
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
            if (!site.HasOtherMeaning(identifier.SimpleName, type, isAttribute))
            {
                if (site.Sees(ns))
                {
                    return identifier;
                }
                if (!site.WouldBecomeAmbiguous(ns))
                {
                    addUsing(type, true);
                    return identifier;
                }
            }
            return Qualify(identifier, ns);
        }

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
        private readonly string _enclosingNamespace;

        internal Site(CompilationUnit cu, Cursor cursor, IReadOnlyDictionary<string, string> dependencies)
        {
            _dependencies = dependencies;
            _names = FileNames.Of(cu);
            var enclosing = cursor.PathToRoot().Select(c => c.Value).OfType<NamespaceDeclaration>().Reverse().ToList();
            _enclosingNamespace = string.Join(".", enclosing.Select(ns => AddUsing.QualifiedNameOf(ns.Name.Element)));
            // The file itself carries the marker, and a branch of an #if around the cursor doesn't
            var project = cursor.PathToRoot().Select(c => c.Value).OfType<CompilationUnit>().Last()
                .Markers.FindFirst<DotNetProject>();
            _imported =
            [
                .. AddUsing.PlainUsings(cu.Usings),
                .. enclosing.SelectMany(ns => AddUsing.PlainUsings(ns.Usings)),
                .. project?.GlobalUsings.Where(name => !name.Contains(' ')) ?? []
            ];
        }

        internal bool Sees(string ns) =>
            _imported.Contains(ns) || (_enclosingNamespace + ".").StartsWith(ns + ".", StringComparison.Ordinal);

        internal bool HasOtherMeaning(string name, string type, bool isAttribute)
        {
            if (_names.HasOtherMeaning(name, type, isAttribute))
            {
                return true;
            }
            var (ns, typeName) = (type[..type.LastIndexOf('.')], type[(type.LastIndexOf('.') + 1)..]);
            return !_names.Unqualified.Contains((name, type)) && _imported.Any(other => other != ns && Defines(other, typeName));
        }

        /// <summary>Whether <paramref name="ns"/> has a type of a name the file uses for another type.</summary>
        internal bool WouldBecomeAmbiguous(string ns) => _names.Unqualified.Any(use =>
        {
            var dot = use.Type.LastIndexOf('.');
            return (dot < 0 || use.Type[..dot] != ns) && TypeUtils.WithoutArity(use.Type[(dot + 1)..]) == use.Name &&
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

        internal HashSet<(string Name, string Type)> Unqualified { get; } = [];

        internal static FileNames Of(CompilationUnit cu) => Cache.GetValue(cu, static cu =>
        {
            var names = new FileNames();
            names.Visit(cu, 0);
            return names;
        });

        internal bool HasOtherMeaning(string name, string type, bool isAttribute) => isAttribute
            // An attribute's short name only competes with other attributes
            ? _all.Any(use => (use.Name == name || use.Name == name + "Attribute") && use.Type != type &&
                              use.Type.EndsWith("Attribute", StringComparison.Ordinal))
            : _all.Any(use => use.Name == name && AddUsing.IsOtherTypeOfSameArity(use.Type, type));

        public override J VisitUsingDirective(UsingDirective directive, int p) => directive;

        public override J VisitClassDeclaration(ClassDeclaration declaration, int p)
        {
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
