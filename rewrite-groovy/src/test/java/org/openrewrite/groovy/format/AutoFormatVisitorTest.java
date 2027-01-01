/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.groovy.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;

class AutoFormatVisitorTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new AutoFormat());
    }

    @Test
    void tupleDeclaration() {
        rewriteRun(
          groovy(
            """
              def parts = "org:lib:1.0".split(":")
              def (group, artifact, version) = parts
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4531")
    @Test
    void preserveSpaceBeforeAsKeywordInCast() {
        rewriteRun(
          groovy(
            """
              int something = sh(
                      script: 'echo 1',
                      returnStatus: true
              ).trim() as Integer
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4531")
    @Test
    void preserveSpaceBeforeAsKeywordInSimpleCast() {
        rewriteRun(
          groovy(
            """
              String foo = "hallo" as String
              """
          )
        );
    }

    @DocumentExample
    @Test
    void keepMaximumBetweenHeaderAndPackage() {
        rewriteRun(
          groovy(
            """
              /*
               * This is a sample file.
               */




              package com.intellij.samples

              class Test {
              }
              """,
            """
              /*
               * This is a sample file.
               */


              package com.intellij.samples

              class Test {
              }
              """
          )
        );
    }

    @Test
    void parenthesizedClosureReturnValue() {
        rewriteRun(
          groovy(
            """
              if (convertTemplate == null)
                  convertTemplate = inTypemap.find({ key, value -> (key instanceof Pattern && key.matcher(apiType).matches()) })?.value
              """,
            """
              if (convertTemplate == null)
                  convertTemplate = inTypemap.find { key, value -> (key instanceof Pattern && key.matcher(apiType).matches()) }?.value
              """
          )
        );
    }

    @Test
    void keepsSingleLineClosureOnOneLine() {
        rewriteRun(
          groovy(
            """
              develocity {
              buildScan {
              publishing.onlyIf { !it.buildResult.failures.empty }
              }
              }
              """,
            """
              develocity {
                  buildScan {
                      publishing.onlyIf { !it.buildResult.failures.empty }
                  }
              }
              """
          )
        );
    }

    @Test
    void stillWrapsAClosureTheAuthorWroteAcrossLines() {
        rewriteRun(
          groovy(
            """
              develocity {
              buildScan {
              publishing.onlyIf {
              !it.buildResult.failures.empty
              }
              }
              }
              """,
            """
              develocity {
                  buildScan {
                      publishing.onlyIf {
                          !it.buildResult.failures.empty
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void wrapsAClosureWhoseStatementsSpanLines() {
        rewriteRun(
          groovy(
            """
              develocity {
                  buildScan { publishing.enabled = true
                      publishing.onlyIf { true } }
              }
              """,
            """
              develocity {
                  buildScan {
                      publishing.enabled = true
                      publishing.onlyIf { true }
                  }
              }
              """
          )
        );
    }

    @Test
    void keepsVariablesOfOneDeclarationTogether() {
        rewriteRun(
          groovy(
            """
              class A {
              int a, b = 1
              private c, d

              def m() {
              def x, y
              int i = 1, j = 2
              [x, y, i, j]
              }
              }
              """,
            """
              class A {
                  int a, b = 1
                  private c, d

                  def m() {
                      def x, y
                      int i = 1, j = 2
                      [x, y, i, j]
                  }
              }
              """
          )
        );
    }
}
