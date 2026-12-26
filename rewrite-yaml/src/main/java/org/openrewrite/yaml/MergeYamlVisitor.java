/*
 * Copyright 2021 the original author or authors.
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

import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.style.GeneralFormatStyle;
import org.openrewrite.style.Style;
import org.openrewrite.yaml.MergeYaml.InsertMode;
import org.openrewrite.yaml.internal.MultilineScalarIndents;
import org.openrewrite.yaml.marker.TagBeforeAnchor;
import org.openrewrite.yaml.trait.BlockScalar;
import org.openrewrite.yaml.tree.Yaml;
import org.openrewrite.yaml.tree.YamlKey;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.openrewrite.Cursor.ROOT_VALUE;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.internal.ListUtils.*;
import static org.openrewrite.internal.StringUtils.*;
import static org.openrewrite.yaml.MergeYaml.InsertMode.*;
import static org.openrewrite.yaml.MergeYaml.REMOVE_DOCUMENT_PREFIX;
import static org.openrewrite.yaml.MergeYaml.REMOVE_PREFIX;

/**
 * Visitor class to merge two yaml files.
 * <p>
 * Apply this visitor to the enclosing {@link Yaml.Documents} or {@link Yaml.Document} rather than to just the block
 * being merged into; an inline comment that has to move onto a newly inserted element is stored on an element that
 * follows the merged block, which can be an element much higher in the tree, and is left behind otherwise.
 *
 * @param <P> An input object that is passed to every visit method.
 * @implNote Loops recursively through the documents, for every part a new MergeYamlVisitor instance will be created.
 * As inline comments are put on the prefix of the next element (which can be an item very much higher in the tree),
 * the following solutions are chosen to merge the comments as well:
 * <ul>
 * <li>when an element has new items, the comment of the next element is copied to the previous element
 * <li>the original comment will be removed (either by traversing the children or by using cursor messages)
 */
@RequiredArgsConstructor
public class MergeYamlVisitor<P> extends YamlVisitor<P> {

    private static final String REMOVE_ENTRY_PREFIX = "org.openrewrite.yaml.MergeYamlVisitor.removeEntryPrefix";

    private static final Pattern LINE_BREAK = Pattern.compile("\\R");
    private static final Pattern BLANK_LINE = Pattern.compile("(?>\\R)[ \\t]*(?>\\R)");

    private final Yaml existing;
    private final Yaml incoming;
    private final boolean acceptTheirs;

    @Nullable
    private final String objectIdentifyingProperty;

    @Nullable
    private final InsertMode insertMode;

    @Nullable
    private final String insertProperty;

    private boolean shouldAutoFormat = true;

    private MultilineScalarIndents multilineScalarIndents = new MultilineScalarIndents();

    @Nullable
    private String linebreak = null;

    private String linebreak() {
        if (linebreak == null) {
            linebreak = Optional.ofNullable(getCursor().firstEnclosing(Yaml.Documents.class))
                    .map(docs -> Style.from(GeneralFormatStyle.class, docs))
                    .map(format -> format.isUseCRLFNewLines() ? "\r\n" : "\n")
                    .orElse("\n");
        }
        return linebreak;
    }

    public MergeYamlVisitor(Yaml.Block block, Yaml incoming, boolean acceptTheirs, @Nullable String objectIdentifyingProperty, boolean shouldAutoFormat, @Nullable InsertMode insertMode, @Nullable String insertProperty) {
        this(block, incoming, acceptTheirs, objectIdentifyingProperty, insertMode, insertProperty);
        this.shouldAutoFormat = shouldAutoFormat;
    }

    private MergeYamlVisitor<P> nested(Yaml.Block block, Yaml incoming) {
        MergeYamlVisitor<P> nested = new MergeYamlVisitor<>(block, incoming, acceptTheirs, objectIdentifyingProperty,
                shouldAutoFormat, insertMode, insertProperty);
        nested.multilineScalarIndents = multilineScalarIndents;
        return nested;
    }

    private <Y extends Yaml> Y autoFormatMultiline(Y y, P p, Cursor cursor) {
        return multilineScalarIndents.applyDuring(cursor, () -> autoFormat(y, p, cursor));
    }

    @Override
    public Yaml visitDocument(Yaml.Document document, P p) {
        Yaml y = super.visitDocument(document, p);
        if (!(y instanceof Yaml.Document)) {
            return y;
        }
        Yaml.Document d = (Yaml.Document) y;
        if (getCursor().getMessage(REMOVE_DOCUMENT_PREFIX, false)) {
            d = d.withPrefix("");
        }
        if (getCursor().getMessage(REMOVE_PREFIX, false)) {
            d = removeInlineCommentFromEnd(d);
            if (d.getEnd().getPrefix().isEmpty() && preserveDocumentSeparator(document)) {
                d = d.withEnd(d.getEnd().withPrefix(linebreak()));
            }
        }
        return d;
    }

    @Override
    public Yaml visitScalar(Yaml.Scalar existingScalar, P p) {
        if (existing.isScope(existingScalar) && incoming instanceof Yaml.Scalar) {
            return mergeScalar(existingScalar, (Yaml.Scalar) incoming);
        }
        return super.visitScalar(existingScalar, p);
    }

    @Override
    public Yaml visitSequence(Yaml.Sequence existingSeq, P p) {
        if (existing.isScope(existingSeq)) {
            if (incoming instanceof Yaml.Mapping) {
                // Distribute the incoming mapping to each entry in the sequence
                return existingSeq.withEntries(map(existingSeq.getEntries(), (i, existingSeqEntry) ->
                        existingSeqEntry.withBlock((Yaml.Block)
                                nested(existingSeqEntry.getBlock(), incoming)
                                        .visitNonNull(existingSeqEntry.getBlock(), p, new Cursor(getCursor(), existingSeqEntry))
                        )
                ));
            } else if (incoming instanceof Yaml.Sequence) {
                return mergeSequence(existingSeq, (Yaml.Sequence) incoming, p, getCursor());
            }
        }
        return super.visitSequence(existingSeq, p);
    }

    @Override
    public Yaml visitMapping(Yaml.Mapping existingMapping, P p) {
        if (existing.isScope(existingMapping) && incoming instanceof Yaml.Mapping) {
            Yaml.Mapping mapping = mergeMapping(existingMapping, (Yaml.Mapping) incoming, p, getCursor());

            Map<UUID, BoundaryRepair> repairs = getCursor().pollMessage(SIBLING_BOUNDARY_REPAIR);
            if (repairs != null) {
                mapping = applySiblingBoundaryRepair(mapping, repairs);
            }

            if (getCursor().getMessage(REMOVE_PREFIX, false)) {
                List<Yaml.Mapping.Entry> entries = ((Yaml.Mapping) getCursor().getValue()).getEntries();
                return mapping.withEntries(mapLast(mapping.getEntries(), it ->
                        it.withPrefix(linebreak() + substringOfAfterFirstLineBreak(entries.get(entries.size() - 1).getPrefix()))));
            }

            return removeCopiedEntryComments(mapping, getCursor());
        }
        Yaml y = super.visitMapping(existingMapping, p);
        if (y instanceof Yaml.Mapping && getCursor().getMessage(REMOVE_PREFIX, false)) {
            return removeInlineCommentFromLastEntry((Yaml.Mapping) y);
        }
        return y instanceof Yaml.Mapping ? removeCopiedEntryComments((Yaml.Mapping) y, getCursor()) : y;
    }

