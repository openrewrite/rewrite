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
package org.openrewrite.gradle.plugins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.gradle.UpgradeDependencyVersion;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * The expected lockfiles of build and settings scripts are what Gradle 9.9.4 writes.
 */
class LockedScriptClasspathTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void upgradePluginInBuildScript(boolean lockfileFirst) {
        SourceSpecs script = buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.2.1'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
            }
            """
          );
        SourceSpecs lockfile = text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          );
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          lockfileFirst ? lockfile : script,
          lockfileFirst ? script : lockfile
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void upgradePluginInSettings(boolean lockfileFirst) {
        SourceSpecs script = settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.8.0'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
            }
            """
          );
        SourceSpecs lockfile = text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.8.0=classpath
            org.gradle.toolchains:foojay-resolver:0.8.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          );
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.gradle.toolchains.foojay-resolver-convention", "0.9.0", null)),
          lockfileFirst ? lockfile : script,
          lockfileFirst ? script : lockfile
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void upgradeClasspathDependency(boolean lockfileFirst) {
        SourceSpecs script = buildGradle(
            """
            buildscript {
                repositories {
                    mavenCentral()
                }
                dependencies {
                    classpath 'com.google.guava:guava:32.0.0-jre'
                }
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            """,
            """
            buildscript {
                repositories {
                    mavenCentral()
                }
                dependencies {
                    classpath 'com.google.guava:guava:33.2.0-jre'
                }
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            """
          );
        SourceSpecs lockfile = text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.findbugs:jsr305:3.0.2=classpath
            com.google.errorprone:error_prone_annotations:2.18.0=classpath
            com.google.guava:failureaccess:1.0.1=classpath
            com.google.guava:guava:32.0.0-jre=classpath
            com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava=classpath
            com.google.j2objc:j2objc-annotations:2.8=classpath
            org.checkerframework:checker-qual:3.33.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.findbugs:jsr305:3.0.2=classpath
            com.google.errorprone:error_prone_annotations:2.26.1=classpath
            com.google.guava:failureaccess:1.0.2=classpath
            com.google.guava:guava:33.2.0-jre=classpath
            com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava=classpath
            org.checkerframework:checker-qual:3.42.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          );
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "33.2.0-jre", null)),
          lockfileFirst ? lockfile : script,
          lockfileFirst ? script : lockfile
        );
    }

    @Test
    void changePluginVersion() {
        rewriteRun(
          spec -> spec.recipe(new ChangePluginVersion("com.github.spotbugs", "6.4.1", null)),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.2.1'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void addPluginToBuildScript() {
        rewriteRun(
          spec -> spec.recipe(new AddBuildPlugin("com.github.ben-manes.versions", "0.51.0", null, null, null)),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
                id 'com.github.ben-manes.versions' version '0.51.0'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.ben-manes.versions:com.github.ben-manes.versions.gradle.plugin:0.51.0=classpath
            com.github.ben-manes:gradle-versions-plugin:0.51.0=classpath
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            com.squareup.moshi:moshi-kotlin:1.12.0=classpath
            com.squareup.moshi:moshi:1.12.0=classpath
            com.squareup.okhttp3:okhttp:4.11.0=classpath
            com.squareup.okio:okio-jvm:3.2.0=classpath
            com.squareup.okio:okio:3.2.0=classpath
            org.jetbrains.kotlin:kotlin-reflect:1.8.20=classpath
            org.jetbrains.kotlin:kotlin-stdlib-common:2.2.20=classpath
            org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void removePluginFromBuildScript() {
        rewriteRun(
          spec -> spec.recipe(new RemoveBuildPlugin("com.github.ben-manes.versions")),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
                id 'com.github.ben-manes.versions' version '0.51.0'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.ben-manes.versions:com.github.ben-manes.versions.gradle.plugin:0.51.0=classpath
            com.github.ben-manes:gradle-versions-plugin:0.51.0=classpath
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            com.squareup.moshi:moshi-kotlin:1.12.0=classpath
            com.squareup.moshi:moshi:1.12.0=classpath
            com.squareup.okhttp3:okhttp:4.11.0=classpath
            com.squareup.okio:okio-jvm:3.2.0=classpath
            com.squareup.okio:okio:3.2.0=classpath
            org.jetbrains.kotlin:kotlin-reflect:1.8.20=classpath
            org.jetbrains.kotlin:kotlin-stdlib-common:2.2.20=classpath
            org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void changePluginInBuildScript() {
        rewriteRun(
          spec -> spec.recipe(new ChangePlugin("com.github.johnrengelman.shadow", "com.gradleup.shadow", "8.3.6")),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.johnrengelman.shadow' version '8.1.1'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.gradleup.shadow' version '8.3.6'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.johnrengelman.shadow:com.github.johnrengelman.shadow.gradle.plugin:8.1.1=classpath
            com.github.johnrengelman:shadow:8.1.1=classpath
            commons-io:commons-io:2.11.0=classpath
            org.apache.ant:ant-launcher:1.10.13=classpath
            org.apache.ant:ant:1.10.13=classpath
            org.apache.logging.log4j:log4j-api:2.20.0=classpath
            org.apache.logging.log4j:log4j-core:2.20.0=classpath
            org.codehaus.plexus:plexus-utils:3.5.1=classpath
            org.jdom:jdom2:2.0.6.1=classpath
            org.ow2.asm:asm-commons:9.4=classpath
            org.ow2.asm:asm-tree:9.4=classpath
            org.ow2.asm:asm:9.4=classpath
            org.vafer:jdependency:2.8.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.fasterxml.woodstox:woodstox-core:6.5.1=classpath
            com.gradleup.shadow:com.gradleup.shadow.gradle.plugin:8.3.6=classpath
            com.gradleup.shadow:shadow-gradle-plugin:8.3.6=classpath
            commons-io:commons-io:2.17.0=classpath
            org.apache.ant:ant-launcher:1.10.15=classpath
            org.apache.ant:ant:1.10.15=classpath
            org.apache.logging.log4j:log4j-api:2.24.1=classpath
            org.apache.logging.log4j:log4j-core:2.24.1=classpath
            org.apache.maven:maven-api-meta:4.0.0-alpha-9=classpath
            org.apache.maven:maven-api-xml:4.0.0-alpha-9=classpath
            org.apache.maven:maven-xml-impl:4.0.0-alpha-9=classpath
            org.codehaus.plexus:plexus-utils:4.0.2=classpath
            org.codehaus.plexus:plexus-xml:4.0.4=classpath
            org.codehaus.woodstox:stax2-api:4.2.1=classpath
            org.jdom:jdom2:2.0.6.1=classpath
            org.ow2.asm:asm-commons:9.7.1=classpath
            org.ow2.asm:asm-tree:9.7.1=classpath
            org.ow2.asm:asm:9.7.1=classpath
            org.vafer:jdependency:2.12=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void changePluginInSettings() {
        rewriteRun(
          spec -> spec.recipe(new ChangePlugin("com.gradle.enterprise", "com.gradle.develocity", "3.17.6")),
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.gradle.enterprise' version '3.16.2'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.gradle.develocity' version '3.17.6'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.gradle.enterprise:com.gradle.enterprise.gradle.plugin:3.16.2=classpath
            com.gradle:gradle-enterprise-gradle-plugin:3.16.2=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.gradle.develocity:com.gradle.develocity.gradle.plugin:3.17.6=classpath
            com.gradle:develocity-gradle-plugin:3.17.6=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void removeLastPluginFromSettings() {
        rewriteRun(
          spec -> spec.recipe(new RemoveSettingsPlugin("org.gradle.toolchains.foojay-resolver-convention")),
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void addPluginToSettings() {
        rewriteRun(
          spec -> spec.recipe(new AddSettingsPlugin("com.gradle.develocity", "3.17.6", null, null, null)),
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
                id 'com.gradle.develocity' version '3.17.6'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            com.gradle.develocity:com.gradle.develocity.gradle.plugin:3.17.6=classpath
            com.gradle:develocity-gradle-plugin:3.17.6=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void addDevelocity() {
        rewriteRun(
          spec -> spec.recipe(new AddDevelocityGradlePlugin("3.17.6", "https://ge.sam.com/", null, null, null, null)),
          properties(
            "distributionUrl=https\\://services.gradle.org/distributions/gradle-9.9.4-bin.zip",
            spec -> spec.path("gradle/wrapper/gradle-wrapper.properties")
          ),
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
                id 'com.gradle.develocity' version '3.17.6'
            }
            develocity {
                server = 'https://ge.sam.com/'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            com.gradle.develocity:com.gradle.develocity.gradle.plugin:3.17.6=classpath
            com.gradle:develocity-gradle-plugin:3.17.6=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          )
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void versionInSettings(boolean lockfileFirst) {
        SourceSpecs lockfile = text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          );
        SourceSpecs version = settingsGradle(
            """
            pluginManagement {
                plugins {
                    id 'com.github.spotbugs' version '6.2.1'
                }
            }
            """,
            """
            pluginManagement {
                plugins {
                    id 'com.github.spotbugs' version '6.4.1'
                }
            }
            """
          );
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          lockfileFirst ? lockfile : version,
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs'
            }
            """
          ),
          lockfileFirst ? version : lockfile
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void versionInProperties(boolean lockfileFirst) {
        SourceSpecs lockfile = text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          );
        SourceSpecs version = properties(
            "spotbugsVersion=6.2.1",
            "spotbugsVersion=6.4.1",
            spec -> spec.path("gradle.properties")
          );
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          lockfileFirst ? lockfile : version,
          settingsGradle(
            """
            pluginManagement {
                plugins {
                    id 'com.github.spotbugs' version "${spotbugsVersion}"
                }
            }
            """
          ),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs'
            }
            """
          ),
          lockfileFirst ? version : lockfile
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void versionOfSettingsPluginInProperties(boolean lockfileFirst) {
        SourceSpecs lockfile = text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.8.0=classpath
            org.gradle.toolchains:foojay-resolver:0.8.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          );
        SourceSpecs version = properties(
            "foojayVersion=0.8.0",
            "foojayVersion=0.9.0",
            spec -> spec.path("gradle.properties")
          );
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.gradle.toolchains.foojay-resolver-convention", "0.9.0", null)),
          lockfileFirst ? lockfile : version,
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version "${foojayVersion}"
            }
            """
          ),
          lockfileFirst ? version : lockfile
        );
    }

    @Test
    void lockfileOfOtherScriptStays() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.9.0'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.9.0=classpath
            org.gradle.toolchains:foojay-resolver:0.9.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          ),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'java-library'
                id 'com.github.spotbugs' version '6.2.1'
            }
            repositories {
                mavenCentral()
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'java-library'
                id 'com.github.spotbugs' version '6.4.1'
            }
            repositories {
                mavenCentral()
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void twoRecipes() {
        rewriteRun(
          spec -> spec.recipes(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null), new AddBuildPlugin("com.github.ben-manes.versions", "0.51.0", null, null, null)),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.ben-manes.versions:com.github.ben-manes.versions.gradle.plugin:0.51.0=classpath
            com.github.ben-manes:gradle-versions-plugin:0.51.0=classpath
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.4.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.4.1=classpath
            com.squareup.moshi:moshi-kotlin:1.12.0=classpath
            com.squareup.moshi:moshi:1.12.0=classpath
            com.squareup.okhttp3:okhttp:4.11.0=classpath
            com.squareup.okio:okio-jvm:3.2.0=classpath
            com.squareup.okio:okio:3.2.0=classpath
            org.jetbrains.kotlin:kotlin-reflect:1.8.20=classpath
            org.jetbrains.kotlin:kotlin-stdlib-common:2.2.20=classpath
            org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.2.20=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          ),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.2.1'
            }
            """,
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.4.1'
                id 'com.github.ben-manes.versions' version '0.51.0'
            }
            """
          )
        );
    }

    @Test
    void addPluginWithVersionFromElsewhere() {
        rewriteRun(
          spec -> spec.recipe(new AddBuildPlugin("com.github.ben-manes.versions", null, null, null, null)),
          buildGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.2.1'
            }
            """,
            """
            /*~~(The lockfile can't be updated, so the dependencies were not changed: It is not known where the version of com.github.ben-manes.versions comes from)~~>*/buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'com.github.spotbugs' version '6.2.1'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }
}
