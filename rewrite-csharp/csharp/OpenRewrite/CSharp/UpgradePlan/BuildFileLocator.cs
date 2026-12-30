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
using OpenRewrite.Xml;

namespace OpenRewrite.CSharp;

/// <summary>
/// Finds in a build file's LST the element MSBuild evaluation named: the n-th property or item of a name, counted in
/// document order as MSBuild counts them, which leaves out the opaque content of <c>ProjectExtensions</c>.
/// </summary>
internal static class BuildFileLocator
{
    internal static Tag? Find(Document document, string elementName, bool isItem, int ordinal)
    {
        var parentName = isItem ? "ItemGroup" : "PropertyGroup";
        var index = 0;
        foreach (var (tag, parent) in Walk(document.Root, null))
        {
            if (!LocalName(tag.Name).Equals(elementName, StringComparison.OrdinalIgnoreCase) ||
                parent == null || !LocalName(parent.Name).Equals(parentName, StringComparison.OrdinalIgnoreCase))
                continue;
            if (index++ == ordinal)
                return tag;
        }
        return null;
    }

    internal static Tag? Find(Document document, ItemLocation location) =>
        Find(document, location.ItemType, true, location.Ordinal);

    /// <summary>The tag that contains the tag with <paramref name="id"/>.</summary>
    internal static Tag? Parent(Document document, Guid id) =>
        Walk(document.Root, null).FirstOrDefault(e => e.Tag.Id == id).Parent;

    /// <summary>Every tag of the document with a <c>Condition</c> attribute.</summary>
    internal static IEnumerable<Tag> Conditioned(Document document) =>
        Walk(document.Root, null).Select(e => e.Tag).Where(t => t.GetAttributeValue("Condition") != null);

    /// <summary>The tag holding <paramref name="location"/>'s value: a property, an item, or an item's metadata element.</summary>
    internal static Tag? Find(Document document, ValueLocation location)
    {
        var element = Find(document, location.ElementName, location.IsItem, location.Ordinal);
        if (element == null || location.Metadata == null || location.AsAttribute)
            return element;
        return element.GetChildren().FirstOrDefault(c => LocalName(c.Name).Equals(location.Metadata, StringComparison.OrdinalIgnoreCase));
    }

    private static IEnumerable<(Tag Tag, Tag? Parent)> Walk(Tag tag, Tag? parent)
    {
        yield return (tag, parent);
        if (LocalName(tag.Name).Equals("ProjectExtensions", StringComparison.OrdinalIgnoreCase))
            yield break;
        foreach (var child in tag.GetChildren())
        foreach (var entry in Walk(child, tag))
            yield return entry;
    }

    internal static string LocalName(string name) => name.Split(':')[^1];
}
