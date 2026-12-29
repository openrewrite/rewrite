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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

class ChangeManagedDependencyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec
          .beforeRecipe(withToolingApi())
          .recipe(new ChangeManagedDependency("javax.validation", "validation-api",
            "jakarta.validation", "jakarta.validation-api", "3.0.x", null));
    }

    @DocumentExample
    @Test
    void changeSpringDependencyManagementEntry() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  dependencies {
                      dependency 'javax.validation:validation-api:2.0.1.Final'
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  dependencies {
                      dependency 'jakarta.validation:jakarta.validation-api:3.0.2'
                  }
              }
              """
          )
        );
    }

    /**
     * jcache 2.9.3 depends on caffeine 2.9.3, which the entry held at 2.8.8 until it moved to jcache.
     */
    @Test
    void stopsManagingTheOldCoordinates() {
        rewriteRun(
          spec -> spec.recipe(new ChangeManagedDependency("com.github.ben-manes.caffeine", "caffeine",
            null, "jcache", "2.9.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  dependencies {
                      dependency 'com.github.ben-manes.caffeine:caffeine:2.8.8'
                  }
              }

              dependencies {
                  implementation 'com.github.ben-manes.caffeine:jcache:2.9.3'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  dependencies {
                      dependency 'com.github.ben-manes.caffeine:jcache:2.9.3'
                  }
              }

              dependencies {
                  implementation 'com.github.ben-manes.caffeine:jcache:2.9.3'
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                GradleProject gradleProject = cu.getMarkers().findFirst(GradleProject.class).orElseThrow();
                assertThat(requireNonNull(gradleProject.getSpringDependencyManagementPlugin()).getManagedVersions())
                  .containsEntry("com.github.ben-manes.caffeine:jcache", "2.9.3")
                  .doesNotContainKey("com.github.ben-manes.caffeine:caffeine");
                assertThat(requireNonNull(gradleProject.getConfiguration("compileClasspath"))
                  .findResolvedDependency("com.github.ben-manes.caffeine", "caffeine"))
                  .extracting(ResolvedDependency::getVersion)
                  .isEqualTo("2.9.3");
            })
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency \"javax.validation:validation-api:${validationVersion}\"",
      "dependency group: 'javax.validation', name: 'validation-api', version: validationVersion",
      "dependencySet(\"javax.validation:${validationVersion}\") { entry 'validation-api' }",
      "dependencySet(group: 'javax.validation', version: validationVersion) { entry 'validation-api' }"
    })
    void leavesEntryWithVersionVariableAlone(String entry) {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              def validationVersion = '2.0.1.Final'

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
    void leavesDependencySetWithPartlyInterpolatedVersionAlone() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              def patch = '1.Final'

              dependencyManagement {
                  dependencies {
                      dependencySet("javax.validation:2.0.${patch}") {
                          entry 'validation-api'
                      }
                  }
              }
              """
          )
        );
    }
}
