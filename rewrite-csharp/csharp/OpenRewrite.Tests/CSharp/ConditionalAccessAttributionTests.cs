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
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

public class ConditionalAccessAttributionTests
{
    private const string Declarations = """
        using System.Collections.Generic;
        using System.Linq;
        class Node
        {
            public bool Flag;
            public Node Next { get; set; }
            public List<int> Items { get; } = new();
            public int[,] Grid = new int[1, 1];
            public Node Child() => this;
            public bool Check() => Flag;
            public T Echo<T>(T value) => value;
            public int this[int i] => i;
        }
        """;

    [Fact]
    public async Task InvocationIsAttributed()
    {
        var symbols = await Parse("bool? M(List<int> list) => list?.Any();");
        var call = symbols.Call("Any");
        Assert.Equal("Any", call.MethodType!.Name);
        Assert.Equal("System.Linq.Enumerable", TypeUtils.GetFullyQualifiedName(call.MethodType.DeclaringType));
        Assert.Same(call.MethodType, call.Name.Type);
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean), call.Type);
    }

    [Fact]
    public async Task FieldAndPropertyAreAttributedWithTheMembersOwnType()
    {
        var symbols = await Parse("void M(Node n) { var f = n?.Flag; var x = n?.Next; }");
        var flag = symbols.Field("Flag");
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean), flag.Type);
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean), flag.Name.Element.Type);
        Assert.Equal("Node", Fqn(Assert.IsType<JavaType.Variable>(flag.Name.Element.FieldType).Owner));
        var next = symbols.Field("Next");
        Assert.Equal("Node", Fqn(next.Type));
        Assert.Equal("Next", Assert.IsType<JavaType.Variable>(next.Name.Element.FieldType).Name);
    }

    [Fact]
    public async Task ElementAccessIsAttributed()
    {
        var symbols = await Parse("int? M(Node n, int[] a) => n?[0] + a?[1];");
        Assert.All(symbols.Arrays, a => Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int), a.Type));
        Assert.Equal(2, symbols.Arrays.Count);
    }

    [Fact]
    public async Task MultiDimensionalElementAccessIsAttributed()
    {
        var symbols = await Parse("int? M(int[,] g) => g?[0, 0];");
        var outer = symbols.Arrays.Single(a => a.Indexed is ArrayAccess);
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int), outer.Type);
    }

    [Fact]
    public async Task MembersAfterTheFirstSegmentAreAttributed()
    {
        var symbols = await Parse("""
            void M(Node n)
            {
                var a = n?.Next.Flag;
                var b = n?.Next.Check();
                var c = n?.Items[0];
                var d = n?.Child()?.Next?.Check();
                var e = n?[0].ToString();
                var f = n?.Child()!.Flag;
                var g = n?.Echo<string>("x");
            }
            """);
        Assert.All(symbols.Fields, f => Assert.NotNull(f.Type));
        Assert.All(symbols.Fields, f => Assert.NotNull(f.Name.Element.FieldType));
        Assert.All(symbols.Calls, c => Assert.NotNull(c.MethodType));
        Assert.All(symbols.Calls, c => Assert.Same(c.MethodType, c.Name.Type));
        Assert.All(symbols.Arrays, a => Assert.NotNull(a.Type));
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int), Assert.Single(symbols.Arrays, a => a.Indexed is FieldAccess).Type);
        Assert.True(TypeUtils.IsString(symbols.Call("Echo").MethodType!.ReturnType));
    }

    private static string? Fqn(JavaType? type) => type == null ? null : TypeUtils.GetFullyQualifiedName(type);

    private static async Task<Symbols> Parse(string member)
    {
        var source = Declarations + "\nclass C\n{\n    " + member + "\n}\n";
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("ConditionalAccessAttribution", [syntax],
            await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None),
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary, nullableContextOptions: NullableContextOptions.Disable));
        Assert.DoesNotContain(compilation.GetDiagnostics(), d => d.Severity == DiagnosticSeverity.Error);
        var tree = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<int>().Print(tree));
        var symbols = new Symbols();
        symbols.Visit(tree, 0);
        return symbols;
    }

    private class Symbols : CSharpVisitor<int>
    {
        public List<MethodInvocation> Calls { get; } = [];
        public List<FieldAccess> Fields { get; } = [];
        public List<ArrayAccess> Arrays { get; } = [];

        private bool InM => Cursor.FirstEnclosing<MethodDeclaration>()?.Name.SimpleName == "M";

        public MethodInvocation Call(string name) => Assert.Single(Calls, c => c.Name.SimpleName == name);
        public FieldAccess Field(string name) => Assert.Single(Fields, f => f.Name.Element.SimpleName == name);

        public override J VisitMethodInvocation(MethodInvocation invocation, int p)
        {
            if (InM) Calls.Add(invocation);
            return base.VisitMethodInvocation(invocation, p);
        }

        public override J VisitFieldAccess(FieldAccess fieldAccess, int p)
        {
            if (InM) Fields.Add(fieldAccess);
            return base.VisitFieldAccess(fieldAccess, p);
        }

        public override J VisitArrayAccess(ArrayAccess arrayAccess, int p)
        {
            if (InM) Arrays.Add(arrayAccess);
            return base.VisitArrayAccess(arrayAccess, p);
        }
    }
}
