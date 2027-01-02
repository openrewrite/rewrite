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
using Microsoft.CodeAnalysis;
using Microsoft.CodeAnalysis.CSharp;
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;

namespace OpenRewrite.Tests.CSharp;

public class AddUsingTests : RewriteTest
{
    private static string ApplyAddUsing(string source, string type, bool onlyIfReferenced = true)
    {
        var cu = Parse(source);
        var result = new AddUsing<int>(type, onlyIfReferenced).Visit(cu, 0);
        return new CSharpPrinter<object>().Print(result!);
    }

    private static async Task AssertCompiles(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("AddUsing", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
    }

    [Fact]
    public void AddsToCompilationUnitUsings()
    {
        var after = ApplyAddUsing(
            """
            using System;

            namespace N
            {
                public class C
                {
                    private Task field;
                }
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            using System;
            using System.Threading.Tasks;

            namespace N
            {
                public class C
                {
                    private Task field;
                }
            }
            """, after);
    }

    [Theory]
    // the only usings are global
    [InlineData(
        "global using System.Threading;\nglobal using Xunit;\n\n",
        "global using System.Threading;\nglobal using Xunit;\nusing System.IO;\n\n")]
    // the using sorts before those that follow the global ones, and takes the place of the first of them
    [InlineData(
        "global using System.Threading;\n\n// more\nusing System.Text;\nusing Xunit;\n\n",
        "global using System.Threading;\n\n// more\nusing System.IO;\nusing System.Text;\nusing Xunit;\n\n")]
    // global usings that are out of order don't keep the others from being sorted
    [InlineData(
        "global using Xunit;\nglobal using System.Threading;\nusing System;\nusing System.Text;\n\n",
        "global using Xunit;\nglobal using System.Threading;\nusing System;\nusing System.IO;\nusing System.Text;\n\n")]
    [InlineData(
        "global using Xunit;\nusing static System.Math;\n\n",
        "global using Xunit;\nusing System.IO;\nusing static System.Math;\n\n")]
    public void AddsBelowGlobalUsings(string usings, string expected)
    {
        const string declaration = "class C { TextWriter w; }";

        Assert.Equal(expected + declaration, ApplyAddUsing(usings + declaration, "System.IO.TextWriter"));
    }

    [Fact]
    public void GenericTypeNamedWithItsArity()
    {
        var after = ApplyAddUsing(
            """
            using System;

            public class C
            {
                private List<int> field;
            }
            """,
            "System.Collections.Generic.List`1");

        Assert.Equal(
            """
            using System;
            using System.Collections.Generic;

            public class C
            {
                private List<int> field;
            }
            """, after);
    }

    [Fact]
    public void NamesakeOfAnotherArityDoesNotHideAType()
    {
        var cu = Parse(
            """
            using Other;

            namespace Other
            {
                public class Box { }
                public class Pair<T> { }
            }

            public class C
            {
                private Box plain;
                private Pair<int> generic;
            }
            """);

        Assert.False(AddUsing.IsShadowedInFile(cu, "Box", "N.Box`1"));
        Assert.True(AddUsing.IsShadowedInFile(cu, "Box", "N.Box"));
        Assert.False(AddUsing.IsShadowedInFile(cu, "Pair", "N.Pair"));
        Assert.True(AddUsing.IsShadowedInFile(cu, "Pair", "N.Pair`1"));
    }

    [Fact]
    public void SortedFileStaysSorted()
    {
        var after = ApplyAddUsing(
            """
            using System;
            using System.Xml;

            public class C
            {
                private Task field;
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            using System;
            using System.Threading.Tasks;
            using System.Xml;

            public class C
            {
                private Task field;
            }
            """, after);
    }

    [Fact]
    public void UnsortedFileAppendsAfterTheLastUsing()
    {
        var after = ApplyAddUsing(
            """
            using System.Xml;
            using System;

            public class C
            {
                private Task field;
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            using System.Xml;
            using System;
            using System.Threading.Tasks;

            public class C
            {
                private Task field;
            }
            """, after);
    }

    [Fact]
    public void UnsortedFileAppendsBeforeAliasAndStaticUsings()
    {
        var after = ApplyAddUsing(
            """
            using System.Xml;
            using System;
            using static System.Math;
            using Text = System.Text.StringBuilder;

            public class C
            {
                private Task field;
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            using System.Xml;
            using System;
            using System.Threading.Tasks;
            using static System.Math;
            using Text = System.Text.StringBuilder;

            public class C
            {
                private Task field;
            }
            """, after);
    }

    [Fact]
    public void SortedFileInsertsBeforeTrailingAliases()
    {
        var after = ApplyAddUsing(
            """
            using System;
            using App.Models;
            using Address = App.Models.Address;

            public class C
            {
                private RandomNumberGenerator field;
            }
            """,
            "System.Security.Cryptography.RandomNumberGenerator");

        Assert.Equal(
            """
            using System;
            using System.Security.Cryptography;
            using App.Models;
            using Address = App.Models.Address;

            public class C
            {
                private RandomNumberGenerator field;
            }
            """, after);
    }

    [Fact]
    public void NamespaceUsingGoesAboveAFileOfOnlyAliases()
    {
        var after = ApplyAddUsing(
            """
            // header

            using Text = System.Text.StringBuilder;

            public class C
            {
                private Task field;
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            // header

            using System.Threading.Tasks;
            using Text = System.Text.StringBuilder;

            public class C
            {
                private Task field;
            }
            """, after);
    }

    /// <summary>
    /// Visual Studio's "System directives first" order is not ordinal-sorted; the insertion
    /// point honors it when that is the order the file already satisfies.
    /// </summary>
    [Fact]
    public void SystemFirstFileKeepsSystemFirst()
    {
        var after = ApplyAddUsing(
            """
            using System.Xml;
            using Aaa;

            public class C
            {
                private Task field;
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            using System.Threading.Tasks;
            using System.Xml;
            using Aaa;

            public class C
            {
                private Task field;
            }
            """, after);
    }

    [Fact]
    public void AddsIntoBlockScopedNamespaceWhenUsingsLiveThere()
    {
        var after = ApplyAddUsing(
            """
            namespace N
            {
                using System;

                public class C
                {
                    private Task field;
                }
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            namespace N
            {
                using System;
                using System.Threading.Tasks;

                public class C
                {
                    private Task field;
                }
            }
            """, after);
    }

    [Fact]
    public void FileScopedNamespaceKeepsUsingsAtCompilationUnitLevel()
    {
        var after = ApplyAddUsing(
            """
            namespace N;

            public class C
            {
                private Task field;
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            using System.Threading.Tasks;

            namespace N;

            public class C
            {
                private Task field;
            }
            """, after);
    }

    [Fact]
    public void FileWithoutUsingsGetsOneAfterTheLicenseHeader()
    {
        var after = ApplyAddUsing(
            """
            // Copyright example.

            namespace N
            {
                public class C
                {
                    private Task field;
                }
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.Equal(
            """
            // Copyright example.

            using System.Threading.Tasks;

            namespace N
            {
                public class C
                {
                    private Task field;
                }
            }
            """, after);
    }

    [Fact]
    public async Task UsingInASiblingNamespaceIsNotVisible()
    {
        var after = ApplyAddUsing(
            """
            namespace A { using System.Text; class A {} }
            namespace B { class B { StringBuilder x; } }
            """,
            "System.Text.StringBuilder",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            namespace A { using System.Text; class A {} }
            namespace B { using System.Text; class B { StringBuilder x; } }
            """, after);
        await AssertCompiles(after);
    }

    [Fact]
    public async Task UnrelatedUsingInTheFirstNamespaceIsNotTheInsertionPoint()
    {
        var after = ApplyAddUsing(
            """
            namespace A
            {
                using System;

                class A
                {
                }
            }

            namespace B
            {
                class B
                {
                    private StringBuilder field;
                }
            }
            """,
            "System.Text.StringBuilder");

        Assert.Equal(
            """
            namespace A
            {
                using System;

                class A
                {
                }
            }

            namespace B
            {
                using System.Text;

                class B
                {
                    private StringBuilder field;
                }
            }
            """, after);
        await AssertCompiles(after);
        var reparsed = Parse(after);
        Assert.Same(reparsed, new AddUsing<int>("System.Text.StringBuilder").Visit(reparsed, 0));
    }

    [Fact]
    public void FirstNamespaceUsingGoesAboveTheCommentsOfTheFirstMember()
    {
        var after = ApplyAddUsing(
            """
            namespace A
            {
                using System;
            }

            namespace B
            {
                // Holds text.
                class B
                {
                    private StringBuilder field;
                }
            }
            """,
            "System.Text.StringBuilder");

        Assert.Equal(
            """
            namespace A
            {
                using System;
            }

            namespace B
            {
                using System.Text;

                // Holds text.
                class B
                {
                    private StringBuilder field;
                }
            }
            """, after);
    }

    [Fact]
    public async Task UsingInANestedNamespaceIsNotVisibleToItsParent()
    {
        var after = ApplyAddUsing(
            """
            namespace Outer
            {
                using System;

                namespace Inner
                {
                    using System.Text;

                    class C
                    {
                        private StringBuilder field;
                    }
                }

                class D
                {
                    private StringBuilder field;
                }
            }
            """,
            "System.Text.StringBuilder");

        Assert.Equal(
            """
            namespace Outer
            {
                using System;
                using System.Text;

                namespace Inner
                {
                    using System.Text;

                    class C
                    {
                        private StringBuilder field;
                    }
                }

                class D
                {
                    private StringBuilder field;
                }
            }
            """, after);
        await AssertCompiles(after);
    }

    [Fact]
    public async Task UsingInAnEnclosingNamespaceIsReferenceEqualNoOp()
    {
        var source =
            """
            namespace Outer
            {
                using System.Text;

                namespace Inner
                {
                    class C
                    {
                        private StringBuilder field;
                    }
                }
            }
            """;
        var cu = Parse(source);

        var result = new AddUsing<int>("System.Text.StringBuilder").Visit(cu, 0);

        Assert.Same(cu, result);
        await AssertCompiles(source);
    }

    [Fact]
    public async Task ReferencesInSeveralNamespacesGetACompilationUnitUsing()
    {
        var after = ApplyAddUsing(
            """
            namespace A
            {
                using System;

                class A
                {
                    private StringBuilder field;
                }
            }

            namespace B
            {
                class B
                {
                    private StringBuilder field;
                }
            }
            """,
            "System.Text.StringBuilder");

        Assert.Equal(
            """
            using System.Text;

            namespace A
            {
                using System;

                class A
                {
                    private StringBuilder field;
                }
            }

            namespace B
            {
                class B
                {
                    private StringBuilder field;
                }
            }
            """, after);
        await AssertCompiles(after);
    }

    [Fact]
    public async Task ReferenceOutsideAnyNamespaceGetsACompilationUnitUsing()
    {
        var after = ApplyAddUsing(
            """
            namespace N
            {
                using System.Text;

                class C
                {
                    private StringBuilder field;
                }
            }

            class D
            {
                private StringBuilder field;
            }
            """,
            "System.Text.StringBuilder");

        Assert.Equal(
            """
            using System.Text;

            namespace N
            {
                using System.Text;

                class C
                {
                    private StringBuilder field;
                }
            }

            class D
            {
                private StringBuilder field;
            }
            """, after);
        await AssertCompiles(after);
    }

    [Fact]
    public async Task AddsIntoFileScopedNamespaceWhenUsingsLiveThere()
    {
        var after = ApplyAddUsing(
            """
            namespace N;

            using System;

            public class C
            {
                private StringBuilder field;
            }
            """,
            "System.Text.StringBuilder");

        Assert.Equal(
            """
            namespace N;

            using System;
            using System.Text;

            public class C
            {
                private StringBuilder field;
            }
            """, after);
        await AssertCompiles(after);
    }

    [Fact]
    public void UsingInAFileScopedNamespaceIsReferenceEqualNoOp()
    {
        var cu = Parse(
            """
            namespace N;

            using System.Text;

            public class C
            {
                private StringBuilder field;
            }
            """);

        var result = new AddUsing<int>("System.Text.StringBuilder").Visit(cu, 0);

        Assert.Same(cu, result);
    }

    [Fact]
    public void FileWithConditionalDirectivesGetsTheUsingAfterALeadingDirective()
    {
        var after = ApplyAddUsing(
            """
            #nullable enable

            // A comment
            public static class Some
            {
                public static object Fail() => new object();
            #if FEATURE_X
                public static int X => 1;
            #endif
            }
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            #nullable enable
            using System.Threading.Tasks;

            // A comment
            public static class Some
            {
                public static object Fail() => new object();
            #if FEATURE_X
                public static int X => 1;
            #endif
            }
            """, after);
    }

    [Fact]
    public void FileOpeningWithAConditionalBlockGetsTheUsingAboveIt()
    {
        var after = ApplyAddUsing(
            """
            #if FEATURE_X
            using System.Diagnostics;
            #endif

            public class C
            {
            }
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            using System.Threading.Tasks;
            #if FEATURE_X
            using System.Diagnostics;
            #endif

            public class C
            {
            }
            """, after);

        var wholeFile = ApplyAddUsing(
            """
            #if !FEATURE_X
            public class C
            {
            }
            #endif
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            using System.Threading.Tasks;
            #if !FEATURE_X
            public class C
            {
            }
            #endif
            """, wholeFile);
    }

    [Fact]
    public void DocCommentAboveAnOpeningDirectiveStaysWithTheDeclaration()
    {
        var after = ApplyAddUsing(
            """
            /// <summary>Doc.</summary>
            #if FEATURE_X
            [System.Obsolete]
            #endif
            public class C
            {
            }
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            using System.Threading.Tasks;
            /// <summary>Doc.</summary>
            #if FEATURE_X
            [System.Obsolete]
            #endif
            public class C
            {
            }
            """, after);
    }

    [Fact]
    public void UsingStaysAboveAConditionalBlockAmongTheUsings()
    {
        var after = ApplyAddUsing(
            """
            using System;

            // Diagnostics only where FEATURE_X is defined
            #if FEATURE_X
            using System.Diagnostics;
            #endif
            using Xunit;

            public class C
            {
            }
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            using System;
            using System.Threading.Tasks;

            // Diagnostics only where FEATURE_X is defined
            #if FEATURE_X
            using System.Diagnostics;
            #endif
            using Xunit;

            public class C
            {
            }
            """, after);
    }

    [Fact]
    public void ConditionalDirectiveBeforeWhatMustPrecedeUsingsLeavesTheFileAlone()
    {
        var cu = Parse(
            """
            extern alias A;
            #if FEATURE_X
            extern alias B;
            #endif

            public class C
            {
            }
            """);

        Assert.Same(cu, new AddUsing<int>("System.Threading.Tasks.Task", onlyIfReferenced: false).Visit(cu, 0));

        var globalUsing = Parse(
            """
            global using System;
            #if FEATURE_X
            global using System.Diagnostics;
            #endif

            public class C
            {
            }
            """);

        Assert.Same(globalUsing,
            new AddUsing<int>("System.Threading.Tasks.Task", onlyIfReferenced: false).Visit(globalUsing, 0));

        var define = Parse(
            """
            #if FEATURE_X
            #define TRACE_ON
            #endif
            using System;

            public class C
            {
            }
            """);

        Assert.Same(define, new AddUsing<int>("System.Threading.Tasks.Task", onlyIfReferenced: false).Visit(define, 0));
    }

    [Fact]
    public void UsingPresentInEveryConfigurationThatDeclaresSomethingIsANoOp()
    {
        var cu = Parse(
            """
            using System.Threading.Tasks;

            public class C
            {
            #if FEATURE_X
                private Task field;
            #endif
            }
            """);

        Assert.Same(cu, new AddUsing<int>("System.Threading.Tasks.Task", onlyIfReferenced: false).Visit(cu, 0));

        var wholeFile = Parse(
            """
            #if !FEATURE_X
            using System.Threading.Tasks;

            public class C
            {
            }
            #endif
            """);

        Assert.Same(wholeFile, new AddUsing<int>("System.Threading.Tasks.Task", onlyIfReferenced: false).Visit(wholeFile, 0));
    }

    [Fact]
    public void UsingPresentInOnlySomeConfigurationsIsAddedForAll()
    {
        var after = ApplyAddUsing(
            """
            #if FEATURE_X
            using System.Threading.Tasks;
            #endif

            public class C
            {
            }
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            using System.Threading.Tasks;
            #if FEATURE_X
            using System.Threading.Tasks;
            #endif

            public class C
            {
            }
            """, after);
    }

    [Fact]
    public void ReferenceAndUsingInTheSameConditionalBlockIsANoOp()
    {
        var cu = Parse(
            """
            #if FEATURE_X
            using System.Threading.Tasks;
            #endif

            public class C
            {
            #if FEATURE_X
                private Task field;
            #endif
            }
            """);

        Assert.Same(cu, new AddUsing<int>("System.Threading.Tasks.Task").Visit(cu, 0));
    }

    [Fact]
    public void UsingInASiblingNamespaceOfAConditionalFileIsNotVisible()
    {
        var after = ApplyAddUsing(
            """
            namespace A
            {
                using System.Threading.Tasks;

                class A
                {
                }
            }

            namespace B
            {
                class B
                {
                    private Task field;
            #if FEATURE_X
                    private int x;
            #endif
                }
            }
            """,
            "System.Threading.Tasks.Task");

        Assert.StartsWith("using System.Threading.Tasks;\n\nnamespace A\n", after);
    }

    [Theory]
    [InlineData("using System.Threading.Tasks;")]
    [InlineData("using global::System.Threading.Tasks;")]
    public void AlreadyPresentUsingIsReferenceEqualNoOp(string directive)
    {
        var cu = Parse(
            $$"""
            {{directive}}

            public class C
            {
                private Task field;
            }
            """);

        var result = new AddUsing<int>("System.Threading.Tasks.Task").Visit(cu, 0);

        Assert.Same(cu, result);
    }

    [Fact]
    public void GlobalUsingInTheSameFileIsReferenceEqualNoOp()
    {
        var cu = Parse(
            """
            global using System.Threading.Tasks;

            public class C
            {
                private Task field;
            }
            """);

        var result = new AddUsing<int>("System.Threading.Tasks.Task").Visit(cu, 0);

        Assert.Same(cu, result);
    }

    /// <summary>Adding the using would make the short name ambiguous (CS0104): the file already
    /// binds it to its own type.</summary>
    [Fact]
    public void DeclinesWhenTheSimpleNameIsBoundToAnotherType()
    {
        var cu = Parse(
            """
            namespace N
            {
                public class Task
                {
                }

                public class C
                {
                    private Task field;
                }
            }
            """);

        var result = new AddUsing<int>("System.Threading.Tasks.Task").Visit(cu, 0);

        Assert.Same(cu, result);
    }

    [Fact]
    public void DeclinesWhenTheTypeIsNotReferenced()
    {
        var cu = Parse(
            """
            using System;

            public class C
            {
            }
            """);

        var result = new AddUsing<int>("System.Threading.Tasks.Task").Visit(cu, 0);

        Assert.Same(cu, result);
    }

    [Fact]
    public void FullyQualifiedReferenceAloneDoesNotCount()
    {
        var cu = Parse(
            """
            using System;

            public class C
            {
                private System.Threading.Tasks.Task field;
            }
            """);

        var result = new AddUsing<int>("System.Threading.Tasks.Task").Visit(cu, 0);

        Assert.Same(cu, result);
    }

    [Fact]
    public void AddsWithoutAReferenceWhenNotGatedOnOne()
    {
        var after = ApplyAddUsing(
            """
            using System;

            public class C
            {
            }
            """,
            "System.Threading.Tasks.Task",
            onlyIfReferenced: false);

        Assert.Equal(
            """
            using System;
            using System.Threading.Tasks;

            public class C
            {
            }
            """, after);
    }

    [Fact]
    public void TypeWithoutANamespaceIsANoOp()
    {
        var cu = Parse(
            """
            public class C
            {
            }
            """);

        var result = new AddUsing<int>("Task", onlyIfReferenced: false).Visit(cu, 0);

        Assert.Same(cu, result);
    }

    /// <summary>The CSharpVisitor entry point registers the after-visitor once per type, so a
    /// visitor asking repeatedly still yields a single using.</summary>
    [Fact]
    public void MaybeAddUsingOnCSharpVisitorAddsOnceAfterTheVisit()
    {
        var cu = Parse(
            """
            using System;

            public class C
            {
            }
            """);

        var result = new UsingRequester("System.Threading.Tasks.Task").Visit(cu, 0);

        Assert.Equal(
            """
            using System;
            using System.Threading.Tasks;

            public class C
            {
            }
            """, new CSharpPrinter<object>().Print(result!));
    }

    private sealed class UsingRequester(string type) : CSharpVisitor<int>
    {
        public override J VisitClassDeclaration(ClassDeclaration cd, int p)
        {
            MaybeAddUsing(type, onlyIfReferenced: false);
            MaybeAddUsing(type, onlyIfReferenced: false);
            return base.VisitClassDeclaration(cd, p);
        }
    }
}
