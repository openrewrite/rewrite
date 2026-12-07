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
/// The members of a C# 14 extension block are named as the static methods that implement them in the enclosing
/// class: declared there, with the receiver as their first parameter, as a classic extension method is.
/// </summary>
public class ExtensionBlockAttributionTests
{
    [Fact]
    public async Task MembersAreNamedAsTheirImplementationMethods()
    {
        const string source = """
            using System.Collections.Generic;
            interface IShape { double Area { get; } }
            static class ShapeExtensions
            {
                extension(IShape shape)
                {
                    public double Tripled => shape.Area * 3;
                    public bool IsLargerThan(IShape other) => shape.Area > other.Area;
                }

                extension<T>(IEnumerable<T> items) where T : IShape
                {
                    public T? Biggest(double floor) => default;
                }
            }
            class Use
            {
                bool Compare(IShape left, IShape right, List<IShape> all) =>
                    left.IsLargerThan(right) && left.Tripled > 0 && all.Biggest(1) != null;
            }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source, new CSharpParseOptions(LanguageVersion.Preview));
        var compilation = CSharpCompilation.Create("ExtensionBlocks", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                nullableContextOptions: NullableContextOptions.Enable));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));

        var extensions = Assert.IsType<ClassDeclaration>(cu.Members[1].Element);
        var blocks = extensions.Body.Statements.Select(s => Assert.IsType<ExtensionBlockDeclaration>(s.Element)).ToList();
        var tripled = Assert.IsType<PropertyDeclaration>(blocks[0].Body.Statements[0].Element);
        var isLargerThan = Assert.IsType<MethodDeclaration>(blocks[0].Body.Statements[1].Element);
        var biggest = Assert.IsType<MethodDeclaration>(blocks[1].Body.Statements[0].Element);

        // Declared by the static class, with the receiver as the first parameter.
        var declared = isLargerThan.MethodType!;
        Assert.Equal("IsLargerThan", declared.Name);
        Assert.Same(extensions.Type, declared.DeclaringType);
        Assert.Equal(["shape", "other"], declared.ParameterNames!);
        Assert.Same(declared, isLargerThan.Name.Type);
        var property = Assert.IsType<JavaType.Variable>(tripled.Name.FieldType);
        Assert.Same(extensions.Type, property.Owner);
        Assert.Equal(["items", "floor"], biggest.MethodType!.ParameterNames!);

        // A use names the same method as the declaration, constructed with its type arguments when it is generic.
        var calls = new List<MethodInvocation>();
        var accesses = new List<FieldAccess>();
        new Collector(j =>
        {
            if (j is MethodInvocation mi) calls.Add(mi);
            if (j is FieldAccess { Name.Element.SimpleName: "Tripled" } fa) accesses.Add(fa);
        }).Visit(cu.Members[2].Element, 0);
        Assert.Same(declared, calls.Single(c => c.Name.SimpleName == "IsLargerThan").MethodType);
        Assert.Same(property, accesses.Single().Name.Element.FieldType);
        var constructed = calls.Single(c => c.Name.SimpleName == "Biggest").MethodType!;
        Assert.Same(extensions.Type, constructed.DeclaringType);
        Assert.Equal(["System.Collections.Generic.IEnumerable`1", "double"],
            constructed.ParameterTypes!.Select(t => t is JavaType.Primitive p ? p.Keyword : TypeUtils.GetFullyQualifiedName(t)));
        Assert.Equal("IShape", TypeUtils.GetFullyQualifiedName(
            Assert.IsType<JavaType.Parameterized>(constructed.ParameterTypes![0]).TypeParameters![0]));
    }

    private sealed class Collector(Action<J> collect) : CSharpVisitor<int>
    {
        public override J? PreVisit(J tree, int p)
        {
            collect(tree);
            return tree;
        }
    }
}
