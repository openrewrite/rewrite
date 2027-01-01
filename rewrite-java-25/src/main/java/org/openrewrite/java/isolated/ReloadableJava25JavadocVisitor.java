/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.java.isolated;

import com.sun.source.doctree.*;
import com.sun.source.doctree.ErroneousTree;
import com.sun.source.doctree.EscapeTree;
import com.sun.source.doctree.LiteralTree;
import com.sun.source.doctree.ProvidesTree;
import com.sun.source.doctree.RawTextTree;
import com.sun.source.doctree.ReturnTree;
import com.sun.source.doctree.SnippetTree;
import com.sun.source.doctree.UsesTree;
import com.sun.source.tree.*;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.util.DocTreeScanner;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreeScanner;
import com.sun.tools.javac.code.Symbol;
import com.sun.tools.javac.code.Symtab;
import com.sun.tools.javac.code.Type;
import com.sun.tools.javac.code.Types;
import com.sun.tools.javac.comp.Attr;
import com.sun.tools.javac.tree.DCTree;
import com.sun.tools.javac.tree.JCTree;
import com.sun.tools.javac.tree.TreeInfo;
import com.sun.tools.javac.util.Context;
import com.sun.tools.javac.util.Name;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.marker.JavadocParameterName;
import org.openrewrite.java.marker.LeadingBrace;
import org.openrewrite.java.marker.Varargs;
import org.openrewrite.java.tree.*;
import org.openrewrite.marker.Markers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static java.util.Collections.*;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.internal.StringUtils.indexOfNextNonWhitespace;
import static org.openrewrite.java.tree.Space.EMPTY;
import static org.openrewrite.java.tree.Space.format;

public class ReloadableJava25JavadocVisitor extends DocTreeScanner<Tree, List<Javadoc>> {
    /// javac's {@code LayoutCharacters.EOI}, the sentinel it appends to its scanner buffers.
    private static final char EOI = 0x1A;

    private final Attr attr;
    private final Symtab syms;
    private final Types types;

    private final Symbol.@Nullable TypeSymbol symbol;

    @Nullable
    private final Type enclosingClassType;

    private final ReloadableJava25TypeMapping typeMapping;
    private final TreeScanner<J, Space> javaVisitor = new JavaVisitor();
    private final Map<Integer, Javadoc.LineBreak> lineBreaks = new HashMap<>();
    private final boolean markdown;

    /**
     * The whitespace on the first line terminated by a newline (if any)
     */
    private String firstPrefix = "";

    private String source;
    private int cursor = 0;

    public ReloadableJava25JavadocVisitor(Context context, TreePath scope, ReloadableJava25TypeMapping typeMapping, String source, JCTree tree) {
        this(context, scope, typeMapping, source, tree, false);
    }

    public ReloadableJava25JavadocVisitor(Context context, TreePath scope, ReloadableJava25TypeMapping typeMapping, String source, JCTree tree, boolean markdown) {
        this.attr = Attr.instance(context);
        this.syms = Symtab.instance(context);
        this.types = Types.instance(context);
        this.typeMapping = typeMapping;
        this.source = source;
        this.markdown = markdown;

        if (scope.getLeaf() instanceof JCTree.JCCompilationUnit) {
            this.enclosingClassType = tree.type;
            this.symbol = ((JCTree.JCClassDecl) tree).sym;
        } else {
            com.sun.source.tree.Tree classDecl = scope.getLeaf();
            if (classDecl instanceof JCTree.JCClassDecl) {
                this.enclosingClassType = ((JCTree.JCClassDecl) classDecl).type;
                this.symbol = ((JCTree.JCClassDecl) classDecl).sym;
            } else if (classDecl instanceof JCTree.JCNewClass) {
                this.enclosingClassType = ((JCTree.JCNewClass) classDecl).def.type;
                this.symbol = ((JCTree.JCNewClass) classDecl).def.sym;
            } else {
                this.enclosingClassType = null;
                this.symbol = null;
            }
        }
    }

    private void init() {
        if (markdown) {
            initMarkdown();
        } else {
            initTraditional();
        }
    }

