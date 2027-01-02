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
package org.openrewrite.gradle;

import org.junit.jupiter.api.Test;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.VersionSource;
import org.openrewrite.gradle.plugins.UpgradePluginVersion;
import org.openrewrite.maven.table.DependencyExplain;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.UncheckedConsumer;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static java.util.stream.Collectors.toSet;
import static java.util.stream.Stream.of;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

/**
 * Versions that only {@link GradleProject#getVersionSources()} traces to the property or catalog they come from.
 */
class VersionSourcesTest implements RewriteTest {
    private static final String CAFFEINE = "com.github.ben-manes.caffeine:caffeine";
    private static final Recipe UPGRADE_CAFFEINE = new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null);

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle())
          .recipe(UPGRADE_CAFFEINE);
    }

    private static VersionSource source(String file, String name, String... dependencies) {
        Set<GroupArtifact> gas = of(dependencies).map(d -> d.split(":")).map(d -> new GroupArtifact(d[0], d[1])).collect(toSet());
        return new VersionSource(Path.of(file), name, gas);
    }

    private static UncheckedConsumer<List<SourceFile>> withSources(VersionSource... versionSources) {
        return sources -> {
            withToolingApi().accept(sources);
            sources.replaceAll(s -> s.getMarkers().findFirst(GradleProject.class)
              .map(p -> (SourceFile) s.withMarkers(s.getMarkers().setByType(p.withVersionSources(List.of(versionSources)))))
              .orElse(s));
        };
    }

    private static final String HELPER = """
      plugins {
          `java-library`
      }

      repositories {
          mavenCentral()
      }

      fun version(name: String) = project.property("${name}_version") as String

      dependencies {
          implementation("com.github.ben-manes.caffeine:caffeine:${version("caffeine")}")
          %s
      }
      """;

    @Test
    void propertyReadByAHelper() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE))),
          properties("caffeine_version=2.8.8", "caffeine_version=2.9.3", spec -> spec.path("gradle.properties")),
          buildGradleKts(HELPER.formatted(""))
        );
    }

    @Test
    void notRecorded() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          properties("caffeine_version=2.8.8", spec -> spec.path("gradle.properties")),
          buildGradleKts(HELPER.formatted(""))
        );
    }

    @Test
    void propertySharedWithADependencyThatHasNoSuchVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE, "com.google.code.gson:gson"))),
          properties("caffeine_version=2.8.8", spec -> spec.path("gradle.properties")),
          buildGradleKts(HELPER.formatted("implementation(\"com.google.code.gson:gson:${version(\"caffeine\")}\")"))
        );
    }

    @Test
    void propertyThatOnlyTheMarkerSaysIsShared() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE, "com.google.code.gson:gson"))),
          properties("caffeine_version=2.8.8", spec -> spec.path("gradle.properties")),
          buildGradleKts(
            HELPER.replace("${version(\"caffeine\")}", "${property(\"caffeine_version\")}")
              .formatted("implementation(\"com.google.code.gson:gson:${version(\"caffeine\")}\")"),
            HELPER.replace("${version(\"caffeine\")}", "2.9.3")
              .formatted("implementation(\"com.google.code.gson:gson:${version(\"caffeine\")}\")")
          )
        );
    }

    @Test
    void propertySharedWithADependencyThatHasTheVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE, "com.github.ben-manes.caffeine:guava"))),
          properties("caffeine_version=2.8.8", "caffeine_version=2.9.3", spec -> spec.path("gradle.properties")),
          buildGradleKts(HELPER.formatted("implementation(\"com.github.ben-manes.caffeine:guava:${version(\"caffeine\")}\")"))
        );
    }

    @Test
    void mapFilledFromTheCatalog() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle/libs.versions.toml", "caffeine", CAFFEINE))),
          toml(
            """
              [versions]
              caffeine = "2.8.8"
              """,
            """
              [versions]
              caffeine = "2.9.3"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              def catalog = extensions.getByType(VersionCatalogsExtension).named('libs')
              ext.deps = [:]
              catalog.versionAliases.each { deps[it] = catalog.findVersion(it).get().requiredVersion }

              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${deps.caffeine}"
              }
              """
          )
        );
    }

    @Test
    void mapFilledFromTheCatalogWithASharedVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle/libs.versions.toml", "caffeine", CAFFEINE, "com.google.code.gson:gson"))),
          toml(
            """
              [versions]
              caffeine = "2.8.8"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            MAP_FROM_CATALOG.formatted("${deps.caffeine}"),
            MAP_FROM_CATALOG.formatted("2.9.3")
          )
        );
    }

    private static final String MAP_FROM_CATALOG = """
      plugins {
          id 'java-library'
      }

      repositories {
          mavenCentral()
      }

      def catalog = extensions.getByType(VersionCatalogsExtension).named('libs')
      ext.deps = [:]
      catalog.versionAliases.each { deps[it] = catalog.findVersion(it).get().requiredVersion }

      dependencies {
          implementation "com.github.ben-manes.caffeine:caffeine:%s"
          implementation "com.google.code.gson:gson:${deps.caffeine}"
      }
      """;

    private static String settingsWithCatalog(String name, String file) {
        return """
          dependencyResolutionManagement {
              versionCatalogs {
                  %s {
                      from(files("%s"))
                  }
              }
          }
          """.formatted(name, file);
    }

    private static final String READS_CATALOG = """
      plugins {
          id 'java-library'
      }

      repositories {
          mavenCentral()
      }

      dependencies {
          implementation "com.github.ben-manes.caffeine:caffeine:${buildLibs.versions.caffeine.get()}"
      }
      """;

    @Test
    void catalogNamedDifferentlyFromItsFile() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle/build.versions.toml", "caffeine", CAFFEINE))),
          settingsGradle(settingsWithCatalog("buildLibs", "gradle/build.versions.toml")),
          toml(
            """
              [versions]
              caffeine = "2.8.8"
              """,
            """
              [versions]
              caffeine = "2.9.3"
              """,
            spec -> spec.path("gradle/build.versions.toml")
          ),
          buildGradle(READS_CATALOG)
        );
    }

    /**
     * Goes away with {@link org.openrewrite.gradle.internal.CatalogFileNames}.
     */
    @Test
    void catalogKnownOnlyByItsFileName() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          settingsGradle(settingsWithCatalog("buildLibs", "gradle/buildLibs.versions.toml")),
          toml(
            """
              [versions]
              caffeine = "2.8.8"
              """,
            """
              [versions]
              caffeine = "2.9.3"
              """,
            spec -> spec.path("gradle/buildLibs.versions.toml")
          ),
          buildGradle(READS_CATALOG)
        );
    }

    @Test
    void catalogFileWithAnyName() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle/deps.toml", "caffeine", CAFFEINE))),
          settingsGradle(settingsWithCatalog("buildLibs", "gradle/deps.toml")),
          toml(
            """
              [versions]
              caffeine = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "caffeine" }
              """,
            """
              [versions]
              caffeine = "2.9.3"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "caffeine" }
              """,
            spec -> spec.path("gradle/deps.toml")
          ),
          buildGradle(READS_CATALOG.replace("\"com.github.ben-manes.caffeine:caffeine:${buildLibs.versions.caffeine.get()}\"", "buildLibs.caffeine"))
        );
    }

    @Test
    void renameInACatalogFileWithAnyName() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle/deps.toml", "lang", "commons-lang:commons-lang")))
            .recipe(new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "3.14.0", null, null, null)),
          settingsGradle(settingsWithCatalog("buildLibs", "gradle/deps.toml")),
          toml(
            """
              [versions]
              lang = "2.6"

              [libraries]
              lang = { module = "commons-lang:commons-lang", version.ref = "lang" }
              """,
            """
              [versions]
              lang = "3.14.0"

              [libraries]
              lang = { module = "org.apache.commons:commons-lang3", version.ref = "lang" }
              """,
            spec -> spec.path("gradle/deps.toml")
          ),
          buildGradle(READS_CATALOG.replace("\"com.github.ben-manes.caffeine:caffeine:${buildLibs.versions.caffeine.get()}\"", "buildLibs.lang"))
        );
    }

    @Test
    void versionWithTextAroundIt() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "guava_version", "com.google.guava:guava")))
            .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "31.x", "-jre")),
          properties("guava_version=30.0", spec -> spec.path("gradle.properties")),
          buildGradleKts(HELPER.replace("com.github.ben-manes.caffeine:caffeine:${version(\"caffeine\")}",
            "com.google.guava:guava:${version(\"guava\")}-jre").formatted(""))
        );
    }

    @Test
    void pluginVersionReadThroughAProvider() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "shadow_version", "com.gradleup.shadow:com.gradleup.shadow.gradle.plugin")))
            .recipe(new UpgradePluginVersion("com.gradleup.shadow", "8.3.6", null)),
          properties("shadow_version=8.3.5", "shadow_version=8.3.6", spec -> spec.path("gradle.properties")),
          settingsGradleKts(
            """
              pluginManagement {
                  plugins {
                      id("com.gradleup.shadow") version providers.gradleProperty("shadow_version").get()
                  }
              }
              """
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("com.gradleup.shadow")
              }
              """
          )
        );
    }

    @Test
    void pluginVersionReadFromTheCatalog() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle/libs.versions.toml", "shadow", "com.gradleup.shadow:com.gradleup.shadow.gradle.plugin")))
            .recipe(new UpgradePluginVersion("com.gradleup.shadow", "8.3.6", null)),
          toml(
            """
              [versions]
              shadow = "8.3.5"
              """,
            """
              [versions]
              shadow = "8.3.6"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradleKts(
            """
              plugins {
                  java
                  id("com.gradleup.shadow") version libs.versions.shadow.get()
              }
              """
          )
        );
    }

    private static final String OTEL = """
      plugins {
          `java-library`
      }

      repositories {
          mavenCentral()
      }

      fun version(name: String) = project.property("${name}_version") as String

      dependencies {
          implementation("io.opentelemetry:opentelemetry-api:%s")
          implementation("io.opentelemetry:%s:${version("otel")}-alpha")
      }
      """;

    @Test
    void sharedWithAVersionWithTextAroundItThatIsNotPublished() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "otel_version",
              "io.opentelemetry:opentelemetry-api", "io.opentelemetry:opentelemetry-extension-incubator")))
            .recipe(new UpgradeDependencyVersion("io.opentelemetry", "opentelemetry-api", "1.40.0", null)),
          properties("otel_version=1.32.0", spec -> spec.path("gradle.properties")),
          buildGradleKts(
            OTEL.formatted("${property(\"otel_version\")}", "opentelemetry-extension-incubator"),
            OTEL.formatted("1.40.0", "opentelemetry-extension-incubator")
          )
        );
    }

    @Test
    void sharedWithAVersionWithTextAroundItThatIsPublished() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "otel_version",
              "io.opentelemetry:opentelemetry-api", "io.opentelemetry:opentelemetry-exporter-prometheus")))
            .recipe(new UpgradeDependencyVersion("io.opentelemetry", "opentelemetry-api", "1.40.0", null)),
          properties("otel_version=1.32.0", "otel_version=1.40.0", spec -> spec.path("gradle.properties")),
          buildGradleKts(OTEL.formatted("${property(\"otel_version\")}", "opentelemetry-exporter-prometheus"))
        );
    }

    @Test
    void versionThatDoesNotContainTheProperty() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE, "com.google.code.gson:gson"))),
          properties("caffeine_version=2.8.8", spec -> spec.path("gradle.properties")),
          buildGradleKts(
            HELPER.replace("${version(\"caffeine\")}", "${property(\"caffeine_version\")}")
              .formatted("implementation(\"com.google.code.gson:gson:${version(\"caffeine\").replace(\"2.8.8\", \"2.10\")}\")"),
            HELPER.replace("${version(\"caffeine\")}", "2.9.3")
              .formatted("implementation(\"com.google.code.gson:gson:${version(\"caffeine\").replace(\"2.8.8\", \"2.10\")}\")")
          )
        );
    }

    @Test
    void laterRecipeAsksForAHigherVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE)))
            .recipes(
              new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.x", null),
              new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "3.1.8", null))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(row -> row.getSourcePath() + " " + row.getOutcome())
              .containsExactlyInAnyOrder("build.gradle.kts Superseded", "gradle.properties Superseded",
                "build.gradle.kts Chosen", "gradle.properties Chosen")),
          properties("caffeine_version=2.8.8", "caffeine_version=3.1.8", spec -> spec.path("gradle.properties")),
          buildGradleKts(HELPER.formatted(""))
        );
    }

    @Test
    void renameOfADependencyThatOnlyTheMarkerSaysSharesItsVersion() {
        rewriteRun(
          spec -> spec.beforeRecipe(withSources(source("gradle.properties", "caffeine_version", CAFFEINE, "com.github.ben-manes.caffeine:guava")))
            .recipe(new ChangeDependency("com.github.ben-manes.caffeine", "caffeine", "com.google.guava", "guava", "33.0.0-jre", null, null, null)),
          properties("caffeine_version=2.8.8", spec -> spec.path("gradle.properties")),
          buildGradleKts(
            HELPER.replace("${version(\"caffeine\")}", "${property(\"caffeine_version\")}")
              .formatted("implementation(\"com.github.ben-manes.caffeine:guava:${version(\"caffeine\")}\")"),
            HELPER.replace("com.github.ben-manes.caffeine:caffeine:${version(\"caffeine\")}", "com.google.guava:guava:33.0.0-jre")
              .formatted("implementation(\"com.github.ben-manes.caffeine:guava:${version(\"caffeine\")}\")")
          )
        );
    }
}
