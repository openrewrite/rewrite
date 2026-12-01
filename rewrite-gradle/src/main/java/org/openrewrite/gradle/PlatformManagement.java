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
import org.openrewrite.Validated;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;

import java.util.ArrayList;
import java.util.List;

final class PlatformManagement {
    private PlatformManagement() {
    }

    /**
     * Whether a platform declared on the configuration, or on a configuration it extends from, manages the coordinates
     * at a version that the requested version selects, so that a declaration there can leave its version out.
     *
     * @param version              the requested version or selector. With none, any managed version qualifies.
     * @param versionPattern       the version pattern that goes with the selector, if any.
     * @param latestSelectsManaged whether a {@code latest.*} selector takes the managed version, as it does for a
     *                             dependency being added or moved to new coordinates. Where an existing declaration is being
     *                             upgraded, it asks for the newest instead.
     */
    static boolean managesAtSelectedVersion(@Nullable GradleProject gradleProject, String configuration, GroupArtifact ga,
                                            @Nullable String version, @Nullable String versionPattern,
                                            boolean latestSelectsManaged, ExecutionContext ctx) {
        if (gradleProject == null) {
            return false;
        }
        GradleDependencyConfiguration gdc = gradleProject.getConfiguration(configuration);
        if (gdc == null) {
            return false;
        }
        List<GradleDependencyConfiguration> configurations = new ArrayList<>();
        configurations.add(gdc);
        configurations.addAll(gdc.allExtendsFrom());
        for (GradleDependencyConfiguration c : configurations) {
            String managed = c.getPlatformManagedVersion(ga, gradleProject.getMavenRepositories(), ctx);
            if (managed != null) {
                return (latestSelectsManaged || !isLatest(version)) && selects(managed, version, versionPattern);
            }
        }
        return false;
    }

    /**
     * Whether the requested version or selector accepts a version already declared, which is kept rather than upgraded.
     * A {@code latest.*} selector asks for the newest, so it accepts none.
     */
    static boolean keeps(@Nullable String existingVersion, @Nullable String version, @Nullable String versionPattern) {
        return !isLatest(version) && selects(existingVersion, version, versionPattern);
    }

    private static boolean isLatest(@Nullable String version) {
        return version != null && version.startsWith("latest.");
    }

    /**
     * Whether the requested version or selector accepts the given version.
     */
    private static boolean selects(@Nullable String existingVersion, @Nullable String version, @Nullable String versionPattern) {
        if (existingVersion == null || existingVersion.isEmpty()) {
            return false;
        }
        if (version == null) {
            return true;
        }
        Validated<VersionComparator> comparator = Semver.validate(version, versionPattern);
        if (!comparator.isValid() || comparator.getValue() == null) {
            return existingVersion.equals(version);
        }
        return comparator.getValue().isValid(existingVersion, existingVersion);
    }
}
