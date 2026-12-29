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
using System.Runtime.CompilerServices;
using System.Text.RegularExpressions;
using OpenRewrite.CSharp;
using OpenRewrite.Java;
using OpenRewrite.Xml;
using XmlAttribute = OpenRewrite.Xml.Attribute;
using XmlComment = OpenRewrite.Xml.Comment;
using XmlTree = OpenRewrite.Xml.Xml;

namespace OpenRewrite.Core;

/// <summary>
/// Gives the lines a recipe adds to a source file the line ending the file uses. Recipes write <c>\n</c> where they
/// insert a line, whatever file it goes into. String literals are left alone, as their line breaks are content.
/// </summary>
internal static partial class LineEndings
{
    private static readonly ConditionalWeakTable<SourceFile, Counts> CountsOf = new();

    [GeneratedRegex(@"\r?\n")]
    private static partial Regex LineBreak();

    /// <summary>The line ending most lines of <paramref name="text"/> use, or null when it has no line breaks.</summary>
    public static string? Of(string text) => new Counts(text).Predominant;

    /// <summary>
    /// <paramref name="after"/> with the line ending of <paramref name="before"/> in the lines that are not in
    /// <paramref name="before"/>. An edit that changes nothing but line endings is kept.
    /// </summary>
    public static Tree? Preserve(Tree? before, Tree? after)
    {
        if (ReferenceEquals(before, after) || before is not SourceFile original || after is not SourceFile edited)
            return after;
        var originalCounts = Count(original);
        if (originalCounts.Predominant is not { } ending || Count(edited).Other(ending) == 0 ||
            Print(original).Replace("\r", "") == Print(edited).Replace("\r", ""))
            return after;

        // Only a file that mixes line endings has others to keep
        var kept = new Dictionary<Guid, HashSet<string>>();
        if (originalCounts.Other(ending) > 0)
        {
            Map(original, (id, text) =>
            {
                if (text.Contains('\n'))
                {
                    if (!kept.TryGetValue(id, out var texts))
                        kept[id] = texts = [];
                    texts.Add(text);
                }
                return text;
            });
        }
        return Map(edited, (id, text) =>
            !text.Contains('\n') || kept.TryGetValue(id, out var texts) && texts.Contains(text)
                ? text
                : LineBreak().Replace(text, ending));
    }

    /// <summary>
    /// Counted as printed, as the trees of preprocessor branches have line breaks in them that are not printed.
    /// </summary>
    private static Counts Count(SourceFile source) =>
        CountsOf.GetValue(source, static s => new Counts(Print(s)));

    private static string Print(SourceFile source) => source switch
    {
        J cs => new CSharpPrinter<int>().Print(cs),
        Document xml => XmlParser.Print(xml),
        _ => ""
    };

    /// <summary>
    /// Replaces each text between the tokens of <paramref name="source"/> by what <paramref name="map"/> returns for
    /// it and the id of the element it belongs to.
    /// </summary>
    private static Tree? Map(SourceFile source, Func<Guid, string, string> map) => source switch
    {
        J cs => new CSharpTexts(map).Visit(cs, 0),
        XmlTree xml => new XmlTexts(map).Visit(xml, 0),
        _ => source
    };

    private sealed class Counts
    {
        private readonly int _crlf;
        private readonly int _lf;

        public Counts(string text)
        {
            for (var i = text.IndexOf('\n'); i >= 0; i = text.IndexOf('\n', i + 1))
            {
                if (i > 0 && text[i - 1] == '\r')
                    _crlf++;
                else
                    _lf++;
            }
        }

        public string? Predominant => _crlf + _lf == 0 ? null : _crlf > _lf ? "\r\n" : "\n";

        public int Other(string ending) => ending == "\n" ? _crlf : _lf;
    }

    private sealed class CSharpTexts(Func<Guid, string, string> map) : CSharpVisitor<int>
    {
        private Guid Owner => Cursor.FirstEnclosing<J>()?.Id ?? Guid.Empty;

        public override Space VisitSpace(Space space, int p)
        {
            if (space.Comments.Count == 0)
                return space.Whitespace.Contains('\n') ? space.WithWhitespace(map(Owner, space.Whitespace)) : space;
            var owner = Owner;
            return space
                .WithWhitespace(map(owner, space.Whitespace))
                .WithComments(ListUtils.Map(space.Comments, comment => MapComment(comment, owner)));
        }

        private Comment MapComment(Comment comment, Guid owner)
        {
            if (comment is CsDocComment.DocComment doc)
            {
                doc = (CsDocComment.DocComment)new DocCommentTexts(this, map, owner).Visit(doc, 0)!;
                return doc.WithSuffix(map(owner, doc.Suffix));
            }
            if (comment is not TextComment textComment)
                return comment;
            var text = map(owner, comment.Text);
            var suffix = map(owner, comment.Suffix);
            return text == comment.Text && suffix == comment.Suffix
                ? comment
                : new TextComment(text, suffix, comment.Multiline, textComment.Markers);
        }
    }

    private sealed class DocCommentTexts(CSharpTexts outer, Func<Guid, string, string> map, Guid owner)
        : CsDocCommentVisitor<int>(outer)
    {
        public override CsDocComment VisitXmlText(CsDocComment.XmlText text, int p) =>
            text.WithText(map(owner, text.Text));

        public override CsDocComment VisitLineBreak(CsDocComment.LineBreak lineBreak, int p) =>
            lineBreak.WithMargin(map(owner, lineBreak.Margin));
    }

    private sealed class XmlTexts(Func<Guid, string, string> map) : XmlVisitor<int>
    {
        public override XmlTree? PostVisit(XmlTree tree, int p)
        {
            string M(string text) => map(tree.Id, text);
            return tree switch
            {
                Document d => d.WithPrefix(M(d.Prefix)).WithEof(M(d.Eof)),
                Prolog x => x.WithPrefix(M(x.Prefix)),
                XmlDecl x => x.WithPrefix(M(x.Prefix)).WithBeforeTagDelimiterPrefix(M(x.BeforeTagDelimiterPrefix)),
                ProcessingInstruction x =>
                    x.WithPrefix(M(x.Prefix)).WithBeforeTagDelimiterPrefix(M(x.BeforeTagDelimiterPrefix)),
                Tag x => x.WithPrefix(M(x.Prefix)).WithBeforeTagDelimiterPrefix(M(x.BeforeTagDelimiterPrefix)),
                Tag.Closing x => x.WithPrefix(M(x.Prefix)).WithBeforeTagDelimiterPrefix(M(x.BeforeTagDelimiterPrefix)),
                XmlAttribute x => x.WithPrefix(M(x.Prefix)).WithBeforeEquals(M(x.BeforeEquals)),
                XmlAttribute.Value x => x.WithPrefix(M(x.Prefix)).WithVal(M(x.Val)),
                CharData x => x.WithPrefix(M(x.Prefix)).WithText(M(x.Text)).WithAfterText(M(x.AfterText)),
                XmlComment x => x.WithPrefix(M(x.Prefix)).WithText(M(x.Text)),
                _ => tree
            };
        }
    }
}
