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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Issue;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

@Issue("https://github.com/openrewrite/rewrite/issues/8465")
class ChangeSpringManagedDependencyTest implements RewriteTest {

    private static final String BUILD = """
      plugins {
          id 'java-library'
          id 'io.spring.dependency-management' version '1.1.7'
      }

      repositories {
          mavenCentral()
      }

      dependencyManagement {
          imports {
              mavenBom 'org.springframework.boot:spring-boot-dependencies:2.6.1'
          }
      }

      dependencies {
          runtimeOnly %s
      }
      """;

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi());
    }

    @ParameterizedTest
    @CsvSource(value = {
      "'mysql:mysql-connector-java' | 'com.mysql:mysql-connector-j:8.0.33'",
      "group: 'mysql', name: 'mysql-connector-java' | group: 'com.mysql', name: 'mysql-connector-j', version: '8.0.33'"
    }, delimiter = '|', quoteCharacter = '"')
    void pinsVersionWhenNewCoordinatesAreUnmanaged(String before, String after) {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("mysql", "mysql-connector-java", "com.mysql", "mysql-connector-j", "8.0.x", null, null)),
          buildGradle(
            BUILD.formatted(before),
            BUILD.formatted(after),
            spec -> spec.afterRecipe(cu -> {
                GradleProject gradleProject = cu.getMarkers().findFirst(GradleProject.class).orElseThrow();
                assertRequestedVersion(gradleProject, "runtimeOnly", "8.0.33");
                assertRequestedVersion(gradleProject, "runtimeClasspath", "8.0.33");
            })
          )
        );
    }

    @Test
    void keepsVersionlessDeclarationWhenNewCoordinatesAreManaged() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("mysql", "mysql-connector-java", "org.postgresql", "postgresql", "42.7.3", null, null)),
          buildGradle(
            BUILD.formatted("'mysql:mysql-connector-java'"),
            BUILD.formatted("'org.postgresql:postgresql'")
          )
        );
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "0.x")
    void keepsOriginalCoordinatesWhenNoVersionCanBeSelected(String selector) {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("mysql", "mysql-connector-java", "com.mysql", "mysql-connector-j", selector, null, null)),
          buildGradle(BUILD.formatted("'mysql:mysql-connector-java'"))
        );
    }

    @Test
    void honorsOverrideWhenNewCoordinatesAreManaged() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("mysql", "mysql-connector-java", "org.postgresql", "postgresql", "42.7.3", null, true)),
          buildGradle(
            BUILD.formatted("'mysql:mysql-connector-java'"),
            BUILD.formatted("'org.postgresql:postgresql:42.7.3'")
          )
        );
    }

    @Test
    void keepsTargetVersionlessWhenAConsumingClasspathInheritsAGradleConstraint() {
        String buildWithConstraint = BUILD.replace("dependencies {", """
          dependencies {
              constraints {
                  implementation 'com.mysql:mysql-connector-j:8.0.32'
              }""");
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("mysql", "mysql-connector-java", "com.mysql", "mysql-connector-j", "8.0.x", null, null)),
          buildGradle(
            buildWithConstraint.formatted("'mysql:mysql-connector-java'"),
            buildWithConstraint.formatted("'com.mysql:mysql-connector-j'")
          )
        );
    }

    @Test
    void keepsTargetVersionlessWhenItsSpringManagementEntryMovesWithIt() {
        String buildWithManagement = BUILD.replace("    imports {", """
              dependencies {
                  dependency '%s'
              }
              imports {""");
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("mysql", "mysql-connector-java", "com.mysql", "mysql-connector-j", "8.0.x", null, null)),
          buildGradle(
            buildWithManagement.formatted("mysql:mysql-connector-java:8.0.30", "'mysql:mysql-connector-java'"),
            buildWithManagement.formatted("com.mysql:mysql-connector-j:8.0.33", "'com.mysql:mysql-connector-j'")
          )
        );
    }

    private static void assertRequestedVersion(GradleProject project, String configurationName, String version) {
        GradleDependencyConfiguration configuration = requireNonNull(project.getConfiguration(configurationName));
        assertThat(requireNonNull(configuration.findRequestedDependency("com.mysql", "mysql-connector-j")).getVersion())
          .isEqualTo(version);
    }
}
