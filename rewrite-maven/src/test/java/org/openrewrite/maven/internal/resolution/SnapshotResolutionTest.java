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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.maven.cache.CompositeMavenPomCache;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenMetadata;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.maven.tree.Scope;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomPath;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

/**
 * Dated-snapshot resolution from {@code maven-metadata.xml}: classifier-aware
 * {@code <snapshotVersions>} selection, the {@code <snapshot>} timestamp/buildNumber fallback,
 * context-pinned snapshot versions, and per-repository snapshot policy. The
 * timestamped form is threaded as {@code datedSnapshotVersion}; the pinned-snapshot
 * short-circuit is additionally pinned by {@code DependencyGraphCollectorTest}.
 */
class SnapshotResolutionTest {
    private static final String G = "org.example";
    private static final String METADATA_PATH = "/org/example/snap/1.0-SNAPSHOT/maven-metadata.xml";

    //language=xml
    private static final String METADATA_WITH_SNAPSHOT_VERSIONS = """
      <metadata modelVersion="1.1.0">
          <groupId>org.example</groupId>
          <artifactId>snap</artifactId>
          <version>1.0-SNAPSHOT</version>
          <versioning>
              <snapshot>
                  <timestamp>20260101.010101</timestamp>
                  <buildNumber>3</buildNumber>
              </snapshot>
              <lastUpdated>20260101010101</lastUpdated>
              <snapshotVersions>
                  <snapshotVersion>
                      <extension>pom</extension>
                      <value>1.0-20260101.010101-3</value>
                      <updated>20260101010101</updated>
                  </snapshotVersion>
                  <snapshotVersion>
                      <classifier>tests</classifier>
                      <extension>jar</extension>
                      <value>1.0-20251231.235959-2</value>
                      <updated>20251231235959</updated>
                  </snapshotVersion>
              </snapshotVersions>
          </versioning>
      </metadata>
      """;

    private static ResolvedDependency single(SyntheticHarness.Resolution resolution) {
        List<ResolvedDependency> compile = resolution.marker().getDependencies().get(Scope.Compile);
        assertThat(compile).hasSize(1);
        return compile.get(0);
    }

