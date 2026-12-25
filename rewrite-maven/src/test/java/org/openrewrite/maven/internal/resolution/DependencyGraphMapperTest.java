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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.apache.maven.model.Model;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.internal.resolution.FixtureHarness.GraphResolution;
import org.openrewrite.maven.tree.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;

import static java.util.Collections.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit probes on {@link DependencyGraphMapper} output: the instance-identity contracts, per-scope
 * membership, and the partial-failure aggregation shape.
 */
class DependencyGraphMapperTest {

    private static final String G = "test";

    // (b) requested is threaded at depth 0 (== the requested-pom Dependency); within a scope the flat list and the
    // nested child graph share instances; across scopes the same coordinate is a distinct instance.
    @Test
    void instanceIdentityContracts() {
        GraphResolution resolution = FixtureHarness.resolveGraph("conflict-unequal-depth");
        MavenResolutionResult mrr = new MavenResolutionResult(UUID.randomUUID(), null, resolution.getPom(),
                emptyList(), null, resolution.getDependencies(), null, resolution.getActiveProfiles(),
                resolution.getInjectedProperties());

        List<ResolvedDependency> compile = mrr.getDependencies().get(Scope.Compile);
        List<Dependency> requested = mrr.getPom().getRequestedDependencies();

        // depth-0 requested threading: the requested is a requested-pom instance, and getResolvedDependency resolves it
        // by reference (to some scope's instance — it scans scopes in reverse-ordinal order).
        for (ResolvedDependency direct : compile) {
            if (direct.getDepth() == 0) {
                assertTrue(requested.stream().anyMatch(r -> r == direct.getRequested()),
                        () -> "depth-0 requested must be a requested-pom instance: " + direct.getGav());
                ResolvedDependency looked = mrr.getResolvedDependency(direct.getRequested());
                assertNotNull(looked, () -> "getResolvedDependency must resolve by reference: " + direct.getGav());
                assertEquals(direct.getGav(), looked.getGav());
            }
        }

        // within-scope sharing: a parent's nested child is the very object in the flat list.
        ResolvedDependency a = byArtifact(compile, "a");
        assertFalse(a.getDependencies().isEmpty(), "a has a transitive (c)");
        ResolvedDependency nestedC = a.getDependencies().get(0);
        assertSame(nestedC, byArtifact(compile, "c"), "nested child == flat-list instance within a scope");

        // cross-scope non-sharing: same coordinate, distinct instance per scope.
        List<ResolvedDependency> runtime = mrr.getDependencies().get(Scope.Runtime);
        ResolvedDependency compileA = byArtifact(compile, "a");
        ResolvedDependency runtimeA = byArtifact(runtime, "a");
        assertEquals(compileA.getGav(), runtimeA.getGav());
        assertNotSame(compileA, runtimeA, "instances are never shared across scopes");
    }

    // (c) The per-scope membership matrix on a fixture with all four scopes + optional + provided.
    @Test
    void perScopeMembership() {
        Map<Scope, List<ResolvedDependency>> dependencies = FixtureHarness.resolveGraph("scope-matrix").getDependencies();

        assertThat(coordinates(dependencies.get(Scope.Compile))).containsExactly("c-dep", "c-trans", "o-dep", "p-dep");
        assertThat(coordinates(dependencies.get(Scope.Runtime))).containsExactly("c-dep", "c-trans", "o-dep", "r-dep", "r-trans");
        assertThat(coordinates(dependencies.get(Scope.Test)))
                .containsExactly("c-dep", "c-trans", "o-dep", "p-dep", "r-dep", "r-trans", "t-dep");
        assertThat(coordinates(dependencies.get(Scope.Provided))).containsExactly("p-dep");
    }

