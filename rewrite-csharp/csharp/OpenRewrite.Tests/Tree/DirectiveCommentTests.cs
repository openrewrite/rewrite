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
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.Tree;

public class DirectiveCommentTests : RewriteTest
{
    [Fact]
    public void PragmaBeforeCatch()
    {
        RewriteRun(
            CSharp(
                """
                class C
                {
                    void M()
                    {
                        try { }
                #pragma warning disable CS0618
                        catch { }
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void PragmaBeforeFinally()
    {
        RewriteRun(
            CSharp(
                """
                class C
                {
                    void M()
                    {
                        try { }
                        catch { }
                #pragma warning restore CS0618
                        finally { }
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void RegionBeforeElse()
    {
        RewriteRun(
            CSharp(
                """
                class C
                {
                    void M(bool b)
                    {
                        if (b) { }
                        #region Other
                        else { }
                        #endregion
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void DirectiveBeforeOpeningBraces()
    {
        RewriteRun(
            CSharp(
                """
                namespace N
                #pragma warning disable CS0001
                {
                    class C
                    {
                        void M(bool b)
                        {
                            if (b)
                #pragma warning disable CS0002
                            {
                            }
                            else
                #pragma warning disable CS0003
                            {
                            }
                        }
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void DirectiveBeforeUsingSemicolon()
    {
        RewriteRun(
            CSharp(
                """
                using System
                #pragma warning disable CS0105
                ;
                class C { }
                """
            )
        );
    }

    [Fact]
    public void DirectiveInsideExpression()
    {
        RewriteRun(
            CSharp(
                """
                class C
                {
                    int M(int a, int b)
                    {
                        return Add(a,
                #pragma warning disable CS0618
                            b);
                    }
                    int Add(int a, int b) => a + b;
                }
                """
            )
        );
    }

    [Fact]
    public void DirectiveWithCommentsAround()
    {
        RewriteRun(
            CSharp(
                """
                class C
                {
                    void M()
                    {
                        try { }
                        // before
                #pragma warning disable CS0618 // reason
                        /* after */
                #region Tail
                #nullable enable
                        catch { }
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void DirectiveInTriviaAlongsideConditional()
    {
        RewriteRun(
            CSharp(
                """
                class C
                {
                    void M()
                    {
                        try { }
                #if DEBUG
                #pragma warning disable CS0618
                        catch { }
                #else
                        catch (System.Exception) { }
                #endif
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void DirectiveIsStructuredInSpace()
    {
        var cu = new CSharpParser().Parse(
            """
            class C
            {
                void M()
                {
                    try { }
                    // before
            #pragma warning disable CS0618 // reason
                    catch { }
                }
            }
            """);

        var tryStmt = FindFirst<Try>(cu);
        var prefix = tryStmt.Catches[0].Prefix;
        Assert.Equal("\n        ", prefix.Whitespace);
        Assert.Collection(prefix.Comments,
            c =>
            {
                Assert.Equal(" before", Assert.IsType<TextComment>(c).Text);
                Assert.Equal("\n", c.Suffix);
            },
            c =>
            {
                var directive = Assert.IsType<DirectiveComment>(c);
                var pragma = Assert.IsType<PragmaWarningDirective>(directive.Directive);
                Assert.Equal(PragmaWarningAction.Disable, pragma.Action);
                Assert.True(pragma.Prefix.IsEmpty);
                Assert.Equal(" ", directive.Suffix);
            },
            c =>
            {
                Assert.Equal(" reason", Assert.IsType<TextComment>(c).Text);
                Assert.Equal("\n        ", c.Suffix);
            });
    }

    [Fact]
    public void HasCommentsSeesDirectiveInTrivia()
    {
        var cu = new CSharpParser().Parse(
            """
            class C
            {
                void M()
                {
                    try { }
            #pragma warning disable CS0618
                    catch { }
                }
            }
            """);

        var tryStmt = FindFirst<Try>(cu);
        Assert.True(Cs.HasComments(tryStmt, includeDirectives: true));
        Assert.True(Cs.HasComments(tryStmt));
    }

    private static T FindFirst<T>(J tree) where T : class, J
    {
        T? found = null;
        new Finder<T>(t => found ??= t).Visit(tree, 0);
        return found ?? throw new InvalidOperationException($"No {typeof(T).Name} found");
    }

    private sealed class Finder<T>(Action<T> onFound) : CSharpVisitor<int> where T : class, J
    {
        public override J? PreVisit(J tree, int p)
        {
            if (tree is T t) onFound(t);
            return tree;
        }
    }
}
