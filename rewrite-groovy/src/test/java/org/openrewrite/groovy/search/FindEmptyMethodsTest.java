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
package org.openrewrite.groovy.search;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.search.FindEmptyMethods;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.groovy.Assertions.groovy;

class FindEmptyMethodsTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new FindEmptyMethods(false));
    }

    @Test
    void emptyPublicConstructor() {
        rewriteRun(
          groovy(
            """
              class A {
                  public A() {
                  }
              }
              """,
            """
              class A {
                  /*~~(Empty public no-argument constructor)~~>*/public A() {
                  }
              }
              """
          )
        );
    }

    @Test
    void publicDefMethodIsNotAConstructor() {
        rewriteRun(
          groovy(
            """
              class A {
                  public def foo() {
                  }
              }
              """,
            """
              class A {
                  /*~~(Empty method)~~>*/public def foo() {
                  }
              }
              """
          )
        );
    }

    @Test
    void anonymousClassMethodIgnoresOuterConstructor() {
        rewriteRun(
          groovy(
            """
              class A {
                  public A() {
                  }
                  Runnable r = new Runnable() {
                      def run() {
                          println 1
                      }
                  }
              }
              """,
            """
              class A {
                  /*~~(Empty public no-argument constructor)~~>*/public A() {
                  }
                  Runnable r = new Runnable() {
                      def run() {
                          println 1
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void scriptMethodOutsideClass() {
        rewriteRun(
          groovy(
            """
              def greet() {
                  println 'hello'
              }
              greet()
              """
          )
        );
    }
}