    // (d) A direct dependency failing in one scope keeps the complete model: the resolvable scopes are fully populated
    // (partialResult), the failing scope is omitted, and the error is surfaced deduped by (root GA, failed GAV).
    @Test
    void partialFailureKeepsCompleteModelAndSurfacesError(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            // test:down answers with a server error, so its POM is unavailable rather than missing
            server.pom(G, "present", "1", project("present", "jar", ""))
                    .unavailable(G, "down", "1");
            String rootXml = project("root", "jar",
                    "<dependencies>" +
                    dep("present", "1") +
                    "<dependency><groupId>" + G + "</groupId><artifactId>down</artifactId><version>1</version>" +
                    "<scope>test</scope></dependency>" +
                    "</dependencies>");

            MavenDownloadingExceptions thrown = null;
            Map<Scope, List<ResolvedDependency>> partial = null;
            ExecutionContext ctx = ctx();
            try {
                map(server, tmp, ctx, rootXml);
                fail("expected a MavenDownloadingExceptions for the unavailable test-scoped dependency");
            } catch (MavenDownloadingExceptions e) {
                thrown = e;
                assertNotNull(e.getPartialResult(), "the complete model is carried as partialResult");
                partial = e.getPartialResult().getDependencies();
            }

            // The error is surfaced once, attributed to the failed dependency.
            assertEquals(1, thrown.getExceptions().size(), "one exception, deduped across scopes");
            MavenDownloadingException failure = thrown.getExceptions().get(0);
            assertEquals("down", failure.getRoot().getArtifactId());

            // Resolvable scopes are populated; the failing Test scope is omitted.
            assertThat(partial).containsKeys(Scope.Compile, Scope.Runtime, Scope.Provided).doesNotContainKey(Scope.Test);
            assertThat(coordinates(partial.get(Scope.Compile))).containsExactly("present");
        }
    }

    // Maven gives a conflict winner the widest scope in its conflict group. c:2.0 wins under the test-scoped x, but
    // c:1.0 loses on a compile path, so c:2.0 is on the compile classpath, where the loser is.
    @Test
    void winnerJoinsAScopeWhereALoserIs(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "x", "1", project("x", "jar", "<dependencies>" + dep("c", "2.0") + "</dependencies>"))
                    .pom(G, "y", "1", project("y", "jar", "<dependencies>" + dep("z", "1") + "</dependencies>"))
                    .pom(G, "z", "1", project("z", "jar", "<dependencies>" + dep("c", "1.0") + "</dependencies>"))
                    .pom(G, "c", "1.0", project("c", "jar", ""))
                    .pom(G, "c", "2.0", project("c", "jar", ""));
            String rootXml = project("root", "jar", "<dependencies>" + scoped("x", "1", "test") + dep("y", "1") +
                                                    "</dependencies>");

            Map<Scope, List<ResolvedDependency>> dependencies = map(server, tmp, ctx(), rootXml);

            assertThat(coordinates(dependencies.get(Scope.Compile))).containsExactly("c", "y", "z");
            assertThat(byArtifact(dependencies.get(Scope.Compile), "c").getVersion()).isEqualTo("2.0");
            assertThat(byArtifact(dependencies.get(Scope.Compile), "z").getDependencies())
                    .extracting(ResolvedDependency::getArtifactId).containsExactly("c");
            assertThat(coordinates(dependencies.get(Scope.Test))).containsExactly("c", "x", "y", "z");
        }
    }

    @Test
    void jarAndTestJarOfOneArtifactKeepTheirOwnDeclarations(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "core", "1", project("core", "jar", ""));
            String rootXml = project("root", "jar", "<dependencies>" + dep("core", "1") +
                                                    "<dependency><groupId>" + G + "</groupId><artifactId>core</artifactId>" +
                                                    "<version>1</version><type>test-jar</type><scope>test</scope></dependency>" +
                                                    "</dependencies>");

            Map<Scope, List<ResolvedDependency>> dependencies = map(server, tmp, ctx(), rootXml);

            assertThat(dependencies.get(Scope.Compile)).singleElement()
                    .satisfies(core -> assertThat(core.getType()).isNotEqualTo("test-jar"));
            assertThat(dependencies.get(Scope.Test)).extracting(ResolvedDependency::getType)
                    .containsExactlyInAnyOrder("jar", "test-jar");
        }
    }

    // A dependency's POM that declares an artifact's test-jar before the artifact itself
    @Test
    void transitiveTestJarDeclaredFirst(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", "<dependencies>" +
                                                        "<dependency><groupId>" + G + "</groupId><artifactId>core</artifactId>" +
                                                        "<version>2</version><type>test-jar</type><scope>test</scope></dependency>" +
                                                        dep("core", "1") + "</dependencies>"))
                    .pom(G, "core", "1", project("core", "jar", ""));
            String rootXml = project("root", "jar", "<dependencies>" + dep("a", "1") + "</dependencies>");

            Map<Scope, List<ResolvedDependency>> dependencies = map(server, tmp, ctx(), rootXml);

            assertThat(coordinates(dependencies.get(Scope.Compile))).containsExactly("a", "core");
            assertThat(byArtifact(dependencies.get(Scope.Compile), "core").getRequested().getVersion()).isEqualTo("1");
        }
    }

    // A transitive dependency's requested is its declaration in the POM that declares it: null where that POM's own
    // management supplies the version, matched through a ${project.groupId} groupId, with ${project.parent.*}
    // interpolated and an empty classifier kept empty
    @Test
    void transitiveRequestedIsTheDeclaration(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            String header = "<project xmlns='http://maven.apache.org/POM/4.0.0'><modelVersion>4.0.0</modelVersion>";
            server.pom(G, "p", "7", header + "<groupId>" + G + "</groupId><artifactId>p</artifactId>" +
                                    "<version>7</version><packaging>pom</packaging></project>")
                    .pom(G, "a", "1", header +
                                      "<parent><groupId>" + G + "</groupId><artifactId>p</artifactId>" +
                                      "<version>7</version></parent>" +
                                      "<artifactId>a</artifactId><version>1</version>" +
                                      "<dependencyManagement><dependencies>" + dep("c", "1.0") +
                                      "</dependencies></dependencyManagement>" +
                                      "<dependencies>" +
                                      "<dependency><groupId>${project.groupId}</groupId><artifactId>d</artifactId>" +
                                      "<version>${project.parent.version}</version><classifier></classifier>" +
                                      "</dependency>" +
                                      "<dependency><groupId>" + G + "</groupId><artifactId>c</artifactId></dependency>" +
                                      "</dependencies></project>")
                    .pom(G, "c", "1.0", project("c", "jar", ""))
                    .pom(G, "d", "7", project("d", "jar", ""));
            String rootXml = project("root", "jar", "<dependencies>" + dep("a", "1") + "</dependencies>");

            List<ResolvedDependency> compile = map(server, tmp, ctx(), rootXml).get(Scope.Compile);

            assertThat(coordinates(compile)).containsExactly("a", "c", "d");
            assertThat(byArtifact(compile, "c").getRequested().getVersion()).isNull();
            assertThat(byArtifact(compile, "d").getRequested().getVersion()).isEqualTo("7");
            assertThat(byArtifact(compile, "d").getRequested().getClassifier()).isEmpty();
        }
    }

    @Test
    void transitiveRequestedKeepsDeclaredScopeAndExclusions(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "direct", "1", project("direct", "jar", """
                    <dependencies>
                      <dependency>
                        <groupId>%1$s</groupId>
                        <artifactId>transitive</artifactId>
                        <version>1</version>
                        <exclusions>
                          <exclusion><groupId>%1$s</groupId><artifactId>excluded-by-direct</artifactId></exclusion>
                        </exclusions>
                      </dependency>
                      %2$s
                    </dependencies>
                    """.formatted(G, scoped("runtime-transitive", "1", "runtime"))))
                    .pom(G, "transitive", "1", project("transitive", "jar",
                            "<dependencies>" + dep("nested-transitive", "1") + "</dependencies>"))
                    .pom(G, "nested-transitive", "1", project("nested-transitive", "jar", ""))
                    .pom(G, "runtime-transitive", "1", project("runtime-transitive", "jar", ""));
            String rootXml = project("root", "jar", """
                    <dependencies>
                      <dependency>
                        <groupId>%1$s</groupId>
                        <artifactId>direct</artifactId>
                        <version>1</version>
                        <exclusions>
                          <exclusion><groupId>%1$s</groupId><artifactId>excluded-by-root</artifactId></exclusion>
                        </exclusions>
                      </dependency>
                    </dependencies>
                    """.formatted(G));

            List<ResolvedDependency> runtime = map(server, tmp, ctx(), rootXml).get(Scope.Runtime);

            assertThat(byArtifact(runtime, "runtime-transitive").getRequested().getScope()).isEqualTo("runtime");
            assertThat(byArtifact(runtime, "transitive").getRequested().getExclusions())
              .containsExactly(new GroupArtifact(G, "excluded-by-direct"), new GroupArtifact(G, "excluded-by-root"));
            assertThat(byArtifact(runtime, "nested-transitive").getRequested().getExclusions())
              .containsExactly(new GroupArtifact(G, "excluded-by-direct"), new GroupArtifact(G, "excluded-by-root"));
        }
    }

    @Test
    void transitiveExclusionWithoutArtifactIdExcludesNothing(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "direct", "1", project("direct", "jar", """
                    <dependencies>
                      <dependency>
                        <groupId>%1$s</groupId>
                        <artifactId>transitive</artifactId>
                        <version>1</version>
                        <exclusions>
                          <exclusion><groupId>*</groupId></exclusion>
                        </exclusions>
                      </dependency>
                    </dependencies>
                    """.formatted(G)))
                    .pom(G, "transitive", "1", project("transitive", "jar",
                            "<dependencies>" + dep("nested-transitive", "1") + "</dependencies>"))
                    .pom(G, "nested-transitive", "1", project("nested-transitive", "jar", ""));
            String rootXml = project("root", "jar", "<dependencies>" + dep("direct", "1") + "</dependencies>");

            List<ResolvedDependency> compile = map(server, tmp, ctx(), rootXml).get(Scope.Compile);

            assertThat(coordinates(compile)).containsExactly("direct", "nested-transitive", "transitive");
            assertThat(byArtifact(compile, "direct").findDependency(G, "nested-transitive")).isNotNull();
            assertThat(byArtifact(compile, "direct").findDependencies(G, "nested-transitive")).hasSize(1);
        }
    }

    @Test
    void directExclusionWithoutArtifactIdExcludesNothing(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "direct", "1", project("direct", "jar",
                            "<dependencies>" + dep("nested", "1") + "</dependencies>"))
                    .pom(G, "nested", "1", project("nested", "jar", ""));
            String rootXml = project("root", "jar", """
                    <dependencies>
                      <dependency>
                        <groupId>%1$s</groupId>
                        <artifactId>direct</artifactId>
                        <version>1</version>
                        <exclusions>
                          <exclusion><groupId>*</groupId></exclusion>
                        </exclusions>
                      </dependency>
                    </dependencies>
                    """.formatted(G));

            List<ResolvedDependency> compile = map(server, tmp, ctx(), rootXml).get(Scope.Compile);

            assertThat(coordinates(compile)).containsExactly("direct", "nested");
            ResolvedDependency direct = byArtifact(compile, "direct");
            assertThat(direct.findDependency(G, "nested")).isNotNull();
            assertThat(direct.findDependencies(G, "nested")).hasSize(1);
            assertThat(direct.getEffectiveExclusions()).isEmpty();
        }
    }

    @Test
    void effectiveExclusionsNameWhatTheDeclarerPruned(@TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "a", "1", project("a", "jar", "<dependencies>" + dep("b", "1") + "</dependencies>"))
                    .pom(G, "b", "1", project("b", "jar", "<dependencies>" + dep("c", "1") + "</dependencies>"))
                    .pom(G, "c", "1", project("c", "jar", ""));
            String rootXml = project("root", "jar", "<dependencies><dependency><groupId>" + G + "</groupId>" +
                                                    "<artifactId>a</artifactId><version>1</version><exclusions><exclusion>" +
                                                    "<groupId>" + G + "</groupId><artifactId>c</artifactId>" +
                                                    "</exclusion></exclusions></dependency></dependencies>");

            List<ResolvedDependency> compile = map(server, tmp, ctx(), rootXml).get(Scope.Compile);

            assertThat(coordinates(compile)).containsExactly("a", "b");
            assertThat(byArtifact(compile, "a").getEffectiveExclusions()).containsExactly(new GroupArtifact(G, "c"));
        }
    }

    @CsvSource({
      "*, nest*",
      "*, neste?",
      "*, NESTED",
      "te*, nested"
    })
    @ParameterizedTest
    void exclusionMatchesOnlyExactNameOrBareWildcard(String groupId, String artifactId,
                                                     @TempDir Path tmp) throws Exception {
        try (MockMavenServer server = new MockMavenServer()) {
            server.pom(G, "direct", "1", project("direct", "jar",
                            "<dependencies>" + dep("nested", "1") + "</dependencies>"))
                    .pom(G, "nested", "1", project("nested", "jar", ""));
            String rootXml = project("root", "jar", """
                    <dependencies>
                      <dependency>
                        <groupId>%1$s</groupId>
                        <artifactId>direct</artifactId>
                        <version>1</version>
                        <exclusions>
                          <exclusion><groupId>%2$s</groupId><artifactId>%3$s</artifactId></exclusion>
                        </exclusions>
                      </dependency>
                    </dependencies>
                    """.formatted(G, groupId, artifactId));

            List<ResolvedDependency> compile = map(server, tmp, ctx(), rootXml).get(Scope.Compile);

            assertThat(coordinates(compile)).containsExactly("direct", "nested");
            assertThat(byArtifact(compile, "direct").findDependency(G, "nested")).isNotNull();
            assertThat(byArtifact(compile, "direct").findDependencies(G, "nested")).hasSize(1);
        }
    }

    // ---- harness ----

    private Map<Scope, List<ResolvedDependency>> map(MockMavenServer server, Path tmp, ExecutionContext ctx,
                                                     String rootXml) throws Exception {
        Pom requested = parse(rootXml);
        List<MavenRepository> repositories = singletonList(
                new MavenRepository("mock", server.baseUrl(), "true", "true", false, null, null, null, null));
        EffectiveSettings settings = new EffectiveSettings(emptyList(), emptyList(), emptyMap(), null);
        ReactorWorkspace reactor = new ReactorWorkspace(emptyMap(), (Function<Pom, byte[]>) p -> null);

        try (RepositorySystemSessionFactory factory = new RepositorySystemSessionFactory();
             CloseableSession session = factory.newSession(tmp.resolve("lrm"), TestResolverSettings.of(sender()))) {
            EffectiveModelBuilder effectivePom = new EffectiveModelBuilder(
                    factory.getRepositorySystem(), session, repositories, null, true);
            ModelBuildingOutcome outcome = effectivePom.build(
                    rootXml.getBytes(StandardCharsets.UTF_8), requested, settings, reactor, ctx);
            assertTrue(outcome.isSuccess(), () -> "root model build failed: " + outcome.getFailure());
            Model effective = outcome.getResult().getEffectiveModel();
            BomGavAttributor attributor = new BomGavAttributor(effectivePom, settings, reactor, ctx,
                    MavenExecutionContextView.view(ctx).getPomCache());
            ResolvedPom pom = new EffectivePomMapper(MavenExecutionContextView.view(ctx).getPomCache(), attributor, reactor)
                    .map(outcome, requested, emptyList(), emptyMap());

            try (DependencyGraphCollector collector = new DependencyGraphCollector()) {
                CollectedGraph collectOutcome = collector.collect(
                        effective, requested, repositories, settings, TestResolverSettings.of(ctx), reactor,
                        tmp.resolve("collect"), ctx);
                return new DependencyGraphMapper(MavenExecutionContextView.view(ctx).getPomCache())
                        .map(collectOutcome, pom, requested, ctx);
            }
        }
    }

    private static ExecutionContext ctx() {
        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView.view(ctx).setPomCache(new InMemoryMavenPomCache());
        HttpSenderExecutionContextView.view(ctx).setHttpSender(sender());
        return ctx;
    }

    private static HttpUrlConnectionSender sender() {
        return new HttpUrlConnectionSender(Duration.ofSeconds(10), Duration.ofSeconds(10));
    }

    private static Pom parse(String xml) {
        return RawPom.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)), null).toPom(Paths.get("pom.xml"), null);
    }

    private static List<String> coordinates(List<ResolvedDependency> dependencies) {
        List<String> out = new ArrayList<>();
        for (ResolvedDependency d : dependencies) {
            out.add(d.getArtifactId());
        }
        Collections.sort(out);
        return out;
    }

    private static ResolvedDependency byArtifact(List<ResolvedDependency> dependencies, String artifactId) {
        return dependencies.stream().filter(d -> artifactId.equals(d.getArtifactId())).findFirst().orElseThrow(AssertionError::new);
    }

    private static String project(String artifactId, String packaging, String body) {
        return "<project xmlns='http://maven.apache.org/POM/4.0.0'>" +
                "<modelVersion>4.0.0</modelVersion>" +
                "<groupId>" + G + "</groupId>" +
                "<artifactId>" + artifactId + "</artifactId>" +
                "<version>1</version>" +
                "<packaging>" + packaging + "</packaging>" +
                body + "</project>";
    }

    private static String dep(String artifactId, String version) {
        return "<dependency><groupId>" + G + "</groupId><artifactId>" + artifactId + "</artifactId>" +
                "<version>" + version + "</version></dependency>";
    }

    private static String scoped(String artifactId, String version, String scope) {
        return "<dependency><groupId>" + G + "</groupId><artifactId>" + artifactId + "</artifactId>" +
                "<version>" + version + "</version><scope>" + scope + "</scope></dependency>";
    }
}
