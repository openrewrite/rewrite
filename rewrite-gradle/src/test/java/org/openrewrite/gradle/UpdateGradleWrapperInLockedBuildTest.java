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
import org.openrewrite.test.SourceSpecs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradleKts;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * The expected lockfile is what Gradle 9.9.4 writes with {@code --update-locks} for the tools of its own plugins.
 */
class UpdateGradleWrapperInLockedBuildTest implements RewriteTest {
    private static final String WRAPPER = """
      distributionBase=GRADLE_USER_HOME
      distributionPath=wrapper/dists
      distributionUrl=https\\://services.gradle.org/distributions/gradle-%s-bin.zip
      zipStoreBase=GRADLE_USER_HOME
      zipStorePath=wrapper/dists
      """;

    private static final String BUILD = """
      plugins {
          id 'java'
          id 'checkstyle'
          id 'pmd'
          id 'codenarc'
          id 'jacoco'
      }
      repositories {
          mavenCentral()
      }
      dependencyLocking {
          lockAllConfigurations()
      }
      """;

    private static final String LOCKFILE = """
      com.beust:jcommander:1.48=pmd
      com.github.javaparser:javaparser-core:3.23.0=codenarc
      com.google.code.findbugs:jsr305:3.0.2=checkstyle
      com.google.code.gson:gson:2.8.9=pmd
      com.google.errorprone:error_prone_annotations:2.7.1=checkstyle
      com.google.guava:failureaccess:1.0.1=checkstyle
      com.google.guava:guava:31.0.1-jre=checkstyle
      com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava=checkstyle
      com.google.j2objc:j2objc-annotations:1.3=checkstyle
      com.puppycrawl.tools:checkstyle:9.3=checkstyle
      com.thoughtworks.qdox:qdox:1.12.1=codenarc
      commons-beanutils:commons-beanutils:1.9.4=checkstyle
      commons-collections:commons-collections:3.2.2=checkstyle
      info.picocli:picocli:4.6.2=checkstyle
      net.sf.saxon:Saxon-HE:10.6=checkstyle
      net.sourceforge.pmd:pmd-core:6.55.0=pmd
      net.sourceforge.pmd:pmd-java:6.55.0=pmd
      net.sourceforge.saxon:saxon:9.1.0.8=pmd
      org.antlr:antlr4-runtime:4.7.2=pmd
      org.antlr:antlr4-runtime:4.9.3=checkstyle
      org.apache.ant:ant-antlr:1.10.11=codenarc
      org.apache.ant:ant-junit:1.10.11=codenarc
      org.apache.commons:commons-lang3:3.8.1=pmd
      org.checkerframework:checker-qual:3.12.0=checkstyle
      org.codehaus.groovy:groovy-ant:3.0.9=codenarc
      org.codehaus.groovy:groovy-docgenerator:3.0.9=codenarc
      org.codehaus.groovy:groovy-groovydoc:3.0.9=codenarc
      org.codehaus.groovy:groovy-json:3.0.9=codenarc
      org.codehaus.groovy:groovy-templates:3.0.9=codenarc
      org.codehaus.groovy:groovy-xml:3.0.9=codenarc
      org.codehaus.groovy:groovy:3.0.9=codenarc
      org.codenarc:CodeNarc:3.2.0=codenarc
      org.gmetrics:GMetrics:2.1.0=codenarc
      org.jacoco:org.jacoco.agent:0.8.13=jacocoAgent,jacocoAnt
      org.jacoco:org.jacoco.ant:0.8.13=jacocoAnt
      org.jacoco:org.jacoco.core:0.8.13=jacocoAnt
      org.jacoco:org.jacoco.report:0.8.13=jacocoAnt
      org.javassist:javassist:3.28.0-GA=checkstyle
      org.ow2.asm:asm-commons:9.8=jacocoAnt
      org.ow2.asm:asm-tree:9.8=jacocoAnt
      org.ow2.asm:asm:9.4=pmd
      org.ow2.asm:asm:9.8=jacocoAnt
      org.reflections:reflections:0.10.2=checkstyle
      empty=annotationProcessor,compileClasspath,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
      """;

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new UpdateGradleWrapper("9.9.4", null, false, null, null))
          .beforeRecipe(withToolingApi("8.14.5"));
    }

    @Test
    void toolsOfGradlesOwnPlugins() {
        rewriteRun(
          text(
            LOCKFILE,
            """
              com.github.javaparser:javaparser-core:3.26.2=codenarc
              com.github.oowekyala.ooxml:nice-xml-messages:3.1=pmd
              com.google.code.findbugs:jsr305:3.0.2=checkstyle
              com.google.code.gson:gson:2.13.2=pmd
              com.google.errorprone:error_prone_annotations:2.36.0=checkstyle
              com.google.errorprone:error_prone_annotations:2.41.0=pmd
              com.google.guava:failureaccess:1.0.3=checkstyle
              com.google.guava:guava:33.4.8-jre=checkstyle
              com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava=checkstyle
              com.google.j2objc:j2objc-annotations:3.0.0=checkstyle
              com.puppycrawl.tools:checkstyle:10.24.0=checkstyle
              com.thoughtworks.qdox:qdox:1.12.1=codenarc
              commons-beanutils:commons-beanutils:1.10.1=checkstyle
              commons-codec:commons-codec:1.15=checkstyle
              commons-collections:commons-collections:3.2.2=checkstyle
              info.picocli:picocli:4.7.7=checkstyle
              net.sf.saxon:Saxon-HE:12.5=checkstyle
              net.sf.saxon:Saxon-HE:12.9=pmd
              net.sourceforge.pmd:pmd-ant:7.24.0=pmd
              net.sourceforge.pmd:pmd-core:7.24.0=pmd
              net.sourceforge.pmd:pmd-java:7.24.0=pmd
              org.antlr:antlr4-runtime:4.13.2=checkstyle
              org.antlr:antlr4-runtime:4.9.3=pmd
              org.apache.ant:ant-antlr:1.10.15=codenarc
              org.apache.ant:ant-junit:1.10.15=codenarc
              org.apache.commons:commons-lang3:3.20.0=pmd
              org.apache.commons:commons-lang3:3.8.1=checkstyle
              org.apache.commons:commons-text:1.3=checkstyle
              org.apache.groovy:groovy-ant:4.0.24=codenarc
              org.apache.groovy:groovy-bom:4.0.24=codenarc
              org.apache.groovy:groovy-docgenerator:4.0.24=codenarc
              org.apache.groovy:groovy-groovydoc:4.0.24=codenarc
              org.apache.groovy:groovy-json:4.0.24=codenarc
              org.apache.groovy:groovy-templates:4.0.24=codenarc
              org.apache.groovy:groovy-xml:4.0.24=codenarc
              org.apache.groovy:groovy:4.0.24=codenarc
              org.apache.httpcomponents.client5:httpclient5:5.1.3=checkstyle
              org.apache.httpcomponents.core5:httpcore5-h2:5.1.3=checkstyle
              org.apache.httpcomponents.core5:httpcore5:5.1.3=checkstyle
              org.apache.httpcomponents:httpclient:4.5.13=checkstyle
              org.apache.httpcomponents:httpcore:4.4.14=checkstyle
              org.apache.maven.doxia:doxia-core:1.12.0=checkstyle
              org.apache.maven.doxia:doxia-logging-api:1.12.0=checkstyle
              org.apache.maven.doxia:doxia-module-xdoc:1.12.0=checkstyle
              org.apache.maven.doxia:doxia-sink-api:1.12.0=checkstyle
              org.apache.xbean:xbean-reflect:3.7=checkstyle
              org.checkerframework:checker-qual:3.49.3=checkstyle
              org.checkerframework:checker-qual:4.0.0=pmd
              org.codehaus.plexus:plexus-classworlds:2.6.0=checkstyle
              org.codehaus.plexus:plexus-component-annotations:2.1.0=checkstyle
              org.codehaus.plexus:plexus-container-default:2.1.0=checkstyle
              org.codehaus.plexus:plexus-utils:3.3.0=checkstyle
              org.codenarc:CodeNarc:3.7.0-groovy-4.0=codenarc
              org.gmetrics:GMetrics-Groovy4:2.1.0=codenarc
              org.jacoco:org.jacoco.agent:0.8.15=jacocoAgent,jacocoAnt
              org.jacoco:org.jacoco.ant:0.8.15=jacocoAnt
              org.jacoco:org.jacoco.core:0.8.15=jacocoAnt
              org.jacoco:org.jacoco.report:0.8.15=jacocoAnt
              org.javassist:javassist:3.28.0-GA=checkstyle
              org.jspecify:jspecify:1.0.0=checkstyle
              org.ow2.asm:asm-commons:9.10.1=jacocoAnt
              org.ow2.asm:asm-tree:9.10.1=jacocoAnt
              org.ow2.asm:asm:9.10.1=jacocoAnt
              org.ow2.asm:asm:9.9.1=pmd
              org.pcollections:pcollections:4.0.2=pmd
              org.reflections:reflections:0.10.2=checkstyle
              org.slf4j:jul-to-slf4j:1.7.36=pmd
              org.xmlresolver:xmlresolver:5.2.2=checkstyle
              org.xmlresolver:xmlresolver:5.3.3=pmd
              empty=annotationProcessor,compileClasspath,mainPmdAuxClasspath,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testPmdAuxClasspath,testRuntimeClasspath
              """,
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(BUILD),
          wrapper("9.9.4")
        );
    }

    @Test
    void toolVersionsThatTheBuildWorksOut() {
        String build = BUILD + """
          checkstyle {
              toolVersion = ['9', '3'].join('.')
          }
          """;
        rewriteRun(
          text(LOCKFILE, spec -> spec.path("gradle.lockfile").noTrim()),
          buildGradle(
            build,
            "/*~~(The lockfile can't be updated, so the dependencies were not changed: It is not known what Gradle 9.9.4 adds " +
            "to the build. The build sets the version of checkstyle with something other than text.)~~>*/" + build
          ),
          wrapper(null)
        );
    }

    private static SourceSpecs wrapper(String after) {
        return properties(WRAPPER.formatted("8.14.5"), spec -> {
            spec.path("gradle/wrapper/gradle-wrapper.properties");
            if (after != null) {
                spec.after(actual -> assertThat(actual).contains("gradle-" + after + "-bin.zip").actual());
            }
        });
    }

    @Test
    void classpathsOfKotlinScripts() {
        rewriteRun(
          wrapper("9.9.4"),
          settingsGradleKts(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.8.0=classpath
            org.gradle.toolchains:foojay-resolver:0.8.0=classpath
            empty=
            """,
            spec -> spec.path("settings-gradle.lockfile").noTrim()
          ),
          buildGradleKts(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                `kotlin-dsl`
                id("com.github.spotbugs") version "6.2.1"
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
            com.google.code.gson:gson:2.8.9=classpath
            org.gradle.kotlin.kotlin-dsl:org.gradle.kotlin.kotlin-dsl.gradle.plugin:5.2.0=classpath
            org.gradle.kotlin:gradle-kotlin-dsl-plugins:5.2.0=classpath
            org.jetbrains.intellij.deps:trove4j:1.0.20200330=classpath
            org.jetbrains.kotlin:kotlin-assignment:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-build-statistics:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-build-tools-api:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-compiler-embeddable:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-compiler-runner:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-daemon-client:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-daemon-embeddable:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-annotations:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-idea-proto:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-idea:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-model:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-klib-commonizer-api:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-native-utils:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-sam-with-receiver:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-tooling-core:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-util-io:2.0.21=classpath
            org.jetbrains.kotlin:kotlin-util-klib:2.0.21=classpath
            org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.6.4=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.github.spotbugs.snom:spotbugs-gradle-plugin:6.2.1=classpath
            com.github.spotbugs:com.github.spotbugs.gradle.plugin:6.2.1=classpath
            com.google.code.gson:gson:2.11.0=classpath
            com.google.errorprone:error_prone_annotations:2.27.0=classpath
            org.gradle.kotlin.kotlin-dsl:org.gradle.kotlin.kotlin-dsl.gradle.plugin:6.7.13=classpath
            org.gradle.kotlin:gradle-kotlin-dsl-plugins:6.7.13=classpath
            org.jetbrains.kotlin:fus-statistics-gradle-plugin:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-assignment:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-build-statistics:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-build-tools-api:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-compiler-runner:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-daemon-client:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-annotations:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-api:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-idea-proto:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin-idea:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-gradle-plugins-bom:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-klib-commonizer-api:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-native-utils:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-sam-with-receiver:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-stdlib:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-tooling-core:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-util-io:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-util-klib-metadata:2.4.21=classpath
            org.jetbrains.kotlin:kotlin-util-klib:2.4.21=classpath
            org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.8.0=classpath
            org.jetbrains:annotations:13.0=classpath
            empty=
            """,
            spec -> spec.path("buildscript-gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void classpathsOfGroovyScripts() {
        rewriteRun(
          wrapper("9.9.4"),
          settingsGradle(
            """
            buildscript {
                dependencyLocking {
                    lockAllConfigurations()
                }
            }
            plugins {
                id 'org.gradle.toolchains.foojay-resolver-convention' version '0.8.0'
            }
            """
          ),
          text(
            """
            # This is a Gradle generated file for dependency locking.
            # Manual edits can break the build and are not advised.
            # This file is expected to be part of source control.
            com.google.code.gson:gson:2.10.1=classpath
            org.gradle.toolchains.foojay-resolver-convention:org.gradle.toolchains.foojay-resolver-convention.gradle.plugin:0.8.0=classpath
            org.gradle.toolchains:foojay-resolver:0.8.0=classpath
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
