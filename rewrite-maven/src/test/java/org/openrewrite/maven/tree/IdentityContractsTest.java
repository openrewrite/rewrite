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
package org.openrewrite.maven.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.resolution.FixtureHarness;
import org.openrewrite.maven.tree.*;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Collections.newSetFromMap;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins the {@code ==} contracts of the resolution model.
 */
class IdentityContractsTest {

    static List<String> fixtures() {
        return FixtureHarness.fixtureNames();
    }

    // A relocated declaration resolves another coordinate, pinned in relocatedCoordinateResolvesTarget, and a system
    // dependency is in no scope
    static List<String> fixturesResolvingEveryDeclaration() {
        return fixtures().stream()
          .filter(fixture -> !"relocation".equals(fixture) && !"file-activation".equals(fixture))
          .toList();
    }

    @ParameterizedTest
    @MethodSource("fixturesResolvingEveryDeclaration")
    void requestedDependencyLookupByReference(String fixture) {
        MavenResolutionResult mrr = FixtureHarness.parse(fixture).getMarker();
        List<Dependency> requested = mrr.getPom().getRequestedDependencies();
        for (Dependency dependency : requested) {
            assertThat(mrr.getResolvedDependency(dependency))
              .as("getResolvedDependency must find %s by reference equality on `requested`", dependency)
              .isNotNull();
        }
        // and the resolved node's requested field is the declaration instance, not a copy
        for (List<ResolvedDependency> scope : mrr.getDependencies().values()) {
            for (ResolvedDependency d : scope) {
                if (d.getDepth() == 0) {
                    assertThat(requested.stream().anyMatch(r -> r == d.getRequested()))
                      .as("depth-0 node %s must thread the requestedDependencies instance", d.getGav())
                      .isTrue();
                }
            }
        }
    }

    /**
     * Maven keys direct-dependency conflicts on g:a:classifier:type, so two declarations
     * differing only by classifier both resolve.
     */
    @Test
    void classifierVariantsBothResolve() {
        MavenResolutionResult mrr = FixtureHarness.parse("classifiers").getMarker();
        List<Dependency> requested = mrr.getPom().getRequestedDependencies();
        assertThat(requested).hasSize(2);

        Dependency plain = requested.stream().filter(d -> d.getClassifier() == null).findFirst().orElseThrow();
        Dependency tests = requested.stream().filter(d -> "tests".equals(d.getClassifier())).findFirst().orElseThrow();

        ResolvedDependency resolvedPlain = mrr.getResolvedDependency(plain);
        assertThat(resolvedPlain).isNotNull();
        assertThat(resolvedPlain.getClassifier()).isNull();
        assertThat(resolvedPlain.getVersion()).isEqualTo("1.0");
        ResolvedDependency resolvedTests = mrr.getResolvedDependency(tests);
        assertThat(resolvedTests).isNotNull();
        assertThat(resolvedTests.getClassifier()).isEqualTo("tests");
        assertThat(resolvedTests.getVersion()).isEqualTo("1.1");
    }

    /**
     * Maven follows {@code <distributionManagement><relocation>}, so the declaration on the
     * relocated coordinate resolves the relocation TARGET's g:a and the original declaration has
     * no resolved node by reference.
     */
    @Test
    void relocatedCoordinateResolvesTarget() {
        MavenResolutionResult mrr = FixtureHarness.parse("relocation").getMarker();
        List<Dependency> requested = mrr.getPom().getRequestedDependencies();
        assertThat(requested).hasSize(1);
        assertThat(requested.getFirst().getArtifactId()).isEqualTo("oldg");

        assertThat(mrr.findDependencies("org.example", "newg", Scope.Compile))
          .singleElement()
          .satisfies(d -> assertThat(d.getVersion()).isEqualTo("1.0"))
          .satisfies(d -> assertThat(d.getRequested()).isSameAs(requested.getFirst()));
        assertThat(mrr.getResolvedDependency(requested.getFirst()))
          .isNotNull()
          .satisfies(d -> assertThat(d.getArtifactId()).isEqualTo("newg"));
    }

    @Test
    void managedDependencyLookupByReferenceForDefinedAndImported() {
        MavenResolutionResult mrr = FixtureHarness.parse("bom-import-single").getMarker();
        List<ManagedDependency> declarations = mrr.getPom().getRequested().getDependencyManagement();
        assertThat(declarations).hasSize(2);

        ManagedDependency imported = declarations.stream().filter(d -> d instanceof ManagedDependency.Imported).findFirst().orElseThrow();
        ManagedDependency defined = declarations.stream().filter(d -> d instanceof ManagedDependency.Defined).findFirst().orElseThrow();

        assertThat(mrr.getResolvedManagedDependency(defined)).isNotNull();
        ResolvedManagedDependency viaBom = mrr.getResolvedManagedDependency(imported);
        assertThat(viaBom).isNotNull();
        assertThat(viaBom.getRequestedBom()).isSameAs(imported);
        assertThat(viaBom.getBomGav()).isNotNull();
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void managedDependencyThreading(String fixture) {
        MavenResolutionResult mrr = FixtureHarness.parse(fixture).getMarker();
        for (ResolvedManagedDependency dm : mrr.getPom().getDependencyManagement()) {
            assertThat(mrr.getResolvedManagedDependency(dm.getRequested())).isNotNull();
            if (dm.getRequestedBom() != null) {
                assertThat(mrr.getResolvedManagedDependency(dm.getRequestedBom())).isNotNull();
            }
        }
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void resolveWithoutChangeReturnsSameInstance(String fixture) throws MavenDownloadingException {
        FixtureHarness.Parsed resolution = FixtureHarness.parse(fixture);
        MavenResolutionResult mrr = resolution.getMarker();
        MavenPomDownloader downloader = new MavenPomDownloader(mrr.getProjectPoms(), resolution.getCtx());
        assertThat(mrr.getPom().resolve(resolution.getCtx(), downloader))
          .as("resolve() with no effective change must return the same instance")
          .isSameAs(mrr.getPom());
    }

    @ParameterizedTest
    @MethodSource("fixtures")
    void flatScopeListsAndNestedGraphShareInstances(String fixture) {
        MavenResolutionResult mrr = FixtureHarness.parse(fixture).getMarker();
        for (Map.Entry<Scope, List<ResolvedDependency>> scope : mrr.getDependencies().entrySet()) {
            Set<ResolvedDependency> flat = newSetFromMap(new IdentityHashMap<>());
            flat.addAll(scope.getValue());
            for (ResolvedDependency d : scope.getValue()) {
                for (ResolvedDependency child : d.getDependencies()) {
                    assertThat(flat.contains(child))
                      .as("child %s of %s in scope %s must be the same instance as a flat list entry",
                        child.getGav(), d.getGav(), scope.getKey())
                      .isTrue();
                }
            }
        }
    }
}
