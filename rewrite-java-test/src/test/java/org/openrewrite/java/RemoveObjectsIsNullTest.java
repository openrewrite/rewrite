/*
 * Copyright 2020 the original author or authors.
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
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.openrewrite.Issue;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.java.Assertions.java;

@SuppressWarnings("ConstantConditions")
class RemoveObjectsIsNullTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new RemoveObjectsIsNull());
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1547")
    @Test
    void transformCallToIsNull() {
        rewriteRun(
          java(
            """
              import java.util.Objects;
              public class A {
                  public void test() {
                      Boolean a = true;
                      if (Objects.isNull(a)) {
                          System.out.println("a is null");
                      }
                  }
              }
              """,
            """
              public class A {
                  public void test() {
                      Boolean a = true;
                      if (a == null) {
                          System.out.println("a is null");
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1547")
    @Test
    void transformCallToNonNull() {
        rewriteRun(
          java(
            """
              import static java.util.Objects.nonNull;
              public class A {
                  public void test() {
                      Boolean a = true;
                      if (java.util.Objects.nonNull(a)) {
                          System.out.println("a is non-null");
                      }
                  }
              }
              """,
            """
              public class A {
                  public void test() {
                      Boolean a = true;
                      if (a != null) {
                          System.out.println("a is non-null");
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1547")
    @Test
    void downcastToPrimitiveBoolean() {
        rewriteRun(
          java(
            """
              import static java.util.Objects.isNull;
              public class A {
                  public void test() {
                      Boolean a = true, b = false;
                      if (isNull(a || b)) {
                          System.out.println("a || b is null");
                      }
                  }
              }
              """,
            """
              public class A {
                  public void test() {
                      Boolean a = true, b = false;
                      if (false) {
                          System.out.println("a || b is null");
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3915")
    @Test
    void upcastToBoolean() {
        rewriteRun(
          java(
            """
              import static java.util.Objects.isNull;
              import static java.util.Objects.nonNull;
              public class A {
                  public void test(boolean a) {
                      if (isNull(a)) {
                          System.out.println("a is null");
                      }
                      if (!isNull(a)) {
                          System.out.println("a is not null");
                      }
                      if (nonNull(a)) {
                          System.out.println("a is not null");
                      }
                      if (!nonNull(a)) {
                          System.out.println("a is null");
                      }
                  }
              }
              """,
            """
              public class A {
                  public void test(boolean a) {
                      if (false) {
                          System.out.println("a is null");
                      }
                      if (!false) {
                          System.out.println("a is not null");
                      }
                      if (true) {
                          System.out.println("a is not null");
                      }
                      if (!true) {
                          System.out.println("a is null");
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void negatedCallRightAfterKeyword() {
        rewriteRun(
          java(
            """
              import java.util.Objects;

              class Hello {
                  boolean hello(String abc) {
                      return!Objects.isNull(abc);
                  }

                  boolean hello(String abc, String def, boolean b) {
                      assert!Objects.nonNull(abc)||b;
                      if (b) {
                          return!Objects.isNull(abc)&&!Objects.isNull(def);
                      }
                      return!Objects.isNull(abc)?b:!b;
                  }
              }
              """,
            """
              class Hello {
                  boolean hello(String abc) {
                      return abc != null;
                  }

                  boolean hello(String abc, String def, boolean b) {
                      assert abc == null||b;
                      if (b) {
                          return abc != null&&def != null;
                      }
                      return abc != null?b:!b;
                  }
              }
              """
          )
        );
    }

    @Test
    void doNotSimplifyGuardOfCase() {
        rewriteRun(
          java(
            """
              import java.util.Objects;

              class Hello {
                  boolean hello(Object o, boolean b) {
                      return switch (o) {
                          case String s when !(true || b) -> Objects.isNull(s);
                          default -> b;
                      };
                  }
              }
              """,
            """
              class Hello {
                  boolean hello(Object o, boolean b) {
                      return switch (o) {
                          case String s when !(true || b) -> (s == null);
                          default -> b;
                      };
                  }
              }
              """
          )
        );
    }

    @Test
    void doNotMakeLoopConditionConstant() {
        rewriteRun(
          java(
            """
              import java.util.Objects;

              class Hello {
                  int hello(String abc) {
                      while (true ? false : Objects.isNull(abc)) {
                          abc = null;
                      }
                      while (!(true || Objects.isNull(abc))) {
                          abc = "";
                      }
                      return 1;
                  }
              }
              """,
            """
              class Hello {
                  int hello(String abc) {
                      while (true ? false : (abc == null)) {
                          abc = null;
                      }
                      while (!(true || (abc == null))) {
                          abc = "";
                      }
                      return 1;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4244")
    @Test
    void negatedCallToIsNull() {
        rewriteRun(
          java(
            """
            package com.helloworld;

            import java.util.Objects;

            class Hello {
              public boolean hello(String abc) {
                return !Objects.isNull(abc);
              }
            }
            """,
            // "!abc == null" is not a valid expression
            """
            package com.helloworld;

            class Hello {
              public boolean hello(String abc) {
                return abc != null;
              }
            }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4244")
    @Test
    void comparisonOfCallToFalse() {
        rewriteRun(
          java(
            """
            package com.helloworld;

            import java.util.Objects;

            class Hello {
              public void hello(String abc) {
                if (Objects.isNull(abc) == false) {
                  return;
                }
              }
            }
            """,
            // "!abc == null" is not a valid expression
            """
            package com.helloworld;

            class Hello {
              public void hello(String abc) {
                if (!(abc == null)) {
                  return;
                }
              }
            }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4031")
    @Test
    void unwrapReturnedBinary() {
        rewriteRun(
          java(
            """
            import java.util.Objects;

            class Foo {
              boolean foo(Object o) {
                return Objects.isNull(o);
              }
            }
            """,
            """
            class Foo {
              boolean foo(Object o) {
                return o == null;
              }
            }
            """
          )
        );
    }

    @Test
    void keepSideEffectOfPrimitiveArgument() {
        rewriteRun(
          java(
            """
            import java.util.Objects;

            class Foo {
              int n;

              int next() {
                return n++;
              }

              boolean call() {
                return Objects.isNull(next());
              }

              boolean increment(int i) {
                return Objects.nonNull(i++) && i > 0;
              }

              boolean divide(int a, int b) {
                return Objects.nonNull(a / b);
              }
            }
            """
          )
        );
    }

    @Test
    void nullLiteral() {
        rewriteRun(
          java(
            """
            import java.util.Objects;

            class Foo {
              boolean isNull() {
                return Objects.isNull(null);
              }

              boolean nonNull() {
                return Objects.nonNull(null);
              }
            }
            """,
            """
            class Foo {
              boolean isNull() {
                return null == null;
              }

              boolean nonNull() {
                return null != null;
              }
            }
            """
          )
        );
    }

    @Test
    void keepCallUsedAsStatement() {
        rewriteRun(
          java(
            """
            import java.util.Objects;

            class Foo {
              void foo(Object o, Object[] os) {
                Objects.isNull(o.toString());
                if (os.length > 0) Objects.nonNull(o);
                for (Object p : os) Objects.nonNull(p);
                Runnable r = () -> Objects.isNull(o);
                switch (os.length) {
                  case 1:
                    Objects.nonNull(o);
                }
              }
            }
            """
          )
        );
    }

    @Test
    void assignmentAndTernaryArguments() {
        rewriteRun(
          java(
            """
            import java.util.Objects;

            class Foo {
              boolean foo(Object a, Object b, boolean c) {
                return Objects.isNull(a = b) || Objects.nonNull(c ? a : b);
              }
            }
            """,
            """
            class Foo {
              boolean foo(Object a, Object b, boolean c) {
                return ((a = b) == null) || ((c ? a : b) != null);
              }
            }
            """
          )
        );
    }

    @Test
    void lambdaReturningTheAnswer() {
        rewriteRun(
          java(
            """
            import java.util.Objects;
            import java.util.function.Predicate;

            class Foo {
              Predicate<Object> isNull = o -> Objects.isNull(o);

              boolean primitive(int i) {
                return Objects.nonNull(i);
              }
            }
            """,
            """
            import java.util.function.Predicate;

            class Foo {
              Predicate<Object> isNull = o -> (o == null);

              boolean primitive(int i) {
                return true;
              }
            }
            """
          )
        );
    }

    @EnabledForJreRange(min = JRE.JAVA_21)
    @Test
    void switchCases() {
        rewriteRun(
          java(
            """
            import java.util.Objects;

            class Foo {
              boolean foo(Object o, Object p) {
                return switch (o) {
                  case String s when Objects.nonNull(p) -> Objects.isNull(p);
                  default -> {
                    switch (o.hashCode()) {
                      case 1 -> Objects.isNull(p);
                      default -> Objects.nonNull(p);
                    }
                    yield true;
                  }
                };
              }
            }
            """,
            """
            import java.util.Objects;

            class Foo {
              boolean foo(Object o, Object p) {
                return switch (o) {
                  case String s when (p != null) -> (p == null);
                  default -> {
                    switch (o.hashCode()) {
                      case 1 -> Objects.isNull(p);
                      default -> Objects.nonNull(p);
                    }
                    yield true;
                  }
                };
              }
            }
            """
          )
        );
    }

    @Test
    void wildcardOfAnUnboundedTypeArgument() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.Iterator;
              import java.util.Objects;
              import java.util.function.Consumer;

              class Chain<E> {
                  Iterator<? extends E> up;
                  Consumer<? super E> down;

                  static boolean field(Chain<?> chain) {
                      return Objects.isNull(chain.up) || Objects.isNull(chain.down);
                  }

                  static boolean sameDirection(Chain<? extends Number> chain) {
                      return Objects.isNull(chain.up) || Objects.isNull(chain.down);
                  }

                  static boolean otherDirection(Chain<? super Integer> chain) {
                      return Objects.isNull(chain.up) || Objects.isNull(chain.down);
                  }

                  static boolean call(Chain<?> chain) {
                      return Objects.isNull(chain.up.next());
                  }
              }
              """,
            """
              import java.util.Iterator;
              import java.util.function.Consumer;

              class Chain<E> {
                  Iterator<? extends E> up;
                  Consumer<? super E> down;

                  static boolean field(Chain<?> chain) {
                      return ((chain.up) == null) || ((chain.down) == null);
                  }

                  static boolean sameDirection(Chain<? extends Number> chain) {
                      return ((chain.up) == null) || ((chain.down) == null);
                  }

                  static boolean otherDirection(Chain<? super Integer> chain) {
                      return ((chain.up) == null) || ((chain.down) == null);
                  }

                  static boolean call(Chain<?> chain) {
                      return (chain.up.next()) == null;
                  }
              }
              """
          )
        );
    }

    @Test
    void arrayOfAWildcard() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.Objects;

              class Keys<K> {
                  K[] keys;
                  K[][] table;

                  static boolean unbounded(Keys<?> k) {
                      return Objects.isNull(k.keys) || Objects.isNull(k.table);
                  }

                  static boolean upper(Keys<? extends Number> k) {
                      return Objects.isNull(k.keys) || Objects.isNull(k.table);
                  }

                  static boolean lower(Keys<? super Integer> k) {
                      return Objects.isNull(k.keys) || Objects.isNull(k.table);
                  }
              }
              """,
            """
              class Keys<K> {
                  K[] keys;
                  K[][] table;

                  static boolean unbounded(Keys<?> k) {
                      return ((k.keys) == null) || ((k.table) == null);
                  }

                  static boolean upper(Keys<? extends Number> k) {
                      return ((k.keys) == null) || ((k.table) == null);
                  }

                  static boolean lower(Keys<? super Integer> k) {
                      return ((k.keys) == null) || ((k.table) == null);
                  }
              }
              """
          )
        );
    }

    @Test
    void arrayOfAWildcardWithARecursiveBound() {
        rewriteRun(
          //language=java
          java(
            """
              import java.util.Objects;

              class Keys<K extends Comparable<K[]>> {
                  K[] keys;
                  K key;

                  static boolean none(Keys<?> k) {
                      return Objects.isNull(k.keys) || Objects.isNull(k.key);
                  }
              }
              """,
            """
              class Keys<K extends Comparable<K[]>> {
                  K[] keys;
                  K key;

                  static boolean none(Keys<?> k) {
                      return ((k.keys) == null) || ((k.key) == null);
                  }
              }
              """
          )
        );
    }
}
