/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.xml.internal;

import org.antlr.v4.runtime.CharStream;
import org.antlr.v4.runtime.CommonToken;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.WritableToken;
import org.antlr.v4.runtime.misc.Interval;
import org.jspecify.annotations.Nullable;
import org.openrewrite.xml.internal.grammar.XMLLexer;
import org.openrewrite.xml.internal.grammar.XMLParserBase;

import java.util.*;
import java.util.regex.Pattern;

/// An [XMLLexer] that tolerates the parts of HTML that XML does not allow, so that the XML grammar and
/// [XmlParserVisitor] can parse HTML without a second grammar. The strict [XMLLexer] remains in use for
/// everything else. It differs from it in that it:
///
/// - reads the content of `<script>`, `<style>`, `<textarea>` and `<title>` in the grammar's `RAW_TEXT` mode, as
///   text up to the element's end tag, JSP tags and scriptlets included; this class answers that mode's
///   predicates: which `<` ends the text, and which `&` begins a character reference in `<textarea>` and `<title>`;
/// - reads a page's content in the grammar's `HTML` mode, which reads `<` and `&` that begin no markup as text;
///   this class answers which those are;
/// - reads `<` in a quoted attribute value, and unquoted attribute values;
/// - reads a JSP element, an EL expression or a JSP custom tag inside a start tag as a unit, whatever quotes and
///   whitespace it holds: as part of the attribute value it is in, as in `value="<%= get("id") %>"`, and otherwise
///   as an attribute without a value, as each tag in `<option <c:if test="${x}">selected</c:if>>` is;
/// - reads any name that does not contain whitespace or one of `"'>/=` as an attribute name, which covers
///   `*ngIf`, `[title]`, `(click)`, `@click` and `#ref`;
/// - supplies the end tags HTML lets an author leave off, as zero-width tokens that [XmlParserVisitor]
///   recognizes: an `<li>` ended by the next `<li>` or by the enclosing `</ul>`, a `<p>` ended by a block
///   element, and so on, including `</body></html>` at the end of the file;
/// - supplies them for any other element that is still open where an element around it ends, such as the `<div>` in
///   `<c:if test="${x}"><div></c:if>`, or at the end of a file such as a page header that a footer completes;
/// - reads an end tag that ends no open element, such as the `</div>` of that footer, as text.
///
/// Attributes without a value are admitted by the parser grammar itself.
public class HtmlXmlLexer extends XMLLexer {

    private static final Set<String> RAW_TEXT_ELEMENTS = new HashSet<>(Arrays.asList("script", "style"));

    /// Elements whose content is text like that of [#RAW_TEXT_ELEMENTS], except for character references.
    private static final Set<String> ESCAPABLE_RAW_TEXT_ELEMENTS = new HashSet<>(Arrays.asList("textarea", "title"));

    /// Elements whose end tag HTML lets an author leave off, when what follows makes it clear where they end.
    private static final Set<String> OPTIONAL_END_TAG = new HashSet<>(Arrays.asList(
            "html", "head", "body", "p", "li", "dt", "dd", "tr", "td", "th", "thead", "tbody", "tfoot",
            "option", "optgroup", "colgroup", "caption"));

    private static final Set<String> CLOSES_P = new HashSet<>(Arrays.asList(
            "address", "article", "aside", "blockquote", "details", "div", "dl", "fieldset", "figcaption",
            "figure", "footer", "form", "h1", "h2", "h3", "h4", "h5", "h6", "header", "hgroup", "hr", "main",
            "menu", "nav", "ol", "p", "pre", "section", "table", "ul"));

    /// The start tags that implicitly end an open element, by the open element's name.
    private static final Map<String, Set<String>> CLOSED_BY_START_TAG = new HashMap<>();