    static Yaml.Mapping removeCopiedEntryComments(Yaml.Mapping mapping, Cursor cursor) {
        List<UUID> entries = cursor.pollMessage(REMOVE_ENTRY_PREFIX);
        return entries == null ? mapping : mapping.withEntries(map(mapping.getEntries(), entry ->
                entries.contains(entry.getId()) ? entry.withPrefix(removeInlineComment(entry.getPrefix())) : entry));
    }

    private Yaml.Mapping applySiblingBoundaryRepair(Yaml.Mapping mapping, Map<UUID, BoundaryRepair> repairs) {
        List<Yaml.Mapping.Entry> patched = new ArrayList<>(mapping.getEntries());
        String lineBreak = linebreak();
        for (int i = 0; i < patched.size() - 1; i++) {
            if (repairs.get(patched.get(i).getId()) == BoundaryRepair.BLOCK_TO_PLAIN) {
                Yaml.Mapping.Entry next = patched.get(i + 1);
                if (!next.getPrefix().startsWith("\n") && !next.getPrefix().startsWith("\r")) {
                    patched.set(i + 1, next.withPrefix(lineBreak + next.getPrefix()));
                }
            }
        }
        return mapping.withEntries(patched);
    }

    private static boolean keyMatches(Yaml.Mapping.@Nullable Entry e1, Yaml.Mapping.@Nullable Entry e2) {
        return e1 != null && e2 != null && e1.getKey().getValue().equals(e2.getKey().getValue());
    }

    private boolean keyMatches(Yaml.Mapping m1, Yaml.Mapping m2) {
        return identifyingValues(m2).findAny()
                .map(nameToAdd -> identifyingValues(m1).anyMatch(nameToAdd::equals))
                .orElse(false);
    }

    private Stream<String> identifyingValues(Yaml.Mapping mapping) {
        return mapping.getEntries().stream()
                .filter(e -> objectIdentifyingProperty != null && objectIdentifyingProperty.equals(e.getKey().getValue()))
                .filter(e -> e.getValue() instanceof Yaml.Scalar)
                .map(e -> ((Yaml.Scalar) e.getValue()).getValue());
    }

    private Yaml.Mapping mergeMapping(Yaml.Mapping m1, Yaml.Mapping m2, P p, Cursor cursor) {
        if (isFlowMapping(m1)) {
            Yaml.Block incomingMapping = toFlowBlock(m2);
            if (incomingMapping != null) {
                return mergeIntoFlowMapping(m1, (Yaml.Mapping) incomingMapping, p, cursor);
            }
        }

        // The commas and comments between the keys of a flow mapping are on the prefixes
        List<Yaml.Mapping.Entry> incomingEntries = isFlowMapping(m2) ?
                map(m2.getEntries(), it -> it.withPrefix(linebreak())) : m2.getEntries();

        // Merge same key, different value together
        List<Yaml.Mapping.Entry> mergedEntries = map(m1.getEntries(), existingEntry -> {
            for (Yaml.Mapping.Entry incomingEntry : incomingEntries) {
                if (keyMatches(existingEntry, incomingEntry)) {
                    Yaml.Block value = incomingEntry.getValue();
                    if (shouldAutoFormat && incomingEntry.getValue() instanceof Yaml.Scalar && hasLineBreak(((Yaml.Scalar) value).getValue())) {
                        Yaml.Scalar multiline = multilineScalarIndents.add((Yaml.Scalar) value, false,
                                calculateMultilineIndent(incomingEntry, 0));
                        value = autoFormatMultiline(multiline, p, getCursor());
                    }
                    Yaml mergedYaml = nested(existingEntry.getValue(), value)
                            .visitNonNull(existingEntry.getValue(), p, new Cursor(cursor, existingEntry));
                    return existingEntry.withValue((Yaml.Block) mergedYaml);
                }
            }
            return existingEntry;
        });

        // The indentation of the existing entries, so newly added entries can be aligned to match them.
        // `autoFormat` derives indentation from the file's auto-detected indent size, which does not
        // necessarily match a block whose actual indentation deviates from that size.
        int existingIndent = shouldAutoFormat ? blockIndent(m1, cursor) : -1;

        // Transform new entries with spacing, remove entries already existing in original mapping
        List<Yaml.Mapping.Entry> newEntries = map(incomingEntries, it -> {
            for (Yaml.Mapping.Entry existingEntry : m1.getEntries()) {
                if (keyMatches(existingEntry, it)) {
                    return null;
                }
            }
            if (!shouldAutoFormat) {
                return it;
            }
            return alignToIndent(autoFormatMultiline(addMultilineScalarIndents(it, 0), p, cursor), existingIndent);
        });

        // Merge existing and new entries together
        ListConcat<Yaml.Mapping.Entry> mutatedEntries = concatAll(mergedEntries, newEntries, it -> it.getKey().getValue());

        // copy comment to previous element if needed
        if (m1.getEntries().size() < mutatedEntries.ls.size() && !getCursor().isRoot()) {
            // If newly entries are inserted somewhere, but not the last entry nor at the document root, we can be sure no changes to the rest of the tree is needed
            if (mutatedEntries.lastNewlyAddedItemIndex != -1 && mutatedEntries.lastNewlyAddedItemIndex < mutatedEntries.ls.size() - 1) {
                Yaml.Mapping.Entry afterInsertEntry = mutatedEntries.ls.get(mutatedEntries.lastNewlyAddedItemIndex + 1);

                // Check if merge is done on the very first key of the yaml file
                Cursor parent = getCursor().getParentOrThrow();
                if (mutatedEntries.firstNewlyAddedItemIndex == 0 && parent.getValue() instanceof Yaml.Document &&
                        ((Yaml.Mapping) ((Yaml.Document) parent.getValue()).getBlock()).getEntries().equals(((Yaml.Mapping) existing).getEntries())) {
                    Yaml.Document document = parent.getValue();
                    String leading = afterInsertEntry.getPrefix();
                    if (!document.isExplicit()) {
                        leading = document.getPrefix() + leading;
                        parent.putMessage(REMOVE_DOCUMENT_PREFIX, true);
                    }
                    String header = documentHeader(leading, document.isExplicit());
                    mutatedEntries.ls.set(mutatedEntries.firstNewlyAddedItemIndex, mutatedEntries.ls.get(0).withPrefix(header));
                    mutatedEntries.ls.set(mutatedEntries.lastNewlyAddedItemIndex + 1, afterInsertEntry.withPrefix(linebreak() + leading.substring(header.length())));
                } else {
                    Yaml.Mapping.Entry firstNewlyAddedEntry = mutatedEntries.ls.get(mutatedEntries.firstNewlyAddedItemIndex);
                    String partOne = substringOfBeforeFirstLineBreak(afterInsertEntry.getPrefix());
                    String partTwo = substringOfAfterFirstLineBreak(afterInsertEntry.getPrefix());

                    if (insertMode == Before && partOne.isEmpty() && hasLineBreak(partTwo) && !partTwo.contains("#")) {
                        mutatedEntries.ls.set(mutatedEntries.lastNewlyAddedItemIndex + 1, afterInsertEntry.withPrefix(firstNewlyAddedEntry.getPrefix()));
                        mutatedEntries.ls.set(mutatedEntries.firstNewlyAddedItemIndex, firstNewlyAddedEntry.withPrefix(afterInsertEntry.getPrefix()));
                    } else {
                        String newFirstPrefix = partOne + firstNewlyAddedEntry.getPrefix();
                        if (afterInsertEntry.getPrefix().isEmpty() && partOne.isEmpty() && newFirstPrefix.startsWith("\n")) {
                            // Remove leading newline since the previous element already provides line separation
                            newFirstPrefix = newFirstPrefix.substring(1);
                        }

                        mutatedEntries.ls.set(mutatedEntries.firstNewlyAddedItemIndex, firstNewlyAddedEntry.withPrefix(newFirstPrefix));
                        mutatedEntries.ls.set(mutatedEntries.lastNewlyAddedItemIndex + 1, afterInsertEntry.withPrefix(linebreak() + partTwo));
                    }
                }
            } else {
                String comment = takeTrailingComment();
                if (!comment.isEmpty()) {
                    int firstNew = mutatedEntries.firstNewlyAddedItemIndex == -1 ? m1.getEntries().size() : mutatedEntries.firstNewlyAddedItemIndex;
                    Yaml.Mapping.Entry first = mutatedEntries.ls.get(firstNew);
                    mutatedEntries.ls.set(firstNew, first.withPrefix(comment + first.getPrefix()));
                }
            }
        }

        if (insertMode != Before) {
            removePrefixForDirectChildren(m1.getEntries(), mutatedEntries.ls);
        }

        return m1.withEntries(mutatedEntries.ls);
    }

