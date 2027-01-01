/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.java;

import org.jspecify.annotations.Nullable;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.LeadingBrace;
import org.openrewrite.java.marker.MarkdownLink;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Javadoc;
import org.openrewrite.java.tree.Space;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.marker.Markers;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static org.openrewrite.Tree.randomId;

/**
 * Turns the source of a doc comment into a {@link Javadoc.DocComment}.
 * <p>
 * The parser reads the source from left to right and adds every character it passes to a node, so the tree prints back
 * to the source whatever the comment contains. Text that is not well-formed Javadoc becomes {@link Javadoc.Text} or
 * {@link Javadoc.Erroneous}.
 */
public class JavadocParser {

    /**
     * Turns the text of a reference, such as {@code String#length()}, into a typed tree.
     */
    public interface References {
        enum Kind {
            TYPE,
            TYPE_OR_MEMBER,
            /**
             * A name without {@code #} is a member of the enclosing class.
             */
            MEMBER
        }

        /**
         * @return The reference, or {@code null} when the text is not a reference of this kind.
         */
        @Nullable
        J parse(String reference, Kind kind);
    }

    /**
     * Tags that are malformed when written as a block tag.
     */
    private static final Set<String> INLINE_TAGS = new HashSet<>(Arrays.asList("code", "docRoot", "index", "inheritDoc",
            "link", "linkplain", "literal", "snippet", "summary", "systemProperty", "value"));

    /**
     * A line such as {@code [label]: https://example.com "title"}, which gives the label a target.
     */
    private static final Pattern MARKDOWN_LINK_DEFINITION = Pattern.compile(
            "(?m)^[ \\t]*\\[([^\\[\\]\\\\\n]*+(?:\\\\.[^\\[\\]\\\\\n]*+)*+)]:" +
            "[ \\t]*\\S+(?:[ \\t]+(?:\"[^\"\n]*\"|'[^'\n]*'|\\([^)\n]*\\)))?[ \\t]*$");

    private final References references;
    private final JavadocPrinter.JavadocJavaPrinter<Integer> referencePrinter = new JavadocPrinter.JavadocJavaPrinter<>();
    private final boolean markdown;

    /**
     * The comment without delimiters and margins. Each line break is a single {@code \n}.
     */
    private final String text;

    /**
     * The source of each line break in {@link #text}, including the margin of the line that follows.
     */
    private final Map<Integer, String> margins = new HashMap<>();

    /**
     * The whitespace and asterisks after the opening delimiter.
     */
    private String openingMargin = "";

    /**
     * The labels that the comment defines itself, in lower case since Markdown ignores the case of labels.
     */
    private @Nullable Set<String> markdownLinkDefinitions;

    private int pos;

    /**
     * @param source     The comment from its opening {@code /**} or {@code ///}, without a closing delimiter.
     * @param references Parses the references in the comment.
     */
    public JavadocParser(String source, References references) {
        this.references = references;
        this.markdown = source.startsWith("///");
        this.text = markdown ? stripMarkdownMargins(source) : stripMargins(source);
    }

    public Javadoc.DocComment parse() {
        List<Javadoc> body = new ArrayList<>();
        if (!openingMargin.isEmpty() || !markdown && text.startsWith("\n")) {
            body.add(text(openingMargin));
        }
        blockContent(body);
        while (pos < text.length()) {
            emitWhitespace(body);
            if (pos < text.length()) {
                body.add(blockTag());
                blockContent(body);
            }
        }
        return new Javadoc.DocComment(randomId(), Markers.EMPTY, body, "");
    }

    private String stripMargins(String source) {
        int i = skipHorizontalWhitespace(source, 3);
        i = skipAsterisks(source, i);
        i = skipHorizontalWhitespace(source, i);
        openingMargin = source.substring(3, i);

        StringBuilder stripped = new StringBuilder(source.length() - i);
        while (i < source.length()) {
            int lineEnd = lineTerminatorEnd(source, i);
            if (lineEnd == i) {
                stripped.append(source.charAt(i++));
                continue;
            }
            int firstNonWhitespace = skipHorizontalWhitespace(source, lineEnd);
            int marginEnd = skipAsterisks(source, firstNonWhitespace);
            if (marginEnd == firstNonWhitespace && marginEnd < source.length() && source.charAt(marginEnd) != '@') {
                // The indentation of a line without an asterisk belongs to its text.
                marginEnd = lineEnd;
            }
            margins.put(stripped.length(), source.substring(i, marginEnd));
            stripped.append('\n');
            i = marginEnd;
        }
        return stripped.toString();
    }

    private String stripMarkdownMargins(String source) {
        int i = skipHorizontalWhitespace(source, 3);
        openingMargin = source.substring(3, i);

        StringBuilder stripped = new StringBuilder(source.length() - i);
        while (i < source.length()) {
            int lineEnd = lineTerminatorEnd(source, i);
            if (lineEnd == i) {
                stripped.append(source.charAt(i++));
                continue;
            }
            int marginEnd = skipHorizontalWhitespace(source, lineEnd);
            marginEnd = source.startsWith("///", marginEnd) ? marginEnd + 3 : lineEnd;
            margins.put(stripped.length(), source.substring(i, marginEnd));
            stripped.append('\n');
            i = marginEnd;
        }
        return stripped.toString();
    }

