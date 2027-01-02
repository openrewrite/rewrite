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
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.CSharp.Template;
using OpenRewrite.Java;
using OpenRewrite.Test;
using static OpenRewrite.Java.J;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Template;

/// <summary>
/// The code a template makes has the types the compiler gives it in the file it is applied to.
/// </summary>
public class TemplateTypesTests : RewriteTest
{
    [Fact]
    public void ACallBindsTheOverloadOfTheCapturedValue()
    {
        var x = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"Console.Write({x})"), CSharpTemplate.Expression($"Console.WriteLine({x})"),
            "Console.Write(42);", "Console.WriteLine(42);");
    }

    [Fact]
    public void AnOperatorHasTheTypeOfItsCapturedOperands()
    {
        var a = Capture.Expression();
        var b = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"{a} + {b}"), CSharpTemplate.Expression($"{a} - {b}"),
            "int n = 1; int r = n + 2;", "int n = 1; int r = n - 2;");
    }

    [Fact]
    public void ACallOfACapturedMethodNameBindsThatMethod()
    {
        var name = Capture.Name();
        var args = Capture.Expression(variadic: new());
        Rewrites(CSharpPattern.Expression($"new Random().{name}({args})"), CSharpTemplate.Expression($"Random.Shared.{name}({args})"),
            "new Random()./* any */Next(10); new Random().NextDouble();", "Random.Shared./* any */Next(10); Random.Shared.NextDouble();");
    }

    [Fact]
    public void AGenericCallHasTheCapturedTypeAsItsTypeArgument()
    {
        var type = Capture.Type();
        Rewrites(CSharpPattern.Expression($"new List<{type}>().ToArray()"), CSharpTemplate.Expression($"Array.Empty<{type}>()"),
            "int[] a = new List<int>().ToArray(); int?[] b = new List<int?>().ToArray();",
            "int[] a = Array.Empty<int>(); int?[] b = Array.Empty<int?>();");
    }

    [Fact]
    public void AnElementOfACapturedListHasItsType()
    {
        var list = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"{list}.First()"), CSharpTemplate.Expression($"{list}[0]"),
            "string s = new List<string>().First();", "string s = new List<string>()[0];");
    }

    [Fact]
    public void AnAttributeWithoutArgumentsHasItsConstructor()
    {
        var args = Capture.Expression(variadic: new());
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Attribute($"System.Serializable({args})"),
                CSharpTemplate.Attribute($"System.Obsolete({args})")))),
            CSharp("""
                [System.Serializable]
                class C { }
                """, """
                [System.Obsolete]
                class C { }
                """));
    }

    [Fact]
    public void AnAttributeBindsTheConstructorOfItsCapturedArgument()
    {
        var text = Capture.Expression();
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Attribute($"Obsolete({text})"),
                CSharpTemplate.Attribute($"System.ComponentModel.Description({text})")))),
            CSharp("""
                [System.Obsolete("a")]
                class C { }
                """, """
                [System.ComponentModel.Description("a")]
                class C { }
                """));
    }

    [Fact]
    public void AnAttributeBindsTheConstructorOfACapturedNameof()
    {
        var name = Capture.Expression();
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Attribute($"Obsolete({name})"),
                CSharpTemplate.Attribute($"System.ComponentModel.Description({name})")))),
            CSharp("""
                [System.Obsolete(nameof(C))]
                class C { }
                """, """
                [System.ComponentModel.Description(nameof(C))]
                class C { }
                """));
    }

    [Fact]
    public void AGenericAttributeHasTheTypeItCaptures()
    {
        const string mark = "class MarkAttribute<T> : System.Attribute { }";
        var type = Capture.Type();
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Attribute($"System.ComponentModel.TypeConverter(typeof({type}))"),
                CSharpTemplate.Attribute($"Mark<{type}>", context: [mark])))),
            CSharp($$"""
                [System.ComponentModel.TypeConverter(typeof(C))]
                class C { }
                {{mark}}
                """, $$"""
                [Mark<C>]
                class C { }
                {{mark}}
                """));
    }

    [Fact]
    public void AMemberAndItsThisBelongToTheClassTheyAreAddedTo() =>
        RewriteRun(
            spec => spec.SetRecipe(new Applies(new AddMember(CSharpTemplate.ClassMember($"public object Me(int count) => count > 0 ? this : null;"))))
                ,
            CSharp("""
                class C<T>
                {
                }
                """, """
                class C<T>
                {
                    public object Me(int count) => count > 0 ? this : null;
                }
                """));

    [Fact]
    public void AFormattedMemberKeepsTheOperatorsAndIndexersItCalls() =>
        RewriteRun(
            spec => spec.SetRecipe(new Applies(new AddMember(CSharpTemplate.ClassMember(
                $"private static bool Any(string s, System.TimeSpan t)=>t<=System.TimeSpan.Zero&&s[s.Length-1]=='a';"), format: true)))
                ,
            CSharp("""
                class C
                {
                }
                """, """
                class C
                {
                    private static bool Any(string s, System.TimeSpan t) => t <= System.TimeSpan.Zero && s[s.Length - 1] == 'a';
                }
                """));

    [Theory]
    [InlineData("i => i > 1")]
    [InlineData("(int i) => i > 1")]
    [InlineData("static i => i > 1")]
    [InlineData("([System.Diagnostics.CodeAnalysis.DisallowNull] int i) => i > 1")]
    [InlineData("([System.Diagnostics.CodeAnalysis.DisallowNull] i) => i > 1")]
    [InlineData("i => { if (i > 1) return true; return false; }")]
    [InlineData("delegate (int i)\n{\n    return i > 1;\n}")]
    public void ACapturedLambdaHasTheDelegateTypeOfItsNewPlace(string lambda)
    {
        var list = Capture.Expression();
        var predicate = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"{list}.Any({predicate})"), CSharpTemplate.Expression($"{list}.Exists({predicate})"),
            $"bool b = new List<int>().Any({lambda});", $"bool b = new List<int>().Exists({lambda});");
    }

    [Fact]
    public void ACapturedLambdaKeepsATypeOfTheFileTheTemplateHasATypeParameterFor()
    {
        var list = Capture.Expression(type: "IEnumerable<T>", typeParameters: ["T"]);
        var key = Capture.Expression();
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Expression($"{list}.OrderBy({key})"), CSharpTemplate.Expression($"{list}.OrderByDescending({key})")))),
            CSharp(InMethod("object o = new List<C>().OrderBy(c => 1);"), InMethod("object o = new List<C>().OrderByDescending(c => 1);"))
                .AfterRecipe(cu =>
                {
                    var lambdas = new List<Lambda>();
                    new Lambdas().Visit(cu, lambdas);
                    var type = Assert.IsType<JavaType.Parameterized>(Assert.Single(lambdas).Type);
                    Assert.Equal("C", TypeUtils.GetFullyQualifiedName(type.TypeParameters![0]));
                }));
    }

    [Fact]
    public void ACapturedLambdaCanBecomeAnExpressionTree()
    {
        var list = Capture.Expression();
        var predicate = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"{list}.First({predicate})"), CSharpTemplate.Expression($"{list}.AsQueryable().Single({predicate})"),
            "int n = new List<int>().First(i => i > 1);", "int n = new List<int>().AsQueryable().Single(i => i > 1);");
    }

    [Theory]
    [InlineData("() => { }")]
    [InlineData("() => Console.Write(1)")]
    [InlineData("async () => await Task.Delay(1)")]
    [InlineData("async () => { await Task.Delay(1); return 1; }")]
    [InlineData("() => throw new Exception()")]
    [InlineData("() => { throw new Exception(); }")]
    [InlineData("() => { Func<int> f = () => { return 1; }; int G() { return 1; } }")]
    public void ACapturedLambdaBindsTheOverloadForWhatItReturns(string lambda)
    {
        var action = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"Task.Run({action})"), CSharpTemplate.Expression($"Task.Factory.StartNew({action})"),
            $"Task.Run({lambda});", $"Task.Factory.StartNew({lambda});");

        var arguments = Capture.Expression(variadic: new());
        Rewrites(CSharpPattern.Expression($"Task.Run({arguments})"), CSharpTemplate.Expression($"Task.Factory.StartNew({arguments})"),
            $"Task.Run({lambda}, System.Threading.CancellationToken.None);", $"Task.Factory.StartNew({lambda}, System.Threading.CancellationToken.None);");
    }

    [Fact]
    public void ACapturedCallThatReturnsNothingCanBeTheBodyOfALambda()
    {
        var call = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"Task.FromResult({call})"), CSharpTemplate.Expression($"Task.Run(() => {call})"),
            "Task.FromResult(1);", "Task.Run(() => 1);");

        RewriteRun(
            spec => spec.SetRecipe(new Applies(new RunsInATask(call, CSharpTemplate.Expression($"Task.Run(() => {call})")))),
            CSharp(InMethod("Console.Write(1);"), InMethod("Task.Run(() => Console.Write(1));")));
    }

    [Fact]
    public void ACapturedValueHasTheConversionOfItsNewPlace()
    {
        var a = Capture.Expression();
        var b = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"DateTime.Compare({a}, {b})"), CSharpTemplate.Expression($"DateTimeOffset.Compare({a}, {b})"),
            "int i = DateTime.Compare(DateTime.Now, DateTime.MinValue);", "int i = DateTimeOffset.Compare(DateTime.Now, DateTime.MinValue);");

        Rewrites(CSharpPattern.Expression($"DateTimeOffset.Compare({a}, {b})"), CSharpTemplate.Expression($"DateTime.Compare({a}, {b})"),
            "int i = DateTimeOffset.Compare(DateTime.Now, DateTime.MinValue);", "int i = DateTime.Compare(DateTime.Now, DateTime.MinValue);");
    }

    [Fact]
    public void ACapturedCastKeepsItsOwnOperator()
    {
        var x = Capture.Expression();
        Rewrites(CSharpPattern.Expression($"BigInteger.Abs({x})", usings: ["System.Numerics"]), CSharpTemplate.Expression($"Math.Abs({x})"),
            "BigInteger n = BigInteger.One; object o = BigInteger.Abs((int)n);", "BigInteger n = BigInteger.One; object o = Math.Abs((int)n);");
    }

    [Theory]
    [InlineData("enum Own { A }")]
    [InlineData("class Own { }")]
    [InlineData("interface Own { }")]
    [InlineData("record Own;")]
    [InlineData("struct Own { }")]
    public void AGenericCallInfersATypeOfTheFile(string own)
    {
        var a = Capture.Expression();
        var b = Capture.Expression();
        RewritesWith(own, CSharpPattern.Expression($"Tuple.Create({a}, {b})"), CSharpTemplate.Expression($"ValueTuple.Create({a}, {b})"),
            "Own x = default; Own[] y = null; object o = Tuple.Create(x, y);", "Own x = default; Own[] y = null; object o = ValueTuple.Create(x, y);");
    }

    [Fact]
    public void ACapturedTypeOfTheFileIsATypeArgument()
    {
        var type = Capture.Type();
        RewritesWith("class Own { }", CSharpPattern.Expression($"new List<{type}>().ToArray()"), CSharpTemplate.Expression($"Array.Empty<{type}>()"),
            "Own[] a = new List<Own>().ToArray();", "Own[] a = Array.Empty<Own>();");
    }

    [Theory]
    [InlineData("Own<int>")]
    [InlineData("Own<Own<A>>")]
    [InlineData("List<Own<int>>")]
    [InlineData("Outer<int>.Inner")]
    [InlineData("T")]
    [InlineData("T[]")]
    [InlineData("S?")]
    [InlineData("Dictionary<T, Own<S>>")]
    [InlineData("Endless<int>")]
    public void AGenericCallInfersAGenericTypeOfTheFileAndATypeParameter(string type)
    {
        var a = Capture.Expression();
        RewritesIn(type, CSharpPattern.Expression($"Tuple.Create({a})"), CSharpTemplate.Expression($"ValueTuple.Create({a})"),
            "object o = Tuple.Create(x);", "object o = ValueTuple.Create(x);");
    }

    [Theory]
    [InlineData("Own<int>")]
    [InlineData("Own<T>")]
    [InlineData("L")]
    public void AGenericTypeOfTheFileAndATypeParameterConvertToWhatTheyDeriveFrom(string type)
    {
        var a = Capture.Expression();
        RewritesIn(type, CSharpPattern.Expression($"Enumerable.First({a})"), CSharpTemplate.Expression($"Enumerable.Last({a})"),
            "object o = Enumerable.First(x);", "object o = Enumerable.Last(x);");
    }

    [Theory]
    [InlineData("Own<int>")]
    [InlineData("T")]
    [InlineData("List<T>")]
    public void ACapturedGenericTypeOfTheFileOrATypeParameterIsATypeArgument(string type)
    {
        var t = Capture.Type();
        RewritesIn(type, CSharpPattern.Expression($"new List<{t}>().ToArray()"), CSharpTemplate.Expression($"Array.Empty<{t}>()"),
            $"object o = new List<{type}>().ToArray();", $"object o = Array.Empty<{type}>();");
    }

    [Theory]
    [InlineData("class Own : List<int> { }")]
    [InlineData("class Own : Base { } class Base : List<int> { }")]
    [InlineData("interface Own : IEnumerable<int> { }")]
    public void ATypeOfTheFileConvertsToWhatItDerivesFrom(string own)
    {
        var a = Capture.Expression();
        RewritesWith(own, CSharpPattern.Expression($"Enumerable.First({a})"), CSharpTemplate.Expression($"Enumerable.Last({a})"),
            "Own x = null; int i = Enumerable.First(x);", "Own x = null; int i = Enumerable.Last(x);");
    }

    [Fact]
    public void ATypeOfTheFileCanBeConstrainedToItself()
    {
        var a = Capture.Expression();
        var b = Capture.Expression();
        RewritesWith("class Own : IComparable<Own> { public int CompareTo(Own o) => 0; }",
            CSharpPattern.Expression($"Tuple.Create({a}, {b})"), CSharpTemplate.Expression($"MemoryExtensions.BinarySearch({b}.AsSpan(), {a})"),
            "Own x = null; Own[] y = null; object o = Tuple.Create(x, y);", "Own x = null; Own[] y = null; object o = MemoryExtensions.BinarySearch(y.AsSpan(), x);");
    }

    [Fact]
    public void AnOperatorOfATypeOfTheFileIsCalled()
    {
        var a = Capture.Expression();
        var b = Capture.Expression();
        RewritesWith("struct Own { public static bool operator ==(Own a, Own b) => true; public static bool operator !=(Own a, Own b) => false; }",
            CSharpPattern.Expression($"Equals({a}, {b})"), CSharpTemplate.Expression($"{a} == {b}"),
            "Own x = default; bool same = Equals(x, x);", "Own x = default; bool same = x == x;");
    }

    [Fact]
    public void AMemberOfTheDeclaredTypeOfACaptureIsCalled()
    {
        var a = Capture.Expression(type: "IDisposable");
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Expression($"Tuple.Create({a})"), CSharpTemplate.Expression($"{a}.Dispose()")))),
            CSharp(InMethod("Own x = null; Tuple.Create(x);", "class Own : IDisposable { void IDisposable.Dispose() { } }"),
                    InMethod("Own x = null; x.Dispose();", "class Own : IDisposable { void IDisposable.Dispose() { } }"))
                .AfterRecipe(cu =>
                {
                    var calls = new List<string?>();
                    new Calls().Visit(cu, calls);
                    Assert.Equal(["System.IDisposable"], calls);
                }));
    }

    [Theory]
    [InlineData("nameof(Bar)", "class C { int Bar; string s = \"x\"; }")]
    [InlineData("nameof(Bar)", "class C { void Bar() { } string s = \"x\"; }")]
    [InlineData("nameof(Bar)", "class Bar { } class C { string s = \"x\"; }")]
    [InlineData("nameof(Bar)", "class B { protected int Bar; } class C : B { class Inner { string s = \"x\"; } }")]
    [InlineData("typeof(StringBuilder).Name", "class C { StringBuilder b; string s = \"x\"; }")]
    // The reference assemblies have an internal System.Value
    [InlineData("nameof(Value)", "class C { int Value; string s = \"x\"; }")]
    public void ANameOfTheFileHasItsType(string code, string source) => RewriteRun(
        spec => spec.SetRecipe(new Applies(ReplacesX(code))),
        CSharp("using System.Text; " + source, "using System.Text; " + source.Replace("\"x\"", code)));

    [Theory]
    [InlineData("class C { int Bar; string M(string Bar) => \"x\"; }")]
    [InlineData("class Bar { } class C { int Bar; string s = \"x\"; }")]
    [InlineData("class B<T> { protected T Bar; } class C : B<int> { string s = \"x\"; }")]
    [InlineData("class C { void Bar() { } void Bar(int i) { } string s = \"x\"; }")]
    public void ANameThatMayMeanSomethingElseStaysUntyped(string source) => RewriteRun(
        spec => spec.SetRecipe(new Applies(ReplacesX("nameof(Bar)")))
            .SetValidations(new Validations { TypesAttributed = false }),
        CSharp(source, source.Replace("\"x\"", "nameof(Bar)")).AfterRecipe(cu =>
        {
            var names = new List<Identifier>();
            new NamesInNameof().Visit(cu, names);
            var name = Assert.Single(names);
            Assert.Null(name.FieldType);
            Assert.True(name.Type is null or JavaType.Unknown);
        }));

    private static ITreeVisitor<ExecutionContext> ReplacesX(string code) => CSharpTemplate.Rewrite(
        CSharpPattern.Expression($"\"x\""), CSharpTemplate.Expression($"{Raw.Code(code)}", dependencies: WindowsDesktop));

    private static readonly Dictionary<string, string> WindowsDesktop = new() { ["Microsoft.WindowsDesktop.App.Ref"] = "11.0.0" };

    private class Calls : CSharpVisitor<List<string?>>
    {
        public override J VisitMethodInvocation(MethodInvocation call, List<string?> declaring)
        {
            declaring.Add(TypeUtils.GetFullyQualifiedName(call.MethodType?.DeclaringType));
            return base.VisitMethodInvocation(call, declaring);
        }
    }

    private class Lambdas : CSharpVisitor<List<Lambda>>
    {
        public override J VisitLambda(Lambda lambda, List<Lambda> lambdas)
        {
            lambdas.Add(lambda);
            return lambda;
        }
    }

    private class NamesInNameof : CSharpVisitor<List<Identifier>>
    {
        public override J VisitMethodInvocation(MethodInvocation call, List<Identifier> names)
        {
            if (call.Name.SimpleName == "nameof")
                names.Add((Identifier)call.Arguments.Elements[0].Element);
            return base.VisitMethodInvocation(call, names);
        }
    }

    private void Rewrites(CSharpPattern before, CSharpTemplate after, string code, string expected) =>
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(before, after))),
            CSharp(InMethod(code), InMethod(expected)));

    private void RewritesWith(string own, CSharpPattern before, CSharpTemplate after, string code, string expected) =>
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(before, after))),
            CSharp(InMethod(code, own), InMethod(expected, own)));

    [Theory]
    [InlineData("A")]
    [InlineData("T")]
    public void ACaptureDeclaredWithATypeParameterHasTheTypeOfItsValue(string type)
    {
        var array = Capture.Expression("array", type: "E[]", typeParameters: ["E"]);
        var value = Capture.Expression("value", type: "E", typeParameters: ["E"]);
        RewritesIn(type, CSharpPattern.Expression($"Array.IndexOf({Capture.Expression("array")}, {Capture.Expression("value")})"), CSharpTemplate.Expression($"Array.LastIndexOf({array}, {value})"),
            $"{type}[] y = null; int i = Array.IndexOf(y, x);", $"{type}[] y = null; int i = Array.LastIndexOf(y, x);");
    }

    [Fact]
    public void ATypeParameterIsAStructWhereItsNullableIsCapturedToo()
    {
        var a = Capture.Expression();
        var b = Capture.Expression();
        RewritesIn("S", CSharpPattern.Expression($"Tuple.Create({a}, {b})"), CSharpTemplate.Expression($"ValueTuple.Create({a}, {b})"),
            "S? y = x; object o = Tuple.Create(x, y);", "S? y = x; object o = ValueTuple.Create(x, y);");
    }

    /// <summary>Rewrites code in a method with type parameters and a parameter <c>x</c> of the type.</summary>
    private void RewritesIn(string type, CSharpPattern before, CSharpTemplate after, string code, string expected)
    {
        string In(string body) =>
            "using System; using System.Linq; using System.Collections.Generic; class A { } class Endless<T> : List<Endless<Endless<T>>> { } class Outer<T> { public class Inner { } } " +
            "class Own<T> : List<T>, IComparable<Own<T>> { public int CompareTo(Own<T> o) => 0; } " +
            $"class C {{ void M<T, S, L>({type} x) where S : struct where L : List<int> {{ {body} }} }}";
        RewriteRun(spec => spec.SetRecipe(new RewriteRecipe(CSharpTemplate.Rewrite(before, after))), CSharp(In(code), In(expected)));
    }

    [Theory]
    [InlineData("Own<int>", "Own<int>", null)]
    [InlineData("Own<int>", "Own<E>", "E")]
    [InlineData("Own<A>", "Own<E>", "E : A")]
    [InlineData("Own<T>", "Own<E>", "E")]
    [InlineData("Own<int[]>", "Own<E[]>", "E")]
    [InlineData("Sub", "Own<E>", "E")]
    [InlineData("L", "Own<E>", "E")]
    [InlineData("Endless<int>", "Own<E>", "E")]
    public void AMemberOfAClassOfTheFileIsCalledThroughTheDeclaredTypeOfItsCapture(string type, string declared, string? typeParameter)
    {
        const string own = "class Own<T> { public T Go() => default; } class A { }";
        var x = Capture.Expression("x", type: declared, typeParameters: typeParameter == null ? null : [typeParameter]);
        string In(string body) =>
            $"using System; {own} class Sub : Own<string> {{ }} class Endless<T> : Own<Endless<Endless<T>>> {{ }} " +
            $"class C {{ void M<T, L>({type} x) where L : Own<long> {{ {body} }} }}";
        RewriteRun(
            spec => spec.SetRecipe(new RewriteRecipe(CSharpTemplate.Rewrite(
                CSharpPattern.Expression($"Tuple.Create({Capture.Expression("x")})"), CSharpTemplate.Expression($"{x}.Go()", context: [own])))),
            CSharp(In("object o = Tuple.Create(x);"), In("object o = x.Go();")));
    }

    private static string InMethod(string code, string own = "") =>
        $"using System; using System.Linq; using System.Numerics; using System.Threading.Tasks; using System.Collections.Generic; {own} class C {{ void M() {{ {code} }} }}";

    private class Applies(ITreeVisitor<ExecutionContext> visitor) : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Apply a template";
        public override string Description => "Applies the template of a test.";
        public override ITreeVisitor<ExecutionContext> GetVisitor() => visitor;
    }

    private class RunsInATask(Capture<Expression> call, CSharpTemplate template) : CSharpVisitor<ExecutionContext>
    {
        public override J VisitMethodInvocation(MethodInvocation invocation, ExecutionContext ctx) =>
            invocation.Name.SimpleName == "Write" && Cursor.FirstEnclosing<Lambda>() == null
                ? template.Apply(this, MatchResult.Of((call, (J)invocation)))!
                : base.VisitMethodInvocation(invocation, ctx);
    }

    private class AddMember(CSharpTemplate member, bool format = false) : CSharpVisitor<ExecutionContext>
    {
        public override J VisitClassDeclaration(ClassDeclaration declaration, ExecutionContext ctx)
        {
            if (declaration.Body.Statements.Count > 0)
                return declaration;
            var added = J.SetPrefix((Statement)member.Apply(this)!, Space.Format("\n    "));
            if (format)
                added = AutoFormat(added, ctx, new Cursor(new Cursor(Cursor, declaration.Body), added));
            return declaration.WithBody(declaration.Body.WithStatements([new JRightPadded<Statement>(added, Space.Empty, Markers.Empty)]));
        }
    }
}
