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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.yaml.tree.Yaml;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import static java.util.Spliterators.spliteratorUnknownSize;
import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.StreamSupport.stream;

@Value
@EqualsAndHashCode(callSuper = false)
public class CommentOutProperty extends Recipe {
    @Option(displayName = "Property key",
            description = "The key to be commented out.",
            example = "applicability.singleSource")
    String propertyKey;

    @Option(displayName = "Comment text",
            description = "The comment text to be added before the specified key.",
            example = "The `foo` property is deprecated, please migrate")
    String commentText;

    @Option(example = "true", displayName = "Comment out property",
            description = "If false, property wouldn't be commented out, only comment will be added. By default, set to true",
            required = false)
    @Nullable
    Boolean commentOutProperty;

    String displayName = "Comment out property";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s`", propertyKey);
    }

    String description = "Comment out a YAML property and add a comment in front.";

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new YamlIsoVisitor<ExecutionContext>() {
            private boolean nextDocNeedsNewline;
            private String comment = "";
            private String documentStartComment = "";
            private String indentation = "";
            private boolean isBlockCommentExists;
            private final Set<Object> lineStarts = Collections.newSetFromMap(new IdentityHashMap<>());

            @Override
            public Yaml.Document visitDocument(Yaml.Document document, ExecutionContext ctx) {
                Yaml.Document doc = super.visitDocument(document, ctx);

                if (!documentStartComment.isEmpty()) {
                    doc = doc.withPrefix(doc.getPrefix() + documentStartComment + "\n");
                    documentStartComment = "";
                }

                if (nextDocNeedsNewline) {
                    nextDocNeedsNewline = false;
                    doc = doc.withPrefix("\n" + doc.getPrefix());
                }

                // Add any leftover comment to the end of document
                if (!comment.isEmpty() && !Boolean.FALSE.equals(commentOutProperty)) {
                    String endPrefix = comment + doc.getEnd().getPrefix();
                    nextDocNeedsNewline = !endPrefix.endsWith("\n");
                    comment = "";
                    return document.withEnd(doc.getEnd().withPrefix(endPrefix));
                }
                return doc;
            }

            @Override
            public Yaml.Mapping visitMapping(Yaml.Mapping mapping, ExecutionContext ctx) {
                lineStarts.addAll(TemplateDirectives.afterBlockScalars(mapping.getEntries()));
                return super.visitMapping(mapping, ctx);
            }

            @Override
            public Yaml.Sequence visitSequence(Yaml.Sequence sequence, ExecutionContext ctx) {
                lineStarts.addAll(TemplateDirectives.afterBlockScalars(sequence.getEntries()));
                return super.visitSequence(sequence, ctx);
            }

            @Override
            public Yaml.Sequence.Entry visitSequenceEntry(Yaml.Sequence.Entry entry,
                                                          ExecutionContext ctx) {
                indentation = TemplateDirectives.withoutLines(entry.getPrefix(),
                        lineStarts.contains(entry));
                if (Boolean.FALSE.equals(commentOutProperty)) {
                    return addBockCommentIfNecessary(entry, ctx);
                } else if (!comment.isEmpty()) {
                    String newPrefix = comment + entry.getPrefix();
                    comment = "";
                    return entry.withPrefix(newPrefix);
                }
                return super.visitSequenceEntry(entry, ctx);
            }

            @Override
            public Yaml.Mapping.Entry visitMappingEntry(Yaml.Mapping.Entry entry, ExecutionContext ctx) {
                String lastIndentation = indentation;
                indentation = TemplateDirectives.withoutLines(entry.getPrefix(),
                        lineStarts.contains(entry));

                if (!comment.isEmpty() && !Boolean.FALSE.equals(commentOutProperty)) {
                    String newPrefix = comment + entry.getPrefix();
                    comment = "";
                    return entry.withPrefix(newPrefix);
                }

                String prop = calculateCurrentKeyPath();

                if (Boolean.FALSE.equals(commentOutProperty) ? prop.equals(propertyKey) : holdsOnlyProperty(entry, prop)) {
                    if (startsDocumentWithMoreToFollow(entry) && !Boolean.FALSE.equals(commentOutProperty)) {
                        // comments before the first entry of a document are in the prefix of the document
                        documentStartComment = commentedOut(entry, "");
                    } else {
                        comment = commentedOut(entry, lastIndentation);
                    }

                    if (Boolean.FALSE.equals(commentOutProperty)) {
                        if (!entry.getPrefix().contains(commentText) && !isBlockCommentExists) {
                            return entry.withPrefix(indentation + "# " + commentText + (entry.getPrefix().contains("\n") ? entry.getPrefix() : "\n" + entry.getPrefix()));
                        }
                    } else {
                        doAfterVisit(new DeleteProperty(propertyKey, null, null, null).getVisitor());
                    }
                    return entry;
                }

                return super.visitMappingEntry(entry, ctx);
            }

            /// Whether the entry at `path` is the property or holds nothing else, so that deleting the property also
            /// deletes the entry, which is then commented out whole to keep the full key path readable.
            private boolean holdsOnlyProperty(Yaml.Mapping.Entry entry, String path) {
                if (path.equals(propertyKey)) {
                    return true;
                }
                if (!propertyKey.startsWith(path + ".") || !(entry.getValue() instanceof Yaml.Mapping)) {
                    return false;
                }
                List<Yaml.Mapping.Entry> entries = ((Yaml.Mapping) entry.getValue()).getEntries();
                return entries.size() == 1 &&
                       holdsOnlyProperty(entries.get(0), path + "." + entries.get(0).getKey().getValue());
            }

            private boolean startsDocumentWithMoreToFollow(Yaml.Mapping.Entry entry) {
                Cursor mapping = getCursor().getParentTreeCursor();
                return entry.getPrefix().isEmpty() &&
                       mapping.getParentTreeCursor().getValue() instanceof Yaml.Document &&
                       mapping.<Yaml.Mapping>getValue().getEntries().size() > 1;
            }

            /// The comment text and the commented out entry, which take the place of the entry, after the blank lines
            /// and comments that came before it.
            private String commentedOut(Yaml.Mapping.Entry entry, String enclosingIndentation) {
                boolean atLineStart = lineStarts.contains(entry);
                String entryPrefix = TemplateDirectives.withoutLines(entry.getPrefix(), atLineStart);
                String prefix = entryPrefix.contains("\n") ? entryPrefix : enclosingIndentation;
                String indent = prefix.substring(prefix.lastIndexOf('\n') + 1);
                StringBuilder commented = new StringBuilder(prefix).append("# ").append(commentText);
                Yaml.Mapping.Entry withoutActions = TemplateDirectives.withoutLines(entry, atLineStart).withPrefix("");
                for (String line : withoutActions.print(getCursor().getParentTreeCursor()).split("\r?\n")) {
                    commented.append('\n').append(indent).append("# ")
                            .append(line.startsWith(indent) ? line.substring(indent.length()) : line);
                }
                return commented.toString();
            }

            private Yaml.Sequence.Entry addBockCommentIfNecessary(Yaml.Sequence.Entry entry, ExecutionContext ctx) {
                boolean propertyExistsInSequence = isPropertyExistsInSequence(entry);
                if (propertyExistsInSequence) {
                    isBlockCommentExists = true;
                    if (!entry.getPrefix().contains(commentText)) {
                        return entry.withPrefix(indentation + "# " + commentText + (entry.getPrefix().contains("\n") ? entry.getPrefix() : "\n" + entry.getPrefix()));
                    }
                }
                return super.visitSequenceEntry(entry, ctx);
            }

            private boolean isPropertyExistsInSequence(Yaml.Sequence.Entry entry) {
                if (!(entry.getBlock() instanceof Yaml.Mapping)) {
                    return false;
                }
                Yaml.Mapping mapping = (Yaml.Mapping) entry.getBlock();
                String prop = calculateCurrentKeyPath();
                return mapping.getEntries().stream()
                        .anyMatch(e -> propertyKey.equals(prop + "." + e.getKey().getValue()));
            }

            private String calculateCurrentKeyPath() {
                Deque<Yaml.Mapping.Entry> propertyEntries = getCursor().getPathAsStream()
                        .filter(Yaml.Mapping.Entry.class::isInstance)
                        .map(Yaml.Mapping.Entry.class::cast)
                        .collect(toCollection(ArrayDeque::new));

                return stream(spliteratorUnknownSize(propertyEntries.descendingIterator(), 0), false)
                        .map(e2 -> e2.getKey().getValue())
                        .collect(joining("."));
            }
        };
    }
}
