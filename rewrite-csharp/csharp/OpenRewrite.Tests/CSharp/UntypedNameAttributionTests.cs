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

/// <summary>
/// Names the compiler binds that the LST left without a type: a type that qualifies a nested type's name, as
/// <c>Outer</c> in <c>Outer.Inner</c>, and a method group inside <c>nameof</c> or with type arguments, as
/// <c>Handle&lt;int&gt;</c> passed as a delegate.
/// </summary>
public class UntypedNameAttributionTests
{
    private const string Source = """
        namespace N
        {
            class Outer
            {
                public class Inner
                {
                }
            }

            class Use
            {
                static int Twice(int x) => x * 2;
                static int Twice(string s) => s.Length;

                void Run()
                {
                    Outer.Inner inner = new Outer.Inner();
                    System.Collections.Generic.List<int> list = new();
                    var a = nameof(Twice);
                    var b = nameof(Use.Run);
                }
            }
        }
        """;

    [Fact]
    public async Task ATypeThatQualifiesANestedTypeIsTyped()
    {
        var cu = await ParseAsync(Source);
        var accesses = Collect<FieldAccess>(cu);

        var inner = accesses.Where(fa => fa.Name.Element.SimpleName == "Inner").ToList();
        Assert.Equal(2, inner.Count);
        Assert.All(inner, fa =>
        {
            var outer = Assert.IsType<Identifier>(fa.Target);
            Assert.Equal("N.Outer", Assert.IsType<JavaType.Class>(outer.Type).FullyQualifiedName);
        });

        // A namespace has no type.
        var collections = accesses.Single(fa => fa.Name.Element.SimpleName == "Collections");
        Assert.Null(Assert.IsType<Identifier>(collections.Target).Type);
        Assert.Null(collections.Name.Element.Type);
    }

    [Fact]
    public async Task AMethodGroupInNameofNamesTheMethod()
    {
        var cu = await ParseAsync(Source);

        var twice = Collect<Identifier>(cu).Single(id => id.SimpleName == "Twice" && id.Type is not null &&
                                                         Collect<MethodDeclaration>(cu).All(m => m.Name != id));
        Assert.Equal("Twice", Assert.IsType<JavaType.Method>(twice.Type).Name);
        var run = Collect<FieldAccess>(cu).Single(fa => fa.Name.Element.SimpleName == "Run");
        Assert.Equal("Run", Assert.IsType<JavaType.Method>(run.Name.Element.Type).Name);
    }

    [Fact]
    public async Task AMethodGroupWithTypeArgumentsNamesTheMethod()
    {
        var cu = await ParseAsync("""
            class Use
            {
                static void Handle<T>(T value) { }
                static void Run(System.Action<int> handler) { }

                void M()
                {
                    Run(Handle<int>);
                }
            }
            """);

        var group = Collect<ParameterizedType>(cu).Single(p => p.Clazz is Identifier { SimpleName: "Handle" });
        Assert.Equal("Handle", Assert.IsType<JavaType.Method>(((Identifier)group.Clazz).Type).Name);
    }

    [Fact]
    public async Task VarIsTypedAsTheTypeItStandsFor()
    {
        var cu = await ParseAsync("""
            using System;
            class Use
            {
                void M((string, Uri) pair, object o)
                {
                    var local = new Version();
                    foreach (var letter in "ab") { }
                    int.TryParse("1", out var number);
                    var (text, uri) = pair;
                    if (o is var same) { }
                    if (pair is (var first, _)) { }
                }
            }
            """);

        Assert.Equal(["System.Version", "Char", "Int", "System.ValueTuple`2", "System.Object", "System.String"],
            Collect<Identifier>(cu).Where(id => id.SimpleName == "var").Select(id => Name(id.Type)));
    }

    [Fact]
    public async Task AVariableDeclaredInAnExpressionIsTyped()
    {
        var cu = await ParseAsync("""
            using System;
            class Use
            {
                void M((string, (Uri, char)) pair)
                {
                    int.TryParse("1", out var number);
                    int.TryParse("1", out int other);
                    var (text, (uri, _)) = pair;
                }
            }
            """);

        var names = Collect<SingleVariableDesignation>(cu).Select(d => d.Name).ToList();
        Assert.Equal(["number Int", "other Int", "text System.String", "uri System.Uri"],
            names.Select(n => n.SimpleName + " " + Name(n.Type)));
        Assert.All(names, n =>
        {
            var variable = Assert.IsType<JavaType.Variable>(n.FieldType);
            Assert.Equal(n.SimpleName, variable.Name);
            Assert.Same(n.Type, variable.Type);
        });
        Assert.Equal(["Int", "Int", "System.ValueTuple`2"], Collect<DeclarationExpression>(cu).Select(d => Name(d.Type)));
    }

    [Fact]
    public async Task ATypeParameterIsTypedWhereItIsDeclaredAndConstrained()
    {
        var cu = await ParseAsync("class Box<T> where T : System.IDisposable { T Get<U>() where U : T => default!; }");

        var parameters = Collect<ConstrainedTypeParameter>(cu);
        Assert.Equal(["T", "U"], parameters.Select(p => p.Name.SimpleName));
        Assert.All(parameters, p =>
        {
            var type = Assert.IsType<JavaType.GenericTypeVariable>(p.Name.Type);
            Assert.Equal(p.Name.SimpleName, type.Name);
            Assert.Same(type, p.Type);
            Assert.Same(type, p.WhereConstraint!.Element.Type);
        });
    }

    [Fact]
    public async Task ADefaultValueHasTheTypeItNames()
    {
        var cu = await ParseAsync("class Use { object A = default(System.Guid); }");

        Assert.Equal("System.Guid", Name(Assert.Single(Collect<DefaultExpression>(cu)).Type));
    }

    private static string? Name(JavaType? type) =>
        type is JavaType.Primitive primitive ? primitive.Kind.ToString() : TypeUtils.GetFullyQualifiedName(type);

    private static List<T> Collect<T>(J tree) where T : J
    {
        var found = new List<T>();
        new Collector(j =>
        {
            if (j is T t)
                found.Add(t);
        }).Visit(tree, 0);
        return found;
    }

    private static async Task<CompilationUnit> ParseAsync(string source)
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("UntypedNames", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        Assert.Empty(compilation.GetDiagnostics().Where(d => d.Severity == DiagnosticSeverity.Error));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        return cu;
    }

    private sealed class Collector(Action<J> collect) : CSharpVisitor<int>
    {
        public override J? PreVisit(J tree, int p)
        {
            collect(tree);
            return tree;
        }
    }
}
