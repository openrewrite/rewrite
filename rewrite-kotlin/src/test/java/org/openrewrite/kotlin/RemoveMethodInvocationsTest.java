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
import org.openrewrite.DocumentExample;
import org.openrewrite.java.RemoveMethodInvocations;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class RemoveMethodInvocationsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new RemoveMethodInvocations("B check()"))
          .parser(KotlinParser.builder().dependsOn(
            """
              class B {
                  fun check(): Boolean = true
                  fun me(): B = this
              }
              """
          ));
    }

    @DocumentExample
    @Test
    void removeCallsWhoseValueIsNotUsed() {
        rewriteRun(
          kotlin(
            """
              fun test(b: B) {
                  listOf(1).forEach { b.check() }
                  b.apply { check() }
                  if (1 > 2) {
                      b.check()
                  } else {
                      b.check()
                  }
                  when {
                      1 > 2 -> {
                          b.check()
                      }
                  }
                  println(1)
              }
              """,
            """
              fun test(b: B) {
                  listOf(1).forEach { }
                  b.apply { }
                  if (1 > 2) {
                  } else {
                  }
                  when {
                      1 > 2 -> {
                      }
                  }
                  println(1)
              }
              """
          )
        );
    }

    @Test
    void keepTheValueOfABlock() {
        rewriteRun(
          kotlin(
            """
              val lazily by lazy { B().check() }

              fun test(b: B): List<Boolean> {
                  val x = if (1 > 2) {
                      b.check()
                  } else {
                      false
                  }
                  val y = when {
                      1 > 2 -> {
                          b.check()
                      }
                      else -> false
                  }
                  val z = try {
                      b.check()
                  } catch (e: Exception) {
                      false
                  }
                  return listOf(1).map { b.check() } + x + y + z
              }
              """
          )
        );
    }

    @Test
    void keepTheValueOfAnIfWithoutBraces() {
        rewriteRun(
          spec -> spec.recipe(new RemoveMethodInvocations("B me()")),
          kotlin(
            """
              fun test(b: B): B = if (b.check()) b.me() else b
              """
          )
        );
    }
}
