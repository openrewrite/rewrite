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
import {emptyMarkers, markers, Markers, MarkersKind, ParseExceptionResult} from "../markers";
import {Parser, ParserInput, parserInputRead, Parsers} from "../parser";
import {SourceFile} from "../tree";
import {randomId} from "../uuid";
import {HTML_OPTIONAL_END_TAGS} from "./html";
import {Xml} from "./tree";
import {PlainText} from "../text/tree";

/**
 * Markup outside a document's single root element, or in HTML that closes no open element, mirroring
 * `XmlParserVisitor.ContentOutsideRootException`.
 */
class ContentOutsideRootError extends Error {
    override name = "ContentOutsideRootException";
}

/**
 * A malformed start tag in HTML that holds template syntax, mirroring `XmlParserVisitor.TemplatedStartTagException`.
 */
class TemplatedStartTagError extends Error {
    override name = "TemplatedStartTagException";
}

const ACCEPTED_FILE_EXTENSIONS = new Set([
    "xml", "wsdl", "xhtml", "xsd", "xsl", "xslt", "xmi", "tld", "jxb", "xjb", "jspx", "tagx",
    "mapxmi", "tblxmi", "dbxmi", "schxmi",
    "det", "pjb", "qjb", "sjb", "prt", "srt", "psc", "ssc", "tbd", "tfm", "dqs", "stp", "dcn", "pst",
    "csproj", "vbproj", "fsproj", "props", "targets", "slnx",
    "projitems", "shproj", "vcxproj", "sqlproj", "njsproj", "pyproj", "wapproj", "ruleset", "dotsettings",
    "jrxml"
]);

const HTML_FILE_EXTENSIONS = new Set(["html", "htm", "jsp", "jspf", "tag"]);

const HTML_VOID_ELEMENTS = new Set([
    "area", "base", "basefont", "bgsound", "br", "col", "embed", "frame", "hr", "img", "input", "keygen", "link",
    "meta", "param", "source", "track", "wbr"
]);

const HTML_RAW_TEXT_ELEMENTS = new Set(["script", "style"]);
/**
 * Elements whose content is text like that of {@link HTML_RAW_TEXT_ELEMENTS}, except for character references.
 */
const HTML_ESCAPABLE_RAW_TEXT_ELEMENTS = new Set(["textarea", "title"]);

/**
 * Parses XML into an {@link Xml.Document} that prints back byte for byte. The tree has the shape
 * `org.openrewrite.xml.XmlParser` gives the same source, down to which element each run of whitespace
 * is the prefix of, so that a recipe sees the same tree whichever side parsed the file. HTML and JSP files are
 * read with the leniency of `org.openrewrite.xml.internal.HtmlXmlLexer`.
 */
export class XmlParser extends Parser {

    /**
     * Whether `org.openrewrite.xml.XmlParser` takes the file at this path.
     */
    static accept(sourcePath: string): boolean {
        if (isHtml(sourcePath)) {
            return true;
        }
        const fileName = sourcePath.substring(Math.max(sourcePath.lastIndexOf("/"), sourcePath.lastIndexOf("\\")) + 1);
        const dot = fileName.lastIndexOf(".");
        if (0 < dot && dot < fileName.length - 1 &&
            ACCEPTED_FILE_EXTENSIONS.has(fileName.substring(dot + 1).toLowerCase())) {
            return true;
        }
        const lower = fileName.toLowerCase();
        return lower === "nuget.config" || lower === "packages.config" ||
            lower === ".wmproject.properties" ||
            ((lower.startsWith("app.") || lower.startsWith("web.")) && lower.endsWith(".config"));
    }

    async *parse(...sourcePaths: ParserInput[]): AsyncGenerator<SourceFile> {
        for (const input of sourcePaths) {
            const sourcePath = this.relativePath(input);
            try {
                const text = parserInputRead(input);
                const bom = text.startsWith("\uFEFF");
                const source = bom ? text.substring(1) : text;
                const document: Xml.Document = {
                    ...(isHtml(sourcePath) ?
                        new HtmlParserReader(source, sourcePath.endsWith(".scala.html")) :
                        new XmlParserReader(source)).parse(),
                    sourcePath,
                    charsetName: "UTF-8",
                    charsetBomMarked: bom
                };
                yield await this.requirePrintEqualsInput(document, input, text);
            } catch (e: any) {
                if ((e instanceof ContentOutsideRootError || e instanceof TemplatedStartTagError) && isHtml(sourcePath)) {
                    // An HTML page with markup that closes no open element, or with template syntax that breaks a
                    // start tag, stays editable as text, marked so that it is still reported as not parsed as markup
                    const plainText: PlainText = {
                        kind: PlainText.Kind.PlainText,
                        id: randomId(),
                        markers: markers({
                            kind: MarkersKind.ParseExceptionResult,
                            id: randomId(),
                            parserType: this.constructor.name,
                            exceptionType: e.name,
                            message: e.stack ?? e.message
                        } satisfies ParseExceptionResult as ParseExceptionResult),
                        sourcePath,
                        text: parserInputRead(input),
                        snippets: []
                    };
                    yield plainText;
                    continue;
                }
                yield this.error(input, e instanceof Error ? e : new Error(String(e)));
            }
        }
    }
}

function isHtml(sourcePath: string): boolean {
    const dot = sourcePath.lastIndexOf(".");
    return 0 < dot && HTML_FILE_EXTENSIONS.has(sourcePath.substring(dot + 1).toLowerCase());
}

const NAME_START_CHAR = ":A-Z_a-z\\u00C0-\\u00D6\\u00D8-\\u00F6\\u00F8-\\u02FF\\u0370-\\u037D\\u037F-\\u1FFF" +
    "\\u200C-\\u200D\\u2070-\\u218F\\u3001-\\uD7FF\\uF900-\\uFDCF\\uFDF0-\\uFFFD\\u{10000}-\\u{EFFFF}";
const NAME_CHAR = NAME_START_CHAR + "\\-.0-9\\u00B7\\u0300-\\u036F\\u203F-\\u2040";
const NAME = `[${NAME_START_CHAR}][${NAME_CHAR}]*`;

/**
 * The whitespace the lexer skips between the parts of a tag, `S` in the grammar.
 */
const TAG_WHITESPACE = /[ \t\r\n]*/y;
/**
 * The whitespace the lexer skips between markup, `WS` in the grammar.
 */
