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

    @Override
    public Xml visitProlog(Xml.Prolog prolog, P p) {
        Xml.Prolog pl = (Xml.Prolog) super.visitProlog(prolog, p);
        List<Misc> misc = new ArrayList<>(pl.getMisc());
        for (int i = 0; i < misc.size(); i++) {
            Misc removed = misc.get(i);
            if (scope.isScope(removed)) {
                misc.remove(i);
                if (i < misc.size() && removed.getPrefix().contains("\n") && !misc.get(i).getPrefix().contains("\n")) {
                    misc.set(i, (Misc) misc.get(i).withPrefix(removed.getPrefix()));
                }
                return pl.withMisc(misc);
            }
        }
        return pl;
    }

    /**
     * A comment that shares a line with the sibling before it documents that sibling, not the one after it.
     */
    private static boolean isTrailingComment(List<Content> contents, int index) {
        return 0 < index && !contents.get(index).getPrefix().contains("\n");
    }
}
