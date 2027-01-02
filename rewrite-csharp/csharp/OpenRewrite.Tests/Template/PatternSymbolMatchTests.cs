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
using OpenRewrite.CSharp.Template;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Template;

/// <summary>
/// A pattern matches the symbol it names, not another symbol with the same simple name. Each source holds the
/// real API next to its namesake, so that a test also fails when the real API stops matching.
/// </summary>
public class PatternSymbolMatchTests : RewriteTest
{
    [Fact]
    public void StaticMethodDoesNotMatchNamesakeOnAnotherType() =>
        AssertFinds(CSharpPattern.Expression($"Math.Abs({Capture.Expression()})"),
            """
            using System;
            class Real { int M(int i) => /*~~>*/Math.Abs(i); }
            namespace My
            {
                static class Math { public static int Abs(int i) => i; }
                class T { int M(int i) => Math.Abs(i); }
            }
            """);

    [Fact]
    public void ExtensionMethodDoesNotMatchNamesakeOnAnotherType()
    {
        var xs = Capture.Expression("xs", type: "IEnumerable<int>");
        AssertFinds(CSharpPattern.Expression($"{xs}.Count()", usings: ["System.Linq", "System.Collections.Generic"]),
            """
            using System.Collections.Generic;
            using System.Linq;
            class Real { int M(IEnumerable<int> xs) => /*~~>*/xs.Count(); }
            namespace My
            {
                static class Extensions { public static int Count(this IEnumerable<int> xs) => 0; }
                class T { int M(IEnumerable<int> xs) => xs.Count(); }
            }
            """);
    }

    [Fact]
    public void ExtensionMethodDoesNotMatchInstanceMethod()
    {
        var xs = Capture.Expression("xs", type: "IEnumerable<int>");
        AssertFinds(CSharpPattern.Expression($"{xs}.Count()", usings: ["System.Linq", "System.Collections.Generic"]),
            """
            using System.Collections.Generic;
            using System.Linq;
            class Real { int M(List<int> xs) => /*~~>*/xs.Count(); }
            class Bag : List<int> { public int Count() => 0; }
            class T { int M(Bag xs) => xs.Count(); }
            """);
    }

    [Fact]
    public void ConstructorDoesNotMatchNamesakeType() =>
        AssertFinds(CSharpPattern.Expression("new Random()"),
            """
            using System;
            class Real { object M() => /*~~>*/new Random(); }
            namespace My
            {
                class Random { }
                class T { object M() => new Random(); }
            }
            """);

    [Fact]
    public void GenericConstructorDoesNotMatchNamesakeType() =>
        AssertFinds(CSharpPattern.Expression("new List<int>()", usings: ["System.Collections.Generic"]),
            """
            using System.Collections.Generic;
            class Real { object M() => /*~~>*/new List<int>(); }
            namespace My
            {
                class List<T> { }
                class T { object M() => new List<int>(); }
            }
            """);

    [Fact]
    public void ConstructorMatchesTargetTypedNew() =>
        AssertFinds(CSharpPattern.Expression("new Guid()"),
            """
            using System;
            class Real { Guid a = /*~~>*/new(); Guid? b = /*~~>*/new(); Guid c = new("0"); Guid d = new() { }; object e = new(); }
            namespace My
            {
                struct Guid { }
                class T { Guid a = new(); }
            }
            """);

    [Fact]
    public void GenericConstructorMatchesTargetTypedNewOfSameTypeArguments() =>
        AssertFinds(CSharpPattern.Expression("new Dictionary<string, List<int>>()", usings: ["System.Collections.Generic"]),
            """
            using System.Collections.Generic;
            class T
            {
                Dictionary<string, List<int>> a = /*~~>*/new();
                Dictionary<string, List<long>> b = new();
                Dictionary<object, List<int>> c = new();
            }
            """);

    [Fact]
    public void ConstructorDoesNotMatchUnresolvedTargetTypedNew() =>
        RewriteRun(
            spec => spec.SetRecipe(new VisitorRecipe(CSharpPattern.Find(CSharpPattern.Expression("new Missing()"))))
                .ExpectInputCompiles(expectedErrors: ["CS0246"]),
            CSharp(
                "class T { Missing a = new Missing(); Missing b = new(); }",
                "class T { Missing a = /*~~>*/new Missing(); Missing b = new(); }"));

    [Fact]
    public void ConstructorArgumentsAreCapturedFromTargetTypedNew()
    {
        var text = Capture.Expression();
        RewriteRun(
            spec => spec.SetRecipe(new VisitorRecipe(CSharpTemplate.Rewrite(
                CSharpPattern.Expression($"new Uri({text})"), CSharpTemplate.Expression($"new Uri({text}, UriKind.Absolute)")))),
            CSharp(
                "using System; class T { Uri a = new(\"a:b\"); }",
                "using System; class T { Uri a = new Uri(\"a:b\", UriKind.Absolute); }"));
    }

    [Fact]
    public void AttributeDoesNotMatchNamesakeType() =>
        AssertFinds(CSharpPattern.Attribute("Obsolete"),
            """
            using System;
            class Real { [/*~~>*/Obsolete] void M() { } }
            namespace My
            {
                class ObsoleteAttribute : Attribute { }
                class T { [Obsolete] void M() { } }
            }
            """);

    [Fact]
    public void TypeDoesNotMatchParameterOfThatName() =>
        AssertFinds(CSharpPattern.Expression("Console.WriteLine(\"a\")"),
            """
            using System;
            class Log { public void WriteLine(string s) { } }
            class Real { void M() { /*~~>*/Console.WriteLine("a"); } }
            class T { void M(Log Console) { Console.WriteLine("a"); } }
            """);

