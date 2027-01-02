/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.maven;

import okhttp3.OkHttpClient;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.QueueDispatcher;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.http.OkHttpSender;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.resolution.MockMavenServer;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

class MavenDependencyFailuresTest implements RewriteTest {

    @DocumentExample
    @Test
    @Disabled("2026-05-04 temporarily disabled after Artifactory introduction")
    void unresolvableParent() { // Dad said he was heading to the corner store for cigarettes, and hasn't been resolvable for the past 20 years :'(
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeParentVersion(
              "*",
              "*",
              "latest.patch",
              null,
              null))
            .executionContext(MavenExecutionContextView.view(new InMemoryExecutionContext())
              .setRepositories(List.of(
                MavenRepository.builder().id("central").uri("https://repo1.maven.org/maven2").knownToExist(true).build(),
                MavenRepository.builder().id("jenkins").uri("https://repo.jenkins-ci.org/public").knownToExist(true).build()
              )))
            .recipeExecutionContext(new InMemoryExecutionContext()),
          pomXml(
            """
              <project>
                <parent>
                    <groupId>org.jenkins-ci.plugins</groupId>
                    <artifactId>credentials</artifactId>
                    <version>2.3.0</version>
                </parent>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
              </project>
              """,
            spec -> spec.after(xml -> assertThat(xml).contains("org.jenkins-ci.plugins:credentials failed. Unable to download metadata. Tried repositories:").actual()
          ))
        );
    }

    @Test
    @Disabled("2026-05-04 temporarily disabled after Artifactory introduction")
    void unresolvableMavenMetadata() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null, null, null))
            .executionContext(MavenExecutionContextView.view(new InMemoryExecutionContext())
              .setRepositories(List.of(MavenRepository.builder().id("jenkins").uri("https://repo.jenkins-ci.org/public").build())))
            .recipeExecutionContext(new InMemoryExecutionContext())
            .dataTable(MavenMetadataFailures.Row.class, failures ->
                assertThat(failures.stream().map(MavenMetadataFailures.Row::getMavenRepositoryUri).distinct()).containsExactlyInAnyOrder("https://repo.maven.apache.org/maven2")),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>org.jenkins-ci.plugins</groupId>
                    <artifactId>credentials</artifactId>
                    <version>2.3.0</version>
                  </dependency>
                  <dependency>
                    <groupId>org.jenkins-ci.plugins</groupId>
                    <artifactId>appio</artifactId>
                    <version>1.3</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.after(after -> {
                //There should be two errors (one for each failed metadata download)
                assertThat(after.split("Unable to download metadata")).hasSize(3);
                return after;
            })
          )
        );
    }

    @Test
    void transitiveDependencyWithoutPomStaysInTheGraph(@TempDir Path localRepository) throws Exception {
        // Like Maven, a dependency whose POM no repository has stays in the graph without transitive dependencies,
        // and the pom that brings it in still parses
        Path localPom = localRepository.resolve("com/bad/bad-artifact/1/bad-artifact-1.pom");
        assertThat(localPom.getParent().toFile().mkdirs()).isTrue();
        Files.writeString(localPom,
          //language=xml
          """
             <project>
               <groupId>com.bad</groupId>
               <artifactId>bad-artifact</artifactId>
               <version>1</version>
               <dependencies>
                 <dependency>
                   <groupId>doesnotexist</groupId>
                   <artifactId>doesnotexist</artifactId>
                   <version>1</version>
                 </dependency>
                 <dependency>
                   <groupId>doesnotexist</groupId>
                   <artifactId>another</artifactId>
                   <version>1</version>
                 </dependency>
               </dependencies>
             </project>
            """
        );
        Path localJar = localRepository.resolve("com/bad/bad-artifact/1/bad-artifact-1.jar");
        Files.writeString(localJar, "dummy");

        MavenRepository mavenLocal = MavenRepository.builder().id("local").uri(localRepository.toUri().toString())
          .snapshots(false).knownToExist(true).build();
        HeldCertificate certificate = new HeldCertificate.Builder()
          .addSubjectAlternativeName(InetAddress.getByName("localhost").getCanonicalHostName())
          .build();
        try (MockWebServer centralMirror = new MockWebServer()) {
            centralMirror.useHttps(new HandshakeCertificates.Builder().heldCertificate(certificate).build().sslSocketFactory(), false);
            QueueDispatcher notFound = new QueueDispatcher();
            notFound.setFailFast(new MockResponse().setResponseCode(404));
            centralMirror.setDispatcher(notFound);
            HandshakeCertificates trustMirror = new HandshakeCertificates.Builder()
              .addTrustedCertificate(certificate.certificate())
              .build();
            OkHttpSender httpSender = new OkHttpSender(new OkHttpClient.Builder()
              .sslSocketFactory(trustMirror.sslSocketFactory(), trustMirror.trustManager())
              .build());
            List<MavenRepositoryMirror> mirrors = List.of(new MavenRepositoryMirror(
              "central-mirror", centralMirror.url("/").toString(), "central", null, null, null));

            rewriteRun(
              spec -> spec.executionContext(MavenExecutionContextView.view(
                  new HttpSenderExecutionContextView(new InMemoryExecutionContext()).setHttpSender(httpSender))
                .setLocalRepository(mavenLocal)
                .setMirrors(mirrors)
                .setPomCache(new InMemoryMavenPomCache())),
              pomXml(
                """
                  <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                      <dependency>
                        <groupId>com.bad</groupId>
                        <artifactId>bad-artifact</artifactId>
                        <version>1</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """,
                spec -> spec.afterRecipe(doc -> {
                    assertThat(doc.getMarkers().findFirst(ParseExceptionResult.class)).isEmpty();
                    ResolvedDependency bad = doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                      .findDependencies("com.bad", "bad-artifact", Scope.Compile).getFirst();
                    assertThat(bad.getDependencies())
                      .extracting(ResolvedDependency::getArtifactId)
                      .containsExactlyInAnyOrder("doesnotexist", "another");
                    assertThat(bad.getDependencies()).allSatisfy(d -> assertThat(d.getDependencies()).isEmpty());
                })
              )
            );
        }
    }

    @Test
    void unresolvableDependency() {
        // Like Maven, a dependency whose POM no repository has stays in the graph without transitive dependencies.
        // The resolution listener hears about the missing POM.
        List<GroupArtifactVersion> downloadErrors = new ArrayList<>();
        rewriteRun(
          spec -> spec.executionContext(MavenExecutionContextView.view(new InMemoryExecutionContext())
            .setResolutionListener(new ResolutionEventListener() {
                @Override
                public void downloadError(GroupArtifactVersion gav, List<String> attemptedUris, @Nullable Pom containing) {
                    downloadErrors.add(gav);
                }
            })),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>doesnotexist</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(after -> {
                assertThat(after.getMarkers().findFirst(ParseExceptionResult.class)).isEmpty();
                assertThat(after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                  .findDependencies("com.google.guava", "guava", Scope.Compile))
                  .singleElement()
                  .satisfies(guava -> assertThat(guava.getDependencies()).isEmpty());
            })
          )
        );
        assertThat(downloadErrors).contains(new GroupArtifactVersion("com.google.guava", "guava", "doesnotexist"));
    }

    @Test
    void unresolvablePlaceholderCoordinatesRejectedAtModelBuild() {
        assertThatThrownBy(() -> rewriteRun(
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.another</groupId>
                    <artifactId>${doesnotexist}</artifactId>
                  </dependency>
                  <dependency>
                    <groupId>com.google.yetanother</groupId>
                    <artifactId>${doesnotexist}</artifactId>
                    <version>1</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        )).isInstanceOf(MavenParsingException.class)
          .hasMessageContaining("'dependencies.dependency.version' for com.google.another:${doesnotexist}:jar is missing")
          .hasMessageContaining("does not match a valid id pattern");
    }

    @Test
    void unreachableRepository() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <repositories>
                  <repository>
                    <id>unreachable</id>
                    <url>https://unreachable</url>
                  </repository>
                </repositories>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>29.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void oldPomVersionNoDependencyResolution() {
        rewriteRun(
          pomXml(
            """
              <project>
                <pomVersion>3</pomVersion>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <!-- Dependency resolution is not attempted since this pom has a "pomVersion" field -->
                  <dependency>
                    <groupId>org.whatever</groupId>
                    <artifactId>doesnotexist</artifactId>
                    <version>8.0</version>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void unresolvableTransitiveDependencyDueToInvalidPom() {
        rewriteRun(
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <!-- staxex has a pom with an obsolete format, its dependencies should NOT be resolved -->
                    <groupId>org.jvnet.staxex</groupId>
                    <artifactId>stax-ex</artifactId>
                    <version>1.0</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(pom ->
              assertThat(pom.getMarkers().findFirst(MavenResolutionResult.class))
                .isPresent()
                .get()
                .extracting(mrr -> mrr.getDependencies().get(Scope.Compile))
                .matches(deps -> deps.size() == 1)
                .extracting(List::getFirst)
                .matches(dep -> "org.jvnet.staxex".equals(dep.getGroupId()) &&
                  "stax-ex".equals(dep.getArtifactId()) &&
                  "1.0".equals(dep.getVersion()))))
        );
    }

    @Test
    void unresolvableTgzDependencyShouldNotFailBuild() {
        rewriteRun(
          spec -> spec.executionContext(new InMemoryExecutionContext()),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.example.mongo.osx</groupId>
                    <artifactId>mongodb-osx-ssl-x86_64</artifactId>
                    <version>3.6.23</version>
                    <type>tgz</type>
                    <scope>test</scope>
                  </dependency>
                  <dependency>
                    <groupId>com.example.mongo.linux</groupId>
                    <artifactId>mongodb-linux-x86_64</artifactId>
                    <version>3.6.23</version>
                    <type>tgz</type>
                    <scope>test</scope>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(after -> {
                // tgz dependencies that can't be downloaded should NOT cause a parse failure
                Optional<ParseExceptionResult> maybeParseException = after.getMarkers().findFirst(ParseExceptionResult.class);
                assertThat(maybeParseException).isEmpty();
                assertThat(after.getMarkers().findFirst(MavenResolutionResult.class)).isPresent();
            })
          )
        );
    }

    private Recipe updateModel() {
        return toRecipe(() -> new MavenIsoVisitor<>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                // a failed update marks the tags it could not resolve, which stops the next cycle updating again
                boolean warned = new XmlIsoVisitor<AtomicBoolean>() {
                    @Override
                    public Xml.Tag visitTag(Xml.Tag tag, AtomicBoolean found) {
                        if (tag.getMarkers().findFirst(Markup.class).isPresent()) {
                            found.set(true);
                        }
                        return super.visitTag(tag, found);
                    }
                }.reduce(document, new AtomicBoolean()).get();
                if (!warned && document.getMarkers().findFirst(Markup.class).isEmpty()) {
                    maybeUpdateModel();
                }
                return document;
            }
        });
    }

    @Nested
    class DependencyThatNoLongerDownloads {
        private MockMavenServer server;

        @BeforeEach
        void startServer() {
            server = new MockMavenServer()
              .pom("org.example", "failing", "1", pom("failing", dependency("failing-transitive", "1")))
              .pom("org.example", "failing-transitive", "1", pom("failing-transitive"))
              .pom("org.example", "added", "1", pom("added"))
              .pom("org.example", "added", "2", pom("added", dependency("added-transitive", "1")))
              .pom("org.example", "added-transitive", "1", pom("added-transitive"));
        }

        @AfterEach
        void stopServer() throws Exception {
            server.close();
        }

        @Test
        void addedDependencyIsUpgraded() {
            rewriteRun(
              spec -> recipes(spec, addDependency("1"), upgrade("added", "2"))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing", "1")),
              pomXml(
                pom("app", dependency("failing", "1")),
                spec -> spec
                  .after(actual -> assertThat(actual)
                    .contains("Unable to download POM: org.example:failing:1.", dependency("added", "2"))
                    .actual())
                  .afterRecipe(pom -> assertThat(compileDependencies(model(pom)))
                    .containsExactly("added:2", "failing:1", "added-transitive:1", "failing-transitive:1"))
              )
            );
        }

        @Test
        void addedDependencyIsAddedOnce() {
            rewriteRun(
              spec -> recipes(spec, addDependency("1"), addDependency("2"))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing", "1")),
              pomXml(
                pom("app", dependency("failing", "1")),
                spec -> spec.after(actual -> assertThat(actual)
                  .contains(dependency("added", "2"))
                  .containsOnlyOnce("<artifactId>added</artifactId>")
                  .actual())
              )
            );
        }

        @Test
        void removedDependencyIsAddedAgain() {
            rewriteRun(
              spec -> recipes(spec, new RemoveDependency("org.example", "added", null), addDependency("2"))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing", "1")),
              pomXml(
                pom("app", dependency("failing", "1"), dependency("added", "1")),
                spec -> spec.after(actual -> assertThat(actual).contains(dependency("added", "2")).actual())
              )
            );
        }

        @Test
        void addedDependencyIsInheritedByAModule() {
            rewriteRun(
              spec -> recipes(spec, addDependency("1"), upgrade("added", "2"))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing", "1")),
              pomXml(
                """
                  <project>
                    <groupId>org.example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                    <packaging>pom</packaging>
                    <modules>
                      <module>child</module>
                    </modules>
                  </project>
                  """,
                spec -> spec
                  .after(actual -> assertThat(actual).contains("<artifactId>added</artifactId>").actual())
                  .afterRecipe(pom -> assertThat(compileDependencies(model(pom).getModules().getFirst()))
                    .containsExactlyInAnyOrder("failing:1", "failing-transitive:1", "added:2", "added-transitive:1"))
              ),
              mavenProject("child",
                pomXml(
                  """
                    <project>
                      <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1</version>
                      </parent>
                      <artifactId>child</artifactId>
                      <dependencies>
                    %s
                      </dependencies>
                    </project>
                    """.formatted(dependency("failing", "1"))
                )
              )
            );
        }

        @Test
        void newVersionDoesNotKeepOldTransitives() {
            rewriteRun(
              spec -> recipes(spec, new ChangePropertyValue("failing.version", "2", null, null))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing", "2")),
              pomXml(
                pom("app", dependency("failing", "${failing.version}"))
                  .replace("  <dependencies>", "  <properties><failing.version>1</failing.version></properties>\n  <dependencies>"),
                spec -> spec
                  .after(actual -> assertThat(actual)
                    .contains("Unable to download POM: org.example:failing:2.")
                    .actual())
                  .afterRecipe(pom -> assertThat(compileDependencies(model(pom))).containsExactly("failing:2"))
              )
            );
        }

        @Test
        void newExclusionLeavesTheModel() {
            rewriteRun(
              spec -> recipes(spec, new ExcludeDependency("org.example", "failing-transitive", null))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing", "1")),
              pomXml(
                pom("app", dependency("failing", "1")),
                spec -> spec
                  .after(actual -> assertThat(actual).contains("<exclusion>").actual())
                  .afterRecipe(pom -> assertThat(compileDependencies(model(pom))).containsExactly("failing:1"))
              )
            );
        }

        @Test
        void parentOfDependencyFails() {
            server
              .pom("org.example", "failing", "1",
                """
                  <project>
                    <parent>
                      <groupId>org.example</groupId>
                      <artifactId>failing-parent</artifactId>
                      <version>1</version>
                    </parent>
                    <artifactId>failing</artifactId>
                    <dependencies>
                  %s
                    </dependencies>
                  </project>
                  """.formatted(dependency("failing-transitive", "1")))
              .pom("org.example", "failing-parent", "1", pom("failing-parent").replace("<dep", "<packaging>pom</packaging><dep"));
            rewriteRun(
              spec -> recipes(spec, addDependency("1"), upgrade("added", "2"))
                .beforeRecipe(sources -> server.unavailable("org.example", "failing-parent", "1")),
              pomXml(
                pom("app", dependency("failing", "1")),
                spec -> spec
                  .after(actual -> assertThat(actual).contains(dependency("added", "2")).actual())
                  .afterRecipe(pom -> assertThat(compileDependencies(model(pom)))
                    .containsExactly("added:2", "failing:1", "added-transitive:1", "failing-transitive:1"))
              )
            );
        }

        @Test
        void missingVersionGetsNoWarning() {
            rewriteRun(
              spec -> recipes(spec,
                toRecipe(() -> new MavenIsoVisitor<>() {
                    @Override
                    public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                        Xml.Tag t = super.visitTag(tag, ctx);
                        if (isDependencyTag("org.example", "failing") && t.getChild("version").isPresent()) {
                            maybeUpdateModel();
                            return t.withContent(ListUtils.map(t.getContent(), c ->
                              c instanceof Xml.Tag child && "version".equals(child.getName()) ? null : c));
                        }
                        return t;
                    }
                }),
                addDependency("1"),
                upgrade("added", "2")),
              pomXml(
                pom("app", dependency("failing", "1")),
                spec -> spec
                  .after(actual -> assertThat(actual)
                    .contains(dependency("added", "2"))
                    .doesNotContain("~~")
                    .actual())
                  .afterRecipe(pom -> assertThat(compileDependencies(model(pom))).containsExactlyInAnyOrder(
                    "failing:1", "failing-transitive:1", "added:2", "added-transitive:1"))
              )
            );
        }

        private RecipeSpec recipes(RecipeSpec spec, Recipe... recipes) {
            return spec
              .recipes(recipes)
              .executionContext(ctx())
              .recipeExecutionContext(ctx())
              .cycles(1)
              .expectedCyclesThatMakeChanges(1);
        }

        private ExecutionContext ctx() {
            return MavenExecutionContextView.view(new InMemoryExecutionContext())
              .setAddCentralRepository(false)
              .setAddLocalRepository(false)
              .setRepositories(List.of(MavenRepository.builder().id("test").uri(server.baseUrl()).knownToExist(true).build()))
              .setPomCache(new InMemoryMavenPomCache());
        }

        private Recipe addDependency(String version) {
            return new AddDependency("org.example", "added", version, null, null, null, null, null, null, null, null, null);
        }

        private Recipe upgrade(String artifactId, String version) {
            return new UpgradeDependencyVersion("org.example", artifactId, version, null, null, null);
        }

        private MavenResolutionResult model(Xml.Document pom) {
            return pom.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        }

        private List<String> compileDependencies(MavenResolutionResult model) {
            return model.getDependencies().get(Scope.Compile).stream()
              .map(d -> d.getArtifactId() + ':' + d.getVersion())
              .toList();
        }

        private String pom(String artifactId, String... dependencies) {
            return """
              <project>
                <groupId>org.example</groupId>
                <artifactId>%s</artifactId>
                <version>1</version>
                <dependencies>
              %s
                </dependencies>
              </project>
              """.formatted(artifactId, String.join("\n", dependencies));
        }

        private String dependency(String artifactId, String version) {
            return """
                  <dependency>
                    <groupId>org.example</groupId>
                    <artifactId>%s</artifactId>
                    <version>%s</version>
                  </dependency>\
              """.formatted(artifactId, version);
        }
    }
}
