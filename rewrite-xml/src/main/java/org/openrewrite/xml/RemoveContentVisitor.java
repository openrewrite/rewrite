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

import org.jspecify.annotations.Nullable;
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
    public Xml visitDocument(Xml.Document document, P p) {
        Xml.Document d = (Xml.Document) super.visitDocument(document, p);
        // A document keeps its only element, as an XML document must have a root
        if (scope instanceof Xml.Tag && d.getRoots().stream().filter(Xml.Tag.class::isInstance).count() == 1) {
            return d;
        }
        List<Content> roots = removeScope(d.getRoots());
        return roots == null ? d : d.withRoots(roots);
    }

    @Override
    public Xml visitTag(Xml.Tag tag, P p) {
        Xml.Tag t = (Xml.Tag) super.visitTag(tag, p);
        if (t.getContent() == null) {
            return t;
        }
        List<Content> contents = removeScope(t.getContent());
        if (contents == null) {
            return t;
        }
        if (removeEmptyAncestors && contents.isEmpty() && t.getAttributes().isEmpty()) {
            if (getCursor().getParentOrThrow().getValue() instanceof Xml.Document) {
                return t.withContent(null).withClosing(null);
            }
            doAfterVisit(new RemoveContentVisitor<>(t, true, removePrecedingComment));
            return t;
        }
        return t.withContent(contents);
    }

    private @Nullable List<Content> removeScope(List<? extends Content> siblings) {
        for (Content content : siblings) {
            if (scope.isScope(content)) {
                List<Content> contents = new ArrayList<>(siblings);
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
                return contents;
            }
        }
        return null;
    }

    /**
     * A comment that shares a line with the sibling before it documents that sibling, not the one after it.
     */
    private static boolean isTrailingComment(List<Content> contents, int index) {
        return 0 < index && !contents.get(index).getPrefix().contains("\n");
    }
}
