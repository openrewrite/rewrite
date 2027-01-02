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
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.notComparedWithRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * A lockfile still fits a project when a plugin only adds configurations of its own. Gradle 9.9.4 builds with it.
 */
class AddPluginInLockedBuildTest implements RewriteTest {
    private static final String LOMBOK = "    id 'io.freefair.lombok' version '8.14'\n";
    private static final String SPOTBUGS = "    id 'com.github.spotbugs' version '6.4.1'\n";

    private static final String LOMBOK_IS_UNKNOWN = "/*~~(The lockfile can't be updated, so the dependencies were not changed: " +
                                                    "It is not known what io.freefair.lombok adds to the build.)~~>*/";

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle());
    }

    private static String build(String plugins) {
        return "plugins {\n    id 'java-library'\n" + plugins + "}\n" + """
          repositories {
              mavenCentral()
          }
          dependencyLocking {
              lockAllConfigurations()
          }
          """;
    }

    private static SourceSpecs lockfile(String lockfile) {
        return text(lockfile, spec -> spec.path("gradle.lockfile").noTrim());
    }

    private static final String WITHOUT_PLUGIN = """
      # This is a Gradle generated file for dependency locking.
      # Manual edits can break the build and are not advised.
      # This file is expected to be part of source control.
      empty=annotationProcessor,compileClasspath,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
      """;

    private static final String WITH_LOMBOK = """
      # This is a Gradle generated file for dependency locking.
      # Manual edits can break the build and are not advised.
      # This file is expected to be part of source control.
      org.projectlombok:lombok:1.18.38=annotationProcessor,compileClasspath,lombok,testAnnotationProcessor,testCompileClasspath
      empty=runtimeClasspath,testRuntimeClasspath
      """;

    @Test
    void addPluginWithItsOwnConfigurations() {
        rewriteRun(
          spec -> spec.recipe(new AddBuildPlugin("com.github.spotbugs", "6.4.1", null, null, null))
            .beforeRecipe(notComparedWithRealGradle("The marker doesn't get the configurations of a plugin that is added")),
          buildGradle(build(""), build(SPOTBUGS)),
          lockfile(WITHOUT_PLUGIN)
        );
    }

    @Test
    void removePluginWithItsOwnConfigurations() {
        rewriteRun(
          spec -> spec.recipe(new RemoveBuildPlugin("com.github.spotbugs")),
          buildGradle(build(SPOTBUGS), build("")),
          lockfile(WITHOUT_PLUGIN)
        );
    }

    @Test
    void addPluginThatAddsToTheProject() {
        rewriteRun(
          spec -> spec.recipe(new AddBuildPlugin("io.freefair.lombok", "8.14", null, null, null)),
          buildGradle(build(""), LOMBOK_IS_UNKNOWN + build("")),
          lockfile(WITHOUT_PLUGIN)
        );
    }

    @Test
    void removePluginThatAddsToTheProject() {
        rewriteRun(
          spec -> spec.recipe(new RemoveBuildPlugin("io.freefair.lombok")),
          buildGradle(build(LOMBOK), LOMBOK_IS_UNKNOWN + build(LOMBOK)),
          lockfile(WITH_LOMBOK)
        );
    }
}
