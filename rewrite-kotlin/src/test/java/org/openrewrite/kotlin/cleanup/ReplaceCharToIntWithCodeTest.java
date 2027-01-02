/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.kotlin.cleanup;

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;


class ReplaceCharToIntWithCodeTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ReplaceCharToIntWithCode());
    }

    @DocumentExample
    @Test
    void replace() {
        rewriteRun(
          kotlin(
            """
              fun decimalDigitalNumber(c : Char) : Int? {
                  if (c in '0'..'9') {
                      return c.toInt() - '0'.toInt()
                  }
                  return null
              }
              """,
            """
              fun decimalDigitalNumber(c : Char) : Int? {
                  if (c in '0'..'9') {
                      return c.code - '0'.code
                  }
                  return null
              }
              """
          )
        );
    }

    @Test
    void safeCall() {
        rewriteRun(
          kotlin(
            """
              fun a(c: Char?) = c?.toInt()
              fun b(s: String?) = s?.get(0)?.toInt() ?: 0
              """,
            """
              fun a(c: Char?) = c?.code
              fun b(s: String?) = s?.get(0)?.code ?: 0
              """
          )
        );
    }

    @Test
    void nestedCalls() {
        rewriteRun(
          kotlin(
            """
              fun a(s: String) = s[s[0].toInt()].toInt()
              """,
            """
              fun a(s: String) = s[s[0].code].code
              """
          )
        );
    }
}
