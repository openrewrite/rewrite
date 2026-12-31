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
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Template;

/// <summary>The types a template writes resolve in the file it is applied to.</summary>
public class TemplateUsingsTests : RewriteTest
{
    private static readonly Capture<Expression> Value = Capture.Expression();
    private static readonly Capture<Expression> Array = Capture.Expression(type: "int[]");

    private static void Compiles(RecipeSpec spec, OpenRewrite.Core.Recipe recipe) => spec.SetRecipe(recipe).ExpectOutputCompiles();

    private void Rewrites(CSharpPattern pattern, CSharpTemplate template, params SourceSpec[] sources) =>
        RewriteRun(spec => Compiles(spec, new Rewriting(CSharpTemplate.Rewrite(pattern, template))), sources);

    private void RewritesToZero(params SourceSpec[] sources) => Rewrites(
        CSharpPattern.Expression($"new TimeSpan(0)"), CSharpTemplate.Expression($"TimeSpan.Zero"), sources);

    [Fact]
    public void ResolvesNamesAtTheCompilationUnit() => RewriteRun(
        spec => spec.SetRecipe(new Rewriting(new CompilationUnitVisitor())),
        CSharp("class C { object t = new object(); }", "using System;\n\nclass C { object t = TimeSpan.Zero; }"));

    [Fact]
    public void AddsAUsing() => RewritesToZero(CSharp(
        "class C { object t = new System.TimeSpan(0); }",
        "using System;\n\nclass C { object t = TimeSpan.Zero; }"));

    [Theory]
    [InlineData("using System; class C { object t = new TimeSpan(0); }")]
    [InlineData("namespace N { using System; class C { object t = new TimeSpan(0); } }")]
    [InlineData("namespace System.Text { class C { object t = new TimeSpan(0); } }")]
    public void KeepsTheUsingsOfAFileThatSeesTheNamespace(string source) => RewritesToZero(CSharp(
        source, source.Replace("new TimeSpan(0)", "TimeSpan.Zero")));

    [Fact]
    public void KeepsTheUsingsOfAFileWhoseProjectImportsTheNamespace() => RewritesToZero(
        CSharp("class C { object t = new TimeSpan(0); }", "class C { object t = TimeSpan.Zero; }"),
        SharedSources.UsingSystem);

    [Theory]
    // the name is another type's in the file
    [InlineData("class TimeSpan { } class C { object t = new System.TimeSpan(0); }")]
    [InlineData("class C { int TimeSpan = 1; object t = new System.TimeSpan(0); }")]
    [InlineData("using TimeSpan = System.DateTime; class C { object t = new System.TimeSpan(0); }")]
    // a using would make the name of a type the file uses ambiguous
    [InlineData("using Other; class C { Version v; object t = new System.TimeSpan(0); } namespace Other { class Version { } }")]
    public void QualifiesATypeWhoseNameOrUsingWouldClash(string source) => RewritesToZero(CSharp(
        source, source.Replace("new System.TimeSpan(0)", "global::System.TimeSpan.Zero")));

    [Fact]
    public void AddsNoUsingForAnInternalTypeOfAReference() => RewriteRun(
        // The package has an internal System.Value
        spec => spec.SetRecipe(new Rewriting(CSharpTemplate.Rewrite(CSharpPattern.Expression($"\"Value\""),
            CSharpTemplate.Expression($"nameof(Value)", dependencies: new Dictionary<string, string> { ["Microsoft.WindowsDesktop.App.Ref"] = "11.0.0" })))),
        CSharp("class C { int Value = 1; string s = \"Value\"; }", "class C { int Value = 1; string s = nameof(Value); }"));

    [Fact]
    public void QualifiesATypeThatAnotherImportedNamespaceHasToo() => Rewrites(
        CSharpPattern.Expression($"typeof(System.Threading.Thread)"),
        CSharpTemplate.Expression($"typeof(Timer)", usings: ["System.Threading"]),
        CSharp(
            "using System.Threading; using System.Timers; class C { object t = typeof(Thread); }",
            "using System.Threading; using System.Timers; class C { object t = typeof(global::System.Threading.Timer); }"));

