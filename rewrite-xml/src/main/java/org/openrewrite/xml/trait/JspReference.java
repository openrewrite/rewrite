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
package org.openrewrite.xml.trait;

import lombok.Value;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.trait.Reference;
import org.openrewrite.xml.XmlVisitor;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/// A Java type or package named in a JSP page, tag file or tag library descriptor: a page or tag `import`,
/// `<jsp:useBean class|type|beanName>`, a tag file's `attribute` and `variable` directives, and the classes, types
/// and function signatures of a TLD.
///
/// One attribute or element can hold several names, as in `import="java.util.List, javax.servlet.http.*"` or
/// `java.lang.String format(com.acme.Money)`, so each name is its own reference on the same tree, and renaming one
/// replaces only that name in the tree's current text.
@Value
public class JspReference implements Reference {
    private static final String IDENTIFIER = "\\p{javaJavaIdentifierStart}\\p{javaJavaIdentifierPart}*";
    private static final Pattern QUALIFIED_NAME = Pattern.compile(IDENTIFIER + "(?:\\." + IDENTIFIER + ")+");

    Cursor cursor;
    Kind kind;
    String value;

    @Override
    public Tree getTree() {
        return cursor.getValue();
    }

    @Override
    public boolean supportsRename() {
        return true;
    }

    @Override
    public Tree rename(Renamer renamer, Cursor cursor, ExecutionContext ctx) {
        Tree tree = cursor.getValue();
        String renamed = renamer.rename(this);
        if (renamed.equals(value)) {
            return tree;
        }
        if (tree instanceof Xml.Attribute) {
            Xml.Attribute attribute = (Xml.Attribute) tree;
            String text = replaceName(attribute.getValueAsString(), renamed);
            return attribute.withValue(attribute.getValue().withValue(text));
        } else if (tree instanceof Xml.Tag) {
            return renameInCharData((Xml.Tag) tree, renamed);
        }
        return tree;
    }

    /// Entity and character references are their own [Xml.CharData], so each piece is renamed separately to keep
    /// them escaped.
    @SuppressWarnings("unchecked")
    private Xml.Tag renameInCharData(Xml.Tag tag, String renamed) {
        return tag.withContent(ListUtils.map((List<Content>) tag.getContent(), content ->
                content instanceof Xml.CharData ?
                        ((Xml.CharData) content).withText(replaceName(((Xml.CharData) content).getText(), renamed)) :
                        content));
    }

    private String replaceName(String text, String renamed) {
        return Pattern.compile("(?<![\\p{javaJavaIdentifierPart}.])" + Pattern.quote(value) +
                               "(?!\\p{javaJavaIdentifierPart}|\\.\\p{javaJavaIdentifierStart})")
                .matcher(text)
                .replaceAll(java.util.regex.Matcher.quoteReplacement(renamed));
    }

    public static class Provider implements Reference.Provider {

        @Override
        public boolean isAcceptable(SourceFile sourceFile) {
            if (!(sourceFile instanceof Xml.Document) && !(sourceFile instanceof Xml.Documents)) {
                return false;
            }
            String fileName = lowerCaseFileName(sourceFile);
            return fileName.endsWith(".jsp") || fileName.endsWith(".jspf") || fileName.endsWith(".jspx") ||
                   fileName.endsWith(".tag") || fileName.endsWith(".tagx") || fileName.endsWith(".tld");
        }