    private String takeTrailingComment() {
        // The trailing comment belongs to the next sibling of the nearest ancestor
        // with a following entry, which need not be the last entry in that mapping.
        Cursor child = getCursor();
        Cursor c = child.getParentOrThrow();
        Yaml.Mapping.Entry commentOwner = null;
        while (!(c.getValue() instanceof Yaml.Document) && !ROOT_VALUE.equals(c.getValue())) {
            if (c.getValue() instanceof Yaml.Sequence && child.getValue() instanceof Yaml.Sequence.Entry &&
                    !isLastEntry((Yaml.Sequence) c.getValue(), child.getValue())) {
                // The comment is on the prefix of the following sequence entry, which nothing here can remove
                return "";
            }
            if (c.getValue() instanceof Yaml.Mapping && child.getValue() instanceof Yaml.Mapping.Entry) {
                List<Yaml.Mapping.Entry> entries = ((Yaml.Mapping) c.getValue()).getEntries();
                Yaml.Mapping.Entry ancestor = child.getValue();
                for (int i = 0; i < entries.size() - 1; i++) {
                    if (entries.get(i).getId().equals(ancestor.getId())) {
                        commentOwner = entries.get(i + 1);
                        break;
                    }
                }
                if (commentOwner != null) {
                    break;
                }
            }
            child = c;
            c = c.getParentOrThrow();
        }

        String comment = "";
        if (commentOwner != null) {
            comment = inlineCommentOf(commentOwner.getPrefix());
        } else if (c.getValue() instanceof Yaml.Document) {
            Yaml.Document doc = c.getValue();
            if (!preserveDocumentSeparator(doc)) {
                comment = inlineCommentOf(doc.getEnd().getPrefix());
            }
        }

        if (comment.isEmpty()) {
            return comment;
        }
        // A merged sequence entry and the entries appended after it reach for the same comment
        if (commentOwner == null) {
            if (c.getMessage(REMOVE_PREFIX, false)) {
                return "";
            }
            c.putMessage(REMOVE_PREFIX, true);
        } else {
            List<UUID> owners = c.computeMessageIfAbsent(REMOVE_ENTRY_PREFIX, k -> new ArrayList<>());
            if (owners.contains(commentOwner.getId())) {
                return "";
            }
            owners.add(commentOwner.getId());
        }
        return comment;
    }

    private static boolean isLastEntry(Yaml.Sequence sequence, Yaml.Sequence.Entry entry) {
        List<Yaml.Sequence.Entry> entries = sequence.getEntries();
        return entries.get(entries.size() - 1).getId().equals(entry.getId());
    }

    private void removePrefixForDirectChildren(List<Yaml.Mapping.Entry> m1Entries, List<Yaml.Mapping.Entry> mutatedEntries) {
        for (int i = 0; i < m1Entries.size() - 1; i++) {
            if (m1Entries.get(i).getValue() instanceof Yaml.Mapping &&
                    !isFlowMapping(m1Entries.get(i).getValue()) && mutatedEntries.get(i).getValue() instanceof Yaml.Mapping &&
                    ((Yaml.Mapping) m1Entries.get(i).getValue()).getEntries().size() < ((Yaml.Mapping) mutatedEntries.get(i).getValue()).getEntries().size()) {
                mutatedEntries.set(i + 1, mutatedEntries.get(i + 1).withPrefix(
                        linebreak() + substringOfAfterFirstLineBreak(mutatedEntries.get(i + 1).getPrefix())));
            }
        }
    }

    private Yaml.Sequence mergeSequence(Yaml.Sequence s1, Yaml.Sequence s2, P p, Cursor cursor) {
        if (acceptTheirs) {
            return s1;
        }

        boolean flowIntoBlock = s1.getOpeningBracketPrefix() == null && s2.getOpeningBracketPrefix() != null;
        List<Yaml.Sequence.Entry> snippetEntries = flowIntoBlock ? map(s2.getEntries(), MergeYamlVisitor::toBlockEntry) : s2.getEntries();

        boolean isSequenceOfScalars = snippetEntries.stream().allMatch(entry -> entry.getBlock() instanceof Yaml.Scalar);
        if ((isSequenceOfScalars || objectIdentifyingProperty != null) && isEmptyFlowSequence(s1) && !isInsideFlow(cursor) &&
                map(snippetEntries, MergeYamlVisitor::toFlowEntry).size() < snippetEntries.size()) {
            return expandEmptySequence(s1, snippetEntries, p, cursor);
        }
        if (isSequenceOfScalars) {
            boolean isFlowStyle = s1.getOpeningBracketPrefix() != null;
            List<Yaml.Sequence.Entry> incomingEntries = new ArrayList<>(isFlowStyle ?
                    map(snippetEntries, it -> it.isDash() ? it.withBlock(toFlowScalar((Yaml.Scalar) it.getBlock())) : it) :
                    snippetEntries);
            nextEntry:
            for (Yaml.Sequence.Entry entry : s1.getEntries()) {
                if (entry.getBlock() instanceof Yaml.Scalar) {
                    String existingScalar = withoutBodyIndent(((Yaml.Scalar) entry.getBlock()).getValue());
                    for (Yaml.Sequence.Entry incomingEntry : incomingEntries) {
                        if (withoutBodyIndent(((Yaml.Scalar) incomingEntry.getBlock()).getValue()).equals(existingScalar)) {
                            incomingEntries.remove(incomingEntry);
                            continue nextEntry;
                        }
                    }
                }
            }

            String flowSeparator = flowEntrySeparator(s1.getEntries());
            List<Yaml.Sequence.Entry> newEntries;
            if (isFlowStyle) {
                newEntries = ListUtils.map(incomingEntries, it -> it.withId(randomId()).withPrefix("").withDash(false)
                        .withBlock(it.getBlock().withPrefix(flowSeparator)).withTrailingCommaPrefix(null));
            } else {
                String newEntryPrefix = blockEntryPrefix(s1);
                newEntries = ListUtils.map(incomingEntries, it -> {
                    Yaml.Sequence.Entry withPrefix = it.withPrefix(newEntryPrefix);
                    Yaml.Sequence.Entry registered = addMultilineScalarIndent(it, withPrefix);
                    return shouldAutoFormat && registered != withPrefix ? autoFormatMultiline(registered, p, cursor) : withPrefix;
                });
            }
            List<Yaml.Sequence.Entry> mutatedEntries = concatAll(s1.getEntries(), newEntries, it -> {
                if (it.getBlock() instanceof Yaml.Scalar) {
                    return ((Yaml.Scalar) it.getBlock()).getValue();
                } else if (it.getBlock() instanceof Yaml.Mapping) {
                    Yaml.Mapping.Entry entry = ((Yaml.Mapping) it.getBlock()).getEntries().get(0);
                    return entry.getKey().getValue();
                }
                return "";
            }).ls;

            if (isFlowStyle) {
                return newEntries.isEmpty() ? s1 :
                        placeFlowEntries(s1, mutatedEntries, flowSeparator);
            }

            return s1.withEntries(keepInlineCommentOnItsLine(s1, mutatedEntries));
        }

        if (objectIdentifyingProperty == null) {
            // No identifier set to match entries on, so cannot continue
            return s1;
        }

        if (s1.getOpeningBracketPrefix() != null) {
            List<Yaml.Sequence.Entry> incomingEntries = map(snippetEntries, MergeYamlVisitor::toFlowEntry);
            if (incomingEntries.size() == snippetEntries.size()) {
                return mergeIntoFlowSequence(s1, incomingEntries, p, cursor);
            }
        }

        List<Yaml.Sequence.Entry> mutatedEntries = map(snippetEntries, entry -> {
            if (entry.getBlock() instanceof Yaml.Scalar) {
                return containsScalar(s1, ((Yaml.Scalar) entry.getBlock()).getValue()) ? null : entry;
            } else if (!(entry.getBlock() instanceof Yaml.Mapping)) {
                return entry;
            }
            Yaml.Mapping incomingMapping = (Yaml.Mapping) entry.getBlock();
            for (Yaml.Sequence.Entry existingEntry : s1.getEntries()) {
                if (!(existingEntry.getBlock() instanceof Yaml.Mapping)) {
                    continue;
                }
                Yaml.Mapping existingMapping = (Yaml.Mapping) existingEntry.getBlock();
                if (keyMatches(existingMapping, incomingMapping)) {
                    Yaml.Sequence.Entry e1 = existingEntry.withBlock(mergeMapping(existingMapping, incomingMapping, p, cursor));
                    if (e1 == existingEntry) {
                        // Made no change, no need to consider the entry "mutated"
                        return null;
                    }
                    return e1;
                }
            }
            if (!shouldAutoFormat || flowIntoBlock) {
                return entry;
            }
            return entry.withBlock(addMultilineScalarIndents(incomingMapping, firstKeyIndent(entry)));
        });

        int existingIndent = blockIndent(s1);
        List<Yaml.Sequence.Entry> entries = concatAll(
                filter(s1.getEntries(), it -> !mutatedEntries.contains(it)),
                map(mutatedEntries, it -> {
                    boolean isExisting = s1.getEntries().contains(it);
                    if (isExisting && isFlowMapping(it.getBlock())) {
                        return it;
                    } else if (!isExisting && flowIntoBlock) {
                        return it.withPrefix(blockEntryPrefix(s1));
                    }
                    return alignToIndent(autoFormatMultiline(it, p, cursor), existingIndent);
                }),
                MergeYamlVisitor::insertPropertyOf).ls;

        return s1.withEntries(keepInlineCommentOnItsLine(s1, entries));
    }