    [Fact]
    public void StaticMemberMatchesOnceAndNotItsNamesakeOnAnotherType() =>
        AssertFinds(CSharpPattern.Expression("DateTime.Now"),
            """
            using System;
            class Real { object M() => /*~~>*/DateTime.Now; }
            namespace My
            {
                static class DateTime { public static object Now => null; }
                class T { object M() => DateTime.Now; }
            }
            """);

    [Fact]
    public void BareStaticMemberMatchesQualifiedAccessOnceAndNotItsNamesake() =>
        AssertFinds(CSharpPattern.Expression("Now", usings: ["static System.DateTime"]),
            """
            using System;
            class T { object M() => /*~~>*/DateTime.Now; }
            class U { static object Now => null; object M() => Now; }
            """);

    [Fact]
    public void RewritesStaticMemberAccess() =>
        RewriteRun(
            spec => spec.SetRecipe(new VisitorRecipe(CSharpTemplate.Rewrite(
                CSharpPattern.Expression("DateTime.Now"), CSharpTemplate.Expression($"DateTime.UtcNow")))),
            CSharp(
                """
                using System;
                class T { DateTime M() => DateTime.Now; }
                """,
                """
                using System;
                class T { DateTime M() => DateTime.UtcNow; }
                """));

    [Fact]
    public void ThisMatchesInAnyClass() =>
        AssertFinds(CSharpPattern.Expression("this.ToString()"),
            """
            class T { string M() => /*~~>*/this.ToString(); }
            """);

    [Fact]
    public void ClassNameAloneMatchesKeyword() =>
        AssertFinds(CSharpPattern.Expression("String"),
            """
            using System;
            class T { object A() => typeof(/*~~>*/string); object B() => typeof(/*~~>*/String); }
            """);

    [Theory]
    [InlineData("string.Empty")]
    [InlineData("String.Empty")]
    public void StaticMemberMatchesThroughKeywordAndClassName(string pattern) =>
        AssertFinds(CSharpPattern.Expression(pattern),
            """
            using System;
            class T { object A() => /*~~>*/string.Empty; object B() => /*~~>*/String.Empty; }
            """);

    [Theory]
    [InlineData("bool", "Boolean")]
    [InlineData("byte", "Byte")]
    [InlineData("sbyte", "SByte")]
    [InlineData("char", "Char")]
    [InlineData("decimal", "Decimal")]
    [InlineData("double", "Double")]
    [InlineData("float", "Single")]
    [InlineData("int", "Int32")]
    [InlineData("uint", "UInt32")]
    [InlineData("nint", "IntPtr")]
    [InlineData("nuint", "UIntPtr")]
    [InlineData("long", "Int64")]
    [InlineData("ulong", "UInt64")]
    [InlineData("short", "Int16")]
    [InlineData("ushort", "UInt16")]
    [InlineData("string", "String")]
    [InlineData("object", "Object")]
    public void KeywordAndClassNameAreTheSameType(string keyword, string className)
    {
        var source =
            $$"""
            using System;
            class Real { object A() => /*~~>*/typeof({{keyword}}); object B() => /*~~>*/typeof({{className}}); object C() => /*~~>*/typeof(System.{{className}}); }
            namespace My
            {
                class {{className}} { }
                class T { object M() => typeof({{className}}); }
            }
            """;
        AssertFinds(CSharpPattern.Expression($"typeof({Raw.Code(keyword)})"), source);
        AssertFinds(CSharpPattern.Expression($"typeof({Raw.Code(className)})"), source);
    }

    [Fact]
    public void DynamicMemberDoesNotMatchAnotherDynamicMember() =>
        AssertFinds(CSharpPattern.Expression($"{Capture.Expression("d", type: "dynamic")}.Name"),
            """
            class T { object A(dynamic d) => /*~~>*/d.Name; object B(dynamic d) => d.Other; }
            """);

    [Fact]
    public void KeywordAloneMatchesQualifiedClassNameOnce() =>
        AssertFinds(CSharpPattern.Expression("string"),
            """
            class T { object M() => typeof(/*~~>*/System.String); }
            """);

    [Theory]
    [InlineData("static int Twice(int i) => i * 2;")]
    [InlineData("static int Count;")]
    [InlineData("static int Size { get; set; }")]
    [InlineData("class Nested { }")]
    [InlineData("enum Color { Red }")]
    public void DeclarationMatchesInAnyClass(string member) =>
        AssertFinds(CSharpPattern.ClassMember(member),
            $$"""
            class T { /*~~>*/{{member}} }
            """);

    [Fact]
    public void StaticLocalFunctionMatchesInAnyClass() =>
        AssertFinds(CSharpPattern.Statement("static int Twice(int i) => i * 2;"),
            """
            class T { void M() { /*~~>*/static int Twice(int i) => i * 2; } }
            """);

    private void AssertFinds(CSharpPattern pattern, string marked) =>
        RewriteRun(
            spec => spec.SetRecipe(new VisitorRecipe(CSharpPattern.Find(pattern))),
            CSharp(marked.Replace("/*~~>*/", ""), marked));
}

file class VisitorRecipe(ITreeVisitor<ExecutionContext> visitor) : OpenRewrite.Core.Recipe
{
    public override string DisplayName => "Run a visitor";
    public override string Description => "Runs the given visitor.";
    public override ITreeVisitor<ExecutionContext> GetVisitor() => visitor;
}
