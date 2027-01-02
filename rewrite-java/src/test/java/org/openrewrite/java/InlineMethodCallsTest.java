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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.java.Assertions.java;

class InlineMethodCallsTest implements RewriteTest {

    @DocumentExample
    @Test
    void inlineMeSimple() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib deprecated()",
              "this.replacement()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}

                  public void replacement() {}

                  public static void usage(Lib lib) {
                      lib.deprecated();
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}

                  public void replacement() {}

                  public static void usage(Lib lib) {
                      lib.replacement();
                  }
              }
              """
          )
        );
    }

    @Test
    void inlineMeNonStatic() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib deprecated()",
              "replacement()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}
                  public void replacement() {}

                  public void usage() {
                      deprecated();
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public void deprecated() {}
                  public void replacement() {}

                  public void usage() {
                      replacement();
                  }
              }
              """
          )
        );
    }

    @Test
    void inlineMeChained() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib getDeadlineMillis()",
              "getDeadline().toMillis()",
              null,
              null,
              null)),
          java(
            """
              import java.time.Duration;

              class Lib {
                  private final Duration deadline;

                  public Duration getDeadline() {
                      return deadline;
                  }

                  @Deprecated
                  public long getDeadlineMillis() {
                      return getDeadline().toMillis();
                  }

                  long usage() {
                      return getDeadlineMillis();
                  }
              }
              """,
            """
              import java.time.Duration;

              class Lib {
                  private final Duration deadline;

                  public Duration getDeadline() {
                      return deadline;
                  }

                  @Deprecated
                  public long getDeadlineMillis() {
                      return getDeadline().toMillis();
                  }

                  long usage() {
                      return getDeadline().toMillis();
                  }
              }
              """
          )
        );
    }

    @Test
    void instanceMethodWithImports() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MyClass setDeadline(long)",
              "this.setDeadline(Duration.ofMillis(millis))",
              Set.of("java.time.Duration"),
              null,
              null)),
          java(
            """
              class MyClass {
                  private java.time.Duration deadline;

                  public void setDeadline(java.time.Duration deadline) {
                      this.deadline = deadline;
                  }

                  @Deprecated
                  public void setDeadline(long millis) {
                      setDeadline(java.time.Duration.ofMillis(millis));
                  }

                  void usage() {
                      setDeadline(1000L);
                  }
              }
              """,
            """
              import java.time.Duration;

              class MyClass {
                  private Duration deadline;

                  public void setDeadline(Duration deadline) {
                      this.deadline = deadline;
                  }

                  @Deprecated
                  public void setDeadline(long millis) {
                      setDeadline(Duration.ofMillis(millis));
                  }

                  void usage() {
                      setDeadline(Duration.ofMillis(1000L));
                  }
              }
              """
          )
        );
    }

    @Test
    void staticMethodReplacement() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.google.frobber.Frobber create(String)",
              "Frobber.fromName(name)",
              Set.of("com.google.frobber.Frobber"),
              null,
              null)),
          java(
            """
              package com.google.frobber;

              class Frobber {

                  public static Frobber fromName(String name) {
                      return new Frobber();
                  }

                  @Deprecated
                  public static Frobber create(String name) {
                      return fromName(name);
                  }

                  void usage() {
                      Frobber f = Frobber.create("test");
                  }
              }
              """,
            """
              package com.google.frobber;

              class Frobber {

                  public static Frobber fromName(String name) {
                      return new Frobber();
                  }

                  @Deprecated
                  public static Frobber create(String name) {
                      return fromName(name);
                  }

                  void usage() {
                      Frobber f = Frobber.fromName("test");
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorToFactoryMethod() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.google.frobber.MyClass <constructor>()",
              "MyClass.create()",
              Set.of("com.google.frobber.MyClass"),
              null,
              null)),
          java(
            """
              package com.google.frobber;

              class MyClass {

                  @Deprecated
                  public MyClass() {
                  }

                  public static MyClass create() {
                      return new MyClass();
                  }

                  void usage() {
                      MyClass obj = new MyClass();
                  }
              }
              """,
            """
              package com.google.frobber;

              class MyClass {

                  @Deprecated
                  public MyClass() {
                  }

                  public static MyClass create() {
                      return new MyClass();
                  }

                  void usage() {
                      MyClass obj = MyClass.create();
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorAddLiteralString() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MyClass <constructor>(String)",
              "new MyClass(one, \"two\")",
              null,
              null,
              null)),
          java(
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", "two");
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one");
                  }
              }
              """,
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", "two");
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one", "two");
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorAddLiteralNull() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MyClass <constructor>(String)",
              "new MyClass(one, null)",
              null,
              null,
              null)),
          java(
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", null);
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one");
                  }
              }
              """,
            """
              class MyClass {
                  @Deprecated
                  public MyClass(String one) {
                      this("one", null);
                  }

                  public MyClass(String one, String two) {
                  }

                  void usage() {
                      MyClass obj = new MyClass("one", null);
                  }
              }
              """
          )
        );
    }

    @Test
    void multipleParameters() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Calculator compute(int, int, int)",
              "this.addAndMultiply(x, y, z)",
              null,
              null,
              null)),
          java(
            """
              class Calculator {

                  public int addAndMultiply(int a, int b, int c) {
                      return (a + b) * c;
                  }

                  @Deprecated
                  public int compute(int x, int y, int z) {
                      return addAndMultiply(x, y, z);
                  }

                  void foo(Calculator calc) {
                      int result = calc.compute(1, 2, 3);
                  }
              }
              """,
            """
              class Calculator {

                  public int addAndMultiply(int a, int b, int c) {
                      return (a + b) * c;
                  }

                  @Deprecated
                  public int compute(int x, int y, int z) {
                      return addAndMultiply(x, y, z);
                  }

                  void foo(Calculator calc) {
                      int result = calc.addAndMultiply(1, 2, 3);
                  }
              }
              """
          )
        );
    }

    @Test
    void nestedMethodCalls() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Builder configure(String, int)",
              "this.withName(name).withAge(age)",
              null,
              null,
              null)),
          java(
            """
              class Builder {

                  public Builder withName(String name) {
                      return this;
                  }

                  public Builder withAge(int age) {
                      return this;
                  }

                  @Deprecated
                  public Builder configure(String name, int age) {
                      return withName(name).withAge(age);
                  }

                  void foo(Builder builder) {
                      builder.configure("John", 30);
                  }
              }
              """,
            """
              class Builder {

                  public Builder withName(String name) {
                      return this;
                  }

                  public Builder withAge(int age) {
                      return this;
                  }

                  @Deprecated
                  public Builder configure(String name, int age) {
                      return withName(name).withAge(age);
                  }

                  void foo(Builder builder) {
                      builder.withName("John").withAge(30);
                  }
              }
              """
          )
        );
    }

    @Test
    void preserveSelectWhenReplacementIsBareMethodCall() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib getTotalHits()",
              "getTotalHitsCount()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public int getTotalHits() {
                      return getTotalHitsCount();
                  }

                  public int getTotalHitsCount() {
                      return 0;
                  }

                  static int usage(Lib lib) {
                      return lib.getTotalHits();
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public int getTotalHits() {
                      return getTotalHitsCount();
                  }

                  public int getTotalHitsCount() {
                      return 0;
                  }

                  static int usage(Lib lib) {
                      return lib.getTotalHitsCount();
                  }
              }
              """
          )
        );
    }

    @Test
    void dropSelectWhenReplacementIsStaticallyImported() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib from(String)",
              "requireNonNull(name)",
              null,
              Set.of("java.util.Objects.requireNonNull"),
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  static String from(String name) {
                      return name;
                  }
              }
              """
          ),
          java(
            """
              class Usage {
                  String usage(String value) {
                      return Lib.from(value);
                  }
              }
              """,
            """
              import static java.util.Objects.requireNonNull;

              class Usage {
                  String usage(String value) {
                      return requireNonNull(value);
                  }
              }
              """
          )
        );
    }

    @Test
    void moveSelectIntoArgumentWhenReplacementIsStaticallyImported() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "java.lang.String strip()",
              "requireNonNull(this.trim())",
              null,
              Set.of("java.util.Objects.requireNonNull"),
              null)),
          java(
            """
              class Usage {
                  String usage(String value) {
                      return value.strip();
                  }
              }
              """,
            """
              import static java.util.Objects.requireNonNull;

              class Usage {
                  String usage(String value) {
                      return requireNonNull(value.trim());
                  }
              }
              """
          )
        );
    }

    @Test
    void sameArgumentUsedTwice() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "MathUtils doubleAndSquare(int)",
              "square(x + x)",
              null,
              null,
              null)),
          java(
            """
              class MathUtils {

                  public int square(int n) {
                      return n * n;
                  }

                  @Deprecated
                  public int doubleAndSquare(int x) {
                      return square(x + x);
                  }

                  void usage() {
                      int result = doubleAndSquare(5);
                  }
              }
              """,
            """
              class MathUtils {

                  public int square(int n) {
                      return n * n;
                  }

                  @Deprecated
                  public int doubleAndSquare(int x) {
                      return square(x + x);
                  }

                  void usage() {
                      int result = square(5 + 5);
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorKeepsDiamond() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Box <constructor>(java.lang.String)",
              "this(label, 0)",
              null,
              null,
              null)),
          java(
            """
              class Box<T> {
                  public Box(String label, int size) {
                  }

                  @Deprecated
                  public Box(String label) {
                      this(label, 0);
                  }

                  static Box<Integer> usage() {
                      return new Box<>("x");
                  }
              }
              """,
            """
              class Box<T> {
                  public Box(String label, int size) {
                  }

                  @Deprecated
                  public Box(String label) {
                      this(label, 0);
                  }

                  static Box<Integer> usage() {
                      return new Box<>("x", 0);
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorKeepsImportOfConstructedClass() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "com.lib.Old <constructor>(java.lang.String)",
              "this(a, null)",
              null,
              null,
              null))
            // Without `classpathFromResources` holding `com.lib.Old`, the template can not attribute the new call
            .recipeQualityValidation(RecipeQualityValidation.builder().types(TypeValidation.builder().constructorInvocations(false).build()).build()),
          java(
            """
              package com.lib;

              public class Old {
                  public Old(String a, String b) {
                  }

                  @Deprecated
                  public Old(String a) {
                      this(a, null);
                  }
              }
              """
          ),
          java(
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x");
                  }
              }
              """,
            """
              import com.lib.Old;

              class Usage {
                  Object usage() {
                      return new Old("x", null);
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorNeedsNoImportOfConstructedClass() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.ArrayList <constructor>(int)",
            "this()",
            null,
            null,
            null)),
          java(
            """
              import java.util.ArrayList;
              import java.util.List;

              class Test {
                  List<String> list() {
                      return new ArrayList<>(10);
                  }
              }
              """,
            """
              import java.util.ArrayList;
              import java.util.List;

              class Test {
                  List<String> list() {
                      return new ArrayList<>();
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorOfNestedClassNeedsNoImportOfOuterClass() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.AbstractMap$SimpleEntry <constructor>(java.util.Map$Entry)",
            "this(\"key\", \"value\")",
            null,
            null,
            null)),
          java(
            """
              import java.util.AbstractMap;
              import java.util.Map;

              class Test {
                  Map.Entry<String, String> entry(Map.Entry<String, String> other) {
                      return new AbstractMap.SimpleEntry<>(other);
                  }
              }
              """,
            """
              import java.util.AbstractMap;
              import java.util.Map;

              class Test {
                  Map.Entry<String, String> entry(Map.Entry<String, String> other) {
                      return new AbstractMap.SimpleEntry<>("key", "value");
                  }
              }
              """
          )
        );
    }

    @Test
    void fullyQualifiedConstructorStaysFullyQualified() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.ArrayList <constructor>(int)",
            "this()",
            null,
            null,
            null)),
          java(
            """
              class Test {
                  Object list() {
                      return new java.util.ArrayList<String>(10);
                  }
              }
              """,
            """
              class Test {
                  Object list() {
                      return new java.util.ArrayList<String>();
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"next()", "count++", "count = a", "new int[]{next()}[0]"})
    void repeatedArgumentWithSideEffectIsSkipped(String argument) {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(int)",
              "x + x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static int count;

                  static int next() {
                      return count++;
                  }

                  @Deprecated
                  static int old(int x) { return x + x; }

                  int usage(int a) {
                      return old(%s);
                  }
              }
              """.formatted(argument)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "1", "this.count"})
    void repeatedArgumentWithoutSideEffectIsInlined(String argument) {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(int)",
              "x + x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static int count;

                  static int next() {
                      return count++;
                  }

                  @Deprecated
                  static int old(int x) { return x + x; }

                  int usage(int a) {
                      return old(%s);
                  }
              }
              """.formatted(argument),
            """
              class Lib {
                  static int count;

                  static int next() {
                      return count++;
                  }

                  @Deprecated
                  static int old(int x) { return x + x; }

                  int usage(int a) {
                      return %s + %s;
                  }
              }
              """.formatted(argument, argument)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "1 / a",
      "1 % a > 0",
      "array[0]",
      "array.length",
      "lib.count",
      "(String) o",
      "!boxed",
      "number + 1",
      "number > 0",
      "b ? boxed : b",
      "new int[a]",
      "new int[]{number}",
      "\"\" + o",
      "(java.util.function.Supplier<String>) lib::toString",
      "1 / (a - a) > 0"
    })
    void droppedArgumentThatMayThrowIsSkipped(String argument) {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static final int CONSTANT = 1;
                  int count;

                  @Deprecated
                  static int old(int x, Object y) { return x; }

                  @Deprecated
                  static int old(int x, boolean y) { return x; }

                  int usage(int a, int[] array, Lib lib, Object o, Boolean boxed, Integer number, String s, boolean b) {
                      return %s;
                  }
              }
              """.formatted("old(a, " + argument + ")")
          )
        );
    }

    @Test
    void droppedArgumentThatIsUnboxedIsSkipped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(int, boolean)",
              "x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  static int old(int x, boolean y) { return x; }

                  int usage(int a, Boolean boxed) {
                      return old(a, boxed);
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "a / 2",
      "1.0 / a",
      "a > 0 && !b",
      "a + 1",
      "(long) a",
      "(Object) s",
      "(String) null",
      "o instanceof String",
      "number",
      "\"\" + number",
      "s + a",
      "s == null",
      "b ? a : 1",
      "(b)",
      "String.class",
      "int.class",
      "Lib.CONSTANT",
      "this.count",
      "Lib.this.count",
      "lib.CONSTANT",
      "new String[0]",
      "new int[]{a}",
      "(Runnable) () -> System.out.println(1 / a)",
      "(java.util.function.Supplier<String>) String::new"
    })
    void droppedArgumentThatCanNotThrowIsInlined(String argument) {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static final int CONSTANT = 1;
                  int count;

                  @Deprecated
                  static int old(int x, Object y) { return x; }

                  @Deprecated
                  static int old(int x, boolean y) { return x; }

                  int usage(int a, int[] array, Lib lib, Object o, Boolean boxed, Integer number, String s, boolean b) {
                      return %s;
                  }
              }
              """.formatted("old(a, " + argument + ")"),
            """
              class Lib {
                  static final int CONSTANT = 1;
                  int count;

                  @Deprecated
                  static int old(int x, Object y) { return x; }

                  @Deprecated
                  static int old(int x, boolean y) { return x; }

                  int usage(int a, int[] array, Lib lib, Object o, Boolean boxed, Integer number, String s, boolean b) {
                      return %s;
                  }
              }
              """.formatted("a")
          )
        );
    }

    @Test
    void droppedArgumentWithSideEffectIsSkipped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(int, int)",
              "x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static int count;

                  static int next() {
                      return count++;
                  }

                  @Deprecated
                  static int old(int x, int y) { return x; }

                  int usage(int a) {
                      return old(a, next());
                  }
              }
              """
          )
        );
    }

    @Test
    void droppedArgumentWithoutSideEffectIsInlined() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(int, int)",
              "x",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static int count;

                  static int next() {
                      return count++;
                  }

                  @Deprecated
                  static int old(int x, int y) { return x; }

                  int usage(int a) {
                      return old(next(), a);
                  }
              }
              """,
            """
              class Lib {
                  static int count;

                  static int next() {
                      return count++;
                  }

                  @Deprecated
                  static int old(int x, int y) { return x; }

                  int usage(int a) {
                      return next();
                  }
              }
              """
          )
        );
    }

    @Test
    void parameterNameInStringLiteralNotReplaced() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "replacement(name, \"name\")",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, "name");
                  }

                  void usage() {
                      old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, "name");
                  }

                  void usage() {
                      replacement("x", "name");
                  }
              }
              """
          )
        );
    }

    @Test
    void thisInStringLiteralNotReplaced() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "this.replacement(name, \"this one\")",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      this.replacement(name, "this one");
                  }

                  static void usage(Lib lib) {
                      lib.old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      this.replacement(name, "this one");
                  }

                  static void usage(Lib lib) {
                      lib.replacement("x", "this one");
                  }
              }
              """
          )
        );
    }

    @Test
    void declaredPlaceholderReusedByLaterReference() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "replacement(#{name:any(java.lang.String)}, name)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, name);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, name);
                  }

                  void usage() {
                      replacement("x", "x");
                  }
              }
              """
          )
        );
    }

    @Test
    void constructorDelegationViaThis() {
        rewriteRun(
          spec -> spec.recipes(
            new InlineMethodCalls(
              "com.lib.Visitor <constructor>(java.lang.String, java.lang.Object)",
              "this(style, null, null, stopAfter)",
              Set.of("com.lib.Visitor"),
              null,
              null),
            new InlineMethodCalls(
              "com.lib.Visitor <constructor>(java.lang.String, java.lang.Integer, java.lang.Integer, java.lang.Object)",
              "this(style, initPad, iterPad, Locale.getDefault(), stopAfter)",
              Set.of("com.lib.Visitor", "java.util.Locale"),
              null,
              null)),
          java(
            """
              package com.lib;

              import java.util.Locale;

              public class Visitor {
                  @Deprecated
                  public Visitor(String style, Object stopAfter) {
                      this(style, null, null, stopAfter);
                  }

                  @Deprecated
                  public Visitor(String style, Integer initPad, Integer iterPad, Object stopAfter) {
                      this(style, initPad, iterPad, Locale.getDefault(), stopAfter);
                  }

                  public Visitor(String style, Integer initPad, Integer iterPad, Locale locale, Object stopAfter) {
                  }
              }
              """,
            """
              package com.lib;

              import java.util.Locale;

              public class Visitor {
                  @Deprecated
                  public Visitor(String style, Object stopAfter) {
                      this(style, null, null, Locale.getDefault(), stopAfter);
                  }

                  @Deprecated
                  public Visitor(String style, Integer initPad, Integer iterPad, Object stopAfter) {
                      this(style, initPad, iterPad, Locale.getDefault(), stopAfter);
                  }

                  public Visitor(String style, Integer initPad, Integer iterPad, Locale locale, Object stopAfter) {
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {" this(name, 0)", "this (name, 0)"})
    void constructorDelegationSpacedDifferently(String replacement) {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "Lib <constructor>(java.lang.String)",
            replacement,
            null,
            null,
            null)),
          //language=java
          java(
            """
              class Lib {
                  Lib(String name) {
                  }

                  Lib(String name, int depth) {
                  }

                  static Lib usage() {
                      return new Lib("a");
                  }
              }
              """,
            """
              class Lib {
                  Lib(String name) {
                  }

                  Lib(String name, int depth) {
                  }

                  static Lib usage() {
                      return new Lib("a", 0);
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {" replacement(name, 0)", "replacement (name, 0)"})
    void bareMethodCallSpacedDifferentlyKeepsSelect(String replacement) {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "Lib old(java.lang.String)",
            replacement,
            null,
            null,
            null)),
          //language=java
          java(
            """
              class Lib {
                  void old(String name) {
                  }

                  void replacement(String name, int depth) {
                  }

                  static void usage(Lib lib) {
                      lib.old("a");
                  }
              }
              """,
            """
              class Lib {
                  void old(String name) {
                  }

                  void replacement(String name, int depth) {
                  }

                  static void usage(Lib lib) {
                      lib.replacement("a", 0);
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"execute(command)", "execute(#{command:any()})"})
    void libraryWithoutParameterNamesIsSkipped(String replacement) {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.concurrent.Executor execute(java.lang.Runnable)",
            replacement,
            null,
            null,
            null)),
          //language=java
          java(
            """
              import java.util.concurrent.Executor;

              class Test {
                  void usage(Executor executor, Runnable runnable) {
                      executor.execute(runnable);
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"replacement(renamed)", "replacement(#{renamed:any()})", "replacement(() -> renamed)"})
    void parameterWithAnotherNameIsSkipped(String replacement) {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "Lib old(long)",
            replacement,
            null,
            null,
            null)),
          //language=java
          java(
            """
              import java.util.function.LongSupplier;

              class Lib {
                  void old(long original) {
                  }

                  void replacement(long value) {
                  }

                  void replacement(LongSupplier value) {
                  }

                  static void usage(Lib lib) {
                      lib.old(1);
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"replacement(x -> x + 1)", "replacement((x) -> x + 1)"})
    void lambdaParameterWhereArgumentIsDropped(String replacement) {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "Lib old(long)",
            replacement,
            null,
            null,
            null)),
          //language=java
          java(
            """
              import java.util.function.LongUnaryOperator;

              class Lib {
                  void old(long ignored) {
                  }

                  void replacement(LongUnaryOperator operator) {
                  }

                  static void usage(Lib lib) {
                      lib.old(1);
                  }
              }
              """,
            """
              import java.util.function.LongUnaryOperator;

              class Lib {
                  void old(long ignored) {
                  }

                  void replacement(LongUnaryOperator operator) {
                  }

                  static void usage(Lib lib) {
                      lib.%s;
                  }
              }
              """.formatted(replacement)
          )
        );
    }

    @Test
    void replacementWithoutParametersNeedsNoParameterNames() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.List get(int)",
            "getFirst()",
            null,
            null,
            null)),
          //language=java
          java(
            """
              import java.util.List;

              class Test {
                  String usage(List<String> list) {
                      return list.get(0);
                  }
              }
              """,
            """
              import java.util.List;

              class Test {
                  String usage(List<String> list) {
                      return list.getFirst();
                  }
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"subList(0, 0x1f)", "subList(0, (int) 1.5f)", "subList(0, (int) 1e5)"})
    void numericLiteralNeedsNoParameterNames(String replacement) {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "java.util.List get(int)",
            replacement,
            null,
            null,
            null)),
          //language=java
          java(
            """
              import java.util.List;

              class Test {
                  void usage(List<String> list) {
                      list.get(0);
                  }
              }
              """,
            """
              import java.util.List;

              class Test {
                  void usage(List<String> list) {
                      list.%s;
                  }
              }
              """.formatted(replacement)
          )
        );
    }

    @Test
    void parameterNamedAsSuffixOfNumericLiteral() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
            "Lib old(float)",
            "replacement(f, 1.0f)",
            null,
            null,
            null)),
          //language=java
          java(
            """
              class Lib {
                  void old(float f) {
                  }

                  void replacement(float f, float scale) {
                  }

                  static void usage(Lib lib) {
                      lib.old(2);
                  }
              }
              """,
            """
              class Lib {
                  void old(float f) {
                  }

                  void replacement(float f, float scale) {
                  }

                  static void usage(Lib lib) {
                      lib.replacement(2, 1.0f);
                  }
              }
              """
          )
        );
    }

    @Test
    void placeholderWithoutArgumentFailsWithItsName() {
        assertThatThrownBy(() -> rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String)",
              "replacement(#{label:any(java.lang.String)}, name)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value, String label) {
                  }

                  @Deprecated
                  void old(String name) {
                      replacement(name, name);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """
          )
        )).hasStackTraceContaining("Placeholder `label` in replacement");
    }

    @Test
    void varargsWithSeveralArguments() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old("x", "y", "z");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement("x", "y", "z");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithoutVarargsArguments() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String, java.lang.String...)",
              "replacement(a, rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String a, String... values) {
                  }

                  @Deprecated
                  void old(String a, String... rest) {
                      replacement(a, rest);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String a, String... values) {
                  }

                  @Deprecated
                  void old(String a, String... rest) {
                      replacement(a, rest);
                  }

                  void usage() {
                      replacement("x");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithoutAnyArguments() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old();
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement();
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsFollowedByAnotherArgumentIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest, \"end\")",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest, "end");
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithArrayPassedDirectly() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old(new String[]{"x"});
                  }
              }
              """,
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement(new String[]{"x"});
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsUsedOutsideArgumentListIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest.length)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(int count) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest.length);
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsInParenthesesIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement((rest))",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement((rest));
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsIntoArrayParameterIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "Arrays.stream(rest)",
              Set.of("java.util.Arrays"),
              null,
              null)),
          java(
            """
              import java.util.Arrays;
              import java.util.stream.Stream;

              class Lib {
                  @Deprecated
                  Stream<String> old(String... rest) {
                      return Arrays.stream(rest);
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void noVarargsIntoArrayParameterIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "Arrays.stream(rest)",
              Set.of("java.util.Arrays"),
              null,
              null)),
          java(
            """
              import java.util.Arrays;
              import java.util.stream.Stream;

              class Lib {
                  @Deprecated
                  Stream<String> old(String... rest) {
                      return Arrays.stream(rest);
                  }

                  void usage() {
                      old();
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsResolvingToOtherVarargsOverloadIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.Object...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old("x", "y");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsResolvingToFixedArityOverloadIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.String...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(String value) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(String... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old("x");
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsResolvingToSameOverloadIsInlined() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.Object...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old(1, 2);
                  }
              }
              """,
            """
              class Lib {
                  void replacement(Object... values) {
                  }

                  void replacement(String... values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      replacement(1, 2);
                  }
              }
              """
          )
        );
    }

    @Test
    void noVarargsWithVarargsCallAsOtherArgumentResolvingToFixedArityOverloadIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.util.List, java.lang.Object...)",
              "replacement(l, rest)",
              null,
              null,
              null)),
          java(
            """
              import java.util.Arrays;
              import java.util.List;

              class Lib {
                  void replacement(List<?> l) {
                  }

                  void replacement(List<?> l, Object... values) {
                  }

                  @Deprecated
                  void old(List<?> l, Object... rest) {
                      replacement(l, rest);
                  }

                  void usage() {
                      old(Arrays.asList());
                  }
              }
              """
          )
        );
    }

    @Test
    void singleVarargsElementPassedAsArrayIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.io.Serializable...)",
              "replacement(rest)",
              null,
              null,
              null)),
          java(
            """
              import java.io.Serializable;

              class Lib {
                  void replacement(Object... values) {
                  }

                  @Deprecated
                  void old(Serializable... rest) {
                      replacement(rest);
                  }

                  void usage() {
                      old(new Object[]{"x"});
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsAsParenthesizedLambdaBodyIsSkipped() {
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(java.lang.Object...)",
              "replacement(() -> (rest))",
              null,
              null,
              null)),
          java(
            """
              import java.util.function.Supplier;

              class Lib {
                  void replacement(Supplier<Object[]> values) {
                  }

                  @Deprecated
                  void old(Object... rest) {
                      replacement(() -> (rest));
                  }

                  void usage() {
                      old(1, 2);
                  }
              }
              """
          )
        );
    }

    @Test
    void narrowerArgumentsResolvingToOtherOverloadAreSkipped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib add(long, long)",
              "Math.addExact(a, b)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public static long add(long a, long b) { return Math.addExact(a, b); }

                  long usage(int x, int y) {
                      return add(x, y);
                  }
              }
              """
          )
        );
    }

    @Test
    void narrowerArgumentResolvingToSameOverloadIsInlined() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib add(long, long)",
              "Math.addExact(a, b)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public static long add(long a, long b) { return Math.addExact(a, b); }

                  long usage(int x, long y) {
                      return add(x, y);
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public static long add(long a, long b) { return Math.addExact(a, b); }

                  long usage(int x, long y) {
                      return Math.addExact(x, y);
                  }
              }
              """
          )
        );
    }

    @Test
    void arrayPassedAsObjectResolvingToOtherOverloadIsSkipped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib string(Object)",
              "String.valueOf(o)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public static String string(Object o) { return String.valueOf(o); }

                  String usage(char[] chars) {
                      return string(chars);
                  }
              }
              """
          )
        );
    }

    @Test
    void unboxedArgumentResolvingToOtherOverloadIsSkipped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib remove(java.util.List, Integer)",
              "list.remove(o)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public static void remove(java.util.List<Integer> list, Integer o) { list.remove(o); }

                  void usage(java.util.List<Integer> numbers, int number) {
                      remove(numbers, number);
                  }
              }
              """
          )
        );
    }

    @Test
    void argumentOfGenericParameterIsInlined() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib notNull(..)",
              "java.util.Objects.requireNonNull(value)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  @Deprecated
                  public static <T> T notNull(T value) { return java.util.Objects.requireNonNull(value); }

                  String usage(String name) {
                      return notNull(name);
                  }
              }
              """,
            """
              class Lib {
                  @Deprecated
                  public static <T> T notNull(T value) { return java.util.Objects.requireNonNull(value); }

                  String usage(String name) {
                      return java.util.Objects.requireNonNull(name);
                  }
              }
              """
          )
        );
    }

    @Test
    void multiLineLambdaArgumentKeepsItsFormatting() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(r, 1)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(Runnable r, int i) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      old(() -> {
                            System.out.println("a");
                              System.out.println( "b" );
                      });
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(Runnable r, int i) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      replacement(() -> {
                            System.out.println("a");
                              System.out.println( "b" );
                      }, 1);
                  }
              }
              """
          )
        );
    }

    @Test
    void wrappedArgumentKeepsItsFormatting() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(s)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(String s) {}

                  @Deprecated
                  static void old(String s) {}

                  void usage() {
                      old(new StringBuilder()
                              .append("a")
                                .append( "b" )
                              .toString());
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(String s) {}

                  @Deprecated
                  static void old(String s) {}

                  void usage() {
                      replacement(new StringBuilder()
                              .append("a")
                                .append( "b" )
                              .toString());
                  }
              }
              """
          )
        );
    }

    @Test
    void callInFluentChainKeepsChainWrapped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old()",
              "this.replacement()",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  Lib replacement() { return this; }

                  @Deprecated
                  Lib old() { return this; }

                  Lib other() { return this; }

                  void usage(Lib lib) {
                      lib
                          .other()
                          .old()
                          .other();
                  }
              }
              """,
            """
              class Lib {
                  Lib replacement() { return this; }

                  @Deprecated
                  Lib old() { return this; }

                  Lib other() { return this; }

                  void usage(Lib lib) {
                      lib
                          .other()
                          .replacement()
                          .other();
                  }
              }
              """
          )
        );
    }

    @Test
    void argumentMovedOntoCallLineIsReindented() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(r, s)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(Runnable r, String s) {}

                  @Deprecated
                  static void old(String s, Runnable r) {}

                  void usage() {
                      old("x",
                              () -> {
                                  System.out.println("a");
                              });
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(Runnable r, String s) {}

                  @Deprecated
                  static void old(String s, Runnable r) {}

                  void usage() {
                      replacement(() -> {
                          System.out.println("a");
                      }, "x");
                  }
              }
              """
          )
        );
    }

    @Test
    void argumentUsedTwiceIsFormattedAlike() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(..)",
              "replacement(r, r)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  static void replacement(Runnable r, Runnable s) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      old(() -> {
                            System.out.println("a");
                      });
                  }
              }
              """,
            """
              class Lib {
                  static void replacement(Runnable r, Runnable s) {}

                  @Deprecated
                  static void old(Runnable r) {}

                  void usage() {
                      replacement(() -> {
                          System.out.println("a");
                      }, () -> {
                          System.out.println("a");
                      });
                  }
              }
              """
          )
        );
    }

    @Test
    void instanceNameOfMethod() {
        assertThat(instanceName("com.google.common.base.Preconditions checkNotNull(java.lang.Object, java.lang.String[])"))
          .isEqualTo("Inline method calls to `Preconditions#checkNotNull(Object, String[])`");
    }

    @Test
    void instanceNameOfConstructor() {
        assertThat(instanceName("org.openrewrite.java.tree.J$MethodDeclaration <constructor>(java.util.UUID, org.openrewrite.java.tree.J$Block)"))
          .isEqualTo("Inline method calls to `new J.MethodDeclaration(UUID, J.Block)`");
    }

    @Test
    void instanceNameOfWildcardPattern() {
        assertThat(instanceName("com.example..* foo(..)"))
          .isEqualTo("Inline method calls to `com.example..*#foo(..)`");
    }

    private static String instanceName(String methodPattern) {
        return new InlineMethodCalls(methodPattern, "bar()", null, null, null).getInstanceName();
    }

    @Test
    void argumentWithSideEffectIsNotMovedBehindCall() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Marker get(String, Marker)",
              "Marker.get(name).withParent(parent)",
              null,
              null,
              null)),
          java(
            """
              class Marker {
                  final String name;
                  Marker parent;

                  Marker(String name) {
                      this.name = name;
                  }

                  static Marker get(String name) {
                      return new Marker(name);
                  }

                  @Deprecated
                  static Marker get(String name, Marker parent) {
                      return get(name).withParent(parent);
                  }

                  Marker withParent(Marker parent) {
                      this.parent = parent;
                      return this;
                  }

                  static String nextName() {
                      return "next";
                  }

                  static void usage(Marker parent) {
                      Marker.get("a", get("b"));
                      Marker.get("a", parent);
                      Marker.get(nextName(), parent);
                  }
              }
              """,
            """
              class Marker {
                  final String name;
                  Marker parent;

                  Marker(String name) {
                      this.name = name;
                  }

                  static Marker get(String name) {
                      return new Marker(name);
                  }

                  @Deprecated
                  static Marker get(String name, Marker parent) {
                      return get(name).withParent(parent);
                  }

                  Marker withParent(Marker parent) {
                      this.parent = parent;
                      return this;
                  }

                  static String nextName() {
                      return "next";
                  }

                  static void usage(Marker parent) {
                      Marker.get("a", get("b"));
                      Marker.get("a").withParent(parent);
                      Marker.get(nextName()).withParent(parent);
                  }
              }
              """
          )
        );
    }

    @Test
    void argumentsWithSideEffectsAreNotSwapped() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Lib old(int, int)",
              "this.replacement(second, first)",
              null,
              null,
              null)),
          java(
            """
              class Lib {
                  int count;

                  int next() {
                      return count++;
                  }

                  @Deprecated
                  void old(int first, int second) {
                      this.replacement(second, first);
                  }

                  void replacement(int second, int first) {
                  }

                  void usage() {
                      old(next(), next());
                      old(count, next());
                      old(next(), 1);
                      old(1, 2);
                  }
              }
              """,
            """
              class Lib {
                  int count;

                  int next() {
                      return count++;
                  }

                  @Deprecated
                  void old(int first, int second) {
                      this.replacement(second, first);
                  }

                  void replacement(int second, int first) {
                  }

                  void usage() {
                      old(next(), next());
                      old(count, next());
                      replacement(1, next());
                      replacement(2, 1);
                  }
              }
              """
          )
        );
    }

    @Test
    void anonymousClassKeepsItsBody() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "java.util.Date <constructor>(int, int, int)",
              "this(year, month, date, 0, 0)",
              null,
              null,
              null)),
          java(
            """
              import java.util.Date;

              class Test {
                  Date date = new Date(127, 0, 1) {
                      @Override
                      public String toString() {
                          return "today";
                      }
                  };
                  Date plain = new Date(127, 0, 1);
              }
              """,
            """
              import java.util.Date;

              class Test {
                  Date date = new Date(127, 0, 1, 0, 0) {
                      @Override
                      public String toString() {
                          return "today";
                      }
                  };
                  Date plain = new Date(127, 0, 1, 0, 0);
              }
              """
          )
        );
    }

    @Test
    void anonymousClassIsNotReplacedByFactoryMethod() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "java.util.HashMap <constructor>(int)",
              "HashMap.newHashMap(initialCapacity)",
              Set.of("java.util.HashMap"),
              null,
              null)),
          java(
            """
              import java.util.HashMap;

              class Test {
                  HashMap<String, String> map = new HashMap<String, String>(8) {
                      @Override
                      public String toString() {
                          return "map";
                      }
                  };
                  HashMap<String, String> plain = new HashMap<String, String>(8);
              }
              """,
            """
              import java.util.HashMap;

              class Test {
                  HashMap<String, String> map = new HashMap<String, String>(8) {
                      @Override
                      public String toString() {
                          return "map";
                      }
                  };
                  HashMap<String, String> plain = HashMap.newHashMap(8);
              }
              """
          )
        );
    }

    @Test
    void superCallIsNotReplacedByThisCall() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Id <constructor>(int)",
              "this(String.valueOf(number))",
              null,
              null,
              null)),
          java(
            """
              class Id {
                  final String id;

                  @Deprecated
                  Id(int number) {
                      this(String.valueOf(number));
                  }

                  Id(String id) {
                      this.id = id;
                  }

                  static Id one() {
                      return new Id(1);
                  }
              }

              class Named extends Id {
                  Named(int number) {
                      super(number);
                  }

                  Named(String name) {
                      super(name);
                  }
              }
              """,
            """
              class Id {
                  final String id;

                  @Deprecated
                  Id(int number) {
                      this(String.valueOf(number));
                  }

                  Id(String id) {
                      this.id = id;
                  }

                  static Id one() {
                      return new Id(String.valueOf(1));
                  }
              }

              class Named extends Id {
                  Named(int number) {
                      super(number);
                  }

                  Named(String name) {
                      super(name);
                  }
              }
              """
          )
        );
    }

    @Test
    void thisCallIsNotReplacedByFactoryMethod() {
        //language=java
        rewriteRun(
          spec -> spec.recipe(new InlineMethodCalls(
              "Id <constructor>(int)",
              "Id.of(number)",
              null,
              null,
              null)),
          java(
            """
              class Id {
                  @Deprecated
                  Id(int number) {
                  }

                  Id() {
                      this(1);
                  }

                  static Id of(int number) {
                      return null;
                  }

                  static Id one() {
                      return new Id(1);
                  }
              }
              """,
            """
              class Id {
                  @Deprecated
                  Id(int number) {
                  }

                  Id() {
                      this(1);
                  }

                  static Id of(int number) {
                      return null;
                  }

                  static Id one() {
                      return Id.of(1);
                  }
              }
              """
          )
        );
    }
}