    [Fact]
    public void QualifiesATypeWhoseNameIsAGlobalAliasOfAnother() => RewritesToZero(
        CSharp("class C { object t = new System.TimeSpan(0); }", "class C { object t = global::System.TimeSpan.Zero; }"),
        CSharp("global using TimeSpan = System.DateTime;"));

    [Fact]
    public void QualifiesATypeWhoseUsingWouldMakeAnAttributeAmbiguous() => Rewrites(
        CSharpPattern.Expression($"typeof(int)"),
        CSharpTemplate.Expression($"typeof(Component)", usings: ["System.ComponentModel"]),
        CSharp("using Other; [Description] class C { object t = typeof(int); }",
            "using Other; [Description] class C { object t = typeof(global::System.ComponentModel.Component); }"),
        CSharp("namespace Other { class DescriptionAttribute : System.Attribute { } }"));

    [Theory]
    [InlineData("System.Xml.Linq", "Extensions", "System.Xml.XPath", "Extensions")]
    // System.Timers has a Timer too
    [InlineData("System.Threading", "Timer", "System.Timers", "ElapsedEventArgs")]
    public void QualifiesATypeThatClashesWithAnEarlierTemplate(string ns, string type, string otherNs, string otherType) =>
        RewriteRun(
            spec => Compiles(spec, new Rewriting(CSharpTemplate.Rewrite(
                (CSharpPattern.Expression($"\"a\""), CSharpTemplate.Expression($"typeof({Raw.Code(type)})", usings: [ns])),
                (CSharpPattern.Expression($"\"b\""), CSharpTemplate.Expression($"typeof({Raw.Code(otherType)})", usings: [otherNs]))))),
            CSharp("class C { object a = \"a\"; object b = \"b\"; }",
                $"using {ns};\n\nclass C {{ object a = typeof({type}); object b = typeof(global::{otherNs}.{otherType}); }}"));

    [Fact]
    public void QualifiesATypeWhoseNameAnotherBranchDeclares()
    {
        const string source = "#if DEBUG\nclass TimeSpan { }\n#endif\nclass C { object t = new System.TimeSpan(0); }";
        RewriteRun(
            spec => spec
                .SetRecipe(new Rewriting(CSharpTemplate.Rewrite(
                    CSharpPattern.Expression($"new TimeSpan(0)"), CSharpTemplate.Expression($"TimeSpan.Zero"))))
                // only one of the branches is attributed, so the other one isn't rewritten
                .SetValidations(new Validations { ParserShapedTrees = false }),
            CSharp(source, source.Replace("new System.TimeSpan(0)", "global::System.TimeSpan.Zero")));
    }

    [Fact]
    public void AddsAUsingForAGenericTypeAndQualifiesIt()
    {
        var pattern = CSharpPattern.Expression($"new System.Collections.ArrayList()");
        var template = CSharpTemplate.Expression($"new List<String>()");
        const string source = "class C { object l = new System.Collections.ArrayList(); }";

        Rewrites(pattern, template, CSharp(source,
            "using System;\nusing System.Collections.Generic;\n\nclass C { object l = new List<String>(); }"));

        Rewrites(pattern, template, CSharp("using System; class List<T> { } " + source,
            "using System; class List<T> { } class C { object l = new global::System.Collections.Generic.List<String>(); }"));
    }

    [Theory]
    [InlineData("class C { int M(int[] a) => a.Length; }",
        "using System.Linq;\n\nclass C { int M(int[] a) => a.Count(); }")]
    // the file has another type of the name of the class that declares the method
    [InlineData("class Enumerable { } class C { int M(int[] a) => a.Length; }",
        "using System.Linq;\n\nclass Enumerable { } class C { int M(int[] a) => a.Count(); }")]
    // only another namespace imports the method, and names its class
    [InlineData("namespace A { using System.Linq; class D { object o = Enumerable.Empty<int>(); } } namespace B { class C { int M(int[] a) => a.Length; } }",
        "namespace A { using System.Linq; class D { object o = Enumerable.Empty<int>(); } } namespace B { using System.Linq; class C { int M(int[] a) => a.Count(); } }")]
    public void AddsAUsingForAnExtensionMethod(string before, string after) => Rewrites(
        CSharpPattern.Expression($"{Array}.Length"),
        CSharpTemplate.Expression($"{Array}.Count()"),
        CSharp(before, after));

