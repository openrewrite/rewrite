/*
 * Copyright 2024 the original author or authors.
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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Incubating;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.RequestedVersion;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleSettings;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.*;

import java.util.List;


/**
 * Selects versions for new or existing dependencies based on a node-semver selector
 * by inspecting available versions in the Maven metadata from a set of Maven repositories.
 *
 * @deprecated Use {@link VersionSelector} with the repositories of the {@link GradleProject} or its buildscript.
 */
@Deprecated
@Incubating(since = "8.17.0")
@Value
public class DependencyVersionSelector {
    MavenMetadataFailures metadataFailures;

    @Nullable
    GradleProject gradleProject;

    @Nullable
    GradleSettings gradleSettings;

    /**
     * Used to select a version for a new dependency that has no prior version, or the caller is not sure what the prior version is.
     *
     * @param ga             The group and artifact of the new dependency.
     * @param configuration  The configuration to select the version for. The configuration influences
     *                       which set of Maven repositories (either plugin repositories or regular repositories)
     *                       are used to resolve Maven metadata from.
     * @param version        The version to select, in node-semver format.
     * @param versionPattern The version pattern to select, if any.
     * @param ctx            The execution context, which can influence dependency resolution.
     * @return The selected version, if any.
     * @throws MavenDownloadingException If there is a problem downloading metadata for the dependency.
     */
    public @Nullable String select(GroupArtifact ga,
                         @Nullable String configuration,
                         @Nullable String version,
                         @Nullable String versionPattern,
                         ExecutionContext ctx) throws MavenDownloadingException {
        String currentVersion = RequestedVersion.find(ga, configuration, gradleProject, gradleSettings);
        return currentVersion == null ?
                VersionSelector.of(version, versionPattern, metadataFailures)
                        .select(ga, null, new MavenPomDownloader(ctx), repositories(configuration), ctx) :
                select(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), currentVersion),
                        configuration, version, versionPattern, ctx);
    }

    /**
     * Used to upgrade a version for a dependency that already has a version.
     *
     * @param gav            The group, artifact, and version of the existing dependency.
     * @param configuration  The configuration to select the version for. The configuration influences
     *                       which set of Maven repositories (either plugin repositories or regular repositories)
     *                       are used to resolve Maven metadata from.
     * @param version        The version to select, in node-semver format.
     * @param versionPattern The version pattern to select, if any.
     * @param ctx            The execution context, which can influence dependency resolution.
     * @return The selected version, if any.
     * @throws MavenDownloadingException If there is a problem downloading metadata for the dependency.
     */
    public @Nullable String select(ResolvedGroupArtifactVersion gav,
                         String configuration,
                         @Nullable String version,
                         @Nullable String versionPattern,
                         ExecutionContext ctx) throws MavenDownloadingException {
        return select(new GroupArtifactVersion(gav.getGroupId(), gav.getArtifactId(), gav.getVersion()),
                configuration, version, versionPattern, ctx);
    }

    /**
     * Used to upgrade a version for a dependency that already has a version.
     *
     * @param gav            The group, artifact, and version of the existing dependency.
     * @param configuration  The configuration to select the version for. The configuration influences
     *                       which set of Maven repositories (either plugin repositories or regular repositories)
     *                       are used to resolve Maven metadata from.     * @param version        The version to select, in node-semver format.
     * @param versionPattern The version pattern to select, if any.
     * @param ctx            The execution context, which can influence dependency resolution.
     * @return The selected version, if any.
     * @throws MavenDownloadingException If there is a problem downloading metadata for the dependency.
     */
    public @Nullable String select(
            GroupArtifactVersion gav,
            @Nullable String configuration,
            @Nullable String version,
            @Nullable String versionPattern,
            ExecutionContext ctx) throws MavenDownloadingException {
        return upgrade(gav, configuration, VersionSelector.of(version, versionPattern, metadataFailures).withExactAsGiven(true), ctx);
    }

    /**
     * Used to upgrade a version for a dependency that already has a version.
     *
     * @param gav            The group, artifact, and version of the existing dependency.
     * @param configuration  The configuration to select the version for. The configuration influences
     *                       which set of Maven repositories (either plugin repositories or regular repositories)
     *                       are used to resolve Maven metadata from.     * @param version        The version to select, in node-semver format.
     * @param versionComparator the comparator used to establish the validity of a potential upgrade
     * @param ctx            The execution context, which can influence dependency resolution.
     * @return The selected version, if any.
     * @throws MavenDownloadingException If there is a problem downloading metadata for the dependency.
     */
    public @Nullable String select(
            GroupArtifactVersion gav,
            @Nullable String configuration,
            @Nullable String version,
            VersionComparator versionComparator,
            ExecutionContext ctx) throws MavenDownloadingException {
        return upgrade(gav, configuration, new VersionSelector(versionComparator, null, false, true, metadataFailures), ctx);
    }

    private @Nullable String upgrade(GroupArtifactVersion gav, @Nullable String configuration, VersionSelector versions,
                                     ExecutionContext ctx) throws MavenDownloadingException {
        if (gav.getVersion() == null) {
            throw new IllegalArgumentException("Version must be specified. Call the select method " +
                                               "that accepts a GroupArtifact instead if there is no " +
                                               "current version.");
        }
        return versions.upgrade(gav, new MavenPomDownloader(ctx), repositories(configuration), ctx);
    }

    private @Nullable List<MavenRepository> repositories(@Nullable String configuration) {
        ProjectRepositories repositories = ProjectRepositories.of(gradleProject, gradleSettings);
        return repositories == null ? null : repositories.forConfiguration(configuration);
    }
}
