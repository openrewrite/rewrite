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
package org.openrewrite.table;

import com.fasterxml.jackson.annotation.JsonIgnoreType;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Column;
import org.openrewrite.DataTable;
import org.openrewrite.Recipe;

@JsonIgnoreType
public class SourceFileMarkup extends DataTable<SourceFileMarkup.Row> {
    public SourceFileMarkup(Recipe recipe) {
        super(recipe,
                "Source file markup",
                "What a parser or build tool noted on a source file as a whole while the LST was built.");
    }

    @Value
    public static class Row {
        @Column(displayName = "Source path", description = "The file the markup is on.")
        String sourcePath;

        @Column(displayName = "Level", description = "One of `debug`, `info`, `warn` and `error`.")
        String level;

        @Column(displayName = "Message", description = "What was noted.")
        @Nullable
        String message;

        @Column(displayName = "Detail", description = "More about it, such as a tool's output or a stack trace.")
        @Nullable
        String detail;
    }
}
