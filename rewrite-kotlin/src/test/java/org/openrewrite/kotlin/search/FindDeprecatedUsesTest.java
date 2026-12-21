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
package org.openrewrite.kotlin.search;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.java.search.FindDeprecatedClasses;
import org.openrewrite.java.search.FindDeprecatedFields;
import org.openrewrite.java.search.FindDeprecatedMethods;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class FindDeprecatedUsesTest implements RewriteTest {

    @Test
    void deprecatedJavaClass() {
        rewriteRun(
          spec -> spec.recipe(new FindDeprecatedClasses(null, null, null)),
          kotlin(
            """
              import java.util.Observable

              class A {
                  val o: Observable = Observable()
              }
              """,
            """
              import java.util.Observable

              class A {
                  val o: /*~~>*/Observable = /*~~>*/Observable()
              }
              """
          )
        );
    }

    @Test
    void deprecatedKotlinClass() {
        rewriteRun(
          spec -> spec.recipe(new FindDeprecatedClasses(null, null, null)),
          kotlin(
            """
              @Deprecated("use New")
              class Old

              class A {
                  val o: Old? = null
              }
              """,
            """
              @Deprecated("use New")
              class Old

              class A {
                  val o: /*~~>*/Old? = null
              }
              """
          )
        );
    }

    @Test
    void deprecatedKotlinFunction() {
        rewriteRun(
          spec -> spec.recipe(new FindDeprecatedMethods(null, null)),
          kotlin(
            """
              class A {
                  @Deprecated("use bar")
                  fun foo() {}

                  fun bar() {
                      foo()
                  }
              }
              """,
            """
              class A {
                  @Deprecated("use bar")
                  fun foo() {}

                  fun bar() {
                      /*~~>*/foo()
                  }
              }
              """
          )
        );
    }

    @Test
    void deprecatedKotlinProperty() {
        rewriteRun(
          spec -> spec.recipe(new FindDeprecatedFields(null, null, null)),
          kotlin(
            """
              class A {
                  @Deprecated("use b")
                  val a = 1

                  fun b() = a
              }
              """,
            """
              class A {
                  @Deprecated("use b")
                  val a = 1

                  fun b() = /*~~>*/a
              }
              """
          )
        );
    }

    @Nested
    class NoChange {

        @Test
        void ignoreDeprecatedKotlinScopes() {
            rewriteRun(
              spec -> spec.recipe(new FindDeprecatedMethods(null, true)),
              kotlin(
                """
                  class A {
                      @Deprecated("use bar")
                      fun foo() {}

                      @Deprecated("use baz")
                      fun bar() {
                          foo()
                      }
                  }
                  """
              )
            );
        }
    }
}
