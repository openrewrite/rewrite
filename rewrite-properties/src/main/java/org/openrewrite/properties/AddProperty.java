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
package org.openrewrite.properties;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.Recipe;
import org.openrewrite.Validated;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.properties.search.FindProperties;
import org.openrewrite.properties.tree.Properties;

import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.internal.StringUtils.isBlank;

@Value
@AllArgsConstructor(onConstructor_ = {@JsonCreator})
@EqualsAndHashCode(callSuper = false)
@Builder
public class AddProperty extends Recipe {

    @Option(displayName = "Property key",
            description = "The property key to add.",
            example = "management.metrics.enable.process.files")
    String property;

    @Option(example = "newPropValue", displayName = "Property value",
            description = "The value of the new property key.")
    String value;

    @Option(displayName = "Optional comment to be prepended to the property",
            description = "A comment that will be added to the new property.",
            required = false,
            example = "This is a comment")
    @Nullable
    String comment;

    @Option(displayName = "Optional delimiter",
            description = "Property entries support different delimiters (`=`, `:`, or whitespace). The default value is `=` unless provided the delimiter of the new property entry.",
            required = false,
            example = ":")
    @Nullable
    String delimiter;

    @Option(displayName = "Ordered property insertion",
            description = "Whether to attempt adding the property in an order following alphabetic sorting. The default value is `true`.",
            required = false,
            example = "false"
    )
    @Nullable
    Boolean orderedInsertion;

    @Option(displayName = "Insert mode",
            description = "Choose an insertion point relative to an existing property. Default is `Last`. " +
                    "Takes precedence over `orderedInsertion`. " +
                    "If the referenced property does not exist, falls back to default behavior.",
            valid = {"Before", "After", "Last"},
            required = false)
    @Nullable
    InsertMode insertMode;

    @Option(displayName = "Insert property",
            description = "The key of an existing property to use as the reference point for the insert mode. " +
                    "Required when `insertMode` is `Before` or `After`.",
            required = false,
            example = "server.port")
    @Nullable
    String insertProperty;

    public enum InsertMode {Before, After, Last}

    String displayName = "Add a new property";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s=%s`", property, value);
    }

    String description = "Adds a new property to a property file. " +
            "Attempts to place the new property in alphabetical order by the property keys. " +
            "Whitespace before and after the `=` must be included in the property and value.";

    @Override
    public Validated<Object> validate() {
        return Validated.none()
                .and(Validated.required("property", property))
                .and(Validated.required("value", value))
                .and(Validated.test("insertProperty",
                        "Insert property must be provided when `insertMode` is `Before` or `After`.",
                        insertProperty,
                        s -> insertMode == null || insertMode == InsertMode.Last || !isBlank(s)));
    }

    @Override
    public PropertiesIsoVisitor<ExecutionContext> getVisitor() {
        return new PropertiesIsoVisitor<ExecutionContext>() {
            @Override
            public Properties.File visitFile(Properties.File file, ExecutionContext ctx) {
                Properties.File p = super.visitFile(file, ctx);
                if (StringUtils.isBlank(property) || StringUtils.isBlank(value)) {
                    return p;
                }
                Set<Properties.Entry> properties = FindProperties.find(p, property, false);
                if (!properties.isEmpty()) {
                    return p;
                }

                Properties.Value propertyValue = new Properties.Value(randomId(), "", Markers.EMPTY, value);
                Properties.Entry.Delimiter delimitedBy = StringUtils.isNotEmpty(delimiter) ? Properties.Entry.Delimiter.getDelimiter(delimiter) : Properties.Entry.Delimiter.EQUALS;
                String beforeEquals = delimitedBy == Properties.Entry.Delimiter.NONE ? delimiter : "";
                Properties.Entry entry = new Properties.Entry(randomId(), "\n", Markers.EMPTY, property, beforeEquals, delimitedBy, propertyValue);


                List<Properties.Content> newContents;
                if (StringUtils.isBlank(comment)) {
                    newContents = singletonList(entry);
                } else {
                    newContents = Arrays.asList(
                            new Properties.Comment(
                                    randomId(),
                                    "\n",
                                    Markers.EMPTY,
                                    Properties.Comment.Delimiter.HASH_TAG,
                                    " " + comment.trim()),
                            entry);
                }

                List<Properties.Content> contentList = new ArrayList<>(p.getContent().size() + newContents.size());
                boolean inserted = false;

                if (insertMode != null && insertMode != InsertMode.Last && !isBlank(insertProperty)) {
                    int refIndex = findEntryIndex(p.getContent(), p, insertProperty);
                    if (refIndex >= 0) {
                        int insertIndex = insertMode == InsertMode.Before ?
                                findCommentBlockStart(p.getContent(), refIndex) :
                                refIndex + 1;
                        contentList.addAll(p.getContent().subList(0, insertIndex));
                        contentList.addAll(newContents);
                        contentList.addAll(p.getContent().subList(insertIndex, p.getContent().size()));
                        inserted = true;
                    }
                }

                if (!inserted) {
                    if (orderedInsertion == null || orderedInsertion) {
                        int insertionIndex = sortedInsertionIndex(entry, p.getContent());
                        contentList.addAll(p.getContent().subList(0, insertionIndex));
                        contentList.addAll(newContents);
                        contentList.addAll(p.getContent().subList(insertionIndex, p.getContent().size()));
                    } else {
                        contentList.addAll(p.getContent());
                        contentList.addAll(newContents);
                    }
                }


                // First entry in the file does not need a newline, but every other entry does
                contentList = ListUtils.map(contentList, (i, c) -> {
                    if (i == 0) {
                        return (Properties.Content) c.withPrefix("");
                    } else if (!c.getPrefix().contains("\n")) {
                        return (Properties.Content) c.withPrefix("\n" + c.getPrefix());
                    }
                    return c;
                });

                return p.withContent(contentList);
            }
        };
    }

    private static int findEntryIndex(List<Properties.Content> contentList, Properties.File file, String referenceKey) {
        Set<Properties.Entry> matches = FindProperties.find(file, referenceKey, false);
        if (matches.isEmpty()) {
            return -1;
        }
        Properties.Entry matched = matches.iterator().next();
        return contentList.indexOf(matched);
    }

    private static int findCommentBlockStart(List<Properties.Content> contentList, int entryIndex) {
        int start = entryIndex;
        while (start > 0 && contentList.get(start - 1) instanceof Properties.Comment) {
            start--;
        }
        return start;
    }

    private static int sortedInsertionIndex(Properties.Entry entry, List<Properties.Content> contentsList) {
        if (contentsList.isEmpty()) {
            return 0;
        }
        List<Properties.Entry> sorted =
                Stream.concat(
                                Stream.of(entry),
                                contentsList.stream()
                                        .filter(Properties.Entry.class::isInstance)
                                        .map(Properties.Entry.class::cast))
                        .sorted(Comparator.comparing(Properties.Entry::getKey))
                        .collect(toList());
        int indexInSorted = sorted.indexOf(entry);
        if (indexInSorted == 0) {
            return 0;
        }
        Properties.Entry previous = sorted.get(indexInSorted - 1);
        return contentsList.indexOf(previous) + 1;
    }
}
