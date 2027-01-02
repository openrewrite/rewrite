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
package org.openrewrite.java.cleanup;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.ExpectedToFail;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.Tree;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.style.UnnecessaryParenthesesStyle;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.function.Consumer;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings({
  "UnnecessaryLocalVariable", "ConstantConditions", "UnusedAssignment", "PointlessBooleanExpression",
  "MismatchedStringCase", "SillyAssignment"
  , "ParameterCanBeLocal"})
class UnnecessaryParenthesesTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(UnnecessaryParenthesesVisitor::new));
    }

    @DocumentExample
    @Test
    void keepParenthesesAroundCompoundAssignmentWithMethodCall() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                  String test(String s) {
                      return (s += " b ").trim();
                  }
              }
              """
          )
        );
    }

    @Test
    void fullUnwrappingDefault() {
        rewriteRun(
          java(
            """
              import java.util.*;

              class Test {
                  int square(int a, int b) {
                      int square = (a * b);

                      int sumOfSquares = 0;
                      for (int i = (0); i < 10; i++) {
                          sumOfSquares += (square(i * i, i));
                      }
                      double num = (10.0);

                      List<String> list = Arrays.asList("a1", "b1", "c1");
                      list.stream()
                              .filter((s) -> s.startsWith("c"))
                              .forEach(System.out::println);

                      return (square);
                  }
              }
              """,
            """
              import java.util.*;

              class Test {
                  int square(int a, int b) {
                      int square = a * b;

                      int sumOfSquares = 0;
                      for (int i = 0; i < 10; i++) {
                          sumOfSquares += square(i * i, i);
                      }
                      double num = 10.0;

                      List<String> list = Arrays.asList("a1", "b1", "c1");
                      list.stream()
                              .filter(s -> s.startsWith("c"))
                              .forEach(System.out::println);

                      return square;
                  }
              }
              """
          )
        );
    }

    @Test
    void keepUnarySignsFromBecomingIncrementOrDecrement() {
        rewriteRun(
          java(
            """
              class Test {
                  int positive(int n) {
                      return +(+n);
                  }

                  int negative(int n) {
                      return -(-n);
                  }
              }
              """
          )
        );
    }

    private static Consumer<RecipeSpec> unnecessaryParentheses(UnaryOperator<UnnecessaryParenthesesStyle> with) {
        return spec -> spec.parser(JavaParser.fromJavaVersion().styles(
          singletonList(
            new NamedStyles(
              Tree.randomId(), "test", "test", "test", emptySet(),
              singletonList(with.apply(new UnnecessaryParenthesesStyle(false, false, false, false, false,
                false, false, false, false, false, false, false, false, false,
                false, false, false, false, false, false, false, false, false))))))
        );
    }

    @SuppressWarnings({"EmptyTryBlock", "CaughtExceptionImmediatelyRethrown"})
    @Test
    void minimumSpaceThrow() {
        rewriteRun(
          java(
            """
              class Test {
                  int test() {
                      try {
                      } catch(Exception e) {
                          throw(e);
                      }
                  }
              }
              """,
            """
              class Test {
                  int test() {
                      try {
                      } catch(Exception e) {
                          throw e;
                      }
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2170")
    @Test
    void minimumSpace() {
        rewriteRun(
          java(
            """
              class Test {
                  int test() {
                      return (1);
                  }
              }
              """,
            """
              class Test {
                  int test() {
                      return 1;
                  }
              }
              """
          )
        );
    }

    @Disabled
    @Issue("https://github.com/openrewrite/rewrite/issues/798")
    @Test
    void unwrapExpr() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withExpr(true)),
          java(
            """
              class Test {
                  void method(int x, int y, boolean a) {
                      if (a && ((x + y > 0))) {
                          int q = ((1 + 2) + 3);
                          int z = (q + q) * q;
                      }
                  }
              }
              """,
            """
              class Test {
                  void method(int x, int y, boolean a) {
                      if (a && (x + y > 0)) {
                          int q = (1 + 2) + 3;
                          int z = (q + q) * q;
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapIdent() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withIdent(true)),
          java(
            """
              class Test {
                  double doNothing() {
                      double num = (10.0);
                      return (num);
                  }
              }
              """,
            """
              class Test {
                  double doNothing() {
                      double num = (10.0);
                      return num;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapNum() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withNumDouble(true).withNumFloat(true)
            .withNumInt(true).withNumLong(true)),
          java(
            """
              class Test {
                  void doNothing() {
                      double a = (1000.0);
                      if ((1000.0) == a) {
                          a = (1000.0);
                      }
                      float b = (1000.0f);
                      int c = (1000);
                      long d = (1000L);
                  }
              }
              """,
            """
              class Test {
                  void doNothing() {
                      double a = 1000.0;
                      if (1000.0 == a) {
                          a = 1000.0;
                      }
                      float b = 1000.0f;
                      int c = 1000;
                      long d = 1000L;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapLiteral() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withLiteralFalse(true).withLiteralTrue(true)
            .withLiteralNull(true).withStringLiteral(true)),
          java(
            """
              class Test {
                  void doNothing() {
                      boolean a = (true);
                      boolean b = (false);
                      if (a == (true)) {
                          b = (false);
                      } else if (b == (false)) {
                          a = (true);
                      }

                      String s = ("literallyString");
                      String t = ("literallyString" + "stringLiteral");
                      if (s == (null)) {
                          s = (null);
                      } else if ((("someLiteral").toLowerCase()).equals(s)) {
                          s = null;
                      }
                  }
              }
              """,
            """
              class Test {
                  void doNothing() {
                      boolean a = true;
                      boolean b = false;
                      if (a == true) {
                          b = false;
                      } else if (b == false) {
                          a = true;
                      }

                      String s = "literallyString";
                      String t = ("literallyString" + "stringLiteral");
                      if (s == null) {
                          s = null;
                      } else if ("someLiteral".toLowerCase().equals(s)) {
                          s = null;
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapAssignment() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withAssign(true)),
          java(
            """
              class Test {
                  void doNothing() {
                      double a = (10.0);
                      a = (10.0);
                      double b = (a);
                      b = b; // identity assignment
                      b += (b);
                      double c = (a + (b));
                      c = (a + b);
                      c = a + b; // binary operation
                      c *= (c);

                      String d = ("example") + ("assignment");
                      d = ("example" + "assignment");
                      d += ("example") + ("assignment");
                      d = (("example") + ("assignment"));
                  }
              }
              """,
            """
              class Test {
                  void doNothing() {
                      double a = 10.0;
                      a = 10.0;
                      double b = a;
                      b = b; // identity assignment
                      b += (b);
                      double c = a + (b);
                      c = a + b;
                      c = a + b; // binary operation
                      c *= (c);

                      String d = ("example") + ("assignment");
                      d = "example" + "assignment";
                      d += ("example") + ("assignment");
                      d = ("example") + ("assignment");
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapBandAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withBitAndAssign(true)),
          java(
            """
              class Test {
                  int a = 5;
                  int b = 7;

                  void bitwiseAnd() {
                      int c = (a & b);
                      c &= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 5;
                  int b = 7;

                  void bitwiseAnd() {
                      int c = (a & b);
                      c &= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapBorAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withBitOrAssign(true)),
          java(
            """
              class Test {
                  int a = 5;
                  int b = 7;

                  void bitwiseOr() {
                      int c = (a | b);
                      c |= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 5;
                  int b = 7;

                  void bitwiseOr() {
                      int c = (a | b);
                      c |= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapBsrAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withBitShiftRightAssign(true)),
          java(
            """
              class Test {
                  int a = -1;

                  void unsignedRightShiftAssignment() {
                      int b = a >>> 1;
                      b >>>= (b);
                  }
              }
              """,
            """
              class Test {
                  int a = -1;

                  void unsignedRightShiftAssignment() {
                      int b = a >>> 1;
                      b >>>= b;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapBxorAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withBitXorAssign(true)),
          java(
            """
              class Test {
                  boolean a = true;
                  boolean b = false;

                  void bitwiseExclusiveOr() {
                      boolean c = (a ^ b);
                      c ^= (c);
                  }
              }
              """,
            """
              class Test {
                  boolean a = true;
                  boolean b = false;

                  void bitwiseExclusiveOr() {
                      boolean c = (a ^ b);
                      c ^= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapDivAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withDivAssign(true)),
          java(
            """
              class Test {
                  int a = 10;
                  int b = 5;

                  void divisionAssignmentOperator() {
                      int c = (a / b);
                      c /= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 10;
                  int b = 5;

                  void divisionAssignmentOperator() {
                      int c = (a / b);
                      c /= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapMinusAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withMinusAssign(true)),
          java(
            """
              class Test {
                  int a = 10;
                  int b = 5;

                  void minusAssignment() {
                      int c = (a - b);
                      c -= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 10;
                  int b = 5;

                  void minusAssignment() {
                      int c = (a - b);
                      c -= c;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1486")
    @Test
    void unwrapMinusReturnExpression() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withExpr(true)),
          java(
            """
              class T {
                  int getInt() {
                      return (4 - 5);
                  }
              }
              """,
            """
              class T {
                  int getInt() {
                      return 4 - 5;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapModAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withModAssign(true)),
          java(
            """
              class Test {
                  int a = 5;
                  int b = 3;

                  void remainderAssignment() {
                      int c = a % b;
                      c %= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 5;
                  int b = 3;

                  void remainderAssignment() {
                      int c = a % b;
                      c %= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapPlusAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withPlusAssign(true)),
          java(
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void plusAssignment() {
                      int c = a + b;
                      c += (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void plusAssignment() {
                      int c = a + b;
                      c += c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapSlAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withShiftLeftAssign(true)),
          java(
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void leftShiftAssignment() {
                      int c = a << b;
                      c <<= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void leftShiftAssignment() {
                      int c = a << b;
                      c <<= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void doNotJoinContentWithPrecedingToken() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                  int a;

                  int test(int i, boolean b) {
                      switch (i) {
                          case 1:
                              a++;
                          case(2):
                              a += i-(-1);
                      }
                      assert(b);
                      if (b) a--;
                      else(this).test(1, b);
                      return(b)?1:2;
                  }

                  String text(Object o, boolean b) {
                      b = (o)instanceof String;
                      return(new StringBuilder("a")).append(b).toString();
                  }
              }
              """,
            """
              class Test {
                  int a;

                  int test(int i, boolean b) {
                      switch (i) {
                          case 1:
                              a++;
                          case 2:
                              a += i- -1;
                      }
                      assert b;
                      if (b) a--;
                      else this.test(1, b);
                      return b?1:2;
                  }

                  String text(Object o, boolean b) {
                      b = (o)instanceof String;
                      return new StringBuilder("a").append(b).toString();
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapSrAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withShiftRightAssign(true)),
          java(
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void signedRightShiftAssignment() {
                      int c = a >> b;
                      c >>= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void signedRightShiftAssignment() {
                      int c = a >> b;
                      c >>= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapStarAssign() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withStarAssign(true)),
          java(
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void multiplicationAssignmentOperator() {
                      int c = a * b;
                      c *= (c);
                  }
              }
              """,
            """
              class Test {
                  int a = 1;
                  int b = 1;

                  void multiplicationAssignmentOperator() {
                      int c = a * b;
                      c *= c;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapLambda() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withLambda(true)),
          java(
            """
              import java.util.*;

              class Test {
                  void doNothing() {
                      List<String> list = Arrays.asList("a1", "b1", "c1");
                      list.stream()
                              .filter((s) -> s.startsWith("c"))
                              .forEach(System.out::println);
                  }
              }
              """,
            """
              import java.util.*;

              class Test {
                  void doNothing() {
                      List<String> list = Arrays.asList("a1", "b1", "c1");
                      list.stream()
                              .filter(s -> s.startsWith("c"))
                              .forEach(System.out::println);
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/798")
    @Test
    void unwrapDoubleParens() {
        rewriteRun(
          java(
            """
              class Test {
                  void test() {
                      int sum = 1 + ((2 + 3));
                  }
              }
              """,
            """
              class Test {
                  void test() {
                      int sum = 1 + (2 + 3);
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapIfParens() {
        rewriteRun(
          java(
            """
              class Test {
                  void test(String s) {
                      if ((s == null || s.isEmpty())) {
                          System.out.println("empty");
                      }
                  }
              }
              """,
            """
              class Test {
                  void test(String s) {
                      if (s == null || s.isEmpty()) {
                          System.out.println("empty");
                      }
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("all")
    @Test
    void unwrapWhileParens() {
        rewriteRun(
          java(
            """
              class Test {
                  void test(String s) {
                      while ((s == null || s.isEmpty())) {
                          s = "not empty";
                      }
                  }
              }
              """,
            """
              class Test {
                  void test(String s) {
                      while (s == null || s.isEmpty()) {
                          s = "not empty";
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapDoWhileParens() {
        rewriteRun(
          java(
            """
              class Test {
                  void test(String s) {
                       do {
                          s = "not empty";
                      } while ((s == null || s.isEmpty()));
                  }
              }
              """,
            """
              class Test {
                  void test(String s) {
                       do {
                          s = "not empty";
                      } while (s == null || s.isEmpty());
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapForControlParens() {
        rewriteRun(
          java(
            """
              class Test {
                  void test(String s) {
                      for (int i = 0; (i < 10); i++) {
                          System.out.println(i);
                      }
                  }
              }
              """,
            """
              class Test {
                  void test(String s) {
                      for (int i = 0; i < 10; i++) {
                          System.out.println(i);
                      }
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("SimplifiableConditionalExpression")
    @Test
    void ternaryCondition() {
        rewriteRun(
          java(
            """
              class Test {
                  boolean test(String s) {
                      return (s == null) ? true : false;
                  }
              }
              """,
            """
              class Test {
                  boolean test(String s) {
                      return s == null ? true : false;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3883")
    @Test
    void unwrapNotMethodInvocation() {
        rewriteRun(
          unnecessaryParentheses(style -> style),
          java(
            """
              class Test {
                  boolean trueMethod() {
                      return !(falseMethod());
                  }
                  boolean falseMethod() {
                      return false;
                  }
              }
              """,
            """
              class Test {
                  boolean trueMethod() {
                      return !falseMethod();
                  }
                  boolean falseMethod() {
                      return false;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapUnaryInAssignment() {
        rewriteRun(
          unnecessaryParentheses(style -> style.withAssign(true)),
          java(
            """
              class Test {
                  void test() {
                      int i = 1;
                      int a = (++i);
                      int b = (i++);
                      int c = (--i);
                      int d = (i--);
                  }
              }
              """,
            """
              class Test {
                  void test() {
                      int i = 1;
                      int a = ++i;
                      int b = i++;
                      int c = --i;
                      int d = i--;
                  }
              }
              """
          )
        );
    }

    @Test
    void unwrapUnaryInMethodArgument() {
        rewriteRun(
          java(
            """
              class Test {
                  void test() {
                      int i = 1;
                      System.out.println((++i));
                      System.out.println((i++));
                  }
              }
              """,
            """
              class Test {
                  void test() {
                      int i = 1;
                      System.out.println(++i);
                      System.out.println(i++);
                  }
              }
              """
          )
        );
    }

    @ExpectedToFail("Not implemented yet")
    @Test
    void unwrapBinaryInIf() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                void f(String s, int x) {
                  if (((x > 3) || x < 0)) {}
                }
              }
              """,
            """
              class Test {
                void f(String s, int x) {
                  if (x > 3 || x < 0) {}
                }
              }
              """
          )
        );
    }

    @Test
    void unwrapMethodArguments() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                void f(String s, int x) {
                  System.err.printf((s + "."), (x), (x + 3));
                }
              }
              """,
            """
              class Test {
                void f(String s, int x) {
                  System.err.printf(s + ".", x, x + 3);
                }
              }
              """
          )
        );
    }

    @Nested
    class DoNotUnwrap {
        @Issue("https://github.com/openrewrite/rewrite/issues/3913")
        @Test
        void negatedAssignment() {
            rewriteRun(
              java(
                """
                  class Test {
                      void test(char ch) {
                          boolean sign;
                          if (!(sign = ch == '-')) {
                              System.out.println("not signed");
                          }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void doNotUnwrapIfNoParens() {
            rewriteRun(
              java(
                """
                  class Test {
                      void test(String s) {
                          if (s == null || s.isEmpty()) {
                              System.out.println("empty");
                          }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void doNotUnwrapNegatedIfParens() {
            rewriteRun(
              java(
                """
                  class Test {
                      void test(String s) {
                          if (!(s == null || s.isEmpty())) {
                              System.out.println("empty");
                          }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void doNotUnwrapIfParens() {
            rewriteRun(
              java(
                """
                  class Test {
                      void test(String s) {
                          if ((s == null || s.isEmpty()) || false) {
                              System.out.println("empty");
                          }
                      }
                  }
                  """
              )
            );
        }

        @Test
        void requiredCast() {
            rewriteRun(
              java(
                """
                  class Test {
                      int test(Object o) {
                          return ((int[]) o).length;
                      }
                  }
                  """
              )
            );
        }

        @Test
        void negatedTernaryNotUnwrapped() {
            rewriteRun(
              java(
                """
                  public class A {
                      void foo(String s, String other) {
                          boolean a = !(s == null ? other == null : s.equalsIgnoreCase(other));
                      }
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/openrewrite/rewrite/issues/3904")
        @Test
        void negatedInstanceOf() {
            rewriteRun(
              unnecessaryParentheses(style -> style),
              java(
                """
                  class Test {
                      boolean isNotString(Object o) {
                          return !(o instanceof String);
                      }
                  }
                  """
              )
            );
        }

        @Test
        void methodInvocationSelect() {
            //language=java
            rewriteRun(
              java(
                """
                  class A {
                    void f(String s, int x) {
                      (s + x).toString();
                    }
                  }
                  """
              ),
              java(
                """
                  class B {
                    void f(String s, boolean b) {
                      (b ? s : "not s").toString();
                    }
                  }
                  """
              ),
              java(
                """
                  class C {
                    void f(Object x) {
                      ((String) x).toString();
                    }
                  }
                  """
              ),
              java(
                """
                  class D {
                    void f(Object x) {
                      (x = "Foo").toString();
                    }
                  }
                  """
              )
            );
        }

        @Issue("https://github.com/moderneinc/customer-requests/issues/1790")
        @Test
        void methodInvocationSelectUnary() {
            //language=java
            rewriteRun(
              java(
                """
                  class A {
                    void f() {
                      Integer i = Integer.valueOf(1);
                      String s = (++i).toString();
                    }
                  }
                  """
              ),
              java(
                """
                  class B {
                    void f() {
                      Integer i = Integer.valueOf(1);
                      String s = (i++).toString();
                    }
                  }
                  """
              ),
              java(
                """
                  class C {
                    void f() {
                      Integer i = Integer.valueOf(1);
                      String s = (--i).toString();
                    }
                  }
                  """
              ),
              java(
                """
                  class D {
                    void f() {
                      Integer i = Integer.valueOf(1);
                      String s = (i--).toString();
                    }
                  }
                  """
              )
            );
        }
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/534")
    @Test
    void doNotUnwrapSwitchWithMethodCall() {
        rewriteRun(
          java(
            """
            class Foo {
                int foo(int i) {
                    return (switch(i) {
                        default -> "foo";
                    }).length();
               }
            }
            """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/219")
    @Test
    void keepLineBreaksWhenUnwrappingMethodArguments() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                void f(StringBuilder sb, String s) {
                  sb.append(
                    (s.trim())
                  );
                  sb.append((
                    s.trim()
                  ));
                  sb.insert(
                    0,
                    (s.trim())
                  );
                }
              }
              """,
            """
              class Test {
                void f(StringBuilder sb, String s) {
                  sb.append(
                    s.trim()
                  );
                  sb.append(
                    s.trim()
                  );
                  sb.insert(
                    0,
                    s.trim()
                  );
                }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/219")
    @Test
    void doNotDoubleLineBreaksWhenUnwrappingMethodArguments() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                void f(StringBuilder sb, String s) {
                  sb.append(
                    (
                      s.trim()
                    )
                  );
                }
              }
              """,
            """
              class Test {
                void f(StringBuilder sb, String s) {
                  sb.append(
                    s.trim()
                  );
                }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/219")
    @Test
    void keepCommentsWhenUnwrappingMethodArguments() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                void f(StringBuilder sb, String s) {
                  sb.append(
                    (s.trim() /* inner */) // outer
                  );
                }
              }
              """,
            """
              class Test {
                void f(StringBuilder sb, String s) {
                  sb.append(
                    s.trim() /* inner */ // outer
                  );
                }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/219")
    @Test
    void doNotAddBlankLineWhenUnwrappingMethodInvocationSelect() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                void f(String s) {
                  (
                    s.trim()
                  ).length();
                }
              }
              """,
            """
              class Test {
                void f(String s) {
                  s.trim().length();
                }
              }
              """
          )
        );
    }

    @Test
    void keepParenthesesAroundAssignmentOrTernaryInTernaryCondition() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                  boolean test(boolean a, boolean b) {
                      boolean assigned = (a = b) ? true : a;
                      boolean compound = (a |= b) ? b : !b;
                      boolean nested = (a ? b : a) ? false : true;
                      return assigned && compound && nested;
                  }
              }
              """
          )
        );
    }

    @Test
    void keepParenthesesAroundNegatedCompoundAssignment() {
        rewriteRun(
          //language=java
          java(
            """
              class Test {
                  int i;
                  boolean b;

                  int test(boolean a) {
                      boolean c = !(b |= a);
                      return -(i += 2);
                  }
              }
              """
          )
        );
    }
}
