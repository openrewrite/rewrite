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
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.*;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.http.OkHttpSender;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenRepositoryMirror;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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
    void unresolvableTransitiveDependencyDueToInvalidPom(@TempDir Path localRepository) throws Exception {
        // it's hard to simulate a transitive dependency failure since Maven Central validates
        // transitive dependency resolvability on publishing.
        //
        // this test creates a pom in a local repository that is resolvable at parse time because
        // it has no dependencies, but becomes unresolvable when the model is refreshed because it
        // is overwritten on disk with dependencies that don't exist.
        Path localPom = localRepository.resolve("com/bad/bad-artifact/1/bad-artifact-1.pom");
        assertThat(localPom.getParent().toFile().mkdirs()).isTrue();
        Files.writeString(localPom,
          //language=xml
          """
             <project>
               <groupId>com.bad</groupId>
               <artifactId>bad-artifact</artifactId>
               <version>1</version>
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
            MavenExecutionContextView recipeCtx = MavenExecutionContextView.view(
                new HttpSenderExecutionContextView(new InMemoryExecutionContext()).setHttpSender(httpSender))
              .setLocalRepository(mavenLocal)
              .setMirrors(mirrors)
              .setPomCache(new InMemoryMavenPomCache());
            MavenRepository central = requireNonNull(new MavenPomDownloader(recipeCtx)
              .normalizeRepository(MavenRepository.MAVEN_CENTRAL, recipeCtx, null));

            rewriteRun(
              spec -> spec
                .recipe(updateModel())
                .executionContext(MavenExecutionContextView.view(
                    new HttpSenderExecutionContextView(new InMemoryExecutionContext()).setHttpSender(httpSender))
                  .setLocalRepository(mavenLocal)
                  .setMirrors(mirrors))
                .recipeExecutionContext(recipeCtx),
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
                """
                  <project>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>my-app</artifactId>
                    <version>1</version>
                    <dependencies>
                      <!--~~(doesnotexist:doesnotexist:1 failed. Unable to download POM: doesnotexist:doesnotexist:1. Tried repositories:
                  %1$s: HTTP 404)~~>--><!--~~(doesnotexist:another:1 failed. Unable to download POM: doesnotexist:another:1. Tried repositories:
                  %1$s: HTTP 404)~~>--><dependency>
                        <groupId>com.bad</groupId>
                        <artifactId>bad-artifact</artifactId>
                        <version>1</version>
                      </dependency>
                    </dependencies>
                  </project>
                  """.formatted(central.getUri()),
                spec -> spec.beforeRecipe(maven ->
                    // make the local pom bad before running the recipe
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
                    ))
              )
            );
        }
    }

    @Test
    void unresolvableDependency() {
        rewriteRun(
          spec -> spec.executionContext(new InMemoryExecutionContext())
            .typeValidationOptions(TypeValidation.builder()
              // Skip test framework validation that a MavenResolutionResult is present since this tests exercises error handling
              .dependencyModel(false)
              .build()),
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
            spec -> spec
              .afterRecipe(after -> {
                Optional<ParseExceptionResult> maybeParseException = after.getMarkers().findFirst(ParseExceptionResult.class);
                assertThat(maybeParseException).hasValueSatisfying(per -> assertThat(per.getMessage()).contains("Unable to download POM: com.google.guava:guava:doesnotexist. Tried repositories"));
            })
          )
        );
    }

    // Unresolvable ${...} coordinates are rejected by Maven's model validator at model build
    // (invalid artifactId pattern / missing version) rather than deferred to download.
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
                // All declared types resolve, so the unresolvable tgz poms surface as a
                // ParseExceptionResult while the complete model (marker) is retained.
                Optional<ParseExceptionResult> maybeParseException = after.getMarkers().findFirst(ParseExceptionResult.class);
                assertThat(maybeParseException).hasValueSatisfying(per -> assertThat(per.getMessage())
                  .contains("Unable to download POM: com.example.mongo.osx:mongodb-osx-ssl-x86_64:3.6.23")
                  .contains("Unable to download POM: com.example.mongo.linux:mongodb-linux-x86_64:3.6.23"));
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
}
