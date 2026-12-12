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
import org.openrewrite.java.search.FindEmptyMethods;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.kotlin.Assertions.kotlin;

class FindEmptyMethodsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindEmptyMethods(false));
    }

    @Test
    void emptyPublicConstructor() {
        rewriteRun(
          kotlin(
            """
              class A {
                  public constructor() {
                  }
              }
              """,
            """
              class A {
                  /*~~(Empty public no-argument constructor)~~>*/public constructor() {
                  }
              }
              """
          )
        );
    }

    @Test
    void publicFunctionWithoutReturnTypeIsNotAConstructor() {
        rewriteRun(
          kotlin(
            """
              class A {
                  public fun foo() {
                  }
              }
              """,
            """
              class A {
                  /*~~(Empty method)~~>*/public fun foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void localFunctionIgnoresOuterConstructor() {
        rewriteRun(
          kotlin(
            """
              class A {
                  public constructor() {
                  }
                  fun outer(): Unit {
                      fun local() {
                          println()
                      }
                      local()
                  }
              }
              """,
            """
              class A {
                  /*~~(Empty public no-argument constructor)~~>*/public constructor() {
                  }
                  fun outer(): Unit {
                      fun local() {
                          println()
                      }
                      local()
                  }
              }
              """
          )
        );
    }

    @Test
    void topLevelFunction() {
        rewriteRun(
          kotlin(
            """
              fun greet() {
                  println("hello")
              }
              """
          )
        );
    }
}