    private static boolean isEmptyFlowSequence(Yaml.Sequence sequence) {
        return sequence.getOpeningBracketPrefix() != null && sequence.getEntries().isEmpty() &&
                (sequence.getClosingBracketPrefix() == null || !sequence.getClosingBracketPrefix().contains("#"));
    }

    private static boolean isInsideFlow(Cursor cursor) {
        return cursor.getParentOrThrow().getPathAsStream().anyMatch(it ->
                it instanceof Yaml.Mapping && isFlowMapping((Yaml.Mapping) it) ||
                it instanceof Yaml.Sequence && ((Yaml.Sequence) it).getOpeningBracketPrefix() != null);
    }

    // Block scalars cannot be written inside brackets
    private Yaml.Sequence expandEmptySequence(Yaml.Sequence s1, List<Yaml.Sequence.Entry> incoming, P p, Cursor cursor) {
        Yaml.Sequence expanded = s1.withOpeningBracketPrefix(null).withClosingBracketPrefix(null);
        Cursor expandedCursor = new Cursor(cursor.getParentOrThrow(), expanded);
        Object parent = cursor.getParentOrThrow().getValue();
        boolean startsDocument = parent instanceof Yaml.Document && !((Yaml.Document) parent).isExplicit();
        String comment = parent instanceof Yaml.Document ? "" : takeTrailingComment();
        return expanded.withEntries(map(incoming, (i, it) -> {
            Yaml.Sequence.Entry entry = it.getBlock() instanceof Yaml.Mapping ?
                    it.withBlock(addMultilineScalarIndents((Yaml.Mapping) it.getBlock(), firstKeyIndent(it))) :
                    addMultilineScalarIndent(it, it);
            Yaml.Sequence.Entry formatted = autoFormatMultiline(entry.withPrefix(linebreak()), p, expandedCursor);
            return i > 0 ? formatted : formatted.withPrefix(startsDocument ? "" : comment + formatted.getPrefix());
        }));
    }

    private static String insertPropertyOf(Yaml.Sequence.Entry entry) {
        if (entry.getBlock() instanceof Yaml.Scalar) {
            return ((Yaml.Scalar) entry.getBlock()).getValue();
        } else if (!(entry.getBlock() instanceof Yaml.Mapping) || ((Yaml.Mapping) entry.getBlock()).getEntries().isEmpty()) {
            return "";
        }
        Yaml.Mapping.Entry first = ((Yaml.Mapping) entry.getBlock()).getEntries().get(0);
        return first.getValue() instanceof Yaml.Scalar ?
                first.getKey().getValue() + ": " + ((Yaml.Scalar) first.getValue()).getValue() :
                first.getKey().getValue();
    }

    private Yaml.Sequence mergeIntoFlowSequence(Yaml.Sequence s1, List<Yaml.Sequence.Entry> incomingEntries, P p, Cursor cursor) {
        List<Yaml.Sequence.Entry> existing = s1.getEntries();
        List<Yaml.Sequence.Entry> added = new ArrayList<>();
        String separator = flowEntrySeparator(existing);
        nextEntry:
        for (Yaml.Sequence.Entry entry : incomingEntries) {
            if (entry.getBlock() instanceof Yaml.Scalar && containsScalar(s1, ((Yaml.Scalar) entry.getBlock()).getValue())) {
                continue;
            }
            if (entry.getBlock() instanceof Yaml.Mapping) {
                Yaml.Mapping incomingMapping = (Yaml.Mapping) entry.getBlock();
                for (int i = 0; i < existing.size(); i++) {
                    Yaml.Sequence.Entry existingEntry = existing.get(i);
                    if (existingEntry.getBlock() instanceof Yaml.Mapping && keyMatches((Yaml.Mapping) existingEntry.getBlock(), incomingMapping)) {
                        Yaml.Mapping merged = mergeMapping((Yaml.Mapping) existingEntry.getBlock(), incomingMapping, p, cursor);
                        int index = i;
                        existing = map(existing, (j, it) -> j == index ? it.withBlock(merged) : it);
                        continue nextEntry;
                    }
                }
            }
            added.add(withFlowPrefix(entry.withId(randomId()), separator));
        }
        Yaml.Sequence merged = s1.withEntries(existing);
        return added.isEmpty() ? merged :
                placeFlowEntries(merged, concatAll(existing, added, MergeYamlVisitor::insertPropertyOf).ls, separator);
    }