    /**
     * @return The end of the line terminator at {@code i}, or {@code i} when there is none.
     */
    private static int lineTerminatorEnd(String s, int i) {
        char c = s.charAt(i);
        if (c == '\r' && i + 1 < s.length() && s.charAt(i + 1) == '\n') {
            return i + 2;
        }
        return c == '\r' || c == '\n' ? i + 1 : i;
    }

    private static int skipHorizontalWhitespace(String s, int i) {
        while (i < s.length() && s.charAt(i) != '\n' && s.charAt(i) != '\r' && Character.isWhitespace(s.charAt(i))) {
            i++;
        }
        return i;
    }

    private static int skipAsterisks(String s, int i) {
        while (i < s.length() && s.charAt(i) == '*') {
            i++;
        }
        return i;
    }

    /**
     * Reads text, markup and inline tags up to the next block tag. Whitespace before that tag is left unread, except for
     * the line breaks that directly follow a tag without content. Those belong to the tag, as its description.
     */
    private void blockContent(List<Javadoc> out) {
        int start = skipWhitespace(pos);
        if (start < text.length() && !isBlockTag(start)) {
            emitTo(out, start);
            content(out, false);
        } else {
            emitLineBreaks(out);
        }
    }

    /**
     * Reads the content of an inline tag up to its closing brace. Without content, whitespace is treated as in
     * {@link #blockContent(List)}.
     */
    private void inlineContent(List<Javadoc> out) {
        int start = skipWhitespace(pos);
        if (start == text.length() || text.charAt(start) == '}') {
            emitLineBreaks(out);
            return;
        }
        emitTo(out, start);
        List<Javadoc> content = new ArrayList<>();
        if (content(content, true)) {
            out.addAll(content);
        } else {
            out.add(erroneous(start));
        }
    }

    /**
     * @return Whether the content ended where it should. Only inline content can lack its closing brace.
     */
    private boolean content(List<Javadoc> out, boolean inline) {
        int textStart = pos;
        int depth = 1;
        if (markdown && isLineStart(pos)) {
            skipFencedCode();
        }
        while (pos < text.length()) {
            switch (text.charAt(pos)) {
                case '\n':
                    pos++;
                    if (markdown) {
                        skipFencedCode();
                    }
                    break;
                case '&':
                    if (markdown) {
                        pos++;
                    } else {
                        emit(out, textStart, pos);
                        out.add(entity());
                        textStart = pos;
                    }
                    break;
                case '<':
                    if (markdown) {
                        pos++;
                    } else {
                        emit(out, textStart, pos);
                        html(out);
                        textStart = pos;
                    }
                    break;
                case '{':
                    if (isInlineTag(pos)) {
                        emit(out, textStart, pos);
                        out.add(inlineTag());
                        textStart = pos;
                    } else {
                        pos++;
                        depth++;
                    }
                    break;
                case '}':
                    if (inline && --depth == 0) {
                        emit(out, textStart, pos);
                        return true;
                    }
                    pos++;
                    break;
                case '@':
                    if (!inline && isBlockTag(pos)) {
                        pos = trimmedEnd(textStart, pos);
                        emit(out, textStart, pos);
                        return true;
                    }
                    pos++;
                    break;
                case '[': {
                    int start = pos;
                    Javadoc link = markdown ? markdownLink(inline) : null;
                    if (link == null) {
                        pos = start + 1;
                    } else {
                        emit(out, textStart, start);
                        out.add(link);
                        textStart = pos;
                    }
                    break;
                }
                case '`':
                    if (markdown) {
                        codeSpan();
                    } else {
                        pos++;
                    }
                    break;
                case '\\':
                    pos++;
                    if (markdown && pos < text.length() && text.charAt(pos) != '\n') {
                        pos++;
                    }
                    break;
                default:
                    pos++;
            }
        }
        pos = trimmedEnd(textStart, pos);
        emit(out, textStart, pos);
        return !inline;
    }

    /**
     * An {@code @} that starts a line starts a block tag, unless it is the escape {@code @@} or {@code @*}.
     */
    private boolean isBlockTag(int at) {
        if (text.charAt(at) != '@' || at + 1 < text.length() && (text.charAt(at + 1) == '@' || text.charAt(at + 1) == '*')) {
            return false;
        }
        return isLineStart(at);
    }

