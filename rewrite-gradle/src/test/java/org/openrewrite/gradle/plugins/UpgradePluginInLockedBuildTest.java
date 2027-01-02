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

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * The expected lockfiles are what Gradle 9.9.4 writes with {@code --update-locks} for what the plugin declares.
 */
class UpgradePluginInLockedBuildTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle());
    }

    private void upgrade(String pluginId, String from, String to, boolean lockfileFirst, String lockfileBefore, String lockfileAfter) {
        SourceSpecs build = buildGradle(build(pluginId, from), build(pluginId, to));
        SourceSpecs lockfile = text(lockfileBefore, lockfileAfter, spec -> spec.path("gradle.lockfile").noTrim());
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion(pluginId, to, null)),
          lockfileFirst ? lockfile : build,
          lockfileFirst ? build : lockfile
        );
    }

    private static String build(String pluginId, String version) {
        return """
          plugins {
              id 'java-library'
              id '%s' version '%s'
          }
          repositories {
              mavenCentral()
          }
          dependencyLocking {
              lockAllConfigurations()
          }
          """.formatted(pluginId, version);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void spotbugs(boolean lockfileFirst) {
        upgrade("com.github.spotbugs", "6.2.1", "6.4.1", lockfileFirst,
          """
            com.github.spotbugs:spotbugs-annotations:4.9.3=spotbugs
            com.github.spotbugs:spotbugs:4.9.3=spotbugs
            com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
            com.google.code.findbugs:jsr305:3.0.2=spotbugs
            com.google.code.gson:gson:2.12.1=spotbugs
            com.google.errorprone:error_prone_annotations:2.36.0=spotbugs
            commons-codec:commons-codec:1.15=spotbugs
            jaxen:jaxen:2.0.0=spotbugs
            net.sf.saxon:Saxon-HE:12.5=spotbugs
            org.apache.bcel:bcel:6.10.0=spotbugs
            org.apache.commons:commons-lang3:3.17.0=spotbugs
            org.apache.commons:commons-text:1.13.0=spotbugs
            org.apache.httpcomponents.client5:httpclient5:5.1.3=spotbugs
            org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=spotbugs
            org.apache.httpcomponents.core5:httpcore5:5.1.3=spotbugs
            org.apache.logging.log4j:log4j-api:2.24.3=spotbugs
            org.apache.logging.log4j:log4j-core:2.24.3=spotbugs
            org.dom4j:dom4j:2.1.4=spotbugs
            org.ow2.asm:asm-analysis:9.7.1=spotbugs
            org.ow2.asm:asm-commons:9.7.1=spotbugs
            org.ow2.asm:asm-tree:9.7.1=spotbugs
            org.ow2.asm:asm-util:9.7.1=spotbugs
            org.ow2.asm:asm:9.7.1=spotbugs
            org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
            org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
            org.xmlresolver:xmlresolver:5.2.2=spotbugs
            empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
            """,
          """
            com.github.spotbugs:spotbugs-annotations:4.9.5=spotbugs
            com.github.spotbugs:spotbugs:4.9.5=spotbugs
            com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
            com.google.code.findbugs:jsr305:3.0.2=spotbugs
            com.google.code.gson:gson:2.13.2=spotbugs
            com.google.errorprone:error_prone_annotations:2.41.0=spotbugs
            jaxen:jaxen:2.0.0=spotbugs
            net.sf.saxon:Saxon-HE:12.9=spotbugs
            org.apache.bcel:bcel:6.10.0=spotbugs
            org.apache.commons:commons-lang3:3.18.0=spotbugs
            org.apache.commons:commons-text:1.14.0=spotbugs
            org.apache.logging.log4j:log4j-api:2.25.1=spotbugs
            org.apache.logging.log4j:log4j-core:2.25.1=spotbugs
            org.dom4j:dom4j:2.2.0=spotbugs
            org.junit:junit-bom:5.13.4=spotbugs
            org.ow2.asm:asm-analysis:9.8=spotbugs
            org.ow2.asm:asm-commons:9.8=spotbugs
            org.ow2.asm:asm-tree:9.8=spotbugs
            org.ow2.asm:asm-util:9.8=spotbugs
            org.ow2.asm:asm:9.8=spotbugs
            org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
            org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
            org.xmlresolver:xmlresolver:5.3.3=spotbugs
            empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
            """
        );
    }

    @Test
    void lombok() {
        upgrade("io.freefair.lombok", "9.0.0", "9.8.3", true,
          """
            org.projectlombok:lombok:1.18.40=annotationProcessor,compileClasspath,lombok,testAnnotationProcessor,testCompileClasspath
            empty=runtimeClasspath,testRuntimeClasspath
            """,
          """
            org.projectlombok:lombok:1.18.48=annotationProcessor,compileClasspath,lombok,testAnnotationProcessor,testCompileClasspath
            empty=runtimeClasspath,testRuntimeClasspath
            """
        );
    }

    @Test
    void jmh() {
        upgrade("me.champeau.jmh", "0.7.3", "0.7.4", true,
          """
            net.sf.jopt-simple:jopt-simple:5.0.4=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.apache.commons:commons-math3:3.2=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-core:1.36=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-generator-asm:1.36=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-generator-bytecode:1.36=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-generator-reflection:1.36=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.ow2.asm:asm:9.0=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            empty=annotationProcessor,compileClasspath,jmhAnnotationProcessor,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
            """,
          """
            net.sf.jopt-simple:jopt-simple:5.0.4=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.apache.commons:commons-math3:3.6.1=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-core:1.37=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-generator-asm:1.37=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-generator-bytecode:1.37=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.openjdk.jmh:jmh-generator-reflection:1.37=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            org.ow2.asm:asm:9.0=jmh,jmhCompileClasspath,jmhRuntimeClasspath
            empty=annotationProcessor,compileClasspath,jmhAnnotationProcessor,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
            """
        );
    }

    @Test
    void pitest() {
        upgrade("info.solidsoft.pitest", "1.19.0-rc.1", "1.19.0", true,
          """
            antlr:antlr:2.7.7=pitest
            net.sf.jopt-simple:jopt-simple:4.9=pitest
            org.antlr:stringtemplate:3.2.1=pitest
            org.apache.commons:commons-lang3:3.14.0=pitest
            org.apache.commons:commons-text:1.12.0=pitest
            org.ow2.asm:asm-analysis:9.7.1=pitest
            org.ow2.asm:asm-commons:9.7.1=pitest
            org.ow2.asm:asm-tree:9.7.1=pitest
            org.ow2.asm:asm-util:9.7.1=pitest
            org.ow2.asm:asm:9.7.1=pitest
            org.pitest:pitest-command-line:1.19.5=pitest
            org.pitest:pitest-entry:1.19.5=pitest
            org.pitest:pitest-html-report:1.19.5=pitest
            org.pitest:pitest:1.19.5=pitest
            empty=annotationProcessor,compileClasspath,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath,tmpTestImplementation
            """,
          """
            antlr:antlr:2.7.7=pitest
            net.sf.jopt-simple:jopt-simple:4.9=pitest
            org.antlr:stringtemplate:3.2.1=pitest
            org.apache.commons:commons-lang3:3.18.0=pitest
            org.apache.commons:commons-text:1.14.0=pitest
            org.ow2.asm:asm-analysis:9.9.1=pitest
            org.ow2.asm:asm-commons:9.9.1=pitest
            org.ow2.asm:asm-tree:9.9.1=pitest
            org.ow2.asm:asm-util:9.9.1=pitest
            org.ow2.asm:asm:9.9.1=pitest
            org.pitest:pitest-command-line:1.22.1=pitest
            org.pitest:pitest-entry:1.22.1=pitest
            org.pitest:pitest-html-report:1.22.1=pitest
            org.pitest:pitest:1.22.1=pitest
            empty=annotationProcessor,compileClasspath,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath,tmpTestImplementation
            """
        );
    }

    @Test
    void ktlint() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jlleitschuh.gradle.ktlint", "15.0.1", null)),
          text(
            """
              ch.qos.logback:logback-classic:1.3.5=ktlint
              ch.qos.logback:logback-core:1.3.5=ktlint
              com.github.ben-manes.caffeine:caffeine:2.9.3=swiftExportClasspathResolvable
              com.google.errorprone:error_prone_annotations:2.28.0=swiftExportClasspathResolvable
              com.pinterest.ktlint:ktlint-cli-reporter-baseline:1.0.1=ktlint,ktlintBaselineReporter
              com.pinterest.ktlint:ktlint-cli-reporter-checkstyle:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-reporter-core:1.0.1=ktlint,ktlintBaselineReporter
              com.pinterest.ktlint:ktlint-cli-reporter-format:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-reporter-html:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-reporter-json:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-reporter-plain-summary:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-reporter-plain:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-reporter-sarif:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-cli-ruleset-core:1.0.1=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-logger:1.0.1=ktlint,ktlintBaselineReporter,ktlintRuleset
              com.pinterest.ktlint:ktlint-rule-engine-core:1.0.1=ktlint,ktlintBaselineReporter,ktlintRuleset
              com.pinterest.ktlint:ktlint-rule-engine:1.0.1=ktlint
              com.pinterest.ktlint:ktlint-ruleset-standard:1.0.1=ktlint,ktlintRuleset
              dev.drewhamilton.poko:poko-annotations-jvm:0.15.0=ktlint,ktlintBaselineReporter,ktlintRuleset
              dev.drewhamilton.poko:poko-annotations:0.15.0=ktlint,ktlintBaselineReporter,ktlintRuleset
              info.picocli:picocli:4.7.5=ktlint
              io.github.detekt.sarif4k:sarif4k-jvm:0.5.0=ktlint,ktlintReporter
              io.github.detekt.sarif4k:sarif4k:0.5.0=ktlint,ktlintReporter
              io.github.java-diff-utils:java-diff-utils:4.12=kotlinInternalAbiValidation
              io.github.oshai:kotlin-logging-jvm:5.1.0=ktlint,ktlintBaselineReporter,ktlintReporter,ktlintRuleset
              io.github.oshai:kotlin-logging:5.1.0=ktlint,ktlintBaselineReporter,ktlintReporter
              io.opentelemetry:opentelemetry-api:1.41.0=swiftExportClasspathResolvable
              io.opentelemetry:opentelemetry-context:1.41.0=swiftExportClasspathResolvable
              org.bouncycastle:bcpg-jdk18on:1.80=kotlinBouncyCastleConfiguration
              org.bouncycastle:bcpkix-jdk18on:1.80=kotlinBouncyCastleConfiguration
              org.bouncycastle:bcprov-jdk18on:1.80.2=kotlinBouncyCastleConfiguration
              org.bouncycastle:bcutil-jdk18on:1.80.2=kotlinBouncyCastleConfiguration
              org.checkerframework:checker-qual:3.43.0=swiftExportClasspathResolvable
              org.ec4j.core:ec4j-core:0.3.0=ktlint,ktlintBaselineReporter,ktlintRuleset
              org.jetbrains.intellij.deps:trove4j:1.0.20200330=ktlint,ktlintBaselineReporter,ktlintRuleset
              org.jetbrains.kotlin:abi-tools-api:2.2.21=kotlinInternalAbiValidation
              org.jetbrains.kotlin:abi-tools:2.2.21=kotlinInternalAbiValidation
              org.jetbrains.kotlin:kotlin-build-tools-api:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-build-tools-impl:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-compiler-embeddable:1.9.10=ktlint,ktlintBaselineReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-compiler-runner:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-daemon-client:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-daemon-embeddable:1.9.10=ktlint,ktlintBaselineReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-daemon-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-klib-commonizer-embeddable:2.2.21=kotlinKlibCommonizerClasspath
              org.jetbrains.kotlin:kotlin-metadata-jvm:2.2.21=kotlinInternalAbiValidation
              org.jetbrains.kotlin:kotlin-reflect:1.6.10=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,ktlint,ktlintBaselineReporter,ktlintRuleset,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-script-runtime:1.9.10=ktlint,ktlintBaselineReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-script-runtime:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-scripting-common:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-scripting-compiler-impl-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-scripting-jvm:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-stdlib-common:1.9.10=ktlint,ktlintBaselineReporter,ktlintReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.10=ktlint,ktlintBaselineReporter,ktlintReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.10=ktlint,ktlintBaselineReporter,ktlintReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib:1.9.10=ktlint,ktlintBaselineReporter,ktlintReporter,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib:2.2.21=apiDependenciesMetadata,compileClasspath,implementationDependenciesMetadata,kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,runtimeClasspath,swiftExportClasspathResolvable,testCompileClasspath,testImplementationDependenciesMetadata,testRuntimeClasspath
              org.jetbrains.kotlin:swift-export-embeddable:2.2.21=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-bom:1.7.3=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.4.1=ktlintReporter
              org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.7.3=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-core:1.4.1=ktlintReporter
              org.jetbrains.kotlinx:kotlinx-serialization-core:1.7.3=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.4.1=ktlintReporter
              org.jetbrains.kotlinx:kotlinx-serialization-json:1.4.1=ktlintReporter
              org.jetbrains:annotations:13.0=compileClasspath,kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,ktlint,ktlintBaselineReporter,ktlintReporter,ktlintRuleset,runtimeClasspath,swiftExportClasspathResolvable,testCompileClasspath,testRuntimeClasspath
              org.slf4j:slf4j-api:2.0.4=ktlint
              empty=annotationProcessor,compileOnlyDependenciesMetadata,intransitiveDependenciesMetadata,kotlinCompilerPluginClasspath,kotlinNativeCompilerPluginClasspath,kotlinScriptDefExtensions,testAnnotationProcessor,testApiDependenciesMetadata,testCompileOnlyDependenciesMetadata,testIntransitiveDependenciesMetadata,testKotlinScriptDefExtensions
              """,
            """
              ch.qos.logback:logback-classic:1.3.14=ktlint,ktlintRuleset
              ch.qos.logback:logback-core:1.3.14=ktlint,ktlintRuleset
              com.github.ajalt.clikt:clikt-core-jvm:5.0.2=ktlint,ktlintRuleset
              com.github.ajalt.clikt:clikt-core:5.0.2=ktlint,ktlintRuleset
              com.github.ajalt.clikt:clikt-jvm:5.0.2=ktlint,ktlintRuleset
              com.github.ajalt.clikt:clikt:5.0.2=ktlint,ktlintRuleset
              com.github.ajalt.colormath:colormath-jvm:3.6.0=ktlint,ktlintRuleset
              com.github.ajalt.colormath:colormath:3.6.0=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-core-jvm:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-core:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm-ffm-jvm:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm-ffm:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm-graal-ffi-jvm:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm-graal-ffi:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm-jna-jvm:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm-jna:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant-jvm:3.0.1=ktlint,ktlintRuleset
              com.github.ajalt.mordant:mordant:3.0.1=ktlint,ktlintRuleset
              com.github.ben-manes.caffeine:caffeine:2.9.3=swiftExportClasspathResolvable
              com.google.errorprone:error_prone_annotations:2.28.0=swiftExportClasspathResolvable
              com.pinterest.ktlint:ktlint-cli-reporter-baseline:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-checkstyle:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-core:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-format:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-html:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-json:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-plain-summary:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-plain:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-reporter-sarif:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli-ruleset-core:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-cli:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-logger:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-rule-engine-core:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-rule-engine:1.5.0=ktlint,ktlintRuleset
              com.pinterest.ktlint:ktlint-ruleset-standard:1.5.0=ktlint,ktlintRuleset
              dev.drewhamilton.poko:poko-annotations-jvm:0.18.0=ktlint,ktlintRuleset
              dev.drewhamilton.poko:poko-annotations:0.18.0=ktlint,ktlintRuleset
              io.github.detekt.sarif4k:sarif4k-jvm:0.6.0=ktlint,ktlintRuleset
              io.github.detekt.sarif4k:sarif4k:0.6.0=ktlint,ktlintRuleset
              io.github.java-diff-utils:java-diff-utils:4.12=kotlinInternalAbiValidation
              io.github.oshai:kotlin-logging-jvm:7.0.3=ktlint,ktlintRuleset
              io.opentelemetry:opentelemetry-api:1.41.0=swiftExportClasspathResolvable
              io.opentelemetry:opentelemetry-context:1.41.0=swiftExportClasspathResolvable
              net.java.dev.jna:jna:5.14.0=ktlint,ktlintRuleset
              org.bouncycastle:bcpg-jdk18on:1.80=kotlinBouncyCastleConfiguration
              org.bouncycastle:bcpkix-jdk18on:1.80=kotlinBouncyCastleConfiguration
              org.bouncycastle:bcprov-jdk18on:1.80.2=kotlinBouncyCastleConfiguration
              org.bouncycastle:bcutil-jdk18on:1.80.2=kotlinBouncyCastleConfiguration
              org.checkerframework:checker-qual:3.43.0=swiftExportClasspathResolvable
              org.ec4j.core:ec4j-core:1.1.0=ktlint,ktlintRuleset
              org.jetbrains.intellij.deps:trove4j:1.0.20200330=ktlint,ktlintRuleset
              org.jetbrains.kotlin:abi-tools-api:2.2.21=kotlinInternalAbiValidation
              org.jetbrains.kotlin:abi-tools:2.2.21=kotlinInternalAbiValidation
              org.jetbrains.kotlin:kotlin-build-tools-api:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-build-tools-impl:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-compiler-embeddable:2.1.0=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-compiler-runner:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-daemon-client:2.2.21=kotlinBuildToolsApiClasspath
              org.jetbrains.kotlin:kotlin-daemon-embeddable:2.1.0=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-daemon-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-klib-commonizer-embeddable:2.2.21=kotlinKlibCommonizerClasspath
              org.jetbrains.kotlin:kotlin-metadata-jvm:2.2.21=kotlinInternalAbiValidation
              org.jetbrains.kotlin:kotlin-reflect:1.6.10=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,ktlint,ktlintRuleset,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-script-runtime:2.1.0=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-script-runtime:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlin:kotlin-scripting-common:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-scripting-compiler-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-scripting-compiler-impl-embeddable:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-scripting-jvm:2.2.21=kotlinBuildToolsApiClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest
              org.jetbrains.kotlin:kotlin-stdlib-common:2.1.0=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.9.10=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.9.10=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib:2.1.0=ktlint,ktlintRuleset
              org.jetbrains.kotlin:kotlin-stdlib:2.2.21=apiDependenciesMetadata,compileClasspath,implementationDependenciesMetadata,kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,runtimeClasspath,swiftExportClasspathResolvable,testCompileClasspath,testImplementationDependenciesMetadata,testRuntimeClasspath
              org.jetbrains.kotlin:swift-export-embeddable:2.2.21=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.6.4=ktlint,ktlintRuleset
              org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0=kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-bom:1.7.3=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.4.1=ktlint,ktlintRuleset
              org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.7.3=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-core:1.4.1=ktlint,ktlintRuleset
              org.jetbrains.kotlinx:kotlinx-serialization-core:1.7.3=swiftExportClasspathResolvable
              org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.4.1=ktlint,ktlintRuleset
              org.jetbrains.kotlinx:kotlinx-serialization-json:1.4.1=ktlint,ktlintRuleset
              org.jetbrains:annotations:13.0=compileClasspath,kotlinBuildToolsApiClasspath,kotlinCompilerClasspath,kotlinCompilerPluginClasspathMain,kotlinCompilerPluginClasspathTest,kotlinInternalAbiValidation,kotlinKlibCommonizerClasspath,ktlint,ktlintRuleset,runtimeClasspath,swiftExportClasspathResolvable,testCompileClasspath,testRuntimeClasspath
              org.slf4j:slf4j-api:2.0.7=ktlint,ktlintRuleset
              empty=annotationProcessor,compileOnlyDependenciesMetadata,intransitiveDependenciesMetadata,kotlinCompilerPluginClasspath,kotlinNativeCompilerPluginClasspath,kotlinScriptDefExtensions,ktlintBaselineReporter,ktlintReporter,testAnnotationProcessor,testApiDependenciesMetadata,testCompileOnlyDependenciesMetadata,testIntransitiveDependenciesMetadata,testKotlinScriptDefExtensions
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            build("org.jetbrains.kotlin.jvm' version '2.2.21'\n    id 'org.jlleitschuh.gradle.ktlint", "12.3.0"),
            build("org.jetbrains.kotlin.jvm' version '2.2.21'\n    id 'org.jlleitschuh.gradle.ktlint", "15.0.1")
          )
        );
    }

    @Test
    void ktlintReportersThatFollowKtlint() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jlleitschuh.gradle.ktlint", "14.2.0", null)),
          text("empty=annotationProcessor,compileClasspath,ktlint\n", spec -> spec.path("gradle.lockfile").noTrim()),
          buildGradle(
            build("org.jlleitschuh.gradle.ktlint", "12.3.0"),
            spec -> spec.after(actual -> assertThat(actual)
              .contains("version '12.3.0'")
              .contains("It is not known what org.jlleitschuh.gradle.ktlint 14.2.0 adds to the build.")
              .actual())
          )
        );
    }

    @Test
    void springBootWithStrictLocking() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.springframework.boot", "3.2.0", null))
            .beforeRecipe(withToolingApi("8.14.5")),
          text(
            """
              org.slf4j:slf4j-api:2.0.7=compileClasspath,productionRuntimeClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              empty=annotationProcessor,developmentOnly,testAnnotationProcessor
              """,
            """
              org.slf4j:slf4j-api:2.0.9=compileClasspath,productionRuntimeClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              empty=annotationProcessor,developmentOnly,testAndDevelopmentOnly,testAnnotationProcessor
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            SPRING_BOOT.formatted("3.1.0"),
            SPRING_BOOT.formatted("3.2.0")
          )
        );
    }

    @Test
    void errorProne() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("net.ltgt.errorprone", "5.2.0", null)),
          text(
            """
              com.github.ben-manes.caffeine:caffeine:3.0.5=annotationProcessor,testAnnotationProcessor
              com.github.kevinstern:software-and-algorithms:1.0=annotationProcessor,testAnnotationProcessor
              com.google.auto.service:auto-service-annotations:1.0.1=annotationProcessor,testAnnotationProcessor
              com.google.auto.value:auto-value-annotations:1.9=annotationProcessor,testAnnotationProcessor
              com.google.auto:auto-common:1.2.2=annotationProcessor,testAnnotationProcessor
              com.google.code.findbugs:jsr305:3.0.2=annotationProcessor,testAnnotationProcessor
              com.google.errorprone:error_prone_annotation:2.36.0=annotationProcessor,testAnnotationProcessor
              com.google.errorprone:error_prone_annotations:2.36.0=annotationProcessor,testAnnotationProcessor
              com.google.errorprone:error_prone_check_api:2.36.0=annotationProcessor,testAnnotationProcessor
              com.google.errorprone:error_prone_core:2.36.0=annotationProcessor,testAnnotationProcessor
              com.google.errorprone:error_prone_type_annotations:2.36.0=annotationProcessor,testAnnotationProcessor
              com.google.errorprone:javac:9+181-r4173-1=errorproneJavac
              com.google.googlejavaformat:google-java-format:1.19.1=annotationProcessor,testAnnotationProcessor
              com.google.guava:failureaccess:1.0.1=annotationProcessor,testAnnotationProcessor
              com.google.guava:guava:32.1.3-jre=annotationProcessor,testAnnotationProcessor
              com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava=annotationProcessor,testAnnotationProcessor
              com.google.protobuf:protobuf-java:3.25.5=annotationProcessor,testAnnotationProcessor
              io.github.eisop:dataflow-errorprone:3.41.0-eisop1=annotationProcessor,testAnnotationProcessor
              io.github.java-diff-utils:java-diff-utils:4.12=annotationProcessor,testAnnotationProcessor
              javax.inject:javax.inject:1=annotationProcessor,testAnnotationProcessor
              org.checkerframework:checker-qual:3.37.0=annotationProcessor,testAnnotationProcessor
              org.jspecify:jspecify:1.0.0=annotationProcessor,testAnnotationProcessor
              org.pcollections:pcollections:4.0.1=annotationProcessor,testAnnotationProcessor
              empty=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            build("net.ltgt.errorprone", "4.4.0") + ERROR_PRONE,
            build("net.ltgt.errorprone", "5.2.0") + ERROR_PRONE
          )
        );
    }

    @Test
    void dynamicVersionInTheRootProject() {
        String root = """
          buildscript {
              repositories {
                  gradlePluginPortal()
              }
              dependencies {
                  classpath 'com.github.spotbugs.snom:spotbugs-gradle-plugin:%s'
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.spotbugs.snom", "spotbugs-gradle-plugin", "6.4.1", null)),
          settingsGradle("include 'app'"),
          buildGradle(root.formatted("6.2.+"), root.formatted("6.4.1")),
          text(
            """
              com.github.spotbugs:spotbugs-annotations:4.9.4=spotbugs
              com.github.spotbugs:spotbugs:4.9.4=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.13.1=spotbugs
              com.google.errorprone:error_prone_annotations:2.38.0=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.8=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.18.0=spotbugs
              org.apache.commons:commons-text:1.14.0=spotbugs
              org.apache.logging.log4j:log4j-api:2.25.1=spotbugs
              org.apache.logging.log4j:log4j-core:2.25.1=spotbugs
              org.dom4j:dom4j:2.2.0=spotbugs
              org.junit:junit-bom:5.13.4=spotbugs
              org.ow2.asm:asm-analysis:9.8=spotbugs
              org.ow2.asm:asm-commons:9.8=spotbugs
              org.ow2.asm:asm-tree:9.8=spotbugs
              org.ow2.asm:asm-util:9.8=spotbugs
              org.ow2.asm:asm:9.8=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.3.3=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            """
              com.github.spotbugs:spotbugs-annotations:4.9.5=spotbugs
              com.github.spotbugs:spotbugs:4.9.5=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.13.2=spotbugs
              com.google.errorprone:error_prone_annotations:2.41.0=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.9=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.18.0=spotbugs
              org.apache.commons:commons-text:1.14.0=spotbugs
              org.apache.logging.log4j:log4j-api:2.25.1=spotbugs
              org.apache.logging.log4j:log4j-core:2.25.1=spotbugs
              org.dom4j:dom4j:2.2.0=spotbugs
              org.junit:junit-bom:5.13.4=spotbugs
              org.ow2.asm:asm-analysis:9.8=spotbugs
              org.ow2.asm:asm-commons:9.8=spotbugs
              org.ow2.asm:asm-tree:9.8=spotbugs
              org.ow2.asm:asm-util:9.8=spotbugs
              org.ow2.asm:asm:9.8=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.3.3=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("app/gradle.lockfile").noTrim()
          ),
          buildGradle(
            """
              apply plugin: 'java-library'
              apply plugin: 'com.github.spotbugs'
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void modulesInBuildSrc() {
        String conventions = """
          plugins {
              id 'groovy-gradle-plugin'
          }
          repositories {
              gradlePluginPortal()
          }
          dependencies {
              implementation 'com.github.spotbugs.snom:spotbugs-gradle-plugin:%s'
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.spotbugs.snom", "spotbugs-gradle-plugin", "6.4.1", null)),
          text(
            """
              com.github.spotbugs:spotbugs-annotations:4.9.3=spotbugs
              com.github.spotbugs:spotbugs:4.9.3=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.12.1=spotbugs
              com.google.errorprone:error_prone_annotations:2.36.0=spotbugs
              commons-codec:commons-codec:1.15=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.5=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.17.0=spotbugs
              org.apache.commons:commons-text:1.13.0=spotbugs
              org.apache.httpcomponents.client5:httpclient5:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5:5.1.3=spotbugs
              org.apache.logging.log4j:log4j-api:2.24.3=spotbugs
              org.apache.logging.log4j:log4j-core:2.24.3=spotbugs
              org.dom4j:dom4j:2.1.4=spotbugs
              org.ow2.asm:asm-analysis:9.7.1=spotbugs
              org.ow2.asm:asm-commons:9.7.1=spotbugs
              org.ow2.asm:asm-tree:9.7.1=spotbugs
              org.ow2.asm:asm-util:9.7.1=spotbugs
              org.ow2.asm:asm:9.7.1=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.2.2=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            """
              com.github.spotbugs:spotbugs-annotations:4.9.5=spotbugs
              com.github.spotbugs:spotbugs:4.9.5=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.13.2=spotbugs
              com.google.errorprone:error_prone_annotations:2.41.0=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.9=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.18.0=spotbugs
              org.apache.commons:commons-text:1.14.0=spotbugs
              org.apache.logging.log4j:log4j-api:2.25.1=spotbugs
              org.apache.logging.log4j:log4j-core:2.25.1=spotbugs
              org.dom4j:dom4j:2.2.0=spotbugs
              org.junit:junit-bom:5.13.4=spotbugs
              org.ow2.asm:asm-analysis:9.8=spotbugs
              org.ow2.asm:asm-commons:9.8=spotbugs
              org.ow2.asm:asm-tree:9.8=spotbugs
              org.ow2.asm:asm-util:9.8=spotbugs
              org.ow2.asm:asm:9.8=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.3.3=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(conventions.formatted("6.2.1"), conventions.formatted("6.4.1"), spec -> spec.path("buildSrc/build.gradle")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
                  id 'com.github.spotbugs'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              """
          )
        );
    }

    @Test
    void partsOfThePluginItself() {
        upgrade("io.gitlab.arturbosch.detekt", "1.23.5", "1.23.8", true,
          """
            com.beust:jcommander:1.82=detekt
            io.github.davidburstrom.contester:contester-breakpoint:0.2.0=detekt
            io.github.detekt.sarif4k:sarif4k-jvm:0.4.0=detekt
            io.github.detekt.sarif4k:sarif4k:0.4.0=detekt
            io.gitlab.arturbosch.detekt:detekt-api:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-cli:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-core:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-metrics:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-parser:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-psi-utils:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-report-html:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-report-md:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-report-sarif:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-report-txt:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-report-xml:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-complexity:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-coroutines:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-documentation:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-empty:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-errorprone:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-exceptions:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-naming:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-performance:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-style:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-rules:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-tooling:1.23.5=detekt
            io.gitlab.arturbosch.detekt:detekt-utils:1.23.5=detekt
            org.jetbrains.intellij.deps:trove4j:1.0.20200330=detekt
            org.jetbrains.kotlin:kotlin-compiler-embeddable:1.9.22=detekt
            org.jetbrains.kotlin:kotlin-daemon-embeddable:1.9.22=detekt
            org.jetbrains.kotlin:kotlin-reflect:1.9.22=detekt
            org.jetbrains.kotlin:kotlin-script-runtime:1.9.22=detekt
            org.jetbrains.kotlin:kotlin-stdlib-common:1.9.22=detekt
            org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.21=detekt
            org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21=detekt
            org.jetbrains.kotlin:kotlin-stdlib:1.9.22=detekt
            org.jetbrains.kotlinx:kotlinx-html-jvm:0.8.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.4.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-core:1.4.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.4.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-json:1.4.1=detekt
            org.jetbrains:annotations:13.0=detekt
            org.snakeyaml:snakeyaml-engine:2.6=detekt
            empty=annotationProcessor,compileClasspath,detektPlugins,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
            """,
          """
            dev.drewhamilton.poko:poko-annotations-jvm:0.17.1=detekt
            dev.drewhamilton.poko:poko-annotations:0.17.1=detekt
            io.github.davidburstrom.contester:contester-breakpoint:0.2.0=detekt
            io.github.detekt.sarif4k:sarif4k-jvm:0.6.0=detekt
            io.github.detekt.sarif4k:sarif4k:0.6.0=detekt
            io.gitlab.arturbosch.detekt:detekt-api:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-cli:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-core:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-metrics:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-parser:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-psi-utils:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-report-html:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-report-md:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-report-sarif:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-report-txt:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-report-xml:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-complexity:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-coroutines:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-documentation:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-empty:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-errorprone:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-exceptions:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-naming:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-performance:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules-style:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-rules:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-tooling:1.23.8=detekt
            io.gitlab.arturbosch.detekt:detekt-utils:1.23.8=detekt
            org.jcommander:jcommander:1.85=detekt
            org.jetbrains.intellij.deps:trove4j:1.0.20200330=detekt
            org.jetbrains.kotlin:kotlin-compiler-embeddable:2.0.21=detekt
            org.jetbrains.kotlin:kotlin-daemon-embeddable:2.0.21=detekt
            org.jetbrains.kotlin:kotlin-reflect:2.0.21=detekt
            org.jetbrains.kotlin:kotlin-script-runtime:2.0.21=detekt
            org.jetbrains.kotlin:kotlin-stdlib-common:2.0.21=detekt
            org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.21=detekt
            org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21=detekt
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=detekt
            org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.6.4=detekt
            org.jetbrains.kotlinx:kotlinx-html-jvm:0.8.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.4.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-core:1.4.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.4.1=detekt
            org.jetbrains.kotlinx:kotlinx-serialization-json:1.4.1=detekt
            org.jetbrains:annotations:13.0=detekt
            org.snakeyaml:snakeyaml-engine:2.7=detekt
            empty=annotationProcessor,compileClasspath,detektPlugins,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
            """
        );
    }

    @Test
    void toolVersionThatTheBuildSets() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          text(
            """
              com.github.spotbugs:spotbugs-annotations:4.9.3=spotbugs
              com.github.spotbugs:spotbugs:4.9.3=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.12.1=spotbugs
              com.google.errorprone:error_prone_annotations:2.36.0=spotbugs
              commons-codec:commons-codec:1.15=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.5=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.17.0=spotbugs
              org.apache.commons:commons-text:1.13.0=spotbugs
              org.apache.httpcomponents.client5:httpclient5:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5:5.1.3=spotbugs
              org.apache.logging.log4j:log4j-api:2.24.3=spotbugs
              org.apache.logging.log4j:log4j-core:2.24.3=spotbugs
              org.dom4j:dom4j:2.1.4=spotbugs
              org.ow2.asm:asm-analysis:9.7.1=spotbugs
              org.ow2.asm:asm-commons:9.7.1=spotbugs
              org.ow2.asm:asm-tree:9.7.1=spotbugs
              org.ow2.asm:asm-util:9.7.1=spotbugs
              org.ow2.asm:asm:9.7.1=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.2.2=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            SPOTBUGS_WITH_TOOL_VERSION.formatted("6.2.1", "'4.9.3'"),
            SPOTBUGS_WITH_TOOL_VERSION.formatted("6.4.1", "'4.9.3'")
          )
        );
    }

    @Test
    void toolVersionInAKotlinScript() {
        String build = """
          plugins {
              `java-library`
              id("io.gitlab.arturbosch.detekt") version "%s"
          }
          repositories {
              mavenCentral()
          }
          dependencyLocking {
              lockAllConfigurations()
          }
          detekt {
              toolVersion = "1.23.5"
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("io.gitlab.arturbosch.detekt", "1.23.8", null)),
          text(
            """
              com.beust:jcommander:1.82=detekt
              io.github.davidburstrom.contester:contester-breakpoint:0.2.0=detekt
              io.github.detekt.sarif4k:sarif4k-jvm:0.4.0=detekt
              io.github.detekt.sarif4k:sarif4k:0.4.0=detekt
              io.gitlab.arturbosch.detekt:detekt-api:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-cli:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-core:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-metrics:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-parser:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-psi-utils:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-report-html:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-report-md:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-report-sarif:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-report-txt:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-report-xml:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-complexity:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-coroutines:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-documentation:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-empty:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-errorprone:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-exceptions:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-naming:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-performance:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules-style:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-rules:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-tooling:1.23.5=detekt
              io.gitlab.arturbosch.detekt:detekt-utils:1.23.5=detekt
              org.jetbrains.intellij.deps:trove4j:1.0.20200330=detekt
              org.jetbrains.kotlin:kotlin-compiler-embeddable:1.9.22=detekt
              org.jetbrains.kotlin:kotlin-daemon-embeddable:1.9.22=detekt
              org.jetbrains.kotlin:kotlin-reflect:1.9.22=detekt
              org.jetbrains.kotlin:kotlin-script-runtime:1.9.22=detekt
              org.jetbrains.kotlin:kotlin-stdlib-common:1.9.22=detekt
              org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.21=detekt
              org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.21=detekt
              org.jetbrains.kotlin:kotlin-stdlib:1.9.22=detekt
              org.jetbrains.kotlinx:kotlinx-html-jvm:0.8.1=detekt
              org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.4.1=detekt
              org.jetbrains.kotlinx:kotlinx-serialization-core:1.4.1=detekt
              org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.4.1=detekt
              org.jetbrains.kotlinx:kotlinx-serialization-json:1.4.1=detekt
              org.jetbrains:annotations:13.0=detekt
              org.snakeyaml:snakeyaml-engine:2.6=detekt
              empty=annotationProcessor,compileClasspath,detektPlugins,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradleKts(build.formatted("1.23.5"), build.formatted("1.23.8"))
        );
    }

    @Test
    void toolVersionThatTheBuildWorksOut() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          text(
            """
              com.github.spotbugs:spotbugs-annotations:4.9.3=spotbugs
              com.github.spotbugs:spotbugs:4.9.3=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.12.1=spotbugs
              com.google.errorprone:error_prone_annotations:2.36.0=spotbugs
              commons-codec:commons-codec:1.15=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.5=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.17.0=spotbugs
              org.apache.commons:commons-text:1.13.0=spotbugs
              org.apache.httpcomponents.client5:httpclient5:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5:5.1.3=spotbugs
              org.apache.logging.log4j:log4j-api:2.24.3=spotbugs
              org.apache.logging.log4j:log4j-core:2.24.3=spotbugs
              org.dom4j:dom4j:2.1.4=spotbugs
              org.ow2.asm:asm-analysis:9.7.1=spotbugs
              org.ow2.asm:asm-commons:9.7.1=spotbugs
              org.ow2.asm:asm-tree:9.7.1=spotbugs
              org.ow2.asm:asm-util:9.7.1=spotbugs
              org.ow2.asm:asm:9.7.1=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.2.2=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            SPOTBUGS_WITH_TOOL_VERSION.formatted("6.2.1", "['4', '9', '3'].join('.')"),
            WARNING.formatted("It is not known what com.github.spotbugs 6.4.1 adds to the build. " +
                              "The build sets the version of spotbugs with something other than text.") +
            SPOTBUGS_WITH_TOOL_VERSION.formatted("6.2.1", "['4', '9', '3'].join('.')")
          )
        );
    }

    @Test
    void versionThatIsNotKnown() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.jlleitschuh.gradle.ktlint", "12.1.0", null)),
          text("empty=annotationProcessor,compileClasspath,ktlint\n", spec -> spec.path("gradle.lockfile").noTrim()),
          buildGradle(
            build("org.jlleitschuh.gradle.ktlint", "11.6.1"),
            spec -> spec.after(actual -> assertThat(actual)
              .contains("version '11.6.1'")
              .contains("It is not known what org.jlleitschuh.gradle.ktlint 12.1.0 adds to the build. It may be what adds ")
              .actual())
          )
        );
    }

    @Test
    void whatOtherPluginsAdd() {
        upgradeWith("id 'io.freefair.lombok' version '9.0.0'", "", "com.gradleup.shadow", "8.3.5", "8.3.6", true);
    }

    @Test
    void strictLockingOfAPluginThatIsNotKnown() {
        upgradeWith("", "lockMode = LockMode.STRICT", "com.gradleup.shadow", "8.3.5", "8.3.6", false);
    }

    private void upgradeWith(String otherPlugin, String locking, String pluginId, String from, String to, boolean upgraded) {
        String build = """
          plugins {
              id 'java'
              %s
              id '%s' version '%s'
          }
          repositories {
              mavenCentral()
          }
          dependencyLocking {
              lockAllConfigurations()
              %s
          }
          """;
        String before = build.formatted(otherPlugin, pluginId, from, locking);
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion(pluginId, to, null)).afterRecipe(run -> {
          }),
          text("empty=annotationProcessor,compileClasspath\n", spec -> spec.path("gradle.lockfile").noTrim()),
          buildGradle(
            before,
            upgraded ? build.formatted(otherPlugin, pluginId, to, locking) :
              WARNING.formatted("It is not known what " + pluginId + " " + to + " adds to the build. " +
                                "With strict locking, a configuration that it adds would break the build.") + before
          )
        );
    }

    @Test
    void versionInTheRootProject() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.spotbugs", "6.4.1", null)),
          settingsGradle("include 'app'"),
          buildGradle(
            """
              plugins {
                  id 'com.github.spotbugs' version '6.2.1' apply false
              }
              """,
            """
              plugins {
                  id 'com.github.spotbugs' version '6.4.1' apply false
              }
              """
          ),
          text(
            """
              com.github.spotbugs:spotbugs-annotations:4.9.3=spotbugs
              com.github.spotbugs:spotbugs:4.9.3=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.12.1=spotbugs
              com.google.errorprone:error_prone_annotations:2.36.0=spotbugs
              commons-codec:commons-codec:1.15=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.5=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.17.0=spotbugs
              org.apache.commons:commons-text:1.13.0=spotbugs
              org.apache.httpcomponents.client5:httpclient5:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5:5.1.3=spotbugs
              org.apache.logging.log4j:log4j-api:2.24.3=spotbugs
              org.apache.logging.log4j:log4j-core:2.24.3=spotbugs
              org.dom4j:dom4j:2.1.4=spotbugs
              org.ow2.asm:asm-analysis:9.7.1=spotbugs
              org.ow2.asm:asm-commons:9.7.1=spotbugs
              org.ow2.asm:asm-tree:9.7.1=spotbugs
              org.ow2.asm:asm-util:9.7.1=spotbugs
              org.ow2.asm:asm:9.7.1=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.2.2=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            """
              com.github.spotbugs:spotbugs-annotations:4.9.5=spotbugs
              com.github.spotbugs:spotbugs:4.9.5=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.13.2=spotbugs
              com.google.errorprone:error_prone_annotations:2.41.0=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.9=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.18.0=spotbugs
              org.apache.commons:commons-text:1.14.0=spotbugs
              org.apache.logging.log4j:log4j-api:2.25.1=spotbugs
              org.apache.logging.log4j:log4j-core:2.25.1=spotbugs
              org.dom4j:dom4j:2.2.0=spotbugs
              org.junit:junit-bom:5.13.4=spotbugs
              org.ow2.asm:asm-analysis:9.8=spotbugs
              org.ow2.asm:asm-commons:9.8=spotbugs
              org.ow2.asm:asm-tree:9.8=spotbugs
              org.ow2.asm:asm-util:9.8=spotbugs
              org.ow2.asm:asm:9.8=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.3.3=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("app/gradle.lockfile").noTrim()
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
                  id 'com.github.spotbugs'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              """,
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void modulesOnTheClasspath() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.github.spotbugs.snom", "spotbugs-gradle-plugin", "6.4.1", null)),
          text(
            """
              com.github.spotbugs:spotbugs-annotations:4.9.3=spotbugs
              com.github.spotbugs:spotbugs:4.9.3=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.12.1=spotbugs
              com.google.errorprone:error_prone_annotations:2.36.0=spotbugs
              commons-codec:commons-codec:1.15=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.5=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.17.0=spotbugs
              org.apache.commons:commons-text:1.13.0=spotbugs
              org.apache.httpcomponents.client5:httpclient5:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=spotbugs
              org.apache.httpcomponents.core5:httpcore5:5.1.3=spotbugs
              org.apache.logging.log4j:log4j-api:2.24.3=spotbugs
              org.apache.logging.log4j:log4j-core:2.24.3=spotbugs
              org.dom4j:dom4j:2.1.4=spotbugs
              org.ow2.asm:asm-analysis:9.7.1=spotbugs
              org.ow2.asm:asm-commons:9.7.1=spotbugs
              org.ow2.asm:asm-tree:9.7.1=spotbugs
              org.ow2.asm:asm-util:9.7.1=spotbugs
              org.ow2.asm:asm:9.7.1=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.2.2=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            """
              com.github.spotbugs:spotbugs-annotations:4.9.5=spotbugs
              com.github.spotbugs:spotbugs:4.9.5=spotbugs
              com.github.stephenc.jcip:jcip-annotations:1.0-1=spotbugs
              com.google.code.findbugs:jsr305:3.0.2=spotbugs
              com.google.code.gson:gson:2.13.2=spotbugs
              com.google.errorprone:error_prone_annotations:2.41.0=spotbugs
              jaxen:jaxen:2.0.0=spotbugs
              net.sf.saxon:Saxon-HE:12.9=spotbugs
              org.apache.bcel:bcel:6.10.0=spotbugs
              org.apache.commons:commons-lang3:3.18.0=spotbugs
              org.apache.commons:commons-text:1.14.0=spotbugs
              org.apache.logging.log4j:log4j-api:2.25.1=spotbugs
              org.apache.logging.log4j:log4j-core:2.25.1=spotbugs
              org.dom4j:dom4j:2.2.0=spotbugs
              org.junit:junit-bom:5.13.4=spotbugs
              org.ow2.asm:asm-analysis:9.8=spotbugs
              org.ow2.asm:asm-commons:9.8=spotbugs
              org.ow2.asm:asm-tree:9.8=spotbugs
              org.ow2.asm:asm-util:9.8=spotbugs
              org.ow2.asm:asm:9.8=spotbugs
              org.slf4j:slf4j-api:2.0.17=spotbugs,spotbugsSlf4j
              org.slf4j:slf4j-simple:2.0.17=spotbugsSlf4j
              org.xmlresolver:xmlresolver:5.3.3=spotbugs
              empty=annotationProcessor,compileClasspath,runtimeClasspath,spotbugsPlugins,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            CLASSPATH.formatted("6.2.1"),
            CLASSPATH.formatted("6.4.1")
          )
        );
    }

    private static final String WARNING = "/*~~(The lockfile can't be updated, so the dependencies were not changed: %s)~~>*/";

    private static final String SPOTBUGS_WITH_TOOL_VERSION = """
      plugins {
          id 'java-library'
          id 'com.github.spotbugs' version '%s'
      }
      repositories {
          mavenCentral()
      }
      dependencyLocking {
          lockAllConfigurations()
      }
      spotbugs {
          toolVersion = %s
      }
      """;

    private static final String SPRING_BOOT = """
      plugins {
          id 'java-library'
          id 'io.spring.dependency-management' version '1.1.7'
          id 'org.springframework.boot' version '%s'
      }
      repositories {
          mavenCentral()
      }
      dependencyLocking {
          lockAllConfigurations()
          lockMode = LockMode.STRICT
      }
      dependencies {
          implementation 'org.slf4j:slf4j-api'
      }
      """;

    private static final String ERROR_PRONE = """
      dependencies {
          errorprone 'com.google.errorprone:error_prone_core:2.36.0'
      }
      """;

    private static final String CLASSPATH = """
      buildscript {
          repositories {
              gradlePluginPortal()
          }
          dependencies {
              classpath 'com.github.spotbugs.snom:spotbugs-gradle-plugin:%s'
          }
      }
      apply plugin: 'java-library'
      apply plugin: 'com.github.spotbugs'
      repositories {
          mavenCentral()
      }
      dependencyLocking {
          lockAllConfigurations()
      }
      """;
}
