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
package org.openrewrite.yaml;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.FormattingListener;
import org.openrewrite.SourceFile;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.ToBeRemoved;
import org.openrewrite.yaml.cleanup.RemoveUnusedVisitor;
import org.openrewrite.yaml.format.AutoFormatVisitor;
import org.openrewrite.yaml.tree.Yaml;
import org.openrewrite.yaml.tree.YamlKey;

import javax.annotation.CheckReturnValue;

public class YamlVisitor<P> extends TreeVisitor<Yaml, P> {

    @Override
    public boolean isAcceptable(SourceFile sourceFile, P p) {
        return sourceFile instanceof Yaml.Documents;
    }

    @Override
    public String getLanguage() {
        return "yaml";
    }

    /// @deprecated Passes `getCursor()` as the parent, which fails when formatting the visited element itself.
    /// Use [#maybeAutoFormat(Yaml, Yaml, Yaml, Object, Cursor)] with the cursor of its parent.
    @Deprecated
    @ToBeRemoved(after = "2027-04-02", reason = "Passes the wrong parent cursor")
    @CheckReturnValue
    public <Y2 extends Yaml> Y2 maybeAutoFormat(Y2 before, Y2 after, P p) {
        return maybeAutoFormat(before, after, p, getCursor());
    }

    /// @deprecated Use [#maybeAutoFormat(Yaml, Yaml, Yaml, Object, Cursor)].
    @Deprecated
    @ToBeRemoved(after = "2027-04-02", reason = "Only called by the overload without a cursor")
    @CheckReturnValue
    public <Y2 extends Yaml> Y2 maybeAutoFormat(Y2 before, Y2 after, P p, Cursor cursor) {
        return maybeAutoFormat(before, after, null, p, cursor);
    }

    @SuppressWarnings({"unchecked", "ConstantConditions"})
    @CheckReturnValue
    public <Y2 extends Yaml> Y2 maybeAutoFormat(Y2 before, Y2 after, @Nullable Yaml stopAfter, P p, Cursor cursor) {
        if (before != after) {
            FormattingListener.beforeFormat(after, stopAfter, cursor);
            return (Y2) new AutoFormatVisitor<>(stopAfter).visit(after, p, cursor);
        }
        return after;
    }

    /// @deprecated Passes `getCursor()` as the parent, which fails when formatting the visited element itself.
    /// Use [#autoFormat(Yaml, Object, Cursor)] with the cursor of its parent.
    @Deprecated
    @ToBeRemoved(after = "2027-04-02", reason = "Passes the wrong parent cursor")
    @CheckReturnValue
    public <Y2 extends Yaml> Y2 autoFormat(Y2 y, P p) {
        return autoFormat(y, p, getCursor());
    }

    @CheckReturnValue
    public <Y2 extends Yaml> Y2 autoFormat(Y2 y, P p, Cursor cursor) {
        return autoFormat(y, null, p, cursor);
    }

    @SuppressWarnings({"ConstantConditions", "unchecked"})
    @CheckReturnValue
    public <Y2 extends Yaml> Y2 autoFormat(Y2 y, @Nullable Yaml stopAfter, P p, Cursor cursor) {
        FormattingListener.beforeFormat(y, stopAfter, cursor);
        return (Y2) new AutoFormatVisitor<>(stopAfter).visit(y, p, cursor);
    }

    public Yaml visitDocuments(Yaml.Documents documents, P p) {
        return documents.withDocuments(ListUtils.map(documents.getDocuments(), d -> visitAndCast(d, p)))
                .withMarkers(visitMarkers(documents.getMarkers(), p));
    }

    public Yaml visitDocument(Yaml.Document document, P p) {
        return document
                .withDirectives(ListUtils.map(document.getDirectives(), d -> visitAndCast(d, p)))
                .withBlock((Yaml.Block) visit(document.getBlock(), p))
                .withEnd((Yaml.Document.End) visit(document.getEnd(), p))
                .withMarkers(visitMarkers(document.getMarkers(), p));
    }

    public Yaml visitDirective(Yaml.Directive directive, P p) {
        return directive.withMarkers(visitMarkers(directive.getMarkers(), p));
    }

    public Yaml visitDocumentEnd(Yaml.Document.End end, P p) {
        return end.withMarkers(visitMarkers(end.getMarkers(), p));
    }

    public Yaml visitMapping(Yaml.Mapping mapping, P p) {
        return mapping
                .withTag(visitAndCast(mapping.getTag(), p))
                .withEntries(ListUtils.map(mapping.getEntries(), e -> visitAndCast(e, p)))
                .withMarkers(visitMarkers(mapping.getMarkers(), p));
    }

    public Yaml visitMappingEntry(Yaml.Mapping.Entry entry, P p) {
        Yaml.Mapping.Entry e = entry;
        Yaml visitedKey = (Yaml) visit(e.getKey(), p);
        if (visitedKey instanceof YamlKey) {
            e = e.withKey((YamlKey) visitedKey);
        }
        e = e.withValue(visitAndCast(e.getValue(), p));
        return e.withMarkers(visitMarkers(e.getMarkers(), p));
    }

    public Yaml visitScalar(Yaml.Scalar scalar, P p) {
        return scalar
                .withAnchor(visitAndCast(scalar.getAnchor(), p))
                .withTag(visitAndCast(scalar.getTag(), p))
                .withMarkers(visitMarkers(scalar.getMarkers(), p));
    }

    public Yaml visitSequence(Yaml.Sequence sequence, P p) {
        return sequence
                .withTag(visitAndCast(sequence.getTag(), p))
                .withEntries(ListUtils.map(sequence.getEntries(), e -> visitAndCast(e, p)))
                .withMarkers(visitMarkers(sequence.getMarkers(), p));
    }

    public Yaml visitSequenceEntry(Yaml.Sequence.Entry entry, P p) {
        return entry.withBlock(visitAndCast(entry.getBlock(), p))
                .withMarkers(visitMarkers(entry.getMarkers(), p));
    }

    public Yaml visitAnchor(Yaml.Anchor anchor, P p) {
        return anchor.withMarkers(visitMarkers(anchor.getMarkers(), p));
    }

    public Yaml visitAlias(Yaml.Alias alias, P p) {
        return alias.withAnchor(visitAndCast(alias.getAnchor(), p))
                .withMarkers(visitMarkers(alias.getMarkers(), p));
    }

    public Yaml visitTag(Yaml.Tag tag, P p) {
        return tag.withMarkers(visitMarkers(tag.getMarkers(), p));
    }

    public void removeUnused(@Nullable Cursor cursorParent) {
        if (getAfterVisit().stream().noneMatch(RemoveUnusedVisitor.class::isInstance)) {
            doAfterVisit(new RemoveUnusedVisitor<>(cursorParent));
        }
    }
}
