/*
 * Copyright 2027 the original author or authors.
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
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

class UpgradeDependencyVersionSharedVersionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi()).afterRecipe(matchesRealGradle());
    }

    @Test
    void propertiesOnDifferentLines() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          properties(
            """
              caffeineOld=2.8.6
              caffeineNew=2.9.1
              """,
            """
              caffeineOld=2.8.8
              caffeineNew=2.9.3
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle(
            """
              include 'a', 'b'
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
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineOld}"
              }
              """,
            spec -> spec.path("a/build.gradle")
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
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineNew}"
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void variablesOfOneScriptOnDifferentLines() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def caffeineOld = '2.8.6'
              def caffeineNew = '2.9.1'

              dependencies {
                  compileOnly "com.github.ben-manes.caffeine:caffeine:${caffeineOld}"
                  runtimeOnly "com.github.ben-manes.caffeine:caffeine:${caffeineNew}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def caffeineOld = '2.8.8'
              def caffeineNew = '2.9.3'

              dependencies {
                  compileOnly "com.github.ben-manes.caffeine:caffeine:${caffeineOld}"
                  runtimeOnly "com.github.ben-manes.caffeine:caffeine:${caffeineNew}"
              }
              """
          )
        );
    }

    @Test
    void propertyMovesToTheNewestVersionItsUsersShare() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null)),
          properties(
            """
              vavrVersion=0.10.0
              """,
            """
              vavrVersion=0.10.3
              """,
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

              dependencies {
                  implementation "io.vavr:vavr:${vavrVersion}"
                  implementation "io.vavr:vavr-jackson:${vavrVersion}"
              }
              """
          )
        );
    }

    @Test
    void variableMovesToTheNewestVersionItsUsersShare() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def vavrVersion = '0.10.0'

              dependencies {
                  implementation "io.vavr:vavr:${vavrVersion}"
                  implementation "io.vavr:vavr-jackson:${vavrVersion}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def vavrVersion = '0.10.3'

              dependencies {
                  implementation "io.vavr:vavr:${vavrVersion}"
                  implementation "io.vavr:vavr-jackson:${vavrVersion}"
              }
              """
          )
        );
    }

    @Test
    void catalogVersionMovesToTheNewestVersionItsLibrariesShare() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null)),
          toml(
            """
              [versions]
              vavr = "0.10.0"

              [libraries]
              core = { module = "io.vavr:vavr", version.ref = "vavr" }
              jackson = { module = "io.vavr:vavr-jackson", version.ref = "vavr" }
              """,
            """
              [versions]
              vavr = "0.10.3"

              [libraries]
              core = { module = "io.vavr:vavr", version.ref = "vavr" }
              jackson = { module = "io.vavr:vavr-jackson", version.ref = "vavr" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          settingsGradle(
            """
              rootProject.name = 'shared'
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
                  implementation libs.core
                  implementation libs.jackson
              }
              """
          )
        );
    }

    @Test
    void detachesDependenciesWhoseNewestVersionsAreOnDifferentLines() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.mockito", "mockito-*", "5.0.0 - 5.3.1", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def mockitoVersion = '5.0.0'

              dependencies {
                  testImplementation "org.mockito:mockito-core:${mockitoVersion}"
                  testImplementation "org.mockito:mockito-inline:${mockitoVersion}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def mockitoVersion = '5.0.0'

              dependencies {
                  testImplementation "org.mockito:mockito-core:5.3.1"
                  testImplementation "org.mockito:mockito-inline:5.2.0"
              }
              """
          )
        );
    }

    @Test
    void versionStaysWhenOneOfItsUsersHasNothingNewer() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.vavr", "vavr*", "0.10.x", null)),
          properties("vavrVersion=0.10.3", spec -> spec.path("gradle.properties")),
          toml(
            """
              [versions]
              vavr = "0.10.3"

              [libraries]
              core = { module = "io.vavr:vavr", version.ref = "vavr" }
              jackson = { module = "io.vavr:vavr-jackson", version.ref = "vavr" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "io.vavr:vavr:${vavrVersion}"
                  implementation "io.vavr:vavr-jackson:${vavrVersion}"
              }
              """,
            spec -> spec.path("a/build.gradle")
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
                  implementation libs.core
                  implementation libs.jackson
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }
}
