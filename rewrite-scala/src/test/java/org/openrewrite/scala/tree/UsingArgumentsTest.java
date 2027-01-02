/*
 * Copyright 2027 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.scala.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.ReorderMethodArguments;
import org.openrewrite.scala.format.AutoFormat;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;

class UsingArgumentsTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {
      "f( using  a)",
      "f(1)(using a, b)",
      "f[Int](using a)",
      "o.f(using /* why */ a).g",
      "o.f(1)(using o.a)",
      "f(1)(using\n    a,\n  )",
      "super.f(using a)",
      "new B(using a)",
      "new B(using a) {}"
    })
    void inCall(String call) {
        rewriteRun(
          scala(
            "object A {\n  val x = " + call + "\n}\n"
          )
        );
    }

    @Test
    void keepsSpaceAfterUsing() {
        rewriteRun(
          spec -> spec.recipes(
            new ReorderMethodArguments("B f(int, int)", new String[]{"b", "a"}, new String[]{"a", "b"}, null, null),
            new AutoFormat()),
          scala(
            """
            class B {
              def f(using a: Int, b: Int): Int = a

              val x = f(using 1, 2)
            }
            """,
            """
            class B {
              def f(using a: Int, b: Int): Int = a

              val x = f(using 2, 1)
            }
            """
          )
        );
    }
}
