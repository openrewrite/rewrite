/*
 * Copyright 2025 the original author or authors.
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
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;

class BlockTest implements RewriteTest {

    @Test
    void simpleBlock() {
        rewriteRun(
            scala(
                """
                object Test {
                  {
                    println("line 1")
                    println("line 2")
                  }
                }
                """
            )
        );
    }

    @Test
    void blockAsExpression() {
        rewriteRun(
            scala(
                """
                object Test {
                  val x = {
                    val temp = 10
                    temp * 2
                  }
                }
                """
            )
        );
    }

    @Test
    void nestedBlocks() {
        rewriteRun(
            scala(
                """
                object Test {
                  {
                    println("outer")
                    {
                      println("inner")
                    }
                  }
                }
                """
            )
        );
    }

    @Test
    void emptyBlock() {
        rewriteRun(
            scala(
                """
                object Test {
                  {}
                }
                """
            )
        );
    }

    @Test
    void multipleStatementsSeparatedBySemicolon() {
        rewriteRun(
            scala(
                """
                class C {
                  var a = 0
                  var b = 0
                  def f(): Unit = {
                    a = 1; b = 2
                  }
                }
                """
            )
        );
    }

    @Test
    void trailingSemicolonAfterMultiLineInitializer() {
        rewriteRun(
            scala(
                """
                object Test {
                  def extract(a: String, b: String): Unit = {
                    val converter =
                      new Converter(
                        a,
                        b);

                    run(converter);
                  }
                }
                """
            )
        );
    }

    @Test
    void semicolonOnNextLineInBlock() {
        rewriteRun(
            scala(
                """
                object O {
                  def f = {
                    val a = 1
                    ; a
                  }
                }
                """
            )
        );
    }

    @Test
    void leadingEmptyStatementInBlock() {
        rewriteRun(
            scala(
                """
                object O {
                  def f = { ; val a = 1; a }
                }
                """
            )
        );
    }

    @Test
    void emptyStatementInBlock() {
        rewriteRun(
            scala(
                """
                object O {
                  def f = { val a = 1;; a }
                }
                """
            )
        );
    }

    @Test
    void semicolonAfterCommentOnNextLine() {
        rewriteRun(
            scala(
                """
                object O {
                  def f = {
                    val a = 1
                    // c
                    ; a
                  }
                }
                """
            )
        );
    }

    @Test
    void unimplementedPlaceholder() {
        rewriteRun(
            scala(
                """
                object O {
                  def a: Int = {
                    ???
                  }
                  def b: Int = {
                    val x = 1
                    ???
                    ???
                  }
                  def c(x: Any): Int = x match {
                    case _ => ???
                  }
                  def d: Int = {
                    _root_.scala.Predef.???
                  }
                }
                object P {
                  ???
                }
                class C {
                  ???
                }
                """
            )
        );
    }
}
