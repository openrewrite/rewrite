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
using System.Collections.Generic;
using System.Linq;
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using Xunit;

namespace OpenRewrite.Tests.Conformance;

/// <summary>
/// Whether Roslyn can be asked the questions a conformance corpus needs, before a corpus is built
/// on it. <c>ClassifyConversion</c> answers assignability and <c>SymbolEqualityComparer</c> answers
/// identity, both public API, so a C# test can record what the compiler says for the Java side to
/// compare the type model against.
/// </summary>
public class RoslynOracleSpikeTests
{
    private const string Source = """
        class Probe
        {
            int value;
            long widened;
            string text;
            int? nullableValue;
            string? nullableText;
            object anObject;
        }
        """;

    [Fact]
    public void TheCompilerAnswersConversionAndIdentity()
    {
        var tree = CSharpSyntaxTree.ParseText(Source);
        var compilation = CSharpCompilation.Create("conformance",
            new[] { tree },
            Net10References(),
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                nullableContextOptions: NullableContextOptions.Enable));

        var probe = compilation.GetTypeByMetadataName("Probe");
        Assert.NotNull(probe);

        Dictionary<string, ITypeSymbol> fields = probe!.GetMembers()
            .OfType<IFieldSymbol>()
            .ToDictionary(field => field.Name, field => field.Type);

        Assert.Contains("value", fields.Keys);
        Assert.Contains("nullableValue", fields.Keys);

        // int widens to long implicitly, and does not narrow back.
        Assert.True(compilation.ClassifyConversion(fields["value"], fields["widened"]).IsImplicit);
        Assert.False(compilation.ClassifyConversion(fields["widened"], fields["value"]).IsImplicit);

        // A value type and its nullable form are different types, and only one direction converts.
        Assert.False(SymbolEqualityComparer.Default.Equals(fields["value"], fields["nullableValue"]));
        Assert.True(compilation.ClassifyConversion(fields["value"], fields["nullableValue"]).IsImplicit);
        Assert.False(compilation.ClassifyConversion(fields["nullableValue"], fields["value"]).IsImplicit);

        // Everything converts to object; nothing converts back from it implicitly.
        Assert.True(compilation.ClassifyConversion(fields["text"], fields["anObject"]).IsImplicit);
        Assert.False(compilation.ClassifyConversion(fields["anObject"], fields["text"]).IsImplicit);

        // A nullable reference type is the same type as its non-null form to the comparer's default,
        // and differs only in annotation — which is what the model has no slot for.
        Assert.True(SymbolEqualityComparer.Default.Equals(fields["text"], fields["nullableText"]));
        Assert.False(SymbolEqualityComparer.IncludeNullability.Equals(fields["text"], fields["nullableText"]));
    }

    /// <summary>
    /// Every assembly the running framework loaded, which is the simplest way to give a compilation
    /// the references it needs without naming a reference pack.
    /// </summary>
    internal static IEnumerable<MetadataReference> Net10References()
    {
        return System.AppDomain.CurrentDomain.GetAssemblies()
            .Where(assembly => !assembly.IsDynamic && !string.IsNullOrEmpty(assembly.Location))
            .Select(assembly => (MetadataReference)MetadataReference.CreateFromFile(assembly.Location));
    }
}
