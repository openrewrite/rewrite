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
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Scope;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

/**
 * {@code file://} repository semantics beyond the fixture tests: {@code maven-metadata.xml}
 * is the metadata source, a jar-packaging pom without a (non-empty) sibling jar is unusable, and
 * a pom-less jar stays in the graph.
 */
class FileRepoTest {
    private static final String G = "org.example";

    @TempDir
    Path tmp;

    private Path artifact(String repo, String artifactId, String version, @Nullable String pomBody, byte @Nullable [] jar) throws IOException {
        Path dir = Files.createDirectories(tmp.resolve(repo).resolve("org/example").resolve(artifactId).resolve(version));
        if (pomBody != null) {
            Files.writeString(dir.resolve(artifactId + "-" + version + ".pom"), pomBody);
        }
        if (jar != null) {
            Files.write(dir.resolve(artifactId + "-" + version + ".jar"), jar);
        }
        return dir;
    }

    private MavenRepository fileRepo(String name) {
        return MavenRepository.builder().id(name).uri(tmp.resolve(name).toUri().toString()).knownToExist(true).build();
    }

    @Test
    void mavenMetadataIsTheMetadataSource() throws IOException {
        artifact("repo", "rel", "2.0", pomXml(G, "rel", "2.0"), new byte[]{1});
        Path artifactRoot = tmp.resolve("repo/org/example/rel");
        //language=xml
        Files.writeString(artifactRoot.resolve("maven-metadata.xml"), """
          <metadata>
              <groupId>org.example</groupId>
              <artifactId>rel</artifactId>
              <versioning>
                  <latest>2.0</latest>
                  <release>2.0</release>
                  <versions>
                      <version>1.0</version>
                      <version>2.0</version>
                  </versions>
              </versioning>
          </metadata>
          """);
        // Decoy in the local name: reading it would resolve LATEST to a version that is not there
        //language=xml
        Files.writeString(artifactRoot.resolve("maven-metadata-local.xml"), """
          <metadata>
              <groupId>org.example</groupId>
              <artifactId>rel</artifactId>
              <versioning>
                  <latest>9.9</latest>
                  <versions>
                      <version>9.9</version>
                  </versions>
              </versioning>
          </metadata>
          """);

        // Like real Maven, a file:// remote repository is read under the remote maven-metadata.xml name
        SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
          rootPom(dependencies(G + ":rel:LATEST")),
          ctx -> ctx.setRepositories(List.of(fileRepo("repo"))), tmp);

        assertThat(resolution.failed()).isFalse();
        assertThat(resolution.marker().getDependencies().get(Scope.Compile).get(0).getGav().getVersion())
          .isEqualTo("2.0");
    }

    /** Easy to trip over while building fixtures, so pinned explicitly here. */
    @Test
    void jarPackagingPomWithoutSiblingJarIsUnusable() throws IOException {
        artifact("repo1", "x", "1.0", pomXml(G, "x", "1.0"), null);
        artifact("repo2", "x", "1.0", pomXml(G, "x", "1.0"), new byte[]{1});

        SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
          rootPom(dependencies(G + ":x:1.0")),
          ctx -> ctx.setRepositories(List.of(fileRepo("repo1"), fileRepo("repo2"))), tmp);

        assertThat(resolution.failed()).isFalse();
        assertThat(resolution.canonical().getJson().at("/scopes/Compile/0/repo").asText())
          .isEqualTo("<path>/repo2/");
    }

    @Test
    void emptyJarMeansUnusable() throws IOException {
        artifact("repo1", "x", "1.0", pomXml(G, "x", "1.0"), new byte[0]);
        artifact("repo2", "x", "1.0", pomXml(G, "x", "1.0"), new byte[]{1});

        SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
          rootPom(dependencies(G + ":x:1.0")),
          ctx -> ctx.setRepositories(List.of(fileRepo("repo1"), fileRepo("repo2"))), tmp);

        assertThat(resolution.failed()).isFalse();
        assertThat(resolution.canonical().getJson().at("/scopes/Compile/0/repo").asText())
          .isEqualTo("<path>/repo2/");
    }

    @Test
    void pomPackagingNeedsNoJar() throws IOException {
        artifact("repo1", "parent-only", "1.0", pomXml(G, "parent-only", "1.0", "<packaging>pom</packaging>"), null);

        SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
          rootPom("""
            <dependencies>
                <dependency>
                    <groupId>org.example</groupId>
                    <artifactId>parent-only</artifactId>
                    <version>1.0</version>
                    <type>pom</type>
                </dependency>
            </dependencies>
            """),
          ctx -> ctx.setRepositories(List.of(fileRepo("repo1"))), tmp);

        assertThat(resolution.failed()).isFalse();
        assertThat(resolution.canonical().getJson().at("/scopes/Compile/0/gav").asText())
          .isEqualTo(G + ":parent-only:1.0");
    }

    // Like Maven, a dependency whose POM is missing stays in the graph without transitive dependencies
    @Test
    void jarWithoutPomStaysInTheGraph() throws IOException {
        artifact("repo1", "nopom", "1.0", null, new byte[]{1});

        SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
          rootPom(dependencies(G + ":nopom:1.0")),
          ctx -> ctx.setRepositories(List.of(fileRepo("repo1"))), tmp);

        assertThat(resolution.failed()).isFalse();
        var node = resolution.canonical().getJson().at("/scopes/Compile/0");
        assertThat(node.get("gav").asText()).isEqualTo(G + ":nopom:1.0");
        assertThat(node.get("children")).isEmpty();
    }

    // Sibling dependencies are collected in parallel, and each range below asks for lib's cached metadata separately
    @Test
    void concurrentRangesOverCachedMetadataResolve() throws IOException {
        List<String> libVersions = IntStream.range(0, 10).mapToObj(v -> "1." + v).toList();
        for (String version : libVersions) {
            artifact("repo", "lib", version, pomXml(G, "lib", version), new byte[]{1});
        }
        //language=xml
        Files.writeString(tmp.resolve("repo/org/example/lib/maven-metadata.xml"), """
          <metadata>
              <groupId>org.example</groupId>
              <artifactId>lib</artifactId>
              <versioning>
                  <versions>%s</versions>
              </versioning>
          </metadata>
          """.formatted(libVersions.stream().map(v -> "<version>" + v + "</version>").collect(joining())));
        int dependents = 40;
        String[] deps = new String[dependents];
        for (int i = 1; i <= dependents; i++) {
            artifact("repo", "dep-" + i, "1.0",
              pomXml(G, "dep-" + i, "1.0", dependencies(G + ":lib:[1.0,2." + i + ")")), new byte[]{1});
            deps[i - 1] = G + ":dep-" + i + ":1.0";
        }

        SyntheticHarness.Session session = new SyntheticHarness.Session(
          ctx -> ctx.setRepositories(List.of(fileRepo("repo"))));
        for (int run = 0; run < 20; run++) {
            // A different root each time, so Maven Resolver's per-project caches start empty and lib's metadata
            // comes from the pom cache
            SyntheticHarness.Resolution resolution = session.resolve(
              pomXml(G, "app-" + run, "1.0", dependencies(deps)), tmp);

            assertThat(resolution.errors()).isEmpty();
            assertThat(resolution.marker().getDependencies().get(Scope.Compile))
              .filteredOn(d -> "lib".equals(d.getArtifactId()))
              .singleElement()
              .extracting(ResolvedDependency::getVersion)
              .isEqualTo("1.9");
        }
    }
}
