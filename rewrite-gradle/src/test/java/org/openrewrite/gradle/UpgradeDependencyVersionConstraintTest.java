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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.notComparedWithRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;

class UpgradeDependencyVersionConstraintTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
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
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation 'org.yaml:snakeyaml:1.29'
                  }
                  implementation 'org.yaml:snakeyaml'
              }
              """
          )
        );
    }

    @Test
    void constraintOnVersionlessDependency() {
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
              """,
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation("com.google.guava:guava:29.0-jre")
                  }
                  implementation("com.google.guava:guava")
              }
              """
          )
        );
    }

    @Test
    void constraintInJavaPlatform() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          buildGradle(
            """
              plugins {
                  id 'java-platform'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      api 'com.google.guava:guava:28.0-jre'
                      api 'org.apache.commons:commons-lang3:3.12.0'
                  }
              }
              """,
            """
              plugins {
                  id 'java-platform'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      api 'com.google.guava:guava:29.0-jre'
                      api 'org.apache.commons:commons-lang3:3.12.0'
                  }
              }
              """
          )
        );
    }

    @Test
    void constraintInPlatformWithoutRepositories() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre"))
            .beforeRecipe(notComparedWithRealGradle("A project's marker doesn't follow upgrades in the projects it depends on")),
          settingsGradle(
            """
              include 'platform', 'app'
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'java-platform'
              }

              dependencies {
                  constraints {
                      api 'com.google.guava:guava:28.0-jre'
                  }
              }
              """,
            """
              plugins {
                  id 'java-platform'
              }

              dependencies {
                  constraints {
                      api 'com.google.guava:guava:29.0-jre'
                  }
              }
              """,
            spec -> spec.path("platform/build.gradle")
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
                  implementation platform(project(':platform'))
                  implementation 'com.google.guava:guava'
              }
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void constraintInJavaPlatformWithVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          buildGradle(
            """
              plugins {
                  id 'java-platform'
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = '28.0-jre'
              }

              dependencies {
                  constraints {
                      api "com.google.guava:guava:$guavaVersion"
                  }
              }
              """,
            """
              plugins {
                  id 'java-platform'
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = '29.0-jre'
              }

              dependencies {
                  constraints {
                      api "com.google.guava:guava:$guavaVersion"
                  }
              }
              """
          )
        );
    }

    @Test
    void strictConstraint() {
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
                      implementation('com.google.guava:guava') {
                          version {
                              strictly '28.0-jre'
                          }
                      }
                  }
                  implementation 'com.google.guava:guava'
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
                  constraints {
                      implementation('com.google.guava:guava') {
                          version {
                              strictly '29.0-jre'
                          }
                      }
                  }
                  implementation 'com.google.guava:guava'
              }
              """
          )
        );
    }

    @Test
    void constraintWithVersionInGradleProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          properties(
            """
              guavaVersion=28.0-jre
              """,
            """
              guavaVersion=29.0-jre
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'java-platform'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      api "com.google.guava:guava:$guavaVersion"
                  }
              }
              """
          )
        );
    }

    @Test
    void constraintInKotlinDsl() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          buildGradleKts(
            """
              plugins {
                  `java-library`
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
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation("com.google.guava:guava:29.0-jre")
                  }
                  implementation("com.google.guava:guava")
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "strictly '[28.0-jre, 29.0-jre['",
      "strictly '[28.0-jre, 29.0-jre['; prefer '28.0-jre'",
      "strictly guavaVersion"
    })
    void constraintWithoutSingleLiteralVersion(String version) {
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

              def guavaVersion = '28.0-jre'

              dependencies {
                  constraints {
                      implementation('com.google.guava:guava') {
                          version { %s }
                      }
                  }
                  implementation 'com.google.guava:guava'
              }
              """.formatted(version)
          )
        );
    }

    @Test
    void constraintAlreadyNewer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          buildGradle(
            """
              plugins {
                  id 'java-platform'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      api 'com.google.guava:guava:30.0-jre'
                      api 'org.apache.commons:commons-lang3:3.12.0'
                  }
              }
              """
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
                  implementation('com.github.ben-manes.caffeine:caffeine:2.8.8') {
                      version { strictly('2.8.8') }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation('com.github.ben-manes.caffeine:caffeine:2.9.3') {
                      version { strictly('2.9.3') }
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
                  implementation('com.github.ben-manes.caffeine:caffeine:2.8.8') {
                      version {
                          require('2.8.8')
                          prefer('2.8.8')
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
                  implementation('com.github.ben-manes.caffeine:caffeine:2.9.3') {
                      version {
                          require('2.9.3')
                          prefer('2.9.3')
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
                  implementation(group: 'com.github.ben-manes.caffeine', name: 'caffeine', version: '2.8.8') {
                      version { strictly('2.8.8') }
                  }
              }
              """,
            """
              plugins {
                id 'java-library'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation(group: 'com.github.ben-manes.caffeine', name: 'caffeine', version: '2.9.3') {
                      version { strictly('2.9.3') }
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
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.8") {
                      version { strictly("2.8.8") }
                  }
              }
              """,
            """
              plugins {
                  `java-library`
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.9.3") {
                      version { strictly("2.9.3") }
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
                  implementation('com.github.ben-manes.caffeine:caffeine:2.8.8')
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
                  implementation('com.github.ben-manes.caffeine:caffeine:2.9.3')
                  implementation('org.openrewrite:rewrite-core:8.0.0') {
                      version { strictly('8.0.0') }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/10617")
    @Test
    void lowerConstraintDoesNotHoldBackTransitiveVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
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
                      implementation('org.checkerframework:checker-qual:3.10.0')
                  }

                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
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
                  constraints {
                      implementation('org.checkerframework:checker-qual:3.10.0')
                  }

                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              """,
            spec -> spec.afterRecipe(after -> {
                GradleDependencyConfiguration runtimeClasspath = after.getMarkers().findFirst(GradleProject.class)
                  .map(gp -> gp.getConfiguration("runtimeClasspath"))
                  .orElseThrow();
                // A constraint is a lower bound, so caffeine 2.9.3 brings checker-qual to 3.19.0, as in Gradle
                assertThat(runtimeClasspath.findResolvedDependency("org.checkerframework", "checker-qual"))
                  .extracting(ResolvedDependency::getVersion)
                  .isEqualTo("3.19.0");
            })
          )
        );
    }

    @Test
    void declaredConstraintStillAppliesAfterReResolution() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null)),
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
                      implementation('org.checkerframework:checker-qual:3.21.0')
                  }

                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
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
                  constraints {
                      implementation('org.checkerframework:checker-qual:3.21.0')
                  }

                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              """,
            spec -> spec.afterRecipe(after -> {
                GradleDependencyConfiguration runtimeClasspath = after.getMarkers().findFirst(GradleProject.class)
                  .map(gp -> gp.getConfiguration("runtimeClasspath"))
                  .orElseThrow();
                // Caffeine 2.9.3 asks for checker-qual 3.19.0, and the constraint raises it
                assertThat(runtimeClasspath.findResolvedDependency("org.checkerframework", "checker-qual"))
                  .extracting(ResolvedDependency::getVersion)
                  .isEqualTo("3.21.0");
            })
          )
        );
    }

    @Test
    void projectUsingAPlatformProject() {
        rewriteRun(
          settingsGradle(
            """
              rootProject.name = 'r'
              include 'platform', 'app'
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'java-platform'
              }
              """,
            spec -> spec.path("platform/build.gradle")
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
                  implementation platform(project(':platform'))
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
                  implementation platform(project(':platform'))
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              }
              """,
            spec -> spec.path("app/build.gradle").afterRecipe(after -> assertThat(after.getMarkers().findFirst(GradleProject.class))
              .hasValueSatisfying(project -> assertThat(project.getConfiguration("compileClasspath").getExceptionType()).isNull()))
          )
        );
    }
}
