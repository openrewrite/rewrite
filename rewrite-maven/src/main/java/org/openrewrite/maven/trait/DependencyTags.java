/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.maven.trait;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.maven.MavenTagInsertionComparator;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.tree.Xml;

import java.util.Optional;

/**
 * Reads and edits the {@code groupId}, {@code artifactId} and {@code version} tags that every dependency-like
 * tag in a pom has.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class DependencyTags {

    /**
     * The name of the property when the value is exactly one {@code ${name}} reference.
     */
    static @Nullable String propertyName(@Nullable String value) {
        if (value == null || !value.startsWith("${") || !value.endsWith("}") || value.indexOf("${", 2) >= 0) {
            return null;
        }
        return value.substring(2, value.length() - 1);
    }

    /**
     * Sets a child tag's value, adding the child in Maven's tag order when it is missing.
     */
    static Xml.Tag withChildValue(Cursor cursor, String childName, String value) {
        Xml.Tag tag = cursor.getValue();
        Optional<Xml.Tag> child = tag.getChild(childName);
        if (child.isPresent()) {
            return (Xml.Tag) new ChangeTagValueVisitor<Integer>(child.get(), value).visitNonNull(tag, 0);
        }
        Xml.Tag added = Xml.Tag.build("<" + childName + ">" + value + "</" + childName + ">");
        return (Xml.Tag) new AddToTagVisitor<Integer>(tag, added, new MavenTagInsertionComparator(tag.getChildren()))
                .visitNonNull(tag, 0, cursor.getParentOrThrow());
    }

    static Xml.Tag withoutChild(Cursor cursor, String childName) {
        Xml.Tag tag = cursor.getValue();
        return tag.getChild(childName)
                .map(child -> (Xml.Tag) new RemoveContentVisitor<Integer>(child, false, true)
                        .visitNonNull(tag, 0, cursor.getParentOrThrow()))
                .orElse(tag);
    }
}
