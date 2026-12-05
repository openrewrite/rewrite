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
using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text.Json;
using System.Text.Json.Serialization;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Xunit;

namespace OpenRewrite.Tests.Conformance;

/// <summary>
/// Records every answer Roslyn gives about each source in the relation conformance corpus, so the
/// goldens the Java side reads are the compiler's answers rather than anyone's expectation of them.
/// <para>
/// Each source declares a <c>Probe</c> class whose fields are the declarations the relation is
/// asked over. A source states no question of its own: every pair is compared, in both directions
/// for convertibility, so a model that cannot see a distinction the source contains has no way to
/// agree by coincidence on the one pair someone thought to check.
/// </para>
/// <para>
/// Set <c>UPDATE_GOLDENS=1</c> to write the goldens; without it a golden that no longer matches
/// what the compiler says fails here, so neither side can drift from the other.
/// </para>
/// </summary>
public class RelationConformanceTests
{
    private const string AbsentMember = "AbsentMember";

    private sealed record RelationFacts
    {
        [JsonPropertyName("feature")] public string Feature { get; init; } = "";
        [JsonPropertyName("declarations")] public List<string> Declarations { get; init; } = new();
        [JsonPropertyName("members")] public List<string> Members { get; init; } = new();
        [JsonPropertyName("identical")] public SortedDictionary<string, bool> Identical { get; init; } = new();
        [JsonPropertyName("nullAssignable")] public SortedDictionary<string, bool> NullAssignable { get; init; } = new();
        [JsonPropertyName("assignable")] public SortedDictionary<string, bool> Assignable { get; init; } = new();
        [JsonPropertyName("resolves")] public SortedDictionary<string, string> Resolves { get; init; } = new();
        [JsonPropertyName("locals")] public SortedDictionary<string, string> Locals { get; init; } = new();

        /// <summary>
        /// Each declaration's kind, arity and nullable annotation in C#'s own vocabulary, so that a
        /// type the model recorded as something else is separable from a rule the model applied
        /// wrongly to a type it recorded correctly. Stated in C#'s terms rather than pre-mapped to
        /// the model's, since a kind the model has no node for must register as a difference.
        /// </summary>
        [JsonPropertyName("shapes")] public SortedDictionary<string, string> Shapes { get; init; } = new();

        /// <summary>
        /// The fully qualified name roslyn gives each declaration's type, which is what a recipe
        /// author writes into a TypeMatcher after reading the source rather than the model.
        /// </summary>
        [JsonPropertyName("names")] public SortedDictionary<string, string> Names { get; init; } = new();

        /// <summary>
        /// What each declaration's type holds — a type argument, an array's element — named by a
        /// declaration identical to it rather than written out, so the comparison stays off the
        /// notation each side writes types in. A shape says a kind and an arity and nothing about
        /// contents, so without this a List&lt;string&gt; stored as a List&lt;object&gt; agrees.
        /// </summary>
        [JsonPropertyName("components")] public SortedDictionary<string, List<string>> Components { get; init; } = new();
    }

    private static readonly JsonSerializerOptions Json = new()
    {
        WriteIndented = true,
        Encoder = System.Text.Encodings.Web.JavaScriptEncoder.UnsafeRelaxedJsonEscaping
    };

    public static IEnumerable<object[]> Corpus()
    {
        return Directory.EnumerateFiles(CorpusDirectory(), "*.cs")
            .OrderBy(path => path)
            .Select(path => new object[] { Path.GetFileNameWithoutExtension(path) });
    }

    [Theory]
    [MemberData(nameof(Corpus))]
    public void TheCompilerAnswersAreRecorded(string caseName)
    {
        string directory = CorpusDirectory();
        string sourcePath = Path.Combine(directory, caseName + ".cs");
        string goldenPath = Path.Combine(directory, caseName + ".json");
        string source = File.ReadAllText(sourcePath);

        string feature = caseName;
        if (File.Exists(goldenPath))
        {
            var prior = JsonSerializer.Deserialize<RelationFacts>(File.ReadAllText(goldenPath), Json);
            if (!string.IsNullOrEmpty(prior?.Feature))
            {
                feature = prior!.Feature;
            }
        }

        RelationFacts actual = FactsOf(source, caseName + ".cs", feature);

        if (Environment.GetEnvironmentVariable("UPDATE_GOLDENS") is { Length: > 0 })
        {
            // Newlines are normalised: the serializer writes Environment.NewLine, which would make a
            // golden written on Windows differ from the same golden written anywhere else, and the
            // Java side reads the same file.
            string encoded = JsonSerializer.Serialize(actual, Json).ReplaceLineEndings("\n");
            File.WriteAllText(goldenPath, encoded + "\n");
            return;
        }

        Assert.True(File.Exists(goldenPath),
            $"{caseName}.json is missing; run with UPDATE_GOLDENS=1 to write it");
        var expected = JsonSerializer.Deserialize<RelationFacts>(File.ReadAllText(goldenPath), Json);
        Assert.NotNull(expected);
        Assert.Equal(expected!.Declarations, actual.Declarations);
        Assert.Equal(expected.Members, actual.Members);
        Assert.Equal(expected.Identical, actual.Identical);
        Assert.Equal(expected.NullAssignable, actual.NullAssignable);
        Assert.Equal(expected.Assignable, actual.Assignable);
        Assert.Equal(expected.Resolves, actual.Resolves);
        Assert.Equal(expected.Locals, actual.Locals);
        Assert.Equal(expected.Shapes, actual.Shapes);
        Assert.Equal(expected.Names, actual.Names);
        Assert.Equal(expected.Components, actual.Components);
    }

