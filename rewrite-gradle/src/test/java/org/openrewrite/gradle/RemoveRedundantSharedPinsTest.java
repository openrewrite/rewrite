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
package org.openrewrite.gradle;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.gradle.plugins.UpgradePluginVersion;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.junit.jupiter.api.Assertions.fail;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.RemoveRedundantDependencyVersions.Comparator.GTE;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.java.Assertions.mavenProject;

@SuppressWarnings("GroovyAssignabilityCheck")
class RemoveRedundantSharedPinsTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new RemoveRedundantDependencyVersions(null, null, GTE));
    }

    @DocumentExample
    @Test
    void removesPinRedundantInAllSubprojects() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    @Test
    void keepsPinThatOneSubprojectNeeds() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.11.0'
              }
            """
          ))
        );
    }

    @Test
    void removesPinThatOneSubprojectDoesNotUse() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.slf4j:slf4j-api:2.0.13'
              }
            """
          ))
        );
    }

    @Test
    void keepsSharedPinNewerThanManagedVersion() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.18.0'
                          }
                      }
                  }
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    @Test
    void removesPinOfProjectBlock() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              project(':a') {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.11.0'
              }
            """
          ))
        );
    }

    @Test
    void removesSharedPinOfWholeGroup() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    @Test
    void keepsRestOfSharedBlock() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  group = 'com.example'
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  group = 'com.example'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    @Test
    void removesPinOfAllProjects() {
        rewriteRun(
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              allprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    @Test
    void removesSharedPinOnlyInNextCycleWhenSubprojectsUpgradePlatform() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("org.springframework.boot", "*", "3.3.3", null),
            new RemoveRedundantDependencyVersions(null, null, GTE)).expectedCyclesThatMakeChanges(2),
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.16.0'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.0.0')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.0.0')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    @Test
    void removesSharedPinThatUpgradeOfSpringBootPluginMakesRedundant() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradePluginVersion("org.springframework.boot", "3.3.3", null),
            new RemoveRedundantDependencyVersions(null, null, GTE)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.0.0' apply false
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }
              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'org.springframework.boot'
                  apply plugin: 'io.spring.dependency-management'
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'org.springframework' && details.requested.name in ['spring-web', 'spring-webmvc', 'spring-core']) {
                              details.useVersion '6.1.0'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.3.3' apply false
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }
              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'org.springframework.boot'
                  apply plugin: 'io.spring.dependency-management'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
            """
          ))
        );
    }

    @Test
    void removesSharedPinThatUpgradeOfBuildscriptClasspathMakesRedundant() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("org.springframework.boot", "*", "3.3.3", null),
            new RemoveRedundantDependencyVersions(null, null, GTE)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              buildscript {
                  repositories { mavenCentral() }
                  dependencies {
                      classpath 'org.springframework.boot:spring-boot-gradle-plugin:3.0.0'
                  }
              }
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }
              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'org.springframework.boot'
                  apply plugin: 'io.spring.dependency-management'
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'org.springframework' && details.requested.name in ['spring-web', 'spring-webmvc', 'spring-core']) {
                              details.useVersion '6.1.0'
                          }
                      }
                  }
              }
            """,
            """
              buildscript {
                  repositories { mavenCentral() }
                  dependencies {
                      classpath 'org.springframework.boot:spring-boot-gradle-plugin:3.3.3'
                  }
              }
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }
              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'org.springframework.boot'
                  apply plugin: 'io.spring.dependency-management'
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
            """
          ))
        );
    }

    @Test
    void removesSharedPinThatUpgradeOfSharedPlatformMakesRedundant() {
        rewriteRun(
          spec -> spec.executionContext(withoutMavenCentral()).recipes(
            new UpgradeDependencyVersion("org.springframework.boot", "*", "3.3.3", null),
            new RemoveRedundantDependencyVersions(null, null, GTE)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  apply plugin: 'java'
                  dependencies {
                      implementation platform('org.springframework.boot:spring-boot-dependencies:3.0.0')
                  }
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.16.0'
                          }
                      }
                  }
              }
            """,
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  apply plugin: 'java'
                  dependencies {
                      implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  }
              }
            """
          ),
          mavenProject("a", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )),
          mavenProject("b", buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          ))
        );
    }

    /**
     * The root project has no repositories, so what its {@code subprojects} block declares can't be downloaded for it.
     */
    private static ExecutionContext withoutMavenCentral() {
        return MavenExecutionContextView.view(new InMemoryExecutionContext(t -> fail("Failed to run recipe", t)))
          .setAddCentralRepository(false);
    }
}
