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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.properties.PropertiesParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainTextParser;

import java.nio.file.Path;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.maven.MavenCentralMirrorExtension.withMavenCentralMirror;
import static org.openrewrite.properties.Assertions.properties;

class UpgradeDependencyVersionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
    }

    @DocumentExample
    @Test
    void caffeineCompileOnly() {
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
                compileOnly 'com.github.ben-manes.caffeine:caffeine:2.8.8'
                runtimeOnly ('com.github.ben-manes.caffeine:caffeine:2.8.8')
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
                compileOnly 'com.github.ben-manes.caffeine:caffeine:2.9.3'
                runtimeOnly ('com.github.ben-manes.caffeine:caffeine:2.9.3')
              }
              """,
            spec -> spec.afterRecipe(after -> {
                Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                assertThat(maybeGp).isPresent();
                GradleDependencyConfiguration compileClasspath = maybeGp.get().getConfiguration("compileClasspath");
                assertThat(compileClasspath).isNotNull();
                assertThat(compileClasspath.getRequested())
                  .as("GradleProject requested dependencies should have been updated with the new version of caffeine")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("com.github.ben-manes.caffeine");
                      assertThat(dep.getArtifactId()).isEqualTo("caffeine");
                      assertThat(dep.getVersion()).isEqualTo("2.9.3");
                  });
                assertThat(compileClasspath.getResolved())
                  .as("GradleProject resolved dependencies should have been updated with the new version of caffeine")
                  .anySatisfy(dep -> {
                      assertThat(dep.getGroupId()).isEqualTo("com.github.ben-manes.caffeine");
                      assertThat(dep.getArtifactId()).isEqualTo("caffeine");
                      assertThat(dep.getVersion()).isEqualTo("2.9.3");
                  });
            })
          )
        );
    }

    /**
     * The java-test-fixtures plugin makes a project depend on itself.
     */
    @Test
    void projectWithTestFixtures() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
                id 'java-test-fixtures'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                testImplementation 'com.github.ben-manes.caffeine:caffeine:2.6.2'
              }
              """,
            """
              plugins {
                id 'java-library'
                id 'java-test-fixtures'
              }

              repositories {
                mavenCentral()
              }

              dependencies {
                testImplementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              """
          )
        );
    }

    @Test
    void dependencyInsightFindsUpdatedTransitiveAfterUpgrade() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null),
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
                implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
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
                /*~~(- `com.github.ben-manes.caffeine:caffeine:2.9.3`
                - **`org.checkerframework:checker-qual:3.19.0`**)~~>*/implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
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
                  'com.github.ben-manes.caffeine:simulator:2.8.8',
                  'com.github.ben-manes.caffeine:caffeine:2.8.8')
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
                  'com.github.ben-manes.caffeine:simulator:2.8.8',
                  'com.github.ben-manes.caffeine:caffeine:2.9.3')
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
                implementation (group: "com.github.ben-manes.caffeine", name: "caffeine", version: '2.8.8')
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
                implementation (group: "com.github.ben-manes.caffeine", name: "caffeine", version: '2.9.3')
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
                  implementation("com.github.ben-manes.caffeine", "caffeine", "2.8.8")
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
                  implementation("com.github.ben-manes.caffeine", "caffeine", "2.9.3")
              }
              """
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
                implementation platform("com.github.ben-manes.caffeine:caffeine:2.8.8")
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
                implementation platform("com.github.ben-manes.caffeine:caffeine:2.9.3")
              }
              """
          )
        );
    }

    @Test
    void platformWithoutParenthesesAsParenthesizedArgument() {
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
                api (platform "com.github.ben-manes.caffeine:caffeine:2.8.8")
                implementation(platform "com.github.ben-manes.caffeine:caffeine:2.8.8")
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
                api (platform "com.github.ben-manes.caffeine:caffeine:2.9.3")
                implementation(platform "com.github.ben-manes.caffeine:caffeine:2.9.3")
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
    void matchesGlobs() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.*", "caff*", "2.9.x", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  caffeineVersion = "2.8.8"
              }

              def caffeineVersion2 = "2.8.8"
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.8")
                  implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: "2.8.8"
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                  implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: caffeineVersion2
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
                  caffeineVersion = "2.9.3"
              }

              def caffeineVersion2 = "2.9.3"
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.9.3")
                  implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: "2.9.3"
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                  implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: caffeineVersion2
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
                      implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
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
                      implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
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
                      implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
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
                      implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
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
        var caffeine = new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null);
        TreeVisitor<?, ExecutionContext> visitor = caffeine.getVisitor();

        SourceFile sourceFile = PlainTextParser.builder().build().parse("not a gradle file").findFirst().orElseThrow().withSourcePath(Path.of("not-a-gradle-file.txt"));
        assertThat(visitor.isAcceptable(sourceFile, new InMemoryExecutionContext())).isFalse();

        sourceFile = PropertiesParser.builder().build().parse("caffeineVersion=2.8.8").findFirst().orElseThrow();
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
                              implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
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
                              implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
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
          // Without Maven settings, which can bring repositories of their own
          spec -> spec.executionContext(withMavenCentralMirror(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }))),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                implementation "com.github.ben-manes.caffeine:caffeine:2.8.8"
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                /*~~(com.github.ben-manes.caffeine:caffeine failed. Unable to download metadata.)~~>*/implementation "com.github.ben-manes.caffeine:caffeine:2.8.8"
              }
              """
          )
        );
    }

    @Test
    void cannotDownloadMetaDataForOneNotationOfSeveralInOneCall() {
        rewriteRun(
          // Without Maven settings, which can bring repositories of their own
          spec -> spec.executionContext(withMavenCentralMirror(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }))),
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                implementation "commons-lang:commons-lang:2.6", "com.github.ben-manes.caffeine:caffeine:2.8.8"
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              dependencies {
                /*~~(com.github.ben-manes.caffeine:caffeine failed. Unable to download metadata.)~~>*/implementation "commons-lang:commons-lang:2.6", "com.github.ben-manes.caffeine:caffeine:2.8.8"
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
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.8")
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
                  implementation("com.github.ben-manes.caffeine:caffeine:2.9.3")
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
                  implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = "2.8.8")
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
                  implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = "2.9.3")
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
                compileOnly 'com.github.ben-manes.caffeine:caffeine:2.8.8'
                runtimeOnly ('com.github.ben-manes.caffeine:caffeine:2.8.8')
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
                compileOnly 'com.github.ben-manes.caffeine:caffeine:2.9.3'
                runtimeOnly ('com.github.ben-manes.caffeine:caffeine:2.9.3')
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
                  implementation "com.github.ben-manes.caffeine:caffeine:%s"
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=2.8.8
              """,
            spec -> spec.path("gradle.properties")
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
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.6.1')
                  implementation 'com.github.ben-manes.caffeine:caffeine'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.6.1')
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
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
                      assertThat(dep.getArtifactId()).isEqualTo("caffeine");
                      assertThat(dep.getVersion()).isEqualTo("2.9.3");
                  });
            })
          )
        );
    }

    @Nested
    class OnGradle8 implements RewriteTest {

        // Spring Boot 2's Gradle plugin calls Configuration#getUploadTaskName, which Gradle 9 removed
        // Kotlin 1.7's Gradle plugin, the last to add kotlin-stdlib-jdk8, uses SelfResolvingDependency, which Gradle 9 removed
        @Override
        public void defaults(RecipeSpec spec) {
            spec.afterRecipe(matchesRealGradle());
            spec.beforeRecipe(withToolingApi("8.14.5"))
              .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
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
    void upgradesStrictShorthandConstraint() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
                  constraints {
                      implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8!!'
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
                  constraints {
                      implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3!!'
                  }
              }
              """
          )
        );
    }

    @Test
    void keepsStrictShorthandOnDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8!!'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3!!'
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyOnVersionlessDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { strictly '2.8.8' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { strictly '2.9.3' }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesStrictlyOnVersionlessDeclarationKotlin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine") {
                      version { strictly("2.8.8") }
                  }
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine") {
                      version { strictly("2.9.3") }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesRequireOnVersionlessDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { require '2.8.8' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { require '2.9.3' }
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesPreferOnVersionlessDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { prefer '2.8.8' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { prefer '2.9.3' }
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"strictly '[2.8, 2.9['", "strictly '[2.8, 2.9['; prefer '2.8.8'", "prefer '2.8.+'"})
    void leavesRangeInVersionBlockAlone(String version) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { %s }
                  }
              }
              """.formatted(version)
          )
        );
    }

    @Test
    void latestPatchOfVersionBlock() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { prefer '2.8.0' }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine') {
                      version { prefer '2.8.8' }
                  }
              }
              """
          )
        );
    }

    @Test
    void versionVariableSetFromGradlePropertyByName() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          properties(
            "caffeineBase=2.8.8",
            "caffeineBase=2.9.3",
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              ext { caffeineVersion = caffeineBase }
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """
          )
        );
    }

    @Test
    void latestPatchOfReleaseTrain() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "latest.patch", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.cloud:spring-cloud-dependencies:Hoxton.SR9')
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.cloud:spring-cloud-dependencies:Hoxton.SR12')
              }
              """
          )
        );
    }

    @Test
    void upgradesResolutionStrategyForce() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              }
              configurations.all {
                  resolutionStrategy {
                      force 'com.github.ben-manes.caffeine:caffeine:2.8.8'
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              configurations.all {
                  resolutionStrategy {
                      force 'com.github.ben-manes.caffeine:caffeine:2.9.3'
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesResolutionStrategyForceKotlin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.8")
              }
              configurations.all {
                  resolutionStrategy {
                      force("com.github.ben-manes.caffeine:caffeine:2.8.8")
                  }
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.9.3")
              }
              configurations.all {
                  resolutionStrategy {
                      force("com.github.ben-manes.caffeine:caffeine:2.9.3")
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesEachDependencyUseVersionRule() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.github.ben-manes.caffeine' && details.requested.name == 'caffeine') {
                          details.useVersion('2.8.8')
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.github.ben-manes.caffeine' && details.requested.name == 'caffeine') {
                          details.useVersion('2.9.3')
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void forcedVersionThatDiffersFromTheRequestedOne() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.0'
              }
              configurations.all {
                  resolutionStrategy.force 'com.github.ben-manes.caffeine:caffeine:2.8.8', 'org.slf4j:slf4j-api:1.7.30'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              configurations.all {
                  resolutionStrategy.force 'com.github.ben-manes.caffeine:caffeine:2.9.3', 'org.slf4j:slf4j-api:1.7.30'
              }
              """
          )
        );
    }

    @Test
    void leavesNewerForcedVersionAlone() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              }
              configurations.all {
                  resolutionStrategy.force 'com.github.ben-manes.caffeine:caffeine:3.0.0', 'org.slf4j:slf4j-api:1.7.30'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              configurations.all {
                  resolutionStrategy.force 'com.github.ben-manes.caffeine:caffeine:3.0.0', 'org.slf4j:slf4j-api:1.7.30'
              }
              """
          )
        );
    }

    @Test
    void upgradesRuleForWholeGroup() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.dropwizard.metrics", "*", "4.2.9", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-jvm:4.2.0'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'io.dropwizard.metrics') {
                          details.useVersion '4.2.1'
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-jvm:4.2.9'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'io.dropwizard.metrics') {
                          details.useVersion '4.2.9'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void leavesRuleForWholeGroupWhenOnlyPartOfItMoves() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.dropwizard.metrics", "metrics-jvm", "4.2.9", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-jvm:4.2.0'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'io.dropwizard.metrics') {
                          details.useVersion '4.2.1'
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-jvm:4.2.9'
              }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'io.dropwizard.metrics') {
                          details.useVersion '4.2.1'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void forcedVersionFromVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              def caffeineVersion = '2.8.8'
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
              }
              configurations.all {
                  resolutionStrategy.force "com.github.ben-manes.caffeine:caffeine:$caffeineVersion", 'org.slf4j:slf4j-api:1.7.30'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              def caffeineVersion = '2.9.3'
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
              }
              configurations.all {
                  resolutionStrategy.force "com.github.ben-manes.caffeine:caffeine:$caffeineVersion", 'org.slf4j:slf4j-api:1.7.30'
              }
              """
          )
        );
    }
}
