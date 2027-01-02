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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.test.RewriteTest.toRecipe;

class UpgradeTransitiveDependencyVersionTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec
          .beforeRecipe(withToolingApi())
          .recipe(new UpgradeTransitiveDependencyVersion(
            "com.fasterxml*", "jackson-core", "2.12.5", null, "CVE-2024-BAD", null));
    }

    @DocumentExample
    @Test
    void addConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void addConstraintWithApplyFrom() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void addConstraintForDependenciesDeclaredInMultipleConfigurationsThatExtendFromDifferentResolvableConfigurations() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  compileOnly 'org.openrewrite:rewrite-java:7.0.0'
                  runtimeOnly 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      runtimeOnly('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                      compileOnly('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  compileOnly 'org.openrewrite:rewrite-java:7.0.0'
                  runtimeOnly 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"compileOnly", "implementation", "runtimeOnly", "testCompileOnly", "testImplementation", "testRuntimeOnly"})
    void updatesExistingConstraints(String configurationName) {
        rewriteRun(spec ->
            spec.recipe(new UpgradeTransitiveDependencyVersion(
              "com.thoughtworks.xstream", "xstream", "1.4.21", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      %1$s 'com.thoughtworks.xstream:xstream:1.4.17'
                  }
              }

              dependencies {
                  %1$s 'org.springframework.cloud:spring-cloud-starter-netflix-eureka-client:4.2.0'
              }
              """.formatted(configurationName),
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      %1$s 'com.thoughtworks.xstream:xstream:1.4.21'
                  }
              }

              dependencies {
                  %1$s 'org.springframework.cloud:spring-cloud-starter-netflix-eureka-client:4.2.0'
              }
              """.formatted(configurationName)
          )
        );
    }

    @Test
    void includedDefaultConfigurationsReceiveRuntimeConstraints() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeTransitiveDependencyVersion(
              "org.apache.commons", "commons-lang3", "3.14.0", null, null, List.of("compileOnly", "runtimeOnly"))),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  compileOnly 'org.apache.activemq:artemis-jakarta-server:2.28.0'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }
              dependencies {
                  constraints {
                      compileOnly('org.apache.commons:commons-lang3:3.14.0')
                  }

                  compileOnly 'org.apache.activemq:artemis-jakarta-server:2.28.0'
              }
              """
          )
        );
    }

    @Test
    void customConfiguration() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }
              configurations.create("foo")
              repositories { mavenCentral() }

              dependencies {
                  foo 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                id 'java'
              }
              configurations.create("foo")
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      foo('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  foo 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void customNonTransitiveConfigurationCannotAddConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }
              configurations {
                  foo {
                      transitive = false
                  }
              }
              repositories { mavenCentral() }

              dependencies {
                  foo 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void addConstraintAddsSameArtifactsInSameConfigurationAsSingleConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  implementation 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
              }
              """,
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  implementation 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
              }
              """
          )
        );
    }

    @Test
    void addConstraintAddsSameArtifactsInDifferentConfigurationAsSingleConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  runtimeOnly 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
              }
              """,
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  runtimeOnly 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
              }
              """
          )
        );
    }

    @Test
    void addConstraintAddsUnrelatedConfigurationsForSameArtifact() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
                id 'ear'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  runtimeOnly 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
                  earlib 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
              }
              """,
            """
              plugins {
                id 'java'
                id 'ear'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      earlib('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  runtimeOnly 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
                  earlib 'com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:2.8.9'
              }
              """
          )
        );
    }

    @Test
    void updateConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.0') {
                          because 'some reason'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Disabled("String interpolation with inline properties is not yet supported")
    @Test
    void updateConstraintGStringInterpolation() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              def jacksonVersion = "2.12.0"

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion") {
                          because 'some reason'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              def jacksonVersion = "2.12.5"

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion") {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void updateConstraintInPropertiesFile() {
        rewriteRun(
          properties(
            """
              jacksonVersion=2.12.0
              """,
            """
              jacksonVersion=2.12.5
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion") {
                          because 'some reason'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion") {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void updateConstraintInPropertiesFileMapNotation() {
        rewriteRun(
          properties(
            """
              jacksonVersion=2.12.0
              """,
            """
              jacksonVersion=2.12.5
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation group: "com.fasterxml.jackson.core", name: "jackson-core", version: jacksonVersion, {
                          because 'some reason'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation group: "com.fasterxml.jackson.core", name: "jackson-core", version: jacksonVersion, {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void kotlinDslUpdateConstraintInPropertiesFile() {
        rewriteRun(
          properties(
            """
              jacksonVersion=2.12.0
              """,
            """
              jacksonVersion=2.12.5
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradleKts(
            """
              plugins {
                `java-library`
              }
              repositories { mavenCentral() }

              val jacksonVersion: String by project
              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion") {
                          because("some reason")
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """,
            """
              plugins {
                `java-library`
              }
              repositories { mavenCentral() }

              val jacksonVersion: String by project
              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:$jacksonVersion") {
                          because("CVE-2024-BAD")
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """
          )
        );
    }

    @Test
    void updateConstraintAddingBecause() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("org.openrewrite:rewrite-core:7.0.0")
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.0')
                      implementation("org.openrewrite:rewrite-xml:7.0.0")
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("org.openrewrite:rewrite-core:7.0.0")
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                      implementation("org.openrewrite:rewrite-xml:7.0.0")
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void addConstraintToExistingConstraintsBlock() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void addConstraintToConfigurationNotExtendingAnything() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'ear' }
              repositories { mavenCentral() }

              dependencies {
                  earlib 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                  }
              }
              """,
            """
              plugins { id 'ear' }
              repositories { mavenCentral() }

              dependencies {
                  earlib 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      earlib('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/382")
    @Test
    void updateStrictlyVersionConstraint() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.0') {
                          version {
                              strictly('2.12.0')
                          }
                          because 'security'
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          version {
                              strictly('2.12.5')
                          }
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/382")
    @Test
    void updateStrictlyVersionConstraintWithoutVersionInString() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core') {
                          because 'security'
                          version {
                              strictly('2.12.0')
                          }
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                          version {
                              strictly('2.12.5')
                          }
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void updateStrictlyVersionConstraintAddingBecause() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.0') {
                          version {
                              strictly('2.12.0')
                          }
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          version {
                              strictly('2.12.5')
                          }
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void updateConstraintAddingBecauseKeepsRejectedVersions() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.0') {
                          version {
                              reject('2.11.0')
                          }
                      }
                  }
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          version {
                              reject('2.11.0')
                          }
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void addConstraintToNonTransitiveExtendingTransitiveConfiguration() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'ear' }
              repositories { mavenCentral() }
              configurations.earlib.extendsFrom configurations.deploy
              dependencies {
                  earlib 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                  }
              }
              """,
            """
              plugins { id 'ear' }
              repositories { mavenCentral() }
              configurations.earlib.extendsFrom configurations.deploy
              dependencies {
                  earlib 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      earlib('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void constraintDoesNotGetAddedToNonTransitiveNonExtendingConfiguration() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'ear' }
              repositories { mavenCentral() }
              dependencies {
                  deploy 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4228")
    @Test
    void constraintDoesNotGetAddedInsideConstraint() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeTransitiveDependencyVersion("com.fasterxml.jackson.core", "jackson-core", "2.12.5", null, "CVE-2024-BAD", null)),
          //language=groovy
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation("org.apache.logging.log4j:log4j-core") {
                          version {
                              strictly("2.17.0")
                          }
                          because 'security'
                      }
                  }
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
                  implementation 'org.openrewrite:rewrite-java:7.0.0'

                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                      implementation("org.apache.logging.log4j:log4j-core") {
                          version {
                              strictly("2.17.0")
                          }
                          because 'security'
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void useResolutionStrategyWhenSpringDependencyManagementPluginIsPresent() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.5'
              }
              repositories { mavenCentral() }

              dependencies {

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.5'
              }
              repositories { mavenCentral() }

              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-core') {
                          details.useVersion('2.12.5')
                          details.because('CVE-2024-BAD')
                      }
                  }
              }

              dependencies {

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    /**
     * spring-boot-dependencies imports the log4j BOM at {@code ${log4j2.version}}, so overriding that project
     * property is how Spring documents moving every log4j artifact, and no resolution rule is needed.
     */
    @Test
    void overrideBomPropertyWhenSpringDependencyManagementPluginImportsBom() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "org.apache.logging.log4j", "log4j-core", "2.17.1", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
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
                  implementation 'org.springframework.boot:spring-boot-starter-log4j2'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['log4j2.version'] = '2.17.1'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-log4j2'
              }
              """
          )
        );
    }

    @Test
    void updateBomPropertyInPropertiesFile() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "org.apache.logging.log4j", "log4j-core", "2.17.1", null, null, null)),
          properties(
            """
              log4j2.version=2.16.0
              """,
            """
              log4j2.version=2.17.1
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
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
                  implementation 'org.springframework.boot:spring-boot-starter-log4j2'
              }
              """
          )
        );
    }

    @Test
    void resolutionRuleOverridesBomManagedVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "org.springframework.boot", "spring-boot-autoconfigure", "2.5.8", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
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

                  implementation 'org.springframework.boot:spring-boot-starter:2.5.6'
              }
              """,
            """
              plugins {
                  id 'java'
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

              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.springframework.boot' && details.requested.name == 'spring-boot-autoconfigure') {
                          details.useVersion('2.5.8')
                      }
                  }
              }

              dependencies {

                  implementation 'org.springframework.boot:spring-boot-starter:2.5.6'
              }
              """
          )
        );
    }

    @Test
    void upgradesSharingABomPropertyDeclareItOnceAtTheHigherVersion() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeTransitiveDependencyVersion("org.apache.logging.log4j", "log4j-core", "2.17.1", null, null, null),
            new UpgradeTransitiveDependencyVersion("org.apache.logging.log4j", "log4j-api", "2.17.0", null, null, null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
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
                  implementation 'org.springframework.boot:spring-boot-starter-log4j2'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['log4j2.version'] = '2.17.1'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:2.5.7'
                  }
              }

              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-log4j2'
              }
              """
          )
        );
    }

    @Test
    void useResolutionStrategyWithApplyFromWhenSpringDependencyManagementPluginIsPresent() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.5'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.5'
              }
              repositories { mavenCentral() }
              apply from: 'dependencies.gradle'

              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.fasterxml.jackson.core' && details.requested.name == 'jackson-core') {
                          details.useVersion('2.12.5')
                          details.because('CVE-2024-BAD')
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void addConstraintForTransitiveDependencyManagedByPlatform() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "com.fasterxml*", "jackson-core", "2.13.0", null, "CVE-2024-BAD", null)),
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.13.0') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation platform('org.springframework.boot:spring-boot-dependencies:2.5.7')
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void noChangesIfDependencyIsAlsoPresentOnProject() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation('com.fasterxml.jackson.core:jackson-core:2.12.0')
                  implementation('com.fasterxml.jackson.core:jackson-databind:2.12.0')
              }
              """
          )
        );
    }

    @Test
    void kotlinDslAddConstraint() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                `java-library`
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """,
            """
              plugins {
                `java-library`
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.5") {
                          because("CVE-2024-BAD")
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """
          )
        );
    }

    @Test
    void kotlinDslUpdateConstraint() {
        rewriteRun(
          buildGradleKts(
            """
              plugins { id("java") }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.0") {
                          because("some reason")
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """,
            """
              plugins { id("java") }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.5") {
                          because("CVE-2024-BAD")
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """
          )
        );
    }

    @Test
    void kotlinDslUpdateConstraintAddingBecause() {
        rewriteRun(
          buildGradleKts(
            """
              plugins { id("java") }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("org.openrewrite:rewrite-core:7.0.0")
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.0")
                      implementation("org.openrewrite:rewrite-xml:7.0.0")
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """,
            """
              plugins { id("java") }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("org.openrewrite:rewrite-core:7.0.0")
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.5") {
                          because("CVE-2024-BAD")
                      }
                      implementation("org.openrewrite:rewrite-xml:7.0.0")
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """
          )
        );
    }

    @Test
    void kotlinDslUpdateRequireVersionConstraintAddingBecause() {
        rewriteRun(
          buildGradleKts(
            """
              plugins { id("java") }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.0") {
                          version {
                              require("2.12.0")
                              reject("2.11.0")
                          }
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """,
            """
              plugins { id("java") }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:2.12.5") {
                          version {
                              require("2.12.5")
                              reject("2.11.0")
                          }
                          because("CVE-2024-BAD")
                      }
                  }

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """
          )
        );
    }

    @Test
    void kotlinDslUseResolutionStrategyWhenSpringDependencyManagementPluginIsPresent() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
                  id("io.spring.dependency-management") version "1.1.5"
              }
              repositories { mavenCentral() }

              dependencies {

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """,
            """
              plugins {
                  `java-library`
                  id("io.spring.dependency-management") version "1.1.5"
              }
              repositories { mavenCentral() }

              configurations.all {
                  resolutionStrategy.eachDependency {
                      if (requested.group == "com.fasterxml.jackson.core" && requested.name == "jackson-core") {
                          useVersion("2.12.5")
                          because("CVE-2024-BAD")
                      }
                  }
              }

              dependencies {

                  implementation("org.openrewrite:rewrite-java:7.0.0")
              }
              """
          )
        );
    }

    @Test
    void canHandleNullScannedAccumulator() {
        var updateClassgraph = new UpgradeTransitiveDependencyVersion("io.github.classgraph", "classgraph", "4.8.112", null, null, null);
        var updateJackson = new UpgradeTransitiveDependencyVersion("com.fasterxml*", "jackson-core", "2.12.5", null, "CVE-2024-BAD", null);
        rewriteRun(
          spec -> spec.recipe(new ScanningAccumulatedUpgradeRecipe(updateClassgraph, updateJackson)),
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-core:2.12.5') {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          )
        );
    }

    @Test
    void canUseAnyWildcardForMultipleMatchingArtifactIds() {
        rewriteRun(spec ->
            spec.recipe(new UpgradeTransitiveDependencyVersion("org.apache.tomcat.embed", "*", "10.1.42", null, null, null)),
          buildGradle(
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-tomcat:3.3.12'
              }
              """,
            """
              plugins {
                id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('org.apache.tomcat.embed:tomcat-embed-core:10.1.42')
                      implementation('org.apache.tomcat.embed:tomcat-embed-el:10.1.42')
                      implementation('org.apache.tomcat.embed:tomcat-embed-websocket:10.1.42')
                  }

                  implementation 'org.springframework.boot:spring-boot-starter-tomcat:3.3.12'
              }
              """
          )
        );
    }

    @Test
    void doesNotAddRedundantConstraintWhenImplementationAlreadyHasIt() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeTransitiveDependencyVersion(
              "com.fasterxml.jackson.core", "jackson-databind", "2.12.5", null, null, List.of("testImplementation"))),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation 'com.fasterxml.jackson.core:jackson-databind:2.12.5'
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  testImplementation 'org.junit.jupiter:junit-jupiter:5.9.0'
              }
              """
          )
        );
    }

    @Test
    void replacesTestImplementationConstraintWithImplementation() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeTransitiveDependencyVersion(
              "com.fasterxml.jackson.core", "jackson-databind", "2.12.5", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      testImplementation 'com.fasterxml.jackson.core:jackson-databind:2.12.5'
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  testImplementation 'org.junit.jupiter:junit-jupiter:5.9.0'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('com.fasterxml.jackson.core:jackson-databind:2.12.5')
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
                  testImplementation 'org.junit.jupiter:junit-jupiter:5.9.0'
              }
              """
          )
        );
    }

    @Test
    void updateConstraintForVersionInSettings() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:${gradle.jacksonVersion}") {
                          because 'some reason'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation("com.fasterxml.jackson.core:jackson-core:${gradle.jacksonVersion}") {
                          because 'CVE-2024-BAD'
                      }
                  }

                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """
          ),
          settingsGradle(
            """
              gradle.ext {
                  jacksonVersion = '2.12.0'
              }
              """,
            """
              gradle.ext {
                  jacksonVersion = '2.12.5'
              }
              """
          )
        );
    }

    @Test
    void noChangesIfDependencyIsAlsoPresentOnProjectForVersionInSettings() {
        rewriteRun(
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${gradle.jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-databind:${gradle.jacksonVersion}"
              }
              """
          ),
          settingsGradle(
            """
              gradle.ext {
                  jacksonVersion = '2.12.0'
              }
              """
          )
        );
    }

    @Test
    void upgradeDependencyVersionBeforeApplyingTheUpgradeTransitiveDependencyVersion() {
        rewriteRun(
          // We use an imperative recipe rather than a declarative recipeList, because in a declarative recipeList, all recipes perform their scanning phase first and only then perform their editing phase.
          // In this test case, we want the UpgradeTransitiveDependencyVersion recipe to scan and edit based on the output of the first recipe’s changes,
          // to reflect a recipe downstream that uses this kind of setup.
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                  if (tree instanceof G.CompilationUnit) {
                      // A recipe that updates an existing dependency in the Gradle build file.
                      // That dependency itself declares the one targeted by UpgradeTransitiveDependencyVersion as a transitive dependency.
                      // In this case, "org.openrewrite:rewrite-java" has "com.fasterxml.jackson.core:jackson-databind" as a transitive dependency.
                      var upgrade = new UpgradeDependencyVersion("org.openrewrite", "rewrite-java", "8.0.0", null);
                      UpgradeDependencyVersion.DependencyVersionState acc = upgrade.getInitialValue(ctx);
                      upgrade.getScanner(acc).visit(tree, ctx);
                      tree = upgrade.getVisitor(acc).visit(tree, ctx);

                      // Use the changed tree as input for a UpgradeTransitiveDependencyVersion run
                      var upgradeTransitive = new UpgradeTransitiveDependencyVersion("com.fasterxml.jackson.core", "jackson-databind", "2.15.1", null, null, null);
                      UpgradeTransitiveDependencyVersion.DependencyVersionState accTransitive2 = upgradeTransitive.getInitialValue(ctx);
                      upgradeTransitive.getScanner(accTransitive2).visit(tree, ctx);
                      tree = upgradeTransitive.getVisitor(accTransitive2).visit(tree, ctx);
                  }
                  return super.visit(tree, ctx);
              }
          })),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation 'com.fasterxml.jackson.core:jackson-databind:2.12.0'
                  }
                  implementation 'org.openrewrite:rewrite-java:7.0.0'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation 'com.fasterxml.jackson.core:jackson-databind:2.15.1'
                  }
                  implementation 'org.openrewrite:rewrite-java:8.0.0'
              }
              """
          )
        );
    }

    @Test
    void noConstraintWhenEarlierRecipeAlreadyUpgradesTransitiveDependency() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("ch.qos.logback", "logback-classic", "1.3.16", null),
            new UpgradeTransitiveDependencyVersion("ch.qos.logback", "logback-core", "1.3.16", null, null, null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'ch.qos.logback:logback-classic:1.3.12'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'ch.qos.logback:logback-classic:1.3.16'
              }
              """
          )
        );
    }

    @Test
    void addConstraintWhenEarlierRecipeUpgradesTransitiveDependencyToOlderVersion() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("ch.qos.logback", "logback-classic", "1.3.14", null),
            new UpgradeTransitiveDependencyVersion("ch.qos.logback", "logback-core", "1.3.16", null, null, null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'ch.qos.logback:logback-classic:1.3.12'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('ch.qos.logback:logback-core:1.3.16')
                  }

                  implementation 'ch.qos.logback:logback-classic:1.3.14'
              }
              """
          )
        );
    }

    @Test
    void noConstraintWhenAnotherDependencyBringsInOlderVersion() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("org.apache.commons", "commons-csv", "1.14.0", null),
            new UpgradeTransitiveDependencyVersion("commons-io", "commons-io", "2.18.0", null, null, null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.apache.poi:poi-ooxml:5.3.0'
                  implementation 'org.apache.commons:commons-csv:1.11.0'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.apache.poi:poi-ooxml:5.3.0'
                  implementation 'org.apache.commons:commons-csv:1.14.0'
              }
              """
          )
        );
    }

    @Test
    void constrainOnlyArtifactsEarlierRecipeDidNotUpgrade() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("net.minidev", "accessors-smart", "2.5.1", null),
            new UpgradeTransitiveDependencyVersion("org.ow2.asm", "asm*", "9.6", null, null, null)
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation 'org.jacoco:org.jacoco.core:0.8.8'
                  implementation 'net.minidev:accessors-smart:2.4.9'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('org.ow2.asm:asm-tree:9.6')
                      implementation('org.ow2.asm:asm-analysis:9.6')
                      implementation('org.ow2.asm:asm-commons:9.6')
                  }

                  implementation 'org.jacoco:org.jacoco.core:0.8.8'
                  implementation 'net.minidev:accessors-smart:2.5.1'
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                GradleProject gradleProject = cu.getMarkers().findFirst(GradleProject.class).orElseThrow();
                assertThat(gradleProject.getConfiguration("implementation").getConstraints())
                  .extracting(GradleDependencyConstraint::getArtifactId)
                  .containsExactlyInAnyOrder("asm-analysis", "asm-commons", "asm-tree");
            })
          )
        );
    }

    @Test
    void constraintOnArtifactSharingAPrefixDoesNotStandInForIt() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion("org.ow2.asm", "asm", "9.6", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('org.ow2.asm:asm-tree:9.6')
                  }

                  implementation 'net.minidev:accessors-smart:2.4.9'
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  constraints {
                      implementation('org.ow2.asm:asm:9.6')
                      implementation('org.ow2.asm:asm-tree:9.6')
                  }

                  implementation 'net.minidev:accessors-smart:2.4.9'
              }
              """
          )
        );
    }

    /**
     * This test verifies that the recipe correctly prevents downgrading transitive dependencies.
     * <ul>
     * <li>jackson-dataformat-xml:2.18.0 brings in jackson-databind:2.18.0 transitively.</li>
     * <li>jackson-datatype-jsr310:2.15.3 brings in jackson-databind:2.15.3 transitively.</li>
     * </ul>
     *  When trying to "upgrade" to 2.15.0 (which would be a downgrade), the recipe should
     *  make no changes to avoid downgrading the transitive dependency.
     */
    @Test
    void doesNotDowngradeTransitiveDependencyVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "com.fasterxml.jackson.core", "jackson-databind", "2.15.0", null, null, null)),
          buildGradle(
            """
            plugins {
                id 'java'
            }
            repositories { mavenCentral() }

            dependencies {
                implementation 'com.fasterxml.jackson.dataformat:jackson-dataformat-xml:2.18.0'
                implementation 'com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.15.3'
            }
            """
          )
        );
    }

    @EqualsAndHashCode(callSuper = false)
    @Value
    public static class ScanningAccumulatedUpgradeRecipe extends ScanningRecipe<UpgradeTransitiveDependencyVersion.DependencyVersionState> {
        String displayName = "Accumulation-scanned recipe";

        String description = "Some recipes hava loop to determine all updates and add them to the scanner. This cycle/recipe only can update for the provided dependency.";

        private final UpgradeTransitiveDependencyVersion scanAlsoFor;
        private final UpgradeTransitiveDependencyVersion upgradeDependency;

        @Override
        public UpgradeTransitiveDependencyVersion.DependencyVersionState getInitialValue(ExecutionContext ctx) {
            return new UpgradeTransitiveDependencyVersion.DependencyVersionState();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(UpgradeTransitiveDependencyVersion.DependencyVersionState acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    if (tree instanceof SourceFile) {
                        tree = scanAlsoFor.getScanner(acc).visit(tree, ctx);
                        tree = upgradeDependency.getScanner(acc).visit(tree, ctx);
                    }
                    return tree;
                }
            };
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(UpgradeTransitiveDependencyVersion.DependencyVersionState acc) {
            return upgradeDependency.getVisitor(acc);
        }
    }

    @Nested
    class WithoutGradleModel implements RewriteTest {

        @Override
        public void defaults(RecipeSpec spec) {
            spec.afterRecipe(matchesRealGradle());
            spec.recipe(new UpgradeTransitiveDependencyVersion(
              "com.fasterxml*", "jackson-core", "2.12.5", null, "CVE-2024-BAD", null));
        }

        @Test
        void noChangeWithoutGradleProjectMarker() {
            rewriteRun(
              buildGradle(
                """
                  plugins {
                      id 'java'
                  }
                  repositories { mavenCentral() }

                  dependencies {
                      implementation 'org.openrewrite:rewrite-java:7.0.0'
                  }
                  """
              )
            );
        }
    }

    @Nested
    class OnGradle8 implements RewriteTest {

        // Kotlin 1.7's Gradle plugin, the last to add kotlin-stdlib-jdk8, uses SelfResolvingDependency, which Gradle 9 removed
        // gradle-pitest-plugin 1.15 reads ReportingExtension#baseDir, which Gradle 9 removed
        @Override
        public void defaults(RecipeSpec spec) {
            spec.afterRecipe(matchesRealGradle());
            spec
              .beforeRecipe(withToolingApi("8.14.5"))
              .recipe(new UpgradeTransitiveDependencyVersion(
                "com.fasterxml*", "jackson-core", "2.12.5", null, "CVE-2024-BAD", null));
        }

        /**
         * When a Gradle plugin (like the Kotlin JVM plugin) provides dependencies directly without user declaration,
         * we can still add constraints for those dependencies.
         */
        @Test
        void kotlinDslAddConstraintForPluginProvidedDependency() {
            rewriteRun(
              spec -> spec
                .recipe(new UpgradeTransitiveDependencyVersion(
                  "org.jetbrains.kotlin", "kotlin-stdlib", "2.1.0", null, "CVE-2022-24329", List.of("implementation"))),
              buildGradleKts(
                """
                  plugins {
                      kotlin("jvm") version "1.7.21"
                  }
                  repositories { mavenCentral() }
                  """,
                """
                  plugins {
                      kotlin("jvm") version "1.7.21"
                  }
                  repositories { mavenCentral() }

                  dependencies {
                      constraints {
                          implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.0") {
                              because("CVE-2022-24329")
                          }
                      }
                  }
                  """
              )
            );
        }

        /**
         * When a Gradle plugin (like the Kotlin JVM plugin) provides transitive dependencies directly without user declaration,
         * we can still add constraints for those dependencies.
         */
        @Test
        void groovyDslAddConstraintForPluginProvidedTransitiveDependency() {
            rewriteRun(
              spec -> spec
                .recipe(new UpgradeTransitiveDependencyVersion(
                  "org.jetbrains.kotlin", "kotlin-stdlib", "2.1.0", null, "CVE-2022-24329", List.of("implementation"))),
              buildGradle(
                """
                  plugins {
                      id 'org.jetbrains.kotlin.jvm' version '1.7.21'
                  }
                  repositories { mavenCentral() }
                  """,
                """
                  plugins {
                      id 'org.jetbrains.kotlin.jvm' version '1.7.21'
                  }
                  repositories { mavenCentral() }

                  dependencies {
                      constraints {
                          implementation('org.jetbrains.kotlin:kotlin-stdlib:2.1.0') {
                              because 'CVE-2022-24329'
                          }
                      }
                  }
                  """
              )
            );
        }

        /**
         * Makes no changes when a Gradle plugin (like the Kotlin JVM plugin) provides a direct dependency.
         */
        @Test
        void doesNotAddConstraintForPluginProvidedDirectDependency() {
            rewriteRun(
              spec -> spec
                .recipe(new UpgradeTransitiveDependencyVersion(
                  "org.jetbrains.kotlin", "kotlin-stdlib-jdk8", "1.9.0", null, "CVE-2022-24329", null)),
              buildGradle(
                """
                  plugins {
                      id 'org.jetbrains.kotlin.jvm' version '1.7.21'
                  }
                  repositories { mavenCentral() }
                  """
              )
            );
        }

        @Test
        void noIncludedConfigurationsReceiveAllConstraints() {
            rewriteRun(
              spec -> spec
                .recipe(new UpgradeTransitiveDependencyVersion(
                  "org.apache.commons", "commons-lang3", "3.14.0", null, null, null)),
              buildGradle(
                """
                  plugins {
                      id 'info.solidsoft.pitest' version '1.15.0'
                      id 'java'
                  }
                  repositories { mavenCentral() }
                  dependencies {
                      testImplementation 'org.apache.activemq:artemis-jakarta-server:2.28.0'
                  }
                  """,
                """
                  plugins {
                      id 'info.solidsoft.pitest' version '1.15.0'
                      id 'java'
                  }
                  repositories { mavenCentral() }
                  dependencies {
                      constraints {
                          testImplementation('org.apache.commons:commons-lang3:3.14.0')
                          pitest('org.apache.commons:commons-lang3:3.14.0')
                      }

                      testImplementation 'org.apache.activemq:artemis-jakarta-server:2.28.0'
                  }
                  """
              )
            );
        }

        @Test
        void includedConfigurationsReceiveOnlyConfiguredConstraints() {
            rewriteRun(
              spec -> spec
                .recipe(new UpgradeTransitiveDependencyVersion(
                  "org.apache.commons", "commons-lang3", "3.14.0", null, null, List.of("pitest"))),
              buildGradle(
                """
                  plugins {
                      id 'info.solidsoft.pitest' version '1.15.0'
                      id 'java'
                  }
                  repositories { mavenCentral() }
                  dependencies {
                      testImplementation 'org.apache.activemq:artemis-jakarta-server:2.28.0'
                  }
                  """,
                """
                  plugins {
                      id 'info.solidsoft.pitest' version '1.15.0'
                      id 'java'
                  }
                  repositories { mavenCentral() }
                  dependencies {
                      constraints {
                          pitest('org.apache.commons:commons-lang3:3.14.0')
                      }

                      testImplementation 'org.apache.activemq:artemis-jakarta-server:2.28.0'
                  }
                  """
              )
            );
        }
    }

    @Test
    void springDependencyManagementLeavesUnrelatedConstraintsAlone() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "org.reactivestreams", "reactive-streams", "1.0.4", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'io.dropwizard:dropwizard-dependencies:2.0.28'
                  }
              }

              dependencies {
                  constraints {
                      // jcache (transitive) - keep with caffeine
                      implementation("com.github.ben-manes.caffeine:jcache:2.9.3")
                      // checker-compat-qual (transitive)
                      implementation("org.checkerframework:checker-compat-qual:2.5.5")
                  }
                  implementation 'org.jooq:jooq:3.14.0'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'io.dropwizard:dropwizard-dependencies:2.0.28'
                  }
              }

              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.reactivestreams' && details.requested.name == 'reactive-streams') {
                          details.useVersion('1.0.4')
                      }
                  }
              }

              dependencies {
                  constraints {
                      // jcache (transitive) - keep with caffeine
                      implementation("com.github.ben-manes.caffeine:jcache:2.9.3")
                      // checker-compat-qual (transitive)
                      implementation("org.checkerframework:checker-compat-qual:2.5.5")
                  }
                  implementation 'org.jooq:jooq:3.14.0'
              }
              """
          )
        );
    }

    @Test
    void springDependencyManagementKeepsCommentsInItsDependenciesBlock() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion(
            "com.github.ben-manes.caffeine", "caffeine", "2.9.3", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext.caffeineVersion = '2.8.8'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  dependencies {
                      // version controlled via caffeineVersion
                      // all modules share the same version
                      dependency "com.github.ben-manes.caffeine:guava:${caffeineVersion}"
                  }
              }

              dependencies {
                  implementation 'com.github.ben-manes.caffeine:guava'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext.caffeineVersion = '2.8.8'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  dependencies {
                      // version controlled via caffeineVersion
                      // all modules share the same version
                      dependency "com.github.ben-manes.caffeine:guava:${caffeineVersion}"
                  }
              }

              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'com.github.ben-manes.caffeine' && details.requested.name == 'caffeine') {
                          details.useVersion('2.9.3')
                      }
                  }
              }

              dependencies {
                  implementation 'com.github.ben-manes.caffeine:guava'
              }
              """
          )
        );
    }

    @Test
    void ruleLeavesConstraintOfRaisedBomPropertyAlone() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeTransitiveDependencyVersion("org.slf4j", "jul-to-slf4j", "1.7.36", null, null, null),
            new UpgradeTransitiveDependencyVersion("org.reactivestreams", "reactive-streams", "1.0.4", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['slf4j.version'] = '1.7.30'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'io.dropwizard:dropwizard-dependencies:2.0.28'
                  }
              }

              dependencies {
                  constraints {
                      implementation('org.slf4j:slf4j-api:1.7.30')
                  }
                  implementation 'io.dropwizard:dropwizard-logging:2.0.28'
                  implementation 'org.jooq:jooq:3.14.0'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['slf4j.version'] = '1.7.36'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'io.dropwizard:dropwizard-dependencies:2.0.28'
                  }
              }

              configurations.all {
                  resolutionStrategy.eachDependency { details ->
                      if (details.requested.group == 'org.reactivestreams' && details.requested.name == 'reactive-streams') {
                          details.useVersion('1.0.4')
                      }
                  }
              }

              dependencies {
                  constraints {
                      implementation('org.slf4j:slf4j-api:1.7.30')
                  }
                  implementation 'io.dropwizard:dropwizard-logging:2.0.28'
                  implementation 'org.jooq:jooq:3.14.0'
              }
              """
          )
        );
    }

    @Test
    void raisesBomPropertyThatOverridesAnUpgradedPlatform() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("io.dropwizard.metrics", "*", "4.2.40", null),
            new UpgradeTransitiveDependencyVersion("io.dropwizard.metrics", "*", "4.2.40", null, null, null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'io.dropwizard:dropwizard-dependencies:2.0.28'
                  }
              }

              dependencies {
                  implementation platform('io.dropwizard.metrics:metrics-bom:4.1.29')
                  implementation 'io.dropwizard:dropwizard-metrics:2.0.28'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['metrics4.version'] = '4.2.40'

              repositories {
                  mavenCentral()
              }

              dependencyManagement {
                  imports {
                      mavenBom 'io.dropwizard:dropwizard-dependencies:2.0.28'
                  }
              }

              dependencies {
                  implementation platform('io.dropwizard.metrics:metrics-bom:4.2.40')
                  implementation 'io.dropwizard:dropwizard-metrics:2.0.28'
              }
              """
          )
        );
    }
}
