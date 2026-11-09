/*
 * Copyright 2024 the original author or authors.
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
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.notComparedWithRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.java.Assertions.mavenProject;

@SuppressWarnings("GroovyAssignabilityCheck")
class RemoveRedundantDependencyVersionsTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
          .recipe(new RemoveRedundantDependencyVersions(null, null, null));
    }

    @DocumentExample
    @Test
    void literal() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3")
              }
              """
          )
        );
    }

    @Test
    void mapEntry() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform(group: "org.springframework.boot", name: "spring-boot-dependencies", version: "3.3.3"))
                  implementation(group: "org.apache.commons", name: "commons-lang3", version: "3.14.0")
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform(group: "org.springframework.boot", name: "spring-boot-dependencies", version: "3.3.3"))
                  implementation(group: "org.apache.commons", name: "commons-lang3")
              }
              """
          )
        );
    }

    @Test
    void mapLiteral() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation([group: "org.apache.commons", name: "commons-lang3", version: "3.14.0"])
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation([group: "org.apache.commons", name: "commons-lang3"])
              }
              """
          )
        );
    }

    @Test
    void enforcedPlatform() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(enforcedPlatform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(enforcedPlatform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3")
              }
              """
          )
        );
    }

    @Test
    void platformUsingMapEntry() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(enforcedPlatform(group: "org.springframework.boot", name: "spring-boot-dependencies", version: "3.3.3"))
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(enforcedPlatform(group: "org.springframework.boot", name: "spring-boot-dependencies", version: "3.3.3"))
                  implementation("org.apache.commons:commons-lang3")
              }
              """
          )
        );
    }

    @Test
    void freestandingScript() {
        rewriteRun(
          buildGradle(
            """
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """,
            """
              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3")
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id("java")
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Test
    void removeUnneededConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  constraints {
                      implementation('org.springframework:spring-core:6.2.1') {
                          because 'Gradle is resolving 6.2.2 already, this constraint has no effect and can be removed'
                      }
                  }
                  implementation 'org.springframework.boot:spring-boot:3.4.2'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot:3.4.2'
              }
              """
          )
        );
    }

    @Test
    void keepStrictConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  constraints {
                      implementation('org.springframework:spring-core:6.2.1!!') {
                          because 'The !! forces the usage of 6.2.1'
                      }
                  }
                  implementation 'org.springframework.boot:spring-boot:3.4.2'
              }
              """
          )
        );
    }

    @Test
    void keepConstraintWithConfigurationBlock() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation('org.springframework:spring-jcl:6.2.1') {
                          because 'We tested with 6.2.2'
                          version {
                              reject '6.2.3'
                          }
                      }
                  }
                  implementation 'org.springframework.boot:spring-boot:3.4.2'
              }
              """
          )
        );
    }

    @Test
    void keepConstraintWithReasonThatStillHasEffect() {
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
                  constraints {
                      implementation("org.apache.logging.log4j:log4j-api:2.24.1") {
                          because("CVE-2021-44228")
                      }
                  }
                  implementation("org.apache.logging.log4j:log4j-core:2.24.0")
                  testImplementation("org.apache.logging.log4j:log4j-core:2.24.3")
              }
              """
          )
        );
    }

    @Test
    void keepConstraintForSubprojectsThatResolveAnOlderVersion() {
        rewriteRun(
          settingsGradle("include 'a'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              allprojects {
                  apply plugin: 'java'
                  repositories {
                      mavenCentral()
                  }
              }
              subprojects {
                  dependencies {
                      constraints {
                          implementation('org.springframework:spring-core:6.2.1') {
                              because 'CVE-2024-38820'
                          }
                      }
                  }
              }
              dependencies {
                  implementation 'org.springframework:spring-core:6.2.2'
              }
              """
          ),
          mavenProject("a", buildGradle(
            """
              dependencies {
                  implementation 'org.springframework:spring-core:6.2.0'
              }
              """
          ))
        );
    }

    @Test
    void keepConstraintForConsumersWhenOnlyTestsResolveANewerVersion() {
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
                  constraints {
                      api('org.springframework:spring-core:6.2.1') {
                          because 'CVE-2024-38820'
                      }
                  }
                  testImplementation 'org.springframework:spring-core:6.2.2'
              }
              """
          )
        );
    }

    @Test
    void removeTestConstraintWhenTestsResolveANewerVersion() {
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
                  constraints {
                      testImplementation('org.springframework:spring-core:6.2.1') {
                          because 'CVE-2024-38820'
                      }
                  }
                  testImplementation 'org.springframework:spring-core:6.2.2'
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
                  testImplementation 'org.springframework:spring-core:6.2.2'
              }
              """
          )
        );
    }

    @EnumSource(value = RemoveRedundantDependencyVersions.Comparator.class, names = {"ANY", "LT", "LTE"})
    @ParameterizedTest
    void keepConstraintWithReasonThatTakesEffectOnceVersionIsLowered(RemoveRedundantDependencyVersions.Comparator comparator) {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, comparator)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation('org.springframework:spring-core:6.1.13') {
                          because 'CVE-2024-38820'
                      }
                  }
                  // BOM `spring-boot-dependencies:3.3.3` describes `spring-core:6.1.12`
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-core:6.1.14'
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation('org.springframework:spring-core:6.1.13') {
                          because 'CVE-2024-38820'
                      }
                  }
                  // BOM `spring-boot-dependencies:3.3.3` describes `spring-core:6.1.12`
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.3.3')
                  implementation 'org.springframework:spring-core'
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"10.9.0!!", "10.+", "[10.0,10.10.0]", "latest.release"})
    void keepConstraintWithStrictOrDynamicVersion(String version) {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation 'org.flywaydb:flyway-core:%s'
                  }
                  implementation 'org.flywaydb:flyway-sqlserver:10.10.0'
              }
              """.formatted(version)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.17.0!!", "2.16.+", "[2.16,2.17.0]"})
    void keepStrictOrDynamicVersionThatPlatformManages(String version) {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform('com.fasterxml.jackson:jackson-bom:2.17.2')
                  implementation 'com.fasterxml.jackson.core:jackson-databind:%s'
              }
              """.formatted(version)
          )
        );
    }

    @Test
    void keepPlatformThatAlsoArrivesTransitively() {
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
                  implementation(platform("com.fasterxml.jackson:jackson-bom:2.17.2"))
                  testImplementation(platform("com.fasterxml.jackson:jackson-bom:2.17.2")) {
                      because("Tests need it too")
                  }
                  implementation("com.fasterxml.jackson.core:jackson-databind")
              }
              """
          )
        );
    }

    @Test
    void keepDirectDependencyThatAlsoArrivesTransitively() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  // BOM `spring-boot-dependencies:3.3.3` describes `spring-webmvc:6.1.12`
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.springframework.boot:spring-boot-starter-web-services:3.3.3")
                  implementation("org.springframework:spring-webmvc:6.1.11")
              }
              """,
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  // BOM `spring-boot-dependencies:3.3.3` describes `spring-webmvc:6.1.12`
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.springframework.boot:spring-boot-starter-web-services")
                  implementation("org.springframework:spring-webmvc")
              }
              """
          )
        );
    }

    @Test
    void keepDirectDependencyWithHigherVersionNumberIfDependencyIsLoadedTransitivelyWithLowerVersionNumber() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  // Without explicit spring-webmvc:6.2.8 gradle would resolve 6.2.7
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.springframework.boot:spring-boot-starter-web-services:3.3.3")
                  implementation("org.springframework:spring-webmvc:6.2.8")
              }
              """,
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  // Without explicit spring-webmvc:6.2.8 gradle would resolve 6.2.7
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.springframework.boot:spring-boot-starter-web-services")
                  implementation("org.springframework:spring-webmvc:6.2.8")
              }
              """
          )
        );
    }

    @Test
    void handleSeveralPlatformDependencies() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                   implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                   implementation(platform("org.springframework.cloud:spring-cloud-dependencies:2024.0.0"))
                   implementation("org.springframework.boot:spring-boot-starter-web-services")
                   implementation("org.springframework.cloud:spring-cloud-starter-config")
                   implementation("org.springframework:spring-webmvc:6.1.10")
                   implementation("org.springframework.boot:spring-boot-starter-actuator:3.3.3")
                   implementation("com.fasterxml.jackson.core:jackson-databind:2.17.0")
                   implementation("org.springframework.cloud:spring-cloud-starter-netflix-eureka-client:4.1.0")
                   implementation("org.springframework.cloud:spring-cloud-starter-openfeign:4.1.1")
                   implementation("org.springframework.cloud:spring-cloud-starter-gateway:4.1.2")
              }
              """,
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                   implementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                   implementation(platform("org.springframework.cloud:spring-cloud-dependencies:2024.0.0"))
                   implementation("org.springframework.boot:spring-boot-starter-web-services")
                   implementation("org.springframework.cloud:spring-cloud-starter-config")
                   implementation("org.springframework:spring-webmvc")
                   implementation("org.springframework.boot:spring-boot-starter-actuator")
                   implementation("com.fasterxml.jackson.core:jackson-databind:2.17.0")
                   implementation("org.springframework.cloud:spring-cloud-starter-netflix-eureka-client")
                   implementation("org.springframework.cloud:spring-cloud-starter-openfeign")
                   implementation("org.springframework.cloud:spring-cloud-starter-gateway")
              }
              """
          )
        );
    }

    @Test
    void transitiveConfiguration() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  api(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """,
            """
              plugins {
                  id "java-library"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  api(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
                  implementation("org.apache.commons:commons-lang3")
              }
              """
          )
        );
    }

    @Test
    void unmanagedDependency() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.apache.commons:commons-lang3:3.14.0")

                  testImplementation(platform("org.springframework.boot:spring-boot-dependencies:3.3.3"))
              }
              """
          )
        );
    }

    @Test
    void keepUnmanagedDirectDependencyThatAlsoArrivesTransitively() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation('org.flywaydb:flyway-sqlserver:10.10.0')
                  runtimeOnly('org.flywaydb:flyway-core:10.10.0')
              }
              """
          )
        );
    }

    @Test
    void keepUnmanagedDirectDependencyIfDependencyIsLoadedTransitivelyHasNoVersion() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation('org.flywaydb:flyway-sqlserver')
                  runtimeOnly('org.flywaydb:flyway-core')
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
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  constraints {
                      implementation("org.springframework:spring-core:6.2.1") {
                          because("Gradle is resolving 6.2.2 already, this constraint has no effect and can be removed")
                      }
                  }
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.4.2"))
                  implementation("org.springframework.boot:spring-boot:3.4.2")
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
                  implementation(platform("org.springframework.boot:spring-boot-dependencies:3.4.2"))
                  implementation("org.springframework.boot:spring-boot")
              }
              """
          )
        );
    }

    @Test
    void differentScope() {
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
                  constraints {
                      testImplementation("org.junit.jupiter:junit-jupiter-api:5.9.0")
                  }
                  testImplementation(platform("org.junit:junit-bom:5.10.1"))
                  testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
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
                  testImplementation(platform("org.junit:junit-bom:5.10.1"))
                  testImplementation("org.junit.jupiter:junit-jupiter")
              }
              """
          )
        );
    }

    @Test
    void removeRepeatedDependency() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.openrewrite:rewrite-core:8.56.0")
                  implementation("org.openrewrite:rewrite-core:8.55.0")
                  implementation("org.openrewrite:rewrite-core:8.56.0")
                  testImplementation group: "org.hamcrest", name: "hamcrest", version: "2.2"
                  testImplementation group: "org.hamcrest", name: "hamcrest", version: "2.1"
                  testRuntimeOnly "org.objenesis:objenesis"
                  testRuntimeOnly "org.objenesis:objenesis"
                  testRuntimeOnly group: "org.ow2.asm", name: "asm"
                  testRuntimeOnly group: "org.ow2.asm", name: "asm"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.openrewrite:rewrite-core:8.56.0")
                  testImplementation group: "org.hamcrest", name: "hamcrest", version: "2.2"
                  testRuntimeOnly "org.objenesis:objenesis"
                  testRuntimeOnly group: "org.ow2.asm", name: "asm"
              }
              """
          )
        );
    }

    @Test
    void keepsDuplicatesWithoutASingleUnconditionalNewest() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  testRuntimeOnly "org.hamcrest:hamcrest:2.1"
                  if (project.hasProperty("newerHamcrest")) {
                      testRuntimeOnly "org.hamcrest:hamcrest:2.2"
                  }

                  testRuntimeOnly "org.objenesis:objenesis:3.3"
                  testRuntimeOnly "org.objenesis:objenesis:3.3"
                  testRuntimeOnly "org.objenesis:objenesis:3.3.0"

                  testRuntimeOnly "org.ow2.asm:asm:9.7"
                  testRuntimeOnly "org.ow2.asm:asm:9.7-dev"

                  testRuntimeOnly "org.ow2.asm:asm-tree"
                  testRuntimeOnly "org.ow2.asm:asm-tree:9.7"

                  testRuntimeOnly "org.hamcrest:hamcrest-core:1.1"
                  testRuntimeOnly "org.hamcrest:hamcrest-core:1.01"

                  testRuntimeOnly "org.ow2.asm:asm-util:9.7"
                  testRuntimeOnly "org.ow2.asm:asm-util:9.9999999999999999999"
              }
              """
          )
        );
    }

    @Test
    void keepsSameDependencyInAnotherConfiguration() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              configurations {
                  mockitoAgent
                  instrumentation
              }

              dependencies {
                  testImplementation "org.mockito:mockito-core:5.24.0"
                  mockitoAgent("org.mockito:mockito-core:5.24.0") {
                      transitive = false
                  }

                  testRuntimeOnly "org.hamcrest:hamcrest:2.2"
                  instrumentation "org.hamcrest:hamcrest:2.2"
              }
              """
          )
        );
    }

    @Test
    void keepsSameModuleWithAnotherArtifactOrVariant() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              def osdetector = [classifier: "linux-x86_64"]
              dependencies {
                  runtimeOnly "org.lwjgl:lwjgl:3.3.4:natives-linux"
                  runtimeOnly "org.lwjgl:lwjgl:3.3.4:natives-windows"

                  testRuntimeOnly group: "org.lwjgl", name: "lwjgl", version: "3.3.4", classifier: "natives-linux"
                  testRuntimeOnly group: "org.lwjgl", name: "lwjgl", version: "3.3.4", classifier: "natives-windows"

                  testRuntimeOnly "io.netty:netty-tcnative-boringssl-static:2.0.69.Final"
                  testRuntimeOnly "io.netty:netty-tcnative-boringssl-static:2.0.69.Final:${osdetector.classifier}"

                  testRuntimeOnly "org.hamcrest:hamcrest:2.1@jar"
                  testRuntimeOnly "org.hamcrest:hamcrest:2.2"

                  testRuntimeOnly group: "org.ow2.asm", name: "asm", version: "9.6", configuration: "runtime"
                  testRuntimeOnly group: "org.ow2.asm", name: "asm", version: "9.7"

                  implementation platform("org.junit:junit-bom:5.10.1")
                  implementation "org.junit:junit-bom:5.10.0"
              }
              """
          )
        );
    }

    @Test
    void keepsDuplicatesWithConfigurationBlockOrRichVersion() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  testImplementation "org.mockito:mockito-core:5.24.0"
                  testImplementation("org.mockito:mockito-core:5.24.0") {
                      transitive = false
                  }

                  testRuntimeOnly "org.hamcrest:hamcrest:2.1"
                  testRuntimeOnly "org.hamcrest:hamcrest:2.2"
                  testRuntimeOnly "org.hamcrest:hamcrest:2.2!!"
                  testRuntimeOnly "org.hamcrest:hamcrest:[2.0,3.0)"

                  testRuntimeOnly "org.objenesis:objenesis:3.4"
                  testRuntimeOnly "org.objenesis:objenesis:3.4!!3.3"
              }
              """
          )
        );
    }

    @Test
    void keepsRepeatedDependencyOutsideGroupPattern() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions("org.springframework.boot", null, null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.openrewrite:rewrite-core:8.56.0")
                  implementation("org.openrewrite:rewrite-core:8.55.0")
              }
              """
          )
        );
    }

    @Test
    void keepSameDependencyInUnrelatedConfigurations() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions("io.awspring.cloud", null, null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation platform("io.awspring.cloud:spring-cloud-aws-dependencies:3.3.1")
                  compileOnly("org.projectlombok:lombok:1.18.24")
                  annotationProcessor("org.projectlombok:lombok:1.18.24")
              }
              """
          )
        );
    }

    @Test
    void keepRepeatedDependencyNotMatchingPattern() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions("io.awspring.cloud", null, null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.openrewrite:rewrite-core:8.56.0")
                  implementation("org.openrewrite:rewrite-core:8.55.0")
              }
              """
          )
        );
    }

    @Test
    void removeRepeatedDependencyInSameConfigurationOnly() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  compileOnly("org.projectlombok:lombok:1.18.24")
                  annotationProcessor("org.projectlombok:lombok:1.18.24")
                  compileOnly("org.projectlombok:lombok:1.18.24")
                  annotationProcessor("org.projectlombok:lombok:1.18.22")
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  compileOnly("org.projectlombok:lombok:1.18.24")
                  annotationProcessor("org.projectlombok:lombok:1.18.24")
              }
              """
          )
        );
    }

    @Test
    void supportSpringBootDependenciesPlugin() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java"
                  id("org.springframework.boot") version "3.5.6"
                  id("io.spring.dependency-management") version "1.1.7"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation('org.springframework.boot:spring-boot')
                  implementation("org.apache.commons:commons-lang3:3.14.0")
                  implementation("org.openrewrite:rewrite-core:8.62.0")
                  implementation("javax.validation:validation-api:2.0.0.Final")
                  implementation("org.openrewrite.recipe:rewrite-quarkus:2.25.1")
              }

              dependencyManagement {
                  dependencies {
                      dependency("javax.validation:validation-api:2.0.1.Final")
                      dependencySet('org.openrewrite:8.62.2') {
                          entry 'rewrite-core'
                      }
                  }
                  imports {
                      mavenBom "org.openrewrite.recipe:rewrite-recipe-bom:3.14.1"
                  }
              }
              """,
            """
              plugins {
                  id "java"
                  id("org.springframework.boot") version "3.5.6"
                  id("io.spring.dependency-management") version "1.1.7"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation('org.springframework.boot:spring-boot')
                  implementation("org.apache.commons:commons-lang3")
                  implementation("org.openrewrite:rewrite-core")
                  implementation("javax.validation:validation-api")
                  implementation("org.openrewrite.recipe:rewrite-quarkus")
              }

              dependencyManagement {
                  dependencies {
                      dependency("javax.validation:validation-api:2.0.1.Final")
                      dependencySet('org.openrewrite:8.62.2') {
                          entry 'rewrite-core'
                      }
                  }
                  imports {
                      mavenBom "org.openrewrite.recipe:rewrite-recipe-bom:3.14.1"
                  }
              }
              """
          )
        );
    }

    @Test
    void complexExample() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE))
            .beforeRecipe(notComparedWithRealGradle("Gradle's jvm-test-suite plugin adds junit-platform-launcher, which the marker does not record")),
          buildGradle(
            """
            group = 'org.openrewrite'

            buildscript {
                ext {
                    springBootVersion = '3.5.0'
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    classpath("org.springframework.boot:spring-boot-gradle-plugin:${springBootVersion}")
                }
            }

            apply plugin: 'java'
            apply plugin: 'jacoco'
            apply plugin: 'maven-publish'
            apply plugin: 'org.springframework.boot'
            apply plugin: 'io.spring.dependency-management'

            repositories {
                mavenCentral()
            }

            test {
                useJUnitPlatform()
            }

            dependencies {
                // Core dependencies
                implementation('org.springframework.boot:spring-boot-configuration-processor')
                implementation('org.springframework.boot:spring-boot-starter-webflux')
                implementation('org.springframework.boot:spring-boot-starter-actuator')
                implementation('org.springframework.boot:spring-boot')
                implementation('org.springframework.boot:spring-boot-autoconfigure')
                implementation('org.springframework.boot:spring-boot-starter-logging')
                implementation('org.springframework.cloud:spring-cloud-starter-gateway-server-webflux:4.3.0')
                implementation('io.projectreactor.netty:reactor-netty-http:1.1.13')    //CVE-2023-34062
                implementation('io.projectreactor:reactor-core')
                implementation('org.springframework:spring-web:6.2.8') //CVE-2024-38809
                implementation('org.springframework:spring-context')
                implementation('org.springframework:spring-test')
                implementation('org.springframework.security:spring-security-crypto:6.3.9') //CVE-2024-38827 CVE-2025-22228

                // Netty
                implementation('io.netty:netty-codec-http:4.1.108.Final') // CVE-2024-29025
                implementation('io.netty:netty-common:4.1.118.Final') //CVE-2025-25193
                implementation('io.netty:netty-handler:4.1.118.Final') //CVE-2025-24970

                // Logback
                implementation('ch.qos.logback:logback-core:1.5.13') //CVE-2024-12798
                implementation('ch.qos.logback:logback-classic:1.5.13') //CVE-2024-12798 //CVE-2024-12801
                implementation('net.logstash.logback:logstash-logback-encoder:8.1')

                // Jackson
                implementation('com.fasterxml.jackson.core:jackson-databind:2.19.0')

                // Nimbus JOSE JWT
                implementation('com.nimbusds:nimbus-jose-jwt:10.3')
                implementation('com.nimbusds:nimbus-jose-jwt:9.37.2') // CVE-2024-29025

                // Jakarta Servlet
                implementation('jakarta.servlet:jakarta.servlet-api')

                // Misc
                implementation('org.owasp.encoder:encoder:1.3.1')
                implementation('org.codehaus.janino:janino:3.1.12')
                implementation('commons-validator:commons-validator:1.9.0')
                implementation('commons-beanutils:commons-beanutils:1.11.0') //CVE-2025-48734
                implementation('org.apache.commons:commons-lang3:3.17.0')
                implementation('io.micrometer:context-propagation:1.1.3')
                implementation('org.bouncycastle:bcprov-jdk18on:1.78') //CVE-2024-29857

                // Lombok
                implementation('org.projectlombok:lombok:1.18.38')
                compileOnly('org.projectlombok:lombok')
                annotationProcessor('org.projectlombok:lombok:1.18.38')
                annotationProcessor('org.projectlombok:lombok')

                // Chaos Monkey
                implementation('de.codecentric:chaos-monkey-spring-boot:3.2.2')
                implementation('org.springframework:spring-aspects')
                implementation('org.springframework.boot:spring-boot-actuator-autoconfigure')

                // Test dependencies
                testImplementation('org.springframework.boot:spring-boot-starter-test')
                testImplementation('org.wiremock:wiremock-standalone:3.13.0')
                testImplementation('io.projectreactor:reactor-test:3.7.6')
                testImplementation('org.hamcrest:hamcrest:3.0')
                testImplementation('org.springframework.boot:spring-boot-starter-web')
            }
            """,
            """
            group = 'org.openrewrite'

            buildscript {
                ext {
                    springBootVersion = '3.5.0'
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    classpath("org.springframework.boot:spring-boot-gradle-plugin:${springBootVersion}")
                }
            }

            apply plugin: 'java'
            apply plugin: 'jacoco'
            apply plugin: 'maven-publish'
            apply plugin: 'org.springframework.boot'
            apply plugin: 'io.spring.dependency-management'

            repositories {
                mavenCentral()
            }

            test {
                useJUnitPlatform()
            }

            dependencies {
                // Core dependencies
                implementation('org.springframework.boot:spring-boot-configuration-processor')
                implementation('org.springframework.boot:spring-boot-starter-webflux')
                implementation('org.springframework.boot:spring-boot-starter-actuator')
                implementation('org.springframework.boot:spring-boot')
                implementation('org.springframework.boot:spring-boot-autoconfigure')
                implementation('org.springframework.boot:spring-boot-starter-logging')
                implementation('org.springframework.cloud:spring-cloud-starter-gateway-server-webflux:4.3.0')
                implementation('io.projectreactor.netty:reactor-netty-http')    //CVE-2023-34062
                implementation('io.projectreactor:reactor-core')
                implementation('org.springframework:spring-web:6.2.8') //CVE-2024-38809
                implementation('org.springframework:spring-context')
                implementation('org.springframework:spring-test')
                implementation('org.springframework.security:spring-security-crypto') //CVE-2024-38827 CVE-2025-22228

                // Netty
                implementation('io.netty:netty-codec-http') // CVE-2024-29025
                implementation('io.netty:netty-common') //CVE-2025-25193
                implementation('io.netty:netty-handler') //CVE-2025-24970

                // Logback
                implementation('ch.qos.logback:logback-core') //CVE-2024-12798
                implementation('ch.qos.logback:logback-classic') //CVE-2024-12798 //CVE-2024-12801
                implementation('net.logstash.logback:logstash-logback-encoder:8.1')

                // Jackson
                implementation('com.fasterxml.jackson.core:jackson-databind')

                // Nimbus JOSE JWT
                implementation('com.nimbusds:nimbus-jose-jwt:10.3')

                // Jakarta Servlet
                implementation('jakarta.servlet:jakarta.servlet-api')

                // Misc
                implementation('org.owasp.encoder:encoder:1.3.1')
                implementation('org.codehaus.janino:janino')
                implementation('commons-validator:commons-validator:1.9.0')
                implementation('commons-beanutils:commons-beanutils:1.11.0') //CVE-2025-48734
                implementation('org.apache.commons:commons-lang3')
                implementation('io.micrometer:context-propagation')
                implementation('org.bouncycastle:bcprov-jdk18on:1.78') //CVE-2024-29857

                // Lombok
                implementation('org.projectlombok:lombok')
                compileOnly('org.projectlombok:lombok')
                annotationProcessor('org.projectlombok:lombok')

                // Chaos Monkey
                implementation('de.codecentric:chaos-monkey-spring-boot:3.2.2')
                implementation('org.springframework:spring-aspects')
                implementation('org.springframework.boot:spring-boot-actuator-autoconfigure')

                // Test dependencies
                testImplementation('org.springframework.boot:spring-boot-starter-test')
                testImplementation('org.wiremock:wiremock-standalone:3.13.0')
                testImplementation('io.projectreactor:reactor-test')
                testImplementation('org.hamcrest:hamcrest')
                testImplementation('org.springframework.boot:spring-boot-starter-web')
            }
            """
          )
        );
    }

    @Test
    void keepOlderUnmanagedDirectDependencyThatAlsoArrivesTransitively() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  // spring-cloud-starter-gateway-server-webflux:4.30 depends on reactor-netty-http:1.2.6
                  implementation("org.springframework.cloud:spring-cloud-starter-gateway-server-webflux:4.3.0")
                  implementation("io.projectreactor.netty:reactor-netty-http:1.1.13")
              }
              """
          )
        );
    }

    @Test
    void mavenBomWithUnresolvedVariable() {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, RemoveRedundantDependencyVersions.Comparator.GTE)),
          buildGradle(
            """
              plugins {
                  id "java"
                  id("org.springframework.boot") version "3.5.6"
                  id("io.spring.dependency-management") version "1.1.7"
              }

              ext {
                  springCloudVersion = '2024.0.1'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:${springCloudVersion}"
                  }
              }

              dependencies {
                  implementation('org.springframework.boot:spring-boot')
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """,
            """
              plugins {
                  id "java"
                  id("org.springframework.boot") version "3.5.6"
                  id("io.spring.dependency-management") version "1.1.7"
              }

              ext {
                  springCloudVersion = '2024.0.1'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.cloud:spring-cloud-dependencies:${springCloudVersion}"
                  }
              }

              dependencies {
                  implementation('org.springframework.boot:spring-boot')
                  implementation("org.apache.commons:commons-lang3")
              }
              """
          )
        );
    }

    @Test
    void doesNotRemoveEarlyReturnFromClosure() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              subprojects { subproject ->
                  if (subproject.name == 'bom') {
                      return
                  }

                  apply plugin: 'java-library'
              }

              dependencies {
                  implementation("org.apache.commons:commons-lang3:3.14.0")
              }
              """
          )
        );
    }

    @ParameterizedTest
    @EnumSource(value = RemoveRedundantDependencyVersions.Comparator.class, names = {"LT", "LTE", "ANY"})
    void keepsVersionManagedBySpringDependencyManagementEntryWithVersionVariable(RemoveRedundantDependencyVersions.Comparator comparator) {
        rewriteRun(
          spec -> spec.recipe(new RemoveRedundantDependencyVersions(null, null, comparator)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              def nettyVersion = '4.1.141.Final'

              dependencyManagement {
                  dependencies {
                      dependency "io.netty:netty-codec-http:${nettyVersion}"
                  }
              }

              dependencies {
                  implementation 'io.netty:netty-codec-http:4.1.100.Final'
              }
              """
          )
        );
    }
}
