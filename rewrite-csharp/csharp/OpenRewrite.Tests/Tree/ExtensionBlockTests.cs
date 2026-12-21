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

/// <summary>
/// C# 14 extension blocks parse into a <see cref="ExtensionBlockDeclaration"/> that holds their members.
/// </summary>
public class ExtensionBlockTests : RewriteTest
{
    [Fact]
    public void ExtensionBlockWithMethodAndProperty()
    {
        RewriteRun(
            CSharp(
                """
                public static class Extensions
                {
                    extension(string text)
                    {
                        public bool IsBlank => text.Trim().Length == 0;

                        public string Twice() => text + text;
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void GenericExtensionBlockWithConstraint()
    {
        RewriteRun(
            CSharp(
                """
                using System.Collections.Generic;
                public static class Extensions
                {
                    extension<T>( IEnumerable<T> source ) where T : class
                    {
                        public T? FirstOrNone() { foreach (var item in source) return item; return null; }
                    }
                }
                """
            )
        );
    }

    [Fact]
    public void ExtensionBlockWithStaticMembersAndUnnamedReceiver()
    {
        RewriteRun(
            CSharp(
                """
                public static class Extensions
                {
                    extension (int)
                    {
                        public static int Zero => 0;
                    }

                    /* before */ extension(int value) /* after */ { }
                }
                """
            )
        );
    }

    [Fact]
    public void ExtensionBlockWithTrailingSemicolon()
    {
        RewriteRun(
            CSharp(
                """
                public static class Extensions
                {
                    extension(int value)
                    {
                        public int Doubled => value * 2;
                    } ;
                }
                """
            )
        );
    }

    [Fact]
    public void ExtensionBlockHoldsItsMembers()
    {
        const string source = """
            public static class Extensions
            {
                extension<T>(T[] items)
                {
                    public int Size => items.Length;
                    public T At(int index) => items[index];
                }
            }
            """;
        var cu = new CSharpParser().Parse(source);
        Assert.Equal(source, new CSharpPrinter<int>().Print(cu));
        var type = Assert.IsType<ClassDeclaration>(cu.Members[0].Element);
        var block = Assert.IsType<ExtensionBlockDeclaration>(type.Body.Statements.Single().Element);

        Assert.Equal(KeywordKind.Extension, block.ExtensionKeyword.Kind);
        Assert.Equal("T", Assert.IsType<Identifier>(Assert.Single(block.TypeParameters!.Elements).Element.Name).SimpleName);
        var receiver = Assert.IsType<VariableDeclarations>(Assert.Single(block.Parameters.Elements).Element);
        Assert.Equal("items", receiver.Variables.Single().Element.Name.SimpleName);
        Assert.Collection(block.Body.Statements,
            s => Assert.Equal("Size", Assert.IsType<PropertyDeclaration>(s.Element).Name.SimpleName),
            s => Assert.Equal("At", Assert.IsType<MethodDeclaration>(s.Element).Name.SimpleName));
    }
}