    private static RelationFacts FactsOf(string source, string fileName, string feature)
    {
        var tree = CSharpSyntaxTree.ParseText(source, path: fileName);
        // The options a parse of a loose source gets: every compilation the parser builds passes
        // only an OutputKind, so nullableContextOptions is its default, Disable. Asking the
        // compiler with it enabled while the model parsed with it disabled would report a
        // configuration mismatch as a difference in the model — with it disabled C# itself admits
        // null into a string, so the model answering that would be right rather than wrong. A
        // source's own `#nullable enable` still applies, and both sides honour it.
        //
        // Whether a parse can be told the project's nullable context is a separate question, and
        // one SolutionParser answers for a real project through MSBuild.
        var compilation = CSharpCompilation.Create("conformance",
            new[] { tree },
            RoslynOracleSpikeTests.Net10References(),
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                allowUnsafe: true));
        var model = compilation.GetSemanticModel(tree);

        var probe = compilation.GetTypeByMetadataName("Probe");
        Assert.NotNull(probe);

        var declared = new SortedDictionary<string, ITypeSymbol>(StringComparer.Ordinal);
        foreach (var field in probe!.GetMembers().OfType<IFieldSymbol>())
        {
            if (!field.IsImplicitlyDeclared)
            {
                declared[field.Name] = field.Type;
            }
        }

        // Every name the source declares as a member of anything, so a selector on any declaration
        // is asked about every one of them, plus one the source never declares.
        var members = new SortedSet<string>(StringComparer.Ordinal) { AbsentMember };
        foreach (var node in tree.GetRoot().DescendantNodes().OfType<MemberDeclarationSyntax>())
        {
            if (model.GetDeclaredSymbol(node) is { } symbol && symbol.CanBeReferencedByName)
            {
                members.Add(symbol.Name);
            }
        }

        // A source that does not compile produces answers about errors rather than about types,
        // and an unresolvable name is reported by roslyn as an error type with an arity and by the
        // model as Unknown — a divergence that says nothing about either. A missing using directive
        // in this corpus was read as the model failing to represent a nested generic before this
        // assertion existed.
        var errors = compilation.GetDiagnostics()
            .Where(d => d.Severity == DiagnosticSeverity.Error)
            .Select(d => d.GetMessage() + " at " + d.Location.GetLineSpan().StartLinePosition)
            .ToList();
        Assert.True(errors.Count == 0,
            $"{feature} must compile, so the questions asked of it are about types and not about " +
            $"errors:{Environment.NewLine}  {string.Join(Environment.NewLine + "  ", errors)}");

        var facts = new RelationFacts
        {
            Feature = feature,
            Declarations = declared.Keys.ToList(),
            Members = members.ToList(),
            Locals = LocalsOf(model, declared),
            Shapes = ShapesOf(declared),
            Names = NamesOf(declared),
            Components = ComponentsOf(declared)
        };

        var acceptsNull = NullAcceptance(compilation, source, declared);
        foreach (var (name, type) in declared)
        {
            facts.NullAssignable[name] = acceptsNull[name];
            foreach (var member in facts.Members)
            {
                facts.Resolves[name + "." + member] = OwnerOfMemberNamed(type, member);
            }
        }

        foreach (var (left, leftType) in declared)
        {
            foreach (var (right, rightType) in declared)
            {
                int order = StringComparer.Ordinal.Compare(left, right);
                if (order < 0)
                {
                    // Nullability is part of what the compiler tracks, so identity includes it;
                    // the default comparer would hold `string` and `string?` to be one type.
                    facts.Identical[left + "|" + right] =
                        SymbolEqualityComparer.IncludeNullability.Equals(leftType, rightType);
                }
                if (order != 0)
                {
                    facts.Assignable[left + "->" + right] =
                        compilation.ClassifyConversion(leftType, rightType).IsImplicit;
                }
            }
        }