    [Fact]
    public void ResolvesAnAttribute()
    {
        var pattern = CSharpPattern.Attribute($"System.Obsolete");
        var template = CSharpTemplate.Attribute($"Conditional(\"DEBUG\")", usings: ["System.Diagnostics"]);

        Rewrites(pattern, template, CSharp(
            "class C { [System.Obsolete] void M() { } }",
            "using System.Diagnostics;\n\nclass C { [Conditional(\"DEBUG\")] void M() { } }"));

        const string own = "class ConditionalAttribute : System.Attribute { } ";
        Rewrites(pattern, template, CSharp(
            own + "class C { [System.Obsolete] void M() { } }",
            own + "class C { [global::System.Diagnostics.Conditional(\"DEBUG\")] void M() { } }"));
    }

    [Fact]
    public void LeavesCapturedCodeAlone() => Rewrites(
        CSharpPattern.Expression($"object.Equals({Value}, null)"),
        CSharpTemplate.Expression($"Object.ReferenceEquals({Value}, null)"),
        CSharp(
            "class Object { } class C { bool b = object.Equals(new Object(), null); }",
            "class Object { } class C { bool b = global::System.Object.ReferenceEquals(new Object(), null); }"));

    [Fact]
    public void LeavesCapturedVariadicArgumentsAlone()
    {
        var args = Capture.Expression(variadic: new());
        Rewrites(
            CSharpPattern.Expression($"string.Concat({args})"),
            CSharpTemplate.Expression($"String.Join(\"\", {args})"),
            CSharp(
                "class String { } class C { string s = string.Concat(new String(), new String()); }",
                "class String { } class C { string s = global::System.String.Join(\"\", new String(), new String()); }"));
    }

    [Fact]
    public void KeepsTheUsingsOfAFileWithConditionalCodeWhoseProjectImportsTheNamespace()
    {
        const string source = "#if DEBUG\nclass A { }\n#endif\nclass C { object t = new TimeSpan(0); }";
        RewriteRun(
            spec => spec
                .SetRecipe(new Rewriting(CSharpTemplate.Rewrite(
                    CSharpPattern.Expression($"new TimeSpan(0)"), CSharpTemplate.Expression($"TimeSpan.Zero"))))
                // only one of the branches is attributed, so the other one isn't rewritten
                .SetValidations(new Validations { ParserShapedTrees = false }),
            CSharp(source, source.Replace("new TimeSpan(0)", "TimeSpan.Zero")),
            SharedSources.UsingSystem);
    }

    [Theory]
    [InlineData("class D { void File() { } object t() => typeof(int); }")]
    [InlineData("class D : B { object t() => typeof(int); }")]
    public void QualifiesATypeWhoseNameIsAMemberOfAnEnclosingType(string source) => Rewrites(
        CSharpPattern.Expression($"typeof(int)"),
        CSharpTemplate.Expression($"File.Exists(\"\")", usings: ["System.IO"]),
        CSharp("using System.IO; " + source,
            "using System.IO; " + source.Replace("typeof(int)", "global::System.IO.File.Exists(\"\")")),
        CSharp("class B { public void File() { } }"));

    [Fact]
    public void ParenthesizesAQualifiedNameInAnInterpolation()
    {
        RewritesToZero(CSharp(
            "class TimeSpan { } class C { string t = $\"{new System.TimeSpan(0)}\"; }",
            "class TimeSpan { } class C { string t = $\"{(global::System.TimeSpan.Zero)}\"; }"));

        Rewrites(CSharpPattern.Expression($"typeof(int)"), CSharpTemplate.Expression("$\"{TimeSpan.Zero}\""), CSharp(
            "class TimeSpan { } class C { object t = typeof(int); }",
            "class TimeSpan { } class C { object t = $\"{(global::System.TimeSpan.Zero)}\"; }"));
    }

