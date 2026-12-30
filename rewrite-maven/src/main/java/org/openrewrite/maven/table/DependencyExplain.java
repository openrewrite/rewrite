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
package org.openrewrite.maven.table;

import com.fasterxml.jackson.annotation.JsonIgnoreType;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Column;
import org.openrewrite.DataTable;
import org.openrewrite.Recipe;

@JsonIgnoreType
public class DependencyExplain extends DataTable<DependencyExplain.Row> {
    /**
     * Belongs to the run rather than to any one recipe, like {@link org.openrewrite.table.SourcesFileResults}.
     */
    public DependencyExplain() {
        super(Recipe.noop(), "Dependency explain",
                "What each recipe asked for in each build file, what was planned, and why.");
    }

    @Value
    public static class Row {
        @Column(displayName = "Source path",
                description = "The build file that the request applies to.")
        String sourcePath;

        @Column(displayName = "Group",
                description = "The group of the requested dependency.")
        String groupId;

        @Column(displayName = "Artifact",
                description = "The artifact of the requested dependency.")
        String artifactId;

        @Column(displayName = "Requested version",
                description = "The version or version selector that the recipe asked for.")
        String requestedVersion;

        @Column(displayName = "Version before",
                description = "The version before any recipe ran.")
        @Nullable
        String versionBefore;

        @Column(displayName = "Planned version",
                description = "The version that the plan settled on.")
        @Nullable
        String plannedVersion;

        @Column(displayName = "Version set by",
                description = "Where the version is set, such as the parent.")
        String versionSetBy;

        @Column(displayName = "Outcome",
                description = "What the plan does with the request.")
        String outcome;

        @Column(displayName = "Reason",
                description = "Why the request had this outcome, naming the other recipe involved, if any.")
        String reason;

        @Column(displayName = "Requested by",
                description = "The recipe that made the request. This has no effect on the outcome.")
        String requestedBy;
    }
}
