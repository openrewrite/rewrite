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
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

class AddSpringBomImportTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new AddSpringBomImport("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null));
    }

    @Test
    void addsBlockBeforeDependenciesInQuotesOfScript() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() } // for everything

              // What this needs
              dependencies {
                  implementation 'org.springframework.cloud:spring-cloud-commons'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() } // for everything

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.cloud:spring-cloud-dependencies:2023.0.6'
                  }
              }

              // What this needs
              dependencies {
                  implementation 'org.springframework.cloud:spring-cloud-commons'
              }
              """
          )
        );
    }

    @Test
    void addsBlockToKotlinScript() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }

              apply(plugin = "maven-publish")

              repositories { mavenCentral() }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }

              apply(plugin = "maven-publish")

              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:2023.0.6")
                  }
              }
              """
          )
        );
    }

    @Test
    void addsAfterExistingImports() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:3.2.4' // for Boot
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
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:3.2.4' // for Boot
                      mavenBom 'org.springframework.cloud:spring-cloud-dependencies:2023.0.6'
                  }
              }
              """
          )
        );
    }

    @Test
    void addsAfterExistingImportsOfKotlinScript() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }

              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.boot:spring-boot-dependencies:3.2.4")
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
                  imports {
                      mavenBom("org.springframework.boot:spring-boot-dependencies:3.2.4")
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:2023.0.6")
                  }
              }
              """
          )
        );
    }

    @Test
    void addsImportsToBlockWithout() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
                id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() }

              dependencyManagement {
                dependencies {
                  dependency 'com.google.guava:guava:33.0.0-jre'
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
                imports {
                  mavenBom 'org.springframework.cloud:spring-cloud-dependencies:2023.0.6'
                }
                dependencies {
                  dependency 'com.google.guava:guava:33.0.0-jre'
                }
              }
              """
          )
        );
    }

    @Test
    void overridesBomOfSpringBootPlugin() {
        rewriteRun(
          spec -> spec.recipe(new AddSpringBomImport("org.springframework.boot", "spring-boot-dependencies", "3.2.5", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.4'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.4'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:3.2.5'
                  }
              }
              """
          )
        );
    }

    @Test
    void leavesBomTheScriptImports() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.cloud:spring-cloud-dependencies:2023.0.1'
                  }
              }
              """
          )
        );
    }

    @Test
    void leavesBomThePluginImportsAtThatVersion() {
        rewriteRun(
          spec -> spec.recipe(new AddSpringBomImport("org.springframework.boot", "spring-boot-dependencies", "3.2.4", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.4'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories { mavenCentral() }
              """
          )
        );
    }

    @Test
    void leavesProjectWithoutThePlugin() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories { mavenCentral() }
              """
          )
        );
    }

    @Test
    void leavesKotlinScriptWithoutAccessorForThePlugin() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7" apply false
              }

              apply(plugin = "io.spring.dependency-management")

              repositories { mavenCentral() }
              """
          )
        );
    }
}
