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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.test.MockHttpSender;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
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

    private final List<String> requestedUrls = new ArrayList<>();

    @CsvSource({
      "latest.release,2.0.0",
      "latest.integration,2.0.0",
      "latest.milestone,2.0.0",
      "1.+,1.3.0",
      "'[1.0,2.0)',1.3.0",
      "'[1.0-rc1,2.0)',1.3.0"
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
    void repositoryWithoutTls() {
        List<ResolvedDependency> resolved = resolveDirectDependency("1.2.3", MavenRepository.builder()
          .id("internal").uri("http://repo.example.com/maven2").build());

        assertThat(resolved).singleElement()
          .satisfies(d -> assertThat(d.getGav().getVersion()).isEqualTo("1.2.3"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "[5.0.0,5.1.0)",
      "[5.0.0,5.1.0[",
      "]5.0.0,5.1.0[",
      "]5.0.0,5.0.3]",
      "[5.0.3]",
      "[5.0.0-RC1,5.1.0)"
    })
    void platformDeclaredWithVersionRangeIsResolvedBeforeAnyPomIsRequested(String range) {
        List<ResolvedDependency> resolved = resolveWithPlatform(range);

        assertThat(requestedUrls)
          .as("no URL may contain the unresolved range")
          .noneMatch(url -> url.contains("[") || url.contains(","));
        assertThat(resolved)
          .anySatisfy(d -> {
              assertThat(d.getArtifactId()).isEqualTo("jsr305");
              assertThat(d.getVersion()).isEqualTo("3.0.2");
          });
    }

    @Test
    void platformDeclaredWithConcreteVersionIsRequestedDirectly() {
        List<ResolvedDependency> resolved = resolveWithPlatform("5.0.3");

        assertThat(requestedUrls)
          .as("a concrete version needs no metadata lookup")
          .noneMatch(url -> url.endsWith("maven-metadata.xml"))
          .anyMatch(url -> url.endsWith("example-bom-5.0.3.pom"));
        assertThat(resolved)
          .anySatisfy(d -> {
              assertThat(d.getArtifactId()).isEqualTo("jsr305");
              assertThat(d.getVersion()).isEqualTo("3.0.2");
          });
    }

    @CsvSource({
      "example-bom,'[6.0.0,7.0.0)'",
      "unversioned-bom,'[5.0.0,5.1.0)'"
    })
    @ParameterizedTest
    void unresolvablePlatformRangeKeepsPreviouslyResolvedDependency(String bomArtifactId, String range) {
        Dependency requested = Dependency.builder()
          .gav(new GroupArtifactVersion("com.google.code.findbugs", "jsr305", null))
          .scope("implementation")
          .build();
        ResolvedDependency previouslyResolved = ResolvedDependency.builder()
          .gav(requested.getGav().withVersion("3.0.2").asResolved())
          .requested(requested)
          .build();

        List<ResolvedDependency> resolved = resolveWithPlatform(bomArtifactId, range, requested, singletonList(previouslyResolved));

        assertThat(resolved).singleElement().isSameAs(previouslyResolved);
    }

    private List<ResolvedDependency> resolveWithPlatform(String bomVersion) {
        Dependency managed = Dependency.builder()
          .gav(new GroupArtifactVersion("com.google.code.findbugs", "jsr305", null))
          .scope("implementation")
          .build();
        return resolveWithPlatform("example-bom", bomVersion, managed, emptyList());
    }

    private List<ResolvedDependency> resolveWithPlatform(String bomArtifactId, String bomVersion, Dependency managed,
                                                         List<ResolvedDependency> previouslyResolved) {
        Dependency bom = Dependency.builder()
          .gav(new GroupArtifactVersion("com.example.platform", bomArtifactId, bomVersion))
          .scope("implementation")
          .type("pom")
          .attributes(Map.of(Category.key(), "platform"))
          .build();
        GradleDependencyConfiguration configuration = GradleDependencyConfiguration.builder()
          .name("implementation")
          .isTransitive(true)
          .isCanBeResolved(true)
          .extendsFrom(emptyList())
          .requested(asList(bom, managed))
          .directResolved(previouslyResolved)
          .build();

        ExecutionContext ctx = new InMemoryExecutionContext();
        HttpSenderExecutionContextView.view(ctx).setHttpSender(this::respondWithBom);
        configuration.markForReResolution(singletonList(MavenRepository.MAVEN_CENTRAL), ctx);

        return configuration.getDirectResolved();
    }

    private HttpSender.Response respondWithBom(HttpSender.Request request) {
        String url = request.getUrl().toString();
        requestedUrls.add(url);
        if (url.endsWith("example-bom/maven-metadata.xml")) {
            return body(request, """
              <metadata>
                  <groupId>com.example.platform</groupId>
                  <artifactId>example-bom</artifactId>
                  <versioning>
                      <latest>5.1.0</latest>
                      <release>5.1.0</release>
                      <versions>
                          <version>5.0.0</version>
                          <version>5.0.3</version>
                          <version>5.1.0-RC1</version>
                          <version>5.1.0</version>
                      </versions>
                      <lastUpdated>20240101000000</lastUpdated>
                  </versioning>
              </metadata>
              """);
        }
        if (url.endsWith("unversioned-bom/maven-metadata.xml")) {
            return body(request, """
              <metadata>
                  <groupId>com.example.platform</groupId>
                  <artifactId>unversioned-bom</artifactId>
              </metadata>
              """);
        }
        if (url.endsWith("example-bom-5.0.3.pom")) {
            return body(request, """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example.platform</groupId>
                  <artifactId>example-bom</artifactId>
                  <version>5.0.3</version>
                  <packaging>pom</packaging>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.google.code.findbugs</groupId>
                              <artifactId>jsr305</artifactId>
                              <version>3.0.2</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """);
        }
        if (url.endsWith("jsr305-3.0.2.pom")) {
            return body(request, """
              <project>
                  <groupId>com.google.code.findbugs</groupId>
                  <artifactId>jsr305</artifactId>
                  <version>3.0.2</version>
              </project>
              """);
        }
        return new MockHttpSender(404).send(request);
    }

    private List<ResolvedDependency> resolveDirectDependency(String declaredVersion) {
        return resolveDirectDependency(declaredVersion, MavenRepository.MAVEN_CENTRAL);
    }

    private List<ResolvedDependency> resolveDirectDependency(String declaredVersion, MavenRepository repository) {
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
          .build();

        ExecutionContext ctx = new InMemoryExecutionContext();
        HttpSenderExecutionContextView.view(ctx).setHttpSender(this::respond);
        configuration.markForReResolution(singletonList(repository), ctx);

        return configuration.getDirectResolved();
    }

    private HttpSender.Response respond(HttpSender.Request request) {
        String url = request.getUrl().toString();
        requestedUrls.add(url);
        if (url.endsWith("maven-metadata.xml")) {
            return body(request, METADATA);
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
