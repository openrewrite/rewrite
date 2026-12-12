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
import org.openrewrite.xml.tree.Misc;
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
    public Xml visitTag(Xml.Tag tag, P p) {
        Xml.Tag t = (Xml.Tag) super.visitTag(tag, p);
        List<Content> contents = t.getContent() == null ? null : this.<Content>withoutScope(t.getContent());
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

    @Override
    public Xml visitDocument(Xml.Document document, P p) {
        Xml.Document d = (Xml.Document) super.visitDocument(document, p);
        if (scope.isScope(d.getRoot())) {
            return withoutRoot(d);
        }
        List<Misc> misc = document.getProlog().getMisc();
        if (document.getProlog().getXmlDecl() == null && !misc.isEmpty() && scope.isScope(misc.get(0))) {
            return withFirstNodePrefix(d, misc.get(0).getPrefix());
        }
        return d;
    }

    /// A page with elements before its root, which only HTML has, makes the last of them its root. Comments and JSP
    /// elements after that element move to `eof`, where they follow the root; text cannot follow the root, so a
    /// page with text there keeps its root.
    private Xml.Document withoutRoot(Xml.Document d) {
        List<Misc> misc = d.getProlog().getMisc();
        int newRoot = misc.size() - 1;
        while (0 <= newRoot && !(misc.get(newRoot) instanceof Xml.Tag)) {
            newRoot--;
        }
        if (newRoot < 0) {
            return d;
        }
        StringBuilder afterRoot = new StringBuilder();
        for (int i = newRoot + 1; i < misc.size(); i++) {
            Misc node = misc.get(i);
            if (node instanceof Xml.CharData || node instanceof Xml.DocTypeDecl) {
                return d;
            }
            boolean documentsRemovedRoot = i == misc.size() - 1 && node instanceof Xml.Comment &&
                                           !isTrailingComment(misc, i);
            if (!(removePrecedingComment && documentsRemovedRoot)) {
                afterRoot.append(node.print(getCursor()));
            }
        }
        return d.withProlog(d.getProlog().withMisc(new ArrayList<>(misc.subList(0, newRoot))))
                .withRoot((Xml.Tag) misc.get(newRoot))
                .withEof(afterRoot + d.getEof());
    }

    private static Xml.Document withFirstNodePrefix(Xml.Document d, String prefix) {
        List<Misc> misc = d.getProlog().getMisc();
        if (misc.isEmpty()) {
            Xml.@Nullable Tag root = d.getRoot();
            return root == null ? d : d.withRoot(root.withPrefix(prefix));
        }
        List<Misc> withPrefix = new ArrayList<>(misc);
        withPrefix.set(0, (Misc) misc.get(0).withPrefix(prefix));
        return d.withProlog(d.getProlog().withMisc(withPrefix));
    }

    @Override
    public Xml visitProlog(Xml.Prolog prolog, P p) {
        Xml.Prolog pl = (Xml.Prolog) super.visitProlog(prolog, p);
        List<Misc> misc = withoutScope(pl.getMisc());
        return misc == null ? pl : pl.withMisc(misc);
    }

    /// The siblings without the removed node, which hands its line break to the node after it, or `null` when the
    /// removed node is not among them.
    @SuppressWarnings("unchecked")
    private <T extends Xml> @Nullable List<T> withoutScope(List<? extends T> siblings) {
        int indexOf = 0;
        while (indexOf < siblings.size() && !scope.isScope(siblings.get(indexOf))) {
            indexOf++;
        }
        if (indexOf == siblings.size()) {
            return null;
        }
        List<T> remaining = new ArrayList<>(siblings);
        T removed = remaining.remove(indexOf);
        while (removePrecedingComment && removed instanceof Xml.Tag && indexOf < remaining.size() &&
               remaining.get(indexOf) instanceof Xml.Comment && !remaining.get(indexOf).getPrefix().contains("\n")) {
            remaining.remove(indexOf);
        }

        if (indexOf < remaining.size() && removed.getPrefix().contains("\n") &&
            !remaining.get(indexOf).getPrefix().contains("\n")) {
            remaining.set(indexOf, (T) remaining.get(indexOf).withPrefix(removed.getPrefix()));
        }

        if (removePrecedingComment && 0 < indexOf && remaining.get(indexOf - 1) instanceof Xml.Comment &&
            !isTrailingComment(remaining, indexOf - 1)) {
            doAfterVisit(new RemoveContentVisitor<>((Xml.Comment) remaining.get(indexOf - 1), true,
                    removePrecedingComment));
        }
        return remaining;
    }

    /**
     * A comment that shares a line with the sibling before it documents that sibling, not the one after it.
     */
    private static boolean isTrailingComment(List<? extends Xml> siblings, int index) {
        return 0 < index && !siblings.get(index).getPrefix().contains("\n");
    }
}
