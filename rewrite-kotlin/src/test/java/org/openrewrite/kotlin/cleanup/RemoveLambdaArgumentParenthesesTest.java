/*
 * Copyright 2025 the original author or authors.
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

class RemoveLambdaArgumentParenthesesTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new RemoveLambdaArgumentParentheses());
    }

    @DocumentExample
    @Test
    void removeParenthesesFromLet() {
        rewriteRun(
          kotlin(
            """
            fun method(number: Int) {
                val foo = number.let({ it + 1 })
            }
            """,
            """
            fun method(number: Int) {
                val foo = number.let { it + 1 }
            }
            """
          )
        );
    }

    @Test
    void removeParenthesesFromFilter() {
        rewriteRun(
          kotlin(
            """
              fun method() {
                  val list = listOf(1, 2, 3)
                  list.filter({ it > 1 })
              }
              """,
            """
              fun method() {
                  val list = listOf(1, 2, 3)
                  list.filter { it > 1 }
              }
              """
          )
        );
    }

    @Test
    void removeParenthesesFromRun() {
        rewriteRun(
          kotlin(
          """
            fun method() {
                run({ print("Hello world") })
            }
            """,
          """
            fun method() {
                run { print("Hello world") }
            }
            """
          )
        );
    }

    @Test
    void removeParentheses() {
        rewriteRun(
          kotlin(
            """
              fun method() {
                  val list = listOf(1, 2, 3)
                  list.filterIndexed({ index, value -> index > 1 && value > 1 })
              }
              """,
                """
              fun method() {
                  val list = listOf(1, 2, 3)
                  list.filterIndexed { index, value -> index > 1 && value > 1 }
              }
              """
          )
        );
    }

    @Test
    void noChangeWhenNotLambda() {
        rewriteRun(
          kotlin(
          """
            fun method() {
                val list = listOf(1, 2, 3)
                fun isEven(num: Int): Boolean = num % 2 == 0
                list.filter(::isEven)
            }
            """
          ),
          kotlin(
          """
            fun method() {
                run(::println)
            }
            """
          )
        );
    }


    @Test
    void noChangeWhenHaveLambdaAndArgument() {
        rewriteRun(
          kotlin(
              """
            fun method() {
                val testingMethod = {_: () -> Int,  _: () -> Int -> println("Hello, world") }
                testingMethod({ 1 }) { 1 }
            }
            """
          )
        );
    }

    @Test
    void noChangeWhenUseLambdaOutsideParentheses() {
        rewriteRun(
          kotlin(
              """
            fun method() {
                val list = listOf(1, 2, 3)
                list.filterIndexed { index, value -> index > 1 && value > 1 }
            }
            """
          )
        );
    }

    @Test
    void noChangeWhenLambdaIsNotTheLastParameter() {
        rewriteRun(
          kotlin(
            """
              fun first(x: () -> Int = { 1 }, y: () -> Int = { 2 }) = x() + y()
              fun String.second(x: () -> Int, n: Int = 1) = x() + n
              val a = first({ 3 })
              val b = "".second({ 3 })
              """
          )
        );
    }

    @Test
    void noChangeWhenParameterIsVararg() {
        rewriteRun(
          kotlin(
            """
              fun all(vararg x: () -> Int) = x.size
              val a = all({ 1 })
              """
          )
        );
    }

    @Test
    void noChangeWhenCallingTheResultOfACall() {
        rewriteRun(
          kotlin(
            """
              class Runner {
                  operator fun invoke(x: () -> Int) = x()
              }
              val a = Runner()({ 1 })
              """
          )
        );
    }

    @Test
    void noChangeWhenDelegateIsFollowedByClassBody() {
        rewriteRun(
          kotlin(
            """
              interface A
              class B : A by run({ object : A {} }) {
                  val x = 1
              }
              """
          )
        );
    }

    @Test
    void noChangeWhenCommentPrecedesLambda() {
        rewriteRun(
          kotlin(
            """
              val a = run /* one */ ({ 1 })
              val b = run( // two
                  { 1 })
              """
          )
        );
    }

    @Test
    void removeTrailingCommaAndLineBreaks() {
        rewriteRun(
          kotlin(
            """
              val a = run({ 1 },)
              val b = run(
                  { 1 }
              )
              """,
            """
              val a = run { 1 }
              val b = run { 1 }
              """
          )
        );
    }
}
