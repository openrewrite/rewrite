/*
 * Copyright 2021 the original author or authors.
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

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

class RemoveImplementsTest implements RewriteTest {

    @DocumentExample
    @Test
    void removeBasic() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.io.Serializable", null)),
          java(
            """
              import java.io.Serializable;

              class A implements Serializable {
              }
              """,
            """
              class A {
              }
              """
          )
        );
    }

    @Test
    void preservesOtherInterfaces() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.io.Serializable", "")),
          java(
            """
              import java.io.Closeable;
              import java.io.Serializable;

              class A implements Serializable, Closeable {
              }
              """,
            """
              import java.io.Closeable;

              class A implements Closeable {
              }
              """
          )
        );
    }

    @Test
    void removeFullyQualifiedInterface() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.io.Serializable", null)),
          java(
            """
              class A implements java.io.Serializable {
              }
              """,
            """
              class A {
              }
              """
          )
        );
    }


    @Test
    void innerClassOnly() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.io.Serializable", "com.yourorg.Outer$Inner")),
          java(
            """
              package com.yourorg;

              import java.io.Serializable;

              class Outer implements Serializable {
                  class Inner implements Serializable {
                  }
              }
              """,
            """
              package com.yourorg;

              import java.io.Serializable;

              class Outer implements Serializable {
                  class Inner {
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("RedundantThrows")
    @Test
    void removeOverrideFromMethods() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.io.Closeable", null)),
          java(
            """
              import java.io.Closeable;
              import java.io.IOException;

              class A implements Closeable {
                  @Override
                  public void close() throws IOException {}
              }
              """,
            """
              import java.io.IOException;

              class A {
                  public void close() throws IOException {}
              }
              """
          )
        );
    }

    @Test
    void removeOverrideInEnumConstant() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.lang.Runnable", null)),
          java(
            """
              enum E implements Runnable {
                  A {
                      @Override
                      public void run() {
                      }

                      @Override
                      public String toString() {
                          return "a";
                      }
                  }
              }
              """,
            """
              enum E {
                  A {
                      public void run() {
                      }

                      @Override
                      public String toString() {
                          return "a";
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void removeOverrideInSubclass() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.lang.Runnable", null)),
          java(
            """
              class Outer {
                  static class First extends Base {
                      @Override
                      public void run() {
                      }
                  }

                  static abstract class Base implements Runnable {
                  }

                  static class Second<T> extends Base {
                      @Override
                      public void run() {
                      }
                  }

                  Base base = new Base() {
                      @Override
                      public void run() {
                      }
                  };

                  static class Declares implements Runnable {
                      @Override
                      public void run() {
                      }
                  }

                  static class Third extends Declares {
                      @Override
                      public void run() {
                      }
                  }

                  static class Fourth extends Thread {
                      @Override
                      public void run() {
                      }
                  }
              }
              """,
            """
              class Outer {
                  static class First extends Base {
                      public void run() {
                      }
                  }

                  static abstract class Base {
                  }

                  static class Second<T> extends Base {
                      public void run() {
                      }
                  }

                  Base base = new Base() {
                      public void run() {
                      }
                  };

                  static class Declares {
                      public void run() {
                      }
                  }

                  static class Third extends Declares {
                      @Override
                      public void run() {
                      }
                  }

                  static class Fourth extends Thread {
                      @Override
                      public void run() {
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void removeFirstInterfaceWithoutSpaceAfterTheComma() {
        rewriteRun(
          spec -> spec.recipe(new RemoveImplements("java.io.Serializable", null)),
          java(
            """
              import java.io.Serializable;

              class A implements Serializable,Cloneable {
              }
              """,
            """
              class A implements Cloneable {
              }
              """
          ),
          java(
            """
              import java.io.Serializable;

              interface B extends Serializable,Cloneable {
              }
              """,
            """
              interface B extends Cloneable {
              }
              """
          )
        );
    }
}
