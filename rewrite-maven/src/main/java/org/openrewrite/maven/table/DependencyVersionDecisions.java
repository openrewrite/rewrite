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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Column;
import org.openrewrite.DataTable;
import org.openrewrite.Recipe;

public class DependencyVersionDecisions extends DataTable<DependencyVersionDecisions.Row> {
    public DependencyVersionDecisions(Recipe recipe) {
        super(recipe, "Dependency version decisions",
                "First-cycle decisions for matching dependency declarations and version owners, including decisions that leave source unchanged. " +
                "A reference and its version owner may each have a row; a selected target does not confirm an edit to its owner.");
    }

    @Value
    public static class Row {
        @Column(displayName = "Source path", description = "Path of the dependency declaration or edited version owner.")
        String sourcePath;

        @Column(displayName = "Group ID", description = "Group of the dependency.")
        String groupId;

        @Column(displayName = "Artifact ID", description = "Artifact of the dependency.")
        String artifactId;

        @Column(displayName = "Requested version", description = "Version selector passed to the recipe.")
        String requestedVersion;

        @Column(displayName = "Current version", description = "Version before the decision, when known.")
        @Nullable String currentVersion;

        @Column(displayName = "Target version", description = "Version selected for the dependency, when available. The outcome indicates whether source was edited.")
        @Nullable String targetVersion;

        @Column(displayName = "Version owner", description = "Kind of source declaration or dependency management that supplies the version.")
        String versionOwner;

        @Column(displayName = "Outcome", description = "Whether the recipe changed the source, selected a target for another owner to apply, left it unchanged, skipped it, or failed to select a version.")
        String outcome;

        @Column(displayName = "Reason", description = "Explanation of the outcome.")
        String reason;
    }
}
