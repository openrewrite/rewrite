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
import org.openrewrite.java.ChangeMethodName;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class ChangeMethodNameTest implements RewriteTest {

    @Test
    void keepImportForAnotherOverload() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("q.B of(int)", "ofInt", null, null)),
          kotlin(
            """
              package q

              object B {
                  fun of(i: Int) {}
                  fun of(s: String) {}
              }
              """,
            """
              package q

              object B {
                  fun ofInt(i: Int) {}
                  fun of(s: String) {}
              }
              """
          ),
          kotlin(
            """
              package p

              import q.B.of

              fun test() {
                  of(1)
                  of("")
              }
              """,
            """
              package p

              import q.B.of
              import q.B.ofInt

              fun test() {
                  ofInt(1)
                  of("")
              }
              """
          )
        );
    }
}