    private Yaml.Mapping mergeIntoFlowMapping(Yaml.Mapping m1, Yaml.Mapping m2, P p, Cursor cursor) {
        List<Yaml.Mapping.Entry> existing = map(m1.getEntries(), existingEntry -> {
            for (Yaml.Mapping.Entry incomingEntry : m2.getEntries()) {
                if (keyMatches(existingEntry, incomingEntry)) {
                    return existingEntry.withValue((Yaml.Block) nested(existingEntry.getValue(), incomingEntry.getValue())
                            .visitNonNull(existingEntry.getValue(), p, new Cursor(cursor, existingEntry)));
                }
            }
            return existingEntry;
        });
        List<Yaml.Mapping.Entry> added = map(m2.getEntries(), it ->
                existing.stream().anyMatch(existingEntry -> keyMatches(existingEntry, it)) ? null : it.withId(randomId()));
        if (added.isEmpty()) {
            return m1.withEntries(existing);
        }
        return placeFlowKeys(m1, concatAll(existing, added, it -> it.getKey().getValue()).ls, added.size());
    }

    /// The comma between two keys is part of the prefix of the second, along with any comment on the first.
    private static Yaml.Mapping placeFlowKeys(Yaml.Mapping m1, List<Yaml.Mapping.Entry> merged, int added) {
        List<Yaml.Mapping.Entry> existing = m1.getEntries();
        String closing = m1.getClosingBracePrefix() == null ? "" : m1.getClosingBracePrefix();
        if (existing.isEmpty()) {
            return m1.withEntries(map(merged, (i, it) -> it.withPrefix(i == 0 ? " " : ", ")))
                    .withClosingBracePrefix(closing.isEmpty() ? " " : closing);
        }

        int firstNew = 0;
        while (existing.contains(merged.get(firstNew))) {
            firstNew++;
        }
        int afterNew = firstNew + added;
        String lastPrefix = existing.get(existing.size() - 1).getPrefix();
        String separator = lastLine(lastPrefix.substring(commaIndex(lastPrefix) + 1));
        if (separator.isEmpty() && existing.size() == 1) {
            separator = " ";
        }

        String firstPrefix;
        String nextPrefix = "," + separator;
        String afterPrefix = "";
        if (afterNew == merged.size()) {
            int comma = commaIndex(closing);
            String afterComma = closing.substring(comma + 1);
            String comment = hasLineBreak(separator) ? inlineCommentOf(afterComma) : "";
            firstPrefix = closing.substring(0, Math.max(comma, 0)) + "," + comment + separator;
            closing = comment.isEmpty() ? afterComma : removeInlineComment(afterComma);
        } else {
            String prefix = merged.get(afterNew).getPrefix();
            int comma = commaIndex(prefix);
            String afterComma = prefix.substring(comma + 1);
            String comment = inlineCommentOf(afterComma);
            String remaining = comment.isEmpty() ? afterComma : removeInlineComment(afterComma);
            if (firstNew == 0) {
                firstPrefix = comment + lastLine(afterComma);
                afterPrefix = "," + (isBlank(remaining) ? separator : remaining);
            } else {
                String beforeComma = prefix.substring(0, Math.max(comma, 0));
                firstPrefix = beforeComma + "," + comment + lastLine(afterComma);
                nextPrefix = lastLine(beforeComma) + "," + lastLine(afterComma);
                afterPrefix = lastLine(beforeComma) + "," + remaining;
            }
        }

        List<Yaml.Mapping.Entry> entries = new ArrayList<>(merged);
        for (int i = firstNew; i < afterNew; i++) {
            entries.set(i, entries.get(i).withPrefix(i == firstNew ? firstPrefix : nextPrefix));
        }
        if (afterNew < entries.size()) {
            entries.set(afterNew, entries.get(afterNew).withPrefix(afterPrefix));
        }
        return m1.withEntries(entries).withClosingBracePrefix(closing);
    }

    private static boolean isFlowMapping(Yaml.Block block) {
        return block instanceof Yaml.Mapping && ((Yaml.Mapping) block).getOpeningBracePrefix() != null;
    }

    private static int commaIndex(String prefix) {
        boolean inComment = false;
        for (int i = 0; i < prefix.length(); i++) {
            char c = prefix.charAt(i);
            if (c == ',' && !inComment) {
                return i;
            }
            inComment = c == '#' || inComment && c != '\n';
        }
        return -1;
    }

    /// A flow collection is also valid after a dash, so only the entry itself changes style.
    private static Yaml.Sequence.Entry toBlockEntry(Yaml.Sequence.Entry entry) {
        Yaml.Block block = entry.getBlock();
        if (block instanceof Yaml.Mapping) {
            Yaml.Mapping mapping = (Yaml.Mapping) block;
            if (mapping.getAnchor() != null || mapping.getTag() != null) {
                block = isTagFirst(mapping, mapping.getAnchor()) ?
                        mapping.withTag(mapping.getTag().withPrefix(" ")) :
                        mapping.withAnchor(mapping.getAnchor().withPrefix(" "));
            } else if (isFlowMapping(mapping)) {
                block = mapping.withOpeningBracePrefix(" ");
            } else {
                // The braces around a single pair can be left out, as in `[a: b]`
                block = mapping.withEntries(mapFirst(mapping.getEntries(), it -> it.withPrefix(" ")));
            }
        } else if (block instanceof Yaml.Sequence) {
            Yaml.Sequence sequence = (Yaml.Sequence) block;
            if (sequence.getAnchor() != null || sequence.getTag() != null) {
                block = isTagFirst(sequence, sequence.getAnchor()) ?
                        sequence.withTag(sequence.getTag().withPrefix(" ")) :
                        sequence.withAnchor(sequence.getAnchor().withPrefix(" "));
            } else {
                block = sequence.withOpeningBracketPrefix(" ");
            }
        } else {
            block = block.withPrefix(" ");
        }
        return entry.withPrefix("").withDash(true).withBlock(block).withTrailingCommaPrefix(null);
    }

    private static boolean isTagFirst(Yaml.Block block, Yaml.@Nullable Anchor anchor) {
        return anchor == null || block.getMarkers().findFirst(TagBeforeAnchor.class).isPresent();
    }

    private String blockEntryPrefix(Yaml.Sequence sequence) {
        String prefix = sequence.getEntries().get(0).getPrefix();
        // The first entry of a document has no line break of its own
        return prefix.isEmpty() ? linebreak() : lastLine(prefix);
    }

    private static Yaml.Sequence.@Nullable Entry toFlowEntry(Yaml.Sequence.Entry entry) {
        Yaml.Block block = toFlowBlock(entry.getBlock());
        return block == null ? null :
                entry.withPrefix("").withDash(false).withBlock(block).withTrailingCommaPrefix(null);
    }

    /// Returns the block as it can be written inside brackets or braces, or `null` when it holds something that can not
    /// be moved there: a block scalar, or a collection with an anchor or tag. Comments are not carried over.
    private static Yaml.@Nullable Block toFlowBlock(Yaml.Block block) {
        if (block instanceof Yaml.Scalar) {
            Yaml.Scalar scalar = (Yaml.Scalar) block;
            return scalar.getStyle() == Yaml.Scalar.Style.LITERAL || scalar.getStyle() == Yaml.Scalar.Style.FOLDED ?
                    null : toFlowScalar(scalar);
        } else if (block instanceof Yaml.Mapping) {
            Yaml.Mapping mapping = (Yaml.Mapping) block;
            if (mapping.getOpeningBracePrefix() != null) {
                return mapping;
            } else if (mapping.getAnchor() != null || mapping.getTag() != null) {
                return null;
            }
            List<Yaml.Mapping.Entry> entries = new ArrayList<>();
            for (Yaml.Mapping.Entry entry : mapping.getEntries()) {
                Yaml.Block value = toFlowBlock(entry.getValue());
                if (value == null) {
                    return null;
                }
                YamlKey key = entry.getKey();
                entries.add(entry.withPrefix(entries.isEmpty() ? " " : ", ")
                        .withKey(key instanceof Yaml.Scalar ? toFlowScalar((Yaml.Scalar) key) : key)
                        .withValue(withFlowPrefix(value, " ")));
            }
            return mapping.withOpeningBracePrefix("").withEntries(entries).withClosingBracePrefix(" ");
        } else if (block instanceof Yaml.Sequence) {
            Yaml.Sequence sequence = (Yaml.Sequence) block;
            if (sequence.getOpeningBracketPrefix() != null) {
                return sequence;
            } else if (sequence.getAnchor() != null || sequence.getTag() != null) {
                return null;
            }
            List<Yaml.Sequence.Entry> entries = new ArrayList<>();
            for (Yaml.Sequence.Entry entry : sequence.getEntries()) {
                Yaml.Sequence.Entry flowEntry = toFlowEntry(entry);
                if (flowEntry == null) {
                    return null;
                }
                entries.add(withFlowPrefix(flowEntry, entries.isEmpty() ? "" : " ").withTrailingCommaPrefix(""));
            }
            return sequence.withOpeningBracketPrefix("")
                    .withEntries(mapLast(entries, it -> it.withTrailingCommaPrefix(null)))
                    .withClosingBracketPrefix("");
        }
        return block;
    }

