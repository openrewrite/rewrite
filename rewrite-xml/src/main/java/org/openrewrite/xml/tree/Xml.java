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
package org.openrewrite.xml.tree;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;
import lombok.experimental.FieldDefaults;
import lombok.experimental.NonFinal;
import org.apache.commons.text.StringEscapeUtils;
import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.internal.CommentService;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.internal.ToBeRemoved;
import org.openrewrite.internal.TreeShapeValidationService;
import org.openrewrite.internal.WhitespaceValidationService;
import org.openrewrite.marker.Markers;
import org.openrewrite.xml.XmlParser;
import org.openrewrite.xml.XmlVisitor;
import org.openrewrite.xml.internal.WithPrefix;
import org.openrewrite.xml.internal.XmlPrinter;
import org.openrewrite.xml.internal.XmlTreeShapeValidationService;
import org.openrewrite.xml.internal.XmlWhitespaceValidationService;
import org.openrewrite.xml.marker.HtmlImpliedClose;
import org.openrewrite.xml.marker.ImplicitTrue;
import org.openrewrite.xml.service.XmlCommentService;

import java.lang.ref.SoftReference;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;

/**
 * The XML <a href="https://www.w3.org/TR/xml11/#syntax">spec</a>.
 */
public interface Xml extends Tree {

    @SuppressWarnings("unchecked")
    @Override
    default <R extends Tree, P> R accept(TreeVisitor<R, P> v, P p) {
        //noinspection DataFlowIssue
        return (R) acceptXml(v.adapt(XmlVisitor.class), p);
    }

    default <P> @Nullable Xml acceptXml(XmlVisitor<P> v, P p) {
        return v.defaultValue(this, p);
    }

    @Override
    default <P> boolean isAcceptable(TreeVisitor<?, P> v, P p) {
        return v.isAdaptableTo(XmlVisitor.class);
    }

    String getPrefix();

    Xml withPrefix(String prefix);

    /**
     * @param prefix The new prefix
     * @return An XML AST with the new prefix set, even if the old and new prefix pass a
     * string equality check. The receiver is unchanged if the old and new prefix pass a
     * referential equality check.
     */
    Xml withPrefixUnsafe(String prefix);

    @Getter
    @FieldDefaults(makeFinal = true, level = AccessLevel.PRIVATE)
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @AllArgsConstructor(access = AccessLevel.PRIVATE)
    class Document implements Xml, SourceFileWithReferences {
        @With
        @EqualsAndHashCode.Include
        UUID id;

        @With
        Path sourcePath;

        @With
        String prefixUnsafe;

        @Override
        public Document withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        @Nullable // for backwards compatibility
        @With(AccessLevel.PRIVATE)
        String charsetName;

        @With
        boolean charsetBomMarked;

        @With
        @Nullable
        Checksum checksum;

        @With
        @Nullable
        FileAttributes fileAttributes;

        @Override
        public Charset getCharset() {
            return charsetName == null ? StandardCharsets.UTF_8 : Charset.forName(charsetName);
        }

        @SuppressWarnings("unchecked")
        @Override
        public Xml.Document withCharset(Charset charset) {
            return withCharsetName(charset.name());
        }

        @With
        Prolog prolog;

        /// The top-level content when it is a single tag, as in every XML document, and otherwise `null`. Keeping
        /// that tag where documents always kept their root lets a serialized XML document be read by versions from
        /// before [#roots], and lets this version read theirs.
        @Nullable
        Tag root;

        /// The top-level content when it is not a single tag, and otherwise `null`. See [#getRoots()], which reads
        /// both fields as they are, because some LST readers set fields without calling the constructor.
        @Nullable
        List<Content> roots;

        String eof;

