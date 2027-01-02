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
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;

class TrailingCommaTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {
      "val x = f(\n  1, // one\n  2 , // two\n)",
      "val x = List(1).foldLeft(\n  0,\n)(\n  _ + _,\n)",
      "val x = super.equals(\n  1,\n)",
      "val x = List.empty[\n  Int,\n]",
      "val x = new B(\n  1,\n)",
      "val x = new B(\n  1,\n) {}",
      "class D extends B(\n  1,\n)",
      "class D(a: Int) {\n  def this() = this(\n    1,\n  )\n}",
      "@deprecated(\n  \"a\",\n  \"b\",\n)\nclass D",
      "val x: Map[\n  Int,\n  Int,\n] = ???",
      "val x: (\n  Int,\n  Int,\n) = ???",
      "val x: (\n  Int,\n  Int,\n) => Int = ???",
      "val x = (\n  1,\n  2,\n)",
      "val (\n  a,\n  b,\n) = (1, 2)",
      "val x = Array(\n  1,\n)"
    })
    void inList(String member) {
        rewriteRun(
          scala(
            "class B(a: Int)\nobject A {\n  def f(a: Int, b: Int) = a\n" + member.indent(2) + "}\n"
          )
        );
    }

    @Test
    void inImportSelectors() {
        rewriteRun(
          scala(
            """
            import scala.collection.{
              Map,
              Set,
            }
            """
          )
        );
    }

    @Test
    void commaInNestedCommentIsNotATrailingComma() {
        rewriteRun(
          scala(
            """
            object A {
              val x = List(1 /* a /* b */ , c */)
            }
            """
          )
        );
    }

    @Test
    void keepsCommentBeforeTrailingCommaWhenArgumentIsNoLongerLast() {
        rewriteRun(
          spec -> spec.recipe(new ReorderMethodArguments("java.lang.String replace(CharSequence, CharSequence)",
            new String[]{"b", "a"}, new String[]{"a", "b"}, null, null)),
          scala(
            """
            object A {
              val x = "s".replace("a", "b" /* why */ ,
              )
            }
            """,
            """
            object A {
              val x = "s".replace("b" /* why */ , "a"
              )
            }
            """
          )
        );
    }
}
