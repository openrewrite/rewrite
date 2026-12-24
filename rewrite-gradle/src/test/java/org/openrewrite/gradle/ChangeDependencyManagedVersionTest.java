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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.Issue;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

/**
 * Whether {@link ChangeDependency} writes a version on a dependency that had none, by whether the new coordinates
 * resolve without one. The scenarios come from openrewrite/rewrite#10501. Spring Boot 2.6.1 manages Caffeine and its
 * jcache module, but not ClassGraph.
 */
@Issue("https://github.com/openrewrite/rewrite/issues/8465")
class ChangeDependencyManagedVersionTest implements RewriteTest {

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
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi());
    }

    @ParameterizedTest
    @CsvSource(value = {
      "'com.github.ben-manes.caffeine:caffeine' | 'io.github.classgraph:classgraph:4.6.32'",
      "group: 'com.github.ben-manes.caffeine', name: 'caffeine' | group: 'io.github.classgraph', name: 'classgraph', version: '4.6.32'"
    }, delimiter = '|', quoteCharacter = '"')
    void pinsVersionWhenNewCoordinatesAreUnmanaged(String before, String after) {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "io.github.classgraph", "classgraph", "4.6.x", null, null)),
          buildGradle(
            BUILD.formatted(before),
            BUILD.formatted(after),
            spec -> spec.afterRecipe(cu -> {
                GradleProject gradleProject = cu.getMarkers().findFirst(GradleProject.class).orElseThrow();
                assertRequestedVersion(gradleProject, "runtimeOnly", "4.6.32");
                assertRequestedVersion(gradleProject, "runtimeClasspath", "4.6.32");
                assertThat(requireNonNull(gradleProject.getConfiguration("runtimeClasspath"))
                  .findResolvedDependency("io.github.classgraph", "classgraph"))
                  .extracting(ResolvedDependency::getVersion)
                  .isEqualTo("4.6.32");
            })
          )
        );
    }

    @Test
    void keepsVersionlessDeclarationWhenNewCoordinatesAreManaged() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "com.github.ben-manes.caffeine", "jcache", "2.9.x", null, null)),
          buildGradle(
            BUILD.formatted("'com.github.ben-manes.caffeine:caffeine'"),
            BUILD.formatted("'com.github.ben-manes.caffeine:jcache'")
          )
        );
    }

    @Test
    void keepsOriginalCoordinatesWhenNoVersionCanBeSelected() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "io.github.classgraph", "classgraph", "0.x", null, null)),
          buildGradle(BUILD.formatted("'com.github.ben-manes.caffeine:caffeine'"))
        );
    }

    @Test
    void honorsOverrideWhenNewCoordinatesAreManaged() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "com.github.ben-manes.caffeine", "jcache", "2.9.x", null, true)),
          buildGradle(
            BUILD.formatted("'com.github.ben-manes.caffeine:caffeine'"),
            BUILD.formatted("'com.github.ben-manes.caffeine:jcache:2.9.3'")
          )
        );
    }

    @Test
    void keepsTargetVersionlessWhenAConsumingClasspathInheritsAGradleConstraint() {
        String buildWithConstraint = BUILD.replace("dependencies {", """
          dependencies {
              constraints {
                  implementation 'io.github.classgraph:classgraph:4.6.30'
              }""");
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "io.github.classgraph", "classgraph", "4.6.x", null, null)),
          buildGradle(
            buildWithConstraint.formatted("'com.github.ben-manes.caffeine:caffeine'"),
            buildWithConstraint.formatted("'io.github.classgraph:classgraph'")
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
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "io.github.classgraph", "classgraph", "4.6.x", null, null)),
          buildGradle(
            buildWithManagement.formatted("com.github.ben-manes.caffeine:caffeine:2.9.0", "'com.github.ben-manes.caffeine:caffeine'"),
            buildWithManagement.formatted("io.github.classgraph:classgraph:4.6.32", "'io.github.classgraph:classgraph'")
          )
        );
    }

    @Test
    void keepsTargetVersionlessWhenAPlatformManagesIt() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("com.github.ben-manes.caffeine", "jcache", "com.github.ben-manes.caffeine", "caffeine", "2.9.x", null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.7.18')
                  runtimeOnly 'com.github.ben-manes.caffeine:jcache'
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
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.7.18')
                  runtimeOnly 'com.github.ben-manes.caffeine:caffeine'
              }
              """
          )
        );
    }

    private static final String PLATFORM = "plugins { id 'java-platform' }\njavaPlatform { allowDependencies() }\n";
    private static final String LIBRARY = "plugins { id 'java-library' }\nrepositories { mavenCentral() }\n";
    private static final String CONSTRAINTS = """
      dependencies {
          constraints {
              api 'com.github.ben-manes.caffeine:caffeine:2.9.0'
              api 'org.apache.commons:commons-pool2:2.11.0'
          }
      }
      """;
    private static final String OLD_CONSTRAINT = "dependencies { constraints { api 'com.github.ben-manes.caffeine:caffeine:2.9.0' } }\n";
    private static final String BOM = "dependencies { api platform('org.springframework.boot:spring-boot-dependencies:2.7.18') }\n";

    private static final String APP = """
      plugins {
          id 'java'
      }

      repositories {
          mavenCentral()
      }

      dependencies {
          implementation %s
          implementation 'com.github.ben-manes.caffeine:caffeine'
      }
      """;

    private static Stream<Arguments> projectsThatDoNotManageTheNewCoordinates() {
        return Stream.of(
          Arguments.of("platform", PLATFORM + OLD_CONSTRAINT, "platform(project(':shared'))"),
          Arguments.of("library", LIBRARY + OLD_CONSTRAINT, "project(':shared')")
        );
    }

    @MethodSource("projectsThatDoNotManageTheNewCoordinates")
    @ParameterizedTest(name = "{0}")
    void pinsVersionThatNoOtherProjectManages(String description, String shared, String dependency) {
        String app = APP.formatted(dependency);
        rewriteRun(
          spec -> spec.recipe(changeToCommonsPool()),
          settingsGradle("include 'shared', 'app'"),
          buildGradle(shared, spec -> spec.path("shared/build.gradle")),
          buildGradle(
            app,
            app.replace("com.github.ben-manes.caffeine:caffeine", "org.apache.commons:commons-pool2:2.11.1"),
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    private static ChangeDependency changeToCommonsPool() {
        return new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "org.apache.commons", "commons-pool2", "2.11.x", null, null);
    }

    /**
     * Without the comparison to real Gradle: the marker of a project whose dependency another project gives a version
     * doesn't resolve it, since the resolver doesn't see what other projects declare.
     */
    @Nested
    class OtherProjectsGiveVersion implements RewriteTest {
        static Stream<Arguments> projectsThatManageTheNewCoordinates() {
            return Stream.of(
              Arguments.of("platform with constraints", PLATFORM + CONSTRAINTS, "platform(project(':shared'))"),
              Arguments.of("platform over a BOM", PLATFORM + "repositories { mavenCentral() }\n" + BOM, "platform(project(':shared'))"),
              Arguments.of("library exposing constraints", LIBRARY + CONSTRAINTS, "project(':shared')"),
              Arguments.of("library exposing a BOM", LIBRARY + BOM, "project(':shared')"),
              Arguments.of("library with test fixtures", LIBRARY.replace("' }", "'; id 'java-test-fixtures' }") + BOM, "project(':shared')"),
              Arguments.of("library declaring the dependency", LIBRARY + "dependencies { api 'org.apache.commons:commons-pool2:2.11.0' }\n", "project(':shared')")
            );
        }

        @MethodSource("projectsThatManageTheNewCoordinates")
        @ParameterizedTest(name = "{0}")
        void keepsVersionlessDeclarationThatAnotherProjectManages(String description, String shared, String dependency) {
            String app = APP.formatted(dependency);
            rewriteRun(
              spec -> spec.recipe(changeToCommonsPool()).beforeRecipe(withToolingApi()),
              settingsGradle("include 'shared', 'app'"),
              buildGradle(shared, spec -> spec.path("shared/build.gradle")),
              buildGradle(
                app,
                app.replace("com.github.ben-manes.caffeine:caffeine", "org.apache.commons:commons-pool2"),
                spec -> spec.path("app/build.gradle")
              )
            );
        }

        @Test
        void keepsVersionlessDeclarationWhenAnotherConfigurationRequestsThePlatform() {
            String app = APP.formatted("platform(project(':shared'))").replace("implementation 'com.github", "runtimeOnly 'com.github");
            rewriteRun(
              spec -> spec.recipe(changeToCommonsPool()).beforeRecipe(withToolingApi()),
              settingsGradle("include 'shared', 'app'"),
              buildGradle(PLATFORM + CONSTRAINTS, spec -> spec.path("shared/build.gradle")),
              buildGradle(
                app,
                app.replace("com.github.ben-manes.caffeine:caffeine", "org.apache.commons:commons-pool2"),
                spec -> spec.path("app/build.gradle")
              )
            );
        }

        @Test
        void keepsVersionlessDeclarationThatAProjectPassesOn() {
            String app = APP.formatted("project(':library')");
            rewriteRun(
              spec -> spec.recipe(changeToCommonsPool()).beforeRecipe(withToolingApi()),
              settingsGradle("include 'shared', 'library', 'app'"),
              buildGradle(PLATFORM + CONSTRAINTS, spec -> spec.path("shared/build.gradle")),
              buildGradle(LIBRARY + "dependencies { api platform(project(':shared')) }", spec -> spec.path("library/build.gradle")),
              buildGradle(
                app,
                app.replace("com.github.ben-manes.caffeine:caffeine", "org.apache.commons:commons-pool2"),
                spec -> spec.path("app/build.gradle")
              )
            );
        }

        @Test
        void keepsVersionlessDeclarationWhenTheProjectThatGivesTheVersionChangesToo() {
            String app = APP.formatted("project(':shared')");
            String library = LIBRARY + "dependencies { api '%s' }";
            rewriteRun(
              spec -> spec.recipe(changeToCommonsPool()).beforeRecipe(withToolingApi()),
              settingsGradle("include 'shared', 'app'"),
              buildGradle(
                library.formatted("com.github.ben-manes.caffeine:caffeine:2.9.0"),
                library.formatted("org.apache.commons:commons-pool2:2.11.1"),
                spec -> spec.path("shared/build.gradle")
              ),
              buildGradle(
                app,
                app.replace("com.github.ben-manes.caffeine:caffeine", "org.apache.commons:commons-pool2"),
                spec -> spec.path("app/build.gradle")
              )
            );
        }
    }

    private static void assertRequestedVersion(GradleProject project, String configurationName, String version) {
        GradleDependencyConfiguration configuration = requireNonNull(project.getConfiguration(configurationName));
        assertThat(requireNonNull(configuration.findRequestedDependency("io.github.classgraph", "classgraph")).getVersion())
          .isEqualTo(version);
    }
}