    private boolean isLineStart(int i) {
        while (--i >= 0 && text.charAt(i) != '\n') {
            if (!Character.isWhitespace(text.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private boolean isInlineTag(int brace) {
        return text.startsWith("{@", brace) && !text.startsWith("{@@", brace);
    }

    private Javadoc blockTag() {
        int start = pos++;
        String name = tagName();
        if (name != null && INLINE_TAGS.contains(name)) {
            return erroneous(start);
        }
        Javadoc tag = name == null ? null : blockTag(name);
        if (tag == null) {
            blockContent(new ArrayList<>());
            return erroneous(start);
        }
        return tag;
    }

    /**
     * @return The tag whose name was just read, or {@code null} when its content is malformed.
     */
    private @Nullable Javadoc blockTag(String name) {
        switch (name) {
            case "author":
                return new Javadoc.Author(randomId(), Markers.EMPTY, blockContent());
            case "deprecated":
                return new Javadoc.Deprecated(randomId(), Markers.EMPTY, blockContent());
            case "exception":
            case "throws": {
                List<Javadoc> beforeName = whitespace();
                J exceptionName = typeReference();
                return exceptionName == null ? null : new Javadoc.Throws(randomId(), Markers.EMPTY, "throws".equals(name),
                        beforeName, exceptionName, blockContent());
            }
            case "hidden":
                return new Javadoc.Hidden(randomId(), Markers.EMPTY, blockContent());
            case "param":
                return param();
            case "provides": {
                List<Javadoc> beforeType = whitespace();
                J serviceType = typeReference();
                return serviceType == null ? null :
                        new Javadoc.Provides(randomId(), Markers.EMPTY, beforeType, serviceType, blockContent());
            }
            case "return":
                return new Javadoc.Return(randomId(), Markers.EMPTY, blockContent());
            case "see":
                return see();
            case "serial":
                return new Javadoc.Serial(randomId(), Markers.EMPTY, blockContent());
            case "serialData":
                return new Javadoc.SerialData(randomId(), Markers.EMPTY, blockContent());
            case "serialField":
                return serialField();
            case "since":
                return new Javadoc.Since(randomId(), Markers.EMPTY, blockContent());
            case "uses": {
                List<Javadoc> beforeType = whitespace();
                J serviceType = typeReference();
                return serviceType == null ? null :
                        new Javadoc.Uses(randomId(), Markers.EMPTY, beforeType, serviceType, blockContent());
            }
            case "version":
                return new Javadoc.Version(randomId(), Markers.EMPTY, blockContent());
            default:
                return new Javadoc.UnknownBlock(randomId(), Markers.EMPTY, name, blockContent());
        }
    }

    private List<Javadoc> blockContent() {
        List<Javadoc> content = new ArrayList<>();
        blockContent(content);
        return content;
    }

    private @Nullable Javadoc param() {
        List<Javadoc> beforeName = whitespace();
        J name;
        if (pos < text.length() && text.charAt(pos) == '<') {
            pos++;
            Space prefix = whitespaceAsSpace();
            J.Identifier identifier = prefix == null ? null : javaIdentifier(prefix);
            if (identifier == null || pos == text.length() || text.charAt(pos) != '>') {
                return null;
            }
            pos++;
            name = new J.TypeParameter(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), emptyList(), identifier, null);
        } else {
            name = javaIdentifier(Space.EMPTY);
            if (name == null) {
                return null;
            }
        }
        return new Javadoc.Parameter(randomId(), Markers.EMPTY, beforeName, null,
                new Javadoc.Reference(randomId(), Markers.EMPTY, name, emptyList()), blockContent());
    }

    private @Nullable Javadoc see() {
        List<Javadoc> beforeReference = whitespace();
        if (pos == text.length()) {
            return null;
        }
        char c = text.charAt(pos);
        if (c == '"') {
            int start = pos;
            int end = quotedStringEnd(start);
            if (end < 0) {
                return null;
            }
            int next = skipWhitespace(end);
            if (next < text.length() && text.charAt(next) != '@') {
                return null;
            }
            List<Javadoc> string = new ArrayList<>(1);
            emitTo(string, end);
            return new Javadoc.See(randomId(), Markers.EMPTY, beforeReference, null, null, string);
        } else if (c == '<') {
            return new Javadoc.See(randomId(), Markers.EMPTY, beforeReference, null, null, blockContent());
        } else if (c == '#' || Character.isJavaIdentifierStart(c)) {
            Javadoc.Reference reference = reference();
            return reference == null ? null :
                    new Javadoc.See(randomId(), Markers.EMPTY, beforeReference, null, reference, blockContent());
        }
        return null;
    }

    private @Nullable Javadoc serialField() {
        Space beforeName = whitespaceAsSpace();
        J.Identifier name = beforeName == null ? null : javaIdentifier(beforeName);
        Space beforeType = name == null ? null : whitespaceAsSpace();
        J type = beforeType == null ? null : typeReference();
        return type == null ? null : new Javadoc.SerialField(randomId(), Markers.EMPTY, name,
                type.withPrefix(beforeType), blockContent());
    }

    private Javadoc inlineTag() {
        int start = pos;
        pos += 2;
        String name = tagName();
        Javadoc tag = name == null ? null : inlineTag(name);
        return tag == null ? erroneous(start) : tag;
    }

    /**
     * @return The tag whose name was just read, or {@code null} when its content is malformed.
     */
    private @Nullable Javadoc inlineTag(String name) {
        switch (name) {
            case "code":
            case "literal": {
                List<Javadoc> content = rawContent();
                return content == null ? null :
                        new Javadoc.Literal(randomId(), Markers.EMPTY, "code".equals(name), content, endBrace());
            }
            case "docRoot": {
                List<Javadoc> endBrace = endBrace();
                if (endBrace.isEmpty()) {
                    skipInlineTag();
                    pos = Math.min(pos + 1, text.length());
                    return null;
                }
                return new Javadoc.DocRoot(randomId(), Markers.EMPTY, endBrace);
            }
            case "index": {
                List<Javadoc> searchTerm = whitespace();
                int end = pos < text.length() && text.charAt(pos) == '"' ? quotedStringEnd(pos) : wordEnd(pos);
                if (end < 0) {
                    return null;
                }
                emitTo(searchTerm, end);
                List<Javadoc> description = new ArrayList<>();
                inlineContent(description);
                return new Javadoc.Index(randomId(), Markers.EMPTY, searchTerm, description, endBrace());
            }
            case "inheritDoc": {
                // `{@inheritDoc Type}` names the supertype to inherit from, which the tree has no field for.
                List<Javadoc> supertype = rawContent();
                return supertype == null ? null :
                        new Javadoc.InheritDoc(randomId(), Markers.EMPTY, ListUtils.concatAll(supertype, endBrace()));
            }
            case "link":
            case "linkplain": {
                List<Javadoc> beforeReference = whitespace();
                Javadoc.Reference reference = null;
                if (pos < text.length() && text.charAt(pos) != '}') {
                    reference = reference();
                    if (reference == null) {
                        return null;
                    }
                }
                List<Javadoc> label = new ArrayList<>();
                inlineContent(label);
                return new Javadoc.Link(randomId(), Markers.EMPTY, "linkplain".equals(name), beforeReference, null,
                        reference, label, endBrace());
            }
            case "return": {
                List<Javadoc> description = new ArrayList<>();
                inlineContent(description);
                return new Javadoc.Return(randomId(), Markers.EMPTY.add(new LeadingBrace(randomId())),
                        ListUtils.concatAll(description, endBrace()));
            }
            case "snippet":
                return snippet();
            case "summary": {
                List<Javadoc> summary = new ArrayList<>();
                inlineContent(summary);
                return new Javadoc.Summary(randomId(), Markers.EMPTY, summary, endBrace());
            }
            case "value":
                return value();
            default: {
                List<Javadoc> content = rawContent();
                return content == null ? null :
                        new Javadoc.UnknownInline(randomId(), Markers.EMPTY, name, content, endBrace());
            }
        }
    }

    /**
     * Reads up to the brace that closes the current inline tag, without looking for markup or nested tags.
     *
     * @return The content, or {@code null} when the closing brace is missing.
     */
    private @Nullable List<Javadoc> rawContent() {
        int start = pos;
        skipInlineTag();
        if (pos == text.length()) {
            return null;
        }
        int end = pos;
        pos = start;
        List<Javadoc> content = new ArrayList<>();
        emitTo(content, Math.min(skipWhitespace(start), end));
        emitTo(content, end);
        return content;
    }

    private void skipInlineTag() {
        int depth = 1;
        for (; pos < text.length(); pos++) {
            char c = text.charAt(pos);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return;
            }
        }
    }

    private @Nullable Javadoc value() {
        List<Javadoc> beforeReference = whitespace();
        if (pos < text.length() && (text.charAt(pos) == '%' || text.charAt(pos) == '"')) {
            // The tree has no field for the format, so it stays in front of the reference.
            int end = text.charAt(pos) == '"' ? quotedStringEnd(pos) : wordEnd(pos);
            if (end < 0) {
                return null;
            }
            emitTo(beforeReference, end);
            emitWhitespace(beforeReference);
        }
        J reference = null;
        if (pos < text.length() && text.charAt(pos) != '}') {
            reference = reference(References.Kind.MEMBER);
            if (reference == null) {
                return null;
            }
        }
        List<Javadoc> endBrace = endBrace();
        return endBrace.isEmpty() ? null :
                new Javadoc.InlinedValue(randomId(), Markers.EMPTY, beforeReference, reference, endBrace);
    }

    private @Nullable Javadoc snippet() {
        List<Javadoc> attributes = new ArrayList<>();
        int next = skipWhitespace(pos);
        while (next < text.length() && isIdentifierStart(next)) {
            emitTo(attributes, next);
            attributes.add(attribute(true));
            next = skipWhitespace(pos);
        }
        if (next < text.length() && text.charAt(next) == ':') {
            emitTo(attributes, next);
            emitTo(attributes, next + 1);
            List<Javadoc> content = rawContent();
            return content == null ? null :
                    new Javadoc.Snippet(randomId(), Markers.EMPTY, attributes, content, endBrace());
        }
        List<Javadoc> endBrace = endBrace();
        return endBrace.isEmpty() ? null :
                new Javadoc.Snippet(randomId(), Markers.EMPTY, attributes, emptyList(), endBrace);
    }

    private Javadoc entity() {
        int start = pos++;
        int nameStart = pos;
        if (pos < text.length() && text.charAt(pos) == '#') {
            pos++;
            int radix = 10;
            if (pos < text.length() && (text.charAt(pos) == 'x' || text.charAt(pos) == 'X')) {
                pos++;
                radix = 16;
            }
            nameStart = pos;
            while (pos < text.length() && text.charAt(pos) < 128 && Character.digit(text.charAt(pos), radix) >= 0) {
                pos++;
            }
        } else if (isIdentifierStart(pos)) {
            pos = identifierEnd(pos, "");
        }
        if (pos > nameStart && pos < text.length() && text.charAt(pos) == ';') {
            pos++;
            return text(text.substring(start, pos));
        }
        return erroneous(start);
    }

    private void html(List<Javadoc> out) {
        int start = pos++;
        Javadoc element = null;
        if (isIdentifierStart(pos)) {
            element = startElement();
        } else if (text.startsWith("</", start)) {
            pos++;
            element = endElement();
        } else if (text.startsWith("<!doctype", start)) {
            int nameEnd = start + "<!doctype".length();
            int end = text.indexOf('>', nameEnd);
            if (end >= 0) {
                pos = nameEnd;
                List<Javadoc> type = whitespace();
                emitTo(type, end);
                pos++;
                element = new Javadoc.DocType(randomId(), Markers.EMPTY, type);
            }
        } else if (text.startsWith("<!", start)) {
            String terminator = text.startsWith("<!--", start) ? "-->" : text.startsWith("<![CDATA[", start) ? "]]>" : ">";
            int end = text.indexOf(terminator, start + 2);
            if (end >= 0) {
                pos = start;
                emitTo(out, end + terminator.length());
                return;
            }
        }
        if (element == null) {
            pos = start + 1;
            out.add(erroneous(start));
        } else {
            out.add(element);
        }
    }

    private @Nullable Javadoc startElement() {
        int nameStart = pos;
        pos = identifierEnd(pos, "");
        String name = text.substring(nameStart, pos);
        List<Javadoc> attributes = new ArrayList<>();
        int next = skipWhitespace(pos);
        while (next < text.length() && isIdentifierStart(next)) {
            emitTo(attributes, next);
            attributes.add(attribute(false));
            next = skipWhitespace(pos);
        }
        boolean selfClosing = text.startsWith("/>", next);
        if (!selfClosing && !text.startsWith(">", next)) {
            return null;
        }
        List<Javadoc> beforeEnd = whitespace();
        pos += selfClosing ? 2 : 1;
        return new Javadoc.StartElement(randomId(), Markers.EMPTY, name, attributes, selfClosing, beforeEnd);
    }

    private @Nullable Javadoc endElement() {
        if (!isIdentifierStart(pos)) {
            return null;
        }
        int nameStart = pos;
        pos = identifierEnd(pos, "");
        String name = text.substring(nameStart, pos);
        if (!text.startsWith(">", skipWhitespace(pos))) {
            return null;
        }
        List<Javadoc> beforeEnd = whitespace();
        pos++;
        return new Javadoc.EndElement(randomId(), Markers.EMPTY, name, beforeEnd);
    }

    private Javadoc attribute(boolean ofSnippet) {
        int nameStart = pos;
        pos = identifierEnd(pos, "-");
        String name = text.substring(nameStart, pos);
        if (!text.startsWith("=", skipWhitespace(pos))) {
            return new Javadoc.Attribute(randomId(), Markers.EMPTY, name, emptyList(), emptyList());
        }
        List<Javadoc> beforeEqual = whitespace();
        if (beforeEqual.isEmpty()) {
            // The printer leaves out the equal sign when this list is empty.
            beforeEqual.add(text(""));
        }
        pos++;
        List<Javadoc> value = whitespace();
        char quote = pos < text.length() ? text.charAt(pos) : ' ';
        boolean quoted = quote == '"' || quote == '\'';
        if (quoted) {
            emitTo(value, pos + 1);
            emitWhitespace(value);
        }
        int textStart = pos;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (quoted ? c == quote : Character.isWhitespace(c) || "\"'`=<>".indexOf(c) >= 0 || ofSnippet && (c == '}' || c == ':')) {
                break;
            } else if (!ofSnippet && c == '&') {
                emit(value, textStart, pos);
                value.add(entity());
                textStart = pos;
            } else if (!ofSnippet && isInlineTag(pos)) {
                emit(value, textStart, pos);
                value.add(inlineTag());
                textStart = pos;
            } else {
                pos++;
            }
        }
        emit(value, textStart, pos);
        if (quoted && pos < text.length()) {
            emitTo(value, pos + 1);
        }
        return new Javadoc.Attribute(randomId(), Markers.EMPTY, name, beforeEqual, value);
    }

    private @Nullable J typeReference() {
        return reference(References.Kind.TYPE);
    }

    /**
     * Reads a reference that has nowhere to keep the margins of the lines it spans.
     */
    private @Nullable J reference(References.Kind kind) {
        int start = pos;
        pos = referenceEnd();
        String reference = text.substring(start, pos);
        return reference.indexOf('\n') >= 0 ? null : parseReference(reference, kind);
    }

    private Javadoc.@Nullable Reference reference() {
        int start = pos;
        pos = referenceEnd();
        String reference = text.substring(start, pos);
        List<Javadoc> lineBreaks = emptyList();
        if (reference.indexOf('\n') >= 0) {
            if (reference.contains("##")) {
                // The fragment after `##` is a single name in the tree, so it holds the margins of its own lines.
                reference = source(start, pos);
            } else {
                lineBreaks = new ArrayList<>();
                for (int i = text.indexOf('\n', start); i >= 0 && i < pos; i = text.indexOf('\n', i + 1)) {
                    lineBreaks.add(lineBreak(i));
                }
            }
        }
        J tree = parseReference(reference, References.Kind.TYPE_OR_MEMBER);
        return tree == null ? null : new Javadoc.Reference(randomId(), Markers.EMPTY, tree, lineBreaks);
    }

    private @Nullable J parseReference(String reference, References.Kind kind) {
        if (reference.isEmpty()) {
            return null;
        }
        int fragment = reference.indexOf("##");
        if (reference.lastIndexOf('@', fragment < 0 ? reference.length() : fragment) >= 0) {
            // The tree has no place for an annotation, and javac fails to attribute one in a comment.
            return null;
        }
        J tree = references.parse(reference, kind);
        if (tree == null) {
            return null;
        }
        PrintOutputCapture<Integer> printed = new PrintOutputCapture<>(0);
        referencePrinter.visit(tree, printed);
        return reference.contentEquals(printed.out) ? tree : null;
    }

    private int referenceEnd() {
        int depth = 0;
        int i = pos;
        for (; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '(' || c == '<') {
                depth++;
            } else if (c == ')' || c == '>') {
                depth--;
            } else if (c == '}' || c == '@' && isLineStart(i) || depth == 0 && Character.isWhitespace(c)) {
                break;
            }
        }
        return i;
    }

