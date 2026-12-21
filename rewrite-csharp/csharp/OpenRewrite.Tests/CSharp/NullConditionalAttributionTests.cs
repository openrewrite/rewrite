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
/// A member that <c>?.</c> or <c>?[]</c> reaches carries the type a plain member access gives it.
/// </summary>
public class NullConditionalAttributionTests
{
    private const string Source = """
        using System.Collections.Generic;
        class Item
        {
            public string Name { get; set; } = "";
            public Item? Next;
            public int[] Values = [];
            public List<string> Tags { get; } = new();
            public string Describe(int n) => Name;
            public T Get<T>() => default!;
        }
        class Use
        {
            void M(Item? item)
            {
                var a = item?.Name;
                var b = item?.Describe(1);
                var c = item?.Next?.Name;
                var d = item?.Describe(1).Length;
                var e = item?.Values[0];
                var f = item?.Tags.Count;
                var g = item?.Get<int>();
                var h = item?.Describe(2)?.ToUpper();
                var i = item?.Values?[1];
                var j = item?.Next?.Describe(3);
            }
        }
        """;

    [Fact]
    public async Task MembersReachedByNullConditionalAccessAreAttributed()
    {
        var cu = await ParseAsync(Source);
        var use = Assert.IsType<ClassDeclaration>(cu.Members[1].Element);
        var method = Assert.IsType<MethodDeclaration>(use.Body.Statements[0].Element);

        var invocations = new List<MethodInvocation>();
        var accesses = new List<FieldAccess>();
        var elements = new List<ArrayAccess>();
        new Collector(j =>
        {
            switch (j)
            {
                case MethodInvocation mi: invocations.Add(mi); break;
                case FieldAccess fa: accesses.Add(fa); break;
                case ArrayAccess aa: elements.Add(aa); break;
            }
        }).Visit(method.Body!, 0);

        Assert.Equal(6, invocations.Count);
        Assert.All(invocations, mi =>
        {
            Assert.NotNull(mi.MethodType);
            Assert.Same(mi.MethodType, mi.Name.Type);
        });
        Assert.Equal(9, accesses.Count);
        Assert.All(accesses, fa =>
        {
            Assert.NotNull(fa.Type);
            Assert.NotNull(fa.Name.Element.FieldType);
            Assert.Same(fa.Type, fa.Name.Element.Type);
        });
        Assert.Equal(2, elements.Count);
        Assert.All(elements, aa => Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int), aa.Type));

        // The same method and property types as the declarations and a plain access.
        var item = Assert.IsType<ClassDeclaration>(cu.Members[0].Element);
        var describe = item.Body.Statements.Select(s => s.Element).OfType<MethodDeclaration>()
            .Single(m => m.Name.SimpleName == "Describe").MethodType;
        Assert.Same(describe, invocations.First(mi => mi.Name.SimpleName == "Describe").MethodType);
        var name = Assert.IsType<JavaType.Variable>(accesses.First(fa => fa.Name.Element.SimpleName == "Name").Name.Element.FieldType);
        Assert.Equal("Name", name.Name);
        Assert.Same(item.Type, name.Owner);
        Assert.Equal("Get", invocations.Single(mi => mi.Name.SimpleName == "Get").MethodType!.Name);
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int),
            invocations.Single(mi => mi.Name.SimpleName == "Get").MethodType!.ReturnType);
    }

    private static async Task<CompilationUnit> ParseAsync(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("NullConditional", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary,
                nullableContextOptions: NullableContextOptions.Enable));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        return cu;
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
