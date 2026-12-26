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
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

class SortDependenciesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
          .recipe(new SortDependencies());
    }

    @DocumentExample
    @Test
    void sortsByConfigurationThenGroupThenArtifact() {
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
                  testImplementation "org.junit.jupiter:junit-jupiter-api:5.9.1"
                  implementation "org.springframework:spring-web:5.3.23"
                  api "com.google.guava:guava:31.1-jre"
                  implementation "com.fasterxml.jackson.core:jackson-databind:2.13.4"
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
                  api "com.google.guava:guava:31.1-jre"
                  implementation "com.fasterxml.jackson.core:jackson-databind:2.13.4"
                  implementation "org.springframework:spring-web:5.3.23"
                  testImplementation "org.junit.jupiter:junit-jupiter-api:5.9.1"
              }
              """
          )
        );
    }

    @Test
    void sortsKotlinDsl() {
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
                  testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.1")
                  implementation("org.springframework:spring-web:5.3.23")
                  api("com.google.guava:guava:31.1-jre")
                  implementation("com.fasterxml.jackson.core:jackson-databind:2.13.4")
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
                  api("com.google.guava:guava:31.1-jre")
                  implementation("com.fasterxml.jackson.core:jackson-databind:2.13.4")
                  implementation("org.springframework:spring-web:5.3.23")
                  testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.1")
              }
              """
          )
        );
    }

    @Test
    void sortsMapNotation() {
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
                  implementation group: 'org.springframework', name: 'spring-web', version: '5.3.23'
                  implementation group: 'com.google.guava', name: 'guava', version: '31.1-jre'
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
                  implementation group: 'com.google.guava', name: 'guava', version: '31.1-jre'
                  implementation group: 'org.springframework', name: 'spring-web', version: '5.3.23'
              }
              """
          )
        );
    }

    @Test
    void sortsKotlinDslMapNotation() {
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
                  implementation(group = "org.springframework", name = "spring-web", version = "5.3.23")
                  implementation(group = "com.google.guava", name = "guava", version = "31.1-jre")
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
                  implementation(group = "com.google.guava", name = "guava", version = "31.1-jre")
                  implementation(group = "org.springframework", name = "spring-web", version = "5.3.23")
              }
              """
          )
        );
    }

    @Test
    void configurationGroupingTakesPrecedence() {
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
                  implementation "org.springframework:spring-web:5.3.23"
                  api "org.springframework:spring-core:5.3.23"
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
                  api "org.springframework:spring-core:5.3.23"
                  implementation "org.springframework:spring-web:5.3.23"
              }
              """
          )
        );
    }

    @Test
    void preservesCommentsAttachedToDependencies() {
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
                  // Spring web for the controllers
                  implementation "org.springframework:spring-web:5.3.23"
                  // Guava for collection helpers
                  api "com.google.guava:guava:31.1-jre"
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
                  // Guava for collection helpers
                  api "com.google.guava:guava:31.1-jre"
                  // Spring web for the controllers
                  implementation "org.springframework:spring-web:5.3.23"
              }
              """
          )
        );
    }

    @Test
    void preservesCommentsAttachedToDependenciesKotlinDsl() {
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
                  // Spring web for the controllers
                  implementation("org.springframework:spring-web:5.3.23")
                  // Guava for collection helpers
                  api("com.google.guava:guava:31.1-jre")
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
                  // Guava for collection helpers
                  api("com.google.guava:guava:31.1-jre")
                  // Spring web for the controllers
                  implementation("org.springframework:spring-web:5.3.23")
              }
              """
          )
        );
    }

    @Test
    void sortsWithinEachGroupAndKeepsSectionComments() {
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
                  implementation("info.picocli:picocli:4.7.6")
                  implementation("com.github.luben:zstd-jni:1.5.6-4")

                  // Dependencies formerly from the :modjava subproject
                  runtimeOnly("org.slf4j:slf4j-nop:2.0.16")
                  implementation("org.ow2.asm:asm:9.7")
                  implementation("jakarta.annotation:jakarta.annotation-api:3.0.0")

                  // Embedded Postgres
                  implementation("org.xerial:sqlite-jdbc:3.46.1.0")
                  // Used to provision the loopback server
                  implementation("org.postgresql:postgresql:42.7.4")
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
                  implementation("com.github.luben:zstd-jni:1.5.6-4")
                  implementation("info.picocli:picocli:4.7.6")

                  // Dependencies formerly from the :modjava subproject
                  implementation("jakarta.annotation:jakarta.annotation-api:3.0.0")
                  implementation("org.ow2.asm:asm:9.7")
                  runtimeOnly("org.slf4j:slf4j-nop:2.0.16")

                  // Used to provision the loopback server
                  implementation("org.postgresql:postgresql:42.7.4")
                  // Embedded Postgres
                  implementation("org.xerial:sqlite-jdbc:3.46.1.0")
              }
              """
          )
        );
    }

    @Test
    void trailingCommentMovesWithItsDependencyKotlinDsl() {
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
                  implementation("org.assertj:assertj-core:3.27.4") // stay below 4.0, see CVE-2026-24400
                  implementation("com.google.guava:guava:33.0.0-jre")
                  implementation("commons-io:commons-io:2.16.1")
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
                  implementation("com.google.guava:guava:33.0.0-jre")
                  implementation("commons-io:commons-io:2.16.1")
                  implementation("org.assertj:assertj-core:3.27.4") // stay below 4.0, see CVE-2026-24400
              }
              """
          )
        );
    }

    @Test
    void trailingCommentOnLastDependencyMovesWithIt() {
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
                  implementation "org.assertj:assertj-core:3.27.4"
                  implementation "com.google.guava:guava:33.0.0-jre" // collection helpers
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
                  implementation "com.google.guava:guava:33.0.0-jre" // collection helpers
                  implementation "org.assertj:assertj-core:3.27.4"
              }
              """
          )
        );
    }

    @Test
    void keepsIndentationWhenFirstDependencyHadUnindentedComments() {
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
              //  implementation("com.google.api-client:google-api-client:2.0.0")
                  compileOnly("org.projectlombok:lombok:1.18.34")
                  annotationProcessor("org.projectlombok:lombok:1.18.34")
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
              //  implementation("com.google.api-client:google-api-client:2.0.0")
                  annotationProcessor("org.projectlombok:lombok:1.18.34")
                  compileOnly("org.projectlombok:lombok:1.18.34")
              }
              """
          )
        );
    }

    @Test
    void detachedSectionHeaderStaysAboveItsSection() {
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
                  // Shared libraries

                  // File helpers
                  implementation("commons-io:commons-io:2.16.1")
                  // Collection helpers
                  implementation("com.google.guava:guava:33.0.0-jre")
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
                  // Shared libraries

                  // Collection helpers
                  implementation("com.google.guava:guava:33.0.0-jre")
                  // File helpers
                  implementation("commons-io:commons-io:2.16.1")
              }
              """
          )
        );
    }

    @Nested
    class NoChange {

        @Test
        void keepsBlankLineSeparatedGroupsInPlace() {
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
                      // Enable the Swing console
                      implementation "org.springframework:spring-web:5.3.23"

                      // Enable Guava
                      api "com.google.guava:guava:31.1-jre"

                      // Enable JUnit
                      testImplementation "org.junit.jupiter:junit-jupiter-api:5.9.1"
                  }
                  """
              )
            );
        }

        @Test
        void variableDeclaredBeforeItsUse() {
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
                      val ioVersion = "2.16.1"
                      implementation("commons-io:commons-io:$ioVersion")
                  }
                  """
              )
            );
        }

        @Test
        void trailingCommentWouldSwallowTheClosingBrace() {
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
                      implementation("commons-io:commons-io:2.16.1") // file helpers
                      implementation("com.google.guava:guava:33.0.0-jre") }
                  """
              )
            );
        }

        @Test
        void dependenciesOnOneLine() {
            rewriteRun(
              buildGradleKts(
                """
                  plugins {
                      `java-library`
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies { implementation("commons-io:commons-io:2.16.1"); implementation("com.google.guava:guava:33.0.0-jre") }
                  """
              )
            );
        }
    }
}
