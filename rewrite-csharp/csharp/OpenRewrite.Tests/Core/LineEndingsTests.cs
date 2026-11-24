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
using OpenRewrite.CSharp.Format;
using OpenRewrite.Java;
using OpenRewrite.Test;
using OpenRewrite.Xml;
using ExecutionContext = OpenRewrite.Core.ExecutionContext;

namespace OpenRewrite.Tests.Core;

public class LineEndingsTests : RewriteTest
{
    [Theory]
    [InlineData("\r\n")]
    [InlineData("\n")]
    public void InsertedLinesUseTheLineEndingOfTheFile(string ending) =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\n\n    ")),
            CSharp($"class A{ending}{{{ending}    void M() {{ }}{ending}}}{ending}",
                $"class A{ending}{{{ending}{ending}    void N() {{ }}{ending}}}{ending}"));

    [Fact]
    public void InsertedCrlfBecomesTheLfOfTheFile() =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\r\n\r\n    ")),
            CSharp("class A\n{\n    void M() { }\n}\n", "class A\n{\n\n    void N() { }\n}\n"));

    [Fact]
    public void InsertedCommentsUseTheLineEndingOfTheFile() =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\n    /// <summary>\n    /// M.\n    /// </summary>\n    /* a\n b */\n    ")),
            CSharp("class A\r\n{\r\n    void M() { }\r\n}\r\n",
                "class A\r\n{\r\n    /// <summary>\r\n    /// M.\r\n    /// </summary>\r\n    /* a\r\n b */\r\n" +
                "    void N() { }\r\n}\r\n"));

    [Fact]
    public void ReplacedDocCommentUsesTheLineEndingOfTheFile() =>
        RewriteRun(
            spec => spec.SetRecipe(new AddLineToDocComments()),
            CSharp("class A\r\n{\r\n    /// <summary>M.</summary>\r\n    void M() { }\r\n}\r\n",
                "class A\r\n{\r\n    /// <summary>M.</summary>\r\n    /// More.\r\n    void M() { }\r\n}\r\n"));

    [Fact]
    public void MixedFileKeepsItsLinesAndGetsItsPredominantEnding() =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\n\n    ")),
            CSharp("class A\r\n{\r\n    int f;\n    int g;\r\n    void M() { }\r\n}\r\n",
                "class A\r\n{\r\n    int f;\n    int g;\r\n\r\n    void N() { }\r\n}\r\n"));

    [Fact]
    public void FileOnOneLineKeepsWhatTheRecipeInserts() =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\r\n")),
            CSharp("class A { void M() { } }", "class A {\r\nvoid N() { } }"));

    [Fact]
    public void StringLiteralsAreLeftAlone() =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\n\n    ")),
            CSharp("class A\r\n{\r\n    string s = @\"a\nb\";\r\n    void M() { }\r\n}\r\n",
                "class A\r\n{\r\n    string s = @\"a\nb\";\r\n\r\n    void N() { }\r\n}\r\n"));

    [Fact]
    public void ConvertingAllLineEndingsIsKept() =>
        RewriteRun(
            spec => spec.SetRecipe(new ToLf()),
            CSharp("class A\r\n{\r\n    void M() { }\r\n}\r\n", "class A\n{\n    void M() { }\n}\n"));

    [Fact]
    public void FileWithPreprocessorBranchesKeepsItsLineEnding() =>
        RewriteRun(
            spec => spec.SetRecipe(new RenameMethod("\n\n    ")),
            CSharp(
                "class A\r\n{\r\n#if X\r\n    int f;\r\n    int g;\r\n    int h;\r\n#else\r\n    int i;\r\n#endif\r\n" +
                "    int j;\r\n    void M() { }\r\n}\r\n",
                "class A\r\n{\r\n#if X\r\n    int f;\r\n    int g;\r\n    int h;\r\n#else\r\n    int i;\r\n#endif\r\n" +
                "    int j;\r\n\r\n    void N() { }\r\n}\r\n"));

    [Fact]
    public void RebuiltXmlUsesTheLineEndingOfTheFile() =>
        RewriteRun(
            spec => spec.SetRecipe(new RebuildProject()),
            new SourceSpec("<Project>\r\n  <ItemGroup/>\r\n</Project>",
                "<Project Sdk=\"A\">\r\n  <PropertyGroup>\r\n  </PropertyGroup>\r\n</Project>", "a.props")
            {
                PlainXml = true
            });

    [Fact]
    public void InsertedXmlUsesTheLineEndingOfTheFile() =>
        RewriteRun(
            spec => spec.SetRecipe(new AddPropertyGroup()),
            new SourceSpec("<Project>\r\n  <ItemGroup/>\r\n</Project>\r\n",
                "<Project>\r\n  <ItemGroup/>\r\n  <PropertyGroup>\r\n    <A>b</A>\r\n  </PropertyGroup>\r\n</Project>\r\n",
                "a.props") { PlainXml = true });

    [Theory]
    [InlineData(null)]
    [InlineData("\n")]
    public void FormattingUsesTheLineEndingOfTheFile(string? configured)
    {
        var cu = new CSharpParser().Parse("class A\r\n{\r\n    void M() { int i; }\r\n}\r\n");
        if (configured != null)
            cu = cu.WithMarkers(cu.Markers.Add(new CSharpFormatStyle(Guid.NewGuid(), newLine: configured)));

        Assert.Equal("class A\r\n{\r\n    void M()\r\n    {\r\n        int i;\r\n    }\r\n}\r\n",
            new CSharpPrinter<int>().Print(RoslynFormatter.Format(cu)));
    }

    private abstract class EditRecipe : OpenRewrite.Core.Recipe
    {
        public override string DisplayName => "Edit";
        public override string Description => "Edits a source.";
    }

    private class RenameMethod(string prefix) : EditRecipe
    {
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor(prefix);

        private class Visitor(string prefix) : CSharpVisitor<ExecutionContext>
        {
            public override J VisitMethodDeclaration(MethodDeclaration method, ExecutionContext ctx) =>
                method.Name.SimpleName == "N"
                    ? method
                    : method
                        .WithPrefix(Space.FormatWithComments(prefix))
                        .WithName(method.Name.WithSimpleName("N"));
        }
    }

    private class AddLineToDocComments : EditRecipe
    {
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor();

        private class Visitor : CSharpVisitor<ExecutionContext>
        {
            public override Space VisitSpace(Space space, ExecutionContext ctx) =>
                space.WithComments(ListUtils.Map(space.Comments, OpenRewrite.Core.Comment? (c) =>
                    c is CsDocComment.DocComment doc && !doc.Body.OfType<CsDocComment.LineBreak>().Any()
                        ? doc.WithBody([
                            ..doc.Body,
                            new CsDocComment.LineBreak(Guid.NewGuid(), "\n    ///", Markers.Empty),
                            new CsDocComment.XmlText(Guid.NewGuid(), Markers.Empty, " More.")
                        ])
                        : c));
        }
    }

    private class ToLf : EditRecipe
    {
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor();

        private class Visitor : CSharpVisitor<ExecutionContext>
        {
            public override Space VisitSpace(Space space, ExecutionContext ctx) =>
                space.WithWhitespace(space.Whitespace.Replace("\r\n", "\n"));
        }
    }

    private class RebuildProject : EditRecipe
    {
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor();

        private class Visitor : XmlVisitor<ExecutionContext>
        {
            public override OpenRewrite.Xml.Xml VisitDocument(Document document, ExecutionContext ctx) =>
                document.Root.Attributes.Count > 0
                    ? document
                    : document.WithRoot(TagExtensions.BuildTag(
                        "<Project Sdk=\"A\">\n  <PropertyGroup>\n  </PropertyGroup>\n</Project>"));
        }
    }

    private class AddPropertyGroup : EditRecipe
    {
        public override ITreeVisitor<ExecutionContext> GetVisitor() => new Visitor();

        private class Visitor : XmlVisitor<ExecutionContext>
        {
            public override OpenRewrite.Xml.Xml VisitTag(Tag tag, ExecutionContext ctx) =>
                tag.Name != "Project" || tag.ContentList!.OfType<Tag>().Any(t => t.Name == "PropertyGroup")
                    ? tag
                    : tag.WithContentList([
                        ..tag.ContentList!,
                        TagExtensions.BuildTag("<PropertyGroup>\n    <A>b</A>\n  </PropertyGroup>").WithPrefix("\n  ")
                    ]);
        }
    }
}