        return facts;
    }

    /// <summary>
    /// Whether the compiler accepts <c>null</c> as a value of each declaration's type, asked by
    /// compiling the assignment and reading the diagnostics rather than by classifying a
    /// conversion. A nullable reference annotation does not change what converts — null converts
    /// implicitly to any reference type, as it does on the CLR — it changes what the compiler
    /// reports, so a conversion classification would say every reference type accepts null and
    /// miss the guarantee C# actually offers under <c>#nullable enable</c>.
    /// </summary>
    private static readonly SymbolDisplayFormat QualifiedName = new(
        globalNamespaceStyle: SymbolDisplayGlobalNamespaceStyle.Omitted,
        typeQualificationStyle: SymbolDisplayTypeQualificationStyle.NameAndContainingTypesAndNamespaces);

    private static SortedDictionary<string, List<string>> ComponentsOf(
        SortedDictionary<string, ITypeSymbol> declared)
    {
        var components = new SortedDictionary<string, List<string>>();
        foreach (var (name, type) in declared)
        {
            var parts = type switch
            {
                IArrayTypeSymbol array => new List<ITypeSymbol> { array.ElementType },
                INamedTypeSymbol named when named.TypeArguments.Length > 0 =>
                    named.TypeArguments.ToList(),
                _ => new List<ITypeSymbol>()
            };
            if (parts.Count == 0)
            {
                continue;
            }
            // A component no declaration names is the empty string: the consumer skips it rather
            // than guessing, since there is nothing to compare it against.
            components[name] = parts
                .Select(part => declared.FirstOrDefault(pair =>
                    SymbolEqualityComparer.IncludeNullability.Equals(part, pair.Value)).Key ?? "")
                .ToList();
        }
        return components;
    }

    private static SortedDictionary<string, string> NamesOf(
        SortedDictionary<string, ITypeSymbol> declared)
    {
        var names = new SortedDictionary<string, string>();
        foreach (var (name, type) in declared)
        {
            // The unbound definition, so a generic type is named without its arguments, which is
            // what a pattern spells.
            var symbol = type is INamedTypeSymbol named ? named.OriginalDefinition : type;
            // A tuple's display string is "(T1, T2)", which is not a name a pattern can spell.
            if (symbol is IArrayTypeSymbol or IPointerTypeSymbol or ITypeParameterSymbol ||
                (symbol is INamedTypeSymbol tuple && tuple.IsTupleType))
            {
                continue;
            }
            names[name] = symbol.ToDisplayString(QualifiedName);
        }
        return names;
    }

    private static SortedDictionary<string, string> ShapesOf(
        SortedDictionary<string, ITypeSymbol> declared)
    {
        var shapes = new SortedDictionary<string, string>();
        foreach (var (name, type) in declared)
        {
            shapes[name] = ShapeOf(type);
        }
        return shapes;
    }

    private static string ShapeOf(ITypeSymbol type)
    {
        // A nullable annotation belongs in the shape because it decides which values the type
        // admits, and the model has no slot for it — saying so is the point rather than a nuisance.
        var nullable = type.NullableAnnotation == NullableAnnotation.Annotated ? "?" : "";
        var kind = type switch
        {
            IArrayTypeSymbol => "array",
            IPointerTypeSymbol => "pointer",
            ITypeParameterSymbol => "type-parameter",
            IDynamicTypeSymbol => "dynamic",
            INamedTypeSymbol named when named.IsTupleType => $"tuple/{named.TupleElements.Length}",
            INamedTypeSymbol named when named.TypeArguments.Length > 0 =>
                $"parameterized/{named.TypeArguments.Length}",
            INamedTypeSymbol named => named.TypeKind switch
            {
                TypeKind.Enum => "enum",
                TypeKind.Interface => "interface",
                TypeKind.Delegate => "delegate",
                // A struct is a struct whether or not it is a special type. System.Int32
                // derives from System.ValueType and System.Object and has members, and C#
                // has no primitives at all. Reporting one here would be Java's split
                // written into the oracle, which would hide the difference being measured.
                TypeKind.Struct => "struct",
                _ => "class"
            },
            _ => "other"
        };
        return kind + nullable;
    }

    /// <summary>
    /// The type of every binding inside a method body, named by a declaration it is identical to
    /// rather than written out, so the fact compares types and not the notation each side prints
    /// them in. A field cannot be <c>var</c>, so an inferred narrowing is observable only on a
    /// local: <c>anything is string s</c> gives <c>s</c> the type string where the field it came
    /// from is object, and no field declaration can record that. A name bound more than once is
    /// dropped, since a model reached by name cannot tell those apart.
    /// </summary>
    private static SortedDictionary<string, string> LocalsOf(
        SemanticModel model, SortedDictionary<string, ITypeSymbol> declared)
    {
        var bound = new Dictionary<string, ITypeSymbol>();
        var repeated = new HashSet<string>();

        void Record(string name, ITypeSymbol? type)
        {
            if (type is null || name == "_")
            {
                return;
            }
            if (!bound.TryAdd(name, type))
            {
                repeated.Add(name);
            }
        }

        var root = model.SyntaxTree.GetRoot();
        foreach (var node in root.DescendantNodes())
        {
            switch (node)
            {
                case VariableDeclaratorSyntax declarator
                    when model.GetDeclaredSymbol(declarator) is ILocalSymbol local:
                    Record(local.Name, local.Type);
                    break;
                case SingleVariableDesignationSyntax designation
                    when model.GetDeclaredSymbol(designation) is ILocalSymbol pattern:
                    Record(pattern.Name, pattern.Type);
                    break;
            }
        }

        var locals = new SortedDictionary<string, string>();
        foreach (var (name, type) in bound)
        {
            if (repeated.Contains(name))
            {
                continue;
            }
            foreach (var declaration in declared.Keys)
            {
                if (SymbolEqualityComparer.IncludeNullability.Equals(type, declared[declaration]))
                {
                    locals[name] = declaration;
                    break;
                }
            }
        }
        return locals;
    }

    private static Dictionary<string, bool> NullAcceptance(
        CSharpCompilation compilation, string source, SortedDictionary<string, ITypeSymbol> declared)
    {
        var names = declared.Keys.ToList();

        // The probe is appended to the source rather than compiled beside it, so that a
        // `#nullable` directive the source sets reaches the assignments: the directive applies
        // from where it appears to the end of its file, and a separate file would be checked
        // under the compilation's own context instead of the declaration's.
        var lines = new List<string>(source.TrimEnd('\n', '\r').Split('\n'))
        {
            "class NullProbe",
            "{",
            "    void Assign()",
            "    {"
        };
        int firstAssignment = lines.Count;
        lines.AddRange(names.Select((name, index) =>
            $"        {declared[name].ToDisplayString()} v{index} = null;"));
        lines.Add("    }");
        lines.Add("}");

        var probeTree = CSharpSyntaxTree.ParseText(string.Join("\n", lines), path: "NullProbe.cs");
        var withProbe = compilation.AddSyntaxTrees(probeTree);

        var refused = new HashSet<int>();
        foreach (var diagnostic in withProbe.GetSemanticModel(probeTree).GetDiagnostics())
        {
            // CS0037 cannot convert null to a non-nullable value type; CS8600 and CS8625 the
            // nullable reference analysis refusing it.
            if (diagnostic.Id is "CS0037" or "CS8600" or "CS8625")
            {
                refused.Add(diagnostic.Location.GetLineSpan().StartLinePosition.Line - firstAssignment);
            }
        }

        return names.Select((name, index) => (name, accepted: !refused.Contains(index)))
            .ToDictionary(pair => pair.name, pair => pair.accepted);
    }

    /// <summary>
    /// The type declaring the member of this name reachable on <paramref name="type"/>, or the empty
    /// string when none is. The search is by name alone: a selector in C# can name an overload set,
    /// and which overload applies is a question about a call rather than about the type.
    /// </summary>
    private static string OwnerOfMemberNamed(ITypeSymbol type, string member)
    {
        for (ITypeSymbol? current = type; current is not null; current = current.BaseType)
        {
            foreach (var candidate in current.GetMembers(member))
            {
                if (candidate.CanBeReferencedByName)
                {
                    return candidate.ContainingType is { } owner
                        ? owner.OriginalDefinition.ToDisplayString(QualifiedName)
                        : "";
                }
            }
        }
        foreach (var each in type.AllInterfaces)
        {
            foreach (var candidate in each.GetMembers(member))
            {
                if (candidate.CanBeReferencedByName)
                {
                    return candidate.ContainingType is { } owner
                        ? owner.OriginalDefinition.ToDisplayString(QualifiedName)
                        : "";
                }
            }
        }
        return "";
    }

    /// <summary>
    /// The corpus the Java side also reads, found by walking up from the test assembly rather than
    /// assuming a working directory.
    /// </summary>
    private static string CorpusDirectory()
    {
        var directory = new DirectoryInfo(AppContext.BaseDirectory);
        while (directory is not null)
        {
            string candidate = Path.Combine(directory.FullName,
                "src", "test", "resources", "testdata", "relation-conformance");
            if (Directory.Exists(candidate))
            {
                return candidate;
            }
            directory = directory.Parent;
        }
        throw new DirectoryNotFoundException(
            "no src/test/resources/testdata/relation-conformance above " + AppContext.BaseDirectory);
    }
}
