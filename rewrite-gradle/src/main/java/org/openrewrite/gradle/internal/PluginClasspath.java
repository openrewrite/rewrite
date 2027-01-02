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
package org.openrewrite.gradle.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.semver.ExactVersion;
import org.openrewrite.semver.Semver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Keeps the build script classpath of a {@link GradleProject} marker in step with its {@code plugins} block. Gradle
 * puts each plugin requested with a version there as its marker artifact, {@code <id>:<id>.gradle.plugin:<version>}.
 */
public final class PluginClasspath {
    private static final String CLASSPATH = "classpath";
    private static final String MARKER_SUFFIX = ".gradle.plugin";

    private PluginClasspath() {
    }

    /**
     * Requests a plugin at a version, or moves its request to that version.
     */
    public static GradleProject request(GradleProject project, String pluginId, String version, ExecutionContext ctx) {
        GroupArtifact marker = markerArtifact(pluginId);
        return project.mapBuildscriptConfigurations(c -> {
            if (!CLASSPATH.equals(c.getName())) {
                return c;
            }
            if (c.getRequested().stream().anyMatch(d -> isMarker(d, marker))) {
                return c.mapDependencies(d -> isMarker(d, marker) && !version.equals(d.getVersion()) ?
                        d.withGav(d.getGav().withVersion(version)) : d, project.getBuildscript().getMavenRepositories(), ctx);
            }
            Dependency dependency = Dependency.builder()
                    .gav(new GroupArtifactVersion(marker.getGroupId(), marker.getArtifactId(), version))
                    .type("jar")
                    .scope(CLASSPATH)
                    .build();
            return c.withRequested(ListUtils.concat(c.getRequested(), dependency));
        }, ctx);
    }

    /**
     * @return the version of each plugin the classpath requests, by plugin id.
     */
    public static Map<String, String> requestedVersions(GradleProject project) {
        Map<String, String> versions = new LinkedHashMap<>();
        GradleDependencyConfiguration classpath = project.getBuildscript().getConfiguration(CLASSPATH);
        if (classpath != null) {
            for (Dependency requested : classpath.getRequested()) {
                if (requested.getGroupId() != null && requested.getVersion() != null &&
                    requested.getArtifactId().equals(requested.getGroupId() + MARKER_SUFFIX)) {
                    versions.put(requested.getGroupId(), requested.getVersion());
                }
            }
        }
        return versions;
    }

    /**
     * @return the version of everything the classpath requests, a plugin by its marker artifact.
     */
    public static Map<GroupArtifact, Requested> requested(GradleProject project) {
        return requested(project.getBuildscript().getConfiguration(CLASSPATH));
    }

    public static Map<GroupArtifact, Requested> requested(@Nullable GradleDependencyConfiguration classpath) {
        Map<GroupArtifact, Requested> versions = new LinkedHashMap<>();
        if (classpath != null) {
            for (Dependency requested : classpath.getRequested()) {
                if (requested.getGroupId() != null && requested.getVersion() != null) {
                    String version = requested.getVersion();
                    ResolvedDependency resolved = Semver.validate(version, null).getValue() instanceof ExactVersion ? null :
                            classpath.findResolvedDependency(requested.getGroupId(), requested.getArtifactId());
                    versions.put(new GroupArtifact(requested.getGroupId(), requested.getArtifactId()),
                            new Requested(version, resolved == null ? version : resolved.getVersion()));
                }
            }
        }
        return versions;
    }

    @Value
    public static class Requested {
        /**
         * As the build writes it, such as {@code 6.+}.
         */
        String version;

        String resolvedVersion;
    }

    /**
     * @return the id of the plugin that a marker artifact stands for, or null if it isn't one.
     */
    public static @Nullable String pluginId(GroupArtifact artifact) {
        return artifact.getArtifactId().equals(artifact.getGroupId() + MARKER_SUFFIX) ? artifact.getGroupId() : null;
    }

    /**
     * Raises each plugin the classpath requests to the version given for its id. A version is never lowered.
     */
    public static GradleProject upgrade(GradleProject project, Map<String, @Nullable String> versions, ExecutionContext ctx) {
        List<GroupArtifactVersion> markers = new ArrayList<>();
        versions.forEach((pluginId, version) -> {
            if (version != null) {
                GroupArtifact marker = markerArtifact(pluginId);
                markers.add(new GroupArtifactVersion(marker.getGroupId(), marker.getArtifactId(), version));
            }
        });
        return markers.isEmpty() ? project : project.upgradeBuildscriptDirectDependencyVersions(markers, ctx);
    }

    /**
     * Requests one plugin in place of another, at the given version, or else at the version the other one had.
     */
    public static GradleProject change(GradleProject project, String pluginId, String newPluginId, @Nullable String newVersion,
                                       ExecutionContext ctx) {
        GroupArtifact marker = markerArtifact(pluginId);
        GroupArtifact newMarker = markerArtifact(newPluginId);
        return project.mapBuildscriptConfigurations(c -> c.mapDependencies(d -> isMarker(d, marker) ?
                        d.withGav(new GroupArtifactVersion(newMarker.getGroupId(), newMarker.getArtifactId(),
                                newVersion == null ? d.getVersion() : newVersion)) : d,
                project.getBuildscript().getMavenRepositories(), ctx), ctx);
    }

    /**
     * Stops requesting a plugin.
     */
    public static GradleProject remove(GradleProject project, String pluginId, ExecutionContext ctx) {
        GroupArtifact marker = markerArtifact(pluginId);
        return project.mapBuildscriptConfigurations(c -> c.mapDependencies(d -> isMarker(d, marker) ? null : d,
                project.getBuildscript().getMavenRepositories(), ctx), ctx);
    }

    /**
     * The artifact Gradle finds a plugin through.
     */
    private static GroupArtifact markerArtifact(String pluginId) {
        return new GroupArtifact(pluginId, pluginId + ".gradle.plugin");
    }

    private static boolean isMarker(Dependency d, GroupArtifact marker) {
        return Objects.equals(marker.getGroupId(), d.getGroupId()) && marker.getArtifactId().equals(d.getArtifactId());
    }
}