    static {
        CLOSED_BY_START_TAG.put("li", set("li"));
        CLOSED_BY_START_TAG.put("dt", set("dt", "dd"));
        CLOSED_BY_START_TAG.put("dd", set("dt", "dd"));
        CLOSED_BY_START_TAG.put("p", CLOSES_P);
        CLOSED_BY_START_TAG.put("tr", set("tr", "tbody", "thead", "tfoot"));
        CLOSED_BY_START_TAG.put("td", set("td", "th", "tr", "tbody", "thead", "tfoot"));
        CLOSED_BY_START_TAG.put("th", set("td", "th", "tr", "tbody", "thead", "tfoot"));
        CLOSED_BY_START_TAG.put("thead", set("tbody", "tfoot"));
        CLOSED_BY_START_TAG.put("tbody", set("tbody", "tfoot"));
        CLOSED_BY_START_TAG.put("tfoot", set("tbody"));
        CLOSED_BY_START_TAG.put("caption", set("caption", "colgroup", "col", "thead", "tbody", "tfoot", "tr", "td", "th"));
        CLOSED_BY_START_TAG.put("colgroup", set("caption", "colgroup", "thead", "tbody", "tfoot", "tr", "td", "th"));
        CLOSED_BY_START_TAG.put("option", set("option", "optgroup"));
        CLOSED_BY_START_TAG.put("optgroup", set("optgroup"));
        CLOSED_BY_START_TAG.put("head", set("body"));
    }


    private static final Pattern ENTITY_OR_CHAR_REF = Pattern.compile(
            "&(?:#[0-9]+|#x[0-9a-fA-F]+|[_:a-zA-Z\\u00C0-\\uFFFD][-_.:a-zA-Z0-9\\u00B7\\u00C0-\\uFFFD]*);");

    private static Set<String> set(String... names) {
        return new HashSet<>(Arrays.asList(names));
    }

    // State of the scanner, which produces tokens as the XML lexer or this class's own rules see fit.
    private int previousType = -1;
    private boolean afterOpen;
    private boolean inStartTag;
    private @Nullable String pendingStartName;
    private @Nullable String rawTextElement;
    private boolean escapableRawText;
    private int lastStop = -1;
    private int lastStopLine = 1;
    private int lastStopColumn;
    private int virtualLine = 1;
    private int virtualColumn;

    // State of the structure, which supplies the end tags that were left off.
    private final Deque<String> openElements = new ArrayDeque<>();
    private final Deque<Token> pending = new ArrayDeque<>();
    private @Nullable String startTagName;
    private boolean endOfFile;
    /// The void element whose start tag is the last token, which its own end tag may follow, as in `<br></br>`.
    private @Nullable String voidElement;

    public HtmlXmlLexer(CharStream input) {
        super(input);
        mode(HTML);
    }

    @Override
    public Token nextToken() {
        if (!pending.isEmpty()) {
            return pending.poll();
        }

        int end = lastStop + 1;
        virtualLine = lastStopLine;
        virtualColumn = lastStopColumn;
        Token token = scan();
        String precedingVoidElement = voidElement;
        voidElement = null;
        switch (token.getType()) {
            case OPEN: {
                Token next = scan();
                if (next.getType() == Name) {
                    closeForStartTag(next.getText(), end);
                    pending.add(token);
                    pending.add(next);
                } else if (next.getType() == SLASH) {
                    Token name = scan();
                    if (name.getType() == Name && !name.getText().equalsIgnoreCase(precedingVoidElement) &&
                        !closeForEndTag(name.getText(), end)) {
                        Token close = scan();
                        if (close.getType() == CLOSE || close.getType() == SLASH_CLOSE) {
                            pending.add(textFrom(token));
                            break;
                        }
                        pending.add(token);
                        pending.add(next);
                        pending.add(name);
                        pending.add(close);
                        break;
                    }
                    pending.add(token);
                    pending.add(next);
                    pending.add(name);
                } else {
                    pending.add(token);
                    pending.add(next);
                }
                break;
            }
            case CLOSE:
                if (XMLParserBase.isHtmlVoidElement(startTagName)) {
                    voidElement = startTagName;
                } else if (startTagName != null) {
                    openElements.push(startTagName);
                }
                startTagName = null;
                pending.add(token);
                break;
            case SLASH_CLOSE:
                startTagName = null;
                pending.add(token);
                break;
            case Token.EOF:
                if (!endOfFile) {
                    endOfFile = true;
                    while (!openElements.isEmpty()) {
                        virtualEndTag(openElements.pop(), end);
                    }
                }
                pending.add(token);
                break;
            default:
                pending.add(token);
        }
        return pending.poll();
    }

    private void closeForStartTag(String name, int end) {
        String lower = name.toLowerCase(Locale.ROOT);
        int closing;
        while ((closing = closedByStartTag(lower)) > 0) {
            for (int i = 0; i < closing; i++) {
                virtualEndTag(openElements.pop(), end);
            }
        }
        startTagName = name;
    }

