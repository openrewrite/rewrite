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
package org.openrewrite.gradle;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.utilities.RequestedVersion;

import java.util.ArrayList;
import java.util.List;

final class PlatformManagement {
    private PlatformManagement() {
    }

    /**
     * Whether a platform declared on the configuration, or on a configuration it extends from, manages the coordinates
     * at a version that the requested version selects, so that a declaration there can leave its version out.
     *
     * @param version        the requested version or selector. With none, any managed version qualifies.
     *                       A {@code latest.*} selector accepts the managed version, as Maven takes it for a dependency without one.
     * @param versionPattern the version pattern that goes with the selector, if any.
     */
    static boolean managesAtSelectedVersion(@Nullable GradleProject gradleProject, String configuration, GroupArtifact ga,
                                            @Nullable String version, @Nullable String versionPattern,
                                            ExecutionContext ctx) {
        String managed = managedVersion(gradleProject, configuration, ga, ctx);
        return managed != null && (version == null || RequestedVersion.accepts(managed, version, versionPattern));
    }

    /**
     * The version a platform declared on the configuration, or on a configuration it extends from, manages the
     * coordinates at, or null when none does.
     */
    static @Nullable String managedVersion(@Nullable GradleProject gradleProject, String configuration, GroupArtifact ga,
                                           ExecutionContext ctx) {
        if (gradleProject == null) {
            return null;
        }
        GradleDependencyConfiguration gdc = gradleProject.getConfiguration(configuration);
        if (gdc == null) {
            return null;
        }
        List<GradleDependencyConfiguration> configurations = new ArrayList<>();
        configurations.add(gdc);
        configurations.addAll(gdc.allExtendsFrom());
        for (GradleDependencyConfiguration c : configurations) {
            String managed = c.getPlatformManagedVersion(ga, gradleProject.getMavenRepositories(), ctx);
            if (managed != null) {
                return managed;
            }
        }
        return null;
    }
}
