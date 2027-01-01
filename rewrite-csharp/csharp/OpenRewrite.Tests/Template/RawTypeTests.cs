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
/// A type that a recipe has as a <see cref="JavaType"/> in a template or a capture.
/// </summary>
public class RawTypeTests : RewriteTest
{
    [Theory]
    [InlineData("int")]
    [InlineData("string")]
    [InlineData("object")]
    [InlineData("decimal")]
    [InlineData("int?")]
    [InlineData("S?")]
    [InlineData("T[][]")]
    [InlineData("(int, A)")]
    [InlineData("A")]
    [InlineData("Own<List<A>>")]
    [InlineData("Outer.Inner")]
    [InlineData("Outer.Generic<int>")]
    public void ATypeIsWrittenAsInTheFile(string type) => RewriteRun(
        spec => spec.SetRecipe(new WriteTypeOfArgument()),
        CSharp(In($"{type} x", "typeof(void)"), In($"{type} x", $"typeof({type})")));

    [Fact]
    public void ATypeOfAnotherNamespaceGetsItsUsing() => RewriteRun(
        spec => spec.SetRecipe(new WriteTypeOfArgument()),
        CSharp("namespace Lib { class Own { } class Source { public static Own Value; } }"),
        CSharp(
            """
            class C
            {
                object M() => System.Tuple.Create(Lib.Source.Value, typeof(void));
            }
            """,
            """
            using Lib;

            class C
            {
                object M() => System.Tuple.Create(Lib.Source.Value, typeof(Own));
            }
            """));

    [Fact]
    public void ATypeWhoseShortNameIsTakenIsQualified() => RewriteRun(
        spec => spec.SetRecipe(new WriteTypeOfArgument()),
        CSharp(
            """
            class Timer { }
            class C
            {
                Timer own;
                object M(System.Threading.Timer x) => System.Tuple.Create(x, typeof(void));
            }
            """,
            """
            class Timer { }
            class C
            {
                Timer own;
                object M(System.Threading.Timer x) => System.Tuple.Create(x, typeof(global::System.Threading.Timer));
            }
            """));

    [Theory]
    [InlineData("var x = new { A = 1 };")]
    [InlineData("Nested<int>.Inner x = null;")]
    public void ATypeWithoutASpellingIsNull(string declaration) => RewriteRun(
        spec => spec.SetRecipe(new WriteTypeOfArgument()),
        CSharp($"class Nested<T> {{ public class Inner {{ }} }} class C {{ void M() {{ {declaration} object o = System.Tuple.Create(x, typeof(void)); }} }}"));

    [Fact]
    public void AClassNamesItselfWithItsTypeParameters() => RewriteRun(
        spec => spec.SetRecipe(new WriteEnclosingClass()),
        CSharp("class C<T> { object o = typeof(void); }", "class C<T> { object o = typeof(C<T>); }"));

    [Fact]
    public void APatternMatchesAType()
    {
        var type = Raw.Type(JavaType.Primitive.Of(JavaType.PrimitiveKind.Int))!;
        RewriteRun(
            spec => spec.SetRecipe(new RewriteRecipe(CSharpTemplate.Rewrite(
                CSharpPattern.Expression($"typeof({type})"), CSharpTemplate.Expression($"typeof({type}[])")))),
            CSharp("class C { object o = typeof(int), p = typeof(long); }", "class C { object o = typeof(int[]), p = typeof(long); }"));
    }

    [Fact]
    public void ACaptureIsDeclaredWithAType() => RewriteRun(
        spec => spec.SetRecipe(new CountThroughList()),
        CSharp(In("Numbers x", "typeof(void)"), In("Numbers x", "x.Count")));

