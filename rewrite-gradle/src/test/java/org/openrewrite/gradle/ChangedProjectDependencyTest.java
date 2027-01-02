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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.nio.file.Path;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

/**
 * What a project resolves to after a recipe changes a project that it depends on.
 */
class ChangedProjectDependencyTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new UpgradeDependencyVersion("io.netty", "netty-handler", "4.1.142.Final", null));
    }

    private static String project(String dependencies) {
        return """
          plugins {
              id 'java-library'
          }
          repositories {
              mavenCentral()
          }
          dependencies {
              %s
          }
          """.formatted(dependencies);
    }

    private static SourceSpecs lib() {
        return buildGradle(
          project("api 'io.netty:netty-handler:4.1.130.Final'"),
          project("api 'io.netty:netty-handler:4.1.142.Final'"),
          spec -> spec.path("lib/build.gradle")
        );
    }

    private static SourceSpecs unchanged(String name, String dependencies, String nettyVersion) {
        return buildGradle(
          project(dependencies),
          spec -> spec.path(name + "/build.gradle").afterRecipe(buildFile -> {
              GradleProject project = buildFile.getMarkers().findFirst(GradleProject.class).orElseThrow();
              GradleDependencyConfiguration classpath = requireNonNull(project.getConfiguration("runtimeClasspath"));
              assertThat(requireNonNull(classpath.findResolvedDependency("io.netty", "netty-common")).getVersion()).isEqualTo(nettyVersion);
          })
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void directly(boolean dependencyFirst) {
        SourceSpecs settings = settingsGradle("include 'app', 'lib'");
        SourceSpecs app = unchanged("app", "implementation project(':lib')", "4.1.142.Final");
        rewriteRun(dependencyFirst ? new SourceSpecs[]{settings, lib(), app} : new SourceSpecs[]{settings, app, lib()});
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void throughAnotherProject(boolean dependencyFirst) {
        SourceSpecs settings = settingsGradle("include 'app', 'between', 'lib'");
        SourceSpecs app = unchanged("app", "implementation project(':between')", "4.1.142.Final");
        SourceSpecs between = unchanged("between", "implementation project(':lib')", "4.1.142.Final");
        rewriteRun(dependencyFirst ? new SourceSpecs[]{settings, lib(), between, app} : new SourceSpecs[]{settings, app, between, lib()});
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void projectsThatDependOnEachOther(boolean dependencyFirst) {
        SourceSpecs settings = settingsGradle("include 'app', 'lib'");
        SourceSpecs app = unchanged("app", "implementation project(':lib')", "4.1.142.Final");
        SourceSpecs lib = buildGradle(
          project("api 'io.netty:netty-handler:4.1.130.Final'\n    testImplementation project(':app')"),
          project("api 'io.netty:netty-handler:4.1.142.Final'\n    testImplementation project(':app')"),
          spec -> spec.path("lib/build.gradle")
        );
        rewriteRun(dependencyFirst ? new SourceSpecs[]{settings, lib, app} : new SourceSpecs[]{settings, app, lib});
    }

    @Test
    void itself() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-common", "4.1.142.Final", null)),
          buildGradle(
            """
              plugins {
                  id 'java-library'
                  id 'java-test-fixtures'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  testFixturesApi 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              plugins {
                  id 'java-library'
                  id 'java-test-fixtures'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  testFixturesApi 'io.netty:netty-common:4.1.142.Final'
              }
              """
          )
        );
    }

    @Test
    void changeThatDoesNotReachOtherProjects() {
        rewriteRun(
          spec -> spec.afterRecipe(run -> assertThat(run.getChangeset().getAllResults())
            .extracting(result -> requireNonNull(result.getAfter()).getSourcePath())
            .containsExactly(Path.of("lib/build.gradle"))),
          settingsGradle("include 'app', 'lib'"),
          buildGradle(
            project("testImplementation 'io.netty:netty-handler:4.1.130.Final'"),
            project("testImplementation 'io.netty:netty-handler:4.1.142.Final'"),
            spec -> spec.path("lib/build.gradle")
          ),
          buildGradle(
            project("implementation project(':lib')"),
            spec -> spec.path("app/build.gradle")
          )
        );
    }

    @Test
    void editedProjectKeepsWhatItsDependenciesBringIn() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("commons-io", "commons-io", "2.11.0", null)),
          settingsGradle("include 'app', 'lib'"),
          buildGradle(
            project("implementation project(':lib')\n    implementation 'commons-io:commons-io:2.8.0'"),
            project("implementation project(':lib')\n    implementation 'commons-io:commons-io:2.11.0'"),
            spec -> spec.path("app/build.gradle")
          ),
          unchanged("lib", "api 'io.netty:netty-handler:4.1.130.Final'", "4.1.130.Final")
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void laterRecipeSeesIt(boolean dependencyFirst) {
        SourceSpecs settings = settingsGradle("include 'app', 'lib'");
        // Without the upgrade of the project it depends on, this needs a constraint
        SourceSpecs app = unchanged("app", "implementation project(':lib')", "4.1.142.Final");
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("io.netty", "netty-handler", "4.1.142.Final", null),
            new UpgradeTransitiveDependencyVersion("io.netty", "netty-common", "4.1.142.Final", null, null, null)
          ),
          dependencyFirst ? new SourceSpecs[]{settings, lib(), app} : new SourceSpecs[]{settings, app, lib()}
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preconditionThatLeavesTheProjectOut(boolean dependencyFirst) {
        SourceSpecs settings = settingsGradle("include 'app', 'lib'");
        SourceSpecs app = buildGradle(
          project("implementation project(':lib')\n    testImplementation 'io.netty:netty-handler:4.1.130.Final'"),
          spec -> spec.path("app/build.gradle")
        );
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: test.UpgradeNettyInLib
              displayName: Upgrade Netty in one project
              description: Upgrade Netty in one project.
              preconditions:
                - org.openrewrite.FindSourceFiles:
                    filePattern: lib/**
              recipeList:
                - org.openrewrite.gradle.UpgradeDependencyVersion:
                    groupId: io.netty
                    artifactId: netty-handler
                    newVersion: 4.1.142.Final
              """,
            "test.UpgradeNettyInLib"
          ),
          dependencyFirst ? new SourceSpecs[]{settings, lib(), app} : new SourceSpecs[]{settings, app, lib()}
        );
    }
}
