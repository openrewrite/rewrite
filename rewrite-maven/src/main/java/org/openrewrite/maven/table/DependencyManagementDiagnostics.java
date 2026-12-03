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
public class DependencyManagementDiagnostics extends DataTable<DependencyManagementDiagnostics.Row> {
    public DependencyManagementDiagnostics(Recipe recipe) {
        super(recipe, "Dependency management diagnostics",
                "BOM and managed dependency findings associated with a dependency upgrade.");
    }

    public enum Reason {
        PIN_BELOW_BOM,
        VERSIONLESS_DEPENDENCY_NO_LONGER_MANAGED,
        BOM_UNRESOLVABLE,
        BOM_DECLARED_AS_LIBRARY,
        SPRING_BOM_MANAGEMENT_UNKNOWN
    }

    @Value
    public static class Row {
        @Column(displayName = "Source path", description = "The file associated with the diagnostic.")
        String sourcePath;

        @Column(displayName = "Configuration", description = "The Gradle configuration, if applicable.")
        @Nullable
        String configuration;

        @Column(displayName = "Reason", description = "The stable code describing the dependency management issue.")
        Reason reason;

        @Column(displayName = "Dependency", description = "The affected dependency coordinate, if applicable.")
        @Nullable
        String dependency;

        @Column(displayName = "Declared version", description = "The version explicitly requested for the affected dependency, if any.")
        @Nullable
        String declaredVersion;

        @Column(displayName = "BOM", description = "The BOM coordinate and version involved in this finding, when known.")
        @Nullable
        String bom;

        @Column(displayName = "Managed version", description = "The version supplied by the BOM, prior to the upgrade for a lost version.")
        @Nullable
        String managedVersion;

        @Column(displayName = "Message", description = "An explanation of the finding and a possible next step.")
        String message;
    }
}
