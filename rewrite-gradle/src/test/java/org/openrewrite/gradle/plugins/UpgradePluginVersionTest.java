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
package org.openrewrite.gradle.plugins;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.gradle.toolingapi.Assertions.notComparedWithRealGradle;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

class UpgradePluginVersionTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi());
    }

    @Test
    void upgradesTomlVersionCatalogPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          toml(
            """
              [plugins]
              openrewrite = "org.openrewrite.rewrite:5.40.0"
              """,
            """
              [plugins]
              openrewrite = "org.openrewrite.rewrite:5.41.0"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void upgradesTomlVersionCatalogInlinePlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          toml(
            """
              [plugins]
              openrewrite = { id = "org.openrewrite.rewrite", version = "5.40.0" }
              """,
            """
              [plugins]
              openrewrite = { id = "org.openrewrite.rewrite", version = "5.41.0" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void upgradesTomlVersionCatalogPluginVersionReference() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          toml(
            """
              [versions]
              openrewrite = "5.40.0"

              [plugins]
              openrewrite = { id = "org.openrewrite.rewrite", version.ref = "openrewrite" }
              """,
            """
              [versions]
              openrewrite = "5.41.0"

              [plugins]
              openrewrite = { id = "org.openrewrite.rewrite", version.ref = "openrewrite" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void upgradesSettingsVersionCatalogPluginVersionReference() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          settingsGradle(
            """
              dependencyResolutionManagement {
                  versionCatalogs {
                      libs {
                          version('openrewrite', '5.40.0')
                          plugin('openrewrite', 'org.openrewrite.rewrite').versionRef('openrewrite')
                      }
                  }
              }
              """,
            """
              dependencyResolutionManagement {
                  versionCatalogs {
                      libs {
                          version('openrewrite', '5.41.0')
                          plugin('openrewrite', 'org.openrewrite.rewrite').versionRef('openrewrite')
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void doesNotUpgradeTomlPluginVersionReferenceSharedWithLibrary() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          toml(
            """
              [versions]
              shared = "5.40.0"

              [plugins]
              openrewrite = { id = "org.openrewrite.rewrite", version.ref = "shared" }

              [libraries]
              unrelated = { module = "org.example:unrelated", version.ref = "shared" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void upgradesSettingsVersionCatalogPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          settingsGradle(
            """
              dependencyResolutionManagement {
                  versionCatalogs {
                      libs {
                          plugin('openrewrite', 'org.openrewrite.rewrite').version('5.40.0')
                      }
                  }
              }
              """,
            """
              dependencyResolutionManagement {
                  versionCatalogs {
                      libs {
                          plugin('openrewrite', 'org.openrewrite.rewrite').version('5.41.0')
                      }
                  }
              }
              """
          )
        );
    }

    @DocumentExample("Upgrading a build plugin")
    @Test
    void upgradePlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "latest.patch", null)),
          buildGradleKts(
            """
              plugins {
                  id("org.openrewrite.rewrite") version("5.40.0")
                  id("com.github.johnrengelman.shadow") version("6.1.0")
              }
              """,
            """
              plugins {
                  id("org.openrewrite.rewrite") version("5.40.6")
                  id("com.github.johnrengelman.shadow") version("6.1.0")
              }
              """
          )
        );
    }

    @Test
    void upgradeKotlinPluginLiteralVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jetbrains.kotlin.*", "2.3.0", null)),
          buildGradleKts(
            """
              plugins {
                  kotlin("jvm") version "2.0.0"
              }
              """,
            """
              plugins {
                  kotlin("jvm") version "2.3.0"
              }
              """
          )
        );
    }

    @Test
    void upgradeKotlinPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jetbrains.kotlin.*", "2.1.x", null)),
          buildGradleKts(
            """
              plugins {
                  kotlin("jvm") version "2.0.0"
              }
              """,
            spec -> spec.after(s -> {
                  assertThat(s).doesNotContain("2.0.0");
                  assertThat(s).containsPattern("2.\\d+.\\d+(.\\d+)*");
                  return s;
              }
            )
          )
        );
    }

    @Test
    void upgradeKotlinPluginLocalVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jetbrains.kotlin.*", "2.1.0", null)),
          buildGradleKts(
            """
              plugins {
                  val kotlinVersion = "1.9.25"
                  kotlin("jvm") version kotlinVersion
                  kotlin("plugin.allopen") version kotlinVersion
                  kotlin("plugin.spring") version kotlinVersion
              }
              """,
            """
              plugins {
                  val kotlinVersion = "2.1.0"
                  kotlin("jvm") version kotlinVersion
                  kotlin("plugin.allopen") version kotlinVersion
                  kotlin("plugin.spring") version kotlinVersion
              }
              """
          )
        );
    }

    @Test
    void upgradeKotlinPluginLocalVariableWithSemverSelector() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jetbrains.kotlin.*", "2.1.x", null)),
          buildGradleKts(
            """
              plugins {
                  val kotlinVersion = "2.0.0"
                  kotlin("jvm") version kotlinVersion
              }
              """,
            spec -> spec.after(s -> {
                assertThat(s).doesNotContain("2.0.0");
                assertThat(s).containsPattern("val kotlinVersion = \"2.\\d+.\\d+\"");
                return s;
            })
          )
        );
    }

    @Test
    void dontDowngradeKotlinPluginLocalVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jetbrains.kotlin.*", "1.9.0", null)),
          buildGradleKts(
            """
              plugins {
                  val kotlinVersion = "1.9.25"
                  kotlin("jvm") version kotlinVersion
              }
              """
          )
        );
    }

    @Test
    void upgradeGradleSettingsPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.gradle.enterprise", "3.10.x", null)),
          settingsGradle(
            """
              plugins {
                  id 'com.gradle.enterprise' version '3.10'
              }
              """,
            """
              plugins {
                  id 'com.gradle.enterprise' version '3.10.3'
              }
              """
          )
        );
    }

    @Test
    void upgradePluginVersionInProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.40.x", null)),
          properties(
            """
              rewriteVersion=5.40.0
              """,
            """
              rewriteVersion=5.40.6
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version "$rewriteVersion"
                  id 'com.github.johnrengelman.shadow' version '6.1.0'
              }
              """
          )
        );
    }

    @Test
    void latestPatchPluginVersionInProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "latest.patch", null)),
          properties(
            """
              rewriteVersion=5.40.0
              """,
            """
              rewriteVersion=5.40.6
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version "$rewriteVersion"
              }
              """
          )
        );
    }

    @Test
    void change() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.x", null)),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      String v = '5.40.0'
                      id 'org.openrewrite.rewrite' version v
                  }
              }
              """,
            """
              pluginManagement {
                  plugins {
                      String v = '5.40.6'
                      id 'org.openrewrite.rewrite' version v
                  }
              }
              """
          )
        );
    }

    @Test
    void dontDowngradeWhenExactVersionVariable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.39.9", null)),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      String v = '5.40.0'
                      id 'org.openrewrite.rewrite' version v
                  }
              }
              """
          )
        );
    }

    @Test
    void pluginManagementPlugin() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "latest.patch", null)),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      id 'org.openrewrite.rewrite' version '5.40.0'
                  }
              }
              """,
            """
              pluginManagement {
                  plugins {
                      id 'org.openrewrite.rewrite' version '5.40.6'
                  }
              }
              """
          )
        );
    }

    @Test
    void upgradePluginGlob() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.*", "5.40.X", null)),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version '5.40.0'
              }
              """,
            """
              plugins {
                  id 'org.openrewrite.rewrite' version '5.40.6'
              }
              """
          )
        );
    }

    @Test
    void exactVersionDoesNotHaveToBeResolvable() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "999.0", null))
            .beforeRecipe(notComparedWithRealGradle("the plugin has no version 999.0")),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version '5.34.0'
              }
              """,
            """
              plugins {
                  id 'org.openrewrite.rewrite' version '999.0'
              }
              """
          )
        );
    }

    @Test
    void unresolvableNewVersionWithInterpolatedVersionDoesNotThrow() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "999.x", null)),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version "$rewriteVersion"
              }
              """
          ),
          properties(
            """
              rewriteVersion=5.40.0
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void unresolvableNewVersionWithIdentifierVersionDoesNotThrow() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "999.x", null)),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      String rewriteVersion = '5.40.0'
                      id 'org.openrewrite.rewrite' version rewriteVersion
                  }
              }
              """
          ),
          properties(
            """
              rewriteVersion=
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void defaultsToLatestRelease() {
        rewriteRun(
          // A plugin whose newest release resolves from the plugin portal alone, as real Gradle builds the result
          spec -> spec.recipe(new UpgradePluginVersion("org.gradle.test-retry", null, null)),
          buildGradle(
            """
              plugins {
                  id 'org.gradle.test-retry' version '1.0.0'
              }
              """,
            spec -> spec.after(after -> {
                Matcher versionMatcher = Pattern.compile("id 'org\\.gradle\\.test-retry' version '(.*?)'").matcher(after);
                assertThat(versionMatcher.find()).isTrue();
                String version = versionMatcher.group(1);
                VersionComparator versionComparator = requireNonNull(Semver.validate("[1.6.6,)", null).getValue());
                assertThat(versionComparator.compare(null, "1.6.6", version)).isLessThanOrEqualTo(0);

                return """
                  plugins {
                      id 'org.gradle.test-retry' version '%s'
                  }
                  """.formatted(version);
            })
          )
        );
    }

    @Test
    void dontDowngradeWhenExactVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("io.spring.dependency-management", "1.0.15.RELEASE", null)),
          buildGradle(
            """
              plugins {
                  id 'io.spring.dependency-management' version '1.1.0'
              }
              """
          )
        );
    }

    @Test
    void dontDowngradeWhenExactVersionProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("io.spring.dependency-management", "1.0.15.RELEASE", null)),
          buildGradle(
            """
              plugins {
                  id 'io.spring.dependency-management' version "$springDependencyManagementVersion"
              }
              """
          ),
          properties(
            """
              springDependencyManagementVersion=1.1.0
              """,
            spec -> spec.path("gradle.properties")
          )
        );
    }

    @Test
    void upgradePluginVersionInPropertiesWhenUsingGlobs() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.*", "5.40.X", null)),
          properties(
            """
              rewriteVersion=5.40.0
              """,
            """
              rewriteVersion=5.40.6
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version "$rewriteVersion"
                  id 'com.github.johnrengelman.shadow' version '6.1.0'
              }
              """
          )
        );
    }

    @Test
    void upgradePluginVersionInBuildGradleNotProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.40.6", null)),
          properties(
            """
              org.openrewrite.rewrite=5.40.0
              """,
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version "5.40.0"
              }
              """,
            """
              plugins {
                  id 'org.openrewrite.rewrite' version "5.40.6"
              }
              """
          )
        );
    }


    @Test
    void kotlinDslWithApplyFalse() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.johnrengelman.shadow", "7.1.x", null)),
          buildGradleKts(
            """
              plugins {
                  id("com.github.johnrengelman.shadow") version "7.1.0" apply false
              }
              """,
            """
              plugins {
                  id("com.github.johnrengelman.shadow") version "7.1.2" apply false
              }
              """
          )
        );
    }

    @Test
    void groovyDslWithApplyFalse() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.johnrengelman.shadow", "7.1.x", null)),
          buildGradle(
            """
              plugins {
                  id 'com.github.johnrengelman.shadow' version '7.1.0' apply false
              }
              """,
            """
              plugins {
                  id 'com.github.johnrengelman.shadow' version '7.1.2' apply false
              }
              """
          )
        );
    }

    @Test
    void upgradeSpringBootPluginWithoutDependencyManagementEnabled() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.springframework.boot", "3.2.4", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '2.7.0'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'javax.servlet:javax.servlet-api:4.0.1'
                  implementation 'org.apache.activemq:activemq-client-jakarta:5.18.2'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.4'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'javax.servlet:javax.servlet-api:4.0.1'
                  implementation 'org.apache.activemq:activemq-client-jakarta:5.18.2'
              }
              """
          )
        );
    }

    @Test
    void springBootPluginsAreDependencyManagedVersionAware() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradePluginVersion("org.springframework.boot", "3.2.4", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '2.7.0'
                  id 'io.spring.dependency-management' version '1.1.6'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'javax.servlet:javax.servlet-api'
                  implementation 'org.apache.activemq:activemq-client-jakarta:5.18.2'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.4'
                  id 'io.spring.dependency-management' version '1.1.6'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation 'javax.servlet:javax.servlet-api:4.0.1'
                  implementation 'org.apache.activemq:activemq-client-jakarta'
              }
              """
          )
        );
    }

    @Test
    void pinsVersionNoLongerManagedThroughImportedBom() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradePluginVersion("org.springframework.boot", "4.0.0", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.5.0'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  testImplementation 'io.rest-assured:rest-assured'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '4.0.0'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  testImplementation 'io.rest-assured:rest-assured:5.5.2'
              }
              """
          )
        );
    }

    @Test
    void versionPropertyWithAnEscapeSequence() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.41.0", null)),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      String rewriteVersion = '5.40\\u002E0'
                      id 'org.openrewrite.rewrite' version rewriteVersion
                  }
              }
              """,
            """
              pluginManagement {
                  plugins {
                      String rewriteVersion = '5.41.0'
                      id 'org.openrewrite.rewrite' version rewriteVersion
                  }
              }
              """
          )
        );
    }

    @Nested
    class OnGradle8 implements RewriteTest {

        // Spring Boot 2's Gradle plugin calls Configuration#getUploadTaskName, which Gradle 9 removed
        @Override
        public void defaults(RecipeSpec spec) {
            spec.afterRecipe(matchesRealGradle());
            spec.beforeRecipe(withToolingApi("8.14.5"));
        }

        @Test
        void doesNotPinPropertyManagedVersions() {
            rewriteRun(
              spec -> spec
                .recipe(new UpgradePluginVersion("org.springframework.boot", "2.5.15", null)),
              buildGradle(
                """
                  plugins {
                      id 'java'
                      id 'org.springframework.boot' version '2.5.14'
                      id 'io.spring.dependency-management' version '1.0.11.RELEASE'
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      runtimeOnly 'mysql:mysql-connector-java'
                  }
                  """,
                """
                  plugins {
                      id 'java'
                      id 'org.springframework.boot' version '2.5.15'
                      id 'io.spring.dependency-management' version '1.0.11.RELEASE'
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      runtimeOnly 'mysql:mysql-connector-java'
                  }
                  """
              )
            );
        }
    }

    @Test
    void latestPatchSettingsPluginVersionInProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "latest.patch", null)),
          properties(
            """
              rewriteVersion=5.40.0
              """,
            """
              rewriteVersion=5.40.6
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      id 'org.openrewrite.rewrite' version "$rewriteVersion"
                  }
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite'
              }
              """
          )
        );
    }

    @Test
    void latestPatchKeepsSettingsVariableAndBuildScriptLiteralOnTheirOwnLines() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "latest.patch", null)),
          properties(
            """
              rewriteVersion=5.39.0
              """,
            """
              rewriteVersion=5.39.5
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      id 'org.openrewrite.rewrite' version "$rewriteVersion"
                  }
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite' version '5.40.0'
              }
              """,
            """
              plugins {
                  id 'org.openrewrite.rewrite' version '5.40.6'
              }
              """
          )
        );
    }

    @Test
    void pluginVersionReadWithProvidersGradleProperty() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.40.x", null)),
          properties(
            """
              rewriteVersion=5.40.0
              """,
            """
              rewriteVersion=5.40.6
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      id 'org.openrewrite.rewrite' version providers.gradleProperty('rewriteVersion').get()
                  }
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'org.openrewrite.rewrite'
              }
              """
          )
        );
    }

    @Test
    void pluginVersionReadFromSettingsExtra() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.openrewrite.rewrite", "5.40.x", null)),
          properties(
            """
              rewritePluginVersion=5.40.0
              """,
            """
              rewritePluginVersion=5.40.6
              """,
            spec -> spec.path("gradle.properties")
          ),
          settingsGradleKts(
            """
              pluginManagement {
                  val rewriteVersion = settings.extra["rewritePluginVersion"] as String
                  plugins {
                      id("org.openrewrite.rewrite") version rewriteVersion
                  }
              }
              """
          ),
          buildGradleKts(
            """
              plugins {
                  id("org.openrewrite.rewrite")
              }
              """
          )
        );
    }
}
