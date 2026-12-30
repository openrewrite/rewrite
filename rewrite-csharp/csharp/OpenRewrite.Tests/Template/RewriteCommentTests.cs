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
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Template;

public class RewriteCommentTests
{
    private static readonly Capture<Expression> X = Capture.Expression();
    private static readonly Capture<Expression> Y = Capture.Expression();
    private static readonly Capture<Expression> Args = Capture.Expression(variadic: new());
    private static readonly Capture<Identifier> Name = Capture.Name();

    private static readonly CSharpVisitor<ExecutionContext> Multiply = CSharpTemplate.Rewrite(
        CSharpPattern.Expression($"Math.Max({X}, {Y})"), CSharpTemplate.Expression($"{X} * {Y}"));

    private static readonly CSharpVisitor<ExecutionContext> Unwrap = CSharpTemplate.Rewrite(
        CSharpPattern.Expression($"Math.Abs({X})"), CSharpTemplate.Expression($"{X}"));

    private static readonly CSharpVisitor<ExecutionContext> Square = CSharpTemplate.Rewrite(
        CSharpPattern.Expression($"Math.Pow({X}, 2)"), CSharpTemplate.Expression($"{X} * /* again */ {X}"));

    private static readonly CSharpVisitor<ExecutionContext> Concat = CSharpTemplate.Rewrite(
        CSharpPattern.Expression($"string.Join(\"\", {Args})"), CSharpTemplate.Expression($"string.Concat({Args})"));

    private static readonly CSharpVisitor<ExecutionContext> Member = CSharpTemplate.Rewrite(
        CSharpPattern.Expression($"int.Parse(C.{Name})"), CSharpTemplate.Expression($"nameof(C.{Name})"));

    [Theory]
    [InlineData("Math.Max(/* c */ a, b)", "/* c */ a * b")]
    [InlineData("Math.Max(a, /* c */ b)", "a * /* c */ b")]
    [InlineData("Math.Max(a, // c\n            b)", "a * // c\n            b")]
    [InlineData("Math.Max(/* c */ a + 1, b)", "/* c */ (a + 1) * b")]
    [InlineData("Math.Max(a + /* c */ 1, b)", "(a + /* c */ 1) * b")]
    public void KeepsCommentsOfCaptures(string before, string after) =>
        Assert.Equal(after, Rewrite(Multiply, before));

    [Theory]
    [InlineData("Math.Max(a /* c */, b)", "a * b")]
    [InlineData("Math /* c */ .Max(a, b)", "a * b")]
    [InlineData("Math.Max /* c */ (a, b)", "a * b")]
    [InlineData("Math.Max(a,\n#pragma warning disable CS0168\n            b)", "a *\n#pragma warning disable CS0168\n            b")]
    public void RewritesCodeWhoseCommentsTheTemplateLoses(string before, string after) =>
        Assert.Equal(after, Rewrite(Multiply, before));

    [Fact]
    public void LeavesCodeWithConditionalBranches()
    {
        const string code = "Math.Max(a,\n#if DEBUG\n            b\n#else\n            a\n#endif\n            )";
        Assert.Equal(code, Rewrite(Multiply, code));
    }

    [Fact]
    public void KeepsCommentsBeforeTheMatch() =>
        Assert.Equal("/* c */ a * b", Rewrite(Multiply, "/* c */ Math.Max(a, b)"));

    [Fact]
    public void RewritesWhenTheResultIsTheCapture()
    {
        Assert.Equal("a", Rewrite(Unwrap, "Math.Abs(a)"));
        Assert.Equal("a", Rewrite(Unwrap, "Math.Abs(/* c */ a)"));
    }

    [Fact]
    public void TemplateMayAddAndRepeatComments() =>
        Assert.Equal("/* c */ a * /* again */ /* c */ a", Rewrite(Square, "Math.Pow(/* c */ a, 2)"));

    [Fact]
    public void KeepsCommentsOfVariadicCaptures() =>
        Assert.Equal("string.Concat(/* c */ a, /* d */ b)", Rewrite(Concat, "string.Join(\"\", /* c */ a, /* d */ b)"));

    [Fact]
    public void KeepsCommentsOfNames() =>
        Assert.Equal("nameof(C./* c */ F)", Rewrite(Member, "int.Parse(C./* c */ F)"));

    private static string Rewrite(CSharpVisitor<ExecutionContext> visitor, string expression)
    {
        const string start = "using System;\n\nclass C\n{\n    static string F = \"\";\n\n    object M(int a, int b)\n    {\n        return ";
        const string end = ";\n    }\n}\n";
        var result = visitor.Visit(new CSharpParser().Parse(start + expression + end), new ExecutionContext());
        var printed = new CSharpPrinter<int>().Print(result!);
        Assert.StartsWith(start, printed);
        Assert.EndsWith(end, printed);
        return printed[start.Length..^end.Length];
    }
}
