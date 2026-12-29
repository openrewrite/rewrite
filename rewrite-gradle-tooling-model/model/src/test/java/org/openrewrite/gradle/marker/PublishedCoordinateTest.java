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
package org.openrewrite.gradle.marker;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.gradle.toolingapi.OpenRewriteModelBuilder;
import org.openrewrite.maven.tree.GroupArtifactVersion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

@DisabledIf("org.openrewrite.gradle.marker.GradleProjectTest#gradleOlderThan8")
class PublishedCoordinateTest {
    @TempDir
    static Path dir;

    static Map<String, GradleProject> projects;

    @BeforeAll
    static void build() throws IOException {
        Files.writeString(dir.resolve("settings.gradle"), """
          pluginManagement {
              repositories {
                  gradlePluginPortal()
                  mavenCentral()
              }
          }
          rootProject.name = 'root'
          """);
        Files.writeString(dir.resolve("build.gradle"), """
          plugins {
              id 'com.netflix.nebula.maven-publish' version '21.0.0' apply false
              id 'com.vanniktech.maven.publish' version '0.34.0' apply false
              id 'org.jetbrains.kotlin.multiplatform' version '2.1.20' apply false
          }
          subprojects {
              group = 'com.example'
              version = '1.0'
          }
          """);
        module("nothing", "plugins { id 'java-library' }");
        module("no-publications", "plugins { id 'java-library'; id 'maven-publish' }");
        module("renamed", """
          plugins { id 'java-library'; id 'maven-publish' }
          publishing { publications { main(MavenPublication) {
              from components.java
              groupId = 'com.other'
              artifactId = 'other'
              version = '2.0'
          } } }
          """);
        module("bom", """
          plugins { id 'java-platform'; id 'maven-publish' }
          publishing { publications { main(MavenPublication) { from components.javaPlatform } } }
          """);
        module("extra", """
          plugins { id 'java-library'; id 'maven-publish' }
          publishing { publications {
              docs(MavenPublication) { artifactId = 'extra-docs' }
              main(MavenPublication) { from components.java }
          } }
          """);
        module("ambiguous", """
          plugins { id 'java-library'; id 'maven-publish' }
          publishing { publications {
              one(MavenPublication) { artifactId = 'one' }
              two(MavenPublication) { artifactId = 'two' }
          } }
          """);
        module("gradle-plugin", """
          plugins { id 'java-gradle-plugin'; id 'maven-publish' }
          gradlePlugin { plugins { a { id = 'com.example.a'; implementationClass = 'A' } } }
          """);
        module("nebula", """
          plugins { id 'java-library'; id 'com.netflix.nebula.maven-publish' }
          publishing { publications { nebula(MavenPublication) { artifactId = 'renamed-nebula' } } }
          """);
        module("vanniktech", """
          plugins { id 'java-library'; id 'com.vanniktech.maven.publish' }
          mavenPublishing { coordinates('com.other', 'renamed-vanniktech', '2.0') }
          """);
        module("multiplatform", """
          plugins { id 'org.jetbrains.kotlin.multiplatform'; id 'maven-publish' }
          repositories { mavenCentral() }
          kotlin { jvm(); js { nodejs() } }
          """);
        projects = OpenRewriteModelBuilder.forProjectDirectory(dir.toFile(), null).getGradleProjectsByPath();
    }

    private static void module(String name, @Language("groovy") String build) throws IOException {
        Files.writeString(dir.resolve("settings.gradle"), Files.readString(dir.resolve("settings.gradle")) +
          "include '" + name + "'\n");
        Files.writeString(Files.createDirectory(dir.resolve(name)).resolve("build.gradle"), build);
    }

    @CsvSource({
      "renamed,        com.other,   other,              2.0",
      "bom,            com.example, bom,                1.0",
      "extra,          com.example, extra,              1.0",
      "gradle-plugin,  com.example, gradle-plugin,      1.0",
      "nebula,         com.example, renamed-nebula,     1.0",
      "vanniktech,     com.other,   renamed-vanniktech, 2.0",
      "multiplatform,  com.example, multiplatform,      1.0"
    })
    @ParameterizedTest
    void published(String module, String groupId, String artifactId, String version) {
        assertThat(publication(":" + module)).isEqualTo(new GroupArtifactVersion(groupId, artifactId, version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"nothing", "no-publications", "ambiguous"})
    void notPublished(String module) {
        assertThat(publication(":" + module)).isNull();
    }

    @Test
    void rootProject() {
        assertThat(publication(":")).isNull();
    }

    private static GroupArtifactVersion publication(String path) {
        return requireNonNull(projects.get(path)).getPublication();
    }
}
