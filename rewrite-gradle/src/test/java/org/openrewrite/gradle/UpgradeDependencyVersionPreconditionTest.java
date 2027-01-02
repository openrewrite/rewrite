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
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

/**
 * The precondition only applies to some modules, and the version is declared outside of them.
 */
class UpgradeDependencyVersionPreconditionTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi()).expectedCyclesThatMakeChanges(1);
    }

    @Test
    void propertyOfTheOnlyModule() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed"),
          properties("caffeineVersion=2.8.8",
            "caffeineVersion=2.9.3", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
              }
              """))
        );
    }

    @Test
    void propertyOfSeveralDependencies() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("io.vavr", "vavr*", "0.10.x"), "org.example.UpgradeWhereUsed"),
          properties("vavrVersion=0.10.0",
            "vavrVersion=0.10.3", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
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
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
              }
              """))
        );
    }

    @Test
    void propertyThatAnotherModuleUsesToo() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed"),
          properties("caffeineVersion=2.8.8", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                  implementation "com.google.guava:guava:31.0-jre"
              }
              """, """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:2.9.3"
                  implementation "com.google.guava:guava:31.0-jre"
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """))
        );
    }

    @Test
    void onlyThePropertiesOfTheModule() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed"),
          properties("caffeineVersion=2.8.8\nguavaVersion=31.0-jre",
            "caffeineVersion=2.9.3\nguavaVersion=31.0-jre", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion}"
              }
              """))
        );
    }

    @Test
    void catalogVersion() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed"),
          toml("""
              [versions]
              caffeine = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "caffeine" }
              """, """
              [versions]
              caffeine = "2.9.3"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "caffeine" }
              """, spec -> spec.path("gradle/libs.versions.toml")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation libs.caffeine
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
              }
              """))
        );
    }

    @Test
    void catalogVersionThatAnotherModuleUsesToo() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed")
            .expectedCyclesThatMakeChanges(0),
          toml("""
              [versions]
              caffeine = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "caffeine" }
              """, spec -> spec.path("gradle/libs.versions.toml")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation libs.caffeine
                  implementation "com.google.guava:guava:31.0-jre"
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation libs.caffeine
              }
              """))
        );
    }

    @Test
    void catalogVersionReadInAScript() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed"),
          toml("""
              [versions]
              caffeine = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "caffeine" }
              """, spec -> spec.path("gradle/libs.versions.toml")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${libs.versions.caffeine.get()}"
                  implementation "com.google.guava:guava:31.0-jre"
              }
              """, """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:2.9.3"
                  implementation "com.google.guava:guava:31.0-jre"
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation libs.caffeine
              }
              """))
        );
    }

    @Test
    void variableOfTheRootScript() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("com.github.ben-manes.caffeine", "caffeine", "2.9.x"), "org.example.UpgradeWhereUsed"),
          settingsGradle("include 'a', 'b'"),
          buildGradle("ext.caffeineVersion = '2.8.8'", "ext.caffeineVersion = '2.9.3'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${rootProject.ext.caffeineVersion}"
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
              }
              """))
        );
    }

    @Test
    void bomPropertyOfTheOnlyModule() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("org.yaml", "snakeyaml", "1.33"), "org.example.UpgradeWhereUsed"),
          properties("snakeyaml.version=1.28", "snakeyaml.version=1.33", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.apache.commons:commons-lang3'
              }
              """))
        );
    }

    @Test
    void bomPropertyThatAnotherModuleUsesToo() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("org.yaml", "snakeyaml", "1.33"), "org.example.UpgradeWhereUsed"),
          properties("snakeyaml.version=1.28", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """, """
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['snakeyaml.version'] = '1.33'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
              }
              """))
        );
    }

    @Test
    void bomPropertyThatAnotherModuleUsesTransitively() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("org.yaml", "snakeyaml", "1.33"), "org.example.UpgradeWhereUsed"),
          properties("snakeyaml.version=1.28", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """, """
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['snakeyaml.version'] = '1.33'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter'
              }
              """))
        );
    }

    @Test
    void bomPropertyThatAnotherModuleUsesForAnotherArtifact() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("io.dropwizard.metrics", "metrics-core", "4.1.29"), "org.example.UpgradeWhereUsed"),
          properties("dropwizard-metrics.version=4.1.25", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-core'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """, """
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['dropwizard-metrics.version'] = '4.1.29'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-core'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'io.dropwizard.metrics:metrics-annotation'
              }
              """))
        );
    }

    @Test
    void bomPropertyThatAModuleWithoutThePluginDoesNotUse() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereGuavaIsUsed("org.yaml", "snakeyaml", "1.33"), "org.example.UpgradeWhereUsed"),
          properties("snakeyaml.version=1.28", "snakeyaml.version=1.33", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
                  implementation 'com.google.guava:guava:31.0-jre'
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml:1.28'
              }
              """))
        );
    }

    @Test
    void bomPropertyInTheRootScript() {
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereUsed("org.yaml", "snakeyaml", "1.33"), "org.example.UpgradeWhereUsed"),
          buildGradle("ext['snakeyaml.version'] = '1.28'", "ext['snakeyaml.version'] = '1.33'"),
          settingsGradle("include 'a', 'b'"),
          mavenProject("a", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.yaml:snakeyaml'
              }
              """)),
          mavenProject("b", buildGradle("""
              plugins {
                  id 'java-library'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.apache.commons:commons-lang3'
              }
              """))
        );
    }

    private static String upgradeWhereUsed(String groupId, String artifactId, String newVersion) {
        return """
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.UpgradeWhereUsed
          displayName: Upgrade where used
          description: Upgrade where used.
          preconditions:
            - org.openrewrite.gradle.search.ModuleHasDependency:
                groupIdPattern: %1$s
                artifactIdPattern: "%2$s"
          recipeList:
            - org.openrewrite.gradle.UpgradeDependencyVersion:
                groupId: %1$s
                artifactId: "%2$s"
                newVersion: %3$s
          """.formatted(groupId, artifactId, newVersion);
    }

    private static String upgradeWhereGuavaIsUsed(String groupId, String artifactId, String newVersion) {
        return """
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.UpgradeWhereUsed
          displayName: Upgrade where used
          description: Upgrade where used.
          preconditions:
            - org.openrewrite.gradle.search.ModuleHasDependency:
                groupIdPattern: com.google.guava
                artifactIdPattern: "guava"
          recipeList:
            - org.openrewrite.gradle.UpgradeDependencyVersion:
                groupId: %s
                artifactId: "%s"
                newVersion: %s
          """.formatted(groupId, artifactId, newVersion);
    }
}
