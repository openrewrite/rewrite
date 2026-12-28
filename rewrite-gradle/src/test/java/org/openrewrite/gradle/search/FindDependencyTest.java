/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.gradle.search;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.maven.table.DependenciesDeclared;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

class FindDependencyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
    }

    @DocumentExample
    @Test
    void findDependency() {
        rewriteRun(
          spec -> spec.recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", null, null)),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:latest.release"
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
                  /*~~>*/api "org.openrewrite:rewrite-core:latest.release"
              }
              """
          )
        );
    }

    @Test
    void findDependencyKotlin() {
        rewriteRun(spec -> spec
            .beforeRecipe(withToolingApi())
            .recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", null, null)),
          buildGradleKts(
            //language=gradle
            """
              plugins {
                  `java-library`
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api("org.openrewrite:rewrite-core:latest.release")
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
                  /*~~>*/api("org.openrewrite:rewrite-core:latest.release")
              }
              """
          )
        );
    }

    @Test
    void findDependencyByGlob() {
        rewriteRun(
          spec -> spec.recipe(new FindDependency("org.*", "*", "", null, null)),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api 'org.openrewrite:rewrite-core:latest.release'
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
                  /*~~>*/api 'org.openrewrite:rewrite-core:latest.release'
              }
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/895")
    @Nested
    class WithInterpolatedVersion {
        @Test
        void withCurly() {
            rewriteRun(
              spec -> spec.recipe(new FindDependency("org.*", "rewrite-core", "api", null, null)),
              buildGradle(
                //language=gradle
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }

                  ext {
                      someVersion = 'latest.release'
                      otherVersion = 'latest.integration'
                  }

                  dependencies {
                      api "org.openrewrite:rewrite-core:${someVersion}"
                      api "org.openrewrite.internal:rewrite-core:${otherVersion}"
                      api "org.openrewrite.internal:rewrite-core:latest.${release}"
                      api "org.openrewrite:rewrite-core:${someVersion}${otherVersion}"
                      api "org.openrewrite:rewrite-java:${someVersion}"
                      implementation "org.openrewrite:rewrite-core:${someVersion}"
                      api "de.openrewrite:rewrite-core:${someVersion}"
                      implementation "de.openrewrite:rewrite-core:${someVersion}"
                  }
                  """,
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }

                  ext {
                      someVersion = 'latest.release'
                      otherVersion = 'latest.integration'
                  }

                  dependencies {
                      /*~~>*/api "org.openrewrite:rewrite-core:${someVersion}"
                      /*~~>*/api "org.openrewrite.internal:rewrite-core:${otherVersion}"
                      /*~~>*/api "org.openrewrite.internal:rewrite-core:latest.${release}"
                      /*~~>*/api "org.openrewrite:rewrite-core:${someVersion}${otherVersion}"
                      api "org.openrewrite:rewrite-java:${someVersion}"
                      implementation "org.openrewrite:rewrite-core:${someVersion}"
                      api "de.openrewrite:rewrite-core:${someVersion}"
                      implementation "de.openrewrite:rewrite-core:${someVersion}"
                  }
                  """
              )
            );
        }

        @Test
        void dontMigrate() {
            rewriteRun(
              spec -> spec.recipe(new FindDependency("org.*", "rewrite-core", "api", null, null)),
              buildGradle(
                //language=gradle
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }

                  ext {
                      someVersion = 'latest.release'
                      otherVersion = 'integration'
                  }

                  dependencies {
                      api "org.openrewrite:${otherVersion}:${someVersion}"
                  }
                  """
              )
            );
        }

    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5599")
    @Test
    void ignoreConstraints() {
        rewriteRun(
          spec -> spec.recipe(new FindDependency("com.fasterxml.jackson.core", "jackson-databind", "implementation", null, null)),
          buildGradle(
            //language=gradle
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-databind:2.12.7.1')
                  }
              }
              """
          ));
    }

    @Test
    void findDependencyByVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()).recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", "8.28.0", null)),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:8.28.0"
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
                  /*~~>*/api "org.openrewrite:rewrite-core:8.28.0"
              }
              """
          )
        );
    }

    @Test
    void findDependencyByVersionRange() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()).recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", "^8", null)),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:8.28.0"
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
                  /*~~>*/api "org.openrewrite:rewrite-core:8.28.0"
              }
              """
          )
        );
    }

    @Test
    void findDependencyWrongVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()).recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", "7.0.0", null)),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:8.28.0"
              }
              """
          )
        );
    }

    @Test
    void findDependencyByVersionPattern() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()).recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", "8.28.0", "-jre")),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:8.28.0-jre"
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
                  /*~~>*/api "org.openrewrite:rewrite-core:8.28.0-jre"
              }
              """
          )
        );
    }

    @Test
    void findDependencyByVersionPatternNoMatch() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()).recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", "8.28.0", "-android")),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:8.28.0-jre"
              }
              """
          )
        );
    }

    @Test
    void emitsDataTableRow() {
        rewriteRun(
          spec -> spec.recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", null, null))
            .dataTable(DependenciesDeclared.Row.class, rows -> {
                assertThat(rows).hasSize(1);
                DependenciesDeclared.Row row = rows.get(0);
                assertThat(row.getGroupId()).isEqualTo("org.openrewrite");
                assertThat(row.getArtifactId()).isEqualTo("rewrite-core");
                assertThat(row.getScope()).isEqualTo("api");
                assertThat(row.getDatedSnapshotVersion()).isNull();
            }),
          buildGradle(
            //language=gradle
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api "org.openrewrite:rewrite-core:latest.release"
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
                  /*~~>*/api "org.openrewrite:rewrite-core:latest.release"
              }
              """
          )
        );
    }

    @Test
    void emitsDataTableRowKotlinDsl() {
        rewriteRun(spec -> spec
            .beforeRecipe(withToolingApi())
            .recipe(new FindDependency("org.openrewrite", "rewrite-core", "api", null, null))
            .dataTable(DependenciesDeclared.Row.class, rows -> {
                assertThat(rows).hasSize(1);
                assertThat(rows.get(0).getArtifactId()).isEqualTo("rewrite-core");
                assertThat(rows.get(0).getScope()).isEqualTo("api");
            }),
          buildGradleKts(
            //language=gradle
            """
              plugins {
                  `java-library`
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  api("org.openrewrite:rewrite-core:latest.release")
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
                  /*~~>*/api("org.openrewrite:rewrite-core:latest.release")
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.7.18", "2.7.x"})
    void findDependencyWhenVersionComesFromBuildscriptExtProperty(String versionSelector) {
        rewriteRun(
          spec -> spec
            .beforeRecipe(withToolingApi())
            .recipe(new FindDependency("org.springframework.boot", "spring-boot-starter", null, versionSelector, null)),
          buildGradle(
            //language=gradle
            """
              buildscript {
                  ext {
                      springBootVersion = '2.7.18'
                  }
                  repositories {
                      mavenCentral()
                  }
              }

              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "org.springframework.boot:spring-boot-starter:${springBootVersion}"
              }
              """,
            """
              buildscript {
                  ext {
                      springBootVersion = '2.7.18'
                  }
                  repositories {
                      mavenCentral()
                  }
              }

              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~>*/implementation "org.springframework.boot:spring-boot-starter:${springBootVersion}"
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/5599")
    @Test
    void constraintsVsRegularDependencies() {
        rewriteRun(
          spec -> spec.recipe(new FindDependency("com.fasterxml.jackson.core", "jackson-databind", null, null, null)),
          buildGradle(
            //language=gradle
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
                  testImplementation 'junit:junit:4.13.2'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-databind:2.12.7.1')
                      api('com.fasterxml.jackson.core:jackson-databind:2.12.7.1')
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  /*~~>*/implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
                  testImplementation 'junit:junit:4.13.2'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-databind:2.12.7.1')
                      api('com.fasterxml.jackson.core:jackson-databind:2.12.7.1')
                  }
              }
              """
          ));
    }

    @Test
    void findDependencyInJvmTestSuiteByItsConfiguration() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new FindDependency("com.google.guava", "guava", "integrationTestImplementation", null, null)),
          buildGradle(
            """
              plugins {
                  id "java-library"
                  id "jvm-test-suite"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.google.guava:guava:29.0-jre"
              }

              testing {
                  suites {
                      integrationTest(JvmTestSuite) {
                          dependencies {
                              implementation "com.google.guava:guava:29.0-jre"
                          }
                      }
                  }
              }
              """,
            """
              plugins {
                  id "java-library"
                  id "jvm-test-suite"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.google.guava:guava:29.0-jre"
              }

              testing {
                  suites {
                      integrationTest(JvmTestSuite) {
                          dependencies {
                              /*~~>*/implementation "com.google.guava:guava:29.0-jre"
                          }
                      }
                  }
              }
              """
          )
        );
    }
}