        @JsonCreator
        public Document(UUID id, Path sourcePath, String prefixUnsafe, Markers markers, @Nullable String charsetName,
                        boolean charsetBomMarked, @Nullable Checksum checksum, @Nullable FileAttributes fileAttributes,
                        Prolog prolog, @Nullable Tag root, @Nullable List<Content> roots, String eof) {
            this.id = id;
            this.sourcePath = sourcePath;
            this.prefixUnsafe = prefixUnsafe;
            this.markers = markers;
            this.charsetName = charsetName;
            this.charsetBomMarked = charsetBomMarked;
            this.checksum = checksum;
            this.fileAttributes = fileAttributes;
            List<Content> topLevel = roots != null && !roots.isEmpty() ? roots :
                    root == null ? emptyList() : singletonList(root);
            List<?> misc = prolog == null ? emptyList() : prolog.misc;
            int liftFrom = firstLiftedFromProlog(sourcePath, misc);
            if (prolog != null && (liftFrom < misc.size() || !prolog.jspDirectives.isEmpty())) {
                List<Content> lifted = new ArrayList<>(misc.size() - liftFrom + prolog.jspDirectives.size() +
                                                       topLevel.size());
                for (Object m : misc.subList(liftFrom, misc.size())) {
                    lifted.add((Content) m);
                }
                lifted.addAll(prolog.jspDirectives);
                lifted.addAll(topLevel);
                topLevel = lifted;
                prolog = new Prolog(prolog.id, prolog.prefixUnsafe, prolog.markers, prolog.xmlDecl,
                        new ArrayList<>(prolog.misc.subList(0, liftFrom)), emptyList());
            }
            this.prolog = prolog;
            this.root = topLevel.size() == 1 && topLevel.get(0) instanceof Tag ? (Tag) topLevel.get(0) : null;
            this.roots = this.root == null ? topLevel : null;
            this.eof = eof;
        }

        /// An LST serialized by an earlier version may hold in its prolog what is now top-level content: before
        /// 8.131, JSP directives in `Prolog.jspDirectives`, and in 8.131 and 8.132, JSP directives, scriptlets and
        /// expressions in [Prolog#getMisc()]. These move to the front of [#roots]. In an HTML or JSP page the rest
        /// of the prolog after its XML declaration moves with them, as the parser keeps it there too.
        private static int firstLiftedFromProlog(@Nullable Path sourcePath, List<?> misc) {
            if (misc.isEmpty() || sourcePath != null && XmlParser.isHtml(sourcePath)) {
                return 0;
            }
            return firstJspElement(misc);
        }

        @ToBeRemoved(after = "2027-03-18", reason = "Only LSTs serialized in 8.131 and 8.132 hold JSP elements in " +
                                                    "`Prolog.misc`; an XML document then lifts nothing from its prolog")
        private static int firstJspElement(List<?> misc) {
            for (int i = 0; i < misc.size(); i++) {
                if (!(misc.get(i) instanceof Misc)) {
                    return i;
                }
            }
            return misc.size();
        }

        public Document(UUID id, Path sourcePath, String prefixUnsafe, Markers markers, @Nullable String charsetName,
                        boolean charsetBomMarked, @Nullable Checksum checksum, @Nullable FileAttributes fileAttributes,
                        Prolog prolog, @Nullable Tag root, String eof) {
            this(id, sourcePath, prefixUnsafe, markers, charsetName, charsetBomMarked, checksum, fileAttributes,
                    prolog, null, root == null ? emptyList() : singletonList(root), eof);
        }

        /// The top-level content after the prolog, in source order. An XML document has its single root element
        /// here. An HTML or JSP page has everything after its XML declaration here, up to the whitespace that ends
        /// it: its DOCTYPE, comments, JSP elements, text and any number of top-level elements.
        public List<Content> getRoots() {
            if (roots == null || roots.isEmpty()) {
                return root == null ? emptyList() : singletonList(root);
            }
            return roots;
        }