    @Test
    void versionStaysBaseWhileDatedSnapshotVersionCarriesTimestamp() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(METADATA_PATH, METADATA_WITH_SNAPSHOT_VERSIONS);
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:1.0-SNAPSHOT")),
              ctx -> ctx.setRepositories(List.of(repo.repo("snapshots"))));

            ResolvedGroupArtifactVersion gav = single(resolution).getGav();
            assertThat(gav.getVersion()).isEqualTo("1.0-SNAPSHOT");
            assertThat(gav.getDatedSnapshotVersion()).isEqualTo("1.0-20260101.010101-3");
            // Metadata and pom fetched once; later scopes hit the cache
            assertThat(repo.requests()).containsExactly(
              "GET " + METADATA_PATH,
              "GET " + pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"));
            assertThat(resolution.canonical().getJson().at("/scopes/Compile/0/dated").asText())
              .isEqualTo("1.0-<ts>");
        }
    }

    @Test
    void snapshotVersionSelectedByClassifier() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(METADATA_PATH, METADATA_WITH_SNAPSHOT_VERSIONS);
            // Like Maven, the pom is fetched at the pom's own <snapshotVersion>, not the classifier's
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:1.0-SNAPSHOT:tests")),
              ctx -> ctx.setRepositories(List.of(repo.repo("snapshots"))));

            ResolvedDependency dependency = single(resolution);
            assertThat(dependency.getClassifier()).isEqualTo("tests");
            // The classifier's own (older) snapshotVersion wins over the newest unclassified one
            assertThat(dependency.getGav().getDatedSnapshotVersion()).isEqualTo("1.0-20251231.235959-2");
        }
    }

    @Test
    void snapshotElementFallbackWhenNoMatchingSnapshotVersion() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            //language=xml
            repo.serve(METADATA_PATH, """
              <metadata modelVersion="1.1.0">
                  <groupId>org.example</groupId>
                  <artifactId>snap</artifactId>
                  <version>1.0-SNAPSHOT</version>
                  <versioning>
                      <snapshot>
                          <timestamp>20260101.010101</timestamp>
                          <buildNumber>3</buildNumber>
                      </snapshot>
                      <lastUpdated>20260101010101</lastUpdated>
                  </versioning>
              </metadata>
              """);
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:1.0-SNAPSHOT")),
              ctx -> ctx.setRepositories(List.of(repo.repo("snapshots"))));

            assertThat(single(resolution).getGav().getDatedSnapshotVersion()).isEqualTo("1.0-20260101.010101-3");
        }
    }

    @Test
    void pinnedSnapshotVersionWinsWithoutMetadataRequest() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260201.000000-9"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:1.0-SNAPSHOT")),
              ctx -> {
                  ctx.setRepositories(List.of(repo.repo("snapshots")));
                  ctx.setPinnedSnapshotVersions(List.of(new ResolvedGroupArtifactVersion(
                    null, G, "snap", "1.0-SNAPSHOT", "1.0-20260201.000000-9")));
              });

            assertThat(single(resolution).getGav().getDatedSnapshotVersion()).isEqualTo("1.0-20260201.000000-9");
            // The metadata is never requested (pinned)
            assertThat(repo.requests()).noneMatch(r -> r.contains("maven-metadata"));
            assertThat(repo.requests())
              .containsExactly("GET " + pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260201.000000-9"));
        }
    }

    @Test
    void snapshotsDisabledRepositoryIsSkippedWithoutRequests() {
        try (MockMavenRepo disabled = new MockMavenRepo(); MockMavenRepo enabled = new MockMavenRepo()) {
            enabled.serve(METADATA_PATH, METADATA_WITH_SNAPSHOT_VERSIONS);
            enabled.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:1.0-SNAPSHOT")),
              ctx -> ctx.setRepositories(List.of(
                MavenRepository.builder().id("releases-only").uri(disabled.url()).snapshots(false).knownToExist(true).build(),
                enabled.repo("snapshots"))));

            assertThat(resolution.failed()).isFalse();
            assertThat(disabled.requests()).isEmpty();
            // The enabled repository resolved the snapshot
            assertThat(enabled.requests()).contains("GET " + METADATA_PATH);
            assertThat(single(resolution).getGav().getVersion()).isEqualTo("1.0-SNAPSHOT");
        }
    }

    @Test
    void latestThatIsASnapshotKeepsItsRepositoryAndTimestamp() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve("/org/example/snap/maven-metadata.xml", """
              <metadata>
                  <groupId>org.example</groupId>
                  <artifactId>snap</artifactId>
                  <versioning>
                      <latest>1.0-SNAPSHOT</latest>
                      <release>0.9</release>
                      <versions>
                          <version>0.9</version>
                          <version>1.0-SNAPSHOT</version>
                      </versions>
                      <lastUpdated>20260101010101</lastUpdated>
                  </versioning>
              </metadata>
              """);
            repo.serve(METADATA_PATH, METADATA_WITH_SNAPSHOT_VERSIONS);
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            assertServedBy(repo, single(SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:LATEST")),
              ctx -> ctx.setRepositories(List.of(repo.repo("snapshots"))))));
        }
    }

    @Test
    void timestampedVersionKeepsItsRepository() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            assertServedBy(repo, single(SyntheticHarness.resolve(
              rootPom(dependencies(G + ":snap:1.0-20260101.010101-3")),
              ctx -> ctx.setRepositories(List.of(repo.repo("snapshots"))))));
        }
    }

    @Test
    void snapshotKeepsItsTimestampWhenOnlyItsPomIsCached() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(METADATA_PATH, METADATA_WITH_SNAPSHOT_VERSIONS);
            repo.serve(pomPath(G, "snap", "1.0-SNAPSHOT", "1.0-20260101.010101-3"), pomXml(G, "snap", "1.0-SNAPSHOT"));

            // Like a cache on disk, which outlives the process but never keeps metadata
            MavenPomCache persisted = new InMemoryMavenPomCache() {
                @Override
                public @Nullable Optional<MavenMetadata> getMavenMetadata(URI repository, GroupArtifactVersion gav) {
                    return null;
                }
            };
            for (int process = 0; process < 2; process++) {
                assertServedBy(repo, single(SyntheticHarness.resolve(
                  rootPom(dependencies(G + ":snap:1.0-SNAPSHOT")),
                  ctx -> {
                      ctx.setRepositories(List.of(repo.repo("snapshots")));
                      ctx.setPomCache(new CompositeMavenPomCache(new InMemoryMavenPomCache(), persisted));
                  })));
            }
        }
    }

    private static void assertServedBy(MockMavenRepo repo, ResolvedDependency dependency) {
        assertThat(dependency.getRepository()).isNotNull();
        assertThat(dependency.getRepository().getUri()).isEqualTo(repo.repo("snapshots").getUri());
        assertThat(dependency.getGav().getRepository()).isEqualTo(repo.repo("snapshots").getUri());
        assertThat(dependency.getGav().getVersion()).isEqualTo("1.0-SNAPSHOT");
        assertThat(dependency.getGav().getDatedSnapshotVersion()).isEqualTo("1.0-20260101.010101-3");
    }
}
