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

public class LambdaAttributionTests
{
    private const string Prelude = """
        using System;
        using System.Collections.Generic;
        using System.Linq;
        using System.Linq.Expressions;
        using System.Threading.Tasks;
        class X { public int A; }
        """;

    [Theory]
    [InlineData("void M(List<X> l) { l.Where(x => x.A > 0); }", "System.Func`2<X, boolean>")]
    [InlineData("void M(IQueryable<X> q) { q.Where(x => x.A > 0); }",
        "System.Linq.Expressions.Expression`1<System.Func`2<X, boolean>>")]
    [InlineData("void M(List<X> l) { l.ForEach(delegate (X x) { }); }", "System.Action`1<X>")]
    [InlineData("void M() { Func<int, bool> f = x => x > 0; }", "System.Func`2<int, boolean>")]
    [InlineData("void M() { Func<int, int, int> f = (a, b) => a + b; }", "System.Func`3<int, int, int>")]
    [InlineData("void M() { Func<Task> f = async () => await Task.Yield(); }", "System.Func`1<System.Threading.Tasks.Task>")]
    [InlineData("void M() { Action a = delegate { }; }", "System.Action")]
    [InlineData("Expression<Func<X, bool>> F => x => x.A == 1;",
        "System.Linq.Expressions.Expression`1<System.Func`2<X, boolean>>")]
    [InlineData("void M() { var f = (int x) => x; }", "System.Func`2<int, int>")]
    [InlineData("void M() { Delegate d = (int x) => x; }", "System.Func`2<int, int>")]
    [InlineData("void M() { var e = (Expression<Func<X, int>>)(x => x.A); }",
        "System.Linq.Expressions.Expression`1<System.Func`2<X, int>>")]
    [InlineData("void M() { var e = (Func<X, int>)((x => x.A)); }", "System.Func`2<X, int>")]
    [InlineData("void M() { var l = new List<Func<int>> { () => 1 }; }", "System.Func`1<int>")]
    [InlineData("void M() { var d = new Dictionary<int, Func<int>> { { 1, () => 1 } }; }", "System.Func`1<int>")]
    [InlineData("void M() { One(f: x => x.A); } void One(Func<X, int> f) { }", "System.Func`2<X, int>")]
    [InlineData("void M() { Many(() => 1, () => 2); } void Many(params Func<int>[] f) { }",
        "System.Func`1<int>", "System.Func`1<int>")]
    public async Task BoundLambdaHasItsTargetType(string members, params string[] expected)
    {
        Assert.Equal(expected, await LambdaTypes(members, expectErrors: false));
    }

    [Theory]
    [InlineData("void M(IQueryable<X> q) { q.Where(x => x.Unresolved == 7); }", null)]
    [InlineData("void M() { F(x => x.Unresolved); } void F(Func<X, int> f) { } void F(Expression<Func<X, int>> e) { }",
        null)]
    [InlineData("void M(Missing m) { m.Foo(x => x.A); }", null)]
    [InlineData("void M() { new Missing(() => 1); }", null)]
    [InlineData("void M() { var f = x => x; }", null)]
    [InlineData("void M() { var f = (Missing)(x => x); }", null)]
    [InlineData("void M() { One(x => x.Unresolved); } void One(Func<X, int> f) { }", "System.Func`2<X, int>")]
    [InlineData("void M(List<X> l) { l.ForEach(x => x.Unresolved()); }", "System.Action`1<X>")]
    [InlineData("void M() { One(f: x => x.Unresolved); } void One(Func<X, int> f) { }", "System.Func`2<X, int>")]
    [InlineData("void M() { Many(1, () => Unresolved); } void Many(int i, params Func<int>[] f) { }", "System.Func`1<int>")]
    [InlineData("void M() { var l = new List<Func<int>> { () => Unresolved }; }", "System.Func`1<int>")]
    [InlineData("void M() { var d = new Dictionary<int, Func<int>> { { 1, () => Unresolved } }; }", "System.Func`1<int>")]
    [InlineData("void M() { F(() => Unresolved); } void F(Func<int> f) { } void F(Func<string> f) { }", null)]
    [InlineData("Expression<Func<X, bool>> F => x => x.Unresolved == 1;",
        "System.Linq.Expressions.Expression`1<System.Func`2<X, boolean>>")]
    [InlineData("void M() { var e = (Expression<Func<X, bool>>)(x => x.Unresolved); }",
        "System.Linq.Expressions.Expression`1<System.Func`2<X, boolean>>")]
    [InlineData("void M() { Func<int> f = () => \"s\"; }", "System.Func`1<int>")]
    public async Task LambdaInErroneousCodeHasTypeOnlyWhenTargetIsEstablished(string members, string? expected)
    {
        Assert.Equal([expected], await LambdaTypes(members, expectErrors: true));
    }

    [Fact]
    public void WithoutSemanticModelLambdaHasNoType()
    {
        const string source = "class C { void M() { System.Func<int> f = () => 1; } }";
        var cu = new CSharpParser().Parse(source);
        var collector = new LambdaCollector();
        collector.Visit(cu, 0);
        Assert.Equal([null], collector.Types);
    }

    private static async Task<List<string?>> LambdaTypes(string members, bool expectErrors)
    {
        var source = $"{Prelude}\nclass C {{\n    {members}\n}}\n";
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Lambdas", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        var errors = compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error);
        if (expectErrors) Assert.NotEmpty(errors);
        else Assert.Empty(errors);

        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        var collector = new LambdaCollector();
        collector.Visit(cu, 0);
        return collector.Types;
    }

    private static string? Display(JavaType? type) => type switch
    {
        null => null,
        JavaType.Unknown => "?",
        JavaType.Primitive primitive => primitive.Keyword,
        JavaType.Parameterized parameterized =>
            $"{Display(parameterized.Type)}<{string.Join(", ", parameterized.TypeParameters!.Select(Display))}>",
        JavaType.Class cls => cls.FullyQualifiedName,
        _ => type.ToString()
    };

    private class LambdaCollector : CSharpVisitor<int>
    {
        public readonly List<string?> Types = [];

        public override J VisitLambda(Lambda lambda, int p)
        {
            Types.Add(Display(lambda.Type));
            return base.VisitLambda(lambda, p);
        }
    }
}