        @Override
        public Set<Reference> getReferences(SourceFile sourceFile) {
            boolean tld = lowerCaseFileName(sourceFile).endsWith(".tld");
            return new XmlVisitor<Set<Reference>>() {
                @Override
                public Xml visitJspDirective(Xml.JspDirective directive, Set<Reference> refs) {
                    for (Xml.Attribute attribute : directive.getAttributes()) {
                        Cursor attributeCursor = new Cursor(getCursor(), attribute);
                        addDirectiveReferences(directive.getType(), attribute, attributeCursor, refs);
                    }
                    return directive;
                }

                @Override
                public Xml visitTag(Xml.Tag tag, Set<Reference> refs) {
                    String name = tag.getName();
                    if (tld) {
                        if (isTldTypeElement(Namespaced.extractLocalName(name), getCursor())) {
                            tag.getValue().ifPresent(value -> addTypeReferences(value, getCursor(), refs));
                        }
                    } else if (name.startsWith("jsp:directive.")) {
                        String directive = name.substring("jsp:directive.".length());
                        for (Xml.Attribute attribute : tag.getAttributes()) {
                            addDirectiveReferences(directive, attribute, new Cursor(getCursor(), attribute), refs);
                        }
                    } else if ("jsp:useBean".equals(name)) {
                        for (Xml.Attribute attribute : tag.getAttributes()) {
                            switch (attribute.getKeyAsString()) {
                                case "class":
                                case "type":
                                case "beanName":
                                    Cursor attributeCursor = new Cursor(getCursor(), attribute);
                                    addTypeReferences(attribute.getValueAsString(), attributeCursor, refs);
                                    break;
                                default:
                                    break;
                            }
                        }
                    }
                    return super.visitTag(tag, refs);
                }
            }.reduce(sourceFile, new HashSet<>());
        }

        private static String lowerCaseFileName(SourceFile sourceFile) {
            return sourceFile.getSourcePath().getFileName().toString().toLowerCase(Locale.ROOT);
        }

        private static void addDirectiveReferences(String directive, Xml.Attribute attribute, Cursor cursor,
                                                   Set<Reference> refs) {
            switch (directive + " " + attribute.getKeyAsString()) {
                case "page import":
                case "tag import":
                    addImportReferences(attribute.getValueAsString(), cursor, refs);
                    break;
                case "page extends":
                case "attribute type":
                case "attribute deferredValueType":
                case "attribute deferredMethodSignature":
                case "variable variable-class":
                    addTypeReferences(attribute.getValueAsString(), cursor, refs);
                    break;
                default:
                    break;
            }
        }

        private static void addImportReferences(String imports, Cursor cursor, Set<Reference> refs) {
            for (String anImport : imports.split(",")) {
                String name = anImport.trim();
                if (name.endsWith(".*")) {
                    String packageName = name.substring(0, name.length() - 2);
                    if (QUALIFIED_NAME.matcher(packageName).matches()) {
                        refs.add(new JspReference(cursor, Kind.PACKAGE, packageName));
                    }
                } else if (QUALIFIED_NAME.matcher(name).matches()) {
                    refs.add(new JspReference(cursor, Kind.TYPE, name));
                }
            }
        }

        private static void addTypeReferences(String typeExpression, Cursor cursor, Set<Reference> refs) {
            java.util.regex.Matcher names = QUALIFIED_NAME.matcher(typeExpression);
            while (names.find()) {
                String name = names.group();
                if (Character.isUpperCase(name.charAt(name.lastIndexOf('.') + 1))) {
                    refs.add(new JspReference(cursor, Kind.TYPE, name));
                }
            }
        }

        /// The TLD elements the JSP schemas type as a fully qualified class, type or method signature, by parent.
        private static boolean isTldTypeElement(String element, Cursor cursor) {
            Object parent = cursor.getParentTreeCursor().getValue();
            String parentName = parent instanceof Xml.Tag ?
                    Namespaced.extractLocalName(((Xml.Tag) parent).getName()) : "";
            switch (element) {
                case "tag-class":
                case "tei-class":
                case "tagclass":
                case "teiclass":
                    return "tag".equals(parentName);
                case "function-class":
                case "function-signature":
                    return "function".equals(parentName);
                case "listener-class":
                    return "listener".equals(parentName);
                case "validator-class":
                    return "validator".equals(parentName);
                case "variable-class":
                    return "variable".equals(parentName);
                case "type":
                    return "attribute".equals(parentName) || "deferred-value".equals(parentName);
                case "method-signature":
                    return "deferred-method".equals(parentName);
                default:
                    return false;
            }
        }
    }
}
