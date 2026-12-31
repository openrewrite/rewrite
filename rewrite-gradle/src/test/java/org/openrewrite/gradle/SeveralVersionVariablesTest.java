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

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

class SeveralVersionVariablesTest implements RewriteTest {
    private static final ChangeDependency TO_LANG3 = new ChangeDependency("commons-lang", "commons-lang",
      "org.apache.commons", "commons-lang3", "3.14.0", null, null, null);

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "group: 'com.github.ben-manes.caffeine', name: 'caffeine', version: \"${major}.${minor}.${patch}\"",
      "group: 'com.github.ben-manes.caffeine', name: 'caffeine', version: \"2.${minor}.${patch}\"",
      "([group: 'com.github.ben-manes.caffeine', name: 'caffeine', version: \"${major}.${minor}.${patch}\"])"
    })
    void upgradeLeavesVersionOfSeveralVariables(String notation) {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              def minor = '8'
              def patch = '8'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation %s
              }
              """.formatted(notation)
          )
        );
    }

    @Test
    void upgradeLeavesVersionOfSeveralVariablesInKotlin() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              val major = "2"
              val minor = "8.8"
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = "${major}.${minor}")
              }
              """
          )
        );
    }

    @Test
    void upgradeKeepsVariableAnotherVersionIsMadeOf() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def v = '2.8.8'
              def patch = '1'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$v"
                  implementation group: 'com.fasterxml.jackson.core', name: 'jackson-databind', version: "${v}.${patch}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              def v = '2.8.8'
              def patch = '1'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:2.9.3"
                  implementation group: 'com.fasterxml.jackson.core', name: 'jackson-databind', version: "${v}.${patch}"
              }
              """
          )
        );
    }

    @Test
    void changeDependencyWritesVersionInsteadOfSeveralVariables() {
        rewriteRun(
          spec -> spec.recipe(TO_LANG3),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              def minor = '6'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation group: 'commons-lang', name: 'commons-lang', version: "${major}.${minor}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              def minor = '6'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation group: 'org.apache.commons', name: 'commons-lang3', version: '3.14.0'
              }
              """
          )
        );
    }

    @Test
    void changeDependencyWritesVersionInsteadOfVariableWithText() {
        rewriteRun(
          spec -> spec.recipe(TO_LANG3),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation group: 'commons-lang', name: 'commons-lang', version: "${major}.6"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation group: 'org.apache.commons', name: 'commons-lang3', version: '3.14.0'
              }
              """
          )
        );
    }

    @Test
    void changeDependencyKeepsVariableAnotherVersionIsMadeOf() {
        rewriteRun(
          spec -> spec.recipe(TO_LANG3),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def v = '2.6'
              def patch = '0'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "commons-lang:commons-lang:$v"
                  implementation group: 'com.fasterxml.jackson.core', name: 'jackson-core', version: "${v}.${patch}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              def v = '2.6'
              def patch = '0'
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "org.apache.commons:commons-lang3:3.14.0"
                  implementation group: 'com.fasterxml.jackson.core', name: 'jackson-core', version: "${v}.${patch}"
              }
              """
          )
        );
    }

    @Test
    void upgradeLeavesManagedDependencyWithSeveralVariables() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.apache.commons", "commons-lang3", "3.15.0", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def major = '3'
              def minor = '17.0'

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation "org.apache.commons:commons-lang3:${major}.${minor}"
              }
              """
          )
        );
    }

    @Test
    void explicitVersionLeavesSeveralVariables() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new AddExplicitDependencyVersion("org.apache.commons", "commons-lang3"))),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def major = '3'
              def minor = '17.0'

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "org.apache.commons:commons-lang3:${major}.${minor}"
              }
              """
          )
        );
    }

    @Test
    void changeToManagedDependencyWritesVersionInsteadOfSeveralVariables() {
        rewriteRun(
          spec -> spec.recipe(TO_LANG3),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              def minor = '6'

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation "commons-lang:commons-lang:${major}.${minor}"
              }
              """,
            """
              plugins {
                  id 'java-library'
              }

              def major = '2'
              def minor = '6'

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation "org.apache.commons:commons-lang3:3.14.0"
              }
              """
          )
        );
    }
}
