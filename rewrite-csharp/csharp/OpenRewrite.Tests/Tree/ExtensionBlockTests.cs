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
using OpenRewrite.Core;
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Tree;

public class ExtensionBlockTests : RewriteTest
{
    [Fact]
    public void StaticMemberOnNullableReceiver()
    {
        RewriteRun(
            CSharp(
                """
                static class Extensions
                {
                    extension(int? value)
                    {
                        public static int Size<T>() => 1;
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void InstanceMembers()
    {
        RewriteRun(
            CSharp(
                """
                using System.Collections.Generic;
                using System.Linq;

                public static class EnumerableExtensions
                {
                    extension<TSource>(IEnumerable<TSource> source)
                    {
                        public bool IsEmpty => !source.Any();

                        public IEnumerable<TSource> Where(System.Func<TSource, bool> predicate)
                        {
                            foreach (var item in source)
                                if (predicate(item)) yield return item;
                        }
                    }

                    public static void Classic(this string s) { }
                }
                """
            )
        );
    }

    [Fact]
    public void UnnamedReceiver()
    {
        RewriteRun(
            CSharp(
                """
                static class Extensions
                {
                    extension(string)
                    {
                        public static string Empty2 => "";
                    }
                    extension( ref  int /* receiver */ )
                    {
                        public static int Zero() => 0;
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void ConstraintsAndWhitespace()
    {
        RewriteRun(
            CSharp(
                """
                using System.Collections.Generic;

                static class Extensions
                {
                    // leading comment
                    extension /*a*/ < T , U > /*b*/ ( Dictionary<T, U>  map ) where T : notnull where U : class , new()
                    {
                    }

                    extension<T>(List<T> list) where T : struct { public int Twice => list.Count * 2; }
                }
                """
            )
        );
    }

    [Fact]
    public void MembersAreInTheLst()
    {
        RewriteRun(
            spec => spec.SetRecipe(new RenameSizeToLength()),
            CSharp(
                """
                static class Extensions
                {
                    extension(int? value)
                    {
                        public static int Size() => 1;
                    }
                }
                """,
                """
                static class Extensions
                {
                    extension(int? value)
                    {
                        public static int Length() => 1;
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void Shape()
    {
        var cu = new CSharpParser().Parse(
            """
            static class Extensions
            {
                extension<T>(List<T> list) where T : struct
                {
                    public int Twice => list.Count * 2;
                }
            }
            """);
        var cls = Assert.IsType<ClassDeclaration>(cu.Members[0].Element);
        var block = Assert.IsType<ExtensionBlock>(Assert.Single(cls.Body.Statements).Element);
        Assert.Equal("T", Assert.Single(block.TypeParameters!.Elements).Element.Name is Identifier id ? id.SimpleName : null);
        var receiver = Assert.IsType<VariableDeclarations>(Assert.Single(block.Parameters.Elements).Element);
        Assert.Equal("list", Assert.Single(receiver.Variables).Element.Name.SimpleName);
        Assert.IsType<PropertyDeclaration>(Assert.Single(block.Body.Statements).Element);
    }

    [Fact]
    public async Task MembersAreAttributedToTheEnclosingClass()
    {
        const string source = """
            static class Extensions
            {
                extension(string s)
                {
                    public int Twice() => s.Length * 2;
                    public static string Make() => "";
                    public bool IsBlank => s.Trim().Length == 0;
                }
            }
            class User
            {
                int M() => "x".Twice() + string.Make().Length + ("".IsBlank ? 1 : 0);
            }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Extensions", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));

        var extensions = Assert.IsType<ClassDeclaration>(cu.Members[0].Element);
        var block = Assert.IsType<ExtensionBlock>(Assert.Single(extensions.Body.Statements).Element);
        var members = block.Body.Statements.Select(s => s.Element).ToList();

        var twice = Assert.IsType<MethodDeclaration>(members[0]).MethodType;
        Assert.NotNull(twice);
        Assert.Same(extensions.Type, twice.DeclaringType);
        Assert.Empty(twice.ParameterTypes ?? []);
        Assert.NotEqual(0L, twice.FlagsBitMap & (1L << 20));
        Assert.Same(extensions.Type, Assert.IsType<MethodDeclaration>(members[1]).MethodType?.DeclaringType);

        var invocations = new List<MethodInvocation>();
        var fieldAccesses = new List<FieldAccess>();
        new CollectingVisitor(invocations, fieldAccesses).Visit(cu, 0);
        Assert.Same(extensions.Type, invocations.Single(i => i.Name.SimpleName == "Twice").MethodType?.DeclaringType);
        Assert.Same(extensions.Type, invocations.Single(i => i.Name.SimpleName == "Make").MethodType?.DeclaringType);
        var isBlank = Assert.IsType<JavaType.Variable>(
            fieldAccesses.Single(f => f.Name.Element.SimpleName == "IsBlank").Name.Element.FieldType);
        Assert.Same(extensions.Type, isBlank.Owner);
    }

    private sealed class CollectingVisitor(List<MethodInvocation> invocations, List<FieldAccess> fieldAccesses)
        : CSharpVisitor<int>
    {
        public override J VisitMethodInvocation(MethodInvocation method, int p)
        {
            invocations.Add(method);
            return base.VisitMethodInvocation(method, p);
        }

        public override J VisitFieldAccess(FieldAccess fieldAccess, int p)
        {
            fieldAccesses.Add(fieldAccess);
            return base.VisitFieldAccess(fieldAccess, p);
        }
    }

    private sealed class RenameSizeToLength : global::OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Rename Size to Length";
        public override string Description => "Renames method declarations named Size.";

        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor();

        private sealed class Visitor : CSharpVisitor<ExecutionContext>
        {
            public override J VisitMethodDeclaration(MethodDeclaration method, ExecutionContext ctx)
            {
                var m = (MethodDeclaration)base.VisitMethodDeclaration(method, ctx);
                return m.Name.SimpleName == "Size" ? m.WithName(m.Name.WithSimpleName("Length")) : m;
            }
        }
    }
}
