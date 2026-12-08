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
using System.Linq;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Microsoft.CodeAnalysis.CSharp.Syntax;
using Xunit;

namespace OpenRewrite.Tests.Conformance;

/// <summary>
/// What roslyn reports for a partial type split across files when one half guards a member behind
/// <c>#if</c>. This is the oracle for the cross-file case the relation corpus cannot state, since a
/// case there is one file by construction.
/// <para>
/// Two things are established. Roslyn binds one symbol per compilation, so the member set does not
/// depend on which file the question is asked through — a model that answers differently per file is
/// answering something roslyn never asks. And the member set does depend on the preprocessor
/// configuration, so there are two correct answers here and a shared model has to pick one.
/// </para>
/// </summary>
public class PartialGuardOracleTests
{
    private const string HandWritten = """
        partial class Widget
        {
            public int Always;
        #if FEATURE
            public string Guarded;
        #endif
        }
        """;

    private const string Generated = """
        partial class Widget { public int Generated; }
        """;

    /// <summary>
    /// The guard inactive, which is how a loose parse with no symbols defined sees it.
    /// </summary>
    [Fact]
    public void WithNoSymbolsDefinedTheGuardedMemberIsNotAMember()
    {
        Assert.Equal(new[] { "Always", "Generated" }, MembersOfWidget());
    }

    /// <summary>
    /// The guard active, which is the answer a build defining the symbol gets.
    /// </summary>
    [Fact]
    public void WithTheSymbolDefinedTheGuardedMemberIsAMember()
    {
        Assert.Equal(new[] { "Always", "Generated", "Guarded" }, MembersOfWidget("FEATURE"));
    }

    /// <summary>
    /// Asked through either file, under either configuration, roslyn answers the same. This is the
    /// invariant the model breaks: it holds one member set for the hand-written half and another for
    /// the generated half in a single parse.
    /// </summary>
    [Theory]
    [InlineData()]
    [InlineData("FEATURE")]
    public void TheAnswerDoesNotDependOnWhichFileAsks(params string[] symbols)
    {
        var (compilation, trees) = Compile(symbols);
        var perFile = trees.Select(tree =>
        {
            var declaration = tree.GetRoot().DescendantNodes()
                .OfType<ClassDeclarationSyntax>().First();
            var symbol = compilation.GetSemanticModel(tree).GetDeclaredSymbol(declaration)!;
            return FieldNames(symbol);
        }).ToList();

        Assert.Equal(perFile[0], perFile[1]);
        Assert.Equal(MembersOfWidget(symbols), perFile[0]);
    }

    private static string[] MembersOfWidget(params string[] symbols)
    {
        var (compilation, _) = Compile(symbols);
        return FieldNames(compilation.GetTypeByMetadataName("Widget")!);
    }

    private static string[] FieldNames(INamespaceOrTypeSymbol type) =>
        type.GetMembers()
            .OfType<IFieldSymbol>()
            .Where(field => !field.IsImplicitlyDeclared)
            .Select(field => field.Name)
            .OrderBy(name => name)
            .ToArray();

    private static (CSharpCompilation, SyntaxTree[]) Compile(params string[] symbols)
    {
        var options = CSharpParseOptions.Default.WithPreprocessorSymbols(symbols);
        var trees = new[]
        {
            CSharpSyntaxTree.ParseText(HandWritten, options, path: "Widget.cs"),
            CSharpSyntaxTree.ParseText(Generated, options, path: "Widget.g.cs")
        };
        var compilation = CSharpCompilation.Create("partial-guard-oracle", trees,
            RoslynOracleSpikeTests.Net10References(),
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));

        Assert.Empty(compilation.GetDiagnostics()
            .Where(d => d.Severity == DiagnosticSeverity.Error));
        return (compilation, trees);
    }
}