    [Fact]
    public void AddsNoUsingForCodeATemplateWritesBack() => Rewrites(
        CSharpPattern.Expression($"{Array}.Count()"),
        CSharpTemplate.Expression($"{Array}.Count()"),
        CSharp("using static System.Linq.Enumerable; class C { int M(int[] a) => a.Count(); }"));

    [Fact]
    public void QualifiesATypeInAFileWithNoPlaceForAUsing()
    {
        const string source =
            "#if !DEBUG\nglobal using System.IO;\n#endif\nglobal using System.Text;\nclass C { object t = new System.TimeSpan(0); }";
        RewriteRun(
            // only one of the branches is attributed, so the other one isn't rewritten
            spec => spec.SetRecipe(new Rewriting(new ZeroVisitor())).SetValidations(new Validations { ParserShapedTrees = false }),
            CSharp(source, source.Replace("new System.TimeSpan(0)", "global::System.TimeSpan.Zero")));
    }

    [Theory]
    [InlineData("TimeSpan.Zero")]
    [InlineData("new int[0].Count()")]
    public void AddsNoUsingForADiscardedResult(string code) => RewriteRun(
        spec => spec.SetRecipe(new Rewriting(new DiscardingVisitor(CSharpTemplate.Expression(code)))),
        CSharp("class C { object t = new object(); }"));

    [Fact]
    public void ResolvesNamesWhereAGivenCursorIs() => RewriteRun(
        spec => Compiles(spec, new Rewriting(new ReturnedZeroVisitor())),
        CSharp("class C { object M() { return /*zero*/ new System.TimeSpan(0); } }",
            "using System;\n\nclass C { object M() { return /*zero*/ TimeSpan.Zero; } }"),
        CSharp("class D { class TimeSpan { } object M() { return new System.TimeSpan(0); } }",
            "class D { class TimeSpan { } object M() { return global::System.TimeSpan.Zero; } }"));

    [Fact]
    public void ApplyWithACursorAddsNothing() => RewriteRun(
        spec => spec.SetRecipe(new Rewriting(new CursorVisitor())),
        CSharp("class C { object t = new System.TimeSpan(0); }", "class C { object t = TimeSpan.Zero; }"));

    private sealed class DiscardingVisitor(CSharpTemplate template) : CSharpVisitor<ExecutionContext>
    {
        public override J VisitNewClass(NewClass creation, ExecutionContext ctx)
        {
            template.Apply(this);
            return creation;
        }
    }

    private sealed class CursorVisitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitNewClass(NewClass creation, ExecutionContext ctx) =>
            CSharpTemplate.Expression($"TimeSpan.Zero").Apply(Cursor)!;
    }

    private sealed class ReturnedZeroVisitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitReturn(Return ret, ExecutionContext ctx) =>
            ret.Expression is NewClass creation
                ? ret.WithExpression((Expression)CSharpTemplate.Expression($"TimeSpan.Zero")
                    .Apply(this, cursor: new Cursor(Cursor, creation))!)
                : ret;
    }

    private sealed class ZeroVisitor : CSharpVisitor<ExecutionContext>
    {
        public override J VisitNewClass(NewClass creation, ExecutionContext ctx) =>
            CSharpTemplate.Expression($"TimeSpan.Zero").Apply(this)!;
    }

    private sealed class Rewriting(CSharpVisitor<ExecutionContext> visitor) : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Rewrite";
        public override string Description => "Rewrites with the visitor of the test.";
        public override ITreeVisitor<ExecutionContext> GetVisitor() => visitor;
    }

    private sealed class CompilationUnitVisitor : CSharpVisitor<ExecutionContext>
    {
        private J? _zero;

        public override J VisitCompilationUnit(CompilationUnit unit, ExecutionContext ctx)
        {
            _zero = CSharpTemplate.Expression($"TimeSpan.Zero").Apply(this);
            return base.VisitCompilationUnit(unit, ctx);
        }

        public override J VisitNewClass(NewClass creation, ExecutionContext ctx) => J.SetPrefix(_zero!, creation.Prefix);
    }
}