    /// How many open elements a start tag ends: the nearest one it implicitly closes, and those above it, as long
    /// as every one of them may have its end tag left off. So `<li>` ends an `<li>` holding an open `<p>`, but not
    /// one holding a `<ul>`, whose `<li>` it belongs to.
    private int closedByStartTag(String lowerName) {
        int depth = 0;
        for (String element : openElements) {
            if (!isOptionalEndTag(element)) {
                return 0;
            }
            depth++;
            Set<String> closers = CLOSED_BY_START_TAG.get(element.toLowerCase(Locale.ROOT));
            if (closers != null && closers.contains(lowerName)) {
                return depth;
            }
        }
        return 0;
    }

    /// Ends the nearest open element an end tag names, and those inside it, whose own end tags are missing. That is
    /// what a browser does with most of them, and the only reading of a JSP whose start and end tags are in separate
    /// conditional blocks or files, as the page does not say how they pair up.
    ///
    /// @return Whether the end tag ends an open element.
    private boolean closeForEndTag(String name, int end) {
        int skipped = 0;
        for (String element : openElements) {
            if (element.equalsIgnoreCase(name)) {
                for (int i = 0; i < skipped; i++) {
                    virtualEndTag(openElements.pop(), end);
                }
                openElements.pop();
                return true;
            }
            if (isOutOfReach(element, name)) {
                return false;
            }
            skipped++;
        }
        return false;
    }

    /// Whether an end tag can not end anything around this open element. HTML in a JSP custom tag is text to the JSP
    /// container, which pairs up the custom tags alone, so `</div>` does not end the `<c:if>` it is in. And as for
    /// a browser, an end tag in a table does not end an element the table is in, unless it is the page's.
    private static boolean isOutOfReach(String openElement, String endTag) {
        if (isCustomTag(endTag)) {
            return false;
        }
        return isCustomTag(openElement) ||
               "table".equalsIgnoreCase(openElement) && !"body".equalsIgnoreCase(endTag) && !"html".equalsIgnoreCase(endTag);
    }

    private static boolean isCustomTag(String name) {
        return name.indexOf(':') > 0;
    }

    /// @return Whether HTML lets the end tag of an element of this name be left off.
    public static boolean isOptionalEndTag(String name) {
        return OPTIONAL_END_TAG.contains(name.toLowerCase(Locale.ROOT));
    }

    /// An end tag without any width, directly after the last thing in the source that belongs to the element.
    private void virtualEndTag(String name, int position) {
        pending.add(virtual(OPEN, "<", position));
        pending.add(virtual(SLASH, "/", position));
        pending.add(virtual(Name, name, position));
        pending.add(virtual(CLOSE, ">", position));
    }

    private Token virtual(int type, String text, int position) {
        CommonToken token = new CommonToken(_tokenFactorySourcePair, type, Token.DEFAULT_CHANNEL,
                position, position - 1);
        token.setText(text);
        token.setLine(virtualLine);
        token.setCharPositionInLine(virtualColumn);
        return token;
    }

    /// @return Whether the token is an end tag's that [HtmlXmlLexer] supplied rather than found in the source.
    public static boolean isVirtual(Token token) {
        return token.getStopIndex() < token.getStartIndex();
    }

    /// Text from the start of a token up to the next markup, as the grammar's own text is.
    private Token textFrom(Token first) {
        while (_input.LA(1) != Token.EOF && _input.LA(1) != '<' && _input.LA(1) != '&') {
            getInterpreter().consume(_input);
        }
        Token text = _factory.create(_tokenFactorySourcePair, TEXT, null, Token.DEFAULT_CHANNEL,
                first.getStartIndex(), _input.index() - 1, first.getLine(), first.getCharPositionInLine());
        track(text);
        return text;
    }

    private Token scan() {
        Token token = scanHtml();
        if (token == null) {
            token = super.nextToken();
        }
        if (token.getType() == SPECIAL_OPEN_XML && previousType != -1) {
            // Only what the page starts with is its XML declaration, which a JSP may instead write to the response
            ((WritableToken) token).setType(SPECIAL_OPEN);
            mode(INSIDE_PROCESS_INSTRUCTION);
        }
        track(token);
        return token;
    }