const MARKUP_WHITESPACE = /^[ \t\n\r\f]+$/;
const NAME_PATTERN = new RegExp(NAME, "uy");
const NAME_START_PATTERN = new RegExp(`[${NAME_START_CHAR}]`, "uy");
const NAME_CHAR_PATTERN = new RegExp(`[${NAME_CHAR}]`, "uy");
const REFERENCE_PATTERN = new RegExp(`&(?:#[0-9]+|#x[0-9a-fA-F]+|${NAME});`, "uy");
const PARAMETER_ENTITY_REFERENCE_PATTERN = new RegExp(`%${NAME};`, "uy");
const TEXT_END = /[<&]/g;

/**
 * What makes a `<` in an HTML page's content the start of markup rather than text.
 */
const HTML_MARKUP_START = /<(?:[a-zA-Z%]|\/[a-zA-Z]|\?[\p{L}_:]|!--|!\[CDATA\[|![dD][oO][cC][tT][yY][pP][eE])/uy;
/**
 * What makes an `&` in an HTML page's content the start of a reference rather than text. Looser than
 * {@link REFERENCE_PATTERN}, as it is in the Java lexer: an `&` that only this pattern matches is text on its own.
 */
const HTML_REFERENCE_START = /&(?:#[0-9]+|#x[0-9a-fA-F]+|[_:a-zA-Z\u00C0-\uFFFD][-_.:a-zA-Z0-9\u00B7\u00C0-\uFFFD]*);/uy;
const HTML_REFERENCE_MAX_LENGTH = 82;
const HTML_ATTRIBUTE_NAME_START = /[^<>/=%?"']/;
const HTML_ATTRIBUTE_NAME_END = /[ \t\n\r\f>/="']/;
const HTML_UNQUOTED_VALUE_START = /[^ \t\n\r\f<>="']/;
const HTML_UNQUOTED_VALUE_END = /[ \t\n\r\f>]/;
/**
 * How a start or end tag with a namespace prefix begins, which is how JSP tells custom tags from text.
 */
const CUSTOM_TAG_START = /<\/?[a-zA-Z][-_.a-zA-Z0-9]*:[-_.:a-zA-Z0-9]*(?=[ \t\n\r\f>/])/y;
const NO_TOKEN = `[^>/=%?"'${NAME_START_CHAR}]*`;
/**
 * What may follow the name in an end tag: the Java parser recovers from characters that begin no token, and from a
 * single name or delimiter, so that `</div foo>` keeps ` foo` as whitespace.
 */
const HTML_END_TAG_REST = new RegExp(`${NO_TOKEN}(?:(?:${NAME}|[/=](?!>))${NO_TOKEN})?`, "uy");
/**
 * Top-level markup that, without its end, closes no open element.
 */
const HTML_DELIMITED = [["<!--", "-->"], ["<![CDATA[", "]]>"], ["<%--", "--%>"], ["<%", "%>"]];
/**
 * A JSP element, custom tag or EL expression, which {@link HtmlParserReader} reads as a unit in a start tag.
 */
const JSP_IN_TAG = "(?:<%(?:[^%]|%(?!>))*%>|" +
    `</?[a-zA-Z][-_.a-zA-Z0-9]*:(?:[^"'>]|"[^"]*"|'[^']*')*>|` +
    `[$#]\\{(?:[^"'}\\\\]|\\\\[^]|"(?:[^"\\\\]|\\\\[^])*"|'(?:[^'\\\\]|\\\\[^])*')*\\})`;
/**
 * A start tag before its `>`, skipping any `>` in a quoted value or in {@link JSP_IN_TAG}. A value that would end in
 * `=` is not skipped, because its closing quote is missing and the quote found is the opening one of a later
 * attribute. The alternatives in a value exclude each other, since a failed match would otherwise backtrack through
 * every way to split it.
 */
const HTML_START_TAG = new RegExp(`<(?:[^<>=$#]+|${JSP_IN_TAG}|=\\s*(?:` +
    `"(?:[^"<$#]|${JSP_IN_TAG}|(?!${JSP_IN_TAG})[<$#])*(?<!=)"|` +
    `'(?:[^'<$#]|${JSP_IN_TAG}|(?!${JSP_IN_TAG})[<$#])*(?<!=)')|[<=$#])*`, "y");
/**
 * How Jinja, Go, Liquid, Twig, PHP, FreeMarker and Velocity begin a directive or an expression. JSP elements and
 * `${...}` are absent because {@link HtmlParserReader} reads them in a start tag.
 */
const TEMPLATE_SYNTAX = /\{\{|\{%|<\?|<#|#if\s*\(/;
/**
 * A Twirl expression. `@@` is an escaped `@`, and in any other page `@click` is a Vue attribute.
 */
const TWIRL_SYNTAX = /(?<!@)@[\p{L}_({]/u;

/**
 * `java.lang.Character.isWhitespace(char)`, by which the Java parser splits the whitespace off character data.
 */
function isJavaWhitespace(c: number): boolean {
    return (c >= 0x09 && c <= 0x0D) || (c >= 0x1C && c <= 0x20) || c === 0x1680 ||
        (c >= 0x2000 && c <= 0x2006) || (c >= 0x2008 && c <= 0x200A) ||
        c === 0x2028 || c === 0x2029 || c === 0x205F || c === 0x3000;
}

class XmlParserReader {
    protected readonly contentAfterRoot: string = "Content after the root element";
    protected cursor = 0;

    constructor(protected readonly source: string) {
    }

    parse(): Omit<Xml.Document, "sourcePath"> {
        const prefix = this.markupWhitespace();
        const prolog = this.parseProlog();
        const beforeRoot = this.cursor;
        const rootPrefix = this.markupWhitespace();
        let root: Xml.Tag | undefined;
        if (this.startsWithTag()) {
            root = this.parseTag(rootPrefix);
        } else if (this.cursor === this.source.length) {
            this.cursor = beforeRoot;
        } else {
            throw new ContentOutsideRootError(this.error("Expected the root element").message);
        }
        this.requireNothingAfterRoot();
        return {
            kind: Xml.Kind.Document,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            prolog,
            roots: root ? [root] : [],
            eof: this.source.substring(this.cursor)
        };
    }

    protected parseProlog(): Xml.Prolog {
        const xmlDecl = this.startsWithXmlDecl() ? this.parseXmlDecl() : undefined;
        return {
            kind: Xml.Kind.Prolog,
            id: randomId(),
            prefix: "",
            markers: emptyMarkers,
            xmlDecl,
            misc: this.parseMisc(),
            jspDirectives: []
        };
    }

    protected parseMisc(): Xml.Misc[] {
        const misc: Xml.Misc[] = [];
        while (true) {
            const start = this.cursor;
            const prefix = this.markupWhitespace();
            if (this.startsWith("<!--")) {
                misc.push(this.parseComment(prefix));
            } else if (this.startsWithDocTypeDecl()) {
                misc.push(this.parseDocTypeDecl(prefix));
            } else if (this.startsWith("<?") && !this.startsWithXmlDecl()) {
                misc.push(this.parseProcessingInstruction(prefix));
            } else if (this.startsWith("<%--")) {
                misc.push(this.parseJspComment(prefix));
            } else if (this.startsWith("<%!")) {
                misc.push(this.parseDelimited(prefix, Xml.Kind.JspDeclaration, "<%!", "%>"));
            } else {
                this.cursor = start;
                return misc;
            }
        }
    }

    private parseXmlDecl(): Xml.XmlDecl {
        this.cursor += "<?".length;
        const name = this.name();
        const {attributes, before} = this.parseAttributes();
        this.expect("?>");
        return {
            kind: Xml.Kind.XmlDecl,
            id: randomId(),
            prefix: "",
            markers: emptyMarkers,
            name,
            attributes,
            beforeTagDelimiterPrefix: before
        };
    }

    protected parseProcessingInstruction(prefix: string): Xml.ProcessingInstruction {
        this.cursor += "<?".length;
        const name = this.name();
        const end = this.indexOf("?>", this.cursor, "<?" + name);
        const data = this.source.substring(this.cursor, end);
        this.cursor = end + "?>".length;
        // As the lexer has it, a lone whitespace character is skipped, while any longer run is data.
        const isData = data.length > 1 || (data.length === 1 && !/[ \t\r\n]/.test(data));
        return {
            kind: Xml.Kind.ProcessingInstruction,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            name,
            processingInstructions: isData ? this.charData(data, "") : undefined,
            beforeTagDelimiterPrefix: isData ? "" : data
        };
    }

    protected parseTag(prefix: string): Xml.Tag {
        const start = this.cursor;
        this.cursor += "<".length;
        const name = this.name();
        const {attributes, before} = this.parseAttributes();

        if (this.startsWith("/>")) {
            this.cursor += "/>".length;
            return this.tag(prefix, emptyMarkers, name, attributes, undefined, undefined, before);
        }
        this.expect(">");

        const content: Xml.Content[] = [];
        while (true) {
            const textStart = this.cursor;
            TEXT_END.lastIndex = textStart;
            const textEnd = TEXT_END.exec(this.source)?.index ?? this.source.length;
            this.cursor = textEnd;
            let itemPrefix = "";
            if (textEnd > textStart) {
                const text = this.source.substring(textStart, textEnd);
                if (MARKUP_WHITESPACE.test(text)) {
                    itemPrefix = text;
                } else {
                    content.push(this.charData(text, ""));
                }
            }
            if (this.cursor >= this.source.length) {
                throw this.error(`Unclosed element <${name}>`, start);
            }
            if (this.startsWith("</")) {
                const closing = this.parseClosing(itemPrefix, name);
                return this.tag(prefix, emptyMarkers, name, attributes, content, closing, before);
            }
            content.push(this.parseContent(itemPrefix));
        }
    }

    protected parseClosing(prefix: string, openName: string): Xml.TagClosing {
        const start = this.cursor;
        this.cursor += "</".length;
        const name = this.name();
        const before = this.tagWhitespace();
        this.expect(">");
        if (name !== openName) {
            throw this.error(`Mismatched closing tag </${name}> for <${openName}>`, start);
        }
        return {
            kind: Xml.Kind.TagClosing,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            name,
            beforeTagDelimiterPrefix: before
        };
    }

    protected tag(prefix: string, tagMarkers: Markers, name: string, attributes: Xml.Attribute[],
                  content: Xml.Content[] | undefined, closing: Xml.TagClosing | undefined, before: string): Xml.Tag {
        return {
            kind: Xml.Kind.Tag,
            id: randomId(),
            prefix,
            markers: tagMarkers,
            name,
            attributes,
            content,
            closing,
            beforeTagDelimiterPrefix: before
        };
    }

    protected parseContent(prefix: string): Xml.Content {
        if (this.startsWith("<!--")) {
            return this.parseComment(prefix);
        } else if (this.startsWith("<![CDATA[")) {
            const end = this.indexOf("]]>", this.cursor + "<![CDATA[".length, "<![CDATA[");
            const text = this.source.substring(this.cursor + "<![CDATA[".length, end);
            this.cursor = end + "]]>".length;
            return {
                kind: Xml.Kind.CharData,
                id: randomId(),
                prefix,
                markers: emptyMarkers,
                cdata: true,
                text,
                afterText: ""
            };
        } else if (this.startsWithJsp()) {
            return this.parseJsp(prefix);
        } else if (this.startsWith("<?") && !this.startsWithXmlDecl()) {
            return this.parseProcessingInstruction(prefix);
        } else if (this.startsWithTag()) {
            return this.parseTag(prefix);
        } else if (this.startsWith("&")) {
            REFERENCE_PATTERN.lastIndex = this.cursor;
            const reference = REFERENCE_PATTERN.exec(this.source);
            if (!reference) {
                throw this.error("Expected an entity or character reference");
            }
            this.cursor += reference[0].length;
            return this.charData(reference[0], prefix);
        }
        throw this.error("Unexpected markup");
    }

    private parseComment(prefix: string): Xml.Comment {
        const end = this.indexOf("-->", this.cursor + "<!--".length, "<!--");
        const text = this.source.substring(this.cursor + "<!--".length, end);
        this.cursor = end + "-->".length;
        return {
            kind: Xml.Kind.Comment,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            text
        };
    }

    private parseJspComment(prefix: string): Xml.JspComment {
        return this.parseDelimited(prefix, Xml.Kind.JspComment, "<%--", "--%>");
    }

    private parseDelimited<K extends typeof Xml.Kind.JspComment | typeof Xml.Kind.JspDeclaration |
        typeof Xml.Kind.JspExpression | typeof Xml.Kind.JspScriptlet>(prefix: string, kind: K, open: string, close: string):
        { kind: K, id: string, prefix: string, markers: Markers, content: string } {
        // The lexer's non-greedy match needs at least one character between a scriptlet's `<%` and `%>`.
        const contentStart = this.cursor + open.length;
        const end = this.indexOf(close, kind === Xml.Kind.JspScriptlet ? contentStart + 1 : contentStart, open);
        const content = this.source.substring(contentStart, end);
        this.cursor = end + close.length;
        return {
            kind,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            content
        };
    }

    private parseJspDirective(prefix: string): Xml.JspDirective {
        this.cursor += "<%@".length;
        const beforeTypePrefix = this.tagWhitespace();
        const type = this.name();
        const {attributes, before} = this.parseAttributes();
        this.expect("%>");
        return {
            kind: Xml.Kind.JspDirective,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            beforeTypePrefix,
            type,
            attributes,
            beforeDirectiveEndPrefix: before
        };
    }

    private parseAttributes(): { attributes: Xml.Attribute[], before: string } {
        const attributes: Xml.Attribute[] = [];
        while (true) {
            const prefix = this.tagWhitespace();
            if (!this.startsWithName()) {
                return {attributes, before: prefix};
            }
            attributes.push(this.parseAttribute(prefix));
        }
    }

    protected parseAttribute(prefix: string): Xml.Attribute {
        const key = this.ident("", this.name());
        const beforeEquals = this.tagWhitespace();
        this.expect("=");
        return this.attribute(prefix, key, beforeEquals, this.parseAttributeValue(key.name));
    }

    protected parseAttributeValue(name: string): Xml.AttributeValue {
        const prefix = this.tagWhitespace();
        const valueStart = this.cursor;
        const quote = this.source[this.cursor];
        if (quote !== '"' && quote !== "'") {
            throw this.error(`Expected a quoted value for attribute ${name}`);
        }
        const end = this.source.indexOf(quote, this.cursor + 1);
        const value = end < 0 ? "" : this.source.substring(this.cursor + 1, end);
        if (end < 0 || value.includes("<")) {
            throw this.error(`Malformed value of attribute ${name}`, valueStart);
        }
        this.cursor = end + 1;
        return this.attributeValue(prefix, quote === '"' ? "Double" : "Single", value);
    }

    protected attribute(prefix: string, key: Xml.Ident, beforeEquals: string, value: Xml.AttributeValue,
                        attributeMarkers: Markers = emptyMarkers): Xml.Attribute {
        return {
            kind: Xml.Kind.Attribute,
            id: randomId(),
            prefix,
            markers: attributeMarkers,
            key,
            beforeEquals,
            value
        };
    }

    protected attributeValue(prefix: string, quote: Xml.AttributeValue["quote"], value: string): Xml.AttributeValue {
        return {
            kind: Xml.Kind.AttributeValue,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            quote,
            value
        };
    }

    protected parseDocTypeDecl(prefix: string): Xml.DocTypeDecl {
        this.cursor += "<!".length;
        const documentDeclaration = this.source.substring(this.cursor, this.cursor + "DOCTYPE".length);
        this.cursor += documentDeclaration.length;

        const namePrefix = this.tagWhitespace();
        const name = this.ident(namePrefix, this.name());

        let externalId: Xml.Ident | undefined;
        let start = this.cursor;
        const externalIdPrefix = this.tagWhitespace();
        if (this.startsWithName()) {
            externalId = this.ident(externalIdPrefix, this.name());
        } else {
            this.cursor = start;
        }

        const internalSubset: Xml.Ident[] = [];
        while (true) {
            start = this.cursor;
            const stringPrefix = this.tagWhitespace();
            const quote = this.source[this.cursor];
            if (quote !== '"' && quote !== "'") {
                this.cursor = start;
                break;
            }
            const end = this.source.indexOf(quote, this.cursor + 1);
            if (end < 0 || this.source.substring(this.cursor, end).includes("<")) {
                throw this.error("Malformed string in the document type declaration");
            }
            internalSubset.push(this.ident(stringPrefix, this.source.substring(this.cursor, end + 1)));
            this.cursor = end + 1;
        }

        let externalSubsets: Xml.DocTypeDeclExternalSubsets | undefined;
        start = this.cursor;
        const subsetPrefix = this.tagWhitespace();
        if (this.startsWith("[")) {
            externalSubsets = this.parseExternalSubsets(subsetPrefix);
        } else {
            this.cursor = start;
        }

        const before = this.tagWhitespace();
        this.expect(">");
        return {
            kind: Xml.Kind.DocTypeDecl,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            name,
            documentDeclaration,
            externalId,
            internalSubset,
            externalSubsets,
            beforeTagDelimiterPrefix: before
        };
    }

    private parseExternalSubsets(prefix: string): Xml.DocTypeDeclExternalSubsets {
        this.cursor += "[".length;
        const elements: Xml.Element[] = [];
        while (true) {
            const elementPrefix = this.tagWhitespace();
            if (this.startsWith("]")) {
                if (elements.length > 0) {
                    elements[elements.length - 1] = {
                        ...elements[elements.length - 1],
                        beforeTagDelimiterPrefix: elementPrefix
                    };
                } else if (elementPrefix !== "") {
                    throw this.error("An empty internal subset has no element to hold its whitespace");
                }
                this.cursor += "]".length;
                break;
            }
            const start = this.cursor;
            this.skipMarkupDecl();
            elements.push({
                kind: Xml.Kind.Element,
                id: randomId(),
                prefix: "",
                markers: emptyMarkers,
                subset: [this.ident(elementPrefix, this.source.substring(start, this.cursor))],
                beforeTagDelimiterPrefix: ""
            });
        }
        return {
            kind: Xml.Kind.DocTypeDeclExternalSubsets,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            elements
        };
    }

    /**
     * Moves past a markup declaration, comment, processing instruction or parameter entity reference
     * of a document type declaration's internal subset, which the tree keeps as text.
     */
    private skipMarkupDecl(): void {
        if (this.startsWith("<!--")) {
            this.cursor = this.indexOf("-->", this.cursor + "<!--".length, "<!--") + "-->".length;
        } else if (this.startsWith("<?")) {
            this.cursor = this.indexOf("?>", this.cursor + "<?".length, "<?") + "?>".length;
        } else if (this.startsWith("<!")) {
            const start = this.cursor;
            this.cursor += "<!".length;
            while (true) {
                const c = this.source[this.cursor];
                if (c === undefined) {
                    throw this.error("Unterminated markup declaration", start);
                } else if (c === ">") {
                    this.cursor++;
                    return;
                } else if (c === '"' || c === "'" || c === "[") {
                    const end = this.source.indexOf(c === "[" ? "]" : c, this.cursor + 1);
                    if (end < 0) {
                        throw this.error("Unterminated markup declaration", start);
                    }
                    this.cursor = end + 1;
                } else {
                    this.cursor++;
                }
            }
        } else {
            PARAMETER_ENTITY_REFERENCE_PATTERN.lastIndex = this.cursor;
            const reference = PARAMETER_ENTITY_REFERENCE_PATTERN.exec(this.source);
            if (!reference) {
                throw this.error("Expected a markup declaration in the internal subset");
            }
            this.cursor += reference[0].length;
        }
    }

    protected charData(text: string, prefix: string): Xml.CharData {
        let start = 0;
        while (start < text.length && isJavaWhitespace(text.charCodeAt(start))) {
            start++;
        }
        let end = text.length;
        while (end > start && isJavaWhitespace(text.charCodeAt(end - 1))) {
            end--;
        }
        return {
            kind: Xml.Kind.CharData,
            id: randomId(),
            prefix: prefix + text.substring(0, start),
            markers: emptyMarkers,
            cdata: false,
            text: text.substring(start, end),
            afterText: text.substring(end)
        };
    }

    protected ident(prefix: string, name: string): Xml.Ident {
        return {
            kind: Xml.Kind.Ident,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            name
        };
    }

    protected name(): string {
        NAME_PATTERN.lastIndex = this.cursor;
        const match = NAME_PATTERN.exec(this.source);
        if (!match) {
            throw this.error("Expected a name");
        }
        this.cursor += match[0].length;
        return match[0];
    }

    private startsWithName(): boolean {
        NAME_START_PATTERN.lastIndex = this.cursor;
        return NAME_START_PATTERN.test(this.source);
    }

    private startsWithTag(): boolean {
        if (this.source[this.cursor] !== "<") {
            return false;
        }
        NAME_START_PATTERN.lastIndex = this.cursor + 1;
        return NAME_START_PATTERN.test(this.source);
    }

    protected startsWithXmlDecl(): boolean {
        if (!this.startsWith("<?xml")) {
            return false;
        }
        NAME_CHAR_PATTERN.lastIndex = this.cursor + "<?xml".length;
        return !NAME_CHAR_PATTERN.test(this.source);
    }

    protected startsWithDocTypeDecl(): boolean {
        return this.startsWith("<!") &&
            this.source.substring(this.cursor + 2, this.cursor + 2 + "DOCTYPE".length).toUpperCase() === "DOCTYPE";
    }

    protected tagWhitespace(): string {
        TAG_WHITESPACE.lastIndex = this.cursor;
        const whitespace = TAG_WHITESPACE.exec(this.source)![0];
        this.cursor += whitespace.length;
        return whitespace;
    }

    protected markupWhitespace(): string {
        const start = this.cursor;
        while (this.cursor < this.source.length && " \t\n\r\f".includes(this.source[this.cursor])) {
            this.cursor++;
        }
        return this.source.substring(start, this.cursor);
    }

    protected startsWith(s: string): boolean {
        return this.source.startsWith(s, this.cursor);
    }

    protected expect(s: string): void {
        if (!this.startsWith(s)) {
            throw this.error(`Expected '${s}'`);
        }
        this.cursor += s.length;
    }

    private indexOf(s: string, from: number, opened: string): number {
        const index = this.source.indexOf(s, from);
        if (index < 0) {
            throw this.error(`Expected '${s}' to close '${opened}'`);
        }
        return index;
    }

    private startsWithJsp(): boolean {
        return this.startsWith("<%") && this.cursor + 2 < this.source.length;
    }

    /**
     * A JSP element, which may appear in the prolog as well as in content, mirroring the `jsp` grammar rule.
     */
    private parseJsp(prefix: string): Xml.JspDirective | Xml.JspScriptlet | Xml.JspExpression |
        Xml.JspDeclaration | Xml.JspComment {
        if (this.startsWith("<%--")) {
            return this.parseJspComment(prefix);
        } else if (this.startsWith("<%!")) {
            return this.parseDelimited(prefix, Xml.Kind.JspDeclaration, "<%!", "%>");
        } else if (this.startsWith("<%=")) {
            return this.parseDelimited(prefix, Xml.Kind.JspExpression, "<%=", "%>");
        } else if (this.startsWith("<%@")) {
            return this.parseJspDirective(prefix);
        }
        return this.parseDelimited(prefix, Xml.Kind.JspScriptlet, "<%", "%>");
    }

    /**
     * What follows the last root is kept as `eof`, which a recipe never sees, so only what may follow a
     * document's root is accepted there: whitespace, comments, processing instructions and JSP blocks.
     */
    protected requireNothingAfterRoot(): void {
        let i = this.cursor;
        while (i < this.source.length) {
            let end = -1;
            if (isJavaWhitespace(this.source.charCodeAt(i)) || this.source.charCodeAt(i) === 0x1A) {
                end = i + 1;
            } else {
                for (const [open, close] of [["<!--", "-->"], ["<%--", "--%>"], ["<%", "%>"], ["<?", "?>"]]) {
                    if (this.source.startsWith(open, i)) {
                        const closeAt = this.source.indexOf(close, i + open.length);
                        end = closeAt < 0 ? -1 : closeAt + close.length;
                        break;
                    }
                }
            }
            if (end < 0) {
                throw new ContentOutsideRootError(this.error(this.contentAfterRoot, i).message);
            }
            i = end;
        }
    }

    protected error(message: string, at: number = this.cursor): Error {
        const before = this.source.substring(0, at);
        const line = before.split("\n").length;
        const column = at - before.lastIndexOf("\n");
        return new Error(`${message} at line ${line}, column ${column}`);
    }
}

/**
 * Reads the parts of HTML that XML does not allow, mirroring `org.openrewrite.xml.internal.HtmlXmlLexer` and the
 * `HTML` and `RAW_TEXT` modes of the XML grammar.
 */
class HtmlParserReader extends XmlParserReader {
    protected override readonly contentAfterRoot = "Markup that closes no open element";

    private readonly openElements: string[] = [];
    /**
     * Where the whitespace ends that an element whose end tag was left off leaves to what follows it.
     */
    private leftoverWhitespaceEnd = 0;

    constructor(source: string, private readonly twirl: boolean) {
        super(source);
    }

    override parse(): Omit<Xml.Document, "sourcePath"> {
        const prefix = this.whitespaceBeforeMarkup();
        const prolog = this.parseProlog();
        const roots = this.parseRoots();
        this.requireNothingAfterRoot();
        return {
            kind: Xml.Kind.Document,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            prolog,
            roots,
            eof: this.source.substring(this.cursor)
        };
    }

    protected override parseMisc(): Xml.Misc[] {
        return [];
    }

    /**
     * Everything after the XML declaration is a root, up to the whitespace that ends the page or to markup that
     * does not end.
     */
    private parseRoots(): Xml.Content[] {
        const roots: Xml.Content[] = [];
        while (true) {
            const start = this.cursor;
            const prefix = this.whitespaceBeforeMarkup();
            if (this.startsWithText()) {
                roots.push(this.parseText(prefix));
            } else if (this.cursor === this.source.length || this.startsWithUnterminated()) {
                this.cursor = start;
                return roots;
            } else if (this.startsWith("</")) {
                roots.push(this.parseEndTagText(prefix));
            } else {
                roots.push(this.startsWithDocTypeDecl() ? this.parseDocTypeDecl(prefix) : this.parseContent(prefix));
            }
        }
    }

    protected override parseTag(prefix: string): Xml.Tag {
        const {name, attributes, before, selfClosing} = this.parseStartTag();
        if (selfClosing) {
            return this.tag(prefix, emptyMarkers, name, attributes, undefined, undefined, before);
        }

        const lowerName = name.toLowerCase();
        if (!HTML_VOID_ELEMENTS.has(lowerName)) {
            this.openElements.push(lowerName);
        } else if (!this.isEndTagNext(lowerName)) {
            return this.tag(prefix, markers({kind: Xml.MarkersKind.HtmlVoidElement, id: randomId()}),
                name, attributes, undefined, undefined, before);
        } else {
            const closing = this.parseClosing(this.whitespaceBeforeMarkup());
            return this.tag(prefix, emptyMarkers, name, attributes, [], closing, before);
        }

        const content = this.parseRawText(lowerName);
        while (true) {
            const contentEnd = this.cursor;
            const itemPrefix = this.whitespaceBeforeMarkup();
            if (this.startsWithText()) {
                content.push(this.parseText(itemPrefix));
            } else if (this.isEndTagLeftOff()) {
                this.openElements.pop();
                this.leftoverWhitespaceEnd = this.cursor;
                this.cursor = contentEnd - this.removeTrailingWhitespace(content);
                return this.tag(prefix, markers({kind: Xml.MarkersKind.HtmlImpliedClose, id: randomId()}),
                    name, attributes, content, undefined, before);
            } else if (this.startsWith("</")) {
                if (!this.isEndTagOfOpenElement()) {
                    content.push(this.parseEndTagText(itemPrefix));
                    continue;
                }
                this.openElements.pop();
                const closing = this.parseClosing(itemPrefix);
                return this.tag(prefix, emptyMarkers, name, attributes, content, closing, before);
            } else {
                content.push(this.parseContent(itemPrefix));
            }
        }
    }

    private parseStartTag(): { name: string, attributes: Xml.Attribute[], before: string, selfClosing: boolean } {
        const start = this.cursor;
        try {
            this.cursor += "<".length;
            const name = this.name();
            const {attributes, before} = this.parseStartTagAttributes(isCustomTag(name));
            const selfClosing = this.startsWith("/>");
            this.expect(selfClosing ? "/>" : ">");
            return {name, attributes, before, selfClosing};
        } catch (e: any) {
            throw this.isTemplated(start) ? new TemplatedStartTagError(e.message) : e;
        }
    }

    private isTemplated(start: number): boolean {
        HTML_START_TAG.lastIndex = start;
        const tag = HTML_START_TAG.exec(this.source)?.[0] ?? "";
        return this.source[start + tag.length] === ">" &&
            (TEMPLATE_SYNTAX.test(tag) || this.twirl && TWIRL_SYNTAX.test(tag));
    }

    protected override parseClosing(prefix: string): Xml.TagClosing {
        this.cursor += "</".length;
        const name = this.name();
        const beforeTagDelimiterPrefix = this.match(HTML_END_TAG_REST) ?? "";
        this.expect(">");
        return {
            kind: Xml.Kind.TagClosing,
            id: randomId(),
            prefix,
            markers: emptyMarkers,
            name,
            beforeTagDelimiterPrefix
        };
    }

    /**
     * An end tag that ends no open element, such as those of a page footer whose header is another file, and the text
     * after it.
     */
    private parseEndTagText(prefix: string): Xml.CharData {
        const start = this.cursor;
        this.cursor += "</".length;
        this.name();
        this.tagWhitespace();
        if (this.startsWith("/")) {
            this.cursor++;
        }
        this.expect(">");
        this.cursor = this.textEnd();
        return this.charData(this.source.substring(start, this.cursor), prefix);
    }

    protected override parseContent(prefix: string): Xml.Content {
        if (this.startsWithXmlDecl()) {
            // Only what the page starts with is its XML declaration, which a JSP may instead write to the response
            return this.parseProcessingInstruction(prefix);
        }
        return this.startsWith("&") ? this.parseReference(prefix) : super.parseContent(prefix);
    }

    private parseReference(prefix: string): Xml.CharData {
        return this.charData(this.match(REFERENCE_PATTERN) ?? this.source[this.cursor++], prefix);
    }

    /**
     * Whether what comes next implies the end tag of the innermost open element. The end tag of an element further
     * out does, and so does the end of the file. A start tag may too, but only when every element inside the one it
     * ends may have its end tag left off: an `<li>` ends an `<li>` holding an open `<p>`, but not one holding a `<ul>`.
     */
    private isEndTagLeftOff(): boolean {
        if (this.cursor === this.source.length) {
            return true;
        } else if (this.startsWith("</")) {
            return this.isEndTagOfOpenElement() &&
                this.nextTagName("</") !== this.openElements[this.openElements.length - 1];
        }
        const name = this.nextTagName("<");
        if (!name) {
            return false;
        }
        for (let i = this.openElements.length - 1; i >= 0; i--) {
            const impliedBy = HTML_OPTIONAL_END_TAGS.get(this.openElements[i]);
            if (!impliedBy) {
                return false;
            } else if (impliedBy.has(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the end tag that comes next ends an open element. HTML in a JSP custom tag is text to the JSP container,
     * which pairs up the custom tags alone, so `</div>` does not end the `<c:if>` it is in, nor anything around that.
     * And as for a browser, an end tag in a table does not end an element the table is in, unless it is the page's.
     */
    private isEndTagOfOpenElement(): boolean {
        const name = this.nextTagName("</");
        if (!name) {
            return false;
        }
        for (let i = this.openElements.length - 1; i >= 0; i--) {
            const element = this.openElements[i];
            if (element === name) {
                return true;
            } else if (!isCustomTag(name) &&
                (isCustomTag(element) || element === "table" && name !== "body" && name !== "html")) {
                return false;
            }
        }
        return false;
    }

    private nextTagName(opener: "<" | "</"): string | undefined {
        NAME_PATTERN.lastIndex = this.cursor + opener.length;
        return this.startsWith(opener) ? NAME_PATTERN.exec(this.source)?.[0].toLowerCase() : undefined;
    }

    /**
     * Leaves the whitespace at the end of an element whose end tag was left off to be the prefix of whatever follows
     * the element, as it is when the end tag is there.
     */
    private removeTrailingWhitespace(content: Xml.Content[]): number {
        const last = content[content.length - 1];
        if (last?.kind !== Xml.Kind.CharData || last.cdata) {
            return 0;
        }
        content.pop();
        if (last.text === "") {
            return last.prefix.length + last.afterText.length;
        }
        content.push({...last, afterText: ""});
        return last.afterText.length;
    }

    /**
     * The content of an element such as `<script>`, which is text up to the element's own end tag, whatever it holds.
     */
    private parseRawText(lowerName: string): Xml.Content[] {
        const escapable = HTML_ESCAPABLE_RAW_TEXT_ELEMENTS.has(lowerName);
        if (!escapable && !HTML_RAW_TEXT_ELEMENTS.has(lowerName)) {
            return [];
        }
        const endTag = new RegExp(`</${lowerName}(?=[>/ \\t\\n\\r\\f]|$)`, "gi");
        endTag.lastIndex = this.cursor;
        const end = endTag.exec(this.source)?.index ?? this.source.length;

        const content: Xml.Content[] = [];
        let textStart = this.cursor;
        const endText = () => {
            if (textStart < this.cursor) {
                content.push(this.charData(this.source.substring(textStart, this.cursor), ""));
            }
        };
        while (escapable) {
            const ampersand = this.source.indexOf("&", this.cursor);
            if (ampersand < 0 || ampersand >= end) {
                break;
            }
            this.cursor = ampersand;
            if (this.isReferenceStart(ampersand)) {
                endText();
                content.push(this.parseReference(""));
                textStart = this.cursor;
            } else {
                this.cursor++;
            }
        }
        this.cursor = end;
        endText();
        return content;
    }

    private isEndTagNext(lowerName: string): boolean {
        const start = this.cursor;
        this.whitespaceBeforeMarkup();
        const isEndTag = this.startsWith("</");
        this.cursor += "</".length;
        const name = isEndTag ? this.match(NAME_PATTERN) : undefined;
        this.cursor = start;
        return name?.toLowerCase() === lowerName;
    }

    /**
     * Text up to the next `<` or `&`, starting with one when it begins no markup.
     */
    private parseText(prefix: string): Xml.CharData {
        const start = this.cursor;
        this.markupWhitespace();
        if (this.isStray(this.cursor)) {
            this.cursor++;
        }
        this.cursor = this.textEnd();
        return this.charData(this.source.substring(start, this.cursor), prefix);
    }

    private startsWithText(): boolean {
        const c = this.source[this.cursor];
        return c !== undefined && (c !== "<" && c !== "&" || this.isStray(this.cursor));
    }

    /**
     * Whitespace before text is part of that text, so only a run of it up to markup or the end of the file is taken.
     * The lexer skips a byte order mark between markup, such as concatenating files leaves, just the same.
     */
    private whitespaceBeforeMarkup(): string {
        const start = this.cursor;
        if (start < this.leftoverWhitespaceEnd) {
            this.cursor = this.leftoverWhitespaceEnd;
            return this.source.substring(start, this.cursor);
        }
        if (this.source[start] === "\uFEFF" && /^[<&]?$/.test(this.source.charAt(start + 1))) {
            this.cursor++;
            return "\uFEFF";
        }
        const whitespace = this.markupWhitespace();
        if (this.startsWithText()) {
            this.cursor = start;
            return "";
        }
        return whitespace;
    }

    private textEnd(): number {
        TEXT_END.lastIndex = this.cursor;
        return TEXT_END.exec(this.source)?.index ?? this.source.length;
    }

    /**
     * Whether there is a `<` or `&` here that begins no markup, which HTML reads as text.
     */
    private isStray(at: number): boolean {
        if (this.source[at] === "<") {
            HTML_MARKUP_START.lastIndex = at;
            return !HTML_MARKUP_START.test(this.source);
        }
        return this.source[at] === "&" && !this.isReferenceStart(at);
    }

    private isReferenceStart(at: number): boolean {
        HTML_REFERENCE_START.lastIndex = at;
        const reference = HTML_REFERENCE_START.exec(this.source);
        return reference !== null && reference[0].length <= HTML_REFERENCE_MAX_LENGTH;
    }

    private startsWithUnterminated(): boolean {
        const delimiters = HTML_DELIMITED.find(([open]) => this.startsWith(open));
        return delimiters !== undefined && this.source.indexOf(delimiters[1], this.cursor + delimiters[0].length) < 0;
    }

    private parseStartTagAttributes(inCustomTag: boolean): { attributes: Xml.Attribute[], before: string } {
        const attributes: Xml.Attribute[] = [];
        while (true) {
            const prefix = this.tagWhitespace();
            const name = this.parseStartTagAttributeName();
            if (name === undefined) {
                return {attributes, before: prefix};
            }
            attributes.push(this.parseAttributeNamed(name, prefix,
                () => this.parseStartTagAttributeValue(name, inCustomTag)));
        }
    }

    /**
     * Any name without whitespace or one of `"'>/=`, or a JSP element, EL expression or custom tag in its place, as
     * each tag in `<option <c:if test="${x}">selected</c:if>>` is.
     */
    private parseStartTagAttributeName(): string | undefined {
        const start = this.cursor;
        const unitEnd = this.unitEnd(start);
        if (unitEnd >= 0 && this.source[start] === "<" && !this.source.startsWith("<%=", start)) {
            this.cursor = unitEnd;
            return this.source.substring(start, unitEnd);
        } else if (unitEnd < 0 && !HTML_ATTRIBUTE_NAME_START.test(this.source.charAt(start))) {
            return undefined;
        }
        let at = start;
        do {
            at = Math.max(at + 1, this.unitEnd(at));
        } while (at < this.source.length && !HTML_ATTRIBUTE_NAME_END.test(this.source[at]) &&
            // An expression may be part of a name, as in `data-<%= x %>`, but `checked</c:if>` is two things
            (this.source[at] !== "<" || this.source.startsWith("<%=", at) || this.unitEnd(at) < 0));
        this.cursor = at;
        return this.source.substring(start, at);
    }

    protected override parseAttribute(prefix: string): Xml.Attribute {
        const name = this.name();
        return this.parseAttributeNamed(name, prefix, () => this.parseAttributeValue(name));
    }

    private parseAttributeNamed(name: string, prefix: string, parseValue: () => Xml.AttributeValue): Xml.Attribute {
        const key = this.ident("", name);
        const nameEnd = this.cursor;
        const beforeEquals = this.tagWhitespace();
        if (this.startsWith("=")) {
            this.cursor += "=".length;
            return this.attribute(prefix, key, beforeEquals, parseValue());
        }
        this.cursor = nameEnd;
        return this.attribute(prefix, key, "", this.attributeValue("", "Double", "true"),
            markers({kind: Xml.MarkersKind.ImplicitTrue, id: randomId()}));
    }

    private parseStartTagAttributeValue(name: string, inCustomTag: boolean): Xml.AttributeValue {
        const prefix = this.tagWhitespace();
        const start = this.cursor;
        const quote = this.source[start];
        if (quote === '"' || quote === "'") {
            const end = this.quotedEnd(start, inCustomTag);
            if (end < 0) {
                throw this.error(`Malformed value of attribute ${name}`);
            }
            this.cursor = end;
            return this.attributeValue(prefix, quote === '"' ? "Double" : "Single",
                this.source.substring(start + 1, end - 1));
        }
        if (this.unitEnd(start) < 0 && !HTML_UNQUOTED_VALUE_START.test(this.source.charAt(start))) {
            throw this.error(`Expected a value for attribute ${name}`);
        }
        let at = start;
        do {
            at = Math.max(at + 1, this.unitEnd(at));
        } while (at < this.source.length && !HTML_UNQUOTED_VALUE_END.test(this.source[at]));
        this.cursor = at;
        return this.attributeValue(prefix, "None", this.source.substring(start, at));
    }

    /**
     * Where the JSP element, EL expression or custom tag here ends, none of which end where they hold a quote,
     * whitespace or `>`, or -1 if there is none.
     */
    private unitEnd(start: number): number {
        const c = this.source[start];
        const next = this.source[start + 1];
        if (c === "<") {
            return next === "%" ? this.jspElementEnd(start) : this.customTagEnd(start);
        }
        return (c === "$" || c === "#") && next === "{" ? this.expressionEnd(start) : -1;
    }

    private jspElementEnd(start: number): number {
        const [open, close] = this.source.startsWith("<%--", start) ? ["<%--", "--%>"] : ["<%", "%>"];
        const end = this.source.indexOf(close, start + open.length);
        return end < 0 ? -1 : end + close.length;
    }

    private expressionEnd(start: number): number {
        let quote: string | undefined;
        for (let i = start + "${".length; i < this.source.length; i++) {
            const c = this.source[i];
            if (c === "\\") {
                i++;
            } else if (quote) {
                quote = c === quote ? undefined : quote;
            } else if (c === '"' || c === "'") {
                quote = c;
            } else if (c === "}") {
                return i + 1;
            }
        }
        return -1;
    }

    private customTagEnd(start: number): number {
        CUSTOM_TAG_START.lastIndex = start;
        const tagStart = CUSTOM_TAG_START.exec(this.source);
        for (let i = start + (tagStart?.[0].length ?? 0); tagStart && i >= 0 && i < this.source.length;) {
            const c = this.source[i];
            if (c === ">") {
                return i + 1;
            } else if (c === "\\") {
                i += 2;
            } else if (c === '"' || c === "'") {
                i = this.quotedEnd(i, true);
            } else if (c === "<") {
                i = this.unitEnd(i);
            } else {
                i = Math.max(i + 1, this.unitEnd(i));
            }
        }
        return -1;
    }

    /**
     * Where the quoted attribute value here ends, or -1 if it does not. JSP lets the value of a custom tag's attribute
     * escape a quote with a backslash, which means nothing in HTML.
     */
    private quotedEnd(start: number, escapes: boolean): number {
        const quote = this.source[start];
        for (let i = start + 1; i < this.source.length;) {
            if (this.source[i] === quote) {
                return i + 1;
            }
            i = escapes && this.source[i] === "\\" ? i + 2 : Math.max(i + 1, this.unitEnd(i));
        }
        // What looked like JSP may hold the closing quote, as in `title="<%"`
        return this.source.indexOf(quote, start + 1) + 1 || -1;
    }

    /**
     * What a sticky pattern matches here, which is moved past.
     */
    private match(pattern: RegExp): string | undefined {
        pattern.lastIndex = this.cursor;
        const match = pattern.exec(this.source)?.[0];
        this.cursor += match?.length ?? 0;
        return match;
    }
}

function isCustomTag(name: string): boolean {
    return name.indexOf(":") > 0;
}

Parsers.registerParser("xml", XmlParser);