        public Document withRoots(List<Content> roots) {
            List<Content> current = getRoots();
            if (current.size() == roots.size()) {
                boolean same = true;
                for (int i = 0; same && i < roots.size(); i++) {
                    same = current.get(i) == roots.get(i);
                }
                if (same) {
                    return this;
                }
            }
            return new Document(id, sourcePath, prefixUnsafe, markers, charsetName, charsetBomMarked, checksum,
                    fileAttributes, prolog, null, roots, eof);
        }

        /// The first top-level element, which in an XML document is its only one.
        public Tag getRoot() {
            if (roots == null || roots.isEmpty()) {
                //noinspection DataFlowIssue
                return root;
            }
            for (Content content : roots) {
                if (content instanceof Tag) {
                    return (Tag) content;
                }
            }
            //noinspection DataFlowIssue
            return null;
        }

        /// Replaces the first top-level element, or removes it when `root` is `null`. A document without any
        /// top-level element gets `root` as its last.
        public Document withRoot(@Nullable Tag root) {
            Tag current = getRoot();
            if (current == root) {
                return this;
            }
            if (current == null) {
                return withRoots(ListUtils.concat(getRoots(), root));
            }
            return withRoots(ListUtils.map(getRoots(), content -> content == current ? root : content));
        }

        public Document withEof(String eof) {
            if (this.eof.equals(eof)) {
                return this;
            }
            return new Document(id, sourcePath, prefixUnsafe, markers, charsetName, charsetBomMarked, checksum,
                    fileAttributes, prolog, root, roots, eof);
        }

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitDocument(this, p);
        }

        @Override
        public <P> TreeVisitor<?, PrintOutputCapture<P>> printer(Cursor cursor) {
            return new XmlPrinter<>();
        }

        @SuppressWarnings("unchecked")
        @Override
        public <S, T extends S> T service(Class<S> service) {
            if (WhitespaceValidationService.class.getName().equals(service.getName())) {
                return (T) new XmlWhitespaceValidationService();
            } else if (CommentService.class.getName().equals(service.getName())) {
                return (T) new XmlCommentService();
            } else if (TreeShapeValidationService.class.getName().equals(service.getName())) {
                return (T) new XmlTreeShapeValidationService();
            }
            return SourceFileWithReferences.super.service(service);
        }

        @Nullable
        @NonFinal
        transient SoftReference<References> references;

