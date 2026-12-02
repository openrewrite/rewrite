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
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

/**
 * {@link ChangeDependency} where a platform manages the new coordinates, or where they are already declared.
 */
class ChangeDependencyPlatformTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi());
    }

    @Test
    void leavesOutVersionWherePlatformManagesNewCoordinatesAtASelectedVersion() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "3.x", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation 'commons-lang:commons-lang:2.6'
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
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation 'org.apache.commons:commons-lang3'
              }
              """
          )
        );
    }

    @Test
    void keepsVersionUnderPlatformWhenOverridingManagedVersion() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "3.14.0", null, true, null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation 'commons-lang:commons-lang:2.6'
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
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation 'org.apache.commons:commons-lang3:3.14.0'
              }
              """
          )
        );
    }

    @Test
    void dedupeKeepsSurvivorVersionThatNewVersionSelects() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "3.x", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'org.apache.commons:commons-lang3:3.11'
                  implementation 'commons-lang:commons-lang:2.6'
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
                  implementation 'org.apache.commons:commons-lang3:3.11'
              }
              """
          )
        );
    }

    @Test
    void leavesOutVersionWherePlatformManagesNewCoordinatesAndLatestReleaseIsRequested() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "latest.release", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation 'commons-lang:commons-lang:2.6'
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
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation 'org.apache.commons:commons-lang3'
              }
              """
          )
        );
    }
}