    /// A plain scalar in a block collection can be empty, or hold characters that have a meaning of their own in a
    /// flow collection. One that starts with a brace can only be a template expression, which is left as is.
    private static Yaml.Scalar toFlowScalar(Yaml.Scalar scalar) {
        String value = scalar.getValue();
        if (scalar.getStyle() != Yaml.Scalar.Style.PLAIN || value.startsWith("{")) {
            return scalar;
        }
        if (value.isEmpty()) {
            return scalar.getAnchor() == null && scalar.getTag() == null ? scalar.withValue("null") : scalar;
        }
        if (!value.startsWith(":") && !value.startsWith("?") && !containsAny(value, ",[]{}")) {
            return scalar;
        }
        if (value.contains("'") && !containsAny(value, "\"\\")) {
            return scalar.withStyle(Yaml.Scalar.Style.DOUBLE_QUOTED);
        }
        return scalar.withStyle(Yaml.Scalar.Style.SINGLE_QUOTED).withValue(value.replace("'", "''"));
    }

    private static boolean containsAny(String s, String chars) {
        return s.chars().anyMatch(c -> chars.indexOf(c) >= 0);
    }

    private static String flowEntrySeparator(List<Yaml.Sequence.Entry> entries) {
        if (entries.isEmpty()) {
            return " ";
        }
        String lastPrefix = flowPrefix(entries.get(entries.size() - 1));
        if (lastPrefix == null || entries.size() == 1 && !hasLineBreak(lastPrefix)) {
            return " ";
        }
        return lastLine(lastPrefix);
    }

    /// Adds the commas between entries, and keeps comments with the entries they describe: a comment
    /// is stored on the prefix of whatever follows it, be that the next entry or the closing bracket.
    private static Yaml.Sequence placeFlowEntries(Yaml.Sequence s1, List<Yaml.Sequence.Entry> merged, String separator) {
        List<Yaml.Sequence.Entry> existing = s1.getEntries();
        List<Yaml.Sequence.Entry> entries = new ArrayList<>(map(merged, (i, it) ->
                i < merged.size() - 1 && it.getTrailingCommaPrefix() == null ? it.withTrailingCommaPrefix("") : it));
        if (existing.isEmpty()) {
            return s1.withEntries(mapFirst(entries, it -> withFlowPrefix(it, "")));
        }

        int firstNew = 0;
        while (existing.contains(entries.get(firstNew))) {
            firstNew++;
        }
        int afterNew = firstNew + entries.size() - existing.size();
        Yaml.Sequence.Entry added = entries.get(firstNew);

        if (afterNew == entries.size()) {
            String closing = s1.getClosingBracketPrefix();
            String comment = inlineCommentOf(closing);
            if (closing == null || comment.isEmpty() || !hasLineBreak(separator)) {
                return s1.withEntries(entries);
            }
            entries.set(firstNew, withFlowPrefix(added, comment + separator));
            return s1.withEntries(entries).withClosingBracketPrefix(removeInlineComment(closing));
        }

        Yaml.Sequence.Entry after = entries.get(afterNew);
        String prefix = flowPrefix(after);
        if (prefix == null) {
            return s1.withEntries(firstNew == 0 ? mapFirst(entries, it -> withFlowPrefix(it, "")) : entries);
        }
        String comment = inlineCommentOf(prefix);
        if (firstNew == 0) {
            String remaining = removeInlineComment(prefix);
            entries.set(firstNew, withFlowPrefix(added, comment + lastLine(prefix)));
            entries.set(afterNew, withFlowPrefix(after, isBlank(remaining) ? separator : remaining));
        } else if (!comment.isEmpty()) {
            entries.set(firstNew, withFlowPrefix(added, comment + lastLine(prefix)));
            entries.set(afterNew, withFlowPrefix(after, removeInlineComment(prefix)));
        }
        return s1.withEntries(entries);
    }

    /// Returns the whitespace and comments leading a flow entry, or `null` for a collection that does not
    /// start with its own bracket, such as one with an anchor or tag.
    private static @Nullable String flowPrefix(Yaml.Sequence.Entry entry) {
        Yaml.Block block = entry.getBlock();
        if (block instanceof Yaml.Mapping) {
            Yaml.Mapping mapping = (Yaml.Mapping) block;
            return mapping.getAnchor() == null && mapping.getTag() == null ? mapping.getOpeningBracePrefix() : null;
        } else if (block instanceof Yaml.Sequence) {
            Yaml.Sequence sequence = (Yaml.Sequence) block;
            return sequence.getAnchor() == null && sequence.getTag() == null ? sequence.getOpeningBracketPrefix() : null;
        }
        return block.getPrefix();
    }

    private static Yaml.Sequence.Entry withFlowPrefix(Yaml.Sequence.Entry entry, String prefix) {
        return entry.withBlock(withFlowPrefix(entry.getBlock(), prefix));
    }

    private static Yaml.Block withFlowPrefix(Yaml.Block block, String prefix) {
        if (block instanceof Yaml.Mapping) {
            return ((Yaml.Mapping) block).withOpeningBracePrefix(prefix);
        } else if (block instanceof Yaml.Sequence) {
            return ((Yaml.Sequence) block).withOpeningBracketPrefix(prefix);
        }
        return block.withPrefix(prefix);
    }

    private static boolean hasLineBreak(String s) {
        return s.indexOf('\n') >= 0;
    }

    private static String lastLine(String prefix) {
        int lineBreak = prefix.lastIndexOf('\n');
        if (lineBreak < 0) {
            return prefix;
        }
        return prefix.substring(lineBreak > 0 && prefix.charAt(lineBreak - 1) == '\r' ? lineBreak - 1 : lineBreak);
    }

    // Added entries are never merged key by key, which is where multiline scalars get their indent
    private Yaml.Mapping addMultilineScalarIndents(Yaml.Mapping mapping, int firstKeyIndent) {
        return mapping.withEntries(map(mapping.getEntries(), (i, it) ->
                addMultilineScalarIndents(it, (i == 0 ? firstKeyIndent : 0) + it.getPrefix().length())));
    }

