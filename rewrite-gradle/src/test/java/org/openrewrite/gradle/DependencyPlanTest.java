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

import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.Wrapper;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.plugins.UpgradePluginVersion;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.maven.table.DependencyExplain;
import org.openrewrite.table.SourcesFileResults;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

class DependencyPlanTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi());
    }

    private static Recipe httpclient(String version) {
        return new UpgradeDependencyVersion("org.apache.httpcomponents", "httpclient", version, null);
    }

    /**
     * The outcomes of the requests that could change something, in recipe order.
     */
    private static Consumer<RecipeSpec> outcomes(String... requestedAndOutcome) {
        return spec -> spec.dataTable(DependencyExplain.Row.class, rows ->
          assertThat(rows)
            .filteredOn(row -> !"No change".equals(row.getOutcome()))
            .extracting(row -> row.getRequestedVersion() + " " + row.getOutcome())
            .containsExactly(requestedAndOutcome));
    }

    private static Consumer<RecipeSpec> reasons(String... requestedAndReason) {
        return spec -> spec.dataTable(DependencyExplain.Row.class, rows ->
          assertThat(rows)
            .filteredOn(row -> !"No change".equals(row.getOutcome()))
            .extracting(row -> row.getRequestedVersion() + ": " + row.getReason())
            .contains(requestedAndReason));
    }

    @Language("groovy")
    private static String httpclientBuild(String version) {
        return """
          plugins { id 'java-library' }
          repositories { mavenCentral() }
          dependencies {
              implementation 'org.apache.httpcomponents:httpclient:%s'
          }
          """.formatted(version);
    }

    private static String ifUsingJunit() {
        return """
          type: specs.openrewrite.org/v1beta/recipe
          name: test.Upgrade
          displayName: Upgrade
          description: Upgrade.
          recipeList:
            - org.openrewrite.gradle.UpgradeDependencyVersion:
                groupId: org.apache.httpcomponents
                artifactId: httpclient
                newVersion: 4.5.13
            - test.IfUsingJunit
          ---
          type: specs.openrewrite.org/v1beta/recipe
          name: test.IfUsingJunit
          displayName: Upgrade if using JUnit
          description: Upgrade if using JUnit.
          preconditions:
            - org.openrewrite.gradle.search.FindDependency:
                groupId: junit
                artifactId: junit
          recipeList:
            - org.openrewrite.gradle.UpgradeDependencyVersion:
                groupId: org.apache.httpcomponents
                artifactId: httpclient
                newVersion: 4.5.14
          """;
    }

    @Test
    void earlierUpgradeIsSuperseded() {
        rewriteRun(
          spec -> {
              spec.recipes(httpclient("4.5.11"), httpclient("4.5.14"), httpclient("4.5.13"));
              outcomes("4.5.11 Superseded", "4.5.14 Chosen", "4.5.13 Superseded").accept(spec);
              reasons(
                "4.5.11: " + httpclient("4.5.14").getInstanceName() + " asks for a higher version",
                "4.5.14: No recipe asks for a higher version",
                "4.5.13: " + httpclient("4.5.14").getInstanceName() + " already wrote a higher version").accept(spec);
          },
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.14"))
        );
    }

    @Test
    void explainsAFailedLookup() {
        HttpSender sender = new HttpUrlConnectionSender(Duration.ofSeconds(30), Duration.ofMinutes(1));
        ExecutionContext ctx = HttpSenderExecutionContextView.view(new InMemoryExecutionContext(t -> {
        })).setHttpSender(request -> request.getUrl().getPath().matches(".*/httpclient/(maven-metadata.xml)?") ?
          new HttpSender.Response(503, null, () -> {
          }) :
          sender.send(request));
        rewriteRun(
          spec -> spec
            .recipes(httpclient("4.5.11"), httpclient("4.5.x"))
            .executionContext(ctx)
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(row -> row.getOutcome() + ": " + row.getReason())
              .containsExactly(
                "Chosen: " + httpclient("4.5.x").getInstanceName() + " may ask for a higher version, but looking up versions failed",
                "No change: Looking up versions failed")),
          buildGradle(httpclientBuild("4.5.10"), spec -> spec.after(actual ->
            assertThat(actual).contains("httpclient:4.5.11").actual()))
        );
    }

    @Test
    void laterUpgradeToLowerVersionDoesNotCount() {
        rewriteRun(
          spec -> {
              spec.recipes(httpclient("4.5.13"), httpclient("4.5.11"));
              outcomes("4.5.13 Chosen", "4.5.11 Superseded").accept(spec);
          },
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.13"))
        );
    }

    @Test
    void laterUpgradeWithUnmetPrecondition() {
        rewriteRun(
          spec -> {
              spec.recipeFromYaml(ifUsingJunit(), "test.Upgrade");
              outcomes("4.5.13 Chosen").accept(spec);
          },
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.13"))
        );
    }

    @Test
    void upgradeInsideAnotherRecipeMayNotHappen() {
        rewriteRun(
          spec -> spec.recipes(httpclient("4.5.13"), new Wrapper(false, List.of((ScanningRecipe<?>) httpclient("4.5.14")))),
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.13"))
        );
    }

    @Test
    void upgradeInsideAnotherRecipeIsSuperseded() {
        rewriteRun(
          spec -> {
              spec.recipes(new Wrapper(true, List.of((ScanningRecipe<?>) httpclient("4.5.13"))), httpclient("4.5.14"));
              outcomes("4.5.13 Superseded", "4.5.14 Chosen").accept(spec);
          },
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.14"))
        );
    }

    @Test
    void laterUpgradeAppliesToOneProjectOnly() {
        rewriteRun(
          spec -> spec.recipeFromYaml(ifUsingJunit(), "test.Upgrade"),
          settingsGradle("include 'a', 'b'"),
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.13"), spec -> spec.path("a/build.gradle")),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.httpcomponents:httpclient:4.5.10'
                  testImplementation 'junit:junit:4.13.2'
              }
              """,
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.httpcomponents:httpclient:4.5.14'
                  testImplementation 'junit:junit:4.13.2'
              }
              """,
            spec -> spec.path("b/build.gradle")
          )
        );
    }

    @Test
    void renamedInBetween() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpgradeDependencyVersion("commons-lang", "commons-lang", "2.5", null),
                new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "3.12.0", null, null),
                new UpgradeDependencyVersion("commons-lang", "commons-lang", "2.6", null));
              outcomes("2.5 Chosen").accept(spec);
              reasons("2.5: " + new UpgradeDependencyVersion("commons-lang", "commons-lang", "2.6", null).getInstanceName() +
                " asks for a higher version, but " +
                new ChangeDependency("commons-lang", "commons-lang", "org.apache.commons", "commons-lang3", "3.12.0", null, null).getInstanceName() +
                " replaces the dependency first").accept(spec);
          },
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'commons-lang:commons-lang:2.4'
              }
              """,
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.commons:commons-lang3:3.12.0'
              }
              """
          )
        );
    }

    @Test
    void versionInGradleProperties() {
        rewriteRun(
          spec -> {
              spec.recipes(httpclient("4.5.11"), httpclient("4.5.14"));
              outcomes("4.5.11 Superseded", "4.5.11 Superseded", "4.5.14 Chosen", "4.5.14 Chosen").accept(spec);
          },
          properties("httpclientVersion=4.5.10", "httpclientVersion=4.5.14", spec -> spec.path("gradle.properties")),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation "org.apache.httpcomponents:httpclient:${httpclientVersion}"
              }
              """
          )
        );
    }

    @Test
    void laterUpgradeLeavesOutWhatSharesTheVariable() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpgradeDependencyVersion("com.fasterxml.jackson.core", "*", "2.15.0", null),
                new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-core", "2.15.2", null));
              spec.dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
                .extracting(DependencyExplain.Row::getOutcome).doesNotContain("Superseded"));
              reasons("2.15.0: " + new UpgradeDependencyVersion("com.fasterxml.jackson.core", "jackson-core", "2.15.2", null).getInstanceName() +
                " asks for a higher version, but not for com.fasterxml.jackson.core:jackson-databind, which shares the version").accept(spec);
          },
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              def jacksonVersion = '2.14.0'
              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-databind:${jacksonVersion}"
              }
              """,
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              def jacksonVersion = '2.15.2'
              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:${jacksonVersion}"
                  implementation "com.fasterxml.jackson.core:jackson-databind:${jacksonVersion}"
              }
              """
          )
        );
    }

    @Test
    void versionCatalog() {
        rewriteRun(
          spec -> {
              spec.recipes(httpclient("4.5.11"), httpclient("4.5.14"));
              spec.dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
                .extracting(row -> row.getRequestedVersion() + " " + row.getOutcome())
                .contains("4.5.11 Superseded", "4.5.14 Chosen").doesNotContain("4.5.11 Chosen"));
          },
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation libs.httpclient
              }
              """
          ),
          toml(
            """
              [versions]
              httpclient = "4.5.10"

              [libraries]
              httpclient = { module = "org.apache.httpcomponents:httpclient", version.ref = "httpclient" }
              """,
            """
              [versions]
              httpclient = "4.5.14"

              [libraries]
              httpclient = { module = "org.apache.httpcomponents:httpclient", version.ref = "httpclient" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          )
        );
    }

    @Test
    void addedByAnEarlierRecipe() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new AddDependency("org.apache.httpcomponents", "httpclient", "4.5.10", null, "implementation", null, null, null, null, null),
                httpclient("4.5.11"), httpclient("4.5.14"));
              outcomes("4.5.11 Superseded", "4.5.14 Chosen").accept(spec);
          },
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'commons-io:commons-io:2.11.0'
              }
              """,
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'commons-io:commons-io:2.11.0'
                  implementation 'org.apache.httpcomponents:httpclient:4.5.14'
              }
              """
          )
        );
    }

    @Test
    void upgradeInsideAddDependencyMayNotHappen() {
        rewriteRun(
          spec -> {
              spec.recipes(
                httpclient("4.5.11"),
                new AddDependency("org.apache.httpcomponents", "httpclient", "4.5.14", null, "implementation", "no.such.Type", null, null, null, null));
              outcomes("4.5.11 Chosen").accept(spec);
          },
          buildGradle(httpclientBuild("4.5.10"), httpclientBuild("4.5.11"))
        );
    }

    @Test
    void plugins() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpgradePluginVersion("org.springframework.boot", "3.3.x", null),
                new UpgradePluginVersion("org.springframework.boot", "3.4.5", null));
              outcomes("3.3.x Superseded", "3.4.5 Chosen").accept(spec);
          },
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.0'
              }
              repositories { mavenCentral() }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.4.5'
              }
              repositories { mavenCentral() }
              """
          )
        );
    }

    @Test
    void modelOfAModuleIsSupersededWithItsParent() {
        rewriteRun(
          spec -> spec.recipes(
              new UpgradePluginVersion("org.springframework.boot", "3.3.x", null),
              new UpgradePluginVersion("org.springframework.boot", "3.4.5", null))
            .dataTable(SourcesFileResults.Row.class, rows -> assertThat(rows)
              .filteredOn(row -> row.getSourcePath().endsWith("module/build.gradle"))
              .extracting(SourcesFileResults.Row::getRecipe).hasSizeLessThanOrEqualTo(1)),
          settingsGradle("include 'module'"),
          buildGradle(
            """
              plugins {
                  id 'org.springframework.boot' version '3.2.0' apply false
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }
              """,
            """
              plugins {
                  id 'org.springframework.boot' version '3.4.5' apply false
                  id 'io.spring.dependency-management' version '1.1.7' apply false
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot'
                  id 'io.spring.dependency-management'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
              }
              """,
            spec -> spec.path("module/build.gradle").afterRecipe(cu ->
              assertThat(cu.getMarkers().findFirst(GradleProject.class).orElseThrow()
                .getConfiguration("compileClasspath").findResolvedDependency("org.springframework.boot", "spring-boot").getVersion())
                .isEqualTo("3.4.5"))
          )
        );
    }

    @Test
    void overrideThatALaterBomMakesPointless() {
        rewriteRun(
          spec -> spec.recipes(
              new UpgradeDependencyVersion("org.springframework", "*", "6.1.21", null),
              new UpgradePluginVersion("org.springframework.boot", "3.4.5", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.0'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
                  implementation 'org.springframework:spring-web'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.4.5'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
                  implementation 'org.springframework:spring-web'
              }
              """
          )
        );
    }

    @Test
    void overrideThatALaterBomFallsShortOf() {
        rewriteRun(
          spec -> spec.recipes(
              new UpgradeDependencyVersion("org.springframework", "*", "6.1.21", null),
              new UpgradePluginVersion("org.springframework.boot", "3.2.5", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.0'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
                  implementation 'org.springframework:spring-web'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.5'
                  id 'io.spring.dependency-management' version '1.1.7'
              }

              ext['spring-framework.version'] = '6.1.21'
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
                  implementation 'org.springframework:spring-web'
              }
              """
          )
        );
    }

    @Test
    void overrideThatTheBuildAlreadyHas() {
        rewriteRun(
          spec -> spec.recipes(
              new UpgradeDependencyVersion("org.springframework", "*", "6.1.21", null),
              new UpgradePluginVersion("org.springframework.boot", "3.4.5", null)),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.0'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              ext['spring-framework.version'] = '6.1.5'
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
                  implementation 'org.springframework:spring-web'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.4.5'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              ext['spring-framework.version'] = '6.1.21'
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework.boot:spring-boot-starter-web'
                  implementation 'org.springframework:spring-web'
              }
              """
          )
        );
    }

    @Test
    void laterBomManagesOneModuleOnly() {
        rewriteRun(
          spec -> spec.recipes(
              new UpgradeDependencyVersion("org.springframework", "*", "6.1.21", null),
              new UpgradePluginVersion("org.springframework.boot", "3.4.5", null)),
          settingsGradle("include 'managed', 'literal'"),
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.2.0'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework:spring-web'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'org.springframework.boot' version '3.4.5'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework:spring-web'
              }
              """,
            spec -> spec.path("managed/build.gradle")
          ),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework:spring-web:6.1.1'
              }
              """,
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.springframework:spring-web:6.1.21'
              }
              """,
            spec -> spec.path("literal/build.gradle")
          )
        );
    }

    @Test
    void springManagedBom() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpgradeDependencyVersion("org.testcontainers", "testcontainers-bom", "1.19.8", null),
                new UpgradeDependencyVersion("org.testcontainers", "testcontainers-bom", "1.20.4", null));
              outcomes("1.19.8 Superseded", "1.20.4 Chosen").accept(spec);
          },
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              ext {
                  testcontainersVersion = '1.19.0'
              }
              dependencyManagement {
                  imports {
                      mavenBom "org.testcontainers:testcontainers-bom:${testcontainersVersion}"
                  }
              }
              dependencies {
                  testImplementation 'org.testcontainers:testcontainers'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              ext {
                  testcontainersVersion = '1.20.4'
              }
              dependencyManagement {
                  imports {
                      mavenBom "org.testcontainers:testcontainers-bom:${testcontainersVersion}"
                  }
              }
              dependencies {
                  testImplementation 'org.testcontainers:testcontainers'
              }
              """
          )
        );
    }

    @Test
    void overrideThatALaterImportedBomMakesPointless() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpgradeDependencyVersion("org.springframework", "*", "6.1.21", null),
                new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies", "3.4.5", null));
          },
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:3.2.0'
                  }
              }
              dependencies {
                  implementation 'org.springframework:spring-web'
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.7'
              }
              repositories { mavenCentral() }
              dependencyManagement {
                  imports {
                      mavenBom 'org.springframework.boot:spring-boot-dependencies:3.4.5'
                  }
              }
              dependencies {
                  implementation 'org.springframework:spring-web'
              }
              """
          )
        );
    }

    private static Recipe transitiveCodec(String version, @Nullable List<String> configurations) {
        return new UpgradeTransitiveDependencyVersion("commons-codec", "commons-codec", version, null, null, configurations);
    }

    @Test
    void transitiveUpgradeIsSuperseded() {
        rewriteRun(
          spec -> {
              spec.recipes(transitiveCodec("1.13", null), transitiveCodec("1.15", null));
              spec.dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
                .extracting(row -> row.getVersionSetBy() + " " + row.getRequestedVersion() + " " + row.getOutcome())
                .containsExactly(
                  "Constraint on implementation 1.13 Superseded",
                  "Constraint on testImplementation 1.13 Superseded",
                  "Constraint on implementation 1.15 Chosen",
                  "Constraint on testImplementation 1.15 Chosen"));
          },
          buildGradle(httpclientBuild("4.5.13"), """
            plugins { id 'java-library' }
            repositories { mavenCentral() }
            dependencies {
                constraints {
                    implementation('commons-codec:commons-codec:1.15')
                }

                implementation 'org.apache.httpcomponents:httpclient:4.5.13'
            }
            """)
        );
    }

    @Test
    void laterTransitiveUpgradeIsForAnotherConfiguration() {
        rewriteRun(
          spec -> {
              spec.recipes(transitiveCodec("1.13", null), transitiveCodec("1.15", List.of("testImplementation")));
              spec.dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
                .extracting(row -> row.getVersionSetBy() + " " + row.getRequestedVersion() + " " + row.getOutcome())
                .containsExactly(
                  "Constraint on implementation 1.13 Chosen",
                  "Constraint on testImplementation 1.13 Superseded",
                  "Constraint on testImplementation 1.15 Chosen"));
          },
          buildGradle(httpclientBuild("4.5.13"), """
            plugins { id 'java-library' }
            repositories { mavenCentral() }
            dependencies {
                constraints {
                    testImplementation('commons-codec:commons-codec:1.15')
                    implementation('commons-codec:commons-codec:1.13')
                }

                implementation 'org.apache.httpcomponents:httpclient:4.5.13'
            }
            """)
        );
    }

    @Test
    void transitiveOverrideThatALaterBomMakesPointless() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpgradeTransitiveDependencyVersion("org.springframework", "spring-web", "6.1.21", null, null, null),
                new UpgradePluginVersion("org.springframework.boot", "3.4.5", null));
              spec.dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
                .filteredOn(row -> "spring-web".equals(row.getArtifactId()))
                .isNotEmpty()
                .allSatisfy(row -> assertThat(row.getOutcome()).isEqualTo("Superseded")));
          },
          buildGradle(springBootStarterWeb("3.2.0", ""), springBootStarterWeb("3.4.5", ""))
        );
    }

    @Test
    void transitiveOverrideThatALaterBomFallsShortOf() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeTransitiveDependencyVersion("org.springframework", "spring-web", "6.1.21", null, null, null),
            new UpgradePluginVersion("org.springframework.boot", "3.2.5", null)),
          buildGradle(springBootStarterWeb("3.2.0", ""),
            springBootStarterWeb("3.2.5", "\next['spring-framework.version'] = '6.1.21'\n"))
        );
    }

    private static String springBootStarterWeb(String boot, String override) {
        return """
          plugins {
              id 'java'
              id 'org.springframework.boot' version '%s'
              id 'io.spring.dependency-management' version '1.1.7'
          }
          %srepositories { mavenCentral() }
          dependencies {
              implementation 'org.springframework.boot:spring-boot-starter-web'
          }
          """.formatted(boot, override);
    }

    @Test
    void wrapper() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpdateGradleWrapper("7.4.2", null, false, null, null),
                new UpdateGradleWrapper("8.14.3", null, false, null, null));
              outcomes("7.4.2 Superseded", "8.14.3 Chosen").accept(spec);
          },
          wrapperProperties("6.9.4-bin", "8.14.3-bin")
        );
    }

    @Test
    void wrapperWithDistributionTypeThatTheLaterRecipeDoesNotSet() {
        rewriteRun(
          spec -> {
              spec.recipes(
                new UpdateGradleWrapper("7.4.2", "all", false, null, null),
                new UpdateGradleWrapper("8.14.3", null, false, null, null));
              outcomes("7.4.2 Chosen", "8.14.3 Chosen").accept(spec);
          },
          wrapperProperties("6.9.4-bin", null)
        );
    }

    @Test
    void wrapperRequests() {
        List<String> requests = new CopyOnWriteArrayList<>();
        rewriteRun(
          spec -> spec
            .executionContext(recordingRequests(requests))
            .recipes(
              new UpdateGradleWrapper("7.x", null, false, null, null),
              new UpdateGradleWrapper("8.x", null, false, null, null),
              new UpdateGradleWrapper("8.x", "bin", false, null, null)),
          properties("distributionUrl=https\\://services.gradle.org/distributions/gradle-6.9.4-bin.zip",
            spec -> spec.path("gradle/wrapper/gradle-wrapper.properties").after(actual -> {
                assertThat(actual).contains("gradle-8.", "distributionSha256Sum=");
                return actual;
            }))
        );
        assertThat(requests).hasSize(2);
        assertThat(requests.get(0)).endsWith("/versions/all");
        assertThat(requests.get(1)).matches(".*/gradle-8\\.[\\d.]+-bin\\.zip\\.sha256");
    }

    @Test
    void laterWrapperVersionDoesNotExist() {
        rewriteRun(
          spec -> spec
            .executionContext(recordingRequests(new ArrayList<>()))
            .recipes(
              new UpdateGradleWrapper("7.4.2", null, false, null, null),
              new UpdateGradleWrapper("8.99.1", null, false, null, null)),
          wrapperProperties("6.9.4-bin", "7.4.2-bin")
        );
    }

    /**
     * Collects the requests to gradle.org, and ignores errors.
     */
    private static ExecutionContext recordingRequests(List<String> requests) {
        HttpSender sender = new HttpUrlConnectionSender(Duration.ofSeconds(30), Duration.ofMinutes(1));
        return HttpSenderExecutionContextView.view(new InMemoryExecutionContext(t -> {
        })).setHttpSender(request -> {
            if (request.getUrl().getHost().endsWith("gradle.org")) {
                requests.add(request.getUrl().toString());
            }
            return sender.send(request);
        });
    }

    private static SourceSpecs wrapperProperties(String before, @Nullable String after) {
        String url = "distributionUrl=https\\://services.gradle.org/distributions/gradle-%s.zip";
        return properties(url.formatted(before), spec -> spec.path("gradle/wrapper/gradle-wrapper.properties")
          .after(actual -> {
              assertThat(actual).contains(after == null ? "gradle-8.14.3-" : url.formatted(after));
              return actual;
          }));
    }

    @Test
    void keepsNoTreesOrModelsWhileScanning() {
        rewriteRun(
          spec -> spec
            .recipeQualityValidation(RecipeQualityValidation.builder().build())
            .recipes(
              new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null),
              new UpgradeDependencyVersion("com.google.guava", "guava", "30.0-jre", null),
              new UpgradeTransitiveDependencyVersion("com.google.guava", "failureaccess", "1.0.2", null, null, null),
              new UpgradePluginVersion("org.openrewrite.rewrite", "6.x", null),
              new KeepsWhatThePlanKeeps()),
          buildGradle(
            """
              plugins {
                  id 'java'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'com.google.guava:guava:28.0-jre'
              }
              """,
            spec -> spec.after(actual -> assertThat(actual).contains("30.0-jre").actual())
          )
        );
    }

    /**
     * Its accumulator is what the plan keeps, so that the check for heavyweight objects in accumulators covers it.
     */
    static class KeepsWhatThePlanKeeps extends ScanningRecipe<List<Object>> {
        @Override
        public String getDisplayName() {
            return "Keeps what the plan keeps";
        }

        @Override
        public String getDescription() {
            return "Keeps what the plan keeps.";
        }

        @Override
        public List<Object> getInitialValue(ExecutionContext ctx) {
            return new ArrayList<>();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(List<Object> acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    acc.clear();
                    for (Field field : DependencyPlan.class.getDeclaredFields()) {
                        // The cycle outlives the plan
                        if (!Modifier.isStatic(field.getModifiers()) && field.getType() != WeakReference.class) {
                            field.setAccessible(true);
                            try {
                                acc.add(field.get(DependencyPlan.current(ctx)));
                            } catch (IllegalAccessException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                    }
                    return tree;
                }
            };
        }
    }

    @Nested
    class OnGradle8 implements RewriteTest {
        @Override
        public void defaults(RecipeSpec spec) {
            spec.beforeRecipe(withToolingApi("8.14.3"));
        }

        @Test
        void overrideThatALaterBootOnTheBuildscriptClasspathMakesPointless() {
            rewriteRun(
              spec -> {
                  spec.recipes(
                    new UpgradeDependencyVersion("org.springframework", "*", "6.1.21", null),
                    new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-gradle-plugin", "3.4.5", null));
              },
              buildGradle(
                """
                  buildscript {
                      repositories { mavenCentral() }
                      dependencies {
                          classpath 'org.springframework.boot:spring-boot-gradle-plugin:3.2.0'
                      }
                  }
                  apply plugin: 'java'
                  apply plugin: 'org.springframework.boot'
                  apply plugin: 'io.spring.dependency-management'
                  repositories { mavenCentral() }
                  dependencies {
                      implementation 'org.springframework:spring-web'
                  }
                  """,
                """
                  buildscript {
                      repositories { mavenCentral() }
                      dependencies {
                          classpath 'org.springframework.boot:spring-boot-gradle-plugin:3.4.5'
                      }
                  }
                  apply plugin: 'java'
                  apply plugin: 'org.springframework.boot'
                  apply plugin: 'io.spring.dependency-management'
                  repositories { mavenCentral() }
                  dependencies {
                      implementation 'org.springframework:spring-web'
                  }
                  """
              )
            );
        }

        @Test
        void lastManagedByAPassedOverVersion() {
            // Spring Boot 3 no longer manages the Apache HttpClient 4 that 2.7 did
            rewriteRun(
              spec -> spec.recipes(
                new UpgradePluginVersion("org.springframework.boot", "2.7.18", null),
                new UpgradePluginVersion("org.springframework.boot", "3.4.5", null)),
              buildGradle(
                """
                  plugins {
                      id 'java'
                      id 'org.springframework.boot' version '2.7.0'
                      id 'io.spring.dependency-management' version '1.1.7'
                  }
                  repositories { mavenCentral() }
                  dependencies {
                      implementation 'org.apache.httpcomponents:httpclient'
                  }
                  """,
                """
                  plugins {
                      id 'java'
                      id 'org.springframework.boot' version '3.4.5'
                      id 'io.spring.dependency-management' version '1.1.7'
                  }
                  repositories { mavenCentral() }
                  dependencies {
                      implementation 'org.apache.httpcomponents:httpclient:4.5.14'
                  }
                  """
              )
            );
        }
    }
}
