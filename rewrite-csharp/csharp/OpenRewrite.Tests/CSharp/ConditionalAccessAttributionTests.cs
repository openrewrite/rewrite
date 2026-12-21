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

public class ConditionalAccessAttributionTests : RewriteTest
{
    private const string Members = """
        class Node
        {
            public Node Next;
            public string Name { get; set; }
            public Node[] Children;
            public Node this[int i] => this;
            public Node A() => this;
            public Node B() => this;
            public T M<T>() => default;
        }
        """;

    [Theory]
    [InlineData("xs?.Where(x => x > 1).First(y => y > 2)", "Where:System.Linq.Enumerable", "First:System.Linq.Enumerable")]
    [InlineData("xs?.Where(x => x > 1)?.First(y => y > 2)", "Where:System.Linq.Enumerable", "First:System.Linq.Enumerable")]
    [InlineData("xs?.Select(x => x).Where(x => x > 1)?.Any()", "Select:System.Linq.Enumerable", "Where:System.Linq.Enumerable", "Any:System.Linq.Enumerable")]
    [InlineData("xs?.Count", "Count:System.Collections.Generic.List`1")]
    [InlineData("xs?[0]", "[]")]
    [InlineData("ss?[0].Trim()", "[]", "Trim:System.String")]
    [InlineData("ss?[0]?.Trim()", "[]", "Trim:System.String")]
    [InlineData("ss?.ToArray()?[0].Trim()", "ToArray:System.Collections.Generic.List`1", "[]", "Trim:System.String")]
    [InlineData("n?.A()", "A:Node")]
    [InlineData("n?.M<int>()", "M:Node")]
    [InlineData("n?.Name", "Name:Node")]
    [InlineData("n?.Name.Length", "Name:Node", "Length:System.String")]
    [InlineData("n?.Next.Name", "Next:Node", "Name:Node")]
    [InlineData("n?.A().B()", "A:Node", "B:Node")]
    [InlineData("n?.A()?.B()", "A:Node", "B:Node")]
    [InlineData("n?.A()?.B()?.Name", "A:Node", "B:Node", "Name:Node")]
    [InlineData("n?.Next?.Next?.A()", "Next:Node", "Next:Node", "A:Node")]
    [InlineData("n?.Next.A().B()", "Next:Node", "A:Node", "B:Node")]
    [InlineData("n?.Children[0]", "Children:Node", "[]")]
    [InlineData("n?[0].A()", "[]", "A:Node")]
    [InlineData("n?[0]?.A()", "[]", "A:Node")]
    [InlineData("n?.A()!.B()", "A:Node", "B:Node")]
    [InlineData("xs.Select(x => n?.A())", "A:Node", "Select:System.Linq.Enumerable")]
    public async Task MembersUnderConditionalAccessAreAttributed(string expression, params string[] expected)
    {
        var source = $$"""
            using System.Linq;
            using System.Collections.Generic;
            {{Members}}
            class Test
            {
                object M(List<int> xs, List<string> ss, Node n) => {{expression}};
            }
            """;
        var tree = await ParseAttributed(source);
        var collector = new Collector();
        collector.Visit(tree, 0);
        Assert.Equal(expected, collector.Found);
        Assert.Equal(source, new CSharpPrinter<int>().Print(tree));
    }

    [Fact]
    public async Task MultiDimensionalElementAccessIsAttributed()
    {
        const string source = "class Test { int? M(int[,] g) => g?[0, 1]; }";
        var tree = await ParseAttributed(source);
        var outer = Assert.Single(Nodes<ArrayAccess>(tree), a => a.Indexed is ArrayAccess);
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int), outer.Type);
        Assert.Equal(source, new CSharpPrinter<int>().Print(tree));
    }

    [Fact]
    public async Task MemberCarriesItsOwnTypeNotTheLiftedOne()
    {
        const string source = "class Node { public bool Flag; public bool Check() => Flag; } class Test { object M(Node n) => (n?.Flag, n?.Check()); }";
        var tree = await ParseAttributed(source);
        var boolean = JavaType.Primitive.Of(JavaType.PrimitiveKind.Boolean);
        Assert.Equal(boolean, Assert.Single(Nodes<FieldAccess>(tree)).Type);
        Assert.Equal(boolean, Assert.Single(Nodes<MethodInvocation>(tree)).Type);
    }

    private static List<T> Nodes<T>(J tree) where T : J
    {
        var found = new List<T>();
        new All(j => { if (j is T t) found.Add(t); }).Visit(tree, 0);
        return found;
    }

    private sealed class All(Action<J> collect) : CSharpVisitor<int>
    {
        public override J? PreVisit(J tree, int p)
        {
            collect(tree);
            return tree;
        }
    }

    private static async Task<CompilationUnit> ParseAttributed(string source)
    {
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("ConditionalAccessAttribution", [syntax],
            await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None),
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.DoesNotContain(compilation.GetDiagnostics(), d => d.Severity == DiagnosticSeverity.Error);
        return new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
    }

    private static string Owner(JavaType? type) => type switch
    {
        JavaType.Parameterized p => Owner(p.Type),
        JavaType.Class c => c.FullyQualifiedName,
        _ => "?"
    };

    private class Collector : CSharpVisitor<int>
    {
        private bool _inTest;
        public List<string> Found { get; } = [];

        public override J VisitClassDeclaration(ClassDeclaration declaration, int p)
        {
            _inTest = declaration.Name.SimpleName == "Test";
            return base.VisitClassDeclaration(declaration, p);
        }

        public override J VisitMethodInvocation(MethodInvocation invocation, int p)
        {
            var result = base.VisitMethodInvocation(invocation, p);
            if (!_inTest) return result;
            var method = Assert.IsType<JavaType.Method>(invocation.MethodType);
            Assert.Equal(invocation.Name.SimpleName, method.Name);
            Assert.Same(method, invocation.Name.Type);
            Found.Add($"{invocation.Name.SimpleName}:{Owner(method.DeclaringType)}");
            return result;
        }

        public override J VisitFieldAccess(FieldAccess fieldAccess, int p)
        {
            var result = base.VisitFieldAccess(fieldAccess, p);
            if (!_inTest || Cursor.FirstEnclosing<MethodDeclaration>() == null) return result;
            var name = fieldAccess.Name.Element;
            Assert.NotNull(fieldAccess.Type);
            Assert.Same(fieldAccess.Type, name.Type);
            var variable = Assert.IsType<JavaType.Variable>(name.FieldType);
            Assert.Equal(name.SimpleName, variable.Name);
            Found.Add($"{name.SimpleName}:{Owner(variable.Owner)}");
            return result;
        }

        public override J VisitArrayAccess(ArrayAccess arrayAccess, int p)
        {
            var result = base.VisitArrayAccess(arrayAccess, p);
            if (!_inTest) return result;
            Assert.NotNull(arrayAccess.Type);
            Found.Add("[]");
            return result;
        }
    }
}
