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
using Antlr4.Runtime;

namespace OpenRewrite.Xml.Grammar;

/// <summary>
/// Superclass of the generated <see cref="XMLParser"/>, set by the <c>superClass</c> option of <c>XMLParser.g4</c>,
/// mirroring Java's <c>org.openrewrite.xml.internal.grammar.XMLParserBase</c>. The grammar's void-element predicate
/// calls these members by their Java names, hence the casing.
/// </summary>
public abstract class XMLParserBase : Parser
{
    public bool htmlMode = false;

    private static readonly HashSet<string> VoidElements =
    [
        "area", "base", "basefont", "bgsound", "br", "col", "embed", "frame", "hr", "img", "input", "keygen", "link",
        "meta", "param", "source", "track", "wbr"
    ];

    protected XMLParserBase(ITokenStream input, TextWriter output, TextWriter errorOutput)
        : base(input, output, errorOutput)
    {
    }

    public bool isVoidElement(string? name)
    {
        return htmlMode && name != null && VoidElements.Contains(name.ToLowerInvariant());
    }

    /// <summary>
    /// Whether the start tag just read is that of an HTML void element and its own end tag does not follow it
    /// directly, as it does in <c>&lt;br&gt;&lt;/br&gt;</c>.
    /// </summary>
    public bool isUnclosedVoidElement(string? name)
    {
        return isVoidElement(name) && !(TokenStream.LA(1) == XMLParser.OPEN && TokenStream.LA(2) == XMLParser.SLASH &&
                                        string.Equals(TokenStream.LT(3).Text, name, StringComparison.OrdinalIgnoreCase));
    }
}
