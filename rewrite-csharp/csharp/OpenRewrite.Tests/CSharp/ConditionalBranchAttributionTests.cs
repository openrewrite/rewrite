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
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

/// <summary>
/// Of the branches of a file's <c>#if</c> directives, the semantic model attributes the first. That is the one the
/// build compiles, as the preprocessor symbols it parsed the file with select it.
/// </summary>
public class ConditionalBranchAttributionTests
{
    private const string Source = """
        #if !PURE_ECS
        using System;
        #endif
        public class Entity
        {
        #if PURE_ECS
            public int Id;
            public int Compare(Entity other) => Id.CompareTo(other.Id);
        #else
            public long Id;
            public int Compare(Entity other) => Id.CompareTo(other.Id);
        #endif
        }
        """;

    [Theory]
    [InlineData(new string[0], "long")]
    [InlineData(new[] { "PURE_ECS" }, "int")]
    [InlineData(new[] { "DEBUG", "TRACE" }, "long")]
    public async Task TheBranchTheBuildCompilesIsFirstAndAttributed(string[] buildSymbols, string idType)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(Source,
            CSharpParseOptions.Default.WithPreprocessorSymbols(buildSymbols));
        var compilation = CSharpCompilation.Create("Branches", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));

        var cu = new CSharpParser().Parse(Source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(Source, new CSharpPrinter<object>().Print(cu));

        var directive = Assert.IsType<ConditionalDirective>(Assert.Single(cu.Members).Element);
        var first = directive.Branches[0].Element;
        var entity = first.Members.Select(m => m.Element).OfType<ClassDeclaration>().Single();
        var id = entity.Body.Statements.Select(s => s.Element).OfType<VariableDeclarations>().Single();
        Assert.Equal(idType, Assert.IsType<Primitive>(id.TypeExpression).Kind.ToString().ToLowerInvariant());
        var compare = entity.Body.Statements.Select(s => s.Element).OfType<MethodDeclaration>().Single();
        Assert.NotNull(compare.MethodType);
        // The other branches are parsed without a semantic model.
        Assert.All(directive.Branches.Skip(1), b => Assert.Null(
            b.Element.Members.Select(m => m.Element).OfType<ClassDeclaration>().Single().Type));
    }

    [Fact]
    public void BuildPermutationHonorsTheFilesOwnDefines()
    {
        const string source = """
            #define LOCAL
            #if LOCAL && RELEASE
            class A { }
            #elif LOCAL
            class B { }
            #endif
            """;
        var symbols = PreprocessorSourceTransformer.ExtractSymbols(source);
        var permutations = PreprocessorSourceTransformer.GenerateUniquePermutations(source, symbols);

        PreprocessorSourceTransformer.PutBuildPermutationFirst(source, ["DEBUG"], symbols, null, permutations);

        // The file's own #define selects the #elif branch, as the compiler would.
        Assert.Contains("class B", permutations[0].CleanSource);
        Assert.DoesNotContain("class A", permutations[0].CleanSource);
        Assert.Equal(permutations.Count, permutations.Select(p => p.CleanSource).Distinct().Count());
    }
}
