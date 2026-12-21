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
using OpenRewrite.CSharp.Rpc;
using OpenRewrite.Java;
using OpenRewrite.Test;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Rpc;

/// <summary>
/// A comment in the whitespace a marker holds makes the trip to Java and back, and both sides
/// print the file as it was written. A <c>///</c> comment travels as the documentation tree it
/// parses to, which the plain Java form of a comment cannot carry.
/// </summary>
public class CommentInMarkerRpcTest(RpcFixture fixture) : RpcRewriteTest(fixture)
{
    [Fact]
    public void DocCommentAfterTrailingCommaInEnum() =>
        AssertRoundTrip<TrailingComma>(
            """
            namespace Repro;

            public enum E
            {
                A,
                /// <summary>
                /// B
                /// </summary>
                //B
            }
            """,
            m => m.Suffix);

    [Fact]
    public void OtherCommentsAfterTrailingCommaInEnum() =>
        AssertRoundTrip<TrailingComma>(
            """
            namespace Repro;

            public enum E
            {
                A,
                // B
                /* C */
                /** D */
            }
            """,
            m => m.Suffix,
            docComment: false);

    [Fact]
    public async Task DocCommentWithCrefAfterTrailingComma()
    {
        const string source = """
            public enum E
            {
                A,
                /// <summary>Like <see cref="E"/>.</summary>
            }
            """;
        var refs = await Assemblies.Net90.ResolveAsync(LanguageNames.CSharp, CancellationToken.None);
        var syntax = CSharpSyntaxTree.ParseText(source);
        var compilation = CSharpCompilation.Create("Crefs", [syntax], refs,
            new CSharpCompilationOptions(OutputKind.DynamicallyLinkedLibrary));
        var cu = new CSharpParser().Parse(source, semanticModel: compilation.GetSemanticModel(syntax));

        var back = AssertRoundTrip<TrailingComma>(cu, source, m => m.Suffix);

        var doc = back.Suffix.Comments.OfType<CsDocComment.DocComment>().Single();
        var summary = doc.Body.OfType<CsDocComment.XmlElement>().Single();
        var see = summary.Content.OfType<CsDocComment.XmlEmptyElement>().Single();
        Assert.NotNull(see.Attributes.OfType<CsDocComment.XmlCrefAttribute>().Single().Reference);
    }

    [Fact]
    public void DocCommentAfterTrailingCommaInInitializer() =>
        AssertRoundTrip<TrailingComma>(
            """
            using System.Collections.Generic;

            class Test
            {
                List<int> Numbers = new List<int>
                {
                    1,
                    /// <summary>more to come</summary>
                };
            }
            """,
            m => m.Suffix);

    [Fact]
    public void DocCommentInNullConditionalElementAccess() =>
        AssertRoundTrip<NullSafe>(
            """
            class Test
            {
                int? M(int[]? o) => o?
                    /// <summary>the first</summary>
                    [0];
            }
            """,
            m => m.DotPrefix);

    [Fact]
    public void DocCommentBetweenRecordAndStruct() =>
        AssertRoundTrip<Struct>(
            """
            record
                /// <summary>a value</summary>
                struct Point(int X, int Y);
            """,
            m => m.Prefix);

    [Fact]
    public void DocCommentBetweenRecordAndClass() =>
        AssertRoundTrip<RecordClass>(
            """
            record
                /// <summary>a reference</summary>
                class Point(int X, int Y);
            """,
            m => m.Prefix);

    [Fact]
    public void DocCommentBeforeAccessorSemicolon() =>
        AssertRoundTrip<SemicolonPrefix>(
            """
            class Test
            {
                int _x;
                int P
                {
                    get => _x
                        /// <summary>the value</summary>
                        ;
                }
            }
            """,
            m => m.Prefix);

    [Fact]
    public void DocCommentBeforeConstraintParenthesis() =>
        AssertRoundTrip<ConstraintParentheses>(
            """
            class Test<T> where T : new
                /// <summary>any</summary>
                ( )
            {
            }
            """,
            m => m.Prefix);

    private static void AssertRoundTrip<TMarker>(string source, Func<TMarker, Space> space, bool docComment = true)
        where TMarker : Marker =>
        AssertRoundTrip(new CSharpParser().Parse(source, sourcePath: "Test.cs"), source, space, docComment);

    /// <summary>
    /// Sends the parsed source to Java, which sends each marker of type <typeparamref name="TMarker"/>
    /// back whole, and checks that the comment the marker holds arrived on both sides.
    /// </summary>
    private static TMarker AssertRoundTrip<TMarker>(CompilationUnit cu, string source, Func<TMarker, Space> space,
        bool docComment = true) where TMarker : Marker
    {
        Assert.Equal(source, new CSharpPrinter<object>().Print(cu));
        var sent = Assert.Single(MarkersOf<TMarker>(cu));
        Assert.Equal(docComment, space(sent).Comments.Any(c => c is CsDocComment.DocComment));

        var server = RewriteRpcServer.Current!;
        server.StoreLocalObject(cu.Id.ToString(), cu);
        var ctxId = Guid.NewGuid().ToString();
        server.StoreLocalObject(ctxId, new ExecutionContext());
        var returned = (CompilationUnit)server.VisitOnRemote("org.openrewrite.csharp.rpc.WhitespaceMarkerProbe",
            cu.Id.ToString(), "org.openrewrite.csharp.tree.Cs$CompilationUnit", ctxId,
            new Dictionary<string, object?>());

        Assert.Equal(source, returned.Markers.MarkerList.OfType<SearchResult>().Single().Description);
        var back = Assert.Single(MarkersOf<TMarker>(returned));
        Assert.NotEqual(sent.Id, back.Id);
        Assert.Equal(docComment, space(back).Comments.Any(c => c is CsDocComment.DocComment));
        Assert.Equal(source, new CSharpPrinter<object>().Print(returned.WithMarkers(cu.Markers)));
        return back;
    }

    private static List<TMarker> MarkersOf<TMarker>(J tree) where TMarker : Marker
    {
        var found = new List<TMarker>();
        new MarkerCollector<TMarker>(found).Visit(tree, 0);
        return found;
    }

    private sealed class MarkerCollector<TMarker>(List<TMarker> found) : CSharpVisitor<int> where TMarker : Marker
    {
        public override Marker VisitMarker(Marker marker, int p)
        {
            if (marker is TMarker m)
            {
                found.Add(m);
            }
            return base.VisitMarker(marker, p);
        }
    }
}