        @Override
        public References getReferences() {
            this.references = build(this.references);
            return Objects.requireNonNull(this.references.get());
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Prolog implements Xml {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public Prolog withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;

        @Nullable
        XmlDecl xmlDecl;

        /// The comments, processing instructions and DOCTYPE before the root element, in source order. An HTML or
        /// JSP page keeps these among [Document#getRoots()] instead, with the rest of what follows its XML
        /// declaration.
        List<Misc> misc;

        /// Always empty in a [Document]. Directives in an LST serialized before 8.131 are kept here only until the
        /// document they belong to moves them to its [Document#getRoots()].
        @Getter(AccessLevel.NONE)
        @With(AccessLevel.NONE)
        @Deprecated
        @ToBeRemoved(after = "2027-05-29", reason = "JSP directives are kept in `Document.roots`; LST serialization " +
                                                    "formats must retire the field's id when it goes")
        List<JspDirective> jspDirectives;

        public Prolog(UUID id, String prefixUnsafe, Markers markers, @Nullable XmlDecl xmlDecl, List<Misc> misc,
                      @Nullable List<JspDirective> jspDirectives) {
            this.id = id;
            this.prefixUnsafe = prefixUnsafe;
            this.markers = markers;
            this.xmlDecl = xmlDecl;
            this.misc = misc;
            this.jspDirectives = jspDirectives == null ? emptyList() : jspDirectives;
        }

        /// Reads `misc` loosely, as an LST serialized in 8.131 or 8.132 holds JSP elements there, which its
        /// [Document] moves to its [Document#getRoots()].
        @JsonCreator
        @ToBeRemoved(after = "2027-03-18", reason = "Only LSTs serialized in 8.131 and 8.132 hold JSP elements in " +
                                                    "`misc`; the constructor becomes the `@JsonCreator` again")
        @SuppressWarnings("unchecked")
        private static Prolog fromLst(UUID id, String prefixUnsafe, Markers markers, @Nullable XmlDecl xmlDecl,
                                      List<? extends Xml> misc, @Nullable List<JspDirective> jspDirectives) {
            return new Prolog(id, prefixUnsafe, markers, xmlDecl, (List<Misc>) misc, jspDirectives);
        }

        /// Always empty, as an HTML or JSP page keeps its JSP directives among [Document#getRoots()]. Filter those
        /// instead, or override [XmlVisitor#visitJspDirective], which visits directives wherever they are.
        @Deprecated
        @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
        public List<JspDirective> getJspDirectives() {
            return emptyList();
        }

        /// Returns this prolog unchanged, as it holds no JSP directives. Override [XmlVisitor#visitJspDirective]
        /// instead, or add directives with [Document#withRoots(List)].
        @Deprecated
        public Prolog withJspDirectives(List<JspDirective> jspDirectives) {
            return this;
        }

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitProlog(this, p);
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class XmlDecl implements Xml, Misc {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public XmlDecl withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        String name;
        List<Attribute> attributes;

        /**
         * Space before '&gt;'
         */
        String beforeTagDelimiterPrefix;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitXmlDecl(this, p);
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class ProcessingInstruction implements Xml, Content, Misc {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public ProcessingInstruction withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        String name;

        /**
         * The instruction's data, which the XML specification makes optional: {@code <?target?>}
         * carries a target but no data, so this is {@code null}.
         */
        @Nullable
        CharData processingInstructions;

        /**
         * Space before '&gt;'
         */
        String beforeTagDelimiterPrefix;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitProcessingInstruction(this, p);
        }
    }

    @SuppressWarnings("unused")
    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class Tag implements Xml, Content {
        @EqualsAndHashCode.Include
        @With
        UUID id;

        @With
        String prefixUnsafe;

        @Override
        public Tag withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        /**
         * XML does not allow space between the '&lt;' and tag name.
         */
        String name;

        public static Xml.Tag build(@Language("xml") String tagSource) {
            return new XmlParser().parse(tagSource)
                    .findFirst()
                    .map(Xml.Document.class::cast)
                    .orElseThrow(() -> new IllegalArgumentException("Could not parse as XML"))
                    .getRoot();
        }

        public Tag withName(String name) {
            if (!name.equals(name.trim())) {
                throw new IllegalArgumentException("Tag name must not contain leading or trailing whitespace");
            }
            if (this.name.equals(name)) {
                return this;
            }
            if (closing == null && content != null && !this.name.equalsIgnoreCase(name) &&
                markers.findFirst(HtmlImpliedClose.class).isPresent()) {
                // HTML lets the end tag be left off for the old element, which need not hold for the new one
                return new Tag(id, prefixUnsafe, markers.removeByType(HtmlImpliedClose.class), name, attributes, content,
                        new Closing(randomId(), "", Markers.EMPTY, name, ""), beforeTagDelimiterPrefix);
            }
            return new Tag(id, prefixUnsafe, markers, name, attributes, content,
                    closing == null ? null : closing.withName(name),
                    beforeTagDelimiterPrefix);
        }

        public Tag withValue(String value) {
            if (content != null && content.size() == 1 && content.get(0) instanceof CharData &&
                ((CharData) content.get(0)).getText().equals(value)) {
                return this;
            }
            CharData charData;
            if (content != null && !content.isEmpty() && content.get(0) instanceof CharData) {
                charData = ((CharData) content.get(0)).withText(value);
            } else {
                charData = new CharData(randomId(), "", Markers.EMPTY,
                        false, value, "");
            }
            return withContent(singletonList(charData));
        }

        @With
        List<Attribute> attributes;

        @Nullable
        List<? extends Content> content;

        public Optional<Tag> getChild(String name) {
            return content == null ? Optional.empty() : content.stream()
                    .filter(Xml.Tag.class::isInstance)
                    .map(Tag.class::cast)
                    .filter(t -> t.getName().equals(name))
                    .findAny();
        }

        public List<Tag> getChildren(String name) {
            return content == null ? emptyList() : content.stream()
                    .filter(Xml.Tag.class::isInstance)
                    .map(Tag.class::cast)
                    .filter(t -> t.getName().equals(name))
                    .collect(toList());
        }

        public List<Tag> getChildren() {
            return content == null ? emptyList() : content.stream()
                    .filter(Xml.Tag.class::isInstance)
                    .map(Tag.class::cast)
                    .collect(toList());
        }

        /**
         * Locate a child tag with the given name and set its text value.
         *
         * @param childName The child tag to locate. This assumes there is one and only one.
         * @param text      The text value to set.
         * @return This tag.
         */
        @SuppressWarnings("unchecked")
        public Xml.Tag withChildValue(String childName, String text) {
            return getChild(childName)
                    .map(tag -> this.withContent(ListUtils.map((List<Content>) content,
                            c -> c == tag ? ((Tag) c).withValue(text) : c)))
                    .orElse(this);
        }

        /**
         * @return If this tag's content is only character data, consider it the value.
         */
        public Optional<String> getValue() {
            if (content == null) {
                return Optional.empty();
            }
            if (content.size() == 1 && content.get(0) instanceof Xml.CharData) {
                return Optional.of(((CharData) content.get(0)).getText());
            }
            if (content.stream().allMatch(Xml.CharData.class::isInstance)) {
                return Optional.of(content.stream()
                        .map(c -> ((CharData) c).getText())
                        .map(StringEscapeUtils::unescapeXml)
                        .collect(joining()));
            }
            return Optional.empty();
        }

        /**
         * A shortcut for {@link #getChild(String)} and {@link #getValue()}.
         *
         * @param name The name of the child element to look for.
         * @return The character data of the first child element matching the provided name, if any.
         */
        public Optional<String> getChildValue(String name) {
            return getChild(name).flatMap(Tag::getValue);
        }

        public Optional<Tag> getSibling(String name, Cursor cursor) {
            if (cursor.getParent() == null) {
                return Optional.empty();
            }
            Xml.Tag parent = cursor.getParent().getValue();
            return parent.getChild(name);
        }

        public Tag withContent(@Nullable List<? extends Content> content) {
            if (this.content == content) {
                return this;
            }

            Tag tag = new Tag(id, prefixUnsafe, markers, name, attributes, content, closing,
                    beforeTagDelimiterPrefix);

            if (closing == null && !markers.findFirst(HtmlImpliedClose.class).isPresent()) {
                if (content != null && !content.isEmpty()) {
                    // TODO test this
                    String indentedClosingTagPrefix = prefixUnsafe.substring(Math.max(0, prefixUnsafe.lastIndexOf('\n')));

                    if (content.get(0) instanceof CharData) {
                        return tag.withClosing(new Closing(randomId(),
                                content.get(0).getPrefix().contains("\n") ?
                                        indentedClosingTagPrefix : "",
                                Markers.EMPTY,
                                name, ""));
                    } else {
                        return tag.withClosing(new Closing(randomId(),
                                indentedClosingTagPrefix, Markers.EMPTY,
                                name, ""));
                    }
                }
            }

            return tag;
        }

        @With
        @Nullable
        Closing closing;

        /**
         * Space before '&gt;' or '/&gt;'
         */
        @With
        String beforeTagDelimiterPrefix;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitTag(this, p);
        }

        @Override
        public String toString() {
            return "<" + name + attributes.stream().map(a -> " " + a.getKey().getName() + "=\"" + a.getValueAsString() + "\"")
                    .collect(joining("")) + ">";
        }

        @Value
        @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
        @With
        public static class Closing implements Xml {
            @EqualsAndHashCode.Include
            UUID id;

            String prefixUnsafe;

            @Override
            public Closing withPrefix(String prefix) {
                return WithPrefix.onlyIfNotEqual(this, prefix);
            }

            @Override
            public String getPrefix() {
                return prefixUnsafe;
            }

            Markers markers;
            String name;

            /**
             * Space before '&gt;'
             */
            String beforeTagDelimiterPrefix;

            @Override
            public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
                return v.visitTagClosing(this, p);
            }

            @Override
            public String toString() {
                return "</" + name + ">";
            }
        }
    }

