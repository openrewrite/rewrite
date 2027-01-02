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
package org.openrewrite.kotlin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.java.AddLiteralMethodArgument;
import org.openrewrite.java.DeleteMethodArgument;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class MethodArgumentRecipesTest implements RewriteTest {

    private static final String B = """
      class B {
          fun f(vararg a: Any?) = 1
          fun k(c: () -> Unit) = 1
          fun k(a: Int, c: () -> Unit) = 1
          fun k(c: () -> Unit, a: Int) = 1
          fun k() = 1
      }

      fun test(b: B) {
          %s
      }
      """;

    @Override
    public void defaults(RecipeSpec spec) {
        // One cycle, since the pattern still matches the changed call
        spec.cycles(1).expectedCyclesThatMakeChanges(1);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      b.k { }       | b.k( 9) { }
      b.k() { }     | b.k(9) { }
      b.f(1) { }    | b.f(9, 1) { }
      b.f(1,)       | b.f(9, 1,)
      """)
    void addFirstArgument(String before, String after) {
        rewriteRun(
          spec -> spec.recipe(new AddLiteralMethodArgument("B *(..)", 0, "9", "int")),
          kotlin(B.formatted(before), B.formatted(after))
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      b.k { }       | b.k( { }, 9)
      b.f(1)        | b.f(1, 9)
      b.f(1,)       | b.f(1, 9)
      b.f(1, 2,)    | b.f(1, 9, 2,)
      b.f(1) { }    | b.f(1, 9) { }
      """)
    void addSecondArgument(String before, String after) {
        rewriteRun(
          spec -> spec.recipe(new AddLiteralMethodArgument("B *(..)", 1, "9", "int")),
          kotlin(B.formatted(before), B.formatted(after))
        );
    }

    @Test
    void deleteTrailingLambda() {
        rewriteRun(
          spec -> spec.recipe(new DeleteMethodArgument("B *(..)", 0)),
          kotlin(B.formatted("b.k { }"), B.formatted("b.k()"))
        );
    }
}
