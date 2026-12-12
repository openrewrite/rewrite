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

public class VariableDeclarationsTests : RewriteTest
{
    [Fact]
    public void VarWithInitializer()
    {
        RewriteRun(
            CSharp(
                """
                var x = 1;
                """
            )
        );
    }

    [Fact]
    public void IntWithInitializer()
    {
        RewriteRun(
            CSharp(
                """
                int x = 1;
                """
            )
        );
    }

    [Fact]
    public void StringWithInitializer()
    {
        RewriteRun(
            CSharp(
                """
                string s = "hello";
                """
            )
        );
    }

    [Fact]
    public void BoolWithInitializer()
    {
        RewriteRun(
            CSharp(
                """
                bool b = true;
                """
            )
        );
    }

    [Fact]
    public void MultipleVariables()
    {
        RewriteRun(
            CSharp(
                """
                int x = 1, y = 2;
                """
            )
        );
    }

    [Fact]
    public void ConstVariable()
    {
        RewriteRun(
            CSharp(
                """
                const int x = 1;
                """
            )
        );
    }

    [Fact]
    public void VariableWithExpression()
    {
        RewriteRun(
            CSharp(
                """
                var x = 1 + 2;
                """
            )
        );
    }

    [Fact]
    public void VariableWithLeadingWhitespace()
    {
        RewriteRun(
            CSharp(
                """
                  var x = 1;
                """
            )
        );
    }

    [Fact]
    public void MultipleStatements()
    {
        RewriteRun(
            CSharp(
                """
                var x = 1;
                var y = 2;
                """
            )
        );
    }

    [Fact]
    public void VariableWithExtraSpaces()
    {
        RewriteRun(
            CSharp(
                """
                var  x  =  1;
                """
            )
        );
    }

    [Fact]
    public void ScopedLocals()
    {
        RewriteRun(
            CSharp(
                """
                using System;

                class Locals
                {
                    void M(Span<int> span, ref int y)
                    {
                        scoped Span<byte> buffer = stackalloc byte[4];
                        scoped  ReadOnlySpan<char> text;
                        scoped ref int r = ref y;
                        scoped ref readonly int ro = ref y;
                        scoped var copy = span;
                        using scoped var resource = new Resource();
                        for (scoped ref int i = ref y; i < 3; i++) { }
                        foreach ( scoped ref int item in span) { }
                    }
                }

                ref struct Resource { public void Dispose() { } }
                """
            )
        );
    }

    [Fact]
    public void ScopedIsAModifierOfTheLocal()
    {
        const string source = """
            class Locals
            {
                void M(ref int y)
                {
                    scoped ref int r = ref y;
                    using scoped var resource = new Resource();
                }
            }
            """;
        var cu = new CSharpParser().Parse(source);
        Assert.Equal(source, new CSharpPrinter<int>().Print(cu));
        var method = Assert.IsType<MethodDeclaration>(Assert.IsType<ClassDeclaration>(cu.Members[0].Element).Body.Statements[0].Element);
        var locals = method.Body!.Statements.Select(s => Assert.IsType<VariableDeclarations>(s.Element)).ToList();

        var scoped = Assert.Single(locals[0].Modifiers);
        Assert.Equal(Modifier.ModifierType.LanguageExtension, scoped.Type);
        Assert.Equal("scoped", scoped.Keyword);
        Assert.IsType<RefType>(locals[0].TypeExpression);
        Assert.Equal(new[] { "using", "scoped" }, locals[1].Modifiers.Select(m => m.Keyword));
    }
}