    [Fact]
    public void ACaptureOnlyMatchesValuesOfItsType()
    {
        var number = Capture.Expression(type: JavaType.Primitive.Of(JavaType.PrimitiveKind.Int));
        RewriteRun(
            spec => spec.SetRecipe(new RewriteRecipe(CSharpTemplate.Rewrite(
                CSharpPattern.Expression($"{number}.ToString()"), CSharpTemplate.Expression($"Convert.ToString({number})")))),
            CSharp(
                "using System; class C { string M(int i, Guid g) => i.ToString() + g.ToString(); }",
                "using System; class C { string M(int i, Guid g) => Convert.ToString(i) + g.ToString(); }"));
    }

    private static string In(string parameter, string argument) =>
        "using System; using System.Collections.Generic; class A { } class Own<T> { } class Numbers : List<int> { } " +
        "class Outer { public class Inner { } public class Generic<T> { } } " +
        $"class C {{ object M<T, S>({parameter}) where S : struct => Tuple.Create(x, {argument}); }}";

    private class RewriteRecipe(CSharpVisitor<ExecutionContext> visitor) : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Rewrite";
        public override string Description => "Runs a visitor.";
        public override ITreeVisitor<ExecutionContext> GetVisitor() => visitor;
    }

    /// <summary>Replaces a <c>typeof(void)</c> after the first argument of <c>Tuple.Create</c>.</summary>
    private abstract class SecondArgument : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Second argument";
        public override string Description => "Writes the second argument from the first.";
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor(this);

        protected abstract J? Write(Expression first, CSharpVisitor<ExecutionContext> visitor, Cursor cursor);

        private class Visitor(SecondArgument recipe) : CSharpVisitor<ExecutionContext>
        {
            public override J VisitMethodInvocation(MethodInvocation call, ExecutionContext ctx)
            {
                if (call.Name.SimpleName != "Create" || call.Arguments.Elements is not [var first, { Element: TypeOf { Clazz.Tree.Element: Primitive { Kind: JavaType.PrimitiveKind.Void } } } second] ||
                    recipe.Write(first.Element, this, new Cursor(Cursor, second.Element)) is not Expression written)
                    return call;
                return Retype(call.WithArguments(call.Arguments.WithElements([first, second.WithElement(written)])));
            }

            /// <summary>The call with the method the compiler picks for the new argument.</summary>
            private MethodInvocation Retype(MethodInvocation call)
            {
                var a = Capture.Expression();
                var b = Capture.Expression();
                var typed = (MethodInvocation)CSharpTemplate.Expression($"Tuple.Create({a}, {b})").Apply(this, MatchResult.Of(
                    (a, (J)call.Arguments.Elements[0].Element), (b, (J)call.Arguments.Elements[1].Element)))!;
                return call.WithMethodType(typed.MethodType).WithName(call.Name.WithType(typed.MethodType));
            }
        }
    }

    private class WriteTypeOfArgument : SecondArgument
    {
        protected override J? Write(Expression first, CSharpVisitor<ExecutionContext> visitor, Cursor cursor) =>
            Raw.Type(first.Type) is { } type ? CSharpTemplate.Expression($"typeof({type})").Apply(visitor, cursor: cursor) : null;
    }

    private class CountThroughList : SecondArgument
    {
        protected override J? Write(Expression first, CSharpVisitor<ExecutionContext> visitor, Cursor cursor)
        {
            var list = Capture.Expression(type: ((JavaType.Class)first.Type!).Supertype!);
            return CSharpTemplate.Expression($"{list}.Count").Apply(visitor, MatchResult.Of((list, (J)first)), cursor: cursor);
        }
    }

    private class WriteEnclosingClass : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Enclosing class";
        public override string Description => "Writes the class around a typeof(void).";
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor();

        private class Visitor : CSharpVisitor<ExecutionContext>
        {
            public override J VisitTypeOf(TypeOf typeOf, ExecutionContext ctx) =>
                typeOf.Clazz.Tree.Element is Primitive
                    ? CSharpTemplate.Expression($"typeof({Raw.Type(Cursor.FirstEnclosing<ClassDeclaration>()!.Type)!})").Apply(this)!
                    : typeOf;
        }
    }
}