    private void track(Token token) {
        int type = token.getType();
        if (type == Token.EOF) {
            return;
        }
        lastStop = token.getStopIndex();
        lastStopLine = getLine();
        lastStopColumn = getCharPositionInLine();
        if (type == Name && afterOpen) {
            inStartTag = true;
            pendingStartName = token.getText();
        } else if (type == CLOSE && inStartTag) {
            String lower = pendingStartName.toLowerCase(Locale.ROOT);
            if (RAW_TEXT_ELEMENTS.contains(lower) || ESCAPABLE_RAW_TEXT_ELEMENTS.contains(lower)) {
                rawTextElement = pendingStartName;
                escapableRawText = ESCAPABLE_RAW_TEXT_ELEMENTS.contains(lower);
                pushMode(RAW_TEXT);
            }
            inStartTag = false;
        } else if (type == SLASH_CLOSE || type == SLASH || type == OPEN) {
            inStartTag = false;
        }
        afterOpen = type == OPEN;
        previousType = type;
    }

    private @Nullable Token scanHtml() {
        if (_mode == INSIDE && inStartTag) {
            return insideStartTag();
        }
        return null;
    }

    @Override
    protected boolean atRawTextEndTag() {
        if (rawTextElement == null || _input.LA(1) != '/') {
            return false;
        }
        for (int i = 0; i < rawTextElement.length(); i++) {
            if (Character.toLowerCase(_input.LA(2 + i)) != Character.toLowerCase(rawTextElement.charAt(i))) {
                return false;
            }
        }
        int after = _input.LA(2 + rawTextElement.length());
        return after == Token.EOF || after == '>' || after == '/' || isWhitespace(after);
    }

    @Override
    protected boolean atRawTextReference() {
        return escapableRawText && ENTITY_OR_CHAR_REF.matcher(fromAmpersand()).lookingAt();
    }

    @Override
    protected boolean inEscapableRawText() {
        return escapableRawText;
    }

    private String fromAmpersand() {
        int start = _input.index() - 1;
        return _input.getText(Interval.of(start, Math.min(_input.size() - 1, start + 81)));
    }

    /// As in the HTML tokenizer's tag open state, a `<` starts a tag only before an ASCII letter, or `/` and an
    /// ASCII letter, and markup only before a comment, DOCTYPE or CDATA section. A processing instruction, which
    /// needs a target name after `<?`, and a JSP element are markup too, where HTML would read a bogus comment and
    /// text.
    @Override
    protected boolean atStrayLessThan() {
        int c = _input.LA(1);
        if (isAsciiLetter(c) || c == '%') {
            return false;
        } else if (c == '?') {
            int target = _input.LA(2);
            return !(Character.isLetter(target) || target == '_' || target == ':');
        } else if (c == '/') {
            return !isAsciiLetter(_input.LA(2));
        } else if (c == '!') {
            return !(aheadIs("!--") || aheadIs("![CDATA[") || aheadIsIgnoringCase("!DOCTYPE"));
        }
        return true;
    }

