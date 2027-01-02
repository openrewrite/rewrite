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
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.notComparedWithRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

/**
 * Versions that a script reads through a {@code Provider}, or through a variable set from one.
 */
class UpgradeDependencyVersionProviderTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec
          .afterRecipe(matchesRealGradle())
          .beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "providers.gradleProperty(\"caffeine_version\").get()",
      "providers.gradleProperty(\"caffeine_version\").orNull",
      "providers.gradleProperty(\"caffeine_version\").getOrElse(\"2.8.0\")",
      "project.property(\"caffeine_version\") as String",
      "findProperty(\"caffeine_version\") as String",
      "property(\"caffeine_version\").toString()"
    })
    void variableSetFromGradleProperty(String read) {
        rewriteRun(
          properties(
            "caffeine_version=2.8.8",
            "caffeine_version=2.9.3",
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

              val caffeineVersion = %s

              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
              }
              """.formatted(read)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "providers.gradleProperty('caffeine_version').get()",
      "providers.gradleProperty('caffeine_version').orNull",
      "project.findProperty('caffeine_version')"
    })
    void variableSetFromGradlePropertyInGroovy(String read) {
        rewriteRun(
          properties(
            "caffeine_version=2.8.8",
            "caffeine_version=2.9.3",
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

              def caffeineVersion = %s

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """.formatted(read)
          )
        );
    }

    @Test
    void gradlePropertyReadInCoordinate() {
        rewriteRun(
          properties(
            "caffeine_version=2.8.8",
            "caffeine_version=2.9.3",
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
                  implementation("com.github.ben-manes.caffeine:caffeine:${providers.gradleProperty("caffeine_version").get()}")
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "libs.versions.caffeine.cache.get()",
      "libs.versions.caffeine.cache.asProvider().get()"
    })
    void catalogVersionReadInCoordinate(String read) {
        rewriteRun(
          toml(
            """
              [versions]
              caffeine-cache = "2.8.8"
              %s
              """.formatted(read.contains("asProvider") ? "caffeine-cache-other = \"1.0\"" : ""),
            """
              [versions]
              caffeine-cache = "2.9.3"
              %s
              """.formatted(read.contains("asProvider") ? "caffeine-cache-other = \"1.0\"" : ""),
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation "com.github.ben-manes.caffeine:caffeine:${%s}"
              }
              """.formatted(read)
          )
        );
    }

    @Test
    void catalogVersionReadInCoordinateInKotlin() {
        rewriteRun(
          toml(
            """
              [versions]
              caffeine = "2.8.8"
              """,
            """
              [versions]
              caffeine = "2.9.3"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation("com.github.ben-manes.caffeine:caffeine:${libs.versions.caffeine.get()}")
              }
              """
          )
        );
    }

    @Test
    void variableSetFromCatalogVersion() {
        rewriteRun(
          toml(
            """
              [versions]
              caffeine = "2.8.8"
              """,
            """
              [versions]
              caffeine = "2.9.3"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def caffeineVersion = libs.versions.caffeine.get()

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """
          )
        );
    }

    @Test
    void catalogVersionSharedWithLibraryThatCannotMove() {
        rewriteRun(
          toml(
            """
              [versions]
              shared = "2.8.8"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "shared" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation "com.github.ben-manes.caffeine:caffeine:${libs.versions.shared.get()}"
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
                  implementation "com.github.ben-manes.caffeine:caffeine:2.9.3"
              }
              """
          )
        );
    }

    @Test
    void catalogVersionSharedWithLibraryThatMoves() {
        rewriteRun(
          toml(
            """
              [versions]
              caffeine = "2.8.8"

              [libraries]
              guava-adapter = { module = "com.github.ben-manes.caffeine:guava", version.ref = "caffeine" }
              """,
            """
              [versions]
              caffeine = "2.9.3"

              [libraries]
              guava-adapter = { module = "com.github.ben-manes.caffeine:guava", version.ref = "caffeine" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation "com.github.ben-manes.caffeine:caffeine:${libs.versions.caffeine.get()}"
                  implementation libs.guava.adapter
              }
              """
          )
        );
    }

    @Test
    void catalogLibraryLeavesVersionThatScriptDependencyNeeds() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "3.0.6", null)),
          toml(
            """
              [versions]
              shared = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "shared" }
              """,
            """
              [versions]
              shared = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version = "3.0.6" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation libs.caffeine
                  implementation "com.fasterxml.jackson.core:jackson-core:${libs.versions.shared.get()}"
              }
              """
          )
        );
    }

    @Test
    void catalogVersionSharedWithPlugin() {
        rewriteRun(
          toml(
            """
              [versions]
              shared = "2.8.8"

              [plugins]
              other = { id = "com.example.other", version.ref = "shared" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation("com.github.ben-manes.caffeine:caffeine:${libs.versions.shared.get()}")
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
    void leavesCatalogVersionWithTextAroundIt() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0", "-jre")),
          toml(
            """
              [versions]
              guava = "28.0"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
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
                  implementation "com.google.guava:guava:${libs.versions.guava.get()}-jre"
              }
              """
          )
        );
    }

    @Test
    void toolVersionReadFromCatalog() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.puppycrawl.tools", "checkstyle", "10.20.2", null)),
          toml(
            """
              [versions]
              checkstyle = "10.20.0"
              """,
            """
              [versions]
              checkstyle = "10.20.2"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'checkstyle'
              }

              repositories {
                  mavenCentral()
              }

              checkstyle {
                  toolVersion = libs.versions.checkstyle.get()
              }
              """
          )
        );
    }

    @Test
    void artifactNamedWithVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.apache.flink", "*", "1.20.1", null))
            .beforeRecipe(notComparedWithRealGradle("The marker doesn't follow a dependency named with a variable")),
          toml(
            """
              [versions]
              flink = "1.20.0"

              [libraries]
              flink-core = { module = "org.apache.flink:flink-core", version.ref = "flink" }
              """,
            """
              [versions]
              flink = "1.20.1"

              [libraries]
              flink-core = { module = "org.apache.flink:flink-core", version.ref = "flink" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def scalaVersion = '2.12'

              dependencies {
                  implementation libs.flink.core
                  compileOnly "org.apache.flink:flink-streaming-scala_${scalaVersion}:${libs.versions.flink.get()}"
              }
              """
          )
        );
    }
}
