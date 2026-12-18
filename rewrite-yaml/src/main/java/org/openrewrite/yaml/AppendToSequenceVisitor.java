/*
 * Copyright 2023 the original author or authors.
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
import org.openrewrite.ExecutionContext;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static java.util.Collections.sort;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;

/// Appends a value to the sequences that `matcher` matches. The comment that ends the last item's line stays on that
/// line only when the visit starts at the document or above it, as the parser keeps that comment in the prefix of what
/// follows the sequence; a visit that starts below it leaves the comment to end the appended item's line instead.
public class AppendToSequenceVisitor extends YamlIsoVisitor<ExecutionContext> {
    private final JsonPathMatcher matcher;
    private final String value;
    private final @Nullable List<String> existingSequenceValues;
    private final boolean matchExistingSequenceValuesInAnyOrder;

    public AppendToSequenceVisitor(JsonPathMatcher matcher, String value, @Nullable List<String> existingSequenceValues, boolean matchExistingSequenceValuesInAnyOrder) {
        this.matcher = matcher;
        this.value = value;
        this.existingSequenceValues = existingSequenceValues;
        this.matchExistingSequenceValuesInAnyOrder = matchExistingSequenceValuesInAnyOrder;
    }

    @Override
    public Yaml.Sequence visitSequence(Yaml.Sequence existingSeq, ExecutionContext ctx) {
        Cursor parent = getCursor().getParent();
        if (matcher.matches(parent) && checkExistingSequenceValues(existingSeq, parent)) {
            return appendToSequence(existingSeq, this.value, ctx);
        }
        return TrailingComments.visit(getCursor(), () -> super.visitSequence(existingSeq, ctx));
    }

    @Override
    public Yaml.Mapping visitMapping(Yaml.Mapping mapping, ExecutionContext ctx) {
        return TrailingComments.visit(getCursor(), () -> super.visitMapping(mapping, ctx));
    }

    @Override
    public Yaml.Document visitDocument(Yaml.Document document, ExecutionContext ctx) {
        return TrailingComments.visit(getCursor(), () -> super.visitDocument(document, ctx));
    }

    protected boolean checkExistingSequenceValues(final Yaml.Sequence seq, final Cursor cursor) {
        if (null == this.existingSequenceValues) {
            return true;
        } else {
            final List<String> values = seq.getEntries()
                    .stream()
                    .map(Yaml.Sequence.Entry::getBlock)
                    .map(block -> convertBlockToString(block, cursor))
                    .sorted()
                    .collect(toList());
            if (this.matchExistingSequenceValuesInAnyOrder) {
                List<String> sorted = new ArrayList<>(this.existingSequenceValues);
                sort(sorted);
                return values.equals(sorted);
            } else {
                return values.equals(this.existingSequenceValues);
            }
        }
    }

    private String convertBlockToString(Yaml.Block block, Cursor cursor) {
        if (block instanceof Yaml.Scalar) {
            return ((Yaml.Scalar) block).getValue();
        } else {
            return block.printTrimmed(cursor);
        }
    }

    private Yaml.Sequence appendToSequence(Yaml.Sequence existingSequence, String value, ExecutionContext ctx) {
        Yaml.Sequence newSequence = existingSequence.copyPaste();
        List<Yaml.Sequence.Entry> entries = newSequence.getEntries();
        boolean hasDash = false;
        Yaml.Scalar.Style style = Yaml.Scalar.Style.PLAIN;
        String entryPrefix = "";
        String entryComment = "";
        String entryTrailingCommaPrefix = null;
        String itemPrefix = "";
        String lineBreak = "\n";
        if (!entries.isEmpty()) {
            final int lastEntryIndex = entries.size() - 1;
            Yaml.Sequence.Entry existingEntry = entries.get(lastEntryIndex);
            hasDash = existingEntry.isDash();
            entryPrefix = TemplateDirectives.withoutLines(existingEntry.getPrefix(),
                    lastEntryIndex > 0 && TrailingComments.endsWithBlockScalar(entries.get(lastEntryIndex - 1)));
            entryTrailingCommaPrefix = existingEntry.getTrailingCommaPrefix();
            Yaml.Sequence.Block block = existingEntry.getBlock();
            if (block instanceof Yaml.Sequence.Mapping) {
                Yaml.Sequence.Mapping mapping = (Yaml.Sequence.Mapping) block;
                List<Yaml.Mapping.Entry> mappingEntries = mapping.getEntries();
                if (!mappingEntries.isEmpty()) {
                    Yaml.Mapping.Entry entry = mappingEntries.get(0);
                    itemPrefix = entry.getPrefix();
                }
            } else if (block instanceof Yaml.Sequence.Scalar) {
                itemPrefix = block.getPrefix();
                Yaml.Scalar.Style lastStyle = ((Yaml.Sequence.Scalar) block).getStyle();
                if (lastStyle != Yaml.Scalar.Style.LITERAL && lastStyle != Yaml.Scalar.Style.FOLDED) {
                    style = lastStyle;
                }
            }
            if (!existingEntry.isDash()) {
                entries.set(lastEntryIndex, existingEntry.withTrailingCommaPrefix(""));
            } else if (TrailingComments.endsWithBlockScalar(existingEntry)) {
                // The block scalar ending the last item holds the line break before the new item, which now needs
                // one before what follows it
                entryPrefix = TrailingComments.stripLeadingLineBreak(
                        TrailingComments.withoutCommentLines(TrailingComments.withoutInlineComment(entryPrefix)));
                TrailingComments.breakLineAfter(getCursor());
            } else {
                // The comment ending the last item's line stays on that line, which the new item now follows, and
                // the comments on and above the line before it aren't copied
                entryPrefix = TrailingComments.withoutCommentLines(TrailingComments.withoutInlineComment(entryPrefix));
                if (entryPrefix.indexOf('\n') < 0 && lastEntryIndex > 0 &&
                    TrailingComments.endsWithBlockScalar(entries.get(lastEntryIndex - 1))) {
                    // The block scalar ending the item before holds the last item's line break
                    entryPrefix = TrailingComments.lineBreakOf(entries.get(lastEntryIndex - 1)) + entryPrefix;
                }
                String comment = TrailingComments.replace(getCursor(), null);
                if (comment != null) {
                    entryComment = comment;
                }
            }
            lineBreak = entryPrefix.contains("\r\n") ? "\r\n" : TrailingComments.lineBreakOf(existingEntry);
        }

        Yaml.Block newItem = parseYamlValue(value, itemPrefix, entryPrefix, lineBreak, style);
        Yaml.Sequence.Entry newEntry = new Yaml.Sequence.Entry(randomId(), entryComment + entryPrefix, Markers.EMPTY, newItem, hasDash, entryTrailingCommaPrefix);
        entries.add(newEntry);
        return newSequence;
    }

    private Yaml.Block parseYamlValue(String value, String itemPrefix, String entryPrefix, String lineBreak, Yaml.Scalar.Style style) {
        // Try to parse the value as YAML to detect if it's a complex structure (mapping/sequence)
        for (String yaml : new String[]{value, alignLaterLines(value)}) {
            Optional<Yaml.Block> mapping = YamlParser.builder()
                    .build()
                    .parse(yaml)
                    .findFirst()
                    .filter(Yaml.Documents.class::isInstance)
                    .map(Yaml.Documents.class::cast)
                    .map(docs -> docs.getDocuments().get(0).getBlock())
                    .flatMap(block -> {
                        if (block instanceof Yaml.Mapping) {
                            String baseIndent = StringUtils.indent(entryPrefix.substring(entryPrefix.lastIndexOf('\n') + 1));
                            return Optional.of(adjustMappingIndentation((Yaml.Mapping) block, itemPrefix, baseIndent, lineBreak));
                        }
                        return Optional.empty();
                    });
            if (mapping.isPresent()) {
                return mapping.get();
            }
        }
        return new Yaml.Scalar(randomId(), itemPrefix, Markers.EMPTY, style, null, null, value);
    }

    /**
     * The value with its lines after the first moved left until the least indented of them lines up with the first,
     * as when a mapping written in one string indents its later lines for where it will go.
     */
    private static String alignLaterLines(String value) {
        String[] lines = value.split("\n", -1);
        int least = Integer.MAX_VALUE;
        for (int i = 1; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) {
                least = Math.min(least, StringUtils.indexOfNonWhitespace(lines[i]));
            }
        }
        if (least == Integer.MAX_VALUE || least == 0) {
            return value;
        }
        StringBuilder aligned = new StringBuilder(lines[0]);
        for (int i = 1; i < lines.length; i++) {
            aligned.append('\n').append(lines[i].length() >= least ? lines[i].substring(least) : lines[i].trim());
        }
        return aligned.toString();
    }

    /**
     * Recursively adjust indentation for a mapping and all nested structures.
     */
    private Yaml.Mapping adjustMappingIndentation(Yaml.Mapping mapping, String firstEntryPrefix, String baseIndent, String lineBreak) {
        String subsequentEntryPrefix = lineBreak + baseIndent + "  ";
        List<Yaml.Mapping.Entry> adjustedEntries = ListUtils.map(mapping.getEntries(), (index, entry) -> {
            String newPrefix = index == 0 ? firstEntryPrefix : subsequentEntryPrefix;
            Yaml.Mapping.Entry adjusted = entry.withPrefix(newPrefix);
            // Recursively adjust nested mappings in the value
            if (entry.getValue() instanceof Yaml.Mapping) {
                String nestedBaseIndent = baseIndent + "    "; // Add 4 more spaces for nested level
                String nestedFirstEntryPrefix = lineBreak + nestedBaseIndent; // Nested mapping starts on new line
                Yaml.Mapping nestedMapping = adjustMappingIndentation(
                        (Yaml.Mapping) entry.getValue(), nestedFirstEntryPrefix, nestedBaseIndent, lineBreak);
                return adjusted.withValue(nestedMapping);
            }
            return adjusted;
        });
        return mapping.withEntries(adjustedEntries);
    }
}
