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
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

public class RemoveUnusedUsingsTests : RewriteTest
{
    [Fact]
    public void RemovesEveryUsingThatNothingNeeds() =>
        RewriteRun(
            spec => spec.SetRecipe(new RemoveUnusedUsings()),
            CSharp(
                """
                global using System.Net;
                using System;
                using System.Diagnostics.CodeAnalysis;
                using System.IO;
                using System.Text;
                using static System.Math;
                using static System.Environment;
                using Unused = System.Guid;
                using Used = System.Int32;

                namespace N
                {
                    using System.Linq;
                    using System.Threading;

                    class C
                    {
                        Stream s;
                        object o = ([AllowNull] string x) => x;
                        string t = NewLine;
                        Used M(Used[] a) => a.First();
                    }
                }
                """,
                """
                global using System.Net;
                using System.Diagnostics.CodeAnalysis;
                using System.IO;
                using static System.Environment;
                using Used = System.Int32;

                namespace N
                {
                    using System.Linq;

                    class C
                    {
                        Stream s;
                        object o = ([AllowNull] string x) => x;
                        string t = NewLine;
                        Used M(Used[] a) => a.First();
                    }
                }
                """
            )
        );

    [Fact]
    public void RemovesAUsingInAConditionalFile() =>
        RewriteRun(
            spec => spec.SetRecipe(new RemoveUnusedUsings()),
            CSharp(
                """
                using System.IO;
                using System.Text;

                class C
                {
                #if OTHER
                    Stream other;
                #endif
                    Stream s;
                }
                """,
                """
                using System.IO;

                class C
                {
                #if OTHER
                    Stream other;
                #endif
                    Stream s;
                }
                """
            )
        );

    [Fact]
    public void AUsingInsideANamespaceCanStartWithAnAlias() =>
        RewriteRun(
            spec => spec.SetRecipe(new RemoveUnusedUsings()),
            CSharp(
                """
                using Sys = System;

                namespace N
                {
                    using Sys.Text;
                    using static Sys.Math;

                    class C
                    {
                        Encoding e;
                        int i = Abs(1);
                    }
                }
                """
            )
        );

    [Theory]
    // names without a type that say nothing about the usings
    [InlineData("string M(int i) => $\"{i:X2}\" + nameof(M);", true)]
    [InlineData("void M(int i) { switch (i) { default: goto end; } end: _ = i; }", true)]
    [InlineData("global::System.Text.Encoding e; System.Collections.Generic.List<int> l;", true)]
    [InlineData("unsafe void M(byte* p) { byte* q = p; q++; }", true)]
    [InlineData("Missing m;", false)]
    [InlineData("Missing.Inner m;", false)]
    [InlineData("object M() => Missing.Create();", false)]
    [InlineData("object M(string s) => s.Missing();", false)]
    [InlineData("object M(string s) => s.Missing;", false)]
    public void LeavesAFileWithUnresolvedNamesAlone(string member, bool removed)
    {
        var rest = $$"""
            class C
            {
                {{member}}
            }
            """;
        var source = "using System.Threading;\n\n" + rest;
        var cu = Parse(source);

        var result = new RemoveUnusedUsings().GetVisitor().Visit(cu, new OpenRewrite.Core.ExecutionContext());

        Assert.Equal(removed ? rest : source, new CSharpPrinter<object>().Print(result!));
    }
}
