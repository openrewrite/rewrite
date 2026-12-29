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
using OpenRewrite.Xml;
using Attribute = OpenRewrite.Xml.Attribute;

namespace OpenRewrite.CSharp;

/// <summary>
/// One change to a build file, addressed by the id of the tag it changes so that it still applies after other
/// recipes changed the same file. <see cref="Recipe"/> is the recipe credited with it.
/// </summary>
internal abstract record BuildFileEdit(string SourcePath, Recipe? Recipe)
{
    /// <summary>Replaces the text of a tag, such as a property.</summary>
    internal sealed record SetValue(string SourcePath, Recipe? Recipe, Guid TagId, string Value) : BuildFileEdit(SourcePath, Recipe);

    /// <summary>Sets an attribute of a tag, such as <c>Version</c> or <c>Condition</c>, adding it when absent.</summary>
    internal sealed record SetAttribute(string SourcePath, Recipe? Recipe, Guid TagId, string Name, string Value) : BuildFileEdit(SourcePath, Recipe);

    /// <summary>Removes a tag, and its item group when that is left empty.</summary>
    internal sealed record Remove(string SourcePath, Recipe? Recipe, Guid TagId) : BuildFileEdit(SourcePath, Recipe);

    /// <summary>Appends <see cref="Xml"/> to the children of a tag, indented like its siblings.</summary>
    internal sealed record Append(string SourcePath, Recipe? Recipe, Guid ParentId, string Xml) : BuildFileEdit(SourcePath, Recipe);

    /// <summary>Applies <paramref name="edits"/> to <paramref name="document"/>, skipping edits whose tag is gone.</summary>
    internal static Document Apply(Document document, IEnumerable<BuildFileEdit> edits)
    {
        var list = edits.ToList();
        if (list.Count == 0)
            return document;
        var newline = XmlParser.Print(document).Contains("\r\n") ? "\r\n" : "\n";
        var result = (Document)new Applier(list, newline).Visit(document, 0)!;
        foreach (var removal in list.OfType<Remove>())
        {
            var target = Find(result, removal.TagId);
            if (target != null)
                result = (Document)new RemoveContentVisitor<int>(target, true, false).Visit(result, 0)!;
        }
        return result;
    }

    internal static Tag? Find(Document document, Guid id)
    {
        Tag? found = null;
        new Finder(id, t => found = t).Visit(document, 0);
        return found;
    }

    private sealed class Finder(Guid id, Action<Tag> found) : XmlVisitor<int>
    {
        public override Xml.Xml VisitTag(Tag tag, int p)
        {
            if (tag.Id == id) found(tag);
            return base.VisitTag(tag, p);
        }
    }

    private sealed class Applier(List<BuildFileEdit> edits, string newline) : XmlVisitor<int>
    {
        public override Xml.Xml VisitTag(Tag tag, int p)
        {
            var t = (Tag)base.VisitTag(tag, p);
            foreach (var edit in edits)
            {
                switch (edit)
                {
                    case SetValue v when v.TagId == t.Id:
                        t = WithValue(t, v.Value);
                        break;
                    case SetAttribute a when a.TagId == t.Id:
                        t = WithAttribute(t, a.Name, a.Value);
                        break;
                    case Append a when a.ParentId == t.Id:
                        t = WithChild(t, a.Xml);
                        break;
                }
            }
            return t;
        }

        private static Tag WithValue(Tag tag, string value)
        {
            if (tag.ContentList is { Count: 1 } && tag.ContentList[0] is CharData existing)
                return existing.Text == value ? tag : tag.WithContentList([existing.WithText(value)]);
            return tag.WithContentList([new CharData(Tree.RandomId(), "", Markers.Empty, false, value, "")])
                .WithClosingTag(tag.ClosingTag ?? new Tag.Closing(Tree.RandomId(), "", Markers.Empty, tag.Name, ""))
                .WithBeforeTagDelimiterPrefix(tag.ClosingTag == null ? "" : tag.BeforeTagDelimiterPrefix);
        }

        private static Tag WithAttribute(Tag tag, string name, string value)
        {
            if (tag.GetAttributeValue(name) is { } current)
                return current == value ? tag : tag.ChangeAttribute(name, value);
            var parsed = TagExtensions.BuildTag($"<x {name}=\"{System.Security.SecurityElement.Escape(value)}\"/>");
            var attributes = new List<Attribute>(tag.Attributes) { parsed.Attributes[0].WithPrefix(" ") };
            return tag.WithAttributes(attributes);
        }

        private Tag WithChild(Tag parent, string xml)
        {
            var indent = ChildIndent(parent);
            var child = TagExtensions.BuildTag(Indented(xml, indent)).WithPrefix(newline + indent);
            var closingIndent = parent.ClosingTag?.Prefix is { } closing && closing.LastIndexOf('\n') is var i and >= 0
                ? closing[(i + 1)..]
                : indent.Length >= 2 ? indent[..^2] : "";
            var content = new List<Content>(parent.ContentList ?? []) { child };
            var closingTag = (parent.ClosingTag ?? new Tag.Closing(Tree.RandomId(), "", Markers.Empty, parent.Name, ""))
                .WithPrefix(newline + closingIndent);
            return parent.WithContentList(content).WithClosingTag(closingTag)
                .WithBeforeTagDelimiterPrefix(parent.ClosingTag == null ? "" : parent.BeforeTagDelimiterPrefix);
        }

        // Children of an appended tag are indented one level below it, with the file's newline.
        private string Indented(string xml, string indent)
        {
            var lines = xml.Replace("\r\n", "\n").Split('\n');
            return string.Join(newline, lines.Select((line, i) => i == 0 ? line : indent + line));
        }

        private static string ChildIndent(Tag parent)
        {
            foreach (var content in parent.ContentList ?? [])
            {
                if (content is Tag child && child.Prefix.LastIndexOf('\n') is var i and >= 0)
                    return child.Prefix[(i + 1)..];
            }
            if (parent.ClosingTag?.Prefix is { } closing && closing.LastIndexOf('\n') is var j and >= 0)
                return closing[(j + 1)..] + "  ";
            return "  ";
        }
    }
}
