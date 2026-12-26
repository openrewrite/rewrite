/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.maven.cache;

import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.tree.*;

import java.net.URI;
import java.util.Optional;

@SuppressWarnings("OptionalAssignedToNull")
public interface MavenPomCache {

    @Nullable
    ResolvedPom getResolvedDependencyPom(ResolvedGroupArtifactVersion dependency);

    void putResolvedDependencyPom(ResolvedGroupArtifactVersion dependency, ResolvedPom resolved);

    @Nullable
    Optional<MavenMetadata> getMavenMetadata(URI repo, GroupArtifactVersion gav);

    void putMavenMetadata(URI repo, GroupArtifactVersion gav, @Nullable MavenMetadata metadata);

    @Nullable
    Optional<Pom> getPom(ResolvedGroupArtifactVersion gav) throws MavenDownloadingException;

    void putPom(ResolvedGroupArtifactVersion gav, @Nullable Pom pom);

    /**
     * Remembers that a repository did not serve a POM.
     *
     * @param responseCode The HTTP status it answered with.
     */
    default void putMissingPom(ResolvedGroupArtifactVersion gav, int responseCode) {
        putPom(gav, null);
    }

    /**
     * The HTTP status a repository answered with for a POM that {@link #getPom} knows is missing, or {@code null}
     * when the cache doesn't know it.
     */
    default @Nullable Integer getMissingPomResponseCode(ResolvedGroupArtifactVersion gav) {
        return null;
    }

    /**
     * Remembers the HTTP status a repository answered with when asked whether it serves a version's jar.
     */
    default void putJarResponseCode(ResolvedGroupArtifactVersion gav, int responseCode) {
    }

    /**
     * The HTTP status stored by {@link #putJarResponseCode}, or {@code null} when the cache doesn't know it.
     */
    default @Nullable Integer getJarResponseCode(ResolvedGroupArtifactVersion gav) {
        return null;
    }

    /**
     * Gets the raw bytes of a POM, keyed like {@link #getPom}. The model builder needs the real XML, and a parsed
     * {@link Pom} does not keep all of it. Returns {@code null} when the cache has no entry and
     * {@link Optional#empty()} when the POM is known not to exist. A cache that always returns {@code null} makes
     * every run download its POMs again.
     */
    @Nullable
    Optional<byte[]> getPomBytes(ResolvedGroupArtifactVersion gav) throws MavenDownloadingException;

    /**
     * Stores the raw bytes of a POM, or {@code null} to remember that no repository has it.
     */
    void putPomBytes(ResolvedGroupArtifactVersion gav, byte @Nullable [] bytes);

    /**
     * Gets the raw bytes of the Gradle {@code .module} file published next to a POM, with the same return values as
     * {@link #getPomBytes}.
     */
    default @Nullable Optional<byte[]> getGradleModuleBytes(ResolvedGroupArtifactVersion gav) throws MavenDownloadingException {
        return null;
    }

    /**
     * Stores the raw bytes of a Gradle {@code .module} file, or {@code null} to remember that no repository has it.
     */
    default void putGradleModuleBytes(ResolvedGroupArtifactVersion gav, byte @Nullable [] bytes) {
    }

    @Nullable
    Optional<MavenRepository> getNormalizedRepository(MavenRepository repository);

    void putNormalizedRepository(MavenRepository repository, MavenRepository normalized);
}
