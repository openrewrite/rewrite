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
package org.openrewrite.gradle.marker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.test.MockHttpSender;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * A dynamic version names a set of candidate versions, so Gradle resolves it against the module's
 * {@code maven-metadata.xml} and asks only for the POM of the version it picks. Selectors that are dynamic to Maven but
 * not to Gradle, such as {@code LATEST}, are plain versions to Gradle.
 */
class GradleDependencyConfigurationResolutionTest {

    private static final String GROUP_ID = "com.example.dynamic";
    private static final String ARTIFACT_ID = "example-lib";
    private static final String MODULE_URI = MavenRepository.MAVEN_CENTRAL.getUri() + '/' + GROUP_ID.replace('.', '/') + '/' + ARTIFACT_ID;
    private static final List<String> VERSIONS = List.of("1.2.3", "1.3.0", "2.0.0");
    private static final String WITH_GRADLE_MODULE = "3.0.0";

    private static final String METADATA = """
      <metadata>
          <groupId>com.example.dynamic</groupId>
          <artifactId>example-lib</artifactId>
          <versioning>
              <latest>2.0.0</latest>
              <release>2.0.0</release>
              <versions>
                  <version>1.2.3</version>
                  <version>1.3.0</version>
                  <version>2.0.0</version>
              </versions>
              <lastUpdated>20240101000000</lastUpdated>
          </versioning>
      </metadata>
      """;

    private final List<String> requestedUrls = new CopyOnWriteArrayList<>();

