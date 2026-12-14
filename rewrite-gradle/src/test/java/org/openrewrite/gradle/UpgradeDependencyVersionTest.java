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
package org.openrewrite.gradle;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenMetadata;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.properties.PropertiesParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainTextParser;

import java.net.URI;
import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;
import static org.assertj.core.api.InstanceOfAssertFactories.type;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.maven.MavenCentralMirrorExtension.withMavenCentralMirror;
import static org.openrewrite.properties.Assertions.properties;

class UpgradeDependencyVersionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "30.x", "-jre"));
    }

    @DocumentExample
    @Test
    void guavaCompileOnly() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                compileOnly 'com.google.guava:guava:29.0-jre'
                runtimeOnly ('com.google.guava:guava:29.0-jre')
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                compileOnly 'com.google.guava:guava:30.1.1-jre'
                runtimeOnly ('com.google.guava:guava:30.1.1-jre')
              }
              """,
            spec -> spec.afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration compileClasspath = maybeGp.get().getConfiguration("compileClasspath");
                assertThat(compileClasspath).isNotNull();
                assertThat(compileClasspath.getRequested())
                  .as("GradleProject requested dependencies should have been updated with the new version of guava")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("com.google.guava");
                      assertThat(dep.getArtifactId()).isEqualTo("guava");
                      assertThat(dep.getVersion()).isEqualTo("30.1.1-jre");
                  });
                assertThat(compileClasspath.getResolved())
                  .as("GradleProject resolved dependencies should have been updated with the new version of guava")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("com.google.guava");
                      assertThat(dep.getArtifactId()).isEqualTo("guava");
                      assertThat(dep.getVersion()).isEqualTo("30.1.1-jre");
                  });
            })
          )
        );
    }

    @Test
    void doesNotResolveTransitiveDependencies() {
        MavenPomCache delegate = new InMemoryMavenPomCache();
        MavenPomCache failOnFailureAccess = new MavenPomCache() {
            private void assertNotFailureAccess(String groupId, String artifactId) {
                if ("com.google.guava".equals(groupId) && "failureaccess".equals(artifactId)) {
                    throw new AssertionError("UpgradeDependencyVersion should not resolve the transitive dependency " +
                            "com.google.guava:failureaccess");
                }
            }

            @Override
            public @Nullable ResolvedPom getResolvedDependencyPom(ResolvedGroupArtifactVersion dependency) {
                assertNotFailureAccess(dependency.getGroupId(), dependency.getArtifactId());
                return delegate.getResolvedDependencyPom(dependency);
            }

            @Override
            public void putResolvedDependencyPom(ResolvedGroupArtifactVersion dependency, ResolvedPom resolved) {
                assertNotFailureAccess(dependency.getGroupId(), dependency.getArtifactId());
                delegate.putResolvedDependencyPom(dependency, resolved);
            }

            @Override
            public @Nullable Optional<MavenMetadata> getMavenMetadata(URI repo, GroupArtifactVersion gav) {
                assertNotFailureAccess(gav.getGroupId(), gav.getArtifactId());
                return delegate.getMavenMetadata(repo, gav);
            }

            @Override
            public void putMavenMetadata(URI repo, GroupArtifactVersion gav, @Nullable MavenMetadata metadata) {
                assertNotFailureAccess(gav.getGroupId(), gav.getArtifactId());
                delegate.putMavenMetadata(repo, gav, metadata);
            }

            @Override
            public @Nullable Optional<Pom> getPom(ResolvedGroupArtifactVersion gav) throws MavenDownloadingException {
                assertNotFailureAccess(gav.getGroupId(), gav.getArtifactId());
                return delegate.getPom(gav);
            }

            @Override
            public void putPom(ResolvedGroupArtifactVersion gav, @Nullable Pom pom) {
                assertNotFailureAccess(gav.getGroupId(), gav.getArtifactId());
                delegate.putPom(gav, pom);
            }

            @Override
            public @Nullable Optional<byte[]> getPomBytes(ResolvedGroupArtifactVersion gav) throws MavenDownloadingException {
                assertNotFailureAccess(gav.getGroupId(), gav.getArtifactId());
                return delegate.getPomBytes(gav);
            }

            @Override
            public void putPomBytes(ResolvedGroupArtifactVersion gav, byte @Nullable [] bytes) {
                assertNotFailureAccess(gav.getGroupId(), gav.getArtifactId());
                delegate.putPomBytes(gav, bytes);
            }

            @Override
            public @Nullable Optional<MavenRepository> getNormalizedRepository(MavenRepository repository) {
                return delegate.getNormalizedRepository(repository);
            }

            @Override
            public void putNormalizedRepository(MavenRepository repository, MavenRepository normalized) {
                delegate.putNormalizedRepository(repository, normalized);
            }
        };
        rewriteRun(
          spec -> spec.recipeExecutionContext(
            MavenExecutionContextView.view(new InMemoryExecutionContext()).setPomCache(failOnFailureAccess)),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                compileOnly 'com.google.guava:guava:29.0-jre'
                runtimeOnly ('com.google.guava:guava:29.0-jre')
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                compileOnly 'com.google.guava:guava:30.1.1-jre'
                runtimeOnly ('com.google.guava:guava:30.1.1-jre')
              }
              """
          )
        );
    }

    @Test
    void dependencyInsightFindsUpdatedTransitiveAfterUpgrade() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("com.google.guava", "guava", "30.x", "-jre"),
            new org.openrewrite.gradle.search.DependencyInsight("org.checkerframework", "checker-qual", null, null)
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation 'com.google.guava:guava:29.0-jre'
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                /*~~(org.checkerframework:checker-qual:3.8.0)~~>*/implementation 'com.google.guava:guava:30.1.1-jre'
              }
              """
          )
        );
    }

    @Test
    void fromMilestoneToLatestPatch() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("org.apache.tomcat.embed", "*", "latest.patch", null)),
          //language=groovy
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.apache.tomcat.embed:tomcat-embed-core:10.0.0-M1'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.apache.tomcat.embed:tomcat-embed-core:10.0.27'
              }
              """
          )
        );
    }

    @Test
    void mockitoTestImplementation() {
        rewriteRun(recipeSpec ->
              recipeSpec.beforeRecipe(withToolingApi())
                .recipe(new UpgradeDependencyVersion("org.mockito", "*", "4.11.0", null)),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                testImplementation("org.mockito:mockito-junit-jupiter:3.12.4")
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                testImplementation("org.mockito:mockito-junit-jupiter:4.11.0")
              }
              """,
            spec -> spec.afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration testCompileClasspath = maybeGp.get().getConfiguration("testCompileClasspath");
                assertThat(testCompileClasspath).isNotNull();
                assertThat(testCompileClasspath.getRequested())
                  .as("GradleProject requested dependencies should have been updated with the new version of mockito")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("org.mockito");
                      assertThat(dep.getArtifactId()).isEqualTo("mockito-junit-jupiter");
                  });
                assertThat(testCompileClasspath.getResolved())
                  .as("GradleProject resolved dependencies should have been updated with the new version of mockito")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("org.mockito");
                      assertThat(dep.getArtifactId()).isEqualTo("mockito-junit-jupiter");
                  });
            })
          )
        );
    }

    @Test
    void updateVersionInVariable() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              def guavaVersion = '29.0-jre'
              def otherVersion = "latest.release"
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:$guavaVersion")
                implementation "com.fasterxml.jackson.core:jackson-databind:$otherVersion"
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              def guavaVersion = '30.1.1-jre'
              def otherVersion = "latest.release"
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:$guavaVersion")
                implementation "com.fasterxml.jackson.core:jackson-databind:$otherVersion"
              }
              """
          )
        );
    }

    /**
     * The shared {@code guavaVersion} variable is used by the targeted artifact ({@code guava}) and
     * by a neighbor ({@code guava-testlib}) that the recipe matcher does not match.
     */
    @ParameterizedTest
    @ValueSource(strings = {
      "def guavaVersion = 'VERSION'",
      "ext { guavaVersion = 'VERSION' }"
    })
    void sharedVersionVariableWithUntargetedNeighbour(String variableDeclarationTemplate) {
        String beforeDeclaration = variableDeclarationTemplate.replace("VERSION", "29.0-jre");
        String afterDeclaration = variableDeclarationTemplate.replace("VERSION", "30.1.1-jre");
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              %s
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation "com.google.guava:guava:$guavaVersion"
                implementation "com.google.guava:guava-testlib:$guavaVersion"
              }
              """.formatted(beforeDeclaration),
            """
              plugins {
                id 'java-library'
              }

              %s
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation "com.google.guava:guava:$guavaVersion"
                implementation "com.google.guava:guava-testlib:$guavaVersion"
              }
              """.formatted(afterDeclaration)
          )
        );
    }

    @Test
    void updateVersionInVariableToRelease() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot", "3.5.x", null)),
          //language=groovy
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              def springBootVersion = '3.1.5'
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation ("org.springframework.boot:spring-boot:$springBootVersion")
              }
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .containsPattern("def springBootVersion = '3.5.\\d+'")
                .actual()
            )
          )
        );
    }

    @Test
    void deeplyNestedProjectDependency() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                implementation project(":foo:bar:baz:qux:quux")
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }
              """,
            spec -> spec.path("foo/bar/baz/qux/quux/build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("foo:bar:baz:qux:quux")
              """
          )
        );
    }

    @Test
    void varargsDependency() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation(
                  'com.google.guava:guava-gwt:29.0-jre',
                  'com.google.guava:guava:29.0-jre')
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation(
                  'com.google.guava:guava-gwt:29.0-jre',
                  'com.google.guava:guava:30.1.1-jre')
              }
              """
          )
        );
    }

    @Test
    void junitBom_5_to_6() {
        rewriteRun(
          spec ->
            spec.beforeRecipe(withToolingApi())
              .recipe(new UpgradeDependencyVersion("org.junit", "junit-bom", "6.x", null)),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                testImplementation(platform('org.junit:junit-bom:5.9.3'))
              }

              java {
                toolchain {
                  languageVersion = JavaLanguageVersion.of(17)
                }
              }
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .doesNotContain("5.9.3")
                .containsPattern("junit-bom:6.\\d+(.\\d+)?")
                .actual())
          )
        );
    }

    @Test
    void mapNotationVariable() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              def guavaVersion = '29.0-jre'
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation group: "com.google.guava", name: "guava", version: guavaVersion
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              def guavaVersion = '30.1.1-jre'
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation group: "com.google.guava", name: "guava", version: guavaVersion
              }
              """
          )
        );
    }

    @Test
    void mapNotationLiteral() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation (group: "com.google.guava", name: "guava", version: '29.0-jre')
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation (group: "com.google.guava", name: "guava", version: '30.1.1-jre')
              }
              """
          )
        );
    }

    @Test
    void multiComponentLiteralNotation() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava", "guava", "29.0-jre")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava", "guava", "30.1.1-jre")
              }
              """
          )
        );
    }

    @Test
    void multiComponentVariableReferenceNotation() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val guavaVersion = "29.0-jre"

              dependencies {
                  implementation("com.google.guava", "guava", guavaVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val guavaVersion = "30.1.1-jre"

              dependencies {
                  implementation("com.google.guava", "guava", guavaVersion)
              }
              """
          )
        );
    }

    @Test
    void multiComponentVariableReferenceWithExtraProperties() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val guavaVersion = "29.0-jre"
              extra["guavaVersion"] = guavaVersion

              dependencies {
                  implementation("com.google.guava", "guava", guavaVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val guavaVersion = "30.1.1-jre"
              extra["guavaVersion"] = guavaVersion

              dependencies {
                  implementation("com.google.guava", "guava", guavaVersion)
              }
              """
          )
        );
    }

    @Test
    void multiComponentVariableReferenceSharedAcrossMultipleDependencies() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.awspring.cloud", "*", "3.4.2", null)),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val awsVersion = "3.3.1"

              dependencies {
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter", awsVersion)
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter-sqs", awsVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val awsVersion = "3.4.2"

              dependencies {
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter", awsVersion)
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter-sqs", awsVersion)
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"$guavaVersion", "${guavaVersion}"})
    void mapNotationGStringInterpolation(String stringInterpolationReference) {
        rewriteRun(
          buildGradle(
                  """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              def guavaVersion = '29.0-jre'

              dependencies {
                implementation(group: "com.google.guava", name: "guava", version: "%s")
              }
              """.formatted(stringInterpolationReference),
                  """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              def guavaVersion = '30.1.1-jre'

              dependencies {
                implementation(group: "com.google.guava", name: "guava", version: "%s")
              }
              """.formatted(stringInterpolationReference)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"$guavaVersion", "${guavaVersion}"})
    void mapNotationKStringTemplateInterpolation(String stringInterpolationReference) {
        rewriteRun(
          buildGradleKts(
                  """
              plugins {
                `java-library`
              }

              repositories {
                mavenCentral()
              }

              val guavaVersion = "29.0-jre"

              dependencies {
                implementation(group = "com.google.guava", name = "guava", version = "%s")
              }
              """.formatted(stringInterpolationReference),
                  """
              plugins {
                `java-library`
              }

              repositories {
                mavenCentral()
              }

              val guavaVersion = "30.1.1-jre"

              dependencies {
                implementation(group = "com.google.guava", name = "guava", version = "%s")
              }
              """.formatted(stringInterpolationReference)
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3227")
    @Test
    void worksWithPlatform() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation platform("com.google.guava:guava:29.0-jre")
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation platform("com.google.guava:guava:30.1.1-jre")
              }
              """
          )
        );
    }

    @Test
    void platformsAreManagedVersionAware() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies", "3.2.4", null)),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation platform("org.springframework.boot:spring-boot-dependencies:2.4.0")
                implementation("javax.servlet:javax.servlet-api")
                implementation("org.apache.activemq:activemq-client-jakarta:5.18.2")
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation platform("org.springframework.boot:spring-boot-dependencies:3.2.4")
                implementation("javax.servlet:javax.servlet-api:4.0.1")
                implementation("org.apache.activemq:activemq-client-jakarta")
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionManagedByPlatform() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.yaml", "snakeyaml", "1.29", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.yaml:snakeyaml'
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.yaml:snakeyaml:1.29'
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionManagedByPlatformKotlinDsl() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.yaml", "snakeyaml", "1.29", null)),
          buildGradleKts(
            """
              plugins {
                  `java`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:2.5.7"))
                  implementation("org.yaml:snakeyaml")
              }
              """,
            """
              plugins {
                  `java`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:2.5.7"))
                  implementation("org.yaml:snakeyaml:1.29")
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionManagedByEnforcedPlatform() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.yaml", "snakeyaml", "1.29", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation enforcedPlatform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.yaml:snakeyaml'
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation enforcedPlatform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.yaml:snakeyaml:1.29'
              }
              """
          )
        );
    }

    @Test
    void versionDeclaredAlongsidePlatformIsUpgradedInPlace() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.yaml", "snakeyaml", "1.29", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.yaml:snakeyaml:1.27'
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.yaml:snakeyaml:1.29'
              }
              """
          )
        );
    }

    @Test
    void doesNotPinAVersionAConstraintGoverns() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.yaml", "snakeyaml", "1.29", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation 'org.yaml:snakeyaml:1.28'
                  }
                  implementation 'org.yaml:snakeyaml'
              }
              """
          )
        );
    }

    @Test
    void upgradesVariablesDefinedInExtraProperties() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion2 = "29.0-jre"
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion2}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion2 = "30.1.1-jre"
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion2}"
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedKotlinValVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation("com.fasterxml.jackson.core", "jackson-annotations", jacksonVersion)
                  implementation("com.fasterxml.jackson.core", "jackson-core", jacksonVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation("com.fasterxml.jackson.core", "jackson-annotations", "2.21")
                  implementation("com.fasterxml.jackson.core", "jackson-core", jacksonVersion)
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedExtProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  jacksonVersion = "2.17.3"
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  jacksonVersion = "2.17.3"
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedVariableInMapNotation() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              def jacksonVersion = "2.17.3"

              dependencies {
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-annotations", version: jacksonVersion
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-core", version: jacksonVersion
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              def jacksonVersion = "2.17.3"

              dependencies {
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-annotations", version: "2.21"
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-core", version: jacksonVersion
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedVariableInKotlinNamedArguments() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-annotations", version = jacksonVersion)
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-core", version = jacksonVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-annotations", version = "2.21")
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-core", version = jacksonVersion)
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedGradleProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          properties(
            """
              jacksonVersion=2.17.3
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionInExtSubscriptNotation() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext['guava.version'] = "29.0-jre"

              dependencies {
                  implementation "com.google.guava:guava:${findProperty('guava.version')}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext['guava.version'] = "30.1.1-jre"

              dependencies {
                  implementation "com.google.guava:guava:${findProperty('guava.version')}"
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionInExtBlockSetMethod() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  set('guava.version', "29.0-jre")
              }

              dependencies {
                  implementation "com.google.guava:guava:${findProperty('guava.version')}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  set('guava.version', "30.1.1-jre")
              }

              dependencies {
                  implementation "com.google.guava:guava:${findProperty('guava.version')}"
              }
              """
          )
        );
    }

    @Test
    void upgradesVariablesDefinedInExtraPropertiesInBuildscript() {
        rewriteRun(
          buildGradle(
            """
              buildscript {
                  ext {
                      guavaVersion = "29.0-jre"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.google.guava:guava:${guavaVersion}")
                  }
              }
              """,
            """
              buildscript {
                  ext {
                      guavaVersion = "30.1.1-jre"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.google.guava:guava:${guavaVersion}")
                  }
              }
              """,
            spec -> spec.afterRecipe(cu ->
                //noinspection DataFlowIssue
                assertThat(cu.getMarkers().findFirst(GradleProject.class))
                  .get()
                  .asInstanceOf(type(GradleProject.class))
                  .extracting(gp -> gp.getBuildscript().getConfigurations())
                  .asInstanceOf(list(GradleDependencyConfiguration.class))
                  .singleElement()
                  .extracting(conf -> conf.findResolvedDependency("com.google.guava", "guava"))
                  .isNotNull()
                  .extracting(ResolvedDependency::getVersion)
                  .as("GradleProject model should reflect the updated guava version")
                  .isEqualTo("30.1.1-jre"))
          )
        );
    }

    @Test
    void upgradesMultiModuleVariablesDefinedInExtraPropertiesInBuildscript() {
        rewriteRun(
          settingsGradle(
            """
              rootProject.name = 'test'
              include 'module1'
              include 'module2'
              """
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      guavaVersion = "29.0-jre"
                  }
              }

              repositories {
                  mavenCentral()
              }

              subprojects {
                  apply plugin: 'java'

                  repositories {
                      mavenCentral()
                  }
              }
              """,
            """
              buildscript {
                  ext {
                      guavaVersion = "30.1.1-jre"
                  }
              }

              repositories {
                  mavenCentral()
              }

              subprojects {
                  apply plugin: 'java'

                  repositories {
                      mavenCentral()
                  }
              }
              """
          ),
          buildGradle(
            """
              dependencies {
                  implementation 'com.google.guava:guava:' + guavaVersion
              }
              """,
            spec -> spec.path("module1/build.gradle")
          ), buildGradle(
            """
              dependencies {
                  implementation 'com.google.guava:guava:' + guavaVersion
              }
              """,
            spec -> spec.path("module2/build.gradle")
          )
        );
    }

    @Test
    void upgradesVariablesDefinedInExtraPropertiesAlsoInBuildscript() {
        rewriteRun(
          buildGradle(
            """
              buildscript {
                  ext {
                      guavaVersion = "29.0-jre"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.google.guava:guava:${guavaVersion}")
                  }
              }

              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion2 = "29.0-jre"
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion2}"
              }
              """,
            """
              buildscript {
                  ext {
                      guavaVersion = "30.1.1-jre"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.google.guava:guava:${guavaVersion}")
                  }
              }

              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion2 = "30.1.1-jre"
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion2}"
              }
              """
          )
        );
    }

    @Test
    void matchesGlobs() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.*", "gua*", "30.x", "-jre")),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = "29.0-jre"
              }

              def guavaVersion2 = "29.0-jre"
              dependencies {
                  implementation("com.google.guava:guava:29.0-jre")
                  implementation group: "com.google.guava", name: "guava", version: "29.0-jre"
                  implementation "com.google.guava:guava:${guavaVersion}"
                  implementation group: "com.google.guava", name: "guava", version: guavaVersion2
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = "30.1.1-jre"
              }

              def guavaVersion2 = "30.1.1-jre"
              dependencies {
                  implementation("com.google.guava:guava:30.1.1-jre")
                  implementation group: "com.google.guava", name: "guava", version: "30.1.1-jre"
                  implementation "com.google.guava:guava:${guavaVersion}"
                  implementation group: "com.google.guava", name: "guava", version: guavaVersion2
              }
              """
          )
        );
    }

    @Test
    void defaultsToLatestRelease() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", null, "-jre")),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation 'com.google.guava:guava:29.0-jre'
              }
              """,
            spec -> spec.after(after -> assertThat(after)
              .startsWith("""
                plugins {
                  id 'java-library'
                }

                repositories {
                  mavenCentral()
                }

                dependencies {
                  implementation 'com.google.guava:guava:""")
              .doesNotContain("guava:29.0-jre'")
              .containsPattern("implementation 'com\\.google\\.guava:guava:[^']+'\n}\n?$")
              .actual())
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "$guavaVersion",
      "${guavaVersion}",
      "${property('guavaVersion')}",
      "${project.property('guavaVersion')}",
      "${findProperty('guavaVersion')}",
      "${project.findProperty('guavaVersion')}",
      "${project.properties['guavaVersion']}"
    })
    void versionInPropertiesFile(String propertyNotation) {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:%s")
              }
              """.formatted(propertyNotation)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "${property(\"guavaVersion\")}",
      "${project.property(\"guavaVersion\")}",
      "${findProperty(\"guavaVersion\")}",
      "${project.findProperty(\"guavaVersion\")}"
    })
    void kotlinDslVersionInPropertiesFileUsingPropertyMethod(String propertyNotation) {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava:guava:%s")
              }
              """.formatted(propertyNotation)
          )
        );
    }

    @Test
    void versionInPropertiesFileNotUpdatedIfNoDependencyVariable() {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:30.1.1-jre")
              }
              """
          )
        );
    }

    @Test
    void versionInParentAndMultiModulePropertiesFiles() {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("moduleA/gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:$guavaVersion")
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:$guavaVersion")
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void selectsVersionFromSubprojectRepositoriesInRootSubprojectsBlock() {
        rewriteRun(
          // Without Maven settings, so that only the projects' own repositories are searched
          spec -> spec.executionContext(withMavenCentralMirror(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }))),
          settingsGradle(
            """
              rootProject.name = 'root'
              include 'app'
              """
          ),
          buildGradle(
            """
              subprojects {
                  apply plugin: 'java-library'

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation 'com.google.guava:guava:29.0-jre'
                  }
              }
              """,
            """
              subprojects {
                  apply plugin: 'java-library'

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation 'com.google.guava:guava:30.1.1-jre'
                  }
              }
              """
          ),
          buildGradle(
            """
              description = 'app'
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void selectsVersionFromSubprojectRepositoriesInRootAllprojectsBlock() {
        rewriteRun(
          spec -> spec.executionContext(withMavenCentralMirror(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }))),
          settingsGradle(
            """
              rootProject.name = 'root'
              include 'app'
              """
          ),
          buildGradle(
            """
              allprojects {
                  apply plugin: 'java-library'

                  dependencies {
                      implementation 'com.google.guava:guava:29.0-jre'
                  }
              }

              subprojects {
                  repositories {
                      mavenCentral()
                  }
              }
              """,
            """
              allprojects {
                  apply plugin: 'java-library'

                  dependencies {
                      implementation 'com.google.guava:guava:30.1.1-jre'
                  }
              }

              subprojects {
                  repositories {
                      mavenCentral()
                  }
              }
              """
          ),
          buildGradle(
            """
              description = 'app'
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void selectsPropertyVersionFromSubprojectRepositoriesInRootSubprojectsBlock() {
        rewriteRun(
          spec -> spec.executionContext(withMavenCentralMirror(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }))),
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle(
            """
              rootProject.name = 'root'
              include 'app'
              """
          ),
          buildGradle(
            """
              subprojects {
                  apply plugin: 'java-library'

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation "com.google.guava:guava:$guavaVersion"
                  }
              }
              """
          ),
          buildGradle(
            """
              description = 'app'
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void versionInParentSubprojectDefinitionWithPropertiesFiles() {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                      mavenCentral()
              }

              subprojects {
                  repositories {
                      mavenCentral()
                  }

                  apply plugin: "java-library"

                  dependencies {
                    implementation ("com.google.guava:guava:$guavaVersion")
                  }
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("moduleA")
              """
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void versionInParentPropertiesFiles() {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("moduleA")
              """
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:$guavaVersion")
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void versionInParentUsedInChildModules() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              ext {
                guavaVersion = "29.0-jre"
              }

              repositories {
                mavenCentral()
              }
              """,
              """
              plugins {
                id 'java-library'
              }

              ext {
                guavaVersion = "30.1.1-jre"
              }

              repositories {
                mavenCentral()
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("moduleA")
              """
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation "com.google.guava:guava:${guavaVersion}"
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void versionOnlyInMultiModuleChildPropertiesFiles() {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("moduleA/gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                implementation ("com.google.guava:guava:$guavaVersion")
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "guavaVersion",
      "\"$guavaVersion\"",
      "\"${guavaVersion}\"",
      "property('guavaVersion')",
      "\"${property('guavaVersion')}\"",
      "\"${project.property('guavaVersion')}\"",
      "findProperty('guavaVersion')",
      "\"${findProperty('guavaVersion')}\"",
      "\"${project.findProperty('guavaVersion')}\"",
      "project.properties['guavaVersion']",
      "\"${project.properties['guavaVersion']}\""
    })
    void mapNotationVariableInPropertiesFile(String propertyNotation) {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation group: "com.google.guava", name: "guava", version: %s
              }
              """.formatted(propertyNotation)
          )
        );
    }

    @Test
    void mapNotationGStringVariableInPropertiesFile() {
        rewriteRun(
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation group: "com.google.guava", name: "guava", version: "${guavaVersion}"
              }
              """
          )
        );
    }

    @Test
    void globVersionsInPropertiesFileWithMultipleVersionsOnlyUpdatesCorrectProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "5.4.x", null)),
          properties(
            """
              springBootVersion=3.0.0
              springSecurityVersion=5.4.0
              """,
            """
              springBootVersion=3.0.0
              springSecurityVersion=5.4.11
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.springframework.boot:spring-boot-starter-actuator:${springBootVersion}")
                  implementation("org.springframework.security:spring-security-oauth2-core:${springSecurityVersion}")
              }
              """
          )
        );
    }

    @Test
    void retainLatestReleaseOrLatestIntegrationIfUsed() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.projectlombok", "lombok", "1.18.*", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.projectlombok:lombok:latest.release")
                  testImplementation("org.projectlombok:lombok:latest.integration")
              }
              """
          )
        );
    }

    @Test
    void dontDowngradeWhenExactVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "28.0", "-jre")),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation 'com.google.guava:guava:29.0-jre'
              }
              """
          )
        );
    }

    @Test
    void leaveConstraintsAlone() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation("com.google.guava:guava:28.0-jre")
                  }
                  implementation("com.google.guava:guava")
              }
              """
          )
        );
    }

    @Test
    void unknownConfiguration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.openapitools", "openapi-generator-cli", "5.2.1", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id "org.hidetake.swagger.generator" version "2.18.2"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  swaggerCodegen "org.openapitools:openapi-generator-cli:5.2.0"
              }
              """,
            """
              plugins {
                  id 'java'
                  id "org.hidetake.swagger.generator" version "2.18.2"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  swaggerCodegen "org.openapitools:openapi-generator-cli:5.2.1"
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4275")
    @Test
    void noActionForNonStringLiterals() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation(gradleApi())
                jar {
                  enabled(true)
                }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-java-dependencies/pull/106")
    @Test
    void isAcceptable() {
        // Mimic org.openrewrite.java.dependencies.UpgradeTransitiveDependencyVersion#getVisitor
        var guava = new UpgradeDependencyVersion("com.google.guava", "guava", "30.x", "-jre");
        TreeVisitor<?, ExecutionContext> visitor = guava.getVisitor();

        SourceFile sourceFile = PlainTextParser.builder().build().parse("not a gradle file").findFirst().orElseThrow().withSourcePath(Path.of("not-a-gradle-file.txt"));
        assertThat(visitor.isAcceptable(sourceFile, new InMemoryExecutionContext())).isFalse();

        sourceFile = PropertiesParser.builder().build().parse("guavaVersion=29.0-jre").findFirst().orElseThrow();
        assertThat(visitor.isAcceptable(sourceFile, new InMemoryExecutionContext())).isTrue();
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4333")
    @Test
    void exactVersionWithExactPattern() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "32.1.1", "-jre")),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation('com.google.guava:guava:29.0-jre')
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation('com.google.guava:guava:32.1.1-jre')
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4333")
    @Test
    void exactVersionWithRegexPattern() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "32.1.1", "-.*?droid")),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation('com.google.guava:guava:29.0-android')
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                implementation('com.google.guava:guava:32.1.1-android')
              }
              """
          )
        );
    }

    @Test
    void upgradesDependencyVersionDefinedInJvmTestSuite() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java-library"
                  id 'jvm-test-suite'
              }

              repositories {
                  mavenCentral()
              }

              testing {
                  suites {
                      test {
                          dependencies {
                              implementation 'com.google.guava:guava:29.0-jre'
                          }
                      }
                  }
              }
              """,
            """
              plugins {
                  id "java-library"
                  id 'jvm-test-suite'
              }

              repositories {
                  mavenCentral()
              }

              testing {
                  suites {
                      test {
                          dependencies {
                              implementation 'com.google.guava:guava:30.1.1-jre'
                          }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void removesTransitiveDependenciesFromGradleProjectMarker() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("io.vertx", "vertx-core", "5.0.1", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'io.vertx:vertx-core:3.9.8'
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'io.vertx:vertx-core:5.0.1'
              }
              """,
            spec -> spec.afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration compileClasspath = maybeGp.get().getConfiguration("compileClasspath");
                assertThat(compileClasspath).isNotNull();

                // Check that vertx-core is updated to 5.0.1
                assertThat(compileClasspath.getResolved())
                  .as("GradleProject resolved dependencies should have vertx-core 5.0.1")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("io.vertx");
                      assertThat(dep.getArtifactId()).isEqualTo("vertx-core");
                      assertThat(dep.getVersion()).isEqualTo("5.0.1");
                  });

                // Check that netty-codec is NOT listed amongst the dependencies as it is not a dependency of vertx-core 5.0.1
                assertThat(compileClasspath.getResolved())
                  .as("GradleProject resolved dependencies should NOT contain netty-codec after upgrade to vertx-core 5.0.1")
                  .noneMatch(dep -> "io.netty".equals(dep.getGroupId()) && "netty-codec".equals(dep.getArtifactId()));
            })
          )
        );
    }

    @Test
    void dependenciesBlockInFreestandingScript() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.17.0-2.17.2", null)),
          buildGradle(
            """
              repositories {
                  mavenLocal()
                  mavenCentral()
                  maven {
                     url = uri("https://central.sonatype.com/repository/maven-snapshots")
                  }
              }
              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-databind:2.15.2")
              }
              """,
            """
              repositories {
                  mavenLocal()
                  mavenCentral()
                  maven {
                     url = uri("https://central.sonatype.com/repository/maven-snapshots")
                  }
              }
              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id("java")
              }
              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4655")
    @Test
    void issue4655() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              version='ORC-246-1-SNAPSHOT'
              dependencies {
                implementation "com.veon.eurasia.oraculum:jira-api:$version"
              }
              """
          )
        );
    }

    @Test
    void cannotDownloadMetaDataWhenNoRepositoriesAreDefined() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                implementation "com.google.guava:guava:29.0-jre"
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                /*~~(com.google.guava:guava failed. Unable to download metadata.)~~>*/implementation "com.google.guava:guava:29.0-jre"
              }
              """
          )
        );
    }

    @Test
    void cannotDownloadMetaDataForOneNotationOfSeveralInOneCall() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                implementation "commons-lang:commons-lang:2.6", "com.google.guava:guava:29.0-jre"
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                /*~~(com.google.guava:guava failed. Unable to download metadata.)~~>*/implementation "commons-lang:commons-lang:2.6", "com.google.guava:guava:29.0-jre"
              }
              """
          )
        );
    }

    @Test
    void kotlinDslString() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava:guava:29.0-jre")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava:guava:30.1.1-jre")
              }
              """
          )
        );
    }

    @Test
    void kotlinDslMap() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group = "com.google.guava", name = "guava", version = "29.0-jre")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group = "com.google.guava", name = "guava", version = "30.1.1-jre")
              }
              """
          )
        );
    }

    @Test
    void kotlinDslVariable() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val guavaVersion = "29.0-jre"
                  implementation(group = "com.google.guava", name = "guava", version = guavaVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val guavaVersion = "30.1.1-jre"
                  implementation(group = "com.google.guava", name = "guava", version = guavaVersion)
              }
              """
          )
        );
    }

    @Test
    void kotlinDslStringInterpolation() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val guavaVersion = "29.0-jre"
                  implementation("com.google.guava:guava:${guavaVersion}")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val guavaVersion = "30.1.1-jre"
                  implementation("com.google.guava:guava:${guavaVersion}")
              }
              """
          )
        );
    }

    @Test
    void shellCommandsWithEscapes() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                compileOnly 'com.google.guava:guava:29.0-jre'
                runtimeOnly ('com.google.guava:guava:29.0-jre')
              }

              task executeShellCommands {
                  doLast {
                      exec {
                          commandLine 'bash', '-c', \"""
                              RESPONSE=\\$(curl --location -s --request POST "https://localhost")
                              echo "TEST" > "$someVar"
                          \"""
                      }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                compileOnly 'com.google.guava:guava:30.1.1-jre'
                runtimeOnly ('com.google.guava:guava:30.1.1-jre')
              }

              task executeShellCommands {
                  doLast {
                      exec {
                          commandLine 'bash', '-c', \"""
                              RESPONSE=\\$(curl --location -s --request POST "https://localhost")
                              echo "TEST" > "$someVar"
                          \"""
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void updateVersionDefinedInExtraPropertiesWithInlineReferenceInDependenciesGradle() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion}"
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      guavaVersion = "29.0-jre"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """,
            """
              buildscript {
                  ext {
                      guavaVersion = "30.1.1-jre"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Test
    void updateVersionDefinedInExtraPropertiesWithConcatenatedReferenceInDependenciesGradle() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation 'com.google.guava:guava:' + guavaVersion
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      guavaVersion = "29.0-jre"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """,
            """
              buildscript {
                  ext {
                      guavaVersion = "30.1.1-jre"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Test
    void ignoreVersionDefinedInExtraPropertiesWithConcatenatedReferenceInDependenciesGradleWhenConcatenationLeftIsNotADependency() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation 'com.google.guava:' + 'guava:' + guavaVersion
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      guavaVersion = "29.0-jre"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "\"com.fasterxml.jackson.core:jackson-databind:${gradle.jackson}\"",
      "group: 'com.fasterxml.jackson.core', name: 'jackson-databind', version: gradle.jackson",
      "group: 'com.fasterxml.jackson.core', name: 'jackson-databind', version: \"$gradle.jackson\"",
      "group: 'com.fasterxml.jackson.core', name: 'jackson-databind', version: \"${gradle.jackson}\""
    })
    void upgradeVersionInSettingsGradleExt(String dependencyNotation) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.0", null)),
          settingsGradle(
            """
              gradle.ext {
                  jackson = '2.13.3'
              }
              """,
            """
              gradle.ext {
                  jackson = '2.15.0'
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation %s
              }
              """.formatted(dependencyNotation)
          )
        );
    }

    @Test
    void doesNotDowngradeRegularDependencyVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("org.apache.tomcat.embed", "tomcat-embed-core", "10.1.33", null)),
          //language=groovy
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.apache.tomcat.embed:tomcat-embed-core:10.1.43'
              }
              """
          )
        );
    }

    @Test
    void doesNotDowngradeBuildscriptDependencyVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null)),
          //language=groovy
          buildGradle(
            """
              buildscript {
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.google.guava:guava:30.1.1-jre")
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotDowngradeRegularDependencyVersionInSettingsGradleExt() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.13.2", null)),
          settingsGradle(
            """
              gradle.ext {
                  jackson = '2.13.3'
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
    
              repositories {
                  mavenCentral()
              }
    
              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-databind:${gradle.jackson}"
              }
              """
          )
        );
    }

    @Test
    void doesNotDowngradeBuildscriptDependencyVersionInSettingsGradleExt() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.13.2", null)),
          settingsGradle(
            """
              gradle.ext {
                  jackson = '2.13.3'
              }
              """
          ),
          buildGradle(
            """
              buildscript {
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath "com.fasterxml.jackson.core:jackson-databind:${gradle.jackson}"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotDowngradeExtPropertyVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = "30.1.1-jre"
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion}"
              }
              """
          )
        );
    }

    @Test
    void upgradeAnnotationProcessors() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.mapstruct", "mapstruct*", "1.6.x", null)),
          buildGradle(
            //language=groovy
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.mapstruct:mapstruct:1.4.1.Final'
                  annotationProcessor 'org.mapstruct:mapstruct-processor:1.4.1.Final'
              }
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .doesNotContain("1.4.1.Final")
                .containsPattern("1.6.\\d+(.\\d+)?")
                .actual())
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "$springCloudVersion",
      "${springCloudVersion}",
      "${property('springCloudVersion')}",
      "${project.property('springCloudVersion')}",
      "${findProperty('springCloudVersion')}",
      "${project.findProperty('springCloudVersion')}",
      "${project.properties['springCloudVersion']}"
    })
    void upgradesSpringDependencyManagementPluginMavenBomVersionPropertyWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            //language=groovy
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              springCloudVersion=2021.0.8
              """,
            """
              springCloudVersion=2023.0.6
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "$springCloudVersion",
      "${springCloudVersion}",
      "${property(\"springCloudVersion\")}",
      "${project.property(\"springCloudVersion\")}",
      "${findProperty(\"springCloudVersion\")}",
      "${project.findProperty(\"springCloudVersion\")}"
    })
    void upgradesSpringDependencyManagementPluginMavenBomVersionPropertyWithKotlinDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val springCloudVersion: String by project

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:%s")
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              springCloudVersion=2021.0.8
              """,
            """
              springCloudVersion=2023.0.6
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
      ext.versions = [springCloud: '%s']                                 | ${versions.springCloud}
      ext.set('versions', [springCloud: '%s'])                           | ${rootProject.ext.versions.springCloud}
      def versions = [springCloud: '%s']                                 | ${versions.springCloud}
      ext.deps = [versions: [springCloud: '%s']]                         | ${deps.versions.springCloud}
      class Versions { static final String springCloud = '%s' }          | ${Versions.springCloud}
      """)
    void upgradesFieldOfSpringDependencyManagementPluginMavenBomVersionWithGroovyDSL(String declaration, String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s
              def springCloud = '2021.0.8'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(declaration.formatted("2021.0.8"), versionRef),
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s
              def springCloud = '2021.0.8'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(declaration.formatted("2023.0.6"), versionRef)
          )
        );
    }

    @Test
    void upgradesVariableOfSpringDependencyManagementPluginMavenBomButNotFieldOfTheSameNameWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              class Versions {
                  static final String springCloud = '2021.0.8'
              }
              ext.springCloud = '2021.0.8'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:${springCloud}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              class Versions {
                  static final String springCloud = '2021.0.8'
              }
              ext.springCloud = '2023.0.6'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:${springCloud}"
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesMapEntryOfDependencyVersionWithGroovyDSL() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              ext.versions = [guava: '29.0-jre']
              def guava = '29.0-jre'

              dependencies {
                  implementation "com.google.guava:guava:${versions.guava}"
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              ext.versions = [guava: '30.1.1-jre']
              def guava = '29.0-jre'

              dependencies {
                  implementation "com.google.guava:guava:${versions.guava}"
              }
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
      ext.guavaVersion = '%s'         | ${project.guavaVersion}
      ext.guavaVersion = '%s'         | ${project.rootProject.guavaVersion}
      ext.versions = [guava: '%s']    | ${rootProject.ext.versions.guava}
      """)
    void upgradesExtraPropertyReadThroughProjectWithGroovyDSL(String declaration, String versionRef) {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              %s

              dependencies {
                  implementation "com.google.guava:guava:%s"
              }
              """.formatted(declaration.formatted("29.0-jre"), versionRef),
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              %s

              dependencies {
                  implementation "com.google.guava:guava:%s"
              }
              """.formatted(declaration.formatted("30.1.1-jre"), versionRef)
          )
        );
    }

    @Test
    void upgradesGradlePropertyReadThroughProjectWithGroovyDSL() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation "com.google.guava:guava:${project.guavaVersion}"
              }
              """
          ),
          properties(
            """
              guavaVersion=29.0-jre
              """,
            """
              guavaVersion=30.1.1-jre
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "${rootProject.version}"})
    void doesNotUpgradeTheBuildsOwnVersionThroughDependencyWithGroovyDSL(String versionRef) {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation "com.google.guava:guava:%s"
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=29.0-jre
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "object Versions { const val springCloud = \"%s\" }",
      "class Versions { companion object { const val springCloud = \"%s\" } }"
    })
    void upgradesObjectPropertyOfSpringDependencyManagementPluginMavenBomVersionWithKotlinDSL(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s
              val springCloud = "2021.0.8"

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:${Versions.springCloud}")
                  }
              }
              """.formatted(declaration.formatted("2021.0.8")),
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s
              val springCloud = "2021.0.8"

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:${Versions.springCloud}")
                  }
              }
              """.formatted(declaration.formatted("2023.0.6"))
          )
        );
    }

    @Test
    void upgradesVariableDeclaredInMethodWithGroovyDSL() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              void addGuava() {
                  def guavaVersion = '29.0-jre'
                  dependencies {
                      implementation "com.google.guava:guava:$guavaVersion"
                  }
              }
              addGuava()
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              void addGuava() {
                  def guavaVersion = '30.1.1-jre'
                  dependencies {
                      implementation "com.google.guava:guava:$guavaVersion"
                  }
              }
              addGuava()
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "${rootProject.version}"})
    void doesNotUpgradeTheBuildsOwnVersionThroughSpringDependencyManagementPluginMavenBomWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=2021.0.8
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "${rootProject.version}"})
    void doesNotUpgradeTheBuildsOwnVersionThroughSpringDependencyManagementPluginMavenBomWithKotlinDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:%s")
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=2021.0.8
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesSpringDependencyManagementEntryWithLiteralVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency 'io.netty:netty-codec-http:4.1.136.Final'
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency 'io.netty:netty-codec-http:4.1.141.Final'
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesSpringDependencyManagementEntryWithLiteralVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.136.Final")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.141.Final")
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency \"io.netty:netty-codec-http:${nettyVersion}\"",
      "dependency group: 'io.netty', name: 'netty-codec-http', version: nettyVersion",
      "dependencySet(group: 'io.netty', version: nettyVersion) { entry 'netty-codec-http' }",
      "dependencySet(group: 'io.netty', version: \"${nettyVersion}\") { entry 'netty-codec-http' }",
      "dependencySet(\"io.netty:${nettyVersion}\") { entry 'netty-codec-http' }"
    })
    void upgradesVariableOfSpringDependencyManagementEntryWithGroovyDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.136.Final'

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry),
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.141.Final'

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "${nettyVersion}",
      "${property('nettyVersion')}",
      "${project.properties['nettyVersion']}"
    })
    void upgradesGradlePropertyOfSpringDependencyManagementEntryWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              nettyVersion=4.1.136.Final
              """,
            """
              nettyVersion=4.1.141.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesGradlePropertyOfSpringDependencyManagementEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion: String by project

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """
          ),
          properties(
            """
              nettyVersion=4.1.136.Final
              """,
            """
              nettyVersion=4.1.141.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "ext { nettyVersion = '%s' }",
      "ext.nettyVersion = '%s'",
      "ext['nettyVersion'] = '%s'",
      "ext { set('nettyVersion', '%s') }"
    })
    void upgradesExtraPropertyOfSpringDependencyManagementEntryWithGroovyDSL(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """.formatted(declaration.formatted("4.1.136.Final")),
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """.formatted(declaration.formatted("4.1.141.Final"))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "val nettyVersion by extra(\"%s\")",
      "extra[\"nettyVersion\"] = \"%s\"\nval nettyVersion: String by extra",
      "extra.set(\"nettyVersion\", \"%s\")\nval nettyVersion: String by extra"
    })
    void upgradesExtraPropertyOfSpringDependencyManagementEntryWithKotlinDSL(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """.formatted(declaration.formatted("4.1.136.Final")),
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """.formatted(declaration.formatted("4.1.141.Final"))
          )
        );
    }

    @Test
    void upgradesExtraPropertyReferencedByPropertyCallOfSpringDependencyManagementEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              extra["nettyVersion"] = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:${property("nettyVersion")}")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              extra["nettyVersion"] = "4.1.141.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:${property("nettyVersion")}")
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest.patch", "4.0.x"})
    void upgradesVariableOfSpringDependencyManagementEntriesFromItsValueWithGroovyDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", newVersion, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.0.36.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                      dependency "io.netty:netty-handler:${nettyVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.0.56.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                      dependency "io.netty:netty-handler:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest.patch", "4.0.x"})
    void upgradesVariableOfSpringDependencyManagementEntriesFromItsValueWithKotlinDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", newVersion, null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.0.36.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                      dependency("io.netty:netty-handler:$nettyVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.0.56.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                      dependency("io.netty:netty-handler:$nettyVersion")
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesGradlePropertyOfSpringDependencyManagementEntryFromItsValueWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """
          ),
          properties(
            """
              nettyVersion=4.0.36.Final
              """,
            """
              nettyVersion=4.0.56.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesGradlePropertyOfSpringDependencyManagementEntryFromItsValueWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion: String by project

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """
          ),
          properties(
            """
              nettyVersion=4.0.36.Final
              """,
            """
              nettyVersion=4.0.56.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency(\"io.netty:netty-codec-http:$nettyVersion\")",
      "dependency(\"io.netty:netty-codec-http:${nettyVersion}\")",
      "dependencySet(\"io.netty:$nettyVersion\") { entry(\"netty-codec-http\") }",
      "dependencySet(\"io.netty:${nettyVersion}\") { entry(\"netty-codec-http\") }"
    })
    void upgradesVariableOfSpringDependencyManagementEntryWithKotlinDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry),
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.141.Final"

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedBySpringDependencyManagementEntriesWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                      dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                      dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedBySpringDependencyManagementEntriesWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
                      dependency("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:2.21")
                      dependency("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedWithImportedBomWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  imports {
                      mavenBom "com.fasterxml.jackson:jackson-bom:${jacksonVersion}"
                  }
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  imports {
                      mavenBom "com.fasterxml.jackson:jackson-bom:${jacksonVersion}"
                  }
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedWithImportedBomWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  imports {
                      mavenBom("com.fasterxml.jackson:jackson-bom:$jacksonVersion")
                  }
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  imports {
                      mavenBom("com.fasterxml.jackson:jackson-bom:$jacksonVersion")
                  }
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:2.21")
                  }
              }
              """
          )
        );
    }

    @Test
    void pinsEntryKeepingItsExclusionsWhenAnotherEntryLacksTheNewVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.136.Final'

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:${nettyVersion}") {
                          exclude 'io.netty:netty-common'
                      }
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.136.Final'

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.141.Final") {
                          exclude 'io.netty:netty-common'
                      }
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void pinsEntryKeepingItsExclusionsWhenAnotherEntryLacksTheNewVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion") {
                          exclude("io.netty:netty-common")
                      }
                      dependency("com.example:no-such-artifact:$nettyVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.141.Final") {
                          exclude("io.netty:netty-common")
                      }
                      dependency("com.example:no-such-artifact:$nettyVersion")
                  }
              }
              """
          )
        );
    }

    @Disabled("A version given as a literal isn't upgraded again by a later recipe in the same run; a dependencies {} line on main stops the same way")
    @Test
    void pinnedEntryFollowsALaterUpgradeInTheSameRunWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.110.Final", null),
            new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.115.Final", null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.100.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.100.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:4.1.115.Final"
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByConfiguredDependencySetEntryWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependencySet("com.fasterxml.jackson.core:${jacksonVersion}") {
                          entry 'jackson-annotations'
                          entry('jackson-core') { exclude 'org.example:legacy' }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByConfiguredDependencySetEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependencySet("com.fasterxml.jackson.core:$jacksonVersion") {
                          entry("jackson-annotations")
                          entry("jackson-core") { exclude("org.example:legacy") }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByPlainDependencyAndSpringDependencyManagementEntryWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              ext.jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${project.jacksonVersion}"
                  }
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${project.jacksonVersion}"
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              ext.jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  }
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${project.jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByPlainDependencyAndSpringDependencyManagementEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
                  }
              }

              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:2.21")
                  }
              }

              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "$version", "${rootProject.version}"})
    void doesNotUpgradeSpringDependencyManagementEntryOfTheBuildsOwnVersionWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=4.1.100.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "$version", "${rootProject.version}"})
    void doesNotUpgradeSpringDependencyManagementEntryOfTheBuildsOwnVersionWithKotlinDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:%s")
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=4.1.100.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"4.1.141.Final", "4.1.139.Final"})
    void doesNotDowngradeVariableOfSpringDependencyManagementEntryWithGroovyDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", newVersion, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.141.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"4.1.141.Final", "4.1.139.Final"})
    void doesNotDowngradeVariableOfSpringDependencyManagementEntryWithKotlinDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", newVersion, null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.141.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency \"io.netty:netty-handler:${nettyVersion}\"",
      "dependency \"io.netty:netty-codec-http:${nettyVersion}-x\"",
      "dependency \"${nettyGroup}:netty-codec-http:${nettyVersion}\"",
      "dependency \"io.netty:netty-codec-http:4.1.${nettyPatch}\""
    })
    void doesNotChangeVariableOfUntargetedOrPartlyInterpolatedSpringDependencyManagementEntryWithGroovyDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyGroup = 'io.netty'
              def nettyVersion = '4.1.136.Final'
              def nettyPatch = '136.Final'

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency(\"io.netty:netty-handler:$nettyVersion\")",
      "dependency(\"io.netty:netty-codec-http:$nettyVersion-x\")",
      "dependency(\"$nettyGroup:netty-codec-http:$nettyVersion\")",
      "dependency(\"io.netty:netty-codec-http:4.1.$nettyPatch\")"
    })
    void doesNotChangeVariableOfUntargetedOrPartlyInterpolatedSpringDependencyManagementEntryWithKotlinDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyGroup = "io.netty"
              val nettyVersion = "4.1.136.Final"
              val nettyPatch = "136.Final"

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @Test
    void upgradesVariableSharedWithSpringDependencyManagementEntryOfAppliedScriptWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.jetbrains.kotlin", "*", "latest.patch", null)),
          buildGradle(
            """
              buildscript {
                  ext.kotlinVersion = '1.8.21'
                  repositories { mavenCentral() }
                  dependencies {
                      classpath "org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion"
                  }
              }
              plugins {
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'
              """,
            """
              buildscript {
                  ext.kotlinVersion = '1.8.22'
                  repositories { mavenCentral() }
                  dependencies {
                      classpath "org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion"
                  }
              }
              plugins {
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'
              """
          ),
          buildGradle(
            """
              dependencyManagement {
                  dependencies {
                      dependency "org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion"
                  }
              }
              """,
            spec -> spec.path("dependencies.gradle")
          )
        );
    }

    @Test
    void upgradesGradlePropertySharedWithSpringDependencyManagementEntryOfScriptNoProjectAppliesWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null)),
          properties(
            """
              springBootVersion=3.0.12
              """,
            """
              springBootVersion=3.0.13
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              buildscript {
                  repositories { mavenCentral() }
                  dependencies {
                      classpath "org.springframework.boot:spring-boot-gradle-plugin:$springBootVersion"
                  }
              }
              """
          ),
          buildGradle(
            """
              dependencyManagement {
                  dependencies {
                      dependency "org.springframework.boot:spring-boot-starter:$springBootVersion"
                  }
              }
              """,
            spec -> spec.path("gradle/dependency-management.gradle")
          )
        );
    }

    @Test
    void keepsVariableOfSpringDependencyManagementEntryAlreadyOnTheNewestPatchWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("log4j", "*", "latest.patch", null)),
          properties("log4jVersion=1.2.17", spec -> spec.path("gradle.properties")),
          buildGradle(
            """
              dependencies {
                  implementation "log4j:apache-log4j-extras:1.2.17"
              }
              """,
            spec -> spec.path("a-deps.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              apply from: 'a-deps.gradle'
              dependencyManagement {
                  dependencies {
                      dependency "log4j:log4j:${log4jVersion}"
                      dependency "log4j:apache-log4j-extras:${log4jVersion}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.1.0.Final", "latest.release"})
    void leavesSpringDependencyManagementEntryOfSubprojectsBlockAloneWithGroovyDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("javax.validation", "validation-api", newVersion, null)),
          settingsGradle("include 'a'"),
          buildGradle(
            """
              plugins { id 'io.spring.dependency-management' version '1.1.7' apply false }
              ext.validationVersion = '2.0.1.Final'

              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'io.spring.dependency-management'
                  repositories { mavenCentral() }
                  dependencyManagement {
                      dependencies {
                          dependency "javax.validation:validation-api:${validationVersion}"
                          dependency "com.example.unpublished:private-api:${validationVersion}"
                      }
                  }
              }
              """
          ),
          buildGradle("", spec -> spec.path("a/build.gradle"))
        );
    }

    @Test
    void selectsFromManagedVersionForDeclarationWithoutVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "*", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.0.36.Final'

              dependencies {
                  implementation 'io.netty:netty-codec-http'
              }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                      dependency "io.netty:netty-handler:${nettyVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.0.56.Final'

              dependencies {
                  implementation 'io.netty:netty-codec-http'
              }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                      dependency "io.netty:netty-handler:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void selectsFromManagedVersionForDeclarationWithoutVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "*", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.0.36.Final"

              dependencies {
                  implementation("io.netty:netty-codec-http")
              }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                      dependency("io.netty:netty-handler:$nettyVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.0.56.Final"

              dependencies {
                  implementation("io.netty:netty-codec-http")
              }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                      dependency("io.netty:netty-handler:$nettyVersion")
                  }
              }
              """
          )
        );
    }

    @Test
    void selectsLiteralSpringDependencyManagementEntryFromItsOwnVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.4.13')
                  implementation 'org.springframework.security:spring-security-core'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.4.13')
                  implementation 'org.springframework.security:spring-security-core:5.4.11'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'org.springframework.security:spring-security-core:5.5.0'
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'org.springframework.security:spring-security-core:5.5.8'
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void selectsLiteralSpringDependencyManagementEntryFromItsOwnVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:2.4.13"))
                  implementation("org.springframework.security:spring-security-core")
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:2.4.13"))
                  implementation("org.springframework.security:spring-security-core:5.4.11")
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("org.springframework.security:spring-security-core:5.5.0")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("org.springframework.security:spring-security-core:5.5.8")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void upgradesLiteralSpringDependencyManagementEntryAnotherProjectResolvesAboveWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.17.3", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.4.0')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'com.fasterxml.jackson.core:jackson-databind:2.17.0'
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'com.fasterxml.jackson.core:jackson-databind:2.17.3'
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void upgradesLiteralSpringDependencyManagementEntryAnotherProjectResolvesAboveWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.17.3", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.4.0"))
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-databind:2.17.0")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-databind:2.17.3")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void updatesModelOfUpgradedDependencyAnotherProjectResolvesAboveWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.17.3", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.4.0')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.17.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.17.3'
              }
              """,
            spec -> spec.path("b/build.gradle").afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration implementation = maybeGp.get().getConfiguration("implementation");
                assertThat(implementation).isNotNull();
                assertThat(implementation.getRequested())
                  .as("b's model should follow its upgraded declaration")
                  .anySatisfy(dep -> {
                      assertThat(dep.getArtifactId()).isEqualTo("jackson-databind");
                      assertThat(dep.getVersion()).isEqualTo("2.17.3");
                  });
            })
          )
        );
    }

    @Test
    void updatesModelOfPinnedDependencyMatchedAlongsideAnotherWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "*", "2.17.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.0')
                  implementation 'com.fasterxml.jackson.core:jackson-annotations'
                  implementation 'com.fasterxml.jackson.core:jackson-core:2.17.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.0')
                  implementation 'com.fasterxml.jackson.core:jackson-annotations:2.17.3'
                  implementation 'com.fasterxml.jackson.core:jackson-core:2.17.3'
              }
              """,
            spec -> spec.afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration implementation = maybeGp.get().getConfiguration("implementation");
                assertThat(implementation).isNotNull();
                assertThat(implementation.getRequested())
                  .as("the model should follow the version the declaration was pinned to")
                  .anySatisfy(dep -> {
                      assertThat(dep.getArtifactId()).isEqualTo("jackson-annotations");
                      assertThat(dep.getVersion()).isEqualTo("2.17.3");
                  });
            })
          )
        );
    }

    @Test
    void selectsPatchOfPlatformManagedVersionForDependencyWithoutVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "latest.patch", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.0')
                  implementation 'com.fasterxml.jackson.core:jackson-annotations'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.0')
                  implementation 'com.fasterxml.jackson.core:jackson-annotations:2.17.3'
              }
              """,
            spec -> spec.afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration implementation = maybeGp.get().getConfiguration("implementation");
                assertThat(implementation).isNotNull();
                assertThat(implementation.getRequested())
                  .as("the model should stay on the patch line the platform manages")
                  .anySatisfy(dep -> {
                      assertThat(dep.getArtifactId()).isEqualTo("jackson-annotations");
                      assertThat(dep.getVersion()).isEqualTo("2.17.3");
                  });
            })
          )
        );
    }

    @Test
    void ignoresPartlyInterpolatedSpringDependencyManagementEntryOfAnotherProjectWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              def securityPatch = '0'
              dependencyManagement {
                  dependencies {
                      dependency "org.springframework.security:spring-security-core:5.4.${securityPatch}"
                  }
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'org.springframework.security:spring-security-core:5.5.0'
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'org.springframework.security:spring-security-core:5.5.8'
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void ignoresPartlyInterpolatedSpringDependencyManagementEntryOfAnotherProjectWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              val securityPatch = "0"
              dependencyManagement {
                  dependencies {
                      dependency("org.springframework.security:spring-security-core:5.4.$securityPatch")
                  }
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("org.springframework.security:spring-security-core:5.5.0")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("org.springframework.security:spring-security-core:5.5.8")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void doesNotDowngradeSpringDependencyManagementEntryGivenALiteralVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "latest.patch", null)),
          properties("springSecurityVersion=5.5.8", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.security:spring-security-core:5.4.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.security:spring-security-core:5.4.11'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency "org.springframework.security:spring-security-core:${springSecurityVersion}"
                      dependency "org.springframework.security:spring-security-web:${springSecurityVersion}"
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void doesNotDowngradeSpringDependencyManagementEntryGivenALiteralVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.security", "*", "latest.patch", null)),
          properties("springSecurityVersion=5.5.8", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("org.springframework.security:spring-security-core:5.4.0")
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("org.springframework.security:spring-security-core:5.4.11")
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              val springSecurityVersion: String by project

              dependencyManagement {
                  dependencies {
                      dependency("org.springframework.security:spring-security-core:$springSecurityVersion")
                      dependency("org.springframework.security:spring-security-web:$springSecurityVersion")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void detachesSpringDependencyManagementEntryWhoseVariableASubprojectsBlockEntrySharesWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          properties("jacksonVersion=2.17.3", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a'"),
          buildGradle(
            """
              plugins { id 'io.spring.dependency-management' version '1.1.7' apply false }
              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'io.spring.dependency-management'
                  repositories { mavenCentral() }
                  dependencyManagement {
                      dependencies {
                          dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                      }
                  }
              }
              """
          ),
          buildGradle(
            """
              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  }
              }
              """,
            """
              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  }
              }
              """,
            spec -> spec.path("a/build.gradle")
          )
        );
    }

    @Test
    void upgradesStrictlyVersionConstraintInClosure() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.google.guava:guava:29.0-jre') {
                      version { strictly('29.0-jre') }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.google.guava:guava:30.1.1-jre') {
                      version { strictly('30.1.1-jre') }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesRequireAndPreferVersionConstraintsInClosure() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.google.guava:guava:29.0-jre') {
                      version {
                          require('29.0-jre')
                          prefer('29.0-jre')
                      }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.google.guava:guava:30.1.1-jre') {
                      version {
                          require('30.1.1-jre')
                          prefer('30.1.1-jre')
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyVersionConstraintInClosureWithMultiComponentNotation() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation(group: 'com.google.guava', name: 'guava', version: '29.0-jre') {
                      version { strictly('29.0-jre') }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation(group: 'com.google.guava', name: 'guava', version: '30.1.1-jre') {
                      version { strictly('30.1.1-jre') }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyVersionConstraintInKotlinClosure() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.google.guava:guava:29.0-jre") {
                      version { strictly("29.0-jre") }
                  }
              }
              """,
            """
              plugins {
                  `java-library`
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.google.guava:guava:30.1.1-jre") {
                      version { strictly("30.1.1-jre") }
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotTouchConstraintsOnUnrelatedDependencies() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.google.guava:guava:29.0-jre')
                  implementation('org.openrewrite:rewrite-core:8.0.0') {
                      version { strictly('8.0.0') }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.google.guava:guava:30.1.1-jre')
                  implementation('org.openrewrite:rewrite-core:8.0.0') {
                      version { strictly('8.0.0') }
                  }
              }
              """
          )
        );
    }

    @Test
    void springBoot3xBomDepManagementLatestPatch() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.0'
              }
              repositories {
                  mavenCentral()
              }
              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.boot:spring-boot-dependencies:3.1.0"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.0'
              }
              repositories {
                  mavenCentral()
              }
              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.boot:spring-boot-dependencies:3.1.12"
                  }
              }
              """
          )
        );
    }

    @Nested
    class OnGradle8 implements RewriteTest {

        // Spring Boot 2's Gradle plugin calls Configuration#getUploadTaskName, which Gradle 9 removed
        // Kotlin 1.7's Gradle plugin, the last to add kotlin-stdlib-jdk8, uses SelfResolvingDependency, which Gradle 9 removed
        @Override
        public void defaults(RecipeSpec spec) {
            spec.beforeRecipe(withToolingApi("8.14.5"))
              .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "30.x", "-jre"));
        }

        @Test
        void leavesVersionlessDependencyManagedByAnUpgradedPlatform() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "*", "2.7.18", null)),
              buildGradle(
                """
                  plugins {
                      id "java"
                      id "org.springframework.boot" version "2.6.15"
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation platform("org.springframework.boot:spring-boot-dependencies:2.6.15")
                      implementation "org.springframework.boot:spring-boot-starter-web"
                  }
                  """,
                """
                  plugins {
                      id "java"
                      id "org.springframework.boot" version "2.6.15"
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation platform("org.springframework.boot:spring-boot-dependencies:2.7.18")
                      implementation "org.springframework.boot:spring-boot-starter-web"
                  }
                  """
              )
            );
        }

        /**
         * Plugin-provided direct dependencies are upgraded by adding a direct dependency declaration.
         * Uses 'api' configuration because the Kotlin plugin exposes kotlin-stdlib-jdk8 as an API dependency.
         */
        @Test
        void groovyDslUpgradesPluginProvidedDirectDependency() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.jetbrains.kotlin", "kotlin-stdlib-jdk8", "1.9.0", null)),
              buildGradle(
                //language=groovy
                """
                  plugins {
                      id 'org.jetbrains.kotlin.jvm' version '1.7.21'
                  }
                  repositories { mavenCentral() }
                  """,
                //language=groovy
                """
                  plugins {
                      id 'org.jetbrains.kotlin.jvm' version '1.7.21'
                  }
                  repositories { mavenCentral() }

                  dependencies {
                      api "org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.0"
                  }
                  """
              )
            );
        }

        /**
         * Plugin-provided direct dependencies are upgraded by adding a direct dependency declaration (Kotlin DSL).
         * Uses 'api' configuration because the Kotlin plugin exposes kotlin-stdlib-jdk8 as an API dependency.
         */
        @Test
        void kotlinDslUpgradesPluginProvidedDirectDependency() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.jetbrains.kotlin", "kotlin-stdlib-jdk8", "1.9.0", null)),
              buildGradleKts(
                //language=kotlin
                """
                  plugins {
                      kotlin("jvm") version "1.7.21"
                  }
                  repositories { mavenCentral() }
                  """,
                //language=kotlin
                """
                  plugins {
                      kotlin("jvm") version "1.7.21"
                  }
                  repositories { mavenCentral() }

                  dependencies {
                      api("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.0")
                  }
                  """
              )
            );
        }

        /**
         * The Kotlin plugin resolves its own tooling, such as swift-export-embeddable, at the plugin's version.
         * That is no dependency of the project, so no declaration is added for it.
         */
        @Test
        void doesNotDeclarePluginToolingDependency() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.jetbrains.kotlin", "swift-export-embeddable", "2.3.x", null)),
              buildGradleKts(
                //language=kotlin
                """
                  plugins {
                      kotlin("jvm") version "2.2.21"
                  }
                  repositories { mavenCentral() }
                  """
              )
            );
        }

        /**
         * Transitive dependencies from plugins should not be upgraded by this recipe.
         * kotlin-stdlib is a transitive dependency of kotlin-stdlib-jdk8 which is added by the Kotlin plugin.
         */
        @Test
        void doesNotUpgradePluginProvidedTransitiveDependency() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("org.jetbrains.kotlin", "kotlin-stdlib", "1.9.0", null)),
              buildGradle(
                //language=groovy
                """
                  plugins {
                      id 'org.jetbrains.kotlin.jvm' version '1.7.21'
                  }
                  repositories { mavenCentral() }
                  """
              )
            );
        }
    }

    @Test
    void upgradesResolutionStrategyForce() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
              }
              configurations.all {
                  resolutionStrategy {
                      force 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.4'
              }
              configurations.all {
                  resolutionStrategy {
                      force 'com.fasterxml.jackson.core:jackson-databind:2.15.4'
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesResolutionStrategyForceKotlin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-databind:2.15.0")
              }
              configurations.all {
                  resolutionStrategy {
                      force("com.fasterxml.jackson.core:jackson-databind:2.15.0")
                  }
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-databind:2.15.4")
              }
              configurations.all {
                  resolutionStrategy {
                      force("com.fasterxml.jackson.core:jackson-databind:2.15.4")
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesEachDependencyUseVersionRule() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion('2.15.0')
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.4'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion('2.15.4')
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyConstraint() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-databind') {
                          version { strictly '2.15.0' }
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.4'
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-databind') {
                          version { strictly '2.15.4' }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictShorthandConstraint() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
                  constraints {
                      implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0!!'
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.4'
                  constraints {
                      implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.4!!'
                  }
              }
              """
          )
        );
    }

    @Test
    void keepsStrictShorthandOnDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0!!'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.4!!'
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyOnVersionlessDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-databind') {
                      version { strictly '2.15.0' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-databind') {
                      version { strictly '2.15.4' }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyOnVersionlessDeclarationKotlin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-databind") {
                      version { strictly("2.15.0") }
                  }
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-databind") {
                      version { strictly("2.15.4") }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesRequireOnVersionlessDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-databind') {
                      version { require '2.15.0' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-databind') {
                      version { require '2.15.4' }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesPreferOnVersionlessDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.4", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-databind') {
                      version { prefer '2.15.0' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-databind') {
                      version { prefer '2.15.4' }
                  }
              }
              """
          )
        );
    }

    @Test
    void updatesDependencyLockfile() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-handler", "4.1.142.Final", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'io.netty:netty-handler:4.1.130.Final'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'io.netty:netty-handler:4.1.142.Final'
              }
              """
          ),
          lockfile(
            """
              # This is a Gradle generated file for dependency locking.
              # Manual edits can break the build and are not advised.
              # This file is expected to be part of source control.
              io.netty:netty-buffer:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-codec:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-common:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-handler:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-resolver:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-transport-native-unix-common:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-transport:4.1.130.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              empty=annotationProcessor,testAnnotationProcessor
              """,
            """
              # This is a Gradle generated file for dependency locking.
              # Manual edits can break the build and are not advised.
              # This file is expected to be part of source control.
              io.netty:netty-buffer:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-codec:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-common:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-handler:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-resolver:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-transport-native-unix-common:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              io.netty:netty-transport:4.1.142.Final=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              empty=annotationProcessor,testAnnotationProcessor
              """
          )
        );
    }
}
