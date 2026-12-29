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
/// A generic name in a qualified type name, as <c>List&lt;int&gt;</c> in <c>System.Collections.Generic.List&lt;int&gt;</c>,
/// parameterizes the name it ends, as an unqualified one does, so its type arguments are trees of their own.
/// </summary>
public class QualifiedGenericNameTests : RewriteTest
{
    [Fact]
    public void QualifiedGenericNamesRoundTrip()
    {
        RewriteRun(
            CSharp(
                """
                using Map = System.Collections.Generic.Dictionary< string , int >;

                class Outer<T>
                {
                    public class Inner { }
                    public class Box<U> { }
                }

                class Use : System.Collections.Generic.List<Outer<int>.Inner>
                {
                    System.Collections.Generic.Dictionary<string, System.Collections.Generic.List<int>> a;
                    Outer<int>.Inner b = new Outer<int>.Inner();
                    Outer<int>.Box<string> c = new Outer<int>.Box<string>();
                    global::System.Collections.Generic.List<int> d;
                    System . Collections.Generic. /* spaced */ List <int> e;

                    void Run(object o)
                    {
                        var f = (System.Collections.Generic.List<int>)o;
                        var g = o is Outer<int>.Box<string>;
                        var h = typeof(System.Collections.Generic.Dictionary<,>);
                        var i = new System.Collections.Generic.Dictionary<string, int>.Enumerator();
                    }
                }
                """
            )
        );
    }

    [Fact]
    public async Task AGenericNameParameterizesTheQualifiedNameItEnds()
    {
        var cu = await ParseAsync("""

            class Person { }

            class Use
            {
                System.Collections.Generic.Dictionary<string, Person> people;
            }
            """);

        var type = Assert.IsType<ParameterizedType>(
            Collect<VariableDeclarations>(cu).Single().TypeExpression);
        var name = Assert.IsType<FieldAccess>(type.Clazz);
        Assert.Equal("Dictionary", name.Name.Element.SimpleName);
        Assert.Equal("System.Collections.Generic.Dictionary`2",
            Assert.IsType<JavaType.Class>(name.Name.Element.Type).FullyQualifiedName);
        Assert.IsType<JavaType.Parameterized>(type.Type);
        var arguments = type.TypeParameters!.Elements.Select(a => a.Element).ToList();
        Assert.Equal(2, arguments.Count);
        // The arguments are trees of their own, which recipes and code search read.
        var person = Assert.IsType<Identifier>(arguments[1]);
        Assert.Equal("Person", person.SimpleName);
        Assert.Equal("Person", Assert.IsType<JavaType.Class>(person.Type).FullyQualifiedName);
    }

    [Fact]
    public async Task AGenericNameQualifyingAnotherIsParameterizedItself()
    {
        var cu = await ParseAsync("""
            class Person { }

            class Outer<T>
            {
                public class Box<U> { }
            }

            class Use
            {
                Outer<int>.Box<Person> box;
            }
            """);

        var type = Assert.IsType<ParameterizedType>(
            Collect<VariableDeclarations>(cu).Single().TypeExpression);
        var access = Assert.IsType<FieldAccess>(type.Clazz);
        Assert.Equal("Box", access.Name.Element.SimpleName);
        var outer = Assert.IsType<ParameterizedType>(access.Target);
        Assert.Equal("Outer", Assert.IsType<Identifier>(outer.Clazz).SimpleName);
        var person = Assert.IsType<Identifier>(type.TypeParameters!.Elements.Single().Element);
        Assert.Equal("Person", Assert.IsType<JavaType.Class>(person.Type).FullyQualifiedName);
    }

    [Theory]
    [InlineData("int f = N.Box<Person>.Count;")]
    [InlineData("int f = N.Box<Person>.Make();")]
    [InlineData("int f = N . /* spaced */ Box < Person > . Count;")]
    [InlineData("string f = nameof(N.Box<Person>);")]
    public async Task AQualifiedGenericNameInAnExpressionIsParameterized(string field)
    {
        var cu = await ParseAsync($$"""
            class Person { }

            class Use
            {
                {{field}}
            }

            namespace N
            {
                class Box<T>
                {
                    public static int Count;
                    public static int Make() => 1;
                }
            }
            """);

        Assert.Empty(Collect<MemberReference>(cu));
        var type = Assert.Single(Collect<ParameterizedType>(cu));
        var name = Assert.IsType<FieldAccess>(type.Clazz);
        Assert.Equal("Box", name.Name.Element.SimpleName);
        Assert.Equal("N.Box`1", Assert.IsType<JavaType.Class>(name.Type).FullyQualifiedName);
        Assert.IsType<JavaType.Parameterized>(type.Type);
        var person = Assert.IsType<Identifier>(type.TypeParameters!.Elements.Single().Element);
        Assert.Equal("Person", Assert.IsType<JavaType.Class>(person.Type).FullyQualifiedName);
    }

    [Fact]
    public async Task AQualifiedGenericMethodGroupStaysAMemberReference()
    {
        var cu = await ParseAsync("""
            class Use
            {
                System.Func<int, int> f = N.Methods.Same<int>;
            }

            namespace N
            {
                static class Methods { public static T Same<T>(T t) => t; }
            }
            """);

        Assert.Equal("Same", Assert.Single(Collect<MemberReference>(cu)).Reference.Element.SimpleName);
    }

    [Fact]
    public async Task AnAliasQualifiedGenericNameQualifyingAnotherIsParameterized()
    {
        var cu = await ParseAsync("""
            class Person { }

            class Outer<T>
            {
                public class Inner { }
            }

            class Use
            {
                global::Outer<Person>.Inner inner;
            }
            """);

        var access = Assert.IsType<FieldAccess>(Collect<VariableDeclarations>(cu).Single().TypeExpression);
        var outer = Assert.IsType<ParameterizedType>(Assert.IsType<AliasQualifiedName>(access.Target).Name);
        var person = Assert.IsType<Identifier>(outer.TypeParameters!.Elements.Single().Element);
        Assert.Equal("Person", Assert.IsType<JavaType.Class>(person.Type).FullyQualifiedName);
    }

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
        var compilation = CSharpCompilation.Create("QualifiedGenericNames", [syntax], refs,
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
