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
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.RemoveRedundantDependencyVersions.Comparator.GTE;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

@SuppressWarnings("GroovyAssignabilityCheck")
class RemoveRedundantPinnedVersionsTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new RemoveRedundantDependencyVersions(null, null, GTE));
    }

    @DocumentExample
    @Test
    void removesPinOlderThanManagedVersion() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.12.5'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void keepsPinNewerThanManagedVersion() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.18.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void removesOnlyEqualPinByDefault() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.17.2'
                      }
                      if (details.requested.group == 'org.springframework' && details.requested.name == 'spring-web') {
                          details.useVersion '6.1.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.springframework' && details.requested.name == 'spring-web') {
                          details.useVersion '6.1.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void keepsPinWithReason() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.12.5'
                          details.because 'Newer versions break our serializers'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void keepsPinNotMatchingPattern() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions("org.springframework*", null, GTE)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.12.5'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void removesListOfModulesTheProjectOnlyPartlyUses() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.springframework' && details.requested.name in ['spring-web', 'spring-webmvc', 'spring-core']) {
                          details.useVersion '6.1.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
              }
            """
          )
        );
    }

    @Test
    void keepsUnmanagedModuleOfList() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name in ['jackson-databind', 'jackson-core', 'jackson-fictional']) {
                          details.useVersion '2.15.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name in ['jackson-fictional']) {
                          details.useVersion '2.15.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void keepsUnmanagedModuleOfAlternatives() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && (details.requested.name == 'jackson-databind' || details.requested.name == 'jackson-fictional' || details.requested.name == 'jackson-core')) {
                          details.useVersion '2.15.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-fictional') {
                          details.useVersion '2.15.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void removesPinOfWholeGroup() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.springframework') {
                          details.useVersion '6.1.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
              }
            """
          )
        );
    }

    @Test
    void keepsPinOfWholeGroupWithUnmanagedModule() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.google.guava') {
                          details.useVersion '32.1.3-jre'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.google.guava:guava:33.0.0-jre'
              }
            """
          )
        );
    }

    @Test
    void removesFirstRuleOfChain() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.12.5'
                      } else if (details.requested.group == 'com.google.guava' && details.requested.name == 'guava') {
                          details.useVersion '32.1.3-jre'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
                  implementation 'com.google.guava:guava:33.0.0-jre'
              }
            """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.google.guava' && details.requested.name == 'guava') {
                          details.useVersion '32.1.3-jre'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
                  implementation 'com.google.guava:guava:33.0.0-jre'
              }
            """
          )
        );
    }

    /**
     * Without the first rule, the second would apply to {@code spring-web}.
     */
    @Test
    void keepsPinThatLaterBranchWouldReplace() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.springframework' && details.requested.name == 'spring-web') {
                          details.useVersion '6.1.0'
                      } else if (details.requested.group == 'org.springframework') {
                          details.useVersion '6.1.20'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-web'
              }
            """
          )
        );
    }

    @Test
    void keepsPinHoldingBackUnmanagedDependency() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.google.guava' && details.requested.name == 'guava') {
                          details.useVersion '32.1.3-jre'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.google.guava:guava:33.0.0-jre'
              }
            """
          )
        );
    }

    /**
     * The annotation processor path would go back to 2.15.0.
     */
    @Test
    void keepsPinForConfigurationWithoutPlatform() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                          details.useVersion '2.16.0'
                      }
                  }
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
                  annotationProcessor 'com.fasterxml.jackson.core:jackson-databind:2.15.0'
              }
            """
          )
        );
    }

    @Test
    void removesPinManagedBySpringDependencyManagementPlugin() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.3.3'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.springframework' && details.requested.name in ['spring-web', 'spring-webmvc', 'spring-core']) {
                          details.useVersion '6.1.0'
                      }
                  }
              }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
            """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.3.3'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
            """
          )
        );
    }

    @Test
    void keepsPinOfOtherProjects() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              subprojects {
                  configurations.all {
                      resolutionStrategy.eachDependency { details ->
                          if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-databind') {
                              details.useVersion '2.12.5'
                          }
                      }
                  }
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
            """
          )
        );
    }

    @Test
    void kotlin() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  java
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency {
                      if (requested.group == "com.fasterxml.jackson.core" && requested.name in listOf("jackson-databind", "jackson-core")) {
                          useVersion("2.15.0")
                      }
                  }
              }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
            """,
            """
              plugins {
                  java
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
            """
          )
        );
    }

    @Test
    void keepsUnmanagedModuleOfKotlinList() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  java
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency {
                      if (requested.group == "com.fasterxml.jackson.core" && requested.name in listOf("jackson-databind", "jackson-fictional")) {
                          useVersion("2.15.0")
                      }
                  }
              }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
            """,
            """
              plugins {
                  java
              }
              repositories { mavenCentral() }
              configurations.all {
                  resolutionStrategy.eachDependency {
                      if (requested.group == "com.fasterxml.jackson.core" && requested.name in listOf("jackson-fictional")) {
                          useVersion("2.15.0")
                      }
                  }
              }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
            """
          )
        );
    }
}