    private void initMarkdown() {
        StringBuilder firstPrefixBuilder = new StringBuilder();
        StringBuilder javadocContent = new StringBuilder();
        boolean inFirstPrefix = true;

        // skip past the opening '///'
        int i = 3;
        for (; i < source.length(); i++) {
            char c = source.charAt(i);
            if (inFirstPrefix) {
                if (Character.isWhitespace(c) && c != '\n' && c != '\r') {
                    firstPrefixBuilder.append(c);
                } else {
                    firstPrefix = firstPrefixBuilder.toString();
                    inFirstPrefix = false;
                }
            }

            if (c == '\r') {
                continue;
            }

            if (c == '\n') {
                if (inFirstPrefix) {
                    firstPrefix = firstPrefixBuilder.toString();
                    inFirstPrefix = false;
                }

                // Append the newline to javadocContent (visitText needs this to detect line breaks)
                javadocContent.append('\n');

                // Build the margin: newline + whitespace + '///'
                StringBuilder marginBuilder = new StringBuilder();
                char prev = i > 0 ? source.charAt(i - 1) : '\n';
                String newLine = prev == '\r' ? "\r\n" : "\n";
                marginBuilder.append(newLine);
                i++;
                // consume whitespace before next ///
                while (i < source.length() && source.charAt(i) != '/' && Character.isWhitespace(source.charAt(i)) && source.charAt(i) != '\n' && source.charAt(i) != '\r') {
                    marginBuilder.append(source.charAt(i));
                    i++;
                }
                // consume the '///'
                if (i + 2 < source.length() && source.charAt(i) == '/' && source.charAt(i + 1) == '/' && source.charAt(i + 2) == '/') {
                    marginBuilder.append("///");
                    i += 3;
                    lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(),
                            marginBuilder.toString(), Markers.EMPTY));
                    // skip single space after /// if present (conventional formatting)
                    if (i < source.length() && source.charAt(i) == ' ') {
                        javadocContent.append(source.charAt(i));
                    } else {
                        i--; // will be incremented by the for loop
                    }
                } else {
                    // not a continuation line — shouldn't happen with well-formed input
                    i--;
                }
            } else if (!inFirstPrefix) {
                javadocContent.append(c);
            }
        }

        if (inFirstPrefix) {
            javadocContent.append(firstPrefixBuilder);
        }

        source = javadocContent.toString();
    }

    private void initTraditional() {
        StringBuilder firstPrefixBuilder = new StringBuilder();
        StringBuilder javadocContent = new StringBuilder();
        StringBuilder marginBuilder = null;
        String marginLineEnd = null;
        boolean inFirstPrefix = true;
        boolean isPrefixAsterisk = true;

        // skip past the opening '/**'
        int i = 3;
        for (; i < source.length(); i++) {
            char c = source.charAt(i);
            if (inFirstPrefix) {
                // '*' characters are considered a part of the margin until a non '*' is parsed.
                if (Character.isWhitespace(c) || c == '*' && isPrefixAsterisk) {
                    // javac also strips a margin `*` after whitespace on the opening line (`/**   * Get x`)
                    if (c == '*' && isPrefixAsterisk && i + 1 <= source.length() - 1 && source.charAt(i + 1) != '*') {
                        isPrefixAsterisk = false;
                    }
                    firstPrefixBuilder.append(c);
                } else {
                    firstPrefix = firstPrefixBuilder.toString();
                    inFirstPrefix = false;
                }
            }

            String lineEnd = null;
            if (c == '\r') {
                if (i + 1 < source.length() && source.charAt(i + 1) == '\n') {
                    continue;
                }
                lineEnd = "\r";
            } else if (c == '\n') {
                lineEnd = source.charAt(i - 1) == '\r' ? "\r\n" : "\n";
            }

            if (lineEnd != null) {
                if (inFirstPrefix) {
                    firstPrefix = firstPrefixBuilder.toString();
                    inFirstPrefix = false;
                } else {
                    if (marginBuilder != null && marginBuilder.length() == marginLineEnd.length()) {
                        // Handle consecutive new lines.
                        lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(), marginLineEnd, Markers.EMPTY));
                    } else if (marginBuilder != null) { // A new line with no '*' that only contains whitespace.
                        lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(), marginLineEnd, Markers.EMPTY));
                        javadocContent.append(marginBuilder.substring(marginLineEnd.length()));
                    }
                    javadocContent.append('\n');
                }
                marginLineEnd = lineEnd;
                marginBuilder = new StringBuilder(lineEnd);
            } else if (marginBuilder != null) {
                if (!Character.isWhitespace(c)) {
                    if (c == '*') {
                        // '*' characters are considered a part of the margin until a non '*' is parsed.
                        marginBuilder.append(c);
                        if (i + 1 <= source.length() - 1 && source.charAt(i + 1) != '*') {
                            lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(),
                                    marginBuilder.toString(), Markers.EMPTY));
                            marginBuilder = null;
                        }
                    } else {
                        if (c == '@') {
                            lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(),
                                    marginBuilder.toString(), Markers.EMPTY));
                            javadocContent.append(c);
                        } else {
                            lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(),
                                    marginLineEnd, Markers.EMPTY));
                            javadocContent.append(marginBuilder.substring(marginLineEnd.length())).append(c);
                        }
                        marginBuilder = null;
                    }
                } else {
                    marginBuilder.append(c);
                }
            } else if (!inFirstPrefix) {
                javadocContent.append(c);
            }
        }

        if (inFirstPrefix) {
            javadocContent.append(firstPrefixBuilder);
        }

        source = javadocContent.toString();

        if (marginBuilder != null && marginBuilder.length() > 0) {
            if (javadocContent.length() > 0 && javadocContent.charAt(0) != '\n') {
                lineBreaks.put(javadocContent.length(), new Javadoc.LineBreak(randomId(),
                        marginBuilder.toString(), Markers.EMPTY));
                source = source.substring(0, source.length() - 1); // strip trailing newline
            } else {
                lineBreaks.put(source.length(), new Javadoc.LineBreak(randomId(),
                        marginBuilder.toString(), Markers.EMPTY));
            }
        }
    }

    @Override
    public Tree visitAttribute(AttributeTree node, List<Javadoc> body) {
        String name = consumeNameWithUnicodeEscapes(node.getName().toString());
        List<Javadoc> beforeEqual;
        List<Javadoc> value;

        if (node.getValueKind() == AttributeTree.ValueKind.EMPTY) {
            beforeEqual = emptyList();
            value = emptyList();
        } else {
            beforeEqual = new ArrayList<>();
            value = new ArrayList<>();
            Javadoc.LineBreak lineBreak;
            while ((lineBreak = lineBreaks.remove(cursor + 1)) != null) {
                cursor++;
                beforeEqual.add(lineBreak);
            }
            String whitespaceBeforeEqual = whitespaceBeforeAsString();
            beforeEqual.add(new Javadoc.Text(randomId(), Markers.EMPTY, whitespaceBeforeEqual));

            sourceBefore("=");

            while ((lineBreak = lineBreaks.remove(cursor + 1)) != null) {
                cursor++;
                value.add(lineBreak);
            }

            switch (node.getValueKind()) {
                case UNQUOTED:
                    value.addAll(convertMultiline(node.getValue()));
                    break;
                case SINGLE:
                    value.addAll(sourceBefore("'"));
                    value.add(new Javadoc.Text(randomId(), Markers.EMPTY, "'"));
                    value.addAll(convertMultiline(node.getValue()));
                    value.addAll(sourceBefore("'"));
                    value.add(new Javadoc.Text(randomId(), Markers.EMPTY, "'"));
                    break;
                case DOUBLE:
                default:
                    value.addAll(sourceBefore("\""));
                    value.add(new Javadoc.Text(randomId(), Markers.EMPTY, "\""));
                    value.addAll(convertMultiline(node.getValue()));
                    value.addAll(sourceBefore("\""));
                    value.add(new Javadoc.Text(randomId(), Markers.EMPTY, "\""));
                    break;
            }
        }

        return new Javadoc.Attribute(
                randomId(),
                Markers.EMPTY,
                name,
                beforeEqual,
                value
        );
    }

    @Override
    public Tree visitAuthor(AuthorTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@author"));
        return new Javadoc.Author(randomId(), Markers.EMPTY, convertMultiline(node.getName()));
    }

    @Override
    public Tree visitComment(CommentTree node, List<Javadoc> body) {
        cursor += node.getBody().length();
        return new Javadoc.Text(randomId(), Markers.EMPTY, node.getBody());
    }

    @Override
    public Tree visitDeprecated(DeprecatedTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@deprecated"));
        return new Javadoc.Deprecated(randomId(), Markers.EMPTY, convertMultiline(node.getBody()));
    }

    @Override
    public Tree visitDocComment(DocCommentTree node, List<Javadoc> body) {
        init();

        Javadoc.LineBreak leadingLineBreak = lineBreaks.remove(0);
        if (leadingLineBreak != null) {
            if (!firstPrefix.isEmpty()) {
                body.add(new Javadoc.Text(randomId(), Markers.EMPTY, firstPrefix.substring(0, firstPrefix.length() - (firstPrefix.endsWith("\r\n") ? 2 : 1))));
                firstPrefix = "";
            }
            body.add(leadingLineBreak);
        }

        if (!firstPrefix.isEmpty()) {
            body.add(new Javadoc.Text(randomId(), Markers.EMPTY, firstPrefix));
        }

        List<? extends DocTree> fullBody = node.getFullBody();
        for (int i = 0; i < fullBody.size(); i++) {
            DocTree docTree = fullBody.get(i);
            if (!(docTree instanceof DCTree.DCText && i > 0)) {
                body.addAll(whitespaceBefore());
            }
            if (docTree instanceof DCTree.DCText textNode) {
                body.addAll(visitText(textNode.getBody()));
            } else if (docTree instanceof DCTree.DCComment commentNode) {
                body.addAll(visitText(commentNode.getBody()));
            } else if (docTree instanceof DCTree.DCRawText rawTextNode) {
                body.addAll(visitText(rawTextNode.getContent()));
            } else {
                body.add((Javadoc) scan(docTree, body));
            }
        }

        Javadoc.LineBreak lineBreak;

        for (DocTree blockTag : node.getBlockTags()) {
            spaceBeforeTags:
            while (true) {
                if ((lineBreak = lineBreaks.remove(cursor + 1)) != null) {
                    cursor++;
                    body.add(lineBreak);
                }

                StringBuilder whitespaceBeforeNewLine = new StringBuilder();
                for (int j = cursor; j < source.length(); j++) {
                    char ch = source.charAt(j);
                    if (ch == '\r') {
                        cursor++;
                        continue;
                    }

                    if (ch == '\n') {
                        if (whitespaceBeforeNewLine.length() > 0) {
                            body.add(new Javadoc.Text(randomId(), Markers.EMPTY, whitespaceBeforeNewLine.toString()));
                        }
                        cursor += whitespaceBeforeNewLine.length();
                        break;
                    } else if (Character.isWhitespace(ch)) {
                        whitespaceBeforeNewLine.append(ch);
                    } else {
                        if (whitespaceBeforeNewLine.length() > 0) {
                            body.add(new Javadoc.Text(randomId(), Markers.EMPTY, whitespaceBeforeNewLine.toString()));
                            cursor += whitespaceBeforeNewLine.length();
                        }
                        break spaceBeforeTags;
                    }
                }

                if (lineBreak == null) {
                    break;
                }
            }

            body.addAll(whitespaceBefore());
            body.addAll(convertMultiline(singletonList(blockTag)));
        }

        // The javadoc ends with trailing whitespace.
        if (cursor < source.length()) {
            String trailingWhitespace = source.substring(cursor);
            if (trailingWhitespace.contains("\n")) {
                // 1 or more newlines.
                String[] parts = trailingWhitespace.split("\n");
                for (String part : parts) {
                    // Add trailing whitespace for each new line.
                    if (!part.isEmpty()) {
                        body.add(new Javadoc.Text(randomId(), Markers.EMPTY, part));
                    }
                    // Add trailing linebreaks if they exist.
                    if (!lineBreaks.isEmpty()) {
                        int pos = min(lineBreaks.keySet());
                        if (lineBreaks.containsKey(pos)) {
                            body.add(lineBreaks.get(pos));
                            lineBreaks.remove(pos);
                        }
                    }
                }
            } else {
                // The Javadoc ends with trailing whitespace.
                body.add(new Javadoc.Text(randomId(), Markers.EMPTY, trailingWhitespace));
            }
        }

        if (!lineBreaks.isEmpty()) {
            lineBreaks.keySet().stream().sorted().forEach(o -> body.add(lineBreaks.get(o)));
        }

        return new Javadoc.DocComment(randomId(), Markers.EMPTY, body, "");
    }

    @Override
    public Tree visitDocRoot(DocRootTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@docRoot"));
        return new Javadoc.DocRoot(
                randomId(),
                Markers.EMPTY,
                endBrace()
        );
    }

    @Override
    public Tree visitDocType(DocTypeTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("<!doctype"));
        return new Javadoc.DocType(randomId(), Markers.EMPTY,
                ListUtils.concatAll(
                        ListUtils.concat(sourceBefore(node.getText()), new Javadoc.Text(randomId(), Markers.EMPTY, node.getText())),
                        sourceBefore(">")
                )
        );
    }

    @Override
    public Tree visitEndElement(EndElementTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("</"));
        String name = consumeNameWithUnicodeEscapes(node.getName().toString());
        return new Javadoc.EndElement(
                randomId(),
                Markers.EMPTY,
                name,
                sourceBefore(">")
        );
    }

    @Override
    public Tree visitEntity(EntityTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("&"));
        cursor += node.getName().length() + 1;
        return new Javadoc.Text(randomId(), Markers.EMPTY, "&" + node.getName().toString() + ";");
    }

    @Override
    public Tree visitErroneous(ErroneousTree node, List<Javadoc> body) {
        return new Javadoc.Erroneous(randomId(), Markers.EMPTY, visitText(node.getBody()));
    }

    @Override
    public Tree visitHidden(HiddenTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@hidden"));
        return new Javadoc.Hidden(randomId(), Markers.EMPTY, convertMultiline(node.getBody()));
    }

    @Override
    public J.Identifier visitIdentifier(com.sun.source.doctree.IdentifierTree node, List<Javadoc> body) {
        String name = node.getName().toString();
        sourceBefore(name);
        return new J.Identifier(
                randomId(),
                Space.EMPTY,
                Markers.EMPTY,
                emptyList(),
                name,
                null,
                null
        );
    }

    @Override
    public Tree visitIndex(IndexTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@index"));
        List<Javadoc> searchTerm = ListUtils.concatAll(whitespaceBefore(), convertMultiline(singletonList(node.getSearchTerm())));
        List<Javadoc> description = convertMultiline(node.getDescription());
        List<Javadoc> paddedDescription = ListUtils.flatMap(description, (i, desc) -> {
            if (i == description.size() - 1) {
                if (desc instanceof Javadoc.Text) {
                    Javadoc.Text text = (Javadoc.Text) desc;
                    return text.withText(text.getText());
                } else {
                    return ListUtils.concat(desc, endBrace());
                }
            }
            return desc;
        });

        return new Javadoc.Index(
                randomId(),
                Markers.EMPTY,
                searchTerm,
                paddedDescription,
                endBrace()
        );
    }

    @Override
    public Tree visitInheritDoc(InheritDocTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@inheritDoc"));
        return new Javadoc.InheritDoc(
                randomId(),
                Markers.EMPTY,
                endBrace()
        );
    }

    @Override
    public Tree visitLink(LinkTree node, List<Javadoc> body) {
        body.addAll(sourceBefore(node.getKind() == DocTree.Kind.LINK ? "{@link" : "{@linkplain"));

        List<Javadoc> spaceBeforeRef = whitespaceBefore();
        Javadoc.Reference reference = null;
        J ref = visitReference(node.getReference(), body);
        //noinspection ConstantConditions
        if (ref != null) {
            reference = new Javadoc.Reference(randomId(), Markers.EMPTY, ref, lineBreaksInMultilineJReference());
        }

        List<Javadoc> label = convertMultiline(node.getLabel());

        return new Javadoc.Link(
                randomId(),
                Markers.EMPTY,
                node.getKind() != DocTree.Kind.LINK,
                spaceBeforeRef,
                null,
                reference,
                label,
                endBrace()
        );
    }

    @Override
    public Tree visitLiteral(LiteralTree node, List<Javadoc> body) {
        body.addAll(sourceBefore(node.getKind() == DocTree.Kind.CODE ? "{@code" : "{@literal"));

        List<Javadoc> description = whitespaceBefore();
        description.addAll(visitText(node.getBody().getBody()));

        return new Javadoc.Literal(
                randomId(),
                Markers.EMPTY,
                node.getKind() == DocTree.Kind.CODE,
                description,
                endBrace()
        );
    }

    @Override
    public Tree visitParam(ParamTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@param"));
        DCTree.DCParam param = (DCTree.DCParam) node;

        List<Javadoc> spaceBefore;
        J typeName;

        if (param.isTypeParameter) {
            spaceBefore = sourceBefore("<");

            String beforeName = whitespaceBeforeAsString();
            Space namePrefix = beforeName.isEmpty() ? Space.EMPTY : Space.build(beforeName, emptyList());
            typeName = new J.TypeParameter(
                    randomId(),
                    Space.EMPTY,
                    Markers.EMPTY,
                    emptyList(),
                    emptyList(),
                    visitIdentifier(node.getName(), whitespaceBefore()).withPrefix(namePrefix),
                    null
            );
            // The node will not be considered a type parameter if whitespace exists before `>`.
            sourceBefore(">");
        } else {
            spaceBefore = whitespaceBefore();
            typeName = (J) scan(node.getName(), body);
        }

        List<Javadoc> beforeReference = lineBreaksInMultilineJReference();
        Javadoc.Reference reference = new Javadoc.Reference(randomId(), Markers.EMPTY, typeName, beforeReference);
        return new Javadoc.Parameter(
                randomId(),
                Markers.EMPTY,
                spaceBefore,
                null,
                reference,
                convertMultiline(param.getDescription())
        );
    }

    @Override
    public Tree visitProvides(ProvidesTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@provides"));
        return new Javadoc.Provides(randomId(), Markers.EMPTY,
                whitespaceBefore(),
                visitReference(node.getServiceType(), body),
                convertMultiline(node.getDescription())
        );
    }

    @Override
    public @Nullable J visitReference(@Nullable ReferenceTree node, List<Javadoc> body) {
        DCTree.DCReference ref = (DCTree.DCReference) node;
        if (node == null) {
            //noinspection ConstantConditions
            return null;
        }

        JavaType qualifierType;
        TypedTree qualifier;

        if (ref.qualifierExpression != null && !resolveWithoutCompleting(ref.qualifierExpression)) {
            try {
                attr.attribType(ref.qualifierExpression, symbol);
            } catch (NullPointerException ignored) {
                // best effort, can result in:
                // java.lang.NullPointerException: Cannot read field "info" because "env" is null
                //   at com.sun.tools.javac.comp.Attr.attribType(Attr.java:404)
            }
        }

        int anchor = ref.memberName == null ? ref.signature.indexOf("##") : -1;
        if (ref.qualifierExpression != null) {
            qualifier = (TypedTree) javaVisitor.scan(ref.qualifierExpression, Space.EMPTY);
            qualifierType = qualifier.getType();
            if (ref.memberName != null || anchor >= 0) {
                cursor++; // skip #
            }
        } else {
            qualifierType = typeMapping.type(enclosingClassType);
            if (source.charAt(cursor) == '#') {
                qualifier = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "", qualifierType, null);
                cursor++;
            } else {
                qualifier = null;
            }
        }

        if (ref.memberName != null || anchor >= 0) {
            // JavadocJavaPrinter emits the first '#'. Keep the second with the URI fragment.
            String referenceName;
            if (anchor >= 0) {
                referenceName = uriFragment(ref, anchor);
            } else {
                referenceName = ref.memberName.toString();
                cursor += referenceName.length();
            }
            J.Identifier name = new J.Identifier(
                    randomId(),
                    Space.EMPTY,
                    Markers.EMPTY,
                    emptyList(),
                    referenceName,
                    null,
                    null
            );

            JavaType.Method methodRefType;
            JavaType.Variable fieldRefType;
            if (anchor >= 0) {
                methodRefType = null;
                fieldRefType = null;
            } else if (ref.paramTypes != null) {
                // Has parentheses -> must be a method reference
                methodRefType = methodReferenceType(ref, qualifierType);
                fieldRefType = null;
            } else {
                // No parentheses -> try field first (per Javadoc spec), fall back to method
                fieldRefType = fieldReferenceType(ref, qualifierType);
                methodRefType = fieldRefType == null ? methodReferenceType(ref, qualifierType) : null;
            }

            if (anchor < 0 && ref.paramTypes != null) {
                JContainer<Expression> paramContainer;
                sourceBeforeAsString("(");
                if (ref.paramTypes.isEmpty()) {
                    paramContainer = JContainer.build(
                            Space.EMPTY,
                            singletonList(JRightPadded.build(new J.Empty(randomId(),
                                    Space.build(sourceBeforeAsString(")"), emptyList()), Markers.EMPTY))),
                            Markers.EMPTY
                    );
                } else {
                    List<JRightPadded<Expression>> parameters = new ArrayList<>(ref.paramTypes.size());
                    List<JCTree> paramTypes = ref.paramTypes;
                    for (int i = 0; i < paramTypes.size(); i++) {
                        JCTree param = paramTypes.get(i);
                        Expression paramExpr = (Expression) javaVisitor.scan(param, Space.build(whitespaceBeforeAsString(), emptyList()));
                        // javac only records parameter types, so a non-standard parameter name such
                        // as `str` in `#bar(String str)` is left in `afterParam`. Keep it out of the
                        // whitespace-only Space by recording it on the parameter type expression; the
                        // JavadocPrinter re-emits it verbatim.
                        String afterParam = i == paramTypes.size() - 1 ?
                                sourceBeforeAsString(")") : sourceBeforeAsString(",");
                        int nameStart = 0;
                        while (nameStart < afterParam.length() && Character.isWhitespace(afterParam.charAt(nameStart))) {
                            nameStart++;
                        }
                        if (nameStart < afterParam.length()) {
                            paramExpr = paramExpr.withMarkers(paramExpr.getMarkers().add(
                                    new JavadocParameterName(randomId(), afterParam.substring(nameStart))));
                        }
                        Space rightFmt = Space.format(afterParam.substring(0, nameStart));
                        parameters.add(new JRightPadded<>(paramExpr, rightFmt, Markers.EMPTY));
                    }
                    paramContainer = JContainer.build(
                            Space.EMPTY,
                            parameters,
                            Markers.EMPTY
                    );
                }

                return new J.MethodInvocation(
                        randomId(),
                        qualifier == null ? Space.EMPTY : qualifier.getPrefix(),
                        Markers.EMPTY,
                        qualifier == null ? null : JRightPadded.build(qualifier.withPrefix(Space.EMPTY)),
                        null,
                        name,
                        paramContainer,
                        methodRefType
                );
            } else {
                if (qualifier == null) {
                    return new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), name.getSimpleName(), qualifierType, fieldRefType);
                }
                return new J.MemberReference(
                        randomId(),
                        qualifier.getPrefix(),
                        Markers.EMPTY,
                        JRightPadded.build(qualifier.withPrefix(Space.EMPTY)),
                        JContainer.empty(),
                        JLeftPadded.build(name),
                        null,
                        methodRefType,
                        fieldRefType
                );
            }
        }

        assert qualifier != null;
        return qualifier;
    }

    private String uriFragment(DCTree.DCReference ref, int anchor) {
        int end = ref.paramTypes == null ?
                cursor + ref.signature.length() - anchor - 1 :
                source.indexOf(')', cursor) + 1;
        // A fragment like `##a(int,\n * int)` can span lines. Only whitespace replays margins on print, so inline them here.
        StringBuilder fragment = new StringBuilder(end - cursor);
        for (; cursor < end; cursor++) {
            Javadoc.LineBreak lineBreak = source.charAt(cursor) == '\n' ? lineBreaks.remove(cursor + 1) : null;
            if (lineBreak == null) {
                fragment.append(source.charAt(cursor));
            } else {
                fragment.append(lineBreak.getMargin());
            }
        }
        return fragment.toString();
    }

    private JavaType.@Nullable Method methodReferenceType(DCTree.DCReference ref, @Nullable JavaType type) {
        if (type instanceof JavaType.Class) {
            JavaType.Class classType = (JavaType.Class) type;

            JavaType.@Nullable Method method = methodReferenceType(ref, classType.getMethods());
            if (method != null) return method;

            // Superclass fields takes presence over interface fields
            method = methodReferenceType(ref, classType.getSupertype());

            if (method == null) {
                for (JavaType.FullyQualified interface_ : classType.getInterfaces()) {
                    method = methodReferenceType(ref, interface_.getMethods());
                    if (method != null) return method;
                }
            }

            return method;
        } else if (type instanceof JavaType.GenericTypeVariable) {
            JavaType.GenericTypeVariable generic = (JavaType.GenericTypeVariable) type;
            for (JavaType bound : generic.getBounds()) {
                JavaType.Method method = methodReferenceType(ref, bound);
                if (method != null) {
                    return method;
                }
            }
        }
        // a member reference, but not matching anything on type attribution
        return null;
    }

    private JavaType.@Nullable Method methodReferenceType(DCTree.DCReference ref, List<JavaType.Method> methods) {
        nextMethod:
        for (JavaType.Method method : methods) {
            if (ref.memberName.toString().equals(method.getName()) || ref.memberName.toString().equals(method.getConstructorName())) {
                if (ref.paramTypes != null) {
                    List<JavaType> parameterTypes = method.getParameterTypes();
                    if (ref.paramTypes.size() != parameterTypes.size()) {
                        continue;
                    }
                    for (int i = 0; i < ref.paramTypes.size(); i++) {
                        JCTree param = ref.paramTypes.get(i);
                        JavaType testParamType = parameterTypes.get(i);
                        Type paramType = resolveWithoutCompleting(param) ? param.type : attr.attribType(param, symbol);
                        if (!paramTypeMatches(testParamType, paramType)) {
                            continue nextMethod;
                        }
                    }
                }
                return method;
            }
        }
        return null;
    }

    /**
     * Resolves a {@code pkg.Name} reference to the class symbol its package lists, which needs no class file
     * read, and types the tree with it so the type mapping can serve it from the factory. Every other shape,
     * and a class not accessible from here, is left to attribution. So is a package whose listing fails, as with an
     * unreadable classpath jar.
     */
    private boolean resolveWithoutCompleting(JCTree tree) {
        if (!(tree instanceof JCTree.JCFieldAccess) || symbol == null) {
            return false;
        }
        JCTree.JCFieldAccess select = (JCTree.JCFieldAccess) tree;
        Name packageName = TreeInfo.fullName(select.selected);
        if (packageName == null) {
            return false;
        }
        Symbol.PackageSymbol pkg;
        try {
            pkg = syms.lookupPackage(symbol.packge().modle, packageName);
            pkg.complete();
        } catch (Symbol.CompletionFailure ignored) {
            return false;
        }
        if (!pkg.exists()) {
            return false;
        }
        Symbol.ClassSymbol cls = null;
        for (Symbol member : pkg.members().getSymbolsByName(select.name)) {
            if (member instanceof Symbol.ClassSymbol) {
                cls = (Symbol.ClassSymbol) member;
            }
        }
        if (cls == null) {
            return false;
        }
        Type erasure = cls.erasure(types);
        JavaType.FullyQualified mapped = TypeUtils.asFullyQualified(typeMapping.type(erasure));
        boolean accessible = mapped != null &&
                             (mapped.hasFlags(Flag.Public) || symbol.packge().fullname.equals(packageName));
        if (!accessible) {
            return false;
        }
        select.sym = cls;
        select.type = erasure;
        return true;
    }

    private boolean paramTypeMatches(JavaType parameterType, Type javadocType) {
        return paramTypeMatches(parameterType, typeMapping.type(javadocType));
    }

    // Javadoc type references typically don't have generic type parameters
    private static boolean paramTypeMatches(JavaType parameterType, JavaType mappedJavadocType) {
        if (parameterType instanceof JavaType.Array && mappedJavadocType instanceof JavaType.Array) {
            if (((JavaType.Array) parameterType).getElemType() instanceof JavaType.Primitive) {
                return TypeUtils.isAssignableTo(parameterType, mappedJavadocType);
            }
            return paramTypeMatches(((JavaType.Array) parameterType).getElemType(), ((JavaType.Array) mappedJavadocType).getElemType());
        } else if (parameterType instanceof JavaType.GenericTypeVariable && !((JavaType.GenericTypeVariable) parameterType).getBounds().isEmpty()) {
            return paramTypeMatches(((JavaType.GenericTypeVariable) parameterType).getBounds().get(0), mappedJavadocType);
        } else if (parameterType instanceof JavaType.GenericTypeVariable) {
            return TypeUtils.isObject(mappedJavadocType);
        } else if (parameterType instanceof JavaType.Parameterized && !(mappedJavadocType instanceof JavaType.Parameterized)) {
            return paramTypeMatches(((JavaType.Parameterized) parameterType).getType(), mappedJavadocType);
        }
        return TypeUtils.isAssignableTo(parameterType, mappedJavadocType);
    }

    private JavaType.@Nullable Variable fieldReferenceType(DCTree.DCReference ref, @Nullable JavaType type) {
        JavaType.Class classType = TypeUtils.asClass(type);
        if (classType == null) {
            return null;
        }

        for (JavaType.Variable member : classType.getMembers()) {
            if (member.getName().equals(ref.memberName.toString())) {
                return member;
            }
        }

        // Superclass fields takes presence over interface fields
        JavaType.@Nullable Variable refType = fieldReferenceType(ref, classType.getSupertype());

        if (refType == null) {
            for (JavaType.FullyQualified interface_ : classType.getInterfaces()) {
                for (JavaType.Variable member : interface_.getMembers()) {
                    if (member.getName().equals(ref.memberName.toString())) {
                        return member;
                    }
                }
            }
        }

        return refType;
    }

    @Override
    public Tree visitReturn(ReturnTree node, List<Javadoc> body) {
        List<Javadoc> before;
        Markers markers = Markers.EMPTY;
        if (source.startsWith("{", cursor)) {
            markers = markers.addIfAbsent(new LeadingBrace(Tree.randomId()));
            before = sourceBefore("{@return");
        } else {
            before = sourceBefore("@return");
        }
        body.addAll(before);
        List<Javadoc> description = convertMultiline(node.getDescription());
        if (node.isInline()) {
            description = ListUtils.concatAll(description, endBrace());
        }
        return new Javadoc.Return(randomId(), markers, description);
    }

    @Override
    public Tree visitSee(SeeTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@see"));

        Javadoc.Reference reference = null;

        J ref;
        List<Javadoc> spaceBeforeTree = whitespaceBefore();
        List<Javadoc> docs;
        if (node.getReference().get(0) instanceof DCTree.DCReference) {
            ref = visitReference((ReferenceTree) node.getReference().get(0), body);
            //noinspection ConstantConditions
            if (ref != null) {
                reference = new Javadoc.Reference(randomId(), Markers.EMPTY, ref, lineBreaksInMultilineJReference());
            }
            docs = convertMultiline(node.getReference().subList(1, node.getReference().size()));
        } else {
            docs = convertMultiline(node.getReference());
        }

        return new Javadoc.See(randomId(), Markers.EMPTY, spaceBeforeTree, null, reference, docs);
    }

    @Override
    public Tree visitSerial(SerialTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@serial"));
        return new Javadoc.Serial(randomId(), Markers.EMPTY, convertMultiline(node.getDescription()));
    }

    @Override
    public Tree visitSerialData(SerialDataTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@serialData"));
        return new Javadoc.SerialData(randomId(), Markers.EMPTY, convertMultiline(node.getDescription()));
    }

    @Override
    public Tree visitSerialField(SerialFieldTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@serialField"));

        return new Javadoc.SerialField(randomId(), Markers.EMPTY,
                visitIdentifier(node.getName(), whitespaceBefore()),
                visitReference(node.getType(), whitespaceBefore()),
                convertMultiline(node.getDescription())
        );
    }

    @Override
    public Tree visitSince(SinceTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@since"));
        return new Javadoc.Since(randomId(), Markers.EMPTY, convertMultiline(node.getBody()));
    }

    @Override
    public Tree visitStartElement(StartElementTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("<"));
        String name = consumeNameWithUnicodeEscapes(node.getName().toString());
        return new Javadoc.StartElement(
                randomId(),
                Markers.EMPTY,
                name,
                convertMultiline(node.getAttributes()),
                node.isSelfClosing(),
                node.isSelfClosing() ? sourceBefore("/>") : sourceBefore(">")
        );
    }

    @Override
    public Tree visitSnippet(SnippetTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@snippet"));

        // Parse attributes (e.g., lang=java, id="example")
        List<Javadoc> attributes = new ArrayList<>();
        if (node.getAttributes() != null && !node.getAttributes().isEmpty()) {
            attributes.addAll(whitespaceBefore());
            for (DocTree attr : node.getAttributes()) {
                attributes.add((Javadoc) scan(attr, body));
                attributes.addAll(whitespaceBefore());
            }
        }
        // Check for whitespace and colon separator
        String spaceBeforeColon = whitespaceBeforeAsString();
        if (cursor < source.length() && source.charAt(cursor) == ':') {
            // Found colon - add space before it to attributes if present
            if (!spaceBeforeColon.isEmpty()) {
                attributes.add(new Javadoc.Text(randomId(), Markers.EMPTY, spaceBeforeColon));
            }
            attributes.add(new Javadoc.Text(randomId(), Markers.EMPTY, ":"));
            cursor++;
        }

        // Parse snippet content
        List<Javadoc> content = new ArrayList<>();
        if (node.getBody() != null) {
            // Always use convertMultiline - it handles both single and multi-line properly
            content.addAll(convertMultiline(singletonList(node.getBody())));
        }

        return new Javadoc.Snippet(
                randomId(),
                Markers.EMPTY,
                attributes,
                content,
                endBrace()
        );
    }

    @Override
    public Tree visitSummary(SummaryTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@summary"));

        List<Javadoc> summary = convertMultiline(node.getSummary());

        List<Javadoc> paddedSummary = ListUtils.flatMap(summary, (i, sum) -> {
            if (i == summary.size() - 1) {
                if (sum instanceof Javadoc.Text) {
                    Javadoc.Text text = (Javadoc.Text) sum;
                    return ListUtils.concat(text.withText(text.getText()), endBrace());
                } else {
                    return ListUtils.concat(sum, endBrace());
                }
            }
            return sum;
        });

        return new Javadoc.Summary(
                randomId(),
                Markers.EMPTY,
                paddedSummary,
                endBrace()
        );
    }

    @Override
    public Tree visitVersion(VersionTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@version"));
        return new Javadoc.Version(randomId(), Markers.EMPTY, convertMultiline(node.getBody()));
    }

    @Override
    public Tree visitText(TextTree node, List<Javadoc> body) {
        throw new UnsupportedOperationException("Anywhere text can occur, we need to call the visitText override that " +
                "returns a list of Javadoc elements.");
    }

    public List<Javadoc> visitText(String node) {
        List<Javadoc> texts = new ArrayList<>();

        // javac can append its end-of-input sentinel to `DCRawText#getContent()` for `///` doc comments,
        // e.g. when the content ends in a backslash. It is absent from `source`, so it also skews the cursor.
        if (!node.isEmpty() && node.charAt(node.length() - 1) == EOI) {
            node = node.substring(0, node.length() - 1);
        }

        if (!node.isEmpty() && Character.isWhitespace(node.charAt(0)) && !Character.isWhitespace(source.charAt(cursor))) {
            node = node.stripLeading();
        }

        StringBuilder text = new StringBuilder();
        for (int i = 0; i < node.length(); i++) {
            char c = node.charAt(i);
            // Java 25's AST may strip leading line breaks from text nodes (e.g. after `<pre><code>`).
            // If source has a newline here that's missing from the node, emit a LineBreak first.
            while (c != '\n' && cursor < source.length() && source.charAt(cursor) == '\n') {
                if (text.length() > 0) {
                    texts.add(new Javadoc.Text(randomId(), Markers.EMPTY, text.toString()));
                    text = new StringBuilder();
                }
                cursor++;
                Javadoc.LineBreak lineBreak = lineBreaks.remove(cursor);
                if (lineBreak != null) {
                    texts.add(lineBreak);
                }
                if (cursor < source.length() && source.charAt(cursor) != c) {
                    text.append(whitespaceBeforeAsString(ch -> ch != c && isInlineWhitespace(ch)));
                }
            }
            if (c == '\n') {
                if (text.length() > 0) {
                    texts.add(new Javadoc.Text(randomId(), Markers.EMPTY, text.toString()));
                    text = new StringBuilder();
                }

                cursor++;
                Javadoc.LineBreak lineBreak = lineBreaks.remove(cursor);
                texts.add(lineBreak);
            } else if (cursor < source.length() && source.charAt(cursor) != c && (source.startsWith(unicodeEscaped(c), cursor) || source.startsWith(unicodeEscaped(c).toLowerCase(), cursor))) {
                int escapedCharLength = unicodeEscaped(c).length();
                text.append(source, cursor, cursor + escapedCharLength);
                cursor += escapedCharLength;
            } else {
                // Java 25 strips the space between the margin '*' and non-whitespace text (e.g. '// comment')
                // from DCRawText/DCComment content, but that space is still present in source.
                // Emit it before advancing with the node character so cursor stays in sync.
                if (cursor < source.length()
                        && source.charAt(cursor) != c
                        && !Character.isWhitespace(c)
                        && isInlineWhitespace(source.charAt(cursor))
                ) {
                    text.append(whitespaceBeforeAsString(ReloadableJava25JavadocVisitor::isInlineWhitespace));
                }
                text.append(c);
                cursor++;
            }
            // The AST contained unnecessary whitespace for Javadoc, and they got rid of this with Java 25.
            // So now have to manually account for this.
            if (cursor < source.length() && i + 1 <= node.length() - 1 && node.charAt(i + 1) != source.charAt(cursor) && Character.isWhitespace(source.charAt(cursor))) {
                // Only the stripped indentation is missing: stop at whitespace the node keeps,
                // like the tab in ` * \t<li>`, or the next character is consumed in its place.
                char next = node.charAt(i + 1);
                text.append(whitespaceBeforeAsString(ch -> ch != next && isInlineWhitespace(ch)));
            }
        }

        if (text.length() > 0) {
            texts.add(new Javadoc.Text(randomId(), Markers.EMPTY, text.toString()));
        }

        return texts;
    }

    @Override
    public Tree visitRawText(RawTextTree node, List<Javadoc> body) {
        List<Javadoc> texts = visitText(node.getContent());
        if (texts.isEmpty()) {
            return new Javadoc.Text(randomId(), Markers.EMPTY, "");
        }
        // Return the last element; any preceding elements are added via visitDocComment's body list
        return texts.get(texts.size() - 1);
    }

    @Override
    public Tree visitEscape(EscapeTree node, List<Javadoc> body) {
        String escaped = node.getBody();
        if (cursor < source.length()) {
            // Advance cursor past the escape sequence in source
            int end = cursor;
            while (end < source.length() && end < cursor + escaped.length()) {
                end++;
            }
            String text = source.substring(cursor, end);
            cursor = end;
            return new Javadoc.Text(randomId(), Markers.EMPTY, text);
        }
        return new Javadoc.Text(randomId(), Markers.EMPTY, escaped);
    }

    private static String unicodeEscaped(char c) {
        return String.format("\\u%04X", (int) c);
    }

    /**
     * Consume the given {@code name} from the source, preserving any Unicode escape sequences (e.g. {@code \u00ef})
     * that the Java compiler expanded before the Javadoc parser saw the source. Returns the raw source representation
     * so that the printed output remains byte-for-byte identical to the input.
     */
    private String consumeNameWithUnicodeEscapes(String name) {
        StringBuilder raw = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (cursor < source.length() && source.charAt(cursor) != c &&
                    (source.startsWith(unicodeEscaped(c), cursor) || source.startsWith(unicodeEscaped(c).toLowerCase(), cursor))) {
                int escapedCharLength = unicodeEscaped(c).length();
                raw.append(source, cursor, cursor + escapedCharLength);
                cursor += escapedCharLength;
            } else {
                raw.append(c);
                cursor++;
            }
        }
        return raw.toString();
    }

    @Override
    public Tree visitThrows(ThrowsTree node, List<Javadoc> body) {
        boolean throwsKeyword = source.startsWith("@throws", cursor);
        sourceBefore(throwsKeyword ? "@throws" : "@exception");
        List<Javadoc> spaceBeforeExceptionName = whitespaceBefore();
        return new Javadoc.Throws(
                randomId(),
                Markers.EMPTY,
                throwsKeyword,
                spaceBeforeExceptionName,
                visitReference(node.getExceptionName(), body),
                convertMultiline(node.getDescription())
        );
    }

    @Override
    public Tree visitUnknownBlockTag(UnknownBlockTagTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@" + node.getTagName()));
        return new Javadoc.UnknownBlock(
                randomId(),
                Markers.EMPTY,
                node.getTagName(),
                convertMultiline(node.getContent())
        );
    }

    @Override
    public Tree visitUnknownInlineTag(UnknownInlineTagTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@" + node.getTagName()));
        return new Javadoc.UnknownInline(
                randomId(),
                Markers.EMPTY,
                node.getTagName(),
                convertMultiline(node.getContent()),
                endBrace()
        );
    }

    @Override
    public Tree visitUses(UsesTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("@uses"));
        return new Javadoc.Uses(randomId(), Markers.EMPTY,
                whitespaceBefore(),
                visitReference(node.getServiceType(), body),
                convertMultiline(node.getDescription())
        );
    }

    @Override
    public Tree visitValue(ValueTree node, List<Javadoc> body) {
        body.addAll(sourceBefore("{@value"));
        return new Javadoc.InlinedValue(
                randomId(),
                Markers.EMPTY,
                whitespaceBefore(),
                node.getReference() == null ? null : visitReference(node.getReference(), body),
                endBrace()
        );
    }

    private String sourceBeforeAsString(String delim) {
        if (cursor >= source.length()) {
            return "";
        }

        int endIndex = source.indexOf(delim, cursor);
        if (endIndex < 0) {
            throw new IllegalStateException("Expected to be able to find " + delim);
        }
        String prefix = source.substring(cursor, endIndex);
        cursor = endIndex + delim.length();
        return prefix;
    }

    private List<Javadoc> sourceBefore(String delim) {
        if (cursor >= source.length()) {
            return emptyList();
        }

        int endIndex = source.indexOf(delim, cursor);
        if (endIndex < 0) {
            throw new IllegalStateException("Expected to be able to find " + delim);
        }
        List<Javadoc> before = whitespaceBefore();
        cursor += delim.length();
        return before;
    }

    private String whitespaceBeforeAsString() {
        return whitespaceBeforeAsString(Character::isWhitespace);
    }

    /// Mirrors what javac's `JavadocTokenizer.getIndent` strips as a Javadoc's common indentation.
    private static boolean isInlineWhitespace(char c) {
        return c != '\n' && c != '\r' && Character.isWhitespace(c);
    }

    private String whitespaceBeforeAsString(Predicate<Character> whitespace) {
        if (cursor >= source.length()) {
            return "";
        }

        int i = cursor;
        for (; i < source.length(); i++) {
            if (!whitespace.test(source.charAt(i))) {
                break;
            }
        }
        String fmt = source.substring(cursor, i);
        cursor = i;
        return fmt;
    }

    private List<Javadoc> whitespaceBefore() {
        if (cursor >= source.length()) {
            return emptyList();
        }

        List<Javadoc> whitespace = new ArrayList<>();

        Javadoc.LineBreak lineBreak;
        while ((lineBreak = lineBreaks.remove(cursor + 1)) != null) {
            cursor++;
            whitespace.add(lineBreak);
        }

        StringBuilder space = new StringBuilder();
        for (; cursor < source.length() && Character.isWhitespace(source.charAt(cursor)); cursor++) {
            char c = source.charAt(cursor);
            if (c == '\n') {
                if (space.length() > 0) {
                    whitespace.add(new Javadoc.Text(randomId(), Markers.EMPTY, space.toString()));
                }
                space = new StringBuilder();

                lineBreak = lineBreaks.remove(cursor + 1);
                assert lineBreak != null;
                whitespace.add(lineBreak);
            } else {
                space.append(c);
            }
        }

        if (space.length() > 0) {
            whitespace.add(new Javadoc.Text(randomId(), Markers.EMPTY, space.toString()));
        }

        return whitespace;
    }

    private List<Javadoc> endBrace() {
        if (cursor < source.length()) {
            int tempCursor = cursor;
            List<Javadoc> end = whitespaceBefore();
            if (cursor < source.length() && source.charAt(cursor) == '}') {
                end = ListUtils.concat(end, new Javadoc.Text(randomId(), Markers.EMPTY, "}"));
                cursor++;
                return end;
            } else {
                cursor = tempCursor;
            }
        }
        return emptyList();
    }

    private List<Javadoc> convertMultiline(List<? extends DocTree> dts) {
        List<Javadoc> js = new ArrayList<>(dts.size());
        Javadoc.LineBreak lineBreak;
        while ((lineBreak = lineBreaks.remove(cursor + 1)) != null) {
            cursor++;
            js.add(lineBreak);
        }

        for (int i = 0; i < dts.size(); i++) {
            DocTree dt = dts.get(i);
            if (i > 0 && (dt instanceof DCTree.DCText || dt instanceof DCTree.DCRawText)) {
                // the whitespace is part of the text
                if (dt instanceof DCTree.DCText textNode) {
                    js.addAll(visitText(textNode.getBody()));
                } else {
                    js.addAll(visitText(((DCTree.DCRawText) dt).getContent()));
                }
            } else {
                while ((lineBreak = lineBreaks.remove(cursor + 1)) != null) {
                    cursor++;
                    js.add(lineBreak);
                }

                js.addAll(whitespaceBefore());
                if (dt instanceof DCTree.DCText textNode) {
                    js.addAll(visitText(textNode.getBody()));
                } else if (dt instanceof DCTree.DCRawText rawTextNode) {
                    js.addAll(visitText(rawTextNode.getContent()));
                } else if (dt instanceof DCTree.DCComment commentNode) {
                    js.addAll(visitText(commentNode.getBody()));
                } else {
                    js.add((Javadoc) scan(dt, emptyList()));
                }
            }
        }
        return js;
    }

    /**
     * A {@link J} may contain new lines in each {@link Space} and each new line will have a corresponding
     * {@link org.openrewrite.java.tree.Javadoc.LineBreak}.
     * <p>
     * This method collects the linebreaks associated to new lines in a Space, and removes the applicable linebreaks
     * from the map.
     */
    private List<Javadoc> lineBreaksInMultilineJReference() {
        @SuppressWarnings("SimplifyStreamApiCallChains")
        List<Integer> linebreakIndexes = lineBreaks.keySet().stream()
                .filter(o -> o <= cursor)
                .collect(toList());

        List<Javadoc> referenceLineBreaks = linebreakIndexes.stream()
                .sorted()
                .map(lineBreaks::get)
                .collect(toList());

        for (Integer key : linebreakIndexes) {
            lineBreaks.remove(key);
        }
        return referenceLineBreaks;
    }

    class JavaVisitor extends TreeScanner<J, Space> {

        @Override
        public J visitMemberSelect(MemberSelectTree node, Space fmt) {
            JCTree.JCFieldAccess fieldAccess = (JCTree.JCFieldAccess) node;
            Expression selected = (Expression) scan(fieldAccess.selected, Space.EMPTY);
            // Capture whitespace before the dot - this goes in JLeftPadded.before
            String whitespaceBeforeDot = sourceBeforeAsString(".");
            // Capture whitespace after the dot - this goes in Identifier.prefix
            String whitespaceAfterDot = whitespaceBeforeAsString();
            cursor += fieldAccess.name.toString().length();
            return new J.FieldAccess(randomId(), fmt, Markers.EMPTY,
                    selected,
                    new JLeftPadded<>(
                            Space.build(whitespaceBeforeDot, emptyList()),
                            new J.Identifier(randomId(),
                                    Space.build(whitespaceAfterDot, emptyList()),
                                    Markers.EMPTY,
                                    emptyList(),
                                    fieldAccess.name.toString(), null, null),
                            Markers.EMPTY),
                    typeMapping.type(node));
        }

        @Override
        public J visitIdentifier(IdentifierTree node, Space fmt) {
            String name = node.getName().toString();
            cursor += name.length();
            JavaType type = typeMapping.type(node);
            return new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(), name, type, null);
        }

        @Override
        public J visitPrimitiveType(PrimitiveTypeTree node, Space fmt) {
            JCTree.JCPrimitiveTypeTree primitiveType = (JCTree.JCPrimitiveTypeTree) node;
            String name = primitiveType.toString();
            cursor += name.length();
            return new J.Identifier(randomId(), fmt, Markers.EMPTY, emptyList(), name, typeMapping.primitive(primitiveType.typetag), null);
        }

        @Override
        public J visitArrayType(ArrayTypeTree node, Space fmt) {
            TypeTree elemType = (TypeTree) scan(node.getType(), Space.EMPTY);

            int saveCursor = cursor;
            Space before = whitespace();
            JLeftPadded<Space> dimension;
            if (source.startsWith("[", cursor)) {
                cursor++;
                dimension = JLeftPadded.build(Space.build(sourceBeforeAsString("]"), emptyList())).withBefore(before);
            } else if (source.startsWith("...", cursor)) {
                // Varargs (e.g. `Object...`) is array-typed; model it as a J.ArrayType and record
                // the `...` syntax with a marker so it round-trips and is structurally discoverable.
                cursor += 3;
                return new J.ArrayType(
                        randomId(),
                        fmt,
                        Markers.EMPTY.add(new Varargs(randomId())),
                        elemType,
                        null,
                        JLeftPadded.build(Space.EMPTY).withBefore(before),
                        typeMapping.type(node)
                );
            } else {
                cursor = saveCursor;
                return elemType.withPrefix(fmt);
            }

            return new J.ArrayType(
                    randomId(),
                    fmt,
                    Markers.EMPTY,
                    elemType,
                    null,
                    dimension,
                    typeMapping.type(node)
            );
        }

        private Space whitespace() {
            int nextNonWhitespace = indexOfNextNonWhitespace(cursor, source);
            if (nextNonWhitespace == cursor) {
                return EMPTY;
            }
            Space space = format(source, cursor, nextNonWhitespace);
            cursor = nextNonWhitespace;
            return space;
        }

        @Override
        public J visitParameterizedType(ParameterizedTypeTree node, Space fmt) {
            NameTree id = (NameTree) javaVisitor.scan(node.getType(), Space.EMPTY);
            List<JRightPadded<Expression>> expressions = new ArrayList<>(node.getTypeArguments().size());
            String spaceBeforeTypeParams = whitespaceBeforeAsString();
            cursor += 1; // skip '<', JavaDocVisitor does not interpret List <Integer> as Parameterized.
            int argsSize = node.getTypeArguments().size();
            for (int i = 0; i < argsSize; i++) {
                Space space = Space.build(whitespaceBeforeAsString(), emptyList());
                JRightPadded<Expression> expression = JRightPadded.build((Expression) javaVisitor.scan(node.getTypeArguments().get(i), space));
                Space after;
                if (i == argsSize - 1) {
                    after = Space.build(sourceBeforeAsString(">"), emptyList());
                } else {
                    after = Space.build(sourceBeforeAsString(","), emptyList());
                }
                expression = expression.withAfter(after);
                expressions.add(expression);
            }
            JContainer<Expression> typeArgs = JContainer.build(expressions)
                    .withBefore(Space.build(spaceBeforeTypeParams, emptyList()));
            return new J.ParameterizedType(randomId(), fmt, Markers.EMPTY, id, typeArgs, typeMapping.type(node));
        }

        @Override
        public J visitWildcard(WildcardTree node, Space fmt) {
            cursor++; // skip '?'

            JCTree.JCWildcard wildcard = (JCTree.JCWildcard) node;
            JLeftPadded<J.Wildcard.Bound> bound = null;

            if (wildcard.kind.kind != null) {
                switch (wildcard.kind.kind) {
                    case EXTENDS:
                        bound = JLeftPadded.build(J.Wildcard.Bound.Extends).withBefore(whitespace());
                        cursor += "extends".length();
                        break;
                    case SUPER:
                        bound = JLeftPadded.build(J.Wildcard.Bound.Super).withBefore(whitespace());
                        cursor += "super".length();
                        break;
                }
            }

            NameTree boundedType = null;
            if (wildcard.inner != null) {
                boundedType = (NameTree) scan(wildcard.inner, whitespace());
            }

            return new J.Wildcard(randomId(), fmt, Markers.EMPTY, bound, boundedType);
        }
    }
}
