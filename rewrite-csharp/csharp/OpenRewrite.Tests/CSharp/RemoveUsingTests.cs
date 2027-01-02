/*
 * Copyright 2027 the original author or authors.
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
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

public class RemoveUsingTests : RewriteTest
{
    private static string Remove(string source, string type)
    {
        var cu = Parse(source);
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        return new CSharpPrinter<object>().Print(new RemoveUsing<int>(type).Visit(cu, 0)!);
    }

    private static void AssertKept(string source, string type) => Assert.Equal(source, Remove(source, type));

    [Theory]
    [InlineData("using System.Text;", "System.Text.StringBuilder")]
    [InlineData("using System.Linq;", "System.Linq.*")]
    [InlineData("using static System.Math;", "System.Math")]
    [InlineData("using Builder = System.Text.StringBuilder;", "System.Text.StringBuilder")]
    [InlineData("using T = System.Text;", "System.Text.StringBuilder")]
    public void RemovesAUsingThatNothingNeeds(string directive, string type)
    {
        var source = $$"""
            using System.IO;
            {{directive}}

            class C { Stream s; int Max(int a) => a; }
            """;

        Assert.Equal(
            """
            using System.IO;

            class C { Stream s; int Max(int a) => a; }
            """, Remove(source, type));
    }

    [Theory]
    // another type of the namespace
    [InlineData("using System.Text;", "Encoding e;", "System.Text.StringBuilder")]
    [InlineData("using System.Collections.Generic;", "List<int> l;", "System.Collections.Generic.Dictionary`2")]
    // the type behind a keyword, written by its name
    [InlineData("using System;", "Int32 i;", "System.Guid")]
    [InlineData("using System;", "Object o;", "System.Guid")]
    // an attribute without its suffix
    [InlineData("using System;", "[Obsolete] void M() { }", "System.Guid")]
    // extension methods: called, called conditionally, and named without a call
    [InlineData("using System.Linq;", "int M(int[] a) => a.Count();", "System.Linq.Enumerable")]
    [InlineData("using System.Linq;", "int? M(int[] a) => a?.Count();", "System.Linq.Enumerable")]
    [InlineData("using System.Linq;", "System.Func<int> M(int[] a) => a.Count;", "System.Linq.*")]
    [InlineData("using System.Linq;", "System.Func<object> M(object[] a) => a.First<object>;", "System.Linq.*")]
    // extension methods that a query calls
    [InlineData("using System.Linq;", "object M(int[] a) => from i in a select i;", "System.Linq.Enumerable")]
    // members and nested types of a static using
    [InlineData("using static System.Math;", "int M(int a) => Abs(a);", "System.Math")]
    [InlineData("using static System.Math;", "double d = PI;", "System.Math")]
    [InlineData("using static System.Math;", "System.Func<int, int> f = Abs;", "System.Math")]
    [InlineData("using static System.Environment;", "SpecialFolder f;", "System.Environment")]
    [InlineData("using static System.Linq.Enumerable;", "int M(int[] a) => a.Count();", "System.Linq.Enumerable")]
    [InlineData("using Builder = System.Text.StringBuilder;", "Builder b;", "System.Text.StringBuilder")]
    [InlineData("using OldAttribute = System.ObsoleteAttribute;", "[Old] void M() { }", "System.ObsoleteAttribute")]
    [InlineData("using T = System.Text;", "T.Encoding e;", "System.Text.StringBuilder")]
    [InlineData("using T = System.Text;", "T::Encoding e;", "System.Text.StringBuilder")]
    // only a documentation comment names it
    [InlineData("using System.Text;", "/// <summary><see cref=\"Encoding\"/></summary>\n    void M() { }", "System.Text.StringBuilder")]
    [InlineData("using System.Linq;", "object M() => Missing().First();", "System.Linq.*")]
    // a name without a type, as a recipe may have written it
    [InlineData("using System.Missing;", "Widget w;", "System.Missing.Widget")]
    [InlineData("using System.Missing;", "[Widget] void M() { }", "System.Missing.WidgetAttribute")]
    // other files can need it
    [InlineData("global using System.Text;", "", "System.Text.StringBuilder")]
    public void KeepsAUsingThatIsNeeded(string directive, string member, string type) =>
        AssertKept($$"""
            {{directive}}

            class C
            {
                {{member}}
            }
            """, type);

    [Theory]
    [InlineData("System.Text.StringBuilder b;")]
    [InlineData("global::System.Text.StringBuilder b;")]
    [InlineData("int M() { var b = C.Make(); return b.Length; }")]
    [InlineData("int M(C StringBuilder) => 1;")]
    public void NamesThatDoNotNeedTheUsingDoNotKeepIt(string member)
    {
        var rest = $$"""
            class C
            {
                internal static System.Text.StringBuilder Make() => null;
                {{member}}
            }
            """;

        Assert.Equal(rest, Remove("using System.Text;\n\n" + rest, "System.Text.StringBuilder").TrimStart());
    }

    [Theory]
    [InlineData("static class E { public static System.Runtime.CompilerServices.TaskAwaiter GetAwaiter(this int i) => default; }",
        "async System.Threading.Tasks.Task M() { await 1; }")]
    [InlineData("static class E { public static System.Collections.Generic.IEnumerator<int> GetEnumerator(this int i) => null; }",
        "void M() { foreach (var x in 3) { } }")]
    [InlineData("static class E { public static void Deconstruct(this int i, out int a, out int b) { a = b = i; } }",
        "void M() { var (a, b) = 1; }")]
    [InlineData("static class E { public static void Deconstruct(this int i, out int a, out int b) { a = b = i; } }",
        "void M(int[] l) { foreach (var (a, b) in l) { } }")]
    [InlineData("static class E { public static void Add(this System.Collections.Generic.Stack<int> s, int i) { } }",
        "object M() => new System.Collections.Generic.Stack<int> { 1 };")]
    [InlineData("static class E { extension(int i) { public int Twice => i * 2; } }", "int M() => 1.Twice;")]
    [InlineData("static class E { extension(int i) { public int Plus(int j) => i + j; } }", "int M() => 1.Plus(2);")]
    public void KeepsTheUsingOfAnExtensionThatIsCalledWithoutItsName(string extension, string member) =>
        AssertKept($$"""
            using Ext;

            namespace App { class C { {{member}} } }
            namespace Ext { {{extension}} }
            """, "Ext.E");

    [Fact]
    public void EachNamespaceKeepsTheUsingsItNeeds()
    {
        var after = Remove(
            """
            using System.Text;

            namespace A
            {
                using System.Text;
                using System.IO;

                class C { Stream s; }
            }

            namespace B
            {
                using System.Text;

                class C { Encoding e; }
            }
            """, "System.Text.StringBuilder");

        Assert.Equal(
            """
            using System.Text;

            namespace A
            {
                using System.IO;

                class C { Stream s; }
            }

            namespace B
            {
                using System.Text;

                class C { Encoding e; }
            }
            """, after);
    }

    [Fact]
    public void AStaticUsingAlsoImportsInheritedMembers() =>
        AssertKept(
            """
            using static N.Derived;

            class C { int i = Make(); }
            namespace N
            {
                class Base { public static int Make() => 1; }
                class Derived : Base { }
            }
            """, "N.Derived");

    [Fact]
    public void UsingsInsideANamespaceCanNeedOneOutsideIt() =>
        AssertKept(
            """
            using System.Text;

            namespace A
            {
                using E = Encoding;

                class C { E e; }
            }
            """, "System.Text.StringBuilder");

    [Fact]
    public void ANamespaceNeedsNoUsingForItsOwnTypes()
    {
        var after = Remove(
            """
            using A;

            namespace A { class T { } }
            namespace A.B { class C { T t; } }
            """, "A.T");

        Assert.Equal(
            """
            namespace A { class T { } }
            namespace A.B { class C { T t; } }
            """, after);
    }

    [Theory]
    [InlineData( // the header stays, and the next using takes the place of the first
        "// License\n\nusing System.Text;\nusing System.IO;\n\n",
        "// License\n\nusing System.IO;\n\n")]
    [InlineData( // comments above and behind the using
        "using System.IO;\n// above\nusing System.Text; // behind\nusing System.Linq;\n\n",
        "using System.IO;\n// above\n// behind\nusing System.Linq;\n\n")]
    [InlineData(
        "using System.IO;\nusing System.Text; // behind\nusing System.Linq;\n\n",
        "using System.IO;\n// behind\nusing System.Linq;\n\n")]
    [InlineData( // the blank line between groups
        "using System.IO;\n\nusing System.Text;\nusing System.Linq;\n\n",
        "using System.IO;\n\nusing System.Linq;\n\n")]
    [InlineData(
        "using System.IO;\n// above\nusing System.Text;\n\n",
        "using System.IO;\n// above\n\n")]
    [InlineData(
        "extern alias X;\nusing System.Text;\n\n",
        "extern alias X;\n\n")]
    [InlineData(
        "#region Usings\nusing System.Text;\n#endregion\n\n",
        "#region Usings\n#endregion\n\n")]
    [InlineData(
        "#region Usings\nusing System.Text;\nusing System.IO;\n#endregion\n\n",
        "#region Usings\nusing System.IO;\n#endregion\n\n")]
    public void KeepsCommentsAndTheLayout(string usings, string expected)
    {
        const string rest = "class C { }\n";

        Assert.Equal(expected + rest, Remove(usings + rest, "System.Text.StringBuilder"));
    }

    [Fact]
    public void AssemblyAttributesAndTheEndOfTheFileFollowTheUsings()
    {
        Assert.Equal("[assembly: System.CLSCompliant(true)]\n",
            Remove("using System.Text;\n\n[assembly: System.CLSCompliant(true)]\n", "System.Text.StringBuilder"));

        Assert.Equal("// behind\n", Remove("using System.Text; // behind\n", "System.Text.StringBuilder"));
    }

    [Theory]
    [InlineData("int i;", "int j;", false)]
    [InlineData("Encoding e;", "int j;", true)]
    // the branch that isn't compiled has no types, so a name that only it has can come from any using
    [InlineData("int i;", "Encoding e;", true)]
    [InlineData("int i;", "object o = \"\".Unknown();", true)]
    public void AFileWithConditionalBlocksKeepsWhatABranchMayNeed(string compiled, string other, bool kept)
    {
        var rest = $$"""
            class C
            {
            #if !OTHER
                {{compiled}}
            #else
                {{other}}
            #endif
            }
            """;
        var source = "using System.Text;\n\n" + rest;

        Assert.Equal(kept ? source : rest, Remove(source, "System.Text.StringBuilder"));
    }

    [Fact]
    public void AUsingOfOnlySomeConfigurationsStays() =>
        AssertKept(
            """
            #if OTHER
            using System.Text;
            #endif

            class C { }
            """, "System.Text.StringBuilder");

    [Fact]
    public void MaybeRemoveUsingLooksAtTheFileAfterTheVisit()
    {
        var cu = Parse(
            """
            using System.Text;

            class C
            {
                StringBuilder a;
                StringBuilder b;
            }
            """);

        var result = new FieldRemover().Visit(cu, 0);

        Assert.Equal(
            """
            class C
            {
            }
            """, new CSharpPrinter<object>().Print(result!));
    }

    private sealed class FieldRemover : CSharpVisitor<int>
    {
        public override J? VisitVariableDeclarations(VariableDeclarations declarations, int p)
        {
            MaybeRemoveUsing("System.Text.StringBuilder");
            return null;
        }
    }
}
