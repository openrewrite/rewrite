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
package org.openrewrite.xml;

import org.openrewrite.internal.ListUtils;
import org.openrewrite.xml.tree.Content;
import org.openrewrite.xml.tree.Xml;

import java.util.ArrayList;
import java.util.List;

public class RemoveContentVisitor<P> extends XmlVisitor<P> {

    private final Content scope;
    private final boolean removeEmptyAncestors;
    private final boolean removePrecedingComment;

    public RemoveContentVisitor(Content tag, boolean removeEmptyAncestors, boolean removePrecedingComment) {
        this.scope = tag;
        this.removeEmptyAncestors = removeEmptyAncestors;
        this.removePrecedingComment = removePrecedingComment;
    }

    @Override
    public Xml visitDocuments(Xml.Documents documents, P p) {
        Xml.Documents d = (Xml.Documents) super.visitDocuments(documents, p);
        for (int i = 0; i < d.getDocuments().size(); i++) {
            if (scope.isScope(d.getDocuments().get(i).getRoot())) {
                return withoutDocument(d, i);
            }
        }
        return d;
    }

    /// Removes a top-level element of an HTML page with its document, keeping what precedes it: in the next
    /// document's prolog, or after the last element in a document without a root. A page left with one document
    /// is a [Xml.Document], as it would parse.
    private static Xml withoutDocument(Xml.Documents documents, int index) {
        List<Xml.Document> docs = new ArrayList<>(documents.getDocuments());
        Xml.Document removed = docs.remove(index);
        Xml.Prolog removedProlog = removed.getProlog();
        if (index < docs.size()) {
            Xml.Document next = docs.get(index);
            docs.set(index, next
                    .withPrefix(removed.getPrefix())
                    .withProlog(next.getProlog()
                            .withXmlDecl(removedProlog.getXmlDecl() == null ?
                                    next.getProlog().getXmlDecl() : removedProlog.getXmlDecl())
                            .withMisc(ListUtils.concatAll(removedProlog.getMisc(), next.getProlog().getMisc()))));
        } else if (removedProlog.getMisc().isEmpty()) {
            docs.set(index - 1, docs.get(index - 1).withEof(removed.getEof()));
        } else {
            docs.add(removed.withRoot(null));
        }
        if (docs.size() > 1) {
            return documents.withDocuments(docs);
        }
        return docs.get(0)
                .withId(documents.getId())
                .withMarkers(documents.getMarkers())
                .withCharsetBomMarked(documents.isCharsetBomMarked())
                .withChecksum(documents.getChecksum());
    }

    @Override
    public Xml visitTag(Xml.Tag tag, P p) {
        Xml.Tag t = (Xml.Tag) super.visitTag(tag, p);

        if (t.getContent() != null) {
            for (Content content : t.getContent()) {
                if (scope.isScope(content)) {
                    List<Content> contents = new ArrayList<>(t.getContent());
                    int indexOf = contents.indexOf(content);
                    contents.remove(indexOf);
                    while (removePrecedingComment && content instanceof Xml.Tag && indexOf < contents.size() &&
                           contents.get(indexOf) instanceof Xml.Comment && !contents.get(indexOf).getPrefix().contains("\n")) {
                        contents.remove(indexOf);
                    }

                    if (indexOf < contents.size() && content.getPrefix().contains("\n") &&
                        !contents.get(indexOf).getPrefix().contains("\n")) {
                        contents.set(indexOf, (Content) contents.get(indexOf).withPrefix(content.getPrefix()));
                    }

                    if (removePrecedingComment && 0 < indexOf && contents.get(indexOf - 1) instanceof Xml.Comment &&
                        !isTrailingComment(contents, indexOf - 1)) {
                        doAfterVisit(new RemoveContentVisitor<>(contents.get(indexOf - 1), true, removePrecedingComment));
                    }

                    if (removeEmptyAncestors && contents.isEmpty() && t.getAttributes().isEmpty()) {
                        if (getCursor().getParentOrThrow().getValue() instanceof Xml.Document) {
                            return t.withContent(null).withClosing(null);
                        } else {
                            doAfterVisit(new RemoveContentVisitor<>(t, true, removePrecedingComment));
                        }
                    } else {
                        return t.withContent(contents);
                    }
                }
            }
        }

        return t;
    }

    /**
     * A comment that shares a line with the sibling before it documents that sibling, not the one after it.
     */
    private static boolean isTrailingComment(List<Content> contents, int index) {
        return 0 < index && !contents.get(index).getPrefix().contains("\n");
    }
}
