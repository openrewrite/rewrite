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

import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.apache.maven.model.Model;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

import static java.util.Collections.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end coverage of {@link DependencyGraphCollector} against real Maven Resolver: the root effective model is
 * built by {@link EffectiveModelBuilder} and handed to a single verbose collect over MockWebServer, exercising
 * {@link PomArtifactDescriptorReader} (transitive descriptors via the same model builder) and {@link PinnedVersionResolver}.
 * Mirrors {@code EffectiveModelBuilderTest}'s hermetic patterns.
 */
class DependencyGraphCollectorTest {

    private static final String G = "test";

    // (a) Multi-level transitive graph: winner/loser retained with NODE_DATA_WINNER, depth + declaring parent intact.
    @Test
    void winnerLoserAndDepthAreIntact(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("c", "1.0"))))
                    .pom(G, "b", "1", project("b", "jar", deps(dep("c", "2.0"))))
                    .pom(G, "c", "1.0", project("c", "jar", ""))
                    .pom(G, "c", "2.0", project("c", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1"), dep("b", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            List<NodeInfo> all = walk(outcome.getRoot());
            List<NodeInfo> cNodes = withArtifactId(all, "c");
            assertEquals(2, cNodes.size(), "verbose STANDARD retains the losing 'c'");

            NodeInfo winner = cNodes.stream().filter(n -> winnerOf(n.node) == null).findFirst().orElseThrow(AssertionError::new);
            NodeInfo loser = cNodes.stream().filter(n -> winnerOf(n.node) != null).findFirst().orElseThrow(AssertionError::new);
            assertEquals("1.0", winner.node.getArtifact().getVersion());
            assertEquals(2, winner.depth);
            assertEquals("a", winner.parentId, "c:1.0 was declared by a and wins (nearest, first-declared)");
            assertEquals("2.0", loser.node.getArtifact().getVersion());
            assertEquals("b", loser.parentId);
            assertEquals("1.0", winnerOf(loser.node).getArtifact().getVersion(), "NODE_DATA_WINNER points at the winner");
            assertEquals(1, withArtifactId(all, "a").get(0).depth);
            assertEquals("root", withArtifactId(all, "a").get(0).parentId);
        }
    }

    // (b) Conflict at unequal depth: the nearer (direct) version wins over the deeper transitive.
    @Test
    void nearerVersionWinsAtUnequalDepth(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("c", "1.0"))))
                    .pom(G, "c", "1.0", project("c", "jar", ""))
                    .pom(G, "c", "2.0", project("c", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("c", "2.0"), dep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            List<NodeInfo> cNodes = withArtifactId(walk(outcome.getRoot()), "c");
            NodeInfo winner = cNodes.stream().filter(n -> winnerOf(n.node) == null).findFirst().orElseThrow(AssertionError::new);
            NodeInfo loser = cNodes.stream().filter(n -> winnerOf(n.node) != null).findFirst().orElseThrow(AssertionError::new);
            assertEquals("2.0", winner.node.getArtifact().getVersion(), "the direct c:2.0 (depth 1) is nearest");
            assertEquals(1, winner.depth);
            assertEquals("1.0", loser.node.getArtifact().getVersion());
            assertEquals(2, loser.depth);
        }
    }

    // (c) Exclusions prune matching transitives — exact g:a and the '*' wildcard (Maven's stock semantics, no glob).
    @Test
    void exclusionsPruneExactAndWildcard(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("c", "1.0"))))
                    .pom(G, "b", "1", project("b", "jar", deps(dep("d", "1.0"))))
                    .pom(G, "c", "1.0", project("c", "jar", ""))
                    .pom(G, "d", "1.0", project("d", "jar", ""));
            // a excludes exactly test:c; b excludes test:* (wildcard artifactId).
            String rootXml = project("root", "jar",
                    "<dependencies>" +
                    depWithExclusions("a", "1", exclusion(G, "c")) +
                    depWithExclusions("b", "1", exclusion(G, "*")) +
                    "</dependencies>");

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            List<NodeInfo> all = walk(outcome.getRoot());
            assertFalse(withArtifactId(all, "a").isEmpty());
            assertFalse(withArtifactId(all, "b").isEmpty());
            assertTrue(withArtifactId(all, "c").isEmpty(), "exact exclusion test:c pruned c");
            assertTrue(withArtifactId(all, "d").isEmpty(), "wildcard exclusion test:* pruned d");
        }
    }

    // (d) Optional is kept for a direct dependency and skipped for a transitive one (OptionalDependencySelector.fromDirect).
    @Test
    void optionalDirectKeptTransitiveSkipped(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar",
                            deps(optionalDep("x", "1"), dep("y", "1"))))
                    .pom(G, "x", "1", project("x", "jar", ""))
                    .pom(G, "y", "1", project("y", "jar", ""));
            String rootXml = project("root", "jar", deps(optionalDep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            List<NodeInfo> all = walk(outcome.getRoot());
            assertFalse(withArtifactId(all, "a").isEmpty(), "optional direct dependency kept");
            assertFalse(withArtifactId(all, "y").isEmpty(), "non-optional transitive kept");
            assertTrue(withArtifactId(all, "x").isEmpty(), "optional transitive skipped");
        }
    }

    // (e) Root dependencyManagement applied to a transitive: managed version/scope/exclusion visible as premanaged state.
    @Test
    void managedVersionScopeExclusionVisibleAsPremanagedState(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("c", "1.0"))))
                    .pom(G, "c", "1.5", project("c", "jar", deps(dep("extra", "1"))))
                    .pom(G, "extra", "1", project("extra", "jar", ""));
            String managedC = "<dependency><groupId>" + G + "</groupId><artifactId>c</artifactId><version>1.5</version>" +
                    "<scope>runtime</scope><exclusions>" + exclusion(G, "extra") + "</exclusions></dependency>";
            String rootXml = project("root", "jar",
                    deps(dep("a", "1")) +
                    "<dependencyManagement><dependencies>" + managedC + "</dependencies></dependencyManagement>");

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            DependencyNode c = withArtifactId(walk(outcome.getRoot()), "c").get(0).node;
            assertEquals("1.5", c.getArtifact().getVersion(), "managed version applied");
            assertEquals("1.0", DependencyManagerUtils.getPremanagedVersion(c), "premanaged (original) version exposed");
            assertTrue((c.getManagedBits() & DependencyNode.MANAGED_VERSION) != 0);
            assertEquals("runtime", c.getDependency().getScope(), "managed scope applied");
            assertEquals("compile", DependencyManagerUtils.getPremanagedScope(c));
            assertTrue((c.getManagedBits() & DependencyNode.MANAGED_SCOPE) != 0);
            assertTrue((c.getManagedBits() & DependencyNode.MANAGED_EXCLUSIONS) != 0, "managed exclusion recorded");
            assertTrue(withArtifactId(walk(outcome.getRoot()), "extra").isEmpty(), "managed exclusion pruned 'extra'");
        }
    }

    // (f) A pinned transitive snapshot resolves to its dated build with no metadata read.
    @Test
    void pinnedSnapshotHonoredTransitivelyWithoutMetadata(@TempDir Path tmp) throws Exception {
        String dated = "1.0-20260101.120000-1";
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("s", "1.0-SNAPSHOT"))))
                    .snapshotPom(G, "s", "1.0-SNAPSHOT", dated, project("s", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1")));

            ExecutionContext ctx = ctx(new InMemoryMavenPomCache());
            MavenExecutionContextView.view(ctx).setPinnedSnapshotVersions(singletonList(
                    new ResolvedGroupArtifactVersion(server.baseUrl(), G, "s", "1.0-SNAPSHOT", dated)));

            CollectedGraph outcome = collect(server, tmp, ctx, emptyReactor(), rootXml);

            assertFalse(withArtifactId(walk(outcome.getRoot()), "s").isEmpty(), "the pinned snapshot was collected");
            assertTrue(outcome.getDirectFailures().isEmpty());
            assertTrue(server.requests.stream().noneMatch(r -> r.contains("maven-metadata")),
                    () -> "pinning must short-circuit metadata: " + server.requests);
        }
    }

    // (g) A transitive dependency that is a reactor member is served from the workspace, never the repository.
    @Test
    void reactorMemberServedFromWorkspaceAsTransitive(@TempDir Path tmp) throws Exception {
        Path rPath = Paths.get("r", "pom.xml");
        String rXml = project("r", "jar", deps(dep("leaf", "1")));
        Map<Path, byte[]> bytesByPath = new HashMap<>();
        bytesByPath.put(rPath, rXml.getBytes(StandardCharsets.UTF_8));
        Map<Path, Pom> projectPoms = new HashMap<>();
        projectPoms.put(rPath, parse(rXml, rPath));
        ReactorWorkspace reactor = new ReactorWorkspace(projectPoms, pom -> bytesByPath.get(pom.getSourcePath()));

        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("r", "1"))))
                    .pom(G, "leaf", "1", project("leaf", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), reactor, rootXml);

            List<NodeInfo> all = walk(outcome.getRoot());
            assertFalse(withArtifactId(all, "r").isEmpty(), "reactor member present as a transitive");
            assertFalse(withArtifactId(all, "leaf").isEmpty(), "its transitive resolved");
            assertTrue(server.requests.stream().noneMatch(r -> r.contains("/r/1/")),
                    () -> "the reactor member's pom must come from the workspace: " + server.requests);
            assertTrue(outcome.getServedBy().entrySet().stream().anyMatch(served ->
                            "leaf".equals(served.getKey().getArtifactId()) &&
                            server.baseUrl().equals(served.getValue().getUri())),
                    () -> "the transitive is attributed to the repository that served it: " + outcome.getServedBy());
        }
    }

    // (h) A dependency cycle is recorded and tolerated; the collect completes.
    @Test
    void dependencyCycleRecordedAndTolerated(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("b", "1"))))
                    .pom(G, "b", "1", project("b", "jar", deps(dep("a", "1"))));
            String rootXml = project("root", "jar", deps(dep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertNotNull(outcome.getRoot(), "collect completes despite the cycle");
            assertFalse(outcome.getCycles().isEmpty(), "the a<->b cycle is recorded in CollectResult.getCycles()");
            assertTrue(outcome.getDirectFailures().isEmpty());
        }
    }

    // (i) A jar-typed transitive whose POM 404s fails at any depth (real Maven fails it too);
    // the collect still completes over the partial graph so the resolvable scopes are projected.
    @Test
    void missingJarTransitiveIsTolerated(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("gone", "1"))));
            String rootXml = project("root", "jar", deps(dep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertNotNull(outcome.getRoot());
            assertTrue(outcome.getDirectFailures().isEmpty(), () -> "a missing POM is tolerated: " + outcome.getDirectFailures());
            assertFalse(withArtifactId(walk(outcome.getRoot()), "gone").isEmpty(), "the dependency stays in the graph");
            assertTrue(outcome.getMissingDirectPoms().isEmpty(), "only direct dependencies are flagged");
        }
    }

    // AndroidX poms pin their siblings to exact versions, so two paths can ask for c:[2.0] and c:[1.0].
    @Test
    void conflictingExactVersionRangesFallBackToNearest(@TempDir Path tmp) throws Exception {
        String metaXml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" +
                "<metadata><groupId>test</groupId><artifactId>c</artifactId><versioning>" +
                "<latest>2.0</latest><release>2.0</release><versions><version>1.0</version><version>2.0</version></versions>" +
                "<lastUpdated>20260101000000</lastUpdated></versioning></metadata>";
        try (MockMavenServer server = new MockMavenServer()) {
            server.metadata(G, "c", metaXml)
                    .pom(G, "a", "1", project("a", "jar", deps(dep("c", "[2.0]"))))
                    .pom(G, "b", "1", project("b", "jar", deps(dep("d", "1"))))
                    .pom(G, "d", "1", project("d", "jar", deps(dep("c", "[1.0]"))))
                    .pom(G, "c", "1.0", project("c", "jar", ""))
                    .pom(G, "c", "2.0", project("c", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1"), dep("b", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertTrue(outcome.getDirectFailures().isEmpty(), () -> "the conflict is not a failure: " + outcome.getDirectFailures());
            NodeInfo winner = withArtifactId(walk(outcome.getRoot()), "c").stream()
                    .filter(n -> winnerOf(n.node) == null)
                    .findFirst().orElseThrow(AssertionError::new);
            assertEquals("2.0", winner.node.getArtifact().getVersion(), "the nearest c wins");
            assertEquals("a", winner.parentId);
        }
    }

    @Test
    void repositoryThatCanNeverBeRequestedLeavesAMissingPomNotFound(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar",
                    "<repositories><repository><id>bucket</id><url>s3://bucket/repo</url></repository></repositories>" +
                    deps(dep("gone", "1"))));
            String rootXml = project("root", "jar", deps(dep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertTrue(outcome.getDirectFailures().isEmpty(), () -> "the s3 repository is skipped: " + outcome.getDirectFailures());
            assertFalse(withArtifactId(walk(outcome.getRoot()), "gone").isEmpty(), "the dependency stays in the graph");
        }
    }

    @Test
    void unavailableJarTransitiveFails(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("down", "1"))))
                    .unavailable(G, "down", "1");
            String rootXml = project("root", "jar", deps(dep("a", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertNotNull(outcome.getRoot(), "collect completes over the partial graph");
            assertTrue(outcome.getDirectFailures().stream().anyMatch(e -> e.getFailedOn() != null &&
                            "down".equals(e.getFailedOn().getArtifactId())),
                    () -> "the unavailable jar transitive is a failure: " + outcome.getDirectFailures());
        }
    }

    @Test
    void missingDirectIsToleratedAndFlagged(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "present", "1", project("present", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("present", "1"), dep("gone", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertNotNull(outcome.getRoot());
            assertTrue(outcome.getDirectFailures().isEmpty(), () -> "a missing POM is tolerated: " + outcome.getDirectFailures());
            assertEquals(1, outcome.getMissingDirectPoms().size());
            assertEquals("gone", outcome.getMissingDirectPoms().get(0).getRoot().getArtifactId());
            assertEquals(List.of("HTTP 404"),
                    List.copyOf(outcome.getMissingDirectPoms().get(0).getRepositoryResponses().values()),
                    "the status the repository answered");
        }
    }

    @Test
    void unavailableDirectFails(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "present", "1", project("present", "jar", ""))
                    .unavailable(G, "down", "1");
            String rootXml = project("root", "jar", deps(dep("present", "1"), dep("down", "1")));

            CollectedGraph outcome = collect(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            assertNotNull(outcome.getRoot());
            assertEquals(1, outcome.getDirectFailures().size(), () -> "the unavailable direct dependency fails");
            MavenDownloadingException failure = outcome.getDirectFailures().get(0);
            assertEquals("down", failure.getRoot().getArtifactId());
        }
    }

    // Maven Resolver before 2.0.25 never completed a descriptor read that threw an Error on a worker thread, so the
    // collect waited forever.
    @Test
    @Timeout(60)
    void errorOnAWorkerThreadFailsTheCollect(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1")));
            Model model = buildRootModel(server, tmp, ctx(new InMemoryMavenPomCache()), emptyReactor(), rootXml);

            ExecutionContext ctx = ctx(new InMemoryMavenPomCache());
            HttpUrlConnectionSender sender = sender();
            HttpSenderExecutionContextView.view(ctx).setHttpSender(request -> {
                if (request.getUrl().getPath().contains("/a/1/")) {
                    throw new NoClassDefFoundError("simulated");
                }
                return sender.send(request);
            });

            CollectedGraph outcome;
            try (DependencyGraphCollector collector = new DependencyGraphCollector()) {
                outcome = collector.collect(model, requested(rootXml), repos(server), settings(),
                        TestResolverSettings.of(ctx), emptyReactor(), tmp.resolve("collect"), ctx);
            }

            assertEquals(1, outcome.getDirectFailures().size(),
                    () -> "the collect fails: " + outcome.getDirectFailures());
        }
    }

    // (j) A warm re-collect on the same session cache performs zero network requests.
    @Test
    void warmReCollectPerformsNoNetwork(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer();
             DependencyGraphCollector collector = new DependencyGraphCollector()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("c", "1.0"))))
                    .pom(G, "c", "1.0", project("c", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1")));
            ExecutionContext ctx = ctx(new InMemoryMavenPomCache());
            Model model = buildRootModel(server, tmp, ctx, emptyReactor(), rootXml);

            collector.collect(model, requested(rootXml), repos(server), settings(),
                    TestResolverSettings.of(ctx), emptyReactor(), tmp.resolve("scratch"), ctx);
            int afterCold = server.requestCount();
            assertTrue(afterCold > 0);

            CollectedGraph warm = collector.collect(model, requested(rootXml), repos(server), settings(),
                    TestResolverSettings.of(ctx), emptyReactor(), tmp.resolve("scratch"), ctx);
            assertFalse(withArtifactId(walk(warm.getRoot()), "c").isEmpty());
            assertEquals(afterCold, server.requestCount(), () -> "warm re-collect hit the network: " + server.requests);
        }
    }

    // Perf sanity (5): the warm re-collect rebuilds no effective models — the descriptor pool serves the second pass.
    @Test
    void warmReCollectRebuildsNoModels(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer();
             DependencyGraphCollector collector = new DependencyGraphCollector()) {
            server.pom(G, "a", "1", project("a", "jar", deps(dep("c", "1.0"))))
                    .pom(G, "c", "1.0", project("c", "jar", ""));
            String rootXml = project("root", "jar", deps(dep("a", "1")));
            ExecutionContext ctx = ctx(new InMemoryMavenPomCache());
            Model model = buildRootModel(server, tmp, ctx, emptyReactor(), rootXml);

            CollectedGraph cold = collector.collect(model, requested(rootXml), repos(server), settings(),
                    TestResolverSettings.of(ctx), emptyReactor(), tmp.resolve("scratch"), ctx);
            assertTrue(cold.getDescriptorReads() > 0, "the cold collect builds descriptors");

            CollectedGraph warm = collector.collect(model, requested(rootXml), repos(server), settings(),
                    TestResolverSettings.of(ctx), emptyReactor(), tmp.resolve("scratch"), ctx);
            assertEquals(0, warm.getDescriptorReads(), "the warm collect rebuilds no models (served from the DataPool)");
        }
    }

    // ---- harness ----

    private CollectedGraph collect(MockMavenServer server, Path tmp, ExecutionContext ctx,
                                   ReactorWorkspace reactor, String rootXml) throws Exception {
        Model model = buildRootModel(server, tmp, ctx, reactor, rootXml);
        try (DependencyGraphCollector collector = new DependencyGraphCollector()) {
            return collector.collect(model, requested(rootXml), repos(server), settings(),
                    TestResolverSettings.of(ctx), reactor, tmp.resolve("collect"), ctx);
        }
    }

    private Model buildRootModel(MockMavenServer server, Path tmp, ExecutionContext ctx, ReactorWorkspace reactor,
                                 String rootXml) throws Exception {
        try (RepositorySystemSessionFactory factory = new RepositorySystemSessionFactory();
             CloseableSession session = factory.newSession(tmp.resolve("eff-lrm"), TestResolverSettings.of(sender()))) {
            EffectiveModelBuilder modelBuilder = new EffectiveModelBuilder(factory.getRepositorySystem(), session,
                    repos(server), null, true);
            ModelBuildingOutcome outcome = modelBuilder.build(rootXml.getBytes(StandardCharsets.UTF_8),
                    requested(rootXml), settings(), reactor, ctx);
            assertTrue(outcome.isSuccess(), () -> "root effective model build failed: " + outcome.getFailure());
            return outcome.getResult().getEffectiveModel();
        }
    }

    private static HttpUrlConnectionSender sender() {
        return new HttpUrlConnectionSender(Duration.ofSeconds(10), Duration.ofSeconds(10));
    }

    private static List<MavenRepository> repos(MockMavenServer server) {
        return singletonList(new MavenRepository("mock", server.baseUrl(), "true", "true", false, null, null, null, null));
    }

    private static ExecutionContext ctx(InMemoryMavenPomCache cache) {
        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView.view(ctx).setPomCache(cache);
        HttpSenderExecutionContextView.view(ctx).setHttpSender(sender());
        return ctx;
    }

    private static EffectiveSettings settings() {
        return new EffectiveSettings(emptyList(), emptyList(), emptyMap(), null);
    }

    private static ReactorWorkspace emptyReactor() {
        return new ReactorWorkspace(emptyMap(), (Function<Pom, byte[]>) p -> null);
    }

    private static Pom requested(String rootXml) {
        return parse(rootXml, Paths.get("pom.xml"));
    }

    private static Pom parse(String xml, Path path) {
        return RawPom.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), null).toPom(path, null);
    }

    // ---- graph walk ----

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class NodeInfo {
        final DependencyNode node;
        final int depth;
        final @Nullable String parentId;
    }

    private static List<NodeInfo> walk(DependencyNode root) {
        List<NodeInfo> out = new ArrayList<>();
        walk(root, 0, null, out, Collections.newSetFromMap(new IdentityHashMap<>()));
        return out;
    }

    private static void walk(DependencyNode node, int depth, @Nullable String parentId,
                             List<NodeInfo> out, Set<DependencyNode> visited) {
        if (!visited.add(node)) {
            return;
        }
        out.add(new NodeInfo(node, depth, parentId));
        String id = node.getArtifact() == null ? null : node.getArtifact().getArtifactId();
        for (DependencyNode child : node.getChildren()) {
            walk(child, depth + 1, id, out, visited);
        }
    }

    private static List<NodeInfo> withArtifactId(List<NodeInfo> nodes, String artifactId) {
        List<NodeInfo> out = new ArrayList<>();
        for (NodeInfo ni : nodes) {
            if (ni.node.getArtifact() != null && artifactId.equals(ni.node.getArtifact().getArtifactId())) {
                out.add(ni);
            }
        }
        return out;
    }

    private static @Nullable DependencyNode winnerOf(DependencyNode node) {
        Object w = node.getData().get(ConflictResolver.NODE_DATA_WINNER);
        return w instanceof DependencyNode ? (DependencyNode) w : null;
    }

    // ---- pom XML builders ----

    private static String project(String artifactId, String packaging, String body) {
        return "<project xmlns='http://maven.apache.org/POM/4.0.0'>" +
                "<modelVersion>4.0.0</modelVersion>" +
                "<groupId>" + G + "</groupId>" +
                "<artifactId>" + artifactId + "</artifactId>" +
                "<version>1</version>" +
                "<packaging>" + packaging + "</packaging>" +
                body + "</project>";
    }

    private static String deps(String... dep) {
        return "<dependencies>" + String.join("", dep) + "</dependencies>";
    }

    private static String dep(String artifactId, String version) {
        return "<dependency><groupId>" + G + "</groupId><artifactId>" + artifactId + "</artifactId>" +
                "<version>" + version + "</version></dependency>";
    }

    private static String optionalDep(String artifactId, String version) {
        return "<dependency><groupId>" + G + "</groupId><artifactId>" + artifactId + "</artifactId>" +
                "<version>" + version + "</version><optional>true</optional></dependency>";
    }

    private static String depWithExclusions(String artifactId, String version, String... exclusion) {
        return "<dependency><groupId>" + G + "</groupId><artifactId>" + artifactId + "</artifactId>" +
                "<version>" + version + "</version><exclusions>" + String.join("", exclusion) + "</exclusions></dependency>";
    }

    private static String exclusion(String groupId, String artifactId) {
        return "<exclusion><groupId>" + groupId + "</groupId><artifactId>" + artifactId + "</artifactId></exclusion>";
    }
}