    @CsvSource({
      "latest.release,2.0.0",
      "latest.integration,2.0.0",
      "latest.milestone,2.0.0",
      "1.+,1.3.0",
      "'[1.0,2.0)',1.3.0"
    })
    @ParameterizedTest
    void dynamicVersionIsResolvedAgainstMetadata(String declaredVersion, String expectedVersion) {
        List<ResolvedDependency> resolved = resolveDirectDependency(declaredVersion);

        assertThat(requestedUrls).containsExactly(
          MODULE_URI + "/maven-metadata.xml",
          MODULE_URI + "/" + expectedVersion + "/example-lib-" + expectedVersion + ".pom");
        assertThat(resolved).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo(expectedVersion));
    }

    @CsvSource({"LATEST", "RELEASE", "1.x"})
    @ParameterizedTest
    void mavenSelectorIsAVersionToGradle(String declaredVersion) {
        List<ResolvedDependency> resolved = resolveDirectDependency(declaredVersion);

        assertThat(requestedUrls).containsExactly(MODULE_URI + "/" + declaredVersion + "/example-lib-" + declaredVersion + ".pom");
        assertThat(resolved).isEmpty();
    }

    @Test
    void concreteVersionIsRequestedDirectly() {
        List<ResolvedDependency> resolved = resolveDirectDependency("1.2.3");

        assertThat(requestedUrls)
          .as("a concrete version needs no metadata lookup")
          .containsExactly(MODULE_URI + "/1.2.3/example-lib-1.2.3.pom");
        assertThat(resolved).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo("1.2.3"));
    }

    @Test
    void pomComesFromThePomCache() throws Exception {
        MavenPomCache cache = new InMemoryMavenPomCache();
        resolveDirectDependency("1.2.3", cache);
        assertThat(requestedUrls).hasSize(1);

        // Stands in for a later process, where only what the POM cache kept is left
        MavenPomCache later = new InMemoryMavenPomCache();
        ResolvedGroupArtifactVersion gav = new ResolvedGroupArtifactVersion(MavenRepository.MAVEN_CENTRAL.getUri(), GROUP_ID, ARTIFACT_ID, "1.2.3", null);
        later.putPomBytes(gav, cache.getPomBytes(gav).orElseThrow());
        List<ResolvedDependency> resolved = resolveDirectDependency("1.2.3", later);

        assertThat(requestedUrls).as("no second request").hasSize(1);
        assertThat(resolved).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo("1.2.3"));
    }

    @Test
    void gradleModuleComesFromThePomCache() throws Exception {
        MavenPomCache cache = new InMemoryMavenPomCache();
        resolveDirectDependency(WITH_GRADLE_MODULE, cache);
        assertThat(requestedUrls).containsExactly(
          MODULE_URI + "/3.0.0/example-lib-3.0.0.pom",
          MODULE_URI + "/3.0.0/example-lib-3.0.0.module");

        // Stands in for a later process, where only what the POM cache kept is left
        MavenPomCache later = new InMemoryMavenPomCache();
        ResolvedGroupArtifactVersion gav = new ResolvedGroupArtifactVersion(MavenRepository.MAVEN_CENTRAL.getUri(), GROUP_ID, ARTIFACT_ID, WITH_GRADLE_MODULE, null);
        later.putPomBytes(gav, cache.getPomBytes(gav).orElseThrow());
        later.putGradleModuleBytes(gav, cache.getGradleModuleBytes(gav).orElseThrow());
        List<ResolvedDependency> resolved = resolveDirectDependency(WITH_GRADLE_MODULE, later);

        assertThat(requestedUrls).as("no more requests").hasSize(2);
        assertThat(resolved).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo(WITH_GRADLE_MODULE));
    }

    @Test
    void fileKnownFromAnotherRepositoryIsRequestedOnce() throws Exception {
        MavenPomCache cache = new InMemoryMavenPomCache();
        resolveDirectDependency("1.2.3", cache);
        requestedUrls.clear();

        // Gradle would compare checksums with the first repository's copy, which takes two requests
        MavenRepository other = MavenRepository.builder().id("other").uri("https://other.example.com/maven").knownToExist(true).build();
        List<ResolvedDependency> resolved = resolveDirectDependency("1.2.3", cache, other);

        String path = "/" + GROUP_ID.replace('.', '/') + "/example-lib/1.2.3/example-lib-1.2.3.pom";
        assertThat(requestedUrls).containsExactly(other.getUri() + path);
        assertThat(resolved).hasSize(1);
        assertThat(cache.getPomBytes(new ResolvedGroupArtifactVersion(other.getUri(), GROUP_ID, ARTIFACT_ID, "1.2.3", null))).isPresent();
    }

    @Test
    void copyOfAnEditedConfigurationResolvesWhenRead() {
        GradleDependencyConfiguration copy = editedConfiguration("1.2.3", new InMemoryMavenPomCache(), MavenRepository.MAVEN_CENTRAL).clone();
        assertThat(requestedUrls).as("copying doesn't resolve").isEmpty();

        assertThat(copy.getDirectResolved()).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo("1.2.3"));
    }

    @Test
    void changedConfigurationResolvesAgain() {
        GradleDependencyConfiguration implementation = editedConfiguration("1.2.3", new InMemoryMavenPomCache(), MavenRepository.MAVEN_CENTRAL);
        GradleProject project = GradleProject.builder()
          .mavenRepositories(singletonList(MavenRepository.MAVEN_CENTRAL))
          .nameToConfiguration(Map.of("implementation", implementation))
          .build();
        ExecutionContext ctx = new InMemoryExecutionContext();
        HttpSenderExecutionContextView.view(ctx).setHttpSender(this::respond);

        GradleProject changed = project.mapConfigurations(c -> c.withRequested(singletonList(
          c.getRequested().get(0).withGav(new GroupArtifactVersion(GROUP_ID, ARTIFACT_ID, "1.3.0")))), ctx);

        assertThat(changed.getConfiguration("implementation").getDirectResolved()).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo("1.3.0"));
    }

    @Test
    void unsatisfiableDynamicVersionRequestsNoPom() {
        List<ResolvedDependency> resolved = resolveDirectDependency("9.+");

        assertThat(requestedUrls).containsExactly(MODULE_URI + "/maven-metadata.xml");
        assertThat(resolved).isEmpty();
    }

    @Test
    void unknownStatusResolvesNothing() {
        List<ResolvedDependency> resolved = resolveDirectDependency("latest.snapshot");

        // Gradle reads each candidate's POM for its status, newest first, and none has this one
        assertThat(requestedUrls).containsExactly(
          MODULE_URI + "/maven-metadata.xml",
          MODULE_URI + "/2.0.0/example-lib-2.0.0.pom",
          MODULE_URI + "/1.3.0/example-lib-1.3.0.pom",
          MODULE_URI + "/1.2.3/example-lib-1.2.3.pom");
        assertThat(resolved).isEmpty();
    }

    @Test
    void conflictingConstraintsAreRecordedAsAFailure() {
        GradleDependencyConfiguration configuration = editedConfiguration("1.3.0", new InMemoryMavenPomCache(), MavenRepository.MAVEN_CENTRAL,
          GradleDependencyConstraint.builder().groupId(GROUP_ID).artifactId(ARTIFACT_ID).strictVersion("1.2.3").build(),
          GradleDependencyConstraint.builder().groupId(GROUP_ID).artifactId(ARTIFACT_ID).strictVersion("2.0.0").build());

        assertThat(configuration.getDirectResolved()).isEmpty();
        assertThat(configuration.getExceptionMessage()).contains("Could not resolve");
    }

    @Test
    void repositoryWithoutTls() {
        List<ResolvedDependency> resolved = resolveDirectDependency("1.2.3", MavenRepository.builder()
          .id("internal").uri("http://repo.example.com/maven2").build());

        assertThat(resolved).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo("1.2.3"));
    }

    private List<ResolvedDependency> resolveDirectDependency(String declaredVersion) {
        return resolveDirectDependency(declaredVersion, MavenRepository.MAVEN_CENTRAL);
    }

    private List<ResolvedDependency> resolveDirectDependency(String declaredVersion, MavenRepository repository) {
        return resolveDirectDependency(declaredVersion, new InMemoryMavenPomCache(), repository);
    }

    private List<ResolvedDependency> resolveDirectDependency(String declaredVersion, MavenPomCache pomCache) {
        return resolveDirectDependency(declaredVersion, pomCache, MavenRepository.MAVEN_CENTRAL);
    }

    private List<ResolvedDependency> resolveDirectDependency(String declaredVersion, MavenPomCache pomCache, MavenRepository repository) {
        return editedConfiguration(declaredVersion, pomCache, repository).getDirectResolved();
    }

    private GradleDependencyConfiguration editedConfiguration(String declaredVersion, MavenPomCache pomCache, MavenRepository repository,
                                                              GradleDependencyConstraint... constraints) {
        Dependency requested = Dependency.builder()
          .gav(new GroupArtifactVersion(GROUP_ID, ARTIFACT_ID, declaredVersion))
          .scope("implementation")
          .build();
        GradleDependencyConfiguration configuration = GradleDependencyConfiguration.builder()
          .name("implementation")
          .isTransitive(true)
          .isCanBeResolved(true)
          .extendsFrom(emptyList())
          .requested(singletonList(requested))
          .directResolved(emptyList())
          .constraints(List.of(constraints))
          .build();

        ExecutionContext ctx = new InMemoryExecutionContext();
        MavenExecutionContextView.view(ctx).setPomCache(pomCache);
        HttpSenderExecutionContextView.view(ctx).setHttpSender(this::respond);
        return configuration.markForReResolution(singletonList(repository), ctx);
    }

    private HttpSender.Response respond(HttpSender.Request request) {
        String url = request.getUrl().toString();
        requestedUrls.add(url);
        if (url.endsWith("maven-metadata.xml")) {
            return body(request, METADATA);
        }
        if (url.endsWith(WITH_GRADLE_MODULE + ".pom")) {
            return body(request, """
              <project>
                  <!-- do_not_remove: published-with-gradle-metadata -->
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
              </project>
              """.formatted(GROUP_ID, ARTIFACT_ID, WITH_GRADLE_MODULE));
        }
        if (url.endsWith(WITH_GRADLE_MODULE + ".module")) {
            return body(request, """
              {
                "formatVersion": "1.1",
                "component": {"group": "%s", "module": "%s", "version": "%s", "attributes": {"org.gradle.status": "release"}},
                "variants": [
                  {"name": "runtimeElements", "attributes": {"org.gradle.category": "library", "org.gradle.usage": "java-runtime"}}
                ]
              }
              """.formatted(GROUP_ID, ARTIFACT_ID, WITH_GRADLE_MODULE));
        }
        String pomName = url.substring(url.lastIndexOf('/') + 1);
        String version = pomName.startsWith(ARTIFACT_ID + '-') && pomName.endsWith(".pom") ?
          pomName.substring(ARTIFACT_ID.length() + 1, pomName.length() - ".pom".length()) : null;
        if (VERSIONS.contains(version)) {
            return body(request, """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>%s</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
              </project>
              """.formatted(GROUP_ID, ARTIFACT_ID, version));
        }
        return new MockHttpSender(404).send(request);
    }

    private static HttpSender.Response body(HttpSender.Request request, String body) {
        return new MockHttpSender(() -> new ByteArrayInputStream(body.getBytes(UTF_8))).send(request);
    }
}
