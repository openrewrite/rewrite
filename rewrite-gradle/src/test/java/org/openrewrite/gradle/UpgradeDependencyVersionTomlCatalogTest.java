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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.toml.Assertions.toml;

class UpgradeDependencyVersionTomlCatalogTest implements RewriteTest {

    @DocumentExample
    @Test
    void bumpsInlineVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "1.0" }
              widgetB = { group = "com.acme", name = "widget-b", version = "1.0" }
              """,
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "2.0" }
              widgetB = { group = "com.acme", name = "widget-b", version = "1.0" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void bumpsStringNotation() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = "com.acme:widget-a:1.0"
              """,
            """
              [libraries]
              widgetA = "com.acme:widget-a:2.0"
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void bumpsRequiredVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { require = "1.0" } }
              """,
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { require = "2.0" } }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void bumpsStrictVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { group = "com.acme", name = "widget-a", version = { strictly = "1.0" } }
              """,
            """
              [libraries]
              widgetA = { group = "com.acme", name = "widget-a", version = { strictly = "2.0" } }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void bumpsPreferredVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { prefer = "1.0" } }
              """,
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { prefer = "2.0" } }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void bumpsRequiredVersionLeavingRejectsAlone() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { require = "1.0", reject = ["1.1", "1.2"] } }
              """,
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { require = "2.0", reject = ["1.1", "1.2"] } }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void leavesAVersionConstraintAlreadyAtTheNewVersionAlone() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { require = "2.0", reject = ["1.1"] } }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void bumpsAVersionConstraintDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-*", "2.0", null)),
          toml(
            """
              [versions]
              widget = { require = "1.0", reject = ["1.1"] }

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            """
              [versions]
              widget = { require = "2.0", reject = ["1.1"] }

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void targetingOneSharerOfAVersionConstraintDeclarationDetachesIt() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [versions]
              widget = { strictly = "1.0" }

              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { ref = "widget" } }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            """
              [versions]
              widget = { strictly = "1.0" }

              [libraries]
              widgetA = { module = "com.acme:widget-a", version = { require = "2.0" } }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void targetingOneSharerDetachesItFromTheSharedVersion() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [versions]
              widget = "1.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            """
              [versions]
              widget = "1.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "2.0" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void preservingDeclarationsSkipsAnIndependentlyTargetedCatalogSharer() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "30.1.1-jre", null, true)),
          toml(
            """
              [versions]
              guava = "29.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              guava-testlib = { module = "com.google.guava:guava-testlib", version.ref = "guava" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                implementation libs.guava
                testImplementation libs.guava.testlib
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void targetingEverySharerBumpsTheSharedVersion(boolean preserveVersionDeclarations) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-*", "2.0", null, preserveVersionDeclarations)),
          toml(
            """
              [versions]
              widget = "1.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            """
              [versions]
              widget = "2.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void pluginReferrerKeepsTheSharedVersionFromMoving() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-*", "2.0", null)),
          toml(
            """
              [versions]
              widget = "1.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }

              [plugins]
              widget = { id = "com.acme.widget", version.ref = "widget" }
              """,
            """
              [versions]
              widget = "1.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "2.0" }

              [plugins]
              widget = { id = "com.acme.widget", version.ref = "widget" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void sequentialRecipesDetachAllButTheLastReferrer() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null),
            new UpgradeDependencyVersion("com.acme", "widget-b", "2.0", null)
          ),
          toml(
            """
              [versions]
              widget = "1.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version.ref = "widget" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            """
              [versions]
              widget = "2.0"

              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "2.0" }
              widgetB = { module = "com.acme:widget-b", version.ref = "widget" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void symbolicVersionResolvedThroughTheBuildsRepositories() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "30.x", "-jre")),
          settingsGradle(
            """
              rootProject.name = 'catalog-file'
              """
          ),
          toml(
            """
              [libraries]
              guava = { module = "com.google.guava:guava", version = "29.0-jre" }
              """,
            """
              [libraries]
              guava = { module = "com.google.guava:guava", version = "30.1.1-jre" }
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

              dependencies {
                  implementation libs.guava
              }
              """
          )
        );
    }

    @Test
    void warnsAboutALibraryWhoseMetadataCannotBeDownloaded() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.x", null)),
          settingsGradle(
            """
              rootProject.name = 'catalog-file'
              """
          ),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "1.0" }
              """,
            // which repositories were tried, and so the rest of the warning, varies by environment
            spec -> spec.path("gradle/libs.versions.toml").after(actual -> {
                assertThat(actual).startsWith("~~(com.acme:widget-a failed. Unable to download metadata.");
                return actual;
            })
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }
              """
          )
        );
    }

    @Test
    void ignoresTomlThatIsNotACatalog() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.acme", "widget-a", "2.0", null)),
          toml(
            """
              [libraries]
              widgetA = { module = "com.acme:widget-a", version = "1.0" }
              """,
            spec -> spec.path("config.toml")
          )
        );
    }
}
