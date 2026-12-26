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
package org.openrewrite.java;

import org.junit.jupiter.api.Test;
import org.openrewrite.Tree;
import org.openrewrite.java.marker.JavaProject;
import org.openrewrite.test.RewriteTest;

import java.nio.file.Paths;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.gradleProject;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.java.Assertions.srcMainJava;
import static org.openrewrite.test.SourceSpecs.text;

class AssertionsTest implements RewriteTest {

    @Test
    void gradleProjectWrapsBuildFileAndJavaSource() {
        rewriteRun(
          gradleProject("my-app",
            srcMainJava(
              java(
                """
                  class A {
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    assertThat(cu.getSourcePath()).isEqualTo(Paths.get("my-app/src/main/java/A.java"));
                    assertThat(cu.getMarkers().findFirst(JavaProject.class))
                      .isPresent()
                      .get()
                      .extracting(JavaProject::getProjectName)
                      .isEqualTo("my-app");
                })
              )
            ),
            text(
              """
                plugins {
                    id 'java'
                }
                """,
              spec -> spec.path("build.gradle").afterRecipe(pt -> {
                  assertThat(pt.getSourcePath()).isEqualTo(Paths.get("my-app/build.gradle"));
                  assertThat(pt.getMarkers().findFirst(JavaProject.class))
                    .isPresent()
                    .get()
                    .extracting(JavaProject::getProjectName)
                    .isEqualTo("my-app");
              })
            )
          )
        );
    }

    @Test
    void gradleProjectWithCustomSpec() {
        rewriteRun(
          gradleProject("custom-app",
            spec -> spec.markers(new JavaProject(Tree.randomId(), "custom-marker", null)),
            text(
              """
                plugins {
                    id 'java'
                }
                """,
              spec -> spec.path("build.gradle").afterRecipe(pt -> {
                  assertThat(pt.getSourcePath()).isEqualTo(Paths.get("custom-app/build.gradle"));
                  assertThat(pt.getMarkers().findFirst(JavaProject.class))
                    .isPresent()
                    .get()
                    .extracting(JavaProject::getProjectName)
                    .isEqualTo("custom-marker");
              })
            )
          )
        );
    }

    @Test
    void mavenProjectUnchanged() {
        rewriteRun(
          mavenProject("legacy-app",
            srcMainJava(
              java(
                """
                  class B {
                  }
                  """,
                spec -> spec.afterRecipe(cu -> {
                    assertThat(cu.getSourcePath()).isEqualTo(Paths.get("legacy-app/src/main/java/B.java"));
                    assertThat(cu.getMarkers().findFirst(JavaProject.class))
                      .isPresent()
                      .get()
                      .extracting(JavaProject::getProjectName)
                      .isEqualTo("legacy-app");
                })
              )
            )
          )
        );
    }
}
