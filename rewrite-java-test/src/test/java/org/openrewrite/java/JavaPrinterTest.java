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
package org.openrewrite.java;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.tree.J;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

class JavaPrinterTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                return SearchResult.found(super.visitMethodInvocation(method, ctx));
            }
        }));
    }

    @Test
    void searchResultRightAfterDivision() {
        rewriteRun(
          java(
            """
              class Test {
                  int third(String s) {
                      return 6/s.length()
                              - 1;
                  }
              }
              """,
            """
              class Test {
                  int third(String s) {
                      return 6/ /*~~>*/s.length()
                              - 1;
                  }
              }
              """
          )
        );
    }

    @Test
    void searchResultAfterCommentOrOtherOperator() {
        rewriteRun(
          java(
            """
              class Test {
                  int m(String s, int i) {
                      i /=s.length();
                      return 6/* six */*s.trim().length() / s.length() + 6/(s.length());
                  }
              }
              """,
            """
              class Test {
                  int m(String s, int i) {
                      i /=/*~~>*/s.length();
                      return 6/* six */*/*~~>*//*~~>*/s.trim().length() / /*~~>*/s.length() + 6/(/*~~>*/s.length());
                  }
              }
              """
          )
        );
    }
}
