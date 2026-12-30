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
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.Tree;

public class PatternTests : RewriteTest
{
    public static readonly TheoryData<string, string> Forms = new()
    {
        { "int[]", "[]" },
        { "int[]", "[1, 2 , ]" },
        { "int[]", "[1, 2] list" },
        { "int[]", "[] /* c */ list" },
        { "int[]", "[_, 2] _" },
        { "int[]", "[1, ..]" },
        { "int[]", "[1, .. var rest]" },
        { "int[]", "[1, ..  { Length: 2 } rest, 3]" },
        { "int[]", "[.. [1, 2] inner]" },
        { "P[]", "[(1, 2), P(3, 4) p, not null]" },
        { "P", "(1, 2)" },
        { "P", "P( )" },
        { "P", "P() p" },
        { "P", "P(1, 2) p" },
        { "P", "P(1, 2) _" },
        { "P", "(1, 2) /* c */ p" },
        { "P", "(X: 1, Y : var y)" },
        { "P", "P( X: 1, 2) { X: > 0 }" },
        { "P", "P(1, 2) { X: 3, } p" },
        { "P", "P(1, 2) { } p and { X: 1 }" },
        { "P", "(int x, var y)" },
        { "P", "{ X: 1 } p" },
        { "P", "{ } _" },
        { "P", "var p" },
        { "P", "var (a, b)" },
        { "P", "var ( a , _ )" },
        { "Q", "var (a, (b, c))" },
        { "Q", "(var (a, b), { X: 1 } p) q" },
        { "P", "var ()" },
    };

    public static string Source(string type, string pattern) =>
        $$"""
          class P { public int X, Y; public void Deconstruct() { } public void Deconstruct(out int X, out int Y) { X = 1; Y = 2; } }
          class Q { public void Deconstruct(out P Left, out P Right) { Left = new P(); Right = new P(); } }
          class Test { bool M({{type}} o) { return o is {{pattern}}; } }
          """;

    [Theory]
    [MemberData(nameof(Forms))]
    public void EveryPartOfAPatternIsATypedNode(string type, string pattern) =>
        RewriteRun(CSharp(Source(type, pattern)));

    [Fact]
    public void APositionalPatternKeepsWhatFollowsItsParentheses()
    {
        var pattern = Assert.IsType<PositionalPattern>(Parse("P(1, 2) { X: 3 } p"));

        Assert.Equal("P", Assert.IsType<Identifier>(pattern.Pattern.Deconstructor).SimpleName);
        Assert.Equal(2, pattern.Pattern.Nested.Elements.Count);
        Assert.Single(pattern.Properties!.Subpatterns.Elements);
        Assert.Equal("p", Assert.IsType<SingleVariableDesignation>(pattern.Designation).Name.SimpleName);

        Assert.IsType<DeconstructionPattern>(Parse("P(1, 2)"));
    }

    private static Expression Parse(string pattern)
    {
        IsPattern? found = null;
        new Finder(p => found = p).Visit(new CSharpParser().Parse(Source("P", pattern)), 0);
        return found!.Pattern.Element;
    }

    private sealed class Finder(Action<IsPattern> found) : CSharpVisitor<int>
    {
        public override J VisitIsPattern(IsPattern isPattern, int p)
        {
            found(isPattern);
            return isPattern;
        }
    }
}
