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
import org.openrewrite.Issue;
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.plugins.UpgradePluginVersion;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

/**
 * A build file whose text stays the same while a version it uses changes in another file.
 * {@link org.openrewrite.gradle.toolingapi.Assertions#matchesRealGradle()} checks its marker.
 */
@Issue("https://github.com/openrewrite/rewrite/issues/10447")
class VersionsWrittenElsewhereTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new UpgradeDependencyVersion("com.github.ben-manes.caffeine", "caffeine", "2.9.3", null));
    }

    private static void requests(SourceFile buildFile, String configuration, String version) {
        GradleProject project = buildFile.getMarkers().findFirst(GradleProject.class).orElseThrow();
        assertThat(project.getConfiguration(configuration).getRequested())
          .extracting(d -> d.getArtifactId() + ":" + d.getVersion())
          .contains("caffeine:" + version);
    }

    @Test
    void sharedCatalogVersionDetached() {
        rewriteRun(
          toml(
            """
              [versions]
              shared = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version.ref = "shared" }
              guava = { module = "com.github.ben-manes.caffeine:guava", version.ref = "shared" }
              """,
            """
              [versions]
              shared = "2.8.8"

              [libraries]
              caffeine = { module = "com.github.ben-manes.caffeine:caffeine", version = "2.9.3" }
              guava = { module = "com.github.ben-manes.caffeine:guava", version.ref = "shared" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          settingsGradle("include 'app', 'other'"),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation libs.caffeine
                  implementation libs.guava
              }
              """,
            spec -> spec.path("app/build.gradle").afterRecipe(cu -> requests(cu, "implementation", "2.9.3"))
          ),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'com.google.code.findbugs:jsr305:3.0.2'
              }
              """,
            spec -> spec.path("other/build.gradle")
          )
        );
    }

    @Test
    void propertyInAppliedScript() {
        rewriteRun(
          buildGradle(
            """
              ext {
                  caffeineVersion = '2.8.8'
              }
              """,
            """
              ext {
                  caffeineVersion = '2.9.3'
              }
              """,
            spec -> spec.path("gradle/dependencies.gradle")
          ),
          buildGradle(
            """
              plugins { id 'java-library' }
              apply from: 'gradle/dependencies.gradle'
              repositories { mavenCentral() }
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """,
            spec -> spec.afterRecipe(cu -> requests(cu, "implementation", "2.9.3"))
          )
        );
    }

    /**
     * The properties file is visited before the only build file that knows the repositories, and an untargeted
     * dependency shares the property.
     */
    @Test
    void propertySharedWithUntargetedDependencyOfSubproject() {
        rewriteRun(
          properties(
            "caffeineVersion=2.8.8",
            "caffeineVersion=2.9.3",
            spec -> spec.path("gradle.properties")
          ),
          settingsGradle("include 'app'"),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
                  implementation "com.github.ben-manes.caffeine:guava:${caffeineVersion}"
              }
              """,
            spec -> spec.path("app/build.gradle").afterRecipe(cu -> requests(cu, "implementation", "2.9.3"))
          )
        );
    }

    @Test
    void onlyTheProjectWhosePropertyChanges() {
        rewriteRun(
          settingsGradle("include 'app', 'other'"),
          properties(
            "caffeineVersion=2.8.8",
            "caffeineVersion=2.9.3",
            spec -> spec.path("app/gradle.properties")
          ),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${caffeineVersion}"
              }
              """,
            spec -> spec.path("app/build.gradle").afterRecipe(cu -> requests(cu, "implementation", "2.9.3"))
          ),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              def computed = ['2', '8', '8'].join('.')
              dependencies {
                  implementation "com.github.ben-manes.caffeine:caffeine:${computed}"
              }
              """,
            spec -> spec.path("other/build.gradle").afterRecipe(cu -> requests(cu, "implementation", "2.8.8"))
          )
        );
    }

    @Test
    void pluginInCatalog() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.johnrengelman.shadow", "7.1.2", null)),
          toml(
            """
              [plugins]
              shadow = { id = "com.github.johnrengelman.shadow", version = "7.1.0" }
              """,
            """
              [plugins]
              shadow = { id = "com.github.johnrengelman.shadow", version = "7.1.2" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(
            """
              plugins {
                  alias(libs.plugins.shadow)
              }
              """
          )
        );
    }

    @Test
    void pluginInSettings() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("com.github.johnrengelman.shadow", "7.1.2", null)),
          settingsGradle(
            """
              pluginManagement {
                  plugins {
                      id 'com.github.johnrengelman.shadow' version '7.1.0'
                  }
              }
              """,
            """
              pluginManagement {
                  plugins {
                      id 'com.github.johnrengelman.shadow' version '7.1.2'
                  }
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'com.github.johnrengelman.shadow'
              }
              """
          )
        );
    }

    @Test
    void springBootPluginInGradleProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradePluginVersion("org.springframework.boot", "3.0.13", null)),
          properties(
            "springBootVersion=3.0.12",
            "springBootVersion=3.0.13",
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version "${springBootVersion}"
                  id 'io.spring.dependency-management' version '1.1.4'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-json'
              }
              """
          )
        );
    }

    @Test
    void importedBomInGradleProperties() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies", "3.0.13", null)),
          properties(
            "springBootVersion=3.0.12",
            "springBootVersion=3.0.13",
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.4'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  imports {
                      mavenBom "org.springframework.boot:spring-boot-dependencies:${springBootVersion}"
                  }
              }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-json'
              }
              """
          )
        );
    }
}
