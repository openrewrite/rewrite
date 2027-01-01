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
package org.openrewrite.java;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Recipe;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class ReplaceMethodInvocationWithConstantTest implements RewriteTest {

    private final Recipe REPLACE_WITH_NULL = new ReplaceMethodInvocationWithConstant("java.lang.System#getSecurityManager()", "null");
    private final Recipe REPLACE_WITH_INTEGER = new ReplaceMethodInvocationWithConstant("Test#getValue()", "4711");

    @Test
    void replaceNothing() {
        rewriteRun(
          recipeSpec -> recipeSpec.recipe(REPLACE_WITH_INTEGER),
          java(
            """
              class Test {
                  void test() {
                      int value = 42;
                  }
              }
              """
          )
        );
    }

    @Nested
    class InMethod {
        @DocumentExample
        @SuppressWarnings("removal")
        @Test
        void withNull() {
            rewriteRun(
              recipeSpec -> recipeSpec.recipe(REPLACE_WITH_NULL),
              java(
                """
                  class Test {
                      void test() {
                          SecurityManager securityManager = System.getSecurityManager();
                      }
                  }
                  """,
                """
                  class Test {
                      void test() {
                          SecurityManager securityManager = null;
                      }
                  }
                  """
              )
            );
        }

        @Test
        void withInteger() {
            rewriteRun(
              recipeSpec -> recipeSpec.recipe(REPLACE_WITH_INTEGER),
              java(
                """
                  class Test {
                      void test() {
                          int value = getValue();
                      }
                      int getValue() {
                          return 42;
                      }
                  }
                  """,
                """
                  class Test {
                      void test() {
                          int value = 4711;
                      }
                      int getValue() {
                          return 42;
                      }
                  }
                  """
              )
            );
        }
    }

    @Nested
    class InField {
        @SuppressWarnings("removal")
        @Test
        void withNull() {
            rewriteRun(
              recipeSpec -> recipeSpec.recipe(REPLACE_WITH_NULL),
              java(
                """
                  class Test {
                      SecurityManager securityManager = System.getSecurityManager();
                  }
                  """,
                """
                  class Test {
                      SecurityManager securityManager = null;
                  }
                  """
              )
            );
        }

        @Test
        void withInteger() {
            rewriteRun(
              recipeSpec -> recipeSpec.recipe(REPLACE_WITH_INTEGER),
              java(
                """
                  class Test {
                      int value = getValue();
                      static int getValue() {
                          return 42;
                      }
                  }
                  """,
                """
                  class Test {
                      int value = 4711;
                      static int getValue() {
                          return 42;
                      }
                  }
                  """
              )
            );
        }
    }

    @Test
    void keepCallsWhereAConstantCannotStand() {
        rewriteRun(
          recipeSpec -> recipeSpec.recipe(REPLACE_WITH_INTEGER),
          java(
            """
              import java.util.function.Consumer;
              import java.util.function.IntSupplier;

              class Test {
                  int getValue() {
                      return 42;
                  }

                  void test(int i) {
                      getValue();
                      if (getValue() > i) getValue();
                      else getValue();
                      for (getValue(); getValue() > i; getValue()) getValue();
                      while (getValue() > i) getValue();
                      switch (i) {
                          case 1:
                              getValue();
                      }
                      int rule = switch (i) {
                          case 1 -> getValue();
                          default -> 2;
                      };
                      int group = switch (i) {
                          case 1:
                              getValue();
                          default:
                              yield getValue();
                      };
                      Runnable statement = () -> getValue();
                      Consumer<String> consumer = s -> getValue();
                      IntSupplier value = () -> getValue();
                      IntSupplier reference = this::getValue;
                  }
              }
              """,
            """
              import java.util.function.Consumer;
              import java.util.function.IntSupplier;

              class Test {
                  int getValue() {
                      return 42;
                  }

                  void test(int i) {
                      getValue();
                      if (4711 > i) getValue();
                      else getValue();
                      for (getValue(); 4711 > i; getValue()) getValue();
                      while (4711 > i) getValue();
                      switch (i) {
                          case 1:
                              getValue();
                      }
                      int rule = switch (i) {
                          case 1 -> 4711;
                          default -> 2;
                      };
                      int group = switch (i) {
                          case 1:
                              getValue();
                          default:
                              yield 4711;
                      };
                      Runnable statement = () -> getValue();
                      Consumer<String> consumer = s -> getValue();
                      IntSupplier value = () -> 4711;
                      IntSupplier reference = this::getValue;
                  }
              }
              """
          )
        );
    }
}