    @lombok.Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Attribute implements Xml {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public Attribute withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        Ident key;
        String beforeEquals;
        Value value;

        public Attribute withValue(Value value) {
            if (this.value == value) {
                return this;
            }
            Markers m = markers != null && (value == null || !"true".equals(value.getValue())) ?
                    markers.removeByType(ImplicitTrue.class) : markers;
            return new Attribute(id, prefixUnsafe, m, key, beforeEquals, value);
        }

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitAttribute(this, p);
        }

        @lombok.Value
        @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
        @With
        public static class Value implements Xml {
            public enum Quote {
                Double, Single,
                /// An HTML attribute value written without quotes, such as the `main` in `<div class=main>`.
                None
            }

            private static final Pattern UNQUOTABLE = Pattern.compile("[^\"'=< \t\n\r\f>][^ \t\n\r\f>]*");

            @EqualsAndHashCode.Include
            UUID id;

            String prefixUnsafe;

            @Override
            public Value withPrefix(String prefix) {
                return WithPrefix.onlyIfNotEqual(this, prefix);
            }

            @Override
            public String getPrefix() {
                return prefixUnsafe;
            }

            Markers markers;
            Quote quote;
            String value;

            /// Sets the value, quoting a value written without quotes once it no longer reads back the same that way.
            public Value withValue(String value) {
                if (Objects.equals(this.value, value)) {
                    return this;
                }
                Quote q = quote == Quote.None && value != null && !UNQUOTABLE.matcher(value).matches() ?
                        Quote.Double : quote;
                return new Value(id, prefixUnsafe, markers, q, value);
            }

