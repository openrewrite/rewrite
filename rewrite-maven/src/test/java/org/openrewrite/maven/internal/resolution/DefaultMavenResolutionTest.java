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
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.tree.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static java.util.Collections.*;
import static org.assertj.core.api.Assertions.assertThat;

class DefaultMavenResolutionTest {

    // ---- PomXmlRegistry ----

    @Test
    void registryStoresAndReadsByRequestedPom() {
        ExecutionContext ctx = new InMemoryExecutionContext();
        Path path = Paths.get("a/pom.xml");
        ResolvedGroupArtifactVersion gav = new ResolvedGroupArtifactVersion(null, "g", "a", "1", null);
        Pom source = Pom.builder().sourcePath(path).gav(gav).build();
        byte[] xml = "<project/>".getBytes(StandardCharsets.UTF_8);

        PomXmlRegistry.put(ctx, source, xml);

        // An equal (or identical) requested pom reads the stored bytes...
        assertThat(PomXmlRegistry.get(ctx, source)).isEqualTo(xml);
        assertThat(PomXmlRegistry.get(ctx, Pom.builder().sourcePath(path).gav(gav).build())).isEqualTo(xml);
        // ...but a mutated (non-equal) pom does not, so a re-resolution never reads stale bytes.
        Pom edited = source.withName("changed");
        assertThat(PomXmlRegistry.get(ctx, edited)).isNull();
        assertThat(PomXmlRegistry.get(ctx, Pom.builder().sourcePath(Paths.get("other/pom.xml")).gav(gav).build())).isNull();

        // Recording a run edit serves the new bytes for the edited pom and swaps it in current(),
        // while leaving parse-time bytes intact for the original pom.
        byte[] editedXml = "<project><name>changed</name></project>".getBytes(StandardCharsets.UTF_8);
        PomXmlRegistry.replace(ctx, source, edited, editedXml);
        assertThat(PomXmlRegistry.get(ctx, edited)).isEqualTo(editedXml);
        assertThat(PomXmlRegistry.get(ctx, source)).isEqualTo(xml);
        assertThat(PomXmlRegistry.current(ctx, singletonMap(path, source))).containsEntry(path, edited);
    }

    @Test
    void registryEpochIsMonotonicAndInjectedPropertiesRoundTrip() {
        ExecutionContext ctx = new InMemoryExecutionContext();
        assertThat(PomXmlRegistry.epoch(ctx)).isZero();
        assertThat(PomXmlRegistry.bumpEpoch(ctx)).isEqualTo(1);
        assertThat(PomXmlRegistry.bumpEpoch(ctx)).isEqualTo(2);
        assertThat(PomXmlRegistry.epoch(ctx)).isEqualTo(2);

        assertThat(PomXmlRegistry.injectedProperties(ctx)).isEmpty();
        PomXmlRegistry.setInjectedProperties(ctx, singletonMap("k", "v"));
        assertThat(PomXmlRegistry.injectedProperties(ctx)).containsEntry("k", "v");
    }

    @Test
    void inheritedPluginsComeFirst() {
        ResolvedPom pom = FixtureHarness.parse("plugins-executions").getMarker().getPom();
        assertThat(pluginGas(pom)).containsExactly("org.apache.maven.plugins:maven-enforcer-plugin", "org.example.plugins:own-plugin");
    }

    // Each scope lists direct dependencies in declaration order, then their transitive dependencies
    @Test
    void dependencyGraphPopulatesEveryScope() {
        Map<Scope, List<String>> scopes = scopeGavs(FixtureHarness.parse("scope-matrix").getMarker());
        assertThat(scopes.get(Scope.Compile)).containsExactly(
                "org.example:c-dep:1.0", "org.example:p-dep:1.0", "org.example:o-dep:1.0", "org.example:c-trans:1.0");
        assertThat(scopes.get(Scope.Runtime)).containsExactly(
                "org.example:c-dep:1.0", "org.example:r-dep:1.0", "org.example:o-dep:1.0", "org.example:c-trans:1.0",
                "org.example:r-trans:1.0");
        assertThat(scopes.get(Scope.Test)).containsExactly(
                "org.example:c-dep:1.0", "org.example:r-dep:1.0", "org.example:t-dep:1.0", "org.example:p-dep:1.0",
                "org.example:o-dep:1.0", "org.example:c-trans:1.0", "org.example:r-trans:1.0");
        assertThat(scopes.get(Scope.Provided)).containsExactly("org.example:p-dep:1.0");
    }

    // <file> activation reads the file system, as Maven does, and the profile it activates adds its system dependency
    @Test
    void fileActivatedProfileAddsItsSystemDependency() {
        MavenResolutionResult mrr = FixtureHarness.parse("file-activation").getMarker();
        assertThat(mrr.getPom().getRequestedDependencies())
                .extracting(Dependency::getArtifactId)
                .containsExactly("present-dep");
    }