    private Yaml.Mapping.Entry addMultilineScalarIndents(Yaml.Mapping.Entry entry, int sameLineKeyIndent) {
        Yaml.Block value = entry.getValue();
        if (value instanceof Yaml.Scalar && hasLineBreak(((Yaml.Scalar) value).getValue())) {
            return entry.withValue(multilineScalarIndents.add((Yaml.Scalar) value, true,
                    calculateMultilineIndent(entry, sameLineKeyIndent)));
        } else if (value instanceof Yaml.Mapping) {
            return entry.withValue(addMultilineScalarIndents((Yaml.Mapping) value, 0));
        } else if (value instanceof Yaml.Sequence) {
            Yaml.Sequence sequence = (Yaml.Sequence) value;
            return entry.withValue(sequence.withEntries(map(sequence.getEntries(), it ->
                    it.getBlock() instanceof Yaml.Mapping ?
                            it.withBlock(addMultilineScalarIndents((Yaml.Mapping) it.getBlock(), firstKeyIndent(it))) :
                            addMultilineScalarIndent(it, it))));
        }
        return entry;
    }

    /// @param incoming the entry as it is in the snippet, which the body's indent is measured against
    private Yaml.Sequence.Entry addMultilineScalarIndent(Yaml.Sequence.Entry incoming, Yaml.Sequence.Entry entry) {
        if (!(entry.getBlock() instanceof Yaml.Scalar) || !hasLineBreak(((Yaml.Scalar) entry.getBlock()).getValue())) {
            return entry;
        }
        Yaml.Scalar scalar = (Yaml.Scalar) entry.getBlock();
        int indent = minCommonIndentLevel(substringOfAfterFirstLineBreak(scalar.getValue())) - dashColumn(incoming);
        return entry.withBlock(multilineScalarIndents.add(scalar, true, Math.max(indent, 0)));
    }

    private static int firstKeyIndent(Yaml.Sequence.Entry entry) {
        return dashColumn(entry) + 1 + entry.getBlock().getPrefix().length();
    }

    private static int dashColumn(Yaml.Sequence.Entry entry) {
        // After a block scalar the line break belongs to the scalar, so the prefix holds only the indent
        String prefix = entry.getPrefix();
        return prefix.length() - Math.max(prefix.lastIndexOf('\n'), prefix.lastIndexOf('\r')) - 1;
    }

    private static boolean containsScalar(Yaml.Sequence sequence, String value) {
        String text = withoutBodyIndent(value);
        return sequence.getEntries().stream().anyMatch(entry ->
                entry.getBlock() instanceof Yaml.Scalar && text.equals(withoutBodyIndent(((Yaml.Scalar) entry.getBlock()).getValue())));
    }

    // A block scalar's value keeps the indentation of its body, which depends on where it sits
    private static String withoutBodyIndent(String value) {
        if (!hasLineBreak(value)) {
            return value;
        }
        String[] firstAndRest = LINE_BREAK.split(value, 2);
        return firstAndRest[0] + "\n" + trimIndent(firstAndRest[1]);
    }

    /// An inline comment is stored on the prefix of the element that follows it, so inserting entries
    /// after a commented entry would otherwise push the comment down onto the last inserted entry.
    private List<Yaml.Sequence.Entry> keepInlineCommentOnItsLine(Yaml.Sequence s1, List<Yaml.Sequence.Entry> merged) {
        List<Yaml.Sequence.Entry> existing = s1.getEntries();
        if (s1.getOpeningBracketPrefix() == null && merged.size() > existing.size() &&
                existing.get(0).getPrefix().isEmpty() && !existing.contains(merged.get(0))) {
            // Inserted at the very start of the document
            Yaml.Sequence.Entry first = existing.get(0);
            return map(merged, (i, it) -> i == 0 ? it.withPrefix("") : it.equals(first) ? it.withPrefix(linebreak()) : it);
        }
        if (s1.getOpeningBracketPrefix() != null || merged.size() == existing.size()) {
            return merged;
        }
        int firstNew = 0;
        while (firstNew < merged.size() && existing.contains(merged.get(firstNew))) {
            firstNew++;
        }
        int afterNew = firstNew;
        while (afterNew < merged.size() && !existing.contains(merged.get(afterNew))) {
            afterNew++;
        }
        if (firstNew == afterNew) {
            return merged;
        }

        String comment;
        if (afterNew < merged.size()) {
            comment = inlineCommentOf(merged.get(afterNew).getPrefix());
        } else if (firstNew > 0 && !getCursor().isRoot() && merged.get(firstNew - 1).equals(existing.get(existing.size() - 1))) {
            comment = takeTrailingComment();
        } else {
            return merged;
        }
        if (comment.isEmpty()) {
            return merged;
        }

        List<Yaml.Sequence.Entry> result = new ArrayList<>(merged);
        if (afterNew < merged.size()) {
            Yaml.Sequence.Entry after = merged.get(afterNew);
            result.set(afterNew, after.withPrefix(removeInlineComment(after.getPrefix())));
        }
        Yaml.Sequence.Entry first = merged.get(firstNew);
        result.set(firstNew, first.withPrefix(comment + first.getPrefix()));
        return result;
    }

    private Yaml.Scalar mergeScalar(Yaml.Scalar y1, Yaml.Scalar y2) {
        BlockScalar.Matcher matcher = new BlockScalar.Matcher();
        BlockScalar existingBs = matcher.get(new Cursor(null, y1)).orElse(null);
        BlockScalar incomingBs = matcher.get(new Cursor(null, y2)).orElse(null);
        String s1 = existingBs != null ? existingBs.getBody() : y1.getValue();
        String s2 = incomingBs != null ? incomingBs.getBody() : y2.getValue();
        if (s1.equals(s2) && y1.getStyle() == y2.getStyle() || acceptTheirs) {
            return y1;
        }
        // Adopt the incoming scalar's format.
        if (incomingBs != null) {
            if (existingBs != null && y1.getStyle() == y2.getStyle()) {
                return existingBs.withBody(s2);
            }
            recordBoundaryRepair(BoundaryRepair.PLAIN_TO_BLOCK);
            return y1.withStyle(y2.getStyle()).withValue(y2.getValue());
        }
        if (existingBs != null) {
            recordBoundaryRepair(BoundaryRepair.BLOCK_TO_PLAIN);
        }
        return y1.withStyle(y2.getStyle()).withValue(y2.getValue());
    }

    private enum BoundaryRepair { BLOCK_TO_PLAIN, PLAIN_TO_BLOCK }

    private void recordBoundaryRepair(BoundaryRepair repair) {
        Cursor entryCursor = getCursor().dropParentUntil(v -> v == ROOT_VALUE || v instanceof Yaml.Mapping.Entry);
        if (!(entryCursor.getValue() instanceof Yaml.Mapping.Entry)) {
            return;
        }
        Cursor mappingCursor = entryCursor.dropParentUntil(v -> v == ROOT_VALUE || v instanceof Yaml.Mapping);
        if (!(mappingCursor.getValue() instanceof Yaml.Mapping)) {
            return;
        }
        Map<UUID, BoundaryRepair> repairs = mappingCursor.getMessage(SIBLING_BOUNDARY_REPAIR);
        if (repairs == null) {
            repairs = new HashMap<>();
            mappingCursor.putMessage(SIBLING_BOUNDARY_REPAIR, repairs);
        }
        repairs.put(((Yaml.Mapping.Entry) entryCursor.getValue()).getId(), repair);
    }

    private static final String SIBLING_BOUNDARY_REPAIR = "org.openrewrite.yaml.MergeYamlVisitor.siblingBoundaryRepair";

