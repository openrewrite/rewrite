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

public class LineDirectiveTests : RewriteTest
{
    [Fact]
    public void LineDirectives()
    {
        RewriteRun(
            CSharp(
                """
                class Generated
                {
                    void M()
                    {
                #line 200 "Special.cs"
                        int x = 1;
                #line hidden
                        x++;
                #line default
                    }
                }
                """
            )
        );
    }

    /// <summary>
    /// The span form of C# 10, as the Razor source generator writes it.
    /// </summary>
    [Fact]
    public void LineSpanDirectives()
    {
        RewriteRun(
            CSharp(
                """
                public partial class CascadingAuthenticationState
                {
                    protected override void BuildRenderTree(RenderTreeBuilder __builder)
                    {
                #line (1,13)-(1,24) "D:\a\_work\1\s\src\Components\CascadingAuthenticationState.razor"
                        __builder.AddComponentParameter(1, "Value", ChildContent);
                #line default
                #line hidden
                #line (4,25)-(4,73) 24 "CascadingAuthenticationState.razor"
                        __builder.AddContent(2, State);
                #line default
                #line  ( 5 , 1 ) - ( 5 , 10 )  "CascadingAuthenticationState.razor"
                        __builder.CloseComponent();
                #line default
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void LineSpanDirectiveKeepsItsSpanAndFile()
    {
        const string source = """
            class Generated
            {
            #line (4,25)-(4,73) 24 "State.razor"
                int x;
            }
            """;
        var cu = new CSharpParser().Parse(source);
        Assert.Equal(source, new CSharpPrinter<int>().Print(cu));

        var directive = new List<LineDirective>();
        new LineDirectiveCollector().Visit(cu, directive);
        var line = Assert.Single(directive);
        Assert.Equal(LineKind.Span, line.Kind);
        Assert.Equal("(4,25)-(4,73) 24", Assert.IsType<Literal>(line.Line).ValueSource);
        Assert.Equal("State.razor", Assert.IsType<Literal>(line.File).Value);
    }

    private class LineDirectiveCollector : CSharpVisitor<List<LineDirective>>
    {
        public override J VisitLineDirective(LineDirective lineDirective, List<LineDirective> found)
        {
            found.Add(lineDirective);
            return base.VisitLineDirective(lineDirective, found);
        }
    }
}
