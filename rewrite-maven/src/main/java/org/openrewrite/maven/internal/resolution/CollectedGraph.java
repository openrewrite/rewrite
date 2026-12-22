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
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
import org.eclipse.aether.graph.DependencyCycle;
import org.eclipse.aether.graph.DependencyNode;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.util.List;
import java.util.Map;

/**
 * The dependency graph that {@link DependencyGraphCollector} hands to {@link DependencyGraphMapper}. It covers every
 * scope and keeps conflict losers, each linked to its winner. It also records the repository that served each pom,
 * the cycles Maven allowed, and the failures it found.
 */
@Value
public class CollectedGraph {

    /** The root of the graph, or {@code null} when a failed collect returned no partial graph. */
    @Nullable DependencyNode root;

    Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy;

    /** The dependencies each pom declares, including inherited ones, for the exclusion report. */
    Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies;

    /** Parsed reactor poms served during collection, kept off the shared {@code MavenPomCache}. */
    Map<ResolvedGroupArtifactVersion, Pom> reactorPoms;

    List<DependencyCycle> cycles;

    /** Failures that fail the resolution, each tied to the direct dependency it came through. */
    List<MavenDownloadingException> directFailures;

    /** Dependencies whose POM was missing or invalid. As in Maven, they stay in the graph without children. */
    List<GroupArtifactVersion> toleratedFailures;

    /** The direct dependencies among {@code toleratedFailures} whose own POM no repository had. */
    List<MavenDownloadingException> missingDirectPoms;

    /** How many poms this collect read. It is 0 when every pom came from the cache. */
    int descriptorReads;
}
