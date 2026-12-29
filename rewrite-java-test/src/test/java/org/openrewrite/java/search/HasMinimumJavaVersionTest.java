/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.java.search;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.Assertions.javaVersion;
import static org.openrewrite.test.SourceSpecs.text;

class HasMinimumJavaVersionTest implements RewriteTest {

    @DocumentExample
    @Test
    void matches() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("8-21", false)),
          java(
            """
              class Test {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 8.)~~>*/class Test {
              }
              """,
            spec -> spec.markers(javaVersion(8))
          ),
          java(
            """
              class Higher {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          )
        );
    }

    @Test
    void noMatch() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17-21", false)),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(8))
          ),
          java(
            """
              class Higher {
              }
              """,
            spec -> spec.markers(javaVersion(19))
          )
        );
    }

    @Test
    void bareIntegerMatchesSameVersion() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", false)),
          java(
            """
              class Test {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 17.)~~>*/class Test {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          )
        );
    }

    @Test
    void bareIntegerMatchesHigherVersion() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", false)),
          java(
            """
              class Test {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 21.)~~>*/class Test {
              }
              """,
            spec -> spec.markers(javaVersion(21))
          )
        );
    }

    @Test
    void bareIntegerDoesNotMatchLowerVersion() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", false)),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(11))
          )
        );
    }

    @Test
    void xRangeMatchesMajorOnly() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17.X", false)),
          java(
            """
              class Test {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 17.)~~>*/class Test {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          )
        );
    }

    @Test
    void xRangeDoesNotMatchHigherMajor() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17.X", false)),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(21))
          )
        );
    }

    @Test
    void setRangeOpenUpperMatchesAtOrAbove() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("[17,)", false)),
          java(
            """
              class Seventeen {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 17.)~~>*/class Seventeen {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          ),
          java(
            """
              class TwentyOne {
              }
              """,
            spec -> spec.markers(javaVersion(21))
          )
        );
    }

    @Test
    void setRangeOpenUpperMatchesSingleHigherVersion() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("[17,)", false)),
          java(
            """
              class Test {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 21.)~~>*/class Test {
              }
              """,
            spec -> spec.markers(javaVersion(21))
          )
        );
    }

    @Test
    void setRangeOpenUpperDoesNotMatchBelow() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("[17,)", false)),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(11))
          )
        );
    }

    @Test
    void targetCompatibilityUsesLowestTargetVersion() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", true)),
          java(
            """
              class A {
              }
              """,
            spec -> spec.markers(javaVersion(17, 8, 17))
          ),
          java(
            """
              class B {
              }
              """,
            spec -> spec.markers(javaVersion(17, 11, 11))
          )
        );
    }

    @Test
    void targetCompatibilityMarksSourcesAtLowestTargetVersion() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", true)),
          java(
            """
              class A {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 17.)~~>*/class A {
              }
              """,
            spec -> spec.markers(javaVersion(21, 8, 17))
          ),
          java(
            """
              class B {
              }
              """,
            spec -> spec.markers(javaVersion(21, 11, 21))
          )
        );
    }

    @Test
    void marksNonJavaSourcesWhenRepositoryMeetsMinimum() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", false)),
          java(
            """
              class Test {
              }
              """,
            """
              /*~~(The oldest Java version in this repository is 17.)~~>*/class Test {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          ),
          text("1", "~~(The oldest Java version in this repository is 17.)~~>1")
        );
    }

    @Test
    void doesNotMarkNonJavaSourcesWhenRepositoryBelowMinimum() {
        rewriteRun(
          spec -> spec.recipe(new HasMinimumJavaVersion("17", false)),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(11))
          ),
          text("1")
        );
    }

    @Test
    void nonJavaSourcesPassWithMinimumAsOnlyPrecondition() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: org.openrewrite.PreconditionTest
              description: Test.
              preconditions:
                - org.openrewrite.java.search.HasMinimumJavaVersion:
                    version: 17
              recipeList:
                - org.openrewrite.text.FindAndReplace:
                    find: "1"
                    replace: "2"
                    plaintextOnly: true
              """,
            "org.openrewrite.PreconditionTest"
          ),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          ),
          text("1", "2")
        );
    }

    @Test
    void nonJavaSourcesBlockedWithMinimumAsOnlyPreconditionBelowMinimum() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: org.openrewrite.PreconditionTest
              description: Test.
              preconditions:
                - org.openrewrite.java.search.HasMinimumJavaVersion:
                    version: 17
              recipeList:
                - org.openrewrite.text.FindAndReplace:
                    find: "1"
                    replace: "2"
                    plaintextOnly: true
              """,
            "org.openrewrite.PreconditionTest"
          ),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(11))
          ),
          text("1")
        );
    }

    @Test
    void nonJavaSourcesPassWhenRepositoryMeetsMinimum() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: org.openrewrite.PreconditionTest
              description: Test.
              preconditions:
                - org.openrewrite.Singleton
                - org.openrewrite.java.search.HasMinimumJavaVersion:
                    version: 17
              recipeList:
                - org.openrewrite.text.FindAndReplace:
                    find: "1"
                    replace: "2"
                    plaintextOnly: true
              """,
            "org.openrewrite.PreconditionTest"
          ),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(17))
          ),
          text("1", "2")
        );
    }

    @Test
    void nonJavaSourcesBlockedWhenRepositoryBelowMinimum() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: org.openrewrite.PreconditionTest
              description: Test.
              preconditions:
                - org.openrewrite.Singleton
                - org.openrewrite.java.search.HasMinimumJavaVersion:
                    version: 17
              recipeList:
                - org.openrewrite.text.FindAndReplace:
                    find: "1"
                    replace: "2"
                    plaintextOnly: true
              """,
            "org.openrewrite.PreconditionTest"
          ),
          java(
            """
              class Test {
              }
              """,
            spec -> spec.markers(javaVersion(11))
          ),
          text("1")
        );
    }
}