    /**
     * @return The end of the string that starts at {@code start}, or -1 when it does not end before the next block tag.
     */
    private int quotedStringEnd(int start) {
        for (int i = start + 1; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                return i + 1;
            } else if (c == '@' && isLineStart(i)) {
                break;
            }
        }
        return -1;
    }

    /**
     * @return The end of the word that starts at {@code start}, or -1 when there is none or the comment ends with it.
     */
    private int wordEnd(int start) {
        int depth = 0;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c) || c == '}' && depth-- == 0) {
                return i == start ? -1 : i;
            } else if (c == '{') {
                depth++;
            }
        }
        return -1;
    }

    private @Nullable String tagName() {
        int start = pos;
        if (!isIdentifierStart(start)) {
            return null;
        }
        pos = identifierEnd(start, ".-:");
        return text.substring(start, pos);
    }

    private J.@Nullable Identifier javaIdentifier(Space prefix) {
        int start = pos;
        while (pos < text.length()) {
            char c = charAt(pos);
            if (pos == start ? !Character.isJavaIdentifierStart(c) : !Character.isJavaIdentifierPart(c)) {
                break;
            }
            pos += lengthAt(pos);
        }
        return pos == start ? null : new J.Identifier(randomId(), prefix, Markers.EMPTY, emptyList(),
                text.substring(start, pos), null, null);
    }

    private boolean isIdentifierStart(int i) {
        return i < text.length() && Character.isUnicodeIdentifierStart(charAt(i));
    }

    private int identifierEnd(int start, String otherCharacters) {
        int i = start;
        while (i < text.length() && (Character.isUnicodeIdentifierPart(charAt(i)) || otherCharacters.indexOf(text.charAt(i)) >= 0)) {
            i += lengthAt(i);
        }
        return i;
    }

    /**
     * @return The character at {@code i}, which the source can write as a Unicode escape.
     */
    private char charAt(int i) {
        return isUnicodeEscape(i) ? (char) Integer.parseInt(text.substring(i + 2, i + 6), 16) : text.charAt(i);
    }

    private int lengthAt(int i) {
        return isUnicodeEscape(i) ? 6 : 1;
    }

    private boolean isUnicodeEscape(int i) {
        if (i + 6 > text.length() || !text.startsWith("\\u", i)) {
            return false;
        }
        for (int digit = i + 2; digit < i + 6; digit++) {
            if (Character.digit(text.charAt(digit), 16) < 0) {
                return false;
            }
        }
        return true;
    }

    /**
     * @return The closing brace with the whitespace before it, or an empty list when something else comes next.
     */
    private List<Javadoc> endBrace() {
        int brace = skipWhitespace(pos);
        if (brace == text.length() || text.charAt(brace) != '}') {
            return emptyList();
        }
        List<Javadoc> endBrace = whitespace();
        emitTo(endBrace, brace + 1);
        return endBrace;
    }

    /**
     * @return A node for everything since {@code start} except trailing whitespace, which is left unread.
     */
    private Javadoc erroneous(int start) {
        pos = trimmedEnd(start, pos);
        List<Javadoc> content = new ArrayList<>();
        emit(content, start, pos);
        return new Javadoc.Erroneous(randomId(), Markers.EMPTY, content);
    }

    private int skipWhitespace(int i) {
        while (i < text.length() && Character.isWhitespace(text.charAt(i))) {
            i++;
        }
        return i;
    }

    private int trimmedEnd(int start, int end) {
        while (end > start && Character.isWhitespace(text.charAt(end - 1))) {
            end--;
        }
        return end;
    }

    private List<Javadoc> whitespace() {
        List<Javadoc> whitespace = new ArrayList<>(2);
        emitWhitespace(whitespace);
        return whitespace;
    }

    private void emitWhitespace(List<Javadoc> out) {
        emitTo(out, skipWhitespace(pos));
    }

    private void emitLineBreaks(List<Javadoc> out) {
        int end = pos;
        while (end < text.length() && text.charAt(end) == '\n') {
            end++;
        }
        emitTo(out, end);
    }

    /**
     * @return The whitespace at the current position, or {@code null} when it spans lines, whose margins do not fit in a
     * {@link Space}.
     */
    private @Nullable Space whitespaceAsSpace() {
        int start = pos;
        pos = skipWhitespace(pos);
        String whitespace = text.substring(start, pos);
        return whitespace.indexOf('\n') >= 0 ? null : Space.build(whitespace, emptyList());
    }

    private void emitTo(List<Javadoc> out, int end) {
        emit(out, pos, end);
        pos = end;
    }

    private void emit(List<Javadoc> out, int start, int end) {
        for (int i = start; i < end; i++) {
            if (text.charAt(i) == '\n') {
                if (i > start) {
                    out.add(text(text.substring(start, i)));
                }
                out.add(lineBreak(i));
                start = i + 1;
            }
        }
        if (start < end) {
            out.add(text(text.substring(start, end)));
        }
    }

    private String source(int start, int end) {
        StringBuilder source = new StringBuilder();
        for (int i = start; i < end; i++) {
            if (text.charAt(i) == '\n') {
                source.append(margins.get(i));
            } else {
                source.append(text.charAt(i));
            }
        }
        return source.toString();
    }

    private Javadoc.LineBreak lineBreak(int i) {
        return new Javadoc.LineBreak(randomId(), margins.get(i), Markers.EMPTY);
    }

    private static Javadoc.Text text(String text) {
        return new Javadoc.Text(randomId(), Markers.EMPTY, text);
    }

    /**
     * @return The link that starts here, or {@code null} when the brackets do not refer to a known type or member.
     */
    private @Nullable Javadoc markdownLink(boolean inline) {
        int labelStart = pos + 1;
        int labelEnd = closingBracket(inline);
        if (labelEnd <= labelStart || text.startsWith("(", labelEnd + 1)) {
            return null;
        }
        int start = labelStart;
        int end = labelEnd;
        // The empty brackets of `[List][]` stay behind as text, so the reference is printed only once.
        boolean hasLabel = text.startsWith("[", labelEnd + 1) && !text.startsWith("[]", labelEnd + 1);
        if (hasLabel) {
            pos = labelEnd + 1;
            start = pos + 1;
            end = closingBracket(inline);
        }
        J reference = end < 0 ? null : markdownReference(text.substring(start, end));
        if (reference == null) {
            return null;
        }
        Javadoc.Link link = new Javadoc.Link(randomId(), Markers.EMPTY.add(new MarkdownLink(randomId())), false,
                emptyList(), null, new Javadoc.Reference(randomId(), Markers.EMPTY, reference, emptyList()),
                emptyList(), emptyList());
        PrintOutputCapture<Integer> printed = new PrintOutputCapture<>(0);
        new JavadocPrinter<Integer>().visit(link, printed);
        if (!text.substring(start - 1, end + 1).contentEquals(printed.out)) {
            return null;
        }
        if (hasLabel) {
            // Links do not nest in Markdown, where the inner one wins.
            if (containsMarkdownLink(labelStart, labelEnd, inline)) {
                return null;
            }
            List<Javadoc> label = new ArrayList<>();
            emit(label, labelStart, labelEnd);
            link = link.withLabel(label);
        }
        pos = end + 1;
        return link;
    }

    private boolean containsMarkdownLink(int start, int end, boolean inline) {
        pos = start;
        while (pos < end) {
            char c = text.charAt(pos);
            if (c == '`') {
                codeSpan();
            } else if (c == '[') {
                int bracket = pos;
                if (markdownLink(inline) != null) {
                    return true;
                }
                pos = bracket + 1;
            } else {
                pos += c == '\\' ? 2 : 1;
            }
        }
        return false;
    }

    /**
     * @return The position of the bracket that closes the one at the current position, or -1 when the paragraph ends
     * first, a code block or tag starts, or the enclosing inline tag ends. None of these has a place in a label.
     */
    private int closingBracket(boolean inline) {
        int depth = 0;
        int braces = 0;
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c == '`') {
                codeSpan();
                continue;
            } else if (c == '\\') {
                if (pos + 1 < text.length() && text.charAt(pos + 1) != '\n') {
                    pos++;
                }
            } else if (c == '[') {
                depth++;
            } else if (c == ']' && --depth == 0) {
                return pos;
            } else if (isInlineTag(pos) || isBlockTag(pos) ||
                       c == '\n' && (isBlankLine(pos + 1) ||
                                     fenceLength(skipHorizontalWhitespace(text, pos + 1)) > 0)) {
                return -1;
            } else if (c == '{') {
                braces++;
            } else if (c == '}' && inline && --braces < 0) {
                return -1;
            }
            pos++;
        }
        return -1;
    }

    private @Nullable J markdownReference(String source) {
        if (source.indexOf('\n') >= 0 || isMarkdownLinkDefined(source)) {
            return null;
        }
        String reference = source.replace("\\[", "[").replace("\\]", "]");
        J tree = parseReference(reference, References.Kind.TYPE_OR_MEMBER);
        Expression qualifier;
        if (tree instanceof J.MethodInvocation) {
            J.MethodInvocation method = (J.MethodInvocation) tree;
            // Text does not look like `[#name(Type)]`, and the member can be one of an outer class.
            if (method.getMethodType() != null || reference.startsWith("#")) {
                return tree;
            }
            qualifier = method.getSelect();
        } else if (tree instanceof J.MemberReference) {
            J.MemberReference member = (J.MemberReference) tree;
            if (member.getMethodType() != null || member.getVariableType() != null) {
                return tree;
            }
            qualifier = member.getContaining();
        } else {
            qualifier = tree instanceof Expression ? (Expression) tree : null;
        }
        // `[#word]` can be plain text, so the enclosing class has to have such a member.
        boolean isOwnMember = reference.startsWith("#") && !reference.startsWith("##");
        JavaType type = isOwnMember || qualifier == null ? null : qualifier.getType();
        while (type instanceof JavaType.Array) {
            type = ((JavaType.Array) type).getElemType();
        }
        return TypeUtils.asFullyQualified(type) == null ? null : tree;
    }

    private boolean isMarkdownLinkDefined(String label) {
        if (markdownLinkDefinitions == null) {
            markdownLinkDefinitions = new HashSet<>();
            Matcher definition = MARKDOWN_LINK_DEFINITION.matcher(text);
            while (definition.find()) {
                markdownLinkDefinitions.add(definition.group(1).toLowerCase(Locale.ROOT));
            }
        }
        return markdownLinkDefinitions.contains(label.toLowerCase(Locale.ROOT));
    }

    /**
     * Skips the code block when the current line opens one, since tags in code are text.
     */
    private void skipFencedCode() {
        int open = skipHorizontalWhitespace(text, pos);
        int length = fenceLength(open);
        if (length > 0) {
            pos = fencedCodeEnd(open, length);
        }
    }

    private boolean isBlankLine(int lineStart) {
        int i = skipHorizontalWhitespace(text, lineStart);
        return i == text.length() || text.charAt(i) == '\n';
    }

    private int lineEnd(int i) {
        int end = text.indexOf('\n', i);
        return end < 0 ? text.length() : end;
    }

    /**
     * @return The number of characters in the code fence that opens at {@code i}, or 0 when there is none.
     */
    private int fenceLength(int i) {
        if (!text.startsWith("```", i) && !text.startsWith("~~~", i)) {
            return 0;
        }
        int length = runLength(i);
        if (text.charAt(i) == '`') {
            int backtick = text.indexOf('`', i + length);
            if (backtick >= 0 && backtick < lineEnd(i)) {
                return 0;
            }
        }
        return length;
    }

    private int fencedCodeEnd(int open, int length) {
        char fence = text.charAt(open);
        int line = lineEnd(open);
        while (line < text.length()) {
            int i = skipHorizontalWhitespace(text, line + 1);
            int end = lineEnd(line + 1);
            if (i < end && text.charAt(i) == fence) {
                int run = runLength(i);
                if (run >= length && skipHorizontalWhitespace(text, i + run) == end) {
                    return end;
                }
            }
            line = end;
        }
        return line;
    }

    /**
     * Skips a code span, which ends at the next run of as many backticks. Without one in the same paragraph, the
     * backticks are text.
     */
    private void codeSpan() {
        int length = runLength(pos);
        pos += length;
        for (int i = pos; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '`') {
                int run = runLength(i);
                if (run == length) {
                    pos = i + run;
                    return;
                }
                i += run - 1;
            } else if (c == '\n') {
                if (isBlankLine(i + 1)) {
                    return;
                }
            }
        }
    }

    private int runLength(int i) {
        int end = i + 1;
        while (end < text.length() && text.charAt(end) == text.charAt(i)) {
            end++;
        }
        return end - i;
    }
}
