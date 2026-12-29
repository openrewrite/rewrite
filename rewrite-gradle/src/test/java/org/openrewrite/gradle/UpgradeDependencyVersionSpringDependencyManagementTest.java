/*
 * Copyright 2022 the original author or authors.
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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;

class UpgradeDependencyVersionSpringDependencyManagementTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "$springCloudVersion",
      "${springCloudVersion}",
      "${property('springCloudVersion')}",
      "${project.property('springCloudVersion')}",
      "${findProperty('springCloudVersion')}",
      "${project.findProperty('springCloudVersion')}",
      "${project.properties['springCloudVersion']}"
    })
    void upgradesSpringDependencyManagementPluginMavenBomVersionPropertyWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            //language=groovy
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              springCloudVersion=2021.0.8
              """,
            """
              springCloudVersion=2023.0.6
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "$springCloudVersion",
      "${springCloudVersion}",
      "${property(\"springCloudVersion\")}",
      "${project.property(\"springCloudVersion\")}",
      "${findProperty(\"springCloudVersion\")}",
      "${project.findProperty(\"springCloudVersion\")}"
    })
    void upgradesSpringDependencyManagementPluginMavenBomVersionPropertyWithKotlinDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val springCloudVersion: String by project

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:%s")
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              springCloudVersion=2021.0.8
              """,
            """
              springCloudVersion=2023.0.6
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
      ext.versions = [springCloud: '%s']                                 | ${versions.springCloud}
      ext.set('versions', [springCloud: '%s'])                           | ${rootProject.ext.versions.springCloud}
      def versions = [springCloud: '%s']                                 | ${versions.springCloud}
      ext.deps = [versions: [springCloud: '%s']]                         | ${deps.versions.springCloud}
      class Versions { static final String springCloud = '%s' }          | ${Versions.springCloud}
      """)
    void upgradesFieldOfSpringDependencyManagementPluginMavenBomVersionWithGroovyDSL(String declaration, String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s
              def springCloud = '2021.0.8'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(declaration.formatted("2021.0.8"), versionRef),
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s
              def springCloud = '2021.0.8'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(declaration.formatted("2023.0.6"), versionRef)
          )
        );
    }

    @Test
    void upgradesVariableOfSpringDependencyManagementPluginMavenBomButNotFieldOfTheSameNameWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              class Versions {
                  static final String springCloud = '2021.0.8'
              }
              ext.springCloud = '2021.0.8'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:${springCloud}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              class Versions {
                  static final String springCloud = '2021.0.8'
              }
              ext.springCloud = '2023.0.6'

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:${springCloud}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "object Versions { const val springCloud = \"%s\" }",
      "class Versions { companion object { const val springCloud = \"%s\" } }"
    })
    void upgradesObjectPropertyOfSpringDependencyManagementPluginMavenBomVersionWithKotlinDSL(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s
              val springCloud = "2021.0.8"

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:${Versions.springCloud}")
                  }
              }
              """.formatted(declaration.formatted("2021.0.8")),
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s
              val springCloud = "2021.0.8"

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:${Versions.springCloud}")
                  }
              }
              """.formatted(declaration.formatted("2023.0.6"))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "${rootProject.version}"})
    void doesNotUpgradeTheBuildsOwnVersionThroughSpringDependencyManagementPluginMavenBomWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=2021.0.8
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "${rootProject.version}"})
    void doesNotUpgradeTheBuildsOwnVersionThroughSpringDependencyManagementPluginMavenBomWithKotlinDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.cloud", "spring-cloud-dependencies", "2023.0.x", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  imports {
                      mavenBom("org.springframework.cloud:spring-cloud-dependencies:%s")
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=2021.0.8
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesSpringDependencyManagementEntryWithLiteralVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency 'io.netty:netty-codec-http:4.1.136.Final'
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
                  dependencies {
                      dependency 'io.netty:netty-codec-http:4.1.141.Final'
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesSpringDependencyManagementEntryWithLiteralVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.136.Final")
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
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.141.Final")
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency \"io.netty:netty-codec-http:${nettyVersion}\"",
      "dependency group: 'io.netty', name: 'netty-codec-http', version: nettyVersion",
      "dependencySet(group: 'io.netty', version: nettyVersion) { entry 'netty-codec-http' }",
      "dependencySet(group: 'io.netty', version: \"${nettyVersion}\") { entry 'netty-codec-http' }",
      "dependencySet(\"io.netty:${nettyVersion}\") { entry 'netty-codec-http' }"
    })
    void upgradesVariableOfSpringDependencyManagementEntryWithGroovyDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.136.Final'

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry),
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.141.Final'

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "${nettyVersion}",
      "${property('nettyVersion')}",
      "${project.properties['nettyVersion']}"
    })
    void upgradesGradlePropertyOfSpringDependencyManagementEntryWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              nettyVersion=4.1.136.Final
              """,
            """
              nettyVersion=4.1.141.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesGradlePropertyOfSpringDependencyManagementEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion: String by project

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """
          ),
          properties(
            """
              nettyVersion=4.1.136.Final
              """,
            """
              nettyVersion=4.1.141.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "ext { nettyVersion = '%s' }",
      "ext.nettyVersion = '%s'",
      "ext['nettyVersion'] = '%s'",
      "ext { set('nettyVersion', '%s') }"
    })
    void upgradesExtraPropertyOfSpringDependencyManagementEntryWithGroovyDSL(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """.formatted(declaration.formatted("4.1.136.Final")),
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """.formatted(declaration.formatted("4.1.141.Final"))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "val nettyVersion by extra(\"%s\")",
      "extra[\"nettyVersion\"] = \"%s\"\nval nettyVersion: String by extra",
      "extra.set(\"nettyVersion\", \"%s\")\nval nettyVersion: String by extra"
    })
    void upgradesExtraPropertyOfSpringDependencyManagementEntryWithKotlinDSL(String declaration) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """.formatted(declaration.formatted("4.1.136.Final")),
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              %s

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """.formatted(declaration.formatted("4.1.141.Final"))
          )
        );
    }

    @Test
    void upgradesExtraPropertyReferencedByPropertyCallOfSpringDependencyManagementEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              extra["nettyVersion"] = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:${property("nettyVersion")}")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              extra["nettyVersion"] = "4.1.141.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:${property("nettyVersion")}")
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest.patch", "2.8.x"})
    void upgradesVariableOfSpringDependencyManagementEntriesFromItsValueWithGroovyDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", newVersion, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def caffeineVersion = '2.8.0'

              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                      dependency "com.github.ben-manes.caffeine:jcache:${caffeineVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def caffeineVersion = '2.8.8'

              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                      dependency "com.github.ben-manes.caffeine:jcache:${caffeineVersion}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest.patch", "2.8.x"})
    void upgradesVariableOfSpringDependencyManagementEntriesFromItsValueWithKotlinDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", newVersion, null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val caffeineVersion = "2.8.0"

              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                      dependency("com.github.ben-manes.caffeine:jcache:$caffeineVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val caffeineVersion = "2.8.8"

              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                      dependency("com.github.ben-manes.caffeine:jcache:$caffeineVersion")
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradesGradlePropertyOfSpringDependencyManagementEntryFromItsValueWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                  }
              }
              """
          ),
          properties(
            """
              caffeineVersion=2.8.0
              """,
            """
              caffeineVersion=2.8.8
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesGradlePropertyOfSpringDependencyManagementEntryFromItsValueWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val caffeineVersion: String by project

              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                  }
              }
              """
          ),
          properties(
            """
              caffeineVersion=2.8.0
              """,
            """
              caffeineVersion=2.8.8
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency(\"io.netty:netty-codec-http:$nettyVersion\")",
      "dependency(\"io.netty:netty-codec-http:${nettyVersion}\")",
      "dependencySet(\"io.netty:$nettyVersion\") { entry(\"netty-codec-http\") }",
      "dependencySet(\"io.netty:${nettyVersion}\") { entry(\"netty-codec-http\") }"
    })
    void upgradesVariableOfSpringDependencyManagementEntryWithKotlinDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry),
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.141.Final"

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedBySpringDependencyManagementEntriesWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                      dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                      dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedBySpringDependencyManagementEntriesWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
                      dependency("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:2.21")
                      dependency("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedWithImportedBomWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  imports {
                      mavenBom "com.fasterxml.jackson:jackson-bom:${jacksonVersion}"
                  }
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  imports {
                      mavenBom "com.fasterxml.jackson:jackson-bom:${jacksonVersion}"
                  }
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedWithImportedBomWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  imports {
                      mavenBom("com.fasterxml.jackson:jackson-bom:$jacksonVersion")
                  }
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  imports {
                      mavenBom("com.fasterxml.jackson:jackson-bom:$jacksonVersion")
                  }
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:2.21")
                  }
              }
              """
          )
        );
    }

    @Test
    void pinsEntryKeepingItsExclusionsWhenAnotherEntryLacksTheNewVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.136.Final'

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:${nettyVersion}") {
                          exclude 'io.netty:netty-common'
                      }
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.136.Final'

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.141.Final") {
                          exclude 'io.netty:netty-common'
                      }
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void pinsEntryKeepingItsExclusionsWhenAnotherEntryLacksTheNewVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion") {
                          exclude("io.netty:netty-common")
                      }
                      dependency("com.example:no-such-artifact:$nettyVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.136.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:4.1.141.Final") {
                          exclude("io.netty:netty-common")
                      }
                      dependency("com.example:no-such-artifact:$nettyVersion")
                  }
              }
              """
          )
        );
    }

    @Disabled("A version given as a literal isn't upgraded again by a later recipe in the same run; a dependencies {} line on main stops the same way")
    @Test
    void pinnedEntryFollowsALaterUpgradeInTheSameRunWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.110.Final", null),
            new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.115.Final", null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.100.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.100.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:4.1.115.Final"
                      dependency "com.example:no-such-artifact:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByConfiguredDependencySetEntryWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependencySet("com.fasterxml.jackson.core:${jacksonVersion}") {
                          entry 'jackson-annotations'
                          entry('jackson-core') { exclude 'org.example:legacy' }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByConfiguredDependencySetEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependencySet("com.fasterxml.jackson.core:$jacksonVersion") {
                          entry("jackson-annotations")
                          entry("jackson-core") { exclude("org.example:legacy") }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByPlainDependencyAndSpringDependencyManagementEntryWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              ext.jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${project.jacksonVersion}"
                  }
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${project.jacksonVersion}"
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              ext.jacksonVersion = '2.17.3'

              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  }
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${project.jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptVariableSharedByPlainDependencyAndSpringDependencyManagementEntryWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:$jacksonVersion")
                  }
              }

              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val jacksonVersion = "2.17.3"

              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-annotations:2.21")
                  }
              }

              dependencies {
                  implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion")
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "$version", "${rootProject.version}"})
    void doesNotUpgradeSpringDependencyManagementEntryOfTheBuildsOwnVersionWithGroovyDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:%s"
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=4.1.100.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${project.version}", "$version", "${rootProject.version}"})
    void doesNotUpgradeSpringDependencyManagementEntryOfTheBuildsOwnVersionWithKotlinDSL(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:%s")
                  }
              }
              """.formatted(versionRef)
          ),
          properties(
            """
              version=4.1.100.Final
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"4.1.141.Final", "4.1.139.Final"})
    void doesNotDowngradeVariableOfSpringDependencyManagementEntryWithGroovyDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", newVersion, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyVersion = '4.1.141.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"4.1.141.Final", "4.1.139.Final"})
    void doesNotDowngradeVariableOfSpringDependencyManagementEntryWithKotlinDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", newVersion, null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyVersion = "4.1.141.Final"

              dependencyManagement {
                  dependencies {
                      dependency("io.netty:netty-codec-http:$nettyVersion")
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency \"io.netty:netty-handler:${nettyVersion}\"",
      "dependency \"io.netty:netty-codec-http:${nettyVersion}-x\"",
      "dependency \"${nettyGroup}:netty-codec-http:${nettyVersion}\"",
      "dependency \"io.netty:netty-codec-http:4.1.${nettyPatch}\""
    })
    void doesNotChangeVariableOfUntargetedOrPartlyInterpolatedSpringDependencyManagementEntryWithGroovyDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def nettyGroup = 'io.netty'
              def nettyVersion = '4.1.136.Final'
              def nettyPatch = '136.Final'

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "dependency(\"io.netty:netty-handler:$nettyVersion\")",
      "dependency(\"io.netty:netty-codec-http:$nettyVersion-x\")",
      "dependency(\"$nettyGroup:netty-codec-http:$nettyVersion\")",
      "dependency(\"io.netty:netty-codec-http:4.1.$nettyPatch\")"
    })
    void doesNotChangeVariableOfUntargetedOrPartlyInterpolatedSpringDependencyManagementEntryWithKotlinDSL(String entry) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-codec-http", "4.1.141.Final", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val nettyGroup = "io.netty"
              val nettyVersion = "4.1.136.Final"
              val nettyPatch = "136.Final"

              dependencyManagement {
                  dependencies {
                      %s
                  }
              }
              """.formatted(entry)
          )
        );
    }

    @Test
    void upgradesVariableSharedWithSpringDependencyManagementEntryOfAppliedScriptWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.jetbrains.kotlin", "*", "latest.patch", null)),
          buildGradle(
            """
              buildscript {
                  ext.kotlinVersion = '1.8.21'
                  repositories { mavenCentral() }
                  dependencies {
                      classpath "org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion"
                  }
              }
              plugins {
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'
              """,
            """
              buildscript {
                  ext.kotlinVersion = '1.8.22'
                  repositories { mavenCentral() }
                  dependencies {
                      classpath "org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion"
                  }
              }
              plugins {
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'
              """
          ),
          buildGradle(
            """
              dependencyManagement {
                  dependencies {
                      dependency "org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion"
                  }
              }
              """,
            spec -> spec.path("dependencies.gradle")
          )
        );
    }

    @Test
    void upgradesGradlePropertySharedWithSpringDependencyManagementEntryOfScriptNoProjectAppliesWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("*", "*", "latest.patch", null)),
          properties(
            """
              springBootVersion=3.0.12
              """,
            """
              springBootVersion=3.0.13
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              buildscript {
                  repositories { mavenCentral() }
                  dependencies {
                      classpath "org.springframework.boot:spring-boot-gradle-plugin:$springBootVersion"
                  }
              }
              """
          ),
          buildGradle(
            """
              dependencyManagement {
                  dependencies {
                      dependency "org.springframework.boot:spring-boot-starter:$springBootVersion"
                  }
              }
              """,
            spec -> spec.path("gradle/dependency-management.gradle")
          )
        );
    }

    @Test
    void keepsVariableOfSpringDependencyManagementEntryAlreadyOnTheNewestPatchWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          properties("caffeineVersion=2.8.8", spec -> spec.path("gradle.properties")),
          buildGradle(
            """
              dependencies {
                  implementation "com.github.ben-manes.caffeine:jcache:2.8.8"
              }
              """,
            spec -> spec.path("a-deps.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              apply from: 'a-deps.gradle'
              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                      dependency "com.github.ben-manes.caffeine:jcache:${caffeineVersion}"
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.1.0.Final", "latest.release"})
    void leavesSpringDependencyManagementEntryOfSubprojectsBlockAloneWithGroovyDSL(String newVersion) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("javax.validation", "validation-api", newVersion, null)),
          settingsGradle("include 'a'"),
          buildGradle(
            """
              plugins { id 'io.spring.dependency-management' version '1.1.7' apply false }
              ext.validationVersion = '2.0.1.Final'

              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'io.spring.dependency-management'
                  repositories { mavenCentral() }
                  dependencyManagement {
                      dependencies {
                          dependency "javax.validation:validation-api:${validationVersion}"
                          dependency "com.example.unpublished:private-api:${validationVersion}"
                      }
                  }
              }
              """
          ),
          buildGradle("", spec -> spec.path("a/build.gradle"))
        );
    }

    @Test
    void selectsFromManagedVersionForDeclarationWithoutVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def caffeineVersion = '2.8.0'

              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine'
              }

              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                      dependency "com.github.ben-manes.caffeine:jcache:${caffeineVersion}"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }

              def caffeineVersion = '2.8.8'

              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine'
              }

              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                      dependency "com.github.ben-manes.caffeine:jcache:${caffeineVersion}"
                  }
              }
              """
          )
        );
    }

    @Test
    void selectsFromManagedVersionForDeclarationWithoutVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val caffeineVersion = "2.8.0"

              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine")
              }

              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                      dependency("com.github.ben-manes.caffeine:jcache:$caffeineVersion")
                  }
              }
              """,
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }

              val caffeineVersion = "2.8.8"

              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine")
              }

              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                      dependency("com.github.ben-manes.caffeine:jcache:$caffeineVersion")
                  }
              }
              """
          )
        );
    }

    @Test
    void selectsLiteralSpringDependencyManagementEntryFromItsOwnVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.4.0')
                  implementation 'com.github.ben-manes.caffeine:caffeine'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.4.0')
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'com.github.ben-manes.caffeine:caffeine:2.9.0'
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
                  dependencies {
                      dependency 'com.github.ben-manes.caffeine:caffeine:2.9.3'
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void selectsLiteralSpringDependencyManagementEntryFromItsOwnVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:2.4.0"))
                  implementation("com.github.ben-manes.caffeine:caffeine")
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:2.4.0"))
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.8")
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:2.9.0")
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
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:2.9.3")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void upgradesLiteralSpringDependencyManagementEntryAnotherProjectResolvesAboveWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.17.3", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.4.0')
                  implementation 'com.fasterxml.jackson.core:jackson-databind'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'com.fasterxml.jackson.core:jackson-databind:2.17.0'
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
                  dependencies {
                      dependency 'com.fasterxml.jackson.core:jackson-databind:2.17.3'
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void upgradesLiteralSpringDependencyManagementEntryAnotherProjectResolvesAboveWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.17.3", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.4.0"))
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-databind:2.17.0")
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
                  dependencies {
                      dependency("com.fasterxml.jackson.core:jackson-databind:2.17.3")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void ignoresPartlyInterpolatedSpringDependencyManagementEntryOfAnotherProjectWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              def caffeinePatch = '0'
              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:2.8.${caffeinePatch}"
                  }
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency 'com.github.ben-manes.caffeine:caffeine:2.9.0'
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
                  dependencies {
                      dependency 'com.github.ben-manes.caffeine:caffeine:2.9.3'
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void ignoresPartlyInterpolatedSpringDependencyManagementEntryOfAnotherProjectWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              val caffeinePatch = "0"
              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:2.8.$caffeinePatch")
                  }
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:2.9.0")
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
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:2.9.3")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void doesNotDowngradeSpringDependencyManagementEntryGivenALiteralVersionWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          properties("caffeineVersion=2.9.3", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          buildGradle(""),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  dependencies {
                      dependency "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                      dependency "com.github.ben-manes.caffeine:jcache:${caffeineVersion}"
                  }
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void doesNotDowngradeSpringDependencyManagementEntryGivenALiteralVersionWithKotlinDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "latest.patch", null)),
          properties("caffeineVersion=2.9.3", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a', 'b'"),
          buildGradleKts(""),
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.0")
              }
              """,
            """
              plugins { java }
              repositories { mavenCentral() }
              dependencies {
                  implementation("com.github.ben-manes.caffeine:caffeine:2.8.8")
              }
              """,
            spec -> spec.path("a/build.gradle.kts")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("io.spring.dependency-management") version "1.1.7"
              }
              repositories { mavenCentral() }
              val caffeineVersion: String by project

              dependencyManagement {
                  dependencies {
                      dependency("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                      dependency("com.github.ben-manes.caffeine:jcache:$caffeineVersion")
                  }
              }
              """,
            spec -> spec.path("b/build.gradle.kts")
          )
        );
    }

    @Test
    void detachesSpringDependencyManagementEntryWhoseVariableASubprojectsBlockEntrySharesWithGroovyDSL() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          properties("jacksonVersion=2.17.3", spec -> spec.path("gradle.properties")),
          settingsGradle("include 'a'"),
          buildGradle(
            """
              plugins { id 'io.spring.dependency-management' version '1.1.7' apply false }
              subprojects {
                  apply plugin: 'java'
                  apply plugin: 'io.spring.dependency-management'
                  repositories { mavenCentral() }
                  dependencyManagement {
                      dependencies {
                          dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                      }
                  }
              }
              """
          ),
          buildGradle(
            """
              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  }
              }
              """,
            """
              dependencyManagement {
                  dependencies {
                      dependency "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  }
              }
              """,
            spec -> spec.path("a/build.gradle")
          )
        );
    }

    @Test
    void laterRecipeUpgradesSpringDependencyManagementEntryDetachedFromSharedVariable() {
        // jackson-core has no version 2.20, so the variable can't move
        String build = """
          plugins {
              id 'java'
              id 'io.spring.dependency-management' version '1.1.7'
          }
          repositories { mavenCentral() }

          def jacksonVersion = '2.17.3'

          dependencyManagement {
              dependencies {
                  dependency "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  dependency "com.fasterxml.jackson.core:jackson-annotations:%s"
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.20", null),
            new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)
          ),
          buildGradle(build.formatted("${jacksonVersion}"), build.formatted("2.21"))
        );
    }

    @Test
    void springBoot3xBomDepManagementLatestPatch() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.0'
              }
              repositories {
                  mavenCentral()
              }
              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.boot:spring-boot-dependencies:3.1.0"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.0'
              }
              repositories {
                  mavenCentral()
              }
              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.boot:spring-boot-dependencies:3.1.12"
                  }
              }
              """
          )
        );
    }
}
