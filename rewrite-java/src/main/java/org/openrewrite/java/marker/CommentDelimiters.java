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
package org.openrewrite.java.marker;

import lombok.Value;
import lombok.With;
import org.openrewrite.java.tree.TextComment;
import org.openrewrite.marker.Marker;

import java.util.UUID;

/**
 * How the source writes the start and the end of a {@link TextComment}, where it has unicode escapes in one of them.
 * The end of a line comment is in here only if it's an escaped line terminator, and empty otherwise.
 */
@Value
@With
public class CommentDelimiters implements Marker {
    UUID id;

    /**
     * Whether these are the delimiters of a block comment. A comment that a recipe changes to the other kind has plain ones.
     */
    boolean multiline;

    String start;
    String end;
}
