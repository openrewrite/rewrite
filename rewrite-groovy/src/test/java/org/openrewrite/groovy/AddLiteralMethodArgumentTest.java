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
package org.openrewrite.groovy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.java.AddLiteralMethodArgument;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;

class AddLiteralMethodArgumentTest implements RewriteTest {

    private static final String B = """
      class B {
          static f(Object... a) { a.length }
      }

      """;

    @Override
    public void defaults(RecipeSpec spec) {
        // One cycle, since the pattern still matches the changed call
        spec.recipe(new AddLiteralMethodArgument("B f(..)", 0, "9", "int")).cycles(1).expectedCyclesThatMakeChanges(1);
    }

    @DocumentExample
    @Test
    void firstArgumentOfCallWithoutParentheses() {
        rewriteRun(
          groovy(
            """
              class B {
                  static f(Object... a) { a.length }
              }
              B.f 1, 2
              """,
            """
              class B {
                  static f(Object... a) { a.length }
              }
              B.f( 9, 1, 2)
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      B.f 1             | B.f 1, 9
      B.f 1, 2          | B.f 1, 9, 2
      B.f { 1 }         | B.f { 1 }, 9
      B.f(1)            | B.f(1, 9)
      B.f(1,)           | B.f(1, 9)
      B.f(1) { 2 }      | B.f(1, 9) { 2 }
      B.f(1,) { 2 }     | B.f(1, 9) { 2 }
      B.f({ 1 }, { 2 }) | B.f({ 1 }, 9, { 2 })
      """)
    void secondArgument(String before, String after) {
        rewriteRun(
          spec -> spec.recipe(new AddLiteralMethodArgument("B f(..)", 1, "9", "int")),
          groovy(B + before, B + after)
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      B.f 1, { 2 }       | B.f( 9, 1) { 2 }
      B.f(1,) { 2 }      | B.f(9, 1,) { 2 }
      B.f(1) { 2 } { 3 } | B.f(9, 1) { 2 } { 3 }
      B.f { 1 } { 2 }    | B.f( 9) { 1 } { 2 }
      """)
    void beforeClosures(String before, String after) {
        rewriteRun(
          groovy(B + before, B + after)
        );
    }
}
