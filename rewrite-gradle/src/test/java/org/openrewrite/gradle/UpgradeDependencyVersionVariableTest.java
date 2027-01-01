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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.InstanceOfAssertFactories.list;
import static org.assertj.core.api.InstanceOfAssertFactories.type;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.maven.MavenCentralMirrorExtension.withMavenCentralMirror;
import static org.openrewrite.properties.Assertions.properties;

class UpgradeDependencyVersionVariableTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null));
    }

    @Test
    void updateVersionInVariable() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              def caffeineVersion = '2.8.8'
              def otherVersion = "latest.release"
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                implementation "com.fasterxml.jackson.core:jackson-databind:$otherVersion"
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              def caffeineVersion = '2.9.3'
              def otherVersion = "latest.release"
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                implementation "com.fasterxml.jackson.core:jackson-databind:$otherVersion"
              }
              """
          )
        );
    }

    /**
     * The shared {@code caffeineVersion} variable is used by the targeted artifact ({@code caffeine}) and
     * by a neighbor ({@code jcache}) that the recipe matcher does not match.
     */
    @ParameterizedTest
    @ValueSource(strings = {
      "def caffeineVersion = 'VERSION'",
      "ext { caffeineVersion = 'VERSION' }"
    })
    void sharedVersionVariableWithUntargetedNeighbour(String variableDeclarationTemplate) {
        String beforeDeclaration = variableDeclarationTemplate.replace("VERSION", "2.8.8");
        String afterDeclaration = variableDeclarationTemplate.replace("VERSION", "2.9.3");
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              %s
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
                implementation "com.github.ben-manes.caffeine:jcache:$caffeineVersion"
              }
              """.formatted(beforeDeclaration),
            """
              plugins {
                id 'java-library'
              }

              %s
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
                implementation "com.github.ben-manes.caffeine:jcache:$caffeineVersion"
              }
              """.formatted(afterDeclaration)
          )
        );
    }

    @Test
    void updateVersionInVariableToRelease() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null)),
          //language=groovy
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              def caffeineVersion = '2.8.0'
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
              }
              """,
            spec -> spec.after(actual ->
              assertThat(actual)
                .containsPattern("def caffeineVersion = '2\\.9\\.\\d+'")
                .actual()
            )
          )
        );
    }

    @Test
    void mapNotationVariable() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              def caffeineVersion = '2.8.8'
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: caffeineVersion
              }
              """,
            """
              plugins {
                id 'java-library'
              }

              def caffeineVersion = '2.9.3'
              repositories {
                mavenCentral()
              }

              dependencies {
                implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: caffeineVersion
              }
              """
          )
        );
    }

    @Test
    void multiComponentVariableReferenceNotation() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val caffeineVersion = "2.8.8"

              dependencies {
                  implementation("com.github.ben-manes.caffeine", "caffeine", caffeineVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val caffeineVersion = "2.9.3"

              dependencies {
                  implementation("com.github.ben-manes.caffeine", "caffeine", caffeineVersion)
              }
              """
          )
        );
    }

    @Test
    void multiComponentVariableReferenceWithExtraProperties() {
        rewriteRun(
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val caffeineVersion = "2.8.8"
              extra["caffeineVersion"] = caffeineVersion

              dependencies {
                  implementation("com.github.ben-manes.caffeine", "caffeine", caffeineVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val caffeineVersion = "2.9.3"
              extra["caffeineVersion"] = caffeineVersion

              dependencies {
                  implementation("com.github.ben-manes.caffeine", "caffeine", caffeineVersion)
              }
              """
          )
        );
    }

    @Test
    void multiComponentVariableReferenceSharedAcrossMultipleDependencies() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.awspring.cloud", "*", "3.4.2", null)),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val awsVersion = "3.3.1"

              dependencies {
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter", awsVersion)
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter-sqs", awsVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val awsVersion = "3.4.2"

              dependencies {
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter", awsVersion)
                  implementation("io.awspring.cloud", "spring-cloud-aws-starter-sqs", awsVersion)
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"$caffeineVersion", "${caffeineVersion}"})
    void mapNotationGStringInterpolation(String stringInterpolationReference) {
        rewriteRun(
          buildGradle(
                  """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              def caffeineVersion = '2.8.8'

              dependencies {
                implementation(group: "com.github.ben-manes.caffeine", name: "caffeine", version: "%s")
              }
              """.formatted(stringInterpolationReference),
                  """
              plugins {
                id 'java-library'
              }

              repositories {
                mavenCentral()
              }

              def caffeineVersion = '2.9.3'

              dependencies {
                implementation(group: "com.github.ben-manes.caffeine", name: "caffeine", version: "%s")
              }
              """.formatted(stringInterpolationReference)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"$caffeineVersion", "${caffeineVersion}"})
    void mapNotationKStringTemplateInterpolation(String stringInterpolationReference) {
        rewriteRun(
          buildGradleKts(
                  """
              plugins {
                `java-library`
              }

              repositories {
                mavenCentral()
              }

              val caffeineVersion = "2.8.8"

              dependencies {
                implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = "%s")
              }
              """.formatted(stringInterpolationReference),
                  """
              plugins {
                `java-library`
              }

              repositories {
                mavenCentral()
              }

              val caffeineVersion = "2.9.3"

              dependencies {
                implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = "%s")
              }
              """.formatted(stringInterpolationReference)
          )
        );
    }

    @Test
    void upgradesVariablesDefinedInExtraProperties() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  caffeineVersion2 = "2.8.8"
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion2}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  caffeineVersion2 = "2.9.3"
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion2}"
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedKotlinValVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation("com.fasterxml.jackson.core", "jackson-annotations", jacksonVersion)
                  implementation("com.fasterxml.jackson.core", "jackson-core", jacksonVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation("com.fasterxml.jackson.core", "jackson-annotations", "2.21")
                  implementation("com.fasterxml.jackson.core", "jackson-core", jacksonVersion)
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedExtProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  jacksonVersion = "2.17.3"
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  jacksonVersion = "2.17.3"
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedVariableInMapNotation() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              def jacksonVersion = "2.17.3"

              dependencies {
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-annotations", version: jacksonVersion
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-core", version: jacksonVersion
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              def jacksonVersion = "2.17.3"

              dependencies {
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-annotations", version: "2.21"
                  implementation group: "com.fasterxml.jackson.core", name: "jackson-core", version: jacksonVersion
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedVariableInKotlinNamedArguments() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-annotations", version = jacksonVersion)
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-core", version = jacksonVersion)
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              val jacksonVersion = "2.17.3"

              dependencies {
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-annotations", version = "2.21")
                  implementation(group = "com.fasterxml.jackson.core", name = "jackson-core", version = jacksonVersion)
              }
              """
          )
        );
    }

    @Test
    void doesNotCorruptSharedGradleProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-annotations", "2.21", null)),
          properties(
            """
              jacksonVersion=2.17.3
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-annotations:${jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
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
                  implementation "com.fasterxml.jackson.core:jackson-annotations:2.21"
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionInExtSubscriptNotation() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext['caffeine.version'] = "2.8.8"

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${findProperty('caffeine.version')}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext['caffeine.version'] = "2.9.3"

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${findProperty('caffeine.version')}"
              }
              """
          )
        );
    }

    @Test
    void upgradesVersionInExtBlockSetMethod() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  set('caffeine.version', "2.8.8")
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${findProperty('caffeine.version')}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  set('caffeine.version', "2.9.3")
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${findProperty('caffeine.version')}"
              }
              """
          )
        );
    }

    @Test
    void upgradesVariablesDefinedInExtraPropertiesInBuildscript() {
        rewriteRun(
          buildGradle(
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.8.8"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.github.ben-manes.caffeine:caffeine:${caffeineVersion}")
                  }
              }
              """,
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.9.3"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.github.ben-manes.caffeine:caffeine:${caffeineVersion}")
                  }
              }
              """,
            spec -> spec.afterRecipe(cu ->
                //noinspection DataFlowIssue
                assertThat(cu.getMarkers().findFirst(GradleProject.class))
                  .get()
                  .asInstanceOf(type(GradleProject.class))
                  .extracting(gp -> gp.getBuildscript().getConfigurations())
                  .asInstanceOf(list(GradleDependencyConfiguration.class))
                  .singleElement()
                  .extracting(conf -> conf.findResolvedDependency("com.github.ben-manes.caffeine", "caffeine"))
                  .isNotNull()
                  .extracting(ResolvedDependency::getVersion)
                  .as("GradleProject model should reflect the updated caffeine version")
                  .isEqualTo("2.9.3"))
          )
        );
    }

    @Test
    void upgradesMultiModuleVariablesDefinedInExtraPropertiesInBuildscript() {
        rewriteRun(
          settingsGradle(
            """
              rootProject.name = 'test'
              include 'module1'
              include 'module2'
              """
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.8.8"
                  }
              }

              repositories {
                  mavenCentral()
              }

              subprojects {
                  apply plugin: 'java'

                  repositories {
                      mavenCentral()
                  }
              }
              """,
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.9.3"
                  }
              }

              repositories {
                  mavenCentral()
              }

              subprojects {
                  apply plugin: 'java'

                  repositories {
                      mavenCentral()
                  }
              }
              """
          ),
          buildGradle(
            """
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:' + caffeineVersion
              }
              """,
            spec -> spec.path("module1/build.gradle")
          ), buildGradle(
            """
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:' + caffeineVersion
              }
              """,
            spec -> spec.path("module2/build.gradle")
          )
        );
    }

    @Test
    void upgradesVariablesDefinedInExtraPropertiesAlsoInBuildscript() {
        rewriteRun(
          buildGradle(
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.8.8"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.github.ben-manes.caffeine:caffeine:${caffeineVersion}")
                  }
              }

              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  caffeineVersion2 = "2.8.8"
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion2}"
              }
              """,
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.9.3"
                  }
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      classpath("com.github.ben-manes.caffeine:caffeine:${caffeineVersion}")
                  }
              }

              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  caffeineVersion2 = "2.9.3"
              }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion2}"
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "$caffeineVersion",
      "${caffeineVersion}",
      "${property('caffeineVersion')}",
      "${project.property('caffeineVersion')}",
      "${findProperty('caffeineVersion')}",
      "${project.findProperty('caffeineVersion')}",
      "${project.properties['caffeineVersion']}"
    })
    void versionInPropertiesFile(String propertyNotation) {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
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
                implementation ("com.github.ben-manes.caffeine:caffeine:%s")
              }
              """.formatted(propertyNotation)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "${property(\"caffeineVersion\")}",
      "${project.property(\"caffeineVersion\")}",
      "${findProperty(\"caffeineVersion\")}",
      "${project.findProperty(\"caffeineVersion\")}"
    })
    void kotlinDslVersionInPropertiesFileUsingPropertyMethod(String propertyNotation) {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
              """,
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
                  implementation("com.github.ben-manes.caffeine:caffeine:%s")
              }
              """.formatted(propertyNotation)
          )
        );
    }

    @Test
    void versionInPropertiesFileNotUpdatedIfNoDependencyVariable() {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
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
                implementation ("com.github.ben-manes.caffeine:caffeine:2.9.3")
              }
              """
          )
        );
    }

    @Test
    void versionInParentAndMultiModulePropertiesFiles() {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
              """,
            spec -> spec.path("gradle.properties")
          ),
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
              """,
            spec -> spec.path("moduleA/gradle.properties")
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
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
              }
              """,
            spec -> spec.path("build.gradle")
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
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void selectsPropertyVersionFromSubprojectRepositoriesInRootSubprojectsBlock() {
        rewriteRun(
          spec -> spec.executionContext(withMavenCentralMirror(new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }))),
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle(
            """
              rootProject.name = 'root'
              include 'app'
              """
          ),
          buildGradle(
            """
              subprojects {
                  apply plugin: 'java-library'

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
                  }
              }
              """
          ),
          buildGradle(
            """
              description = 'app'
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void versionInParentSubprojectDefinitionWithPropertiesFiles() {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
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

              subprojects {
                  repositories {
                      mavenCentral()
                  }

                  apply plugin: "java-library"

                  dependencies {
                    implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
                  }
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("moduleA")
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
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void versionInParentPropertiesFiles() {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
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
              """,
            spec -> spec.path("build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("moduleA")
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
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void versionInParentUsedInChildModules() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                id 'java-library'
              }

              ext {
                caffeineVersion = "2.8.8"
              }

              repositories {
                mavenCentral()
              }
              """,
              """
              plugins {
                id 'java-library'
              }

              ext {
                caffeineVersion = "2.9.3"
              }

              repositories {
                mavenCentral()
              }
              """,
            spec -> spec.path("build.gradle")
          ),
          settingsGradle(
            """
              rootProject.name = 'my-project'
              include("moduleA")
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
                implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @Test
    void versionOnlyInMultiModuleChildPropertiesFiles() {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
              """,
            spec -> spec.path("moduleA/gradle.properties")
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
                implementation ("com.github.ben-manes.caffeine:caffeine:$caffeineVersion")
              }
              """,
            spec -> spec.path("moduleA/build.gradle")
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "caffeineVersion",
      "\"$caffeineVersion\"",
      "\"${caffeineVersion}\"",
      "property('caffeineVersion')",
      "\"${property('caffeineVersion')}\"",
      "\"${project.property('caffeineVersion')}\"",
      "findProperty('caffeineVersion')",
      "\"${findProperty('caffeineVersion')}\"",
      "\"${project.findProperty('caffeineVersion')}\"",
      "project.properties['caffeineVersion']",
      "\"${project.properties['caffeineVersion']}\""
    })
    void mapNotationVariableInPropertiesFile(String propertyNotation) {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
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
                implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: %s
              }
              """.formatted(propertyNotation)
          )
        );
    }

    @Test
    void mapNotationGStringVariableInPropertiesFile() {
        rewriteRun(
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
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
                implementation group: "com.github.ben-manes.caffeine", name: "caffeine", version: "${caffeineVersion}"
              }
              """
          )
        );
    }

    @Test
    void globVersionsInPropertiesFileWithMultipleVersionsOnlyUpdatesCorrectProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "2.8.x", null)),
          properties(
            """
              springBootVersion=3.0.0
              caffeineVersion=2.8.0
              """,
            """
              springBootVersion=3.0.0
              caffeineVersion=2.8.8
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("org.springframework.boot:spring-boot-starter-actuator:${springBootVersion}")
                  implementation("com.github.ben-manes.caffeine:simulator:${caffeineVersion}")
              }
              """
          )
        );
    }

    @Test
    void librariesInMapsOfAppliedScript() {
        rewriteRun(
          buildGradle(
            """
              ext {
                  versions = [:]
                  libs = [:]
              }

              versions += [
                  caffeine: "2.8.8",
                  junit: "4.12"
              ]

              libs += [
                  caffeine: "com.github.ben-manes.caffeine:caffeine:$versions.caffeine",
                  junit: "junit:junit:$versions.junit"
              ]
              """,
            """
              ext {
                  versions = [:]
                  libs = [:]
              }

              versions += [
                  caffeine: "2.9.3",
                  junit: "4.12"
              ]

              libs += [
                  caffeine: "com.github.ben-manes.caffeine:caffeine:$versions.caffeine",
                  junit: "junit:junit:$versions.junit"
              ]
              """,
            spec -> spec.path("gradle/dependencies.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              apply from: "$rootDir/gradle/dependencies.gradle"

              dependencies {
                  implementation libs.caffeine
                  testImplementation libs.junit
              }
              """
          )
        );
    }

    @Test
    void libraryInMapWithLiteralVersion() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.libs = [
                  caffeine: 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              ]

              dependencies {
                  implementation libs.caffeine
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.libs = [
                  caffeine: 'com.github.ben-manes.caffeine:caffeine:2.9.3'
              ]

              dependencies {
                  implementation libs.caffeine
              }
              """
          )
        );
    }

    @Test
    void librariesInMapWithConcatenatedVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "*", "2.9.x", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [caffeine: '2.8.8']
              ext.libs = [
                  caffeine: 'com.github.ben-manes.caffeine:caffeine:' + versions.caffeine,
                  guava: "com.github.ben-manes.caffeine:guava:" + versions.caffeine,
                  jcache: 'com.github.ben-manes.caffeine:jcache:' + '2.8.8'
              ]

              dependencies {
                  implementation libs.caffeine
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [caffeine: '2.9.3']
              ext.libs = [
                  caffeine: 'com.github.ben-manes.caffeine:caffeine:' + versions.caffeine,
                  guava: "com.github.ben-manes.caffeine:guava:" + versions.caffeine,
                  jcache: 'com.github.ben-manes.caffeine:jcache:2.9.3'
              ]

              dependencies {
                  implementation libs.caffeine
              }
              """
          )
        );
    }

    @Test
    void latestPatchOfVariableInScriptPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'gradle/dependencies.gradle'
              """
          ),
          buildGradle(
            """
              def v = '2.8.5'
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$v"
              }
              """,
            """
              def v = '2.8.8'
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$v"
              }
              """,
            spec -> spec.path("gradle/dependencies.gradle")
          )
        );
    }

    @Test
    void latestPatchOfUnknownVersionInScriptPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'gradle/dependencies.gradle'
              """
          ),
          buildGradle(
            """
              def v = System.getProperty('caffeine.version', '2.8.5')
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$v"
              }
              """,
            spec -> spec.path("gradle/dependencies.gradle")
          )
        );
    }

    @Test
    void latestPatchOfLibraryInMap() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [caffeine: '2.8.5']
              ext.libs = [caffeine: "com.github.ben-manes.caffeine:caffeine:$versions.caffeine"]
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [caffeine: '2.8.8']
              ext.libs = [caffeine: "com.github.ben-manes.caffeine:caffeine:$versions.caffeine"]
              """
          )
        );
    }

    @Test
    void latestPatchOfLibraryInMapWithUnknownVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = System.getProperty('caffeine.version', '2.8.5')
              ext.libs = [caffeine: "com.github.ben-manes.caffeine:caffeine:$v"]
              """
          )
        );
    }

    @Test
    void latestPatchOfEachProjectsOwnVersionWithUnpublishedNeighbour() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          settingsGradle("include 'a', 'b'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = System.getProperty('caffeine.version', '2.8.1')
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$v"
                  // Has neither of the newer versions
                  runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = System.getProperty('caffeine.version', '2.8.1')
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:2.8.8"
                  // Has neither of the newer versions
                  runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
              }
              """,
            spec -> spec.path("a/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = System.getProperty('caffeine.version', '2.9.0')
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:$v"
                  // Has neither of the newer versions
                  runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = System.getProperty('caffeine.version', '2.9.0')
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:2.9.3"
                  // Has neither of the newer versions
                  runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void latestPatchOfConstraintStartsFromItsOwnVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = '2.9.0'
              dependencies {
                  constraints {
                      implementation "com.github.ben-manes.caffeine:caffeine:$v"
                  }
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.1'
                  runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = '2.9.0'
              dependencies {
                  constraints {
                      implementation "com.github.ben-manes.caffeine:caffeine:2.9.3"
                  }
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
                  runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
              }
              """
          )
        );
    }

    @Test
    void latestPatchOfLibraryInMapStartsFromItsOwnVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = '2.9.0'
              ext.libs = [
                  caffeine: "com.github.ben-manes.caffeine:caffeine:$v",
                  errorProne: "com.google.errorprone:error_prone_annotations:$v"
              ]
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.1'
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              def v = '2.9.0'
              ext.libs = [
                  caffeine: "com.github.ben-manes.caffeine:caffeine:2.9.3",
                  errorProne: "com.google.errorprone:error_prone_annotations:$v"
              ]
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:2.8.8'
              }
              """
          )
        );
    }

    @Test
    void latestPatchFromSubprojectRepositoriesInSubprojectsBlock() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "latest.patch", null)),
          settingsGradle("include 'a'"),
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  maven { url 'https://repo.gradle.org/gradle/libs-releases' }
              }

              def v = '2.8.5'
              subprojects {
                  apply plugin: 'java'
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      implementation "com.github.ben-manes.caffeine:caffeine:$v"
                      runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
                  }
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  maven { url 'https://repo.gradle.org/gradle/libs-releases' }
              }

              def v = '2.8.5'
              subprojects {
                  apply plugin: 'java'
                  repositories {
                      mavenCentral()
                  }
                  dependencies {
                      implementation "com.github.ben-manes.caffeine:caffeine:2.8.8"
                      runtimeOnly "com.google.errorprone:error_prone_annotations:$v"
                  }
              }
              """
          ),
          buildGradle("", spec -> spec.path("a/build.gradle"))
        );
    }

    @Test
    void libraryInMapSharingVersionWithUnpublishedNeighbour() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [shared: '2.8.8']
              ext.libs = [
                  caffeine: "com.github.ben-manes.caffeine:caffeine:$versions.shared",
                  gson: "com.google.code.gson:gson:$versions.shared"
              ]

              dependencies {
                  implementation libs.caffeine
                  implementation libs.gson
              }
              """,
            """
              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [shared: '2.8.8']
              ext.libs = [
                  caffeine: "com.github.ben-manes.caffeine:caffeine:2.9.3",
                  gson: "com.google.code.gson:gson:$versions.shared"
              ]

              dependencies {
                  implementation libs.caffeine
                  implementation libs.gson
              }
              """
          )
        );
    }

    @Test
    void toolVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.puppycrawl.tools", "checkstyle", "10.20.x", null)),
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
                  toolVersion = '10.20.0'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'checkstyle'
              }

              repositories {
                  mavenCentral()
              }

              checkstyle {
                  toolVersion = '10.20.2'
              }
              """
          )
        );
    }

    @Test
    void toolVersionOfExtension() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.jacoco", "*", "0.8.12", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'jacoco'
              }

              repositories {
                  mavenCentral()
              }

              jacoco.toolVersion = '0.8.11'
              """,
            """
              plugins {
                  id 'java'
                  id 'jacoco'
              }

              repositories {
                  mavenCentral()
              }

              jacoco.toolVersion = '0.8.12'
              """
          )
        );
    }

    @Test
    void toolVersionFromVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.jacoco", "org.jacoco.agent", "0.8.12", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'jacoco'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [jacoco: '0.8.11']

              jacoco {
                  toolVersion = versions.jacoco
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'jacoco'
              }

              repositories {
                  mavenCentral()
              }

              ext.versions = [jacoco: '0.8.12']

              jacoco {
                  toolVersion = versions.jacoco
              }
              """
          )
        );
    }

    @Test
    void kotlinDslVariable() {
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
                  val caffeineVersion = "2.8.8"
                  implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = caffeineVersion)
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
                  val caffeineVersion = "2.9.3"
                  implementation(group = "com.github.ben-manes.caffeine", name = "caffeine", version = caffeineVersion)
              }
              """
          )
        );
    }

    @Test
    void kotlinDslStringInterpolation() {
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
                  val caffeineVersion = "2.8.8"
                  implementation("com.github.ben-manes.caffeine:caffeine:${caffeineVersion}")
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
                  val caffeineVersion = "2.9.3"
                  implementation("com.github.ben-manes.caffeine:caffeine:${caffeineVersion}")
              }
              """
          )
        );
    }

    @Test
    void updateVersionDefinedInExtraPropertiesWithInlineReferenceInDependenciesGradle() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.8.8"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """,
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.9.3"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Test
    void updateVersionDefinedInExtraPropertiesWithConcatenatedReferenceInDependenciesGradle() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:caffeine:' + caffeineVersion
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.8.8"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """,
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.9.3"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Test
    void ignoreVersionDefinedInExtraPropertiesWithConcatenatedReferenceInDependenciesGradleWhenConcatenationLeftIsNotADependency() {
        rewriteRun(
          buildGradle(
            """
              dependencies {
                  implementation 'com.github.ben-manes.caffeine:' + 'caffeine:' + caffeineVersion
              }
              """,
            spec -> spec.path("dependencies.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  ext {
                      caffeineVersion = "2.8.8"
                  }
              }

              plugins {
                  id("java")
              }

              repositories {
                  mavenCentral()
              }

              apply from: 'dependencies.gradle'
              """
          )
        );
    }

    @Test
    void doesNotDowngradeExtPropertyVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null)),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = "30.1.1-jre"
              }

              dependencies {
                  implementation "com.google.guava:guava:${guavaVersion}"
              }
              """
          )
        );
    }

    @Test
    void upgradesMapEntryOfDependencyVersionWithGroovyDSL() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              ext.versions = [caffeine: '2.8.8']
              def caffeine = '2.8.8'

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${versions.caffeine}"
              }
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              ext.versions = [caffeine: '2.9.3']
              def caffeine = '2.8.8'

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${versions.caffeine}"
              }
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
      ext.caffeineVersion = '%s'         | ${project.caffeineVersion}
      ext.caffeineVersion = '%s'         | ${project.rootProject.caffeineVersion}
      ext.versions = [caffeine: '%s']    | ${rootProject.ext.versions.caffeine}
      """)
    void upgradesExtraPropertyReadThroughProjectWithGroovyDSL(String declaration, String versionRef) {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              %s

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:%s"
              }
              """.formatted(declaration.formatted("2.8.8"), versionRef),
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              %s

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:%s"
              }
              """.formatted(declaration.formatted("2.9.3"), versionRef)
          )
        );
    }

    @Test
    void upgradesGradlePropertyReadThroughProjectWithGroovyDSL() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${project.caffeineVersion}"
              }
              """
          ),
          properties(
            """
              caffeineVersion=2.8.8
              """,
            """
              caffeineVersion=2.9.3
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradesVariableDeclaredInMethodWithGroovyDSL() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              void addCaffeine() {
                  def caffeineVersion = '2.8.8'
                  dependencies {
                      implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
                  }
              }
              addCaffeine()
              """,
            """
              plugins {
                  id 'java'
              }
              repositories { mavenCentral() }

              void addCaffeine() {
                  def caffeineVersion = '2.9.3'
                  dependencies {
                      implementation "com.github.ben-manes.caffeine:caffeine:$caffeineVersion"
                  }
              }
              addCaffeine()
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {":classes", ":${guiceClassifier}"})
    void keepsTextAfterSharedVariableItReplaces(String afterVersion) {
        // guice-multibindings ends at 4.2.3, so the variable can't move to 5.1.0
        String build = """
          plugins { id 'java' }
          repositories { mavenCentral() }

          def guiceVersion = '4.2.3'
          def guiceClassifier = 'classes'

          dependencies {
              implementation "com.google.inject:guice:%s"
              runtimeOnly "com.google.inject.extensions:guice-multibindings:${guiceVersion}"
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.inject", "guice", "5.1.0", null)),
          buildGradle(
            build.formatted("${guiceVersion}" + afterVersion),
            build.formatted("5.1.0" + afterVersion)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {":classes", ":$guiceClassifier"})
    void keepsTextAfterSharedVariableItReplacesInKotlin(String afterVersion) {
        String build = """
          plugins { java }
          repositories { mavenCentral() }

          val guiceVersion = "4.2.3"
          val guiceClassifier = "classes"

          dependencies {
              implementation("com.google.inject:guice:%s")
              runtimeOnly("com.google.inject.extensions:guice-multibindings:$guiceVersion")
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.inject", "guice", "5.1.0", null)),
          buildGradleKts(
            build.formatted("${guiceVersion}" + afterVersion),
            build.formatted("5.1.0" + afterVersion)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"", ":classes"})
    void laterRecipeUpgradesDependencyDetachedFromSharedVariable(String afterVersion) {
        // guice-multibindings ends at 4.2.3, so the variable can't move
        String build = """
          plugins { id 'java' }
          repositories { mavenCentral() }

          def guiceVersion = '4.2.3'

          dependencies {
              implementation "com.google.inject:guice:%s"
              runtimeOnly "com.google.inject.extensions:guice-multibindings:${guiceVersion}"
          }
          """;
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("com.google.inject", "guice", "5.1.0", null),
            new UpgradeDependencyVersion("com.google.inject", "guice", "6.0.0", null)
          ),
          buildGradle(
            build.formatted("${guiceVersion}" + afterVersion),
            build.formatted("6.0.0" + afterVersion)
          )
        );
    }

    @Test
    void variableClassifierAfterLiteralVersion() {
        String build = """
          plugins { id 'java' }
          repositories { mavenCentral() }

          def guiceClassifier = 'classes'

          dependencies {
              implementation "com.google.inject:guice:%s:${guiceClassifier}"
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.inject", "guice", "5.1.0", null)),
          buildGradle(build.formatted("4.2.3"), build.formatted("5.1.0"))
        );
    }

    @Test
    void movesVariableFollowedByClassifier() {
        String build = """
          plugins { id 'java' }
          repositories { mavenCentral() }

          def guiceVersion = '%s'

          dependencies {
              implementation "com.google.inject:guice:${guiceVersion}:classes"
              runtimeOnly "com.google.inject.extensions:guice-servlet:${guiceVersion}"
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.inject", "guice", "5.1.0", null)),
          buildGradle(build.formatted("4.2.3"), build.formatted("5.1.0"))
        );
    }

    @CsvSource(quoteCharacter = '`', delimiter = '|', value = {
      "'com.google.guava:guava:' + rootProject.guavaVersion  | 29.0-jre | 30.1.1-jre",
      "platform('com.google.guava:guava:' + guavaVersion)    | 29.0-jre | 30.1.1-jre"
    })
    @ParameterizedTest
    void updateVariableOfConcatenation(String notation, String before, String after) {
        String build = """
          plugins {
              id 'java-library'
          }

          ext.guavaVersion = '%s'
          repositories {
              mavenCentral()
          }
          dependencies {
              implementation %s
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "30.1.1-jre", null)),
          buildGradle(build.formatted(before, notation), build.formatted(after, notation))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"'com.google.guava:guava:' + guavaVersion + '-jre'", "\"com.google.guava:guava:${guavaVersion}-jre\""})
    void leaveVariableWithTextAroundIt(String notation) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "30.1.1-jre", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              ext.guavaVersion = '29.0'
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
}
