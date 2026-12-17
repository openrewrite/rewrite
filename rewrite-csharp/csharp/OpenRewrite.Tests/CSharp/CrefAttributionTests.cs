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

namespace OpenRewrite.Tests.CSharp;

/// <summary>
/// A documentation comment's <c>cref</c> carries a reference tree to the type or member it names, typed as a use
/// of it is.
/// </summary>
public class CrefAttributionTests
{
    private const string Source = """
        using System.Collections.Generic;
        namespace Shapes
        {
            /// <summary>
            /// A <see cref="Square"/> grows by <see cref="Grow(double)"/> and <see cref="Square.Grow"/>.
            /// Its <see cref="Side"/> is a <see cref="System.Double"/>, compared with <see cref="int.CompareTo(int)"/>.
            /// </summary>
            /// <seealso cref="operator +(Square, Square)"/>
            /// <seealso cref="List{T}"/>
            public class Square
            {
                public double Side { get; set; }

                /// <remarks>Calls <see cref="Missing"/>.</remarks>
                public void Grow(double by) => Side += by;

                public static Square operator +(Square a, Square b) => a;
            }
        }
        """;

    [Fact]
    public async Task CrefsReferToTheTypesAndMembersTheyName()
    {
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(Source);
        var compilation = CSharpCompilation.Create("Crefs", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        var cu = new CSharpParser().Parse(Source, semanticModel: compilation.GetSemanticModel(syntax));
        Assert.Equal(Source, new CSharpPrinter<object>().Print(cu));

        var crefs = new List<CsDocComment.XmlCrefAttribute>();
        new CrefCollector(crefs).Visit(cu, 0);
        Assert.Equal(9, crefs.Count);
        var square = Assert.IsType<ClassDeclaration>(((NamespaceDeclaration)cu.Members[0].Element)
            .Members[0].Element);
        var grow = square.Body.Statements.Select(s => s.Element).OfType<MethodDeclaration>().Single().MethodType;

        // A type
        var type = Assert.IsType<Identifier>(crefs[0].Reference);
        Assert.Equal("Square", type.SimpleName);
        Assert.Same(square.Type, type.Type);

        // A method named with its parameters, and without them in a type
        var withParameters = Assert.IsType<MethodInvocation>(crefs[1].Reference);
        Assert.Same(grow, withParameters.MethodType);
        Assert.Equal("double", Assert.IsType<Identifier>(withParameters.Arguments.Elements.Single().Element).SimpleName);
        var inType = Assert.IsType<MemberReference>(crefs[2].Reference);
        Assert.Same(grow, inType.MethodType);
        Assert.Same(square.Type, Assert.IsType<Identifier>(inType.Containing.Element).Type);

        // A property, a qualified type and a member of a built-in type
        var side = Assert.IsType<JavaType.Variable>(Assert.IsType<Identifier>(crefs[3].Reference).FieldType);
        Assert.Equal("Side", side.Name);
        Assert.Same(square.Type, side.Owner);
        var qualified = Assert.IsType<FieldAccess>(crefs[4].Reference);
        Assert.Equal(JavaType.Primitive.Of(JavaType.PrimitiveKind.Double), qualified.Type);
        var compareTo = Assert.IsType<MethodInvocation>(crefs[5].Reference).MethodType!;
        Assert.Equal("System.Int32", TypeUtils.GetFullyQualifiedName(compareTo.DeclaringType));

        // An operator and a generic type
        Assert.Equal("op_Addition", Assert.IsType<MethodInvocation>(crefs[6].Reference).MethodType!.Name);
        Assert.Equal("System.Collections.Generic.List`1",
            TypeUtils.GetFullyQualifiedName(Assert.IsType<Identifier>(crefs[7].Reference).Type));

        // A name that binds to nothing keeps its name, without types
        var missing = Assert.IsType<Identifier>(crefs[8].Reference);
        Assert.Equal("Missing", missing.SimpleName);
        Assert.Null(missing.Type);
    }

    [Fact]
    public void CrefsWithoutASemanticModelHaveNoReference()
    {
        var cu = new CSharpParser().Parse(Source);
        var crefs = new List<CsDocComment.XmlCrefAttribute>();
        new CrefCollector(crefs).Visit(cu, 0);
        Assert.Equal(9, crefs.Count);
        Assert.All(crefs, c => Assert.Null(c.Reference));
    }

    private sealed class CrefCollector(List<CsDocComment.XmlCrefAttribute> crefs) : CSharpVisitor<int>
    {
        public override Space VisitSpace(Space space, int p)
        {
            foreach (var doc in space.Comments.OfType<CsDocComment.DocComment>())
                Collect(doc.Body);
            return base.VisitSpace(space, p);
        }

        private void Collect(IList<CsDocComment> nodes)
        {
            foreach (var node in nodes)
            {
                switch (node)
                {
                    case CsDocComment.XmlCrefAttribute cref:
                        crefs.Add(cref);
                        break;
                    case CsDocComment.XmlElement element:
                        Collect(element.Attributes);
                        Collect(element.Content);
                        break;
                    case CsDocComment.XmlEmptyElement empty:
                        Collect(empty.Attributes);
                        break;
                }
            }
        }
    }
}
