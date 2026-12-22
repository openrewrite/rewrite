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
package org.openrewrite.maven.internal.resolution;

import lombok.Value;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.cache.MavenPomCache;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The state of one collect, shared with {@link PomArtifactDescriptorReader} and {@link PinnedVersionResolver}. Those
 * are created once with the {@link RepositorySystem}, so each run's inputs travel on the session's config properties.
 * They read them back with {@link #from}. The context also gathers outputs, such as the repository that served each
 * pom and the poms that failed.
 */
@Value
class CollectContext {

    static final String SESSION_KEY = "org.openrewrite.maven.internal.resolution.collectContext";

    RepositorySystem system;
    Path materializeDir;
    MavenPomCache pomCache;
    ReactorWorkspace reactor;
    EffectiveSettings settings;
    ExecutionContext ctx;
    List<MavenRepository> requestRepositories;
    Collection<ResolvedGroupArtifactVersion> pinnedSnapshotVersions;

    // Shared by collects within the same reactor state. A pom reused from the cache skips PomArtifactDescriptorReader,
    // so these keep what an earlier collect in the same reactor state recorded.
    Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy;
    Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies;
    Map<ResolvedGroupArtifactVersion, Pom> reactorPoms;

    Map<GroupArtifactVersion, DescriptorFailure> descriptorFailures = new ConcurrentHashMap<>();

    /** How many poms this collect read. It is 0 when every pom came from the cache. */
    AtomicInteger descriptorReads = new AtomicInteger();

    static CollectContext from(RepositorySystemSession session) {
        Object value = session.getConfigProperties().get(SESSION_KEY);
        if (!(value instanceof CollectContext)) {
            throw new IllegalStateException("no CollectContext in session config property '" + SESSION_KEY + "'");
        }
        return (CollectContext) value;
    }

    /** A dependency whose pom was missing or had an invalid model. */
    @Value
    static class DescriptorFailure {
        boolean missing;

        /** Whether every repository answered that it does not have the pom, as opposed to failing to answer. */
        boolean notFound;

        String reason;
        Map<MavenRepository, String> repositoryResponses;
    }
}
