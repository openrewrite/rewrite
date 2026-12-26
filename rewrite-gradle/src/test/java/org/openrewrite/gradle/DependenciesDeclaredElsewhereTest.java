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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.Recipe;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.toml.Assertions.toml;

/**
 * A build file's marker follows its dependencies when they are moved, renamed or removed in another file.
 */
class DependenciesDeclaredElsewhereTest implements RewriteTest {
    private static final String CAFFEINE = "'com.github.ben-manes.caffeine:caffeine:2.8.8'";

    private static final String JAVA = """
      plugins { id 'java' }
      repositories { mavenCentral() }
      """;

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle());
    }

    private static Recipe remove() {
        return new RemoveDependency("com.github.ben-manes.caffeine", "caffeine", null);
    }

    private static Recipe toImplementation() {
        return new ChangeDependencyConfiguration("com.github.ben-manes.caffeine", "caffeine", "implementation", "runtimeOnly");
    }

    private static String declaring(String block, String configuration) {
        return """
          %s {
              dependencies {
                  %s %s
                  implementation 'org.slf4j:slf4j-api:1.7.36'
              }
          }
          """.formatted(block, configuration, CAFFEINE);
    }

    private static String without(String block) {
        return """
          %s {
              dependencies {
                  implementation 'org.slf4j:slf4j-api:1.7.36'
              }
          }
          """.formatted(block);
    }

    private static GradleDependencyConfiguration runtimeClasspath(GradleProject project) {
        GradleDependencyConfiguration configuration = project.getConfiguration("runtimeClasspath");
        assertThat(configuration).isNotNull();
        return configuration;
    }

    @Test
    void removedFromSubprojectsBlock() {
        String root = "subprojects {\n    apply plugin: 'java'\n    repositories { mavenCentral() }\n}\n";
        rewriteRun(
          spec -> spec.recipe(remove()),
          settingsGradle("include 'app', 'lib'"),
          buildGradle(root + declaring("subprojects", "implementation"), root + without("subprojects")),
          buildGradle("version = '1'", spec -> spec.path("app/build.gradle")),
          buildGradle("version = '2'", spec -> spec.path("lib/build.gradle"))
        );
    }

    @Test
    void movedInAllprojectsBlock() {
        String root = "allprojects {\n    apply plugin: 'java'\n    repositories { mavenCentral() }\n}\n";
        rewriteRun(
          spec -> spec.recipe(toImplementation()),
          settingsGradle("include 'app'"),
          buildGradle(root + declaring("allprojects", "runtimeOnly"), root + declaring("allprojects", "implementation")),
          buildGradle("version = '1'", spec -> spec.path("app/build.gradle"))
        );
    }

    @Test
    void movedInProjectBlock() {
        rewriteRun(
          spec -> spec.recipe(toImplementation()),
          settingsGradle("include 'app', 'lib'"),
          buildGradle(
            "evaluationDependsOnChildren()\n" + declaring("project(':app')", "runtimeOnly"),
            "evaluationDependsOnChildren()\n" + declaring("project(':app')", "implementation")
          ),
          buildGradle(JAVA, spec -> spec.path("app/build.gradle")),
          buildGradle(JAVA, spec -> spec.path("lib/build.gradle"))
        );
    }

    @Test
    void scriptAppliedByOneProject() {
        rewriteRun(
          spec -> spec.recipe(remove()),
          settingsGradle("include 'app', 'lib'"),
          buildGradle(
            "dependencies {\n    implementation " + CAFFEINE + "\n    implementation 'org.slf4j:slf4j-api:1.7.36'\n}",
            "dependencies {\n    implementation 'org.slf4j:slf4j-api:1.7.36'\n}",
            spec -> spec.path("gradle/shared.gradle")
          ),
          buildGradle(JAVA + "apply from: \"$rootDir/gradle/shared.gradle\"", spec -> spec.path("app/build.gradle")),
          buildGradle(JAVA, spec -> spec.path("lib/build.gradle"))
        );
    }

    @Test
    void scriptAppliedInSubprojectsBlockThroughAnotherScript() {
        rewriteRun(
          spec -> spec.recipe(toImplementation()),
          settingsGradle("include 'app'"),
          buildGradle("subprojects {\n    apply plugin: 'java'\n    apply from: \"${rootProject.projectDir}/gradle/outer.gradle\"\n}"),
          buildGradle(
            "repositories { mavenCentral() }\napply from: \"$rootDir/gradle/inner.gradle\"",
            spec -> spec.path("gradle/outer.gradle")
          ),
          buildGradle(
            "dependencies {\n    runtimeOnly " + CAFFEINE + "\n}",
            "dependencies {\n    implementation " + CAFFEINE + "\n}",
            spec -> spec.path("gradle/inner.gradle")
          ),
          buildGradle("version = '1'", spec -> spec.path("app/build.gradle"))
        );
    }

    @Test
    void kotlinScript() {
        rewriteRun(
          spec -> spec.recipe(remove()),
          buildGradle(
            "dependencies {\n    implementation " + CAFFEINE + "\n    implementation 'org.slf4j:slf4j-api:1.7.36'\n}",
            "dependencies {\n    implementation 'org.slf4j:slf4j-api:1.7.36'\n}",
            spec -> spec.path("shared.gradle")
          ),
          buildGradleKts("plugins { java }\nrepositories { mavenCentral() }\napply(from = \"shared.gradle\")")
        );
    }

    /**
     * The scripts have the same name, and only the one {@code app} applies declares the dependency in the changed
     * configuration.
     */
    @Test
    void scriptsWithTheSameName() {
        rewriteRun(
          spec -> spec.recipe(toImplementation()),
          settingsGradle("include 'app', 'lib'"),
          buildGradle(
            "dependencies {\n    runtimeOnly " + CAFFEINE + "\n}",
            "dependencies {\n    implementation " + CAFFEINE + "\n}",
            spec -> spec.path("app/deps.gradle")
          ),
          buildGradle("dependencies {\n    testRuntimeOnly " + CAFFEINE + "\n}", spec -> spec.path("lib/deps.gradle")),
          buildGradle(JAVA + "apply from: 'deps.gradle'", spec -> spec.path("app/build.gradle")),
          buildGradle(JAVA + "apply from: 'deps.gradle'", spec -> spec.path("lib/build.gradle").afterRecipe(cu ->
            assertThat(runtimeClasspath(cu.getMarkers().findFirst(GradleProject.class).orElseThrow())
              .findRequestedDependency("com.github.ben-manes.caffeine", "caffeine")).isNull()))
        );
    }

    static Stream<Arguments> renames() {
        return Stream.of(
          Arguments.of(new ChangeDependency("commons-io", "commons-io", "org.apache.commons", "commons-lang3", "3.12.0", null, null, null),
            "commons-io:commons-io:2.11.0", "org.apache.commons:commons-lang3:3.12.0"),
          Arguments.of(new ChangeDependencyGroupId("commons-io", "commons-io", "org.apache.commons", null),
            "commons-io:commons-io:1.3.2", "org.apache.commons:commons-io:1.3.2"),
          Arguments.of(new ChangeDependencyArtifactId("org.slf4j", "slf4j-simple", "slf4j-nop", null),
            "org.slf4j:slf4j-simple:1.7.36", "org.slf4j:slf4j-nop:1.7.36")
        );
    }

    @MethodSource("renames")
    @ParameterizedTest
    void renamedInAppliedScript(Recipe rename, String before, String after) {
        rewriteRun(
          spec -> spec.recipe(rename),
          buildGradle("dependencies {\n    implementation '" + before + "'\n}", "dependencies {\n    implementation '" + after + "'\n}",
            spec -> spec.path("deps.gradle")),
          buildGradle(JAVA + "apply from: 'deps.gradle'")
        );
    }

    @MethodSource("renames")
    @ParameterizedTest
    void renamedInSubprojectsBlock(Recipe rename, String before, String after) {
        String root = """
          subprojects {
              apply plugin: 'java'
              repositories { mavenCentral() }
              dependencies {
                  implementation '%s'
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(rename),
          settingsGradle("include 'app'"),
          buildGradle(root.formatted(before), root.formatted(after)),
          buildGradle("version = '1'", spec -> spec.path("app/build.gradle"))
        );
    }

    static Stream<Arguments> renamesInImplementation() {
        return Stream.of(
          Arguments.of(new ChangeDependencyGroupId("commons-io", "commons-io", "org.apache.commons", "implementation"),
            "commons-io:commons-io:1.3.2", "org.apache.commons:commons-io:1.3.2"),
          Arguments.of(new ChangeDependencyArtifactId("org.slf4j", "slf4j-simple", "slf4j-nop", "implementation"),
            "org.slf4j:slf4j-simple:1.7.36", "org.slf4j:slf4j-nop:1.7.36")
        );
    }

    /**
     * The test classpaths then request both the old dependency and the new one.
     */
    @MethodSource("renamesInImplementation")
    @ParameterizedTest
    void renamedInOneConfiguration(Recipe rename, String before, String after) {
        String build = JAVA + """
          dependencies {
              implementation '%s'
              testImplementation '%s'
          }
          """;
        rewriteRun(
          spec -> spec.recipe(rename),
          buildGradle(build.formatted(before, before), build.formatted(after, before))
        );
    }

    @MethodSource("renamesInImplementation")
    @ParameterizedTest
    void renamedInOneConfigurationOfAppliedScript(Recipe rename, String before, String after) {
        String script = """
          dependencies {
              implementation '%s'
              testImplementation '%s'
          }
          """;
        rewriteRun(
          spec -> spec.recipe(rename),
          buildGradle(script.formatted(before, before), script.formatted(after, before), spec -> spec.path("deps.gradle")),
          buildGradle(JAVA + "apply from: 'deps.gradle'")
        );
    }

    @MethodSource("renamesInImplementation")
    @ParameterizedTest
    void notRenamedInOtherConfiguration(Recipe rename, String before, String after) {
        rewriteRun(
          spec -> spec.recipe(rename),
          buildGradle(JAVA + "dependencies {\n    runtimeOnly '" + before + "'\n}")
        );
    }

    @Test
    void renamedOnBuildscriptClasspath() {
        String build = """
          buildscript {
              repositories { mavenCentral() }
              dependencies {
                  classpath '%s:commons-io:1.3.2'
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new ChangeDependencyGroupId("commons-io", "commons-io", "org.apache.commons", null)),
          buildGradle(build.formatted("commons-io"), build.formatted("org.apache.commons"))
        );
    }

    @Test
    void renamedInVersionCatalog() {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("commons-io", "commons-io", "org.apache.commons", "commons-lang3", "3.12.0", null, null, null)),
          settingsGradle("rootProject.name = 'app'"),
          toml(
            "[libraries]\nutil = { module = \"commons-io:commons-io\", version = \"2.11.0\" }",
            "[libraries]\nutil = { module = \"org.apache.commons:commons-lang3\", version = \"3.12.0\" }",
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          buildGradle(JAVA + "dependencies {\n    implementation libs.util\n}")
        );
    }

    /**
     * Another recipe can use the visitor alone, without scanning.
     */
    @Test
    void visitorWithoutScanning() {
        String before = JAVA + "dependencies {\n    implementation " + CAFFEINE + "\n    implementation 'org.slf4j:slf4j-api:1.7.36'\n}";
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> remove().getVisitor())),
          buildGradle(before, JAVA + "dependencies {\n    implementation 'org.slf4j:slf4j-api:1.7.36'\n}")
        );
    }
}