    // A recipe run may re-resolve where the file system that activated a profile at parse is not, and keeps it active
    @Test
    void reResolutionKeepsAFileActivatedProfile() throws Exception {
        FixtureHarness.Parsed parsed = FixtureHarness.parse("file-activation");
        ResolvedPom pom = parsed.getMarker().getPom();
        assertThat(pom.getActiveProfiles()).containsExactly("file-exists");

        ExecutionContext ctx = parsed.getCtx();
        PomXmlRegistry.setProjectRoot(ctx, null);
        PomXmlRegistry.bumpEpoch(ctx);
        ctx.putMessage(ExecutionContext.CURRENT_CYCLE, 1);
        ResolvedPom reResolved = pom.withRequested(pom.getRequested())
                .resolve(ctx, new MavenPomDownloader(emptyMap(), ctx));

        assertThat(reResolved.getRequestedDependencies())
                .extracting(Dependency::getArtifactId)
                .containsExactly("present-dep");
    }

    // Active-profile dependencies follow profile declaration order, not activation precedence
    @Test
    void activeProfileDependenciesFollowDeclarationOrder() {
        Map<Scope, List<String>> scopes = scopeGavs(FixtureHarness.parse("profile-activation").getMarker());
        for (Scope scope : new Scope[]{Scope.Compile, Scope.Runtime, Scope.Test}) {
            assertThat(scopes.get(scope)).as("scope %s", scope)
                    .containsExactly("org.example:jdk-dep:1.0", "org.example:explicit-dep:1.0");
        }
    }

    @Test
    void dependencyFreePomResolvesOffline() throws Exception {
        ExecutionContext ctx = new InMemoryExecutionContext();
        MavenExecutionContextView.view(ctx).setPomCache(new InMemoryMavenPomCache());
        ResolvedPom pom = new ResolvedPom(
                Pom.builder().sourcePath(Paths.get("pom.xml"))
                        .gav(new ResolvedGroupArtifactVersion(null, "com.example", "leaf", "1.0.0", null)).build(),
                emptyList());
        MavenPomDownloader downloader = new MavenPomDownloader(emptyMap(), ctx);

        assertThat(new DefaultMavenResolution().dependencyGraph(pom, emptyList(), downloader, ctx))
                .containsOnlyKeys(Scope.Compile, Scope.Runtime, Scope.Test, Scope.Provided)
                .allSatisfy((scope, dependencies) -> assertThat(dependencies).isEmpty());
    }

    // ---- repositories the caller passes ----

    // A Gradle recipe passes the repositories of the Gradle project to Pom#resolve, which no pom and no Maven settings
    // declare. They serve the parent of the pom and its transitive dependencies.
    @Test
    void parentAndTransitiveDependenciesResolveFromTheRepositoriesTheCallerPasses() throws Exception {
        String g = "org.example";
        try (MockMavenRepo projectRepo = new MockMavenRepo()) {
            projectRepo.serve(MockMavenRepo.pomPath(g, "parent", "1", "1"), MockMavenRepo.pomXml(g, "parent", "1",
                    "<packaging>pom</packaging>" + SyntheticHarness.dependencies(g + ":y:1")));
            projectRepo.serve(MockMavenRepo.pomPath(g, "x", "1", "1"), MockMavenRepo.pomXml(g, "x", "1",
                    "<parent><groupId>" + g + "</groupId><artifactId>parent</artifactId><version>1</version></parent>"));
            projectRepo.serve(MockMavenRepo.pomPath(g, "y", "1", "1"), MockMavenRepo.pomXml(g, "y", "1",
                    SyntheticHarness.dependencies(g + ":z:1")));
            projectRepo.serve(MockMavenRepo.pomPath(g, "z", "1", "1"), MockMavenRepo.pomXml(g, "z", "1"));

            SyntheticHarness.Session session = new SyntheticHarness.Session(ctx -> {
            });
            List<MavenRepository> repositories = singletonList(projectRepo.repo("project-repo"));
            MavenPomDownloader downloader = new MavenPomDownloader(session.ctx);

            ResolvedPom resolved = downloader.download(new GroupArtifactVersion(g, "x", "1"), null, null, repositories)
                    .resolve(emptyList(), downloader, repositories, session.ctx);

            assertThat(session.errors).isEmpty();
            assertThat(resolved.resolveDependencies(Scope.Runtime, downloader, session.ctx))
                    .extracting(ResolvedDependency::getArtifactId)
                    .containsExactly("y", "z");
        }
    }

    // ---- helpers ----

    private static Map<Scope, List<String>> scopeGavs(MavenResolutionResult mrr) {
        Map<Scope, List<String>> out = new java.util.LinkedHashMap<>();
        mrr.getDependencies().forEach((scope, deps) -> out.put(scope, deps.stream()
                .map(d -> d.getGroupId() + ":" + d.getArtifactId() + ":" + d.getVersion())
                .collect(java.util.stream.Collectors.toList())));
        return out;
    }

    private static List<String> pluginGas(ResolvedPom pom) {
        return pom.getPlugins().stream().map(p -> p.getGroupId() + ":" + p.getArtifactId()).collect(java.util.stream.Collectors.toList());
    }
}
