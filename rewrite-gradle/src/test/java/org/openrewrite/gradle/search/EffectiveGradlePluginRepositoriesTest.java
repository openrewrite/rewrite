/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.gradle.search;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.search.EffectiveRepositoryAssertions.expectedWithUrls;
import static org.openrewrite.gradle.search.EffectiveRepositoryAssertions.gradlePluginPortal;
import static org.openrewrite.gradle.search.EffectiveRepositoryAssertions.withoutTrailingSlashes;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.maven.search.EffectiveMavenRepositoriesTable.Row;

class EffectiveGradlePluginRepositoriesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.afterRecipe(matchesRealGradle());
        spec.beforeRecipe(withToolingApi())
            .recipe(new EffectiveGradlePluginRepositories(true));
    }

    @DocumentExample
    @Test
    void pluginRepositories() {
        rewriteRun(
          settingsGradle(
            """
              rootProject.name = 'my-project'
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual, List.of(gradlePluginPortal()), """
              rootProject.name = 'my-project'
              """))
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual, List.of(gradlePluginPortal()), """
              plugins {
                  id 'java'
              }
              """))
          )
        );
    }

    @Test
    void multiplePluginRepositoriesInSettingsGradle() {
        rewriteRun(
          settingsGradle(
            """
              pluginManagement {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                      gradlePluginPortal()
                  }
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual,
              List.of("https://repo.spring.io/milestone", gradlePluginPortal()), """
              pluginManagement {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                      gradlePluginPortal()
                  }
              }
              """))
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual,
              List.of("https://repo.spring.io/milestone", gradlePluginPortal()), """
              plugins {
                  id 'java'
              }
              """))
          )
        );
    }

    @Test
    void pluginRepositoryInSettingsGradleKts() {
        rewriteRun(
          settingsGradleKts(
            """
              pluginManagement {
                  repositories {
                      maven { url = uri("https://repo.spring.io/milestone") }
                  }
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual, List.of("https://repo.spring.io/milestone"), """
              pluginManagement {
                  repositories {
                      maven { url = uri("https://repo.spring.io/milestone") }
                  }
              }
              """))
          ),
          buildGradleKts(
            """
              plugins {
                  id("java")
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual, List.of("https://repo.spring.io/milestone"), """
              plugins {
                  id("java")
              }
              """))
          )
        );
    }

    @Test
    void producesDataTable() {
        rewriteRun(
          spec -> spec
            .recipe(new EffectiveGradlePluginRepositories(false))
            .dataTable(Row.class, rows -> assertThat(withoutTrailingSlashes(rows)).contains(
              new Row("settings.gradle", "https://repo.spring.io/milestone"),
              new Row("settings.gradle", gradlePluginPortal()),
              new Row("build.gradle", "https://repo.spring.io/milestone"),
              new Row("build.gradle", gradlePluginPortal())
            )),
          settingsGradle(
            """
              pluginManagement {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                      gradlePluginPortal()
                  }
              }
              """,
            spec -> spec.path("settings.gradle")
          ),
          buildGradle(
            """
              buildscript {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                  }
              }

              plugins {
                  id 'java'
              }

              repositories {
                  mavenCentral()
              }
              """,
            spec -> spec.path("build.gradle")
          )
        );
    }

    @Test
    void noMarkersWhenDisabled() {
        rewriteRun(
          spec -> spec.recipe(new EffectiveGradlePluginRepositories(false)),
          settingsGradle(
            """
              pluginManagement {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                  }
              }
              """
          )
        );
    }

    @Test
    void buildscriptRepositoriesInBuildGradle() {
        rewriteRun(
          buildGradle(
            """
              buildscript {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                  }
              }

              plugins {
                  id 'java'
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual,
              List.of("https://repo.spring.io/milestone", gradlePluginPortal()), """
              buildscript {
                  repositories {
                      maven { url 'https://repo.spring.io/milestone' }
                  }
              }

              plugins {
                  id 'java'
              }
              """))
          )
        );
    }

    @Test
    void buildscriptRepositoriesInBuildGradleKts() {
        rewriteRun(
          buildGradleKts(
            """
              buildscript {
                  repositories {
                      maven { url = uri("https://repo.spring.io/milestone") }
                  }
              }

              plugins {
                  id("java")
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual,
              List.of("https://repo.spring.io/milestone", gradlePluginPortal()), """
              buildscript {
                  repositories {
                      maven { url = uri("https://repo.spring.io/milestone") }
                  }
              }

              plugins {
                  id("java")
              }
              """))
          )
        );
    }

    @Test
    void doesNotAffectProjectRepositoriesInBuildGradle() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
              }

              repositories {
                  maven { url 'https://repo.spring.io/milestone' }
              }
              """,
            spec -> spec.after(actual -> expectedWithUrls(actual, List.of(gradlePluginPortal()), """
              plugins {
                  id 'java'
              }

              repositories {
                  maven { url 'https://repo.spring.io/milestone' }
              }
              """))
          )
        );
    }
}
