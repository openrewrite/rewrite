/*
 * Copyright 2020 the original author or authors.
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

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.tree.ErrorNode;
import org.antlr.v4.runtime.tree.ParseTree;
import org.antlr.v4.runtime.tree.TerminalNode;
import org.jspecify.annotations.Nullable;
import org.openrewrite.FileAttributes;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.xml.internal.grammar.XMLParser;
import org.openrewrite.xml.internal.grammar.XMLParserBaseVisitor;
import org.openrewrite.xml.marker.HtmlImpliedClose;
import org.openrewrite.xml.marker.HtmlVoidElement;
import org.openrewrite.xml.marker.ImplicitTrue;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Misc;
import org.openrewrite.xml.tree.Xml;

import java.nio.charset.Charset;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;

@SuppressWarnings("ConstantConditions")
public class XmlParserVisitor extends XMLParserBaseVisitor<Xml> {
    private final Path path;

    @Nullable
    private final FileAttributes fileAttributes;

    private final String source;
    private final Charset charset;
    private final boolean charsetBomMarked;
    private final boolean htmlMode;

    /// The first unbalanced tag found, thrown only once the whole document has been visited: it may be an artifact
    /// of ANTLR recovering from a later malformed attribute, whose own error then pinpoints the cause instead.
    private @Nullable IllegalStateException unbalancedTag;
    private boolean unclosedElement;

    /**
     * Track position within the file by character
     */
    private int cursor = 0;
    /**
     * Track parsing position within the file by Unicode code point
     */
    private int codePointCursor = 0;

    public XmlParserVisitor(Path path, @Nullable FileAttributes fileAttributes, String source, Charset charset, boolean charsetBomMarked) {
        this(path, fileAttributes, source, charset, charsetBomMarked, false);
    }

    public XmlParserVisitor(Path path, @Nullable FileAttributes fileAttributes, String source, Charset charset,
                            boolean charsetBomMarked, boolean htmlMode) {
        this.path = path;
        this.fileAttributes = fileAttributes;
        this.source = source;
        this.charset = charset;
        this.charsetBomMarked = charsetBomMarked;
        this.htmlMode = htmlMode;
    }

    @Override
    public Xml.Document visitDocument(XMLParser.DocumentContext ctx) {
        return document(ctx, () -> visitProlog(ctx.prolog()), ctx.element());
    }

    /// A page with a single top-level element is a [Xml.Document], as in XML, except that text may precede the
    /// element in HTML. A page with several, such as one declaring a bean before its `<html>`, is a
    /// [Xml.Documents] with a document for each.
    @Override
    public Xml visitHtmlDocument(XMLParser.HtmlDocumentContext ctx) {
        List<ParserRuleContext> nodes = new ArrayList<>();
        List<Integer> elements = new ArrayList<>();
        for (int i = 0; i < ctx.getChildCount(); i++) {
            ParseTree child = ctx.getChild(i);
            if (isRecoveredFrom(child)) {
                break;
            }
            if (child instanceof XMLParser.ContentContext) {
                if (((XMLParser.ContentContext) child).element() != null) {
                    elements.add(nodes.size());
                }
                nodes.add((XMLParser.ContentContext) child);
            } else if (child instanceof XMLParser.DoctypedeclContext) {
                nodes.add((XMLParser.DoctypedeclContext) child);
            }
        }

        if (elements.size() < 2) {
            int prologEnd = 0;
            if (elements.isEmpty()) {
                // without an element, the prolog ends where an XML document's would, at the first text
                while (prologEnd < nodes.size() && isXmlMisc(nodes.get(prologEnd))) {
                    prologEnd++;
                }
            } else {
                prologEnd = elements.get(0);
            }
            List<ParserRuleContext> prologNodes = nodes.subList(0, prologEnd);
            return document(ctx, () -> prolog("", ctx.xmldecl(), prologNodes),
                    elements.isEmpty() ? null : ((XMLParser.ContentContext) nodes.get(prologEnd)).element());
        }

        String prefix = prefix(ctx);
        List<Xml.Document> documents = new ArrayList<>(elements.size());
        int start = 0;
        for (int element : elements) {
            Xml.Prolog prolog = prolog("", start == 0 ? ctx.xmldecl() : null, nodes.subList(start, element));
            Xml.Tag root = visitElement(((XMLParser.ContentContext) nodes.get(element)).element());
            documents.add(new Xml.Document(randomId(), path, start == 0 ? prefix : "", Markers.EMPTY,
                    charset.name(), false, null, fileAttributes, prolog, root, ""));
            start = element + 1;
        }
        String eof = source.substring(cursor);
        documents.set(documents.size() - 1, documents.get(documents.size() - 1).withEof(eof));
        requireBalanced();
        requireNothingAfterRoot(eof, true);
        return new Xml.Documents(randomId(), path, Markers.EMPTY, charset.name(), charsetBomMarked, null,
                fileAttributes, documents);
    }

    private Xml.Document document(ParserRuleContext ctx, Supplier<Xml.Prolog> prolog,
                                  XMLParser.@Nullable ElementContext root) {
        Xml.Document document = convert(ctx, (c, prefix) -> new Xml.Document(
                randomId(),
                path,
                prefix,
                Markers.EMPTY,
                charset.name(),
                charsetBomMarked,
                null,
                fileAttributes,
                prolog.get(),
                visitElement(root),
                source.substring(cursor))
        );
        requireBalanced();
        requireNothingAfterRoot(document.getEof(), document.getRoot() != null);
        return document;
    }

    private void requireBalanced() {
        if (unbalancedTag != null && (unclosedElement || !htmlMode)) {
            throw unbalancedTag;
        }
    }

    /// Markup the grammar could not read, such as a stray end tag, which with everything after it is left to `eof`
    /// to be reported there.
    private static boolean isRecoveredFrom(ParseTree child) {
        return child instanceof ErrorNode ||
               child instanceof ParserRuleContext && ((ParserRuleContext) child).exception != null;
    }

    private static boolean isXmlMisc(ParserRuleContext node) {
        if (node instanceof XMLParser.DoctypedeclContext) {
            return true;
        }
        XMLParser.ContentContext content = (XMLParser.ContentContext) node;
        return content.COMMENT() != null || content.processinginstruction() != null || content.jsp() != null;
    }

    // Ctrl-Z, which old Windows editors leave at the end of a file
    private static final char END_OF_FILE = '\u001A';

    /// The grammar stops at the end of the root element and leaves the rest of the source to `eof`, which a
    /// recipe never sees. Markup there is a second top-level element or end tags left over from misnesting, and
    /// would be silently invisible.
    private void requireNothingAfterRoot(String eof, boolean hasRoot) {
        int i = 0;
        while (i < eof.length()) {
            int end;
            if (Character.isWhitespace(eof.charAt(i)) || eof.charAt(i) == END_OF_FILE) {
                end = i + 1;
            } else if (eof.startsWith("<!--", i)) {
                end = endOf(eof, i, "<!--", "-->");
            } else if (eof.startsWith("<%--", i)) {
                end = endOf(eof, i, "<%--", "--%>");
            } else if (eof.startsWith("<%", i)) {
                end = endOf(eof, i, "<%", "%>");
            } else if (eof.startsWith("<?", i)) {
                end = endOf(eof, i, "<?", "?>");
            } else {
                end = -1;
            }
            if (end < 0) {
                int offset = source.length() - eof.length() + i;
                String before = source.substring(0, offset);
                int line = (int) before.chars().filter(c -> c == '\n').count() + 1;
                int column = offset - before.lastIndexOf('\n');
                if (htmlMode && hasRoot) {
                    throw new ContentOutsideRootException(String.format(
                            "Content after the last element in %s at line %d, column %d. Only comments, JSP " +
                            "elements and whitespace may follow it; this is likely an end tag that closes no " +
                            "open element, or text at the end of the page.",
                            path, line, column));
                }
                throw new ContentOutsideRootException(hasRoot ? String.format(
                        "Content after the root element in %s at line %d, column %d. A document has a single " +
                        "root element; this is likely an end tag that closes no open element, or a second " +
                        "top-level element as in an HTML fragment or a page that leaves out <html>.",
                        path, line, column) : String.format(
                        "Expected the root element in %s at line %d, column %d, where there is text instead, " +
                        "such as a template directive or stray characters before the markup.",
                        path, line, column));
            }
            i = end;
        }
    }

    /// Markup outside a document's single root element, which [org.openrewrite.xml.XmlParser] reads as plain text
    /// in HTML, where fragments with several top-level elements are common.
    public static class ContentOutsideRootException extends IllegalStateException {
        ContentOutsideRootException(String message) {
            super(message);
        }
    }

    private static int endOf(String text, int start, String opener, String terminator) {
        int end = text.indexOf(terminator, start + opener.length());
        return end < 0 ? -1 : end + terminator.length();
    }

    @Override
    public Xml.Prolog visitProlog(XMLParser.PrologContext ctx) {
        return convert(ctx, (c, prefix) -> prolog(prefix, ctx.xmldecl(), ctx.misc()));
    }

    private Xml.Prolog prolog(String prefix, XMLParser.@Nullable XmldeclContext xmldecl,
                              List<? extends ParserRuleContext> misc) {
        return new Xml.Prolog(
                randomId(),
                prefix,
                Markers.EMPTY,
                visitXmldecl(xmldecl),
                misc.stream().map(this::visit).map(Misc.class::cast).collect(toList()),
                emptyList());
    }

    @Override
    public Xml visitMisc(XMLParser.MiscContext ctx) {
        if (ctx.COMMENT() != null) {
            return convert(ctx.COMMENT(), (comment, prefix) -> new Xml.Comment(randomId(),
                    prefix,
                    Markers.EMPTY,
                    comment.getText().substring("<!--".length(), comment.getText().length() - "-->".length())));
        } else {
            return super.visitMisc(ctx);
        }
    }

    @Override
    public Xml visitContent(XMLParser.ContentContext ctx) {
        if (ctx.CDATA() != null) {
            return convert(ctx.CDATA(), (cdata, prefix) ->
                    charData(cdata.getText(), true, prefix));
        } else if (ctx.chardata() != null) {
            Xml.CharData charData = convert(ctx.chardata(), (chardata, prefix) ->
                    charData(chardata.getText(), false, prefix));
            // Avoid off-by-one on cursor positioning error for closing tags
            advanceCursor(codePointCursor + 1);
            return charData;
        } else if (ctx.reference() != null) {
            if (ctx.reference().EntityRef() != null) {
                String prefix = prefix(ctx);
                advanceCursor(ctx.reference().EntityRef().getSymbol().getStopIndex() + 1);
                return new Xml.CharData(randomId(),
                        prefix,
                        Markers.EMPTY,
                        false,
                        ctx.reference().EntityRef().getText(),
                        "");
            } else if (ctx.reference().CharRef() != null) {
                String prefix = prefix(ctx);
                advanceCursor(ctx.reference().CharRef().getSymbol().getStopIndex() + 1);
                return new Xml.CharData(randomId(),
                        prefix,
                        Markers.EMPTY,
                        false,
                        ctx.reference().CharRef().getText(),
                        "");
            }
        } else if (ctx.COMMENT() != null) {
            return convert(ctx.COMMENT(), (comment, prefix) -> new Xml.Comment(randomId(),
                    prefix,
                    Markers.EMPTY,
                    comment.getText().substring("<!--".length(), comment.getText().length() - "-->".length())));
        }

        return super.visitContent(ctx);
    }

    private Xml.CharData charData(String text, boolean cdata, String prefix) {
        boolean prefixDone = false;
        StringBuilder newPrefix = new StringBuilder(prefix);
        StringBuilder value = new StringBuilder();
        StringBuilder suffix = new StringBuilder();

        for (int i = 0; i < text.length(); i++) {
            if (!prefixDone) {
                if (Character.isWhitespace(text.charAt(i))) {
                    newPrefix.append(text.charAt(i));
                } else {
                    prefixDone = true;
                    value.append(text.charAt(i));
                }
            } else {
                if (Character.isWhitespace(text.charAt(i))) {
                    suffix.append(text.charAt(i));
                } else {
                    suffix.setLength(0);
                }
                value.append(text.charAt(i));
            }
        }

        String valueStr = value.toString();
        valueStr = valueStr.substring(0, valueStr.length() - suffix.length());

        return new Xml.CharData(randomId(),
                newPrefix.toString(),
                Markers.EMPTY,
                cdata,
                cdata ?
                        valueStr.substring("<![CDATA[".length(), text.length() - "]]>".length()) :
                        valueStr,
                suffix.toString());
    }

    @Override
    public Xml.XmlDecl visitXmldecl(XMLParser.XmldeclContext ctx) {
        return convert(ctx, (c, prefix) -> {
                    advanceCursor(ctx.SPECIAL_OPEN_XML().getSymbol().getStopIndex() + 1);
                    String name = convert(ctx.SPECIAL_OPEN_XML(), (n, p) -> n.getText()).substring(2);
                    List<Xml.Attribute> attributes = ctx.attribute().stream()
                            .map(this::visitAttribute)
                            .collect(toList());
                    String beforeTagDelimiterPrefix = prefix(ctx.getStop());
                    requireWellFormedAttribute(isXmlWhitespace(beforeTagDelimiterPrefix), c);

                    return new Xml.XmlDecl(
                            randomId(),
                            prefix,
                            Markers.EMPTY,
                            name,
                            attributes,
                            beforeTagDelimiterPrefix
                    );
                }
        );
    }

    @Override
    public Xml.ProcessingInstruction visitProcessinginstruction(XMLParser.ProcessinginstructionContext ctx) {
        return convert(ctx, (c, prefix) -> {
                    String name = convert(ctx.SPECIAL_OPEN(), (n, p) -> n.getText()).substring(2);

                    List<Xml.CharData> piTexts = c.PI_TEXT().stream()
                            .map(piText -> convert(piText, (cdata, p) -> charData(cdata.getText(), false, p)))
                            .collect(toList());
                    // The XML specification makes the data optional, so `<?target?>` has no PI_TEXT at all
                    Xml.CharData piText = null;
                    if (!piTexts.isEmpty()) {
                        piText = piTexts.get(0);
                        if (piTexts.size() > 1) {
                            StringBuilder sb = new StringBuilder();
                            piTexts.forEach(it -> sb.append(it.getText()));
                            piText = piText.withText(sb.toString());
                        }
                    }

                    return new Xml.ProcessingInstruction(
                            randomId(),
                            prefix,
                            Markers.EMPTY,
                            name,
                            piText,
                            prefix(ctx.getStop())
                    );
                }
        );
    }

    @Override
    public Xml visitJspdirective(XMLParser.JspdirectiveContext ctx) {
        return convert(ctx, (c, prefix) -> {
            advanceCursor(ctx.DIRECTIVE_OPEN().getSymbol().getStopIndex() + 1);
            String beforeType = prefix(ctx.Name());
            String type = convert(ctx.Name(), (n, p) -> n.getText());
            List<Xml.Attribute> attributes = ctx.attribute().stream().map(this::visitAttribute).collect(toList());
            String beforeDirectiveClose = prefix(ctx.DIRECTIVE_CLOSE());
            requireWellFormedAttribute(isXmlWhitespace(beforeDirectiveClose), c);

            return new Xml.JspDirective(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    beforeType,
                    type,
                    attributes,
                    beforeDirectiveClose
            );
        });
    }

    @Override
    public Xml visitJspscriptlet(XMLParser.JspscriptletContext ctx) {
        return convert(ctx, (c, prefix) -> {
            String scriptletText = ctx.JSP_SCRIPTLET().getText();
            // Extract content between <% and %>, preserving all whitespace
            String content = scriptletText.substring(2, scriptletText.length() - 2);

            return new Xml.JspScriptlet(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    content
            );
        });
    }

    @Override
    public Xml visitJspexpression(XMLParser.JspexpressionContext ctx) {
        return convert(ctx, (c, prefix) -> {
            String expressionText = ctx.JSP_EXPRESSION().getText();
            // Extract content between <%= and %>, preserving all whitespace
            String content = expressionText.substring(3, expressionText.length() - 2);

            return new Xml.JspExpression(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    content
            );
        });
    }

    @Override
    public Xml visitJspdeclaration(XMLParser.JspdeclarationContext ctx) {
        return convert(ctx, (c, prefix) -> {
            String declarationText = ctx.JSP_DECLARATION().getText();
            // Extract content between <%! and %>, preserving all whitespace
            String content = declarationText.substring(3, declarationText.length() - 2);

            return new Xml.JspDeclaration(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    content
            );
        });
    }

    @Override
    public Xml visitJspcomment(XMLParser.JspcommentContext ctx) {
        return convert(ctx, (c, prefix) -> {
            String commentText = ctx.JSP_COMMENT().getText();
            // Extract content between <%-- and --%>, preserving all whitespace
            String content = commentText.substring(4, commentText.length() - 4);

            return new Xml.JspComment(
                    randomId(),
                    prefix,
                    Markers.EMPTY,
                    content
            );
        });
    }

    @Override
    public Xml.Tag visitElement(XMLParser.ElementContext ctx) {
        return convert(ctx, (c, prefix) -> {
                    String name = convert(ctx.Name(0), (n, p) -> n.getText());

                    List<Xml.Attribute> attributes = ctx.attribute().stream().map(this::visitAttribute).collect(toList());

                    List<Content> content = null;
                    String beforeTagDelimiterPrefix;
                    Xml.Tag.Closing closeTag = null;
                    Markers markers = Markers.EMPTY;

                    if (ctx.SLASH_CLOSE() != null) {
                        beforeTagDelimiterPrefix = prefix(ctx.SLASH_CLOSE());
                        advanceCursor(ctx.SLASH_CLOSE().getSymbol().getStopIndex() + 1);
                    } else if (ctx.voidClose() != null) {
                        // HTML void element written without a self-closing slash, e.g. <br>.
                        // It has no content and no closing tag, but prints with a bare '>'.
                        beforeTagDelimiterPrefix = ctx.CLOSE(0) == null ? "" : prefix(ctx.CLOSE(0));
                        if (ctx.CLOSE(0) != null) {
                            advanceCursor(ctx.CLOSE(0).getSymbol().getStopIndex() + 1);
                        }
                        markers = markers.add(new HtmlVoidElement(randomId()));
                    } else {
                        beforeTagDelimiterPrefix = ctx.CLOSE(0) == null ? "" : prefix(ctx.CLOSE(0));
                        if (ctx.CLOSE(0) != null) {
                            advanceCursor(ctx.CLOSE(0).getSymbol().getStopIndex() + 1);
                        }

                        content = ctx.content().stream()
                                .map(this::visit)
                                .map(Content.class::cast)
                                .collect(toList());

                        recordUnbalancedTag(name, c);

                        if (ctx.OPEN(1) != null && HtmlXmlLexer.isVirtual(ctx.OPEN(1).getSymbol())) {
                            // HTML allows the end tag to be left off, which the lexer supplied without any width
                            markers = markers.add(new HtmlImpliedClose(randomId()));
                            content = withoutTrailingWhitespace(content, ctx.OPEN(1).getSymbol().getStartIndex());
                        } else
                        // ANTLR may synthesize missing closing-tag tokens during error recovery
                        // on malformed input; tolerate any combination of null OPEN/Name/CLOSE.
                        if (ctx.OPEN(1) != null || ctx.Name(1) != null || ctx.CLOSE(1) != null) {
                            String closeTagPrefix = ctx.OPEN(1) == null ? "" : prefix(ctx.OPEN(1));
                            advanceCursor(codePointCursor + 2);

                            String closeName = ctx.Name(1) == null ? "" :
                                    convert(ctx.Name(1), (n, p) -> n.getText());
                            String afterCloseName = ctx.CLOSE(1) == null ? "" : prefix(ctx.CLOSE(1));

                            closeTag = new Xml.Tag.Closing(
                                    randomId(),
                                    closeTagPrefix,
                                    Markers.EMPTY,
                                    closeName,
                                    afterCloseName
                            );
                            advanceCursor(codePointCursor + 1);
                        }
                    }

                    requireWellFormedAttribute(isXmlWhitespace(beforeTagDelimiterPrefix), c);

                    return new Xml.Tag(randomId(), prefix, markers, name, attributes,
                            content, closeTag, beforeTagDelimiterPrefix);
                }
        );
    }

    /// Leaves the whitespace at the end of an element whose end tag was left off to be the prefix of whatever follows
    /// the element, as it is when the end tag is there.
    private List<Content> withoutTrailingWhitespace(List<Content> content, int end) {
        if (content.isEmpty() || !(content.get(content.size() - 1) instanceof Xml.CharData)) {
            return content;
        }
        Xml.CharData last = (Xml.CharData) content.get(content.size() - 1);
        if (last.isCdata()) {
            return content;
        }
        String trailing = last.getText().isEmpty() ? last.getPrefix() + last.getAfterText() : last.getAfterText();
        if (trailing.isEmpty()) {
            return content;
        }
        int start = end - trailing.length();
        cursor = source.offsetByCodePoints(cursor, start - codePointCursor);
        codePointCursor = start;
        List<Content> withoutTrailing = new ArrayList<>(content.subList(0, content.size() - 1));
        if (!last.getText().isEmpty()) {
            withoutTrailing.add(last.withAfterText(""));
        }
        return withoutTrailing;
    }

    /// Note an element whose closing tag is missing or names another element. The grammar does not compare the
    /// two names, so `<a><b></a>` would otherwise close `<b>` with `</a>` and shift every enclosing close tag by
    /// one level, leaving ANTLR to recover at end of input by discarding the outermost element's content.
    ///
    /// HTML and JSP tolerate a mismatch as long as every element still gets a closing tag, since misnested inline
    /// markup like `<b><i>x</b></i>` and scriptlet-conditional tags round-trip exactly; only once an element is left
    /// unclosed is the first mismatch reported, as the likely cause of the shift.
    private void recordUnbalancedTag(String name, XMLParser.ElementContext ctx) {
        Token open = ctx.getStart();
        if (ctx.OPEN(1) != null && HtmlXmlLexer.isVirtual(ctx.OPEN(1).getSymbol())) {
            return;
        }
        if (!isSourceToken(ctx.OPEN(1)) || !isSourceToken(ctx.SLASH()) ||
            !isSourceToken(ctx.Name(1)) || !isSourceToken(ctx.CLOSE(1))) {
            unclosedElement = true;
            if (unbalancedTag != null) {
                return;
            }
            unbalancedTag = new IllegalStateException(String.format(
                    "Unclosed element <%s> in %s opened at line %d, column %d.",
                    name, path, open.getLine(), open.getCharPositionInLine() + 1));
            return;
        }
        String closeName = ctx.Name(1).getText();
        if (unbalancedTag == null && (htmlMode ? !closeName.equalsIgnoreCase(name) : !closeName.equals(name))) {
            Token close = ctx.OPEN(1).getSymbol();
            unbalancedTag = new IllegalStateException(String.format(
                    "Mismatched closing tag </%s> at line %d, column %d for <%s> opened at line %d, column %d in %s.",
                    closeName, close.getLine(), close.getCharPositionInLine() + 1,
                    name, open.getLine(), open.getCharPositionInLine() + 1, path));
        }
    }

    @Override
    public Xml.Attribute visitAttribute(XMLParser.AttributeContext ctx) {
        return convert(ctx, (c, prefix) -> {
            boolean booleanAttribute = htmlMode && isSourceToken(c.Name()) && c.EQUALS() == null && c.STRING() == null;
            requireWellFormedAttribute(isXmlWhitespace(prefix) && isSourceToken(c.Name()) &&
                                       (booleanAttribute ||
                                        (isSourceToken(c.EQUALS()) && isSourceToken(c.STRING()))), c);

            Xml.Ident key = convert(c.Name(), (t, p) -> new Xml.Ident(randomId(), p, Markers.EMPTY, t.getText()));

            if (booleanAttribute) {
                Xml.Attribute.Value value = new Xml.Attribute.Value(randomId(), "", Markers.EMPTY,
                        Xml.Attribute.Value.Quote.Double, "true");
                return new Xml.Attribute(randomId(), prefix,
                        Markers.build(singletonList(new ImplicitTrue(randomId()))), key, "", value);
            }

            String beforeEquals = convert(c.EQUALS(), (e, p) -> p);

            Xml.Attribute.Value value = convert(c.STRING(), (v, p) -> {
                String text = v.getText();
                if (htmlMode && !text.startsWith("'") && !text.startsWith("\"")) {
                    return new Xml.Attribute.Value(randomId(), p, Markers.EMPTY, Xml.Attribute.Value.Quote.None, text);
                }
                return new Xml.Attribute.Value(
                        randomId(),
                        p,
                        Markers.EMPTY,
                        text.startsWith("'") ? Xml.Attribute.Value.Quote.Single : Xml.Attribute.Value.Quote.Double,
                        text.substring(1, text.length() - 1)
                );
            });

            requireWellFormedAttribute(isXmlWhitespace(beforeEquals) && isXmlWhitespace(value.getPrefix()), c);

            return new Xml.Attribute(randomId(), prefix, Markers.EMPTY, key, beforeEquals, value);
        });
    }

    /// Whether text is XML `S`, the only thing that may separate a tag's name, attributes and delimiter.
    /// Stricter than `StringUtils.isBlank`, which accepts characters the `INSIDE`-mode lexer never skips.
    private boolean isXmlWhitespace(String text) {
        return StringUtils.indexOfNonWhitespace(text) == -1;
    }

    /// Whether a node is a token from the source, rather than one ANTLR error recovery
    /// synthesized (an [ErrorNode]) or left out altogether.
    private boolean isSourceToken(@Nullable TerminalNode node) {
        return node != null && !(node instanceof ErrorNode);
    }

    /// Reject an attribute ANTLR only produced by recovering from malformed markup. Such a tree can still
    /// reprint byte-for-byte — the dropped source survives in a prefix — so `requirePrintEqualsInput` misses it.
    private void requireWellFormedAttribute(boolean wellFormed, ParserRuleContext ctx) {
        if (!wellFormed) {
            Token start = ctx.getStart();
            throw new IllegalStateException(String.format(
                    "Malformed attribute in %s at line %d, column %d. The markup here is not a well-formed " +
                    "name=\"value\" attribute; common causes are a literal '\"' inside a double-quoted value, which " +
                    "XML 1.0 section 2.3 does not permit (write it as &quot; or delimit the value with single " +
                    "quotes), an unquoted value, or an HTML-style attribute written without a value.",
                    path, start.getLine(), start.getCharPositionInLine() + 1));
        }
    }

    @Override
    public Xml.DocTypeDecl visitDoctypedecl(XMLParser.DoctypedeclContext ctx) {
        return convert(ctx, (c, prefix) -> {
            skip(c.DOCTYPE());
            Xml.Ident name = convert(c.Name(), (n, p) -> new Xml.Ident(randomId(), p, Markers.EMPTY, n.getText()));
            Xml.Ident externalId = null;
            List<Xml.Ident> internalSubset = null;
            if (!c.externalid().getStart().equals(c.DTD_CLOSE().getSymbol())) {
                if (c.externalid().Name() != null) {
                    externalId = convert(c.externalid(),
                            (n, p) -> new Xml.Ident(randomId(), p, Markers.EMPTY, n.Name().getText()));
                }
                internalSubset = c.STRING().stream()
                        .map(s -> convert(s, (attr, p) -> new Xml.Ident(randomId(), p, Markers.EMPTY, attr.getText())))
                        .collect(toList());
            }

            Xml.DocTypeDecl.ExternalSubsets externalSubsets = null;
            if (c.intsubset() != null) {
                String subsetPrefix = prefix(c.DTD_SUBSET_OPEN());
                advanceCursor(c.DTD_SUBSET_OPEN().getSymbol().getStopIndex() + 1);

                List<Xml.Element> elements = new ArrayList<>();
                List<ParseTree> children = c.intsubset().children;
                for (int i = 0; i < children.size(); i++) {
                    ParserRuleContext element = (ParserRuleContext) children.get(i);
                    // Markup declarations are not fully implemented.
                    // Use the original source text to preserve whitespace between tokens.
                    Xml.Ident ident = convert(element, (n, p) -> {
                        int startIdx = n.getStart().getStartIndex();
                        int stopIdx = n.getStop().getStopIndex();
                        String text = source.substring(startIdx, stopIdx + 1);
                        return new Xml.Ident(randomId(), p, Markers.EMPTY, text);
                    });

                    String beforeElementTag = "";
                    if (i == children.size() - 1) {
                        beforeElementTag = prefix(c.DTD_SUBSET_CLOSE());
                        advanceCursor(c.DTD_SUBSET_CLOSE().getSymbol().getStopIndex() + 1);
                    }

                    elements.add(
                            new Xml.Element(
                                    randomId(),
                                    prefix(element),
                                    Markers.EMPTY,
                                    singletonList(ident),
                                    beforeElementTag));
                }
                externalSubsets = new Xml.DocTypeDecl.ExternalSubsets(randomId(), subsetPrefix, Markers.EMPTY, elements);
            }

            String beforeTagDelimiterPrefix = prefix(c.DTD_CLOSE());
            return new Xml.DocTypeDecl(randomId(),
                    prefix,
                    Markers.EMPTY,
                    name,
                    ctx.DOCTYPE().getText(),
                    externalId,
                    internalSubset == null ? emptyList() : internalSubset,
                    externalSubsets,
                    beforeTagDelimiterPrefix);
        });
    }

    private String prefix(ParserRuleContext ctx) {
        return prefix(ctx.getStart());
    }

    private String prefix(@Nullable TerminalNode terminalNode) {
        return terminalNode == null ? "" : prefix(terminalNode.getSymbol());
    }

    private String prefix(Token token) {
        int start = token.getStartIndex();
        if (start < codePointCursor) {
            return "";
        }
        int oldCursor = cursor;
        advanceCursor(start);
        return source.substring(oldCursor, cursor);
    }


    /**
     *  Advance both the cursor and the code point cursor.
     *  Clamps to the end of source if a synthesized token (from ANTLR error recovery
     *  on malformed input) would advance past the end of the source string.
     */
    @SuppressWarnings("UnusedReturnValue")
    private int advanceCursor(int newCodePointIndex) {
        if (newCodePointIndex <= codePointCursor) {
            return cursor;
        }
        try {
            cursor = source.offsetByCodePoints(cursor, newCodePointIndex - codePointCursor);
            codePointCursor = newCodePointIndex;
        } catch (IndexOutOfBoundsException e) {
            int reachableCodePoints = source.codePointCount(cursor, source.length());
            cursor = source.length();
            codePointCursor += reachableCodePoints;
        }
        return cursor;
    }

    private <C extends ParserRuleContext, T> @Nullable T convert(C ctx, BiFunction<C, String, T> conversion) {
        if (ctx == null) {
            return null;
        }

        T t = conversion.apply(ctx, prefix(ctx));
        if (ctx.getStop() != null && !HtmlXmlLexer.isVirtual(ctx.getStop())) {
            advanceCursor(ctx.getStop().getStopIndex() + 1);
        }

        return t;
    }

    private <T> T convert(TerminalNode node, BiFunction<TerminalNode, String, T> conversion) {
        T t = conversion.apply(node, prefix(node));
        advanceCursor(node.getSymbol().getStopIndex() + 1);
        return t;
    }

    private void skip(TerminalNode node) {
        advanceCursor(node.getSymbol().getStopIndex() + 1);
    }
}