    /**
     * Specialized concatAll function which takes the `insertPlace` property into account.
     */
    private <T> ListConcat<T> concatAll(List<T> ls, List<T> t, Function<T, String> getValue) {
        if (insertMode == null || insertMode == Last || insertProperty == null || t.isEmpty()) {
            // Keep the original list when nothing is added, but do not expose a potentially
            // immutable incoming list to the comment-preserving mutations in mergeMapping.
            return new ListConcat<>(ls.isEmpty() && !t.isEmpty() ? new ArrayList<>(t) : ListUtils.concatAll(ls, t), -1, -1);
        }

        List<T> mutatedEntries = new ArrayList<>();
        boolean hasInsertedBeforeOrAfterElements = false;
        int insertIndex = -1, closeIndex = -1;
        for (int i = 0; i < ls.size(); i++) {
            T existingEntry = ls.get(i);
            if (!hasInsertedBeforeOrAfterElements && insertMode == Before && insertProperty.equals(getValue.apply(existingEntry))) {
                hasInsertedBeforeOrAfterElements = true;
                mutatedEntries.addAll(t);
                insertIndex = i;
                closeIndex = i + t.size() - 1;
            }
            mutatedEntries.add(existingEntry);
            if (!hasInsertedBeforeOrAfterElements && insertMode == After && insertProperty.equals(getValue.apply(existingEntry))) {
                hasInsertedBeforeOrAfterElements = true;
                mutatedEntries.addAll(t);
                insertIndex = i + 1;
                closeIndex = i + t.size();
            }
        }
        if (!hasInsertedBeforeOrAfterElements) {
            mutatedEntries.addAll(t);
        }
        return new ListConcat<>(mutatedEntries, insertIndex, closeIndex);
    }

    @Value
    private static class ListConcat<T> {
        List<T> ls;
        int firstNewlyAddedItemIndex;
        int lastNewlyAddedItemIndex;
    }

    private String substringOfBeforeFirstLineBreak(String s) {
        String[] lines = LINE_BREAK.split(s);
        return lines.length > 0 ? lines[0] : "";
    }

    private String substringOfAfterFirstLineBreak(String s) {
        String[] lines = LINE_BREAK.split(s, -1);
        return lines.length > 1 ? String.join(linebreak(), Arrays.copyOfRange(lines, 1, lines.length)) : "";
    }

    /// The part of the text leading a document's first entry that stays on top when a key is inserted before
    /// that entry: the line break closing an explicit `---` marker, and comments up to the last blank line,
    /// which describe the file rather than the entry.
    private static String documentHeader(String leading, boolean explicit) {
        Matcher lineBreak = LINE_BREAK.matcher(leading);
        int markerEnd = explicit && lineBreak.find() ? lineBreak.end() : 0;
        int headerEnd = markerEnd;
        Matcher blankLine = BLANK_LINE.matcher(leading);
        while (blankLine.find()) {
            headerEnd = blankLine.end();
        }
        return leading.substring(markerEnd, headerEnd).contains("#") ?
                leading.substring(0, headerEnd) :
                leading.substring(0, markerEnd);
    }

    private static String inlineCommentOf(@Nullable String prefix) {
        if (prefix == null) {
            return "";
        }
        String[] lines = LINE_BREAK.split(prefix, -1);
        String firstLine = lines.length > 0 ? lines[0] : "";
        return firstLine.contains("#") ? firstLine : "";
    }

    /**
     * Strips the inline comment that was copied onto a newly inserted entry from the prefix of the
     * last entry of the mapping it was copied from, so that it is not rendered twice.
     */
    static Yaml.Mapping removeInlineCommentFromLastEntry(Yaml.Mapping mapping) {
        return mapping.withEntries(mapLast(mapping.getEntries(), entry ->
                entry.withPrefix(removeInlineComment(entry.getPrefix()))));
    }

    /**
     * Strips the inline comment from the prefix of the document end, which is where a comment on the
     * last line of a document is stored. Later lines are retained.
     */
    static Yaml.Document removeInlineCommentFromEnd(Yaml.Document document) {
        String prefix = document.getEnd().getPrefix();
        String withoutComment = removeInlineComment(prefix);
        return prefix.equals(withoutComment) ? document : document.withEnd(document.getEnd().withPrefix(withoutComment));
    }

    private static String removeInlineComment(String prefix) {
        String[] lines = LINE_BREAK.split(prefix, -1);
        if (lines.length <= 1) {
            return lines.length == 1 && lines[0].contains("#") ? "" : prefix;
        }
        String linebreak = prefix.contains("\r\n") ? "\r\n" : "\n";
        return linebreak + String.join(linebreak, Arrays.copyOfRange(lines, 1, lines.length));
    }

    /**
     * The indentation column shared by the entries of an existing mapping, or {@code -1} when it
     * cannot be determined (e.g. an empty mapping).
     */
    private static int blockIndent(Yaml.Mapping mapping, Cursor cursor) {
        for (Yaml.Mapping.Entry entry : mapping.getEntries()) {
            int indent = lastLineIndent(entry.getPrefix());
            if (indent >= 0) {
                return indent;
            }
        }
        // The first key of a sequence entry shares its line with the dash
        Yaml.Sequence sequence = cursor.firstEnclosing(Yaml.Sequence.class);
        if (sequence != null && blockIndent(sequence) >= 0) {
            for (Yaml.Sequence.Entry entry : sequence.getEntries()) {
                if (entry.getBlock() == mapping) {
                    return firstKeyIndent(entry) + mapping.getEntries().get(0).getPrefix().length();
                }
            }
        }
        return -1;
    }

    private static int blockIndent(Yaml.Sequence sequence) {
        if (sequence.getEntries().isEmpty()) {
            return -1;
        }
        Yaml.Sequence.Entry first = sequence.getEntries().get(0);
        return first.isDash() && (first.getPrefix().isEmpty() || hasLineBreak(first.getPrefix())) ? dashColumn(first) : -1;
    }

    /**
     * Re-indents a newly added entry (and its nested content) so it lines up with the existing
     * sibling entries, preserving the relative indentation produced by {@code autoFormat}.
     */
    private static <Y extends Yaml> Y alignToIndent(Y entry, int targetIndent) {
        if (targetIndent < 0) {
            return entry;
        }
        //noinspection unchecked
        return (Y) ShiftIndentVisitor.<Integer>toIndent(entry, targetIndent).visitNonNull(entry, 0);
    }

    /**
     * The number of whitespace characters after the last line break of a prefix, or {@code -1} when
     * the prefix has no line break (i.e. the element is not on its own line).
     */
    private static int lastLineIndent(String prefix) {
        int idx = Math.max(prefix.lastIndexOf('\n'), prefix.lastIndexOf('\r'));
        return idx < 0 ? -1 : prefix.length() - idx - 1;
    }

    /// @param sameLineKeyIndent the key's column when it shares a line with what precedes it, such as a sequence dash
    private int calculateMultilineIndent(Yaml.Mapping.Entry entry, int sameLineKeyIndent) {
        int keyIndent = lastLineIndent(entry.getPrefix());
        if (keyIndent < 0) {
            keyIndent = sameLineKeyIndent;
        }
        int indent = minCommonIndentLevel(substringOfAfterFirstLineBreak(((Yaml.Scalar) entry.getValue()).getValue()));
        return Math.max(indent - keyIndent, 0);
    }

    private boolean preserveDocumentSeparator(Yaml.Document document) {
        // Check if this document is part of a multi-document YAML with a following explicit document
        Yaml.Documents documents = getCursor().firstEnclosing(Yaml.Documents.class);
        if (documents != null) {
            int currentIndex = documents.getDocuments().indexOf(document);
            // Preserve a newline before the next document separator
            if (0 <= currentIndex && currentIndex < documents.getDocuments().size() - 1) {
                return documents.getDocuments().get(currentIndex + 1).isExplicit();
            }
            // Or if this is the last document and it has an explicit end
            return currentIndex == documents.getDocuments().size() - 1 && document.getEnd().isExplicit();
        }
        return false;
    }
}