            @Override
            public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
                return v.visitAttributeValue(this, p);
            }
        }

        public String getKeyAsString() {
            return key.getName();
        }

        public String getValueAsString() {
            return value.getValue();
        }

        @Override
        public String toString() {
            return getKeyAsString() + "=" + getValueAsString();
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class CharData implements Xml, Content {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public CharData withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        boolean cdata;
        String text;
        String afterText;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitCharData(this, p);
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("text = \"").append(text).append("\"");
            if (StringUtils.isNotEmpty(afterText)) {
                sb.append(" afterText = \"").append(afterText).append("\"");
            }
            return sb.toString();
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Comment implements Xml, Content, Misc {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public Comment withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        String text;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitComment(this, p);
        }

        @Override
        public String toString() {
            return "<!--" + text + "-->";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @AllArgsConstructor(onConstructor_ = {@JsonCreator})
    @With
    class DocTypeDecl implements Xml, Content, Misc {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public DocTypeDecl withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        Ident name;
        String documentDeclaration;

        // Override lombok default getter to avoid backwards compatibility problems with old LSTs
        public String getDocumentDeclaration() {
            //noinspection ConstantValue
            if (documentDeclaration == null) {
                return "DOCTYPE";
            }
            return documentDeclaration;
        }

        @Nullable
        Ident externalId;

        List<Ident> internalSubset;

        @Nullable
        ExternalSubsets externalSubsets;

        /**
         * Space before '&gt;'.
         */
        String beforeTagDelimiterPrefix;

        public DocTypeDecl(UUID id, String prefix, Markers markers, Ident name, Ident externalId, List<Ident> internalSubset, ExternalSubsets externalSubsets, String beforeTagDelimiterPrefix) {
            this(id,
                    prefix,
                    markers,
                    name,
                    "DOCTYPE",
                    externalId,
                    internalSubset,
                    externalSubsets,
                    beforeTagDelimiterPrefix);
        }

        @Value
        @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
        @With
        public static class ExternalSubsets implements Xml {
            @EqualsAndHashCode.Include
            UUID id;

            String prefixUnsafe;

            @Override
            public ExternalSubsets withPrefix(String prefix) {
                return WithPrefix.onlyIfNotEqual(this, prefix);
            }

            @Override
            public String getPrefix() {
                return prefixUnsafe;
            }

            Markers markers;
            List<Element> elements;

            @Override
            public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
                return v.visitDocTypeDeclExternalSubsets(this, p);
            }

        }

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitDocTypeDecl(this, p);
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Element implements Xml {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public Element withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        List<Ident> subset;

        /**
         * Space before '&gt;'
         */
        String beforeTagDelimiterPrefix;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitElement(this, p);
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @With
    class Ident implements Xml {
        @EqualsAndHashCode.Include
        UUID id;

        String prefixUnsafe;

        @Override
        public Ident withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        Markers markers;
        String name;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitIdent(this, p);
        }

        @Override
        public String toString() {
            return "Ident{" + name + "}";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class JspDirective implements Xml, Content {
        @EqualsAndHashCode.Include
        @With
        UUID id;

        @With
        String prefixUnsafe;

        @Override
        public JspDirective withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        @With
        String beforeTypePrefix;

        String type;

        public JspDirective withType(String type) {
            if (type.equals(this.type)) {
                return this;
            }
            return new JspDirective(id, prefixUnsafe, markers, beforeTypePrefix, type, attributes,
                    beforeDirectiveEndPrefix);
        }

        @With
        List<Attribute> attributes;

        /**
         * Space before '%&gt;'
         */
        @With
        String beforeDirectiveEndPrefix;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitJspDirective(this, p);
        }

        @Override
        public String toString() {
            return "<%@ " + type + attributes.stream().map(a -> " " + a.getKey().getName() + "=\"" + a.getValueAsString() + "\"")
                    .collect(joining("")) + "%>";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class JspScriptlet implements Xml, Content {
        @EqualsAndHashCode.Include
        @With
        UUID id;

        @With
        String prefixUnsafe;

        @Override
        public JspScriptlet withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        @With
        String content;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitJspScriptlet(this, p);
        }

        @Override
        public String toString() {
            return "<% " + content + " %>";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class JspExpression implements Xml, Content {
        @EqualsAndHashCode.Include
        @With
        UUID id;

        @With
        String prefixUnsafe;

        @Override
        public JspExpression withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        @With
        String content;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitJspExpression(this, p);
        }

        @Override
        public String toString() {
            return "<%= " + content + " %>";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class JspDeclaration implements Xml, Content, Misc {
        @EqualsAndHashCode.Include
        @With
        UUID id;

        @With
        String prefixUnsafe;

        @Override
        public JspDeclaration withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        @With
        String content;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitJspDeclaration(this, p);
        }

        @Override
        public String toString() {
            return "<%! " + content + " %>";
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    class JspComment implements Xml, Content, Misc {
        @EqualsAndHashCode.Include
        @With
        UUID id;

        @With
        String prefixUnsafe;

        @Override
        public JspComment withPrefix(String prefix) {
            return WithPrefix.onlyIfNotEqual(this, prefix);
        }

        @Override
        public String getPrefix() {
            return prefixUnsafe;
        }

        @With
        Markers markers;

        @With
        String content;

        @Override
        public <P> Xml acceptXml(XmlVisitor<P> v, P p) {
            return v.visitJspComment(this, p);
        }

        @Override
        public String toString() {
            return "<%-- " + content + " --%>";
        }
    }
}
