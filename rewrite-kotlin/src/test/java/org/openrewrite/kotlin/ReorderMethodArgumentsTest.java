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
import org.openrewrite.java.ReorderMethodArguments;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class ReorderMethodArgumentsTest implements RewriteTest {

    @Test
    void trailingCommaStaysLast() {
        rewriteRun(
          spec -> spec.recipe(new ReorderMethodArguments("a.A foo(..)", new String[]{"n", "s"}, null, true, null)),
          kotlin(
            """
              package a

              class A {
                  fun foo(s: String, n: Int) {}
              }
              """
          ),
          kotlin(
            """
              import a.A

              fun test() {
                  A().foo("s", 1,)
                  A().foo(
                      "s",
                      1, // last
                  )
              }
              """,
            """
              import a.A

              fun test() {
                  A().foo(1, "s",)
                  A().foo(
                      1,
                      "s", // last
                  )
              }
              """
          )
        );
    }
}
