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
    public void AnAttributeBindsTheConstructorOfItsCapturedArgument()
    {
        var text = Capture.Expression();
        RewriteRun(
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(
                CSharpPattern.Attribute($"Obsolete({text})"),
                CSharpTemplate.Attribute($"System.ComponentModel.Description({text})")))).SetValidations(Typed),
            CSharp("""
                [System.Obsolete("a")]
                class C { }
                """, """
                [System.ComponentModel.Description("a")]
                class C { }
                """));
    }

    [Fact]
    public void AMemberAndItsThisBelongToTheClassTheyAreAddedTo() =>
        RewriteRun(
            spec => spec.SetRecipe(new Applies(new AddMember(CSharpTemplate.ClassMember($"public object Me(int count) => count > 0 ? this : null;"))))
                .SetValidations(Typed),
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
                .SetValidations(Typed),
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

    private static readonly Validations Typed = new() { TypesAttributed = true };

    [Theory]
    [InlineData("nameof(Bar)", "class C { int Bar; string s = \"x\"; }")]
    [InlineData("nameof(Bar)", "class C { void Bar() { } string s = \"x\"; }")]
    [InlineData("nameof(Bar)", "class Bar { } class C { string s = \"x\"; }")]
    [InlineData("nameof(Bar)", "class B { protected int Bar; } class C : B { class Inner { string s = \"x\"; } }")]
    [InlineData("typeof(StringBuilder).Name", "class C { StringBuilder b; string s = \"x\"; }")]
    // The reference assemblies have an internal System.Value
    [InlineData("nameof(Value)", "class C { int Value; string s = \"x\"; }")]
    public void ANameOfTheFileHasItsType(string code, string source) => RewriteRun(
        spec => spec.SetRecipe(new Applies(ReplacesX(code))).SetValidations(Typed),
        CSharp("using System.Text; " + source, "using System.Text; " + source.Replace("\"x\"", code)));

    [Theory]
    [InlineData("class C { int Bar; string M(string Bar) => \"x\"; }")]
    [InlineData("class Bar { } class C { int Bar; string s = \"x\"; }")]
    [InlineData("class B<T> { protected T Bar; } class C : B<int> { string s = \"x\"; }")]
    [InlineData("class C { void Bar() { } void Bar(int i) { } string s = \"x\"; }")]
    public void ANameThatMayMeanSomethingElseStaysUntyped(string source) => RewriteRun(
        spec => spec.SetRecipe(new Applies(ReplacesX("nameof(Bar)"))),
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
            spec => spec.SetRecipe(new Applies(CSharpTemplate.Rewrite(before, after))).SetValidations(Typed),
            CSharp(InMethod(code), InMethod(expected)));

    private static string InMethod(string code) =>
        $"using System; using System.Linq; using System.Collections.Generic; class C {{ void M() {{ {code} }} }}";

    private class Applies(ITreeVisitor<ExecutionContext> visitor) : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Apply a template";
        public override string Description => "Applies the template of a test.";
        public override ITreeVisitor<ExecutionContext> GetVisitor() => visitor;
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