    private static boolean isAsciiLetter(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private boolean aheadIs(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (_input.LA(1 + i) != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    private boolean aheadIsIgnoringCase(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.toUpperCase(_input.LA(1 + i)) != text.charAt(i)) {
                return false;
            }
        }
        return true;
    }

    @Override
    protected boolean atStrayAmpersand() {
        return !ENTITY_OR_CHAR_REF.matcher(fromAmpersand()).lookingAt();
    }

    private @Nullable Token insideStartTag() {
        skipWhitespace();
        int c = _input.LA(1);
        int unit = unitLength(1);
        if (unit == 0 && (c == Token.EOF || c == '>' || c == '=' || c == '<')) {
            return null;
        }
        if (previousType == EQUALS) {
            if (c == '"' || c == '\'') {
                int length = quotedLength(1, isCustomTag(pendingStartName));
                return length == 0 ? null : token(STRING, length);
            }
            // An unquoted value ends at whitespace or at the end of the tag
            int length = 0;
            do {
                length += Math.max(1, unitLength(1 + length));
            } while (!isWhitespace(_input.LA(1 + length)) && _input.LA(1 + length) != '>' &&
                     _input.LA(1 + length) != Token.EOF);
            return token(STRING, length);
        }
        if (c == '/' || c == '%' || c == '?' || c == '"' || c == '\'') {
            return null;
        }
        if (unit > 0 && c == '<' && !aheadIs("<%=")) {
            return token(Name, unit);
        }
        int length = 0;
        do {
            length += Math.max(1, unitLength(1 + length));
        } while (!isWhitespace(_input.LA(1 + length)) && !isAttributeNameEnd(_input.LA(1 + length)) &&
                 // An expression may be part of a name, as in `data-<%= x %>`, but `checked</c:if>` is two things
                 (_input.LA(1 + length) != '<' || isExpression(1 + length) || unitLength(1 + length) == 0));
        return token(Name, length);
    }

    private boolean isExpression(int offset) {
        return _input.LA(offset + 1) == '%' && _input.LA(offset + 2) == '=';
    }

    /// The length of the JSP element, EL expression or custom tag at an offset, none of which end where they hold a
    /// quote, whitespace or `>`, or 0 if there is none.
    private int unitLength(int offset) {
        int c = _input.LA(offset);
        int next = _input.LA(offset + 1);
        if (c == '<') {
            return next == '%' ? jspElementLength(offset) : customTagLength(offset);
        }
        return (c == '$' || c == '#') && next == '{' ? expressionLength(offset) : 0;
    }

    private int jspElementLength(int offset) {
        boolean comment = _input.LA(offset + 2) == '-' && _input.LA(offset + 3) == '-';
        for (int i = offset + (comment ? 4 : 2); _input.LA(i) != Token.EOF; i++) {
            if (comment) {
                if (_input.LA(i) == '-' && _input.LA(i + 1) == '-' && _input.LA(i + 2) == '%' && _input.LA(i + 3) == '>') {
                    return i + 4 - offset;
                }
            } else if (_input.LA(i) == '%' && _input.LA(i + 1) == '>') {
                return i + 2 - offset;
            }
        }
        return 0;
    }

    private int expressionLength(int offset) {
        int quote = 0;
        for (int i = offset + 2; _input.LA(i) != Token.EOF; i++) {
            int c = _input.LA(i);
            if (c == '\\') {
                i++;
            } else if (quote != 0) {
                quote = c == quote ? 0 : quote;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '}') {
                return i + 1 - offset;
            }
        }
        return 0;
    }

    /// The length of a start or end tag with a namespace prefix, which is how JSP tells custom tags from text.
    private int customTagLength(int offset) {
        int i = offset + (_input.LA(offset + 1) == '/' ? 2 : 1);
        if (!isAsciiLetter(_input.LA(i))) {
            return 0;
        }
        boolean prefixed = false;
        while (!isWhitespace(_input.LA(i)) && _input.LA(i) != '>' && _input.LA(i) != '/') {
            int c = _input.LA(i);
            if (c == ':') {
                prefixed = true;
            } else if (!isAsciiLetter(c) && !(c >= '0' && c <= '9') && c != '-' && c != '_' && c != '.') {
                return 0;
            }
            i++;
        }
        while (prefixed && _input.LA(i) != Token.EOF) {
            int c = _input.LA(i);
            int length;
            if (c == '>') {
                return i + 1 - offset;
            } else if (c == '\\') {
                length = 2;
            } else if (c == '"' || c == '\'') {
                length = quotedLength(i, true);
            } else if (c == '<') {
                length = unitLength(i);
            } else {
                length = Math.max(1, unitLength(i));
            }
            if (length == 0) {
                return 0;
            }
            i += length;
        }
        return 0;
    }

    /// The length of a quoted attribute value, quotes included, or 0 if it does not end. JSP lets the value of a
    /// custom tag's attribute escape a quote with a backslash, which means nothing in HTML.
    private int quotedLength(int offset, boolean escapes) {
        int quote = _input.LA(offset);
        for (int i = offset + 1; _input.LA(i) != Token.EOF; ) {
            int c = _input.LA(i);
            if (c == quote) {
                return i + 1 - offset;
            }
            i += escapes && c == '\\' ? 2 : Math.max(1, unitLength(i));
        }
        // What looked like JSP may hold the closing quote, as in `title="<%"`
        for (int i = offset + 1; _input.LA(i) != Token.EOF; i++) {
            if (_input.LA(i) == quote) {
                return i + 1 - offset;
            }
        }
        return 0;
    }

    private static boolean isAttributeNameEnd(int c) {
        return c == Token.EOF || c == '>' || c == '/' || c == '=' || c == '"' || c == '\'';
    }

    private static boolean isWhitespace(int c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }

    private void skipWhitespace() {
        while (isWhitespace(_input.LA(1))) {
            getInterpreter().consume(_input);
        }
    }

    /// A token for the next characters of the input, which are consumed.
    private Token token(int type, int length) {
        int start = _input.index();
        int line = getLine();
        int column = getCharPositionInLine();
        for (int i = 0; i < length; i++) {
            getInterpreter().consume(_input);
        }
        return _factory.create(_tokenFactorySourcePair, type, null, Token.DEFAULT_CHANNEL, start,
                start + length - 1, line, column);
    }
}
