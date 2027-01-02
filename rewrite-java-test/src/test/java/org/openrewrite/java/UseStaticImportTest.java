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

import org.openrewrite.java.marker.JavaSourceSet;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static java.util.Collections.emptyList;
import static org.openrewrite.java.Assertions.java;

@SuppressWarnings({"UnnecessaryCallToStringValueOf", "UnnecessaryBoxing", "RedundantTypeArguments", "rawtypes"})
class UseStaticImportTest implements RewriteTest {

    @DocumentExample
    @Test
    void junit5Assertions() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("junit-jupiter-api"))
            .recipe(new UseStaticImport("org.junit.jupiter.api.Assertions assert*(..)")),
          java(
            """
              package org.openrewrite;

              import org.junit.jupiter.api.Test;
              import org.junit.jupiter.api.Assertions;

              class SampleTest {
                  @Test
                  void sample() {
                      Assertions.assertEquals(42, 21*2);
                  }
              }
              """,
            """
              package org.openrewrite;

              import org.junit.jupiter.api.Test;

              import static org.junit.jupiter.api.Assertions.assertEquals;

              class SampleTest {
                  @Test
                  void sample() {
                      assertEquals(42, 21*2);
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceWithStaticImports() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("asserts.Assert assert*(..)")),
          java(
            """
              package asserts;

              public class Assert {
                  public static void assertTrue(boolean b) {}
                  public static void assertFalse(boolean b) {}
                  public static void assertEquals(int m, int n) {}
              }
              """
          ),
          java(
            """
              package test;

              import asserts.Assert;

              class Test {
                  void test() {
                      Assert.assertTrue(true);
                      Assert.assertEquals(1, 2);
                      Assert.assertFalse(false);
                  }
              }
              """,
            """
              package test;

              import static asserts.Assert.*;

              class Test {
                  void test() {
                      assertTrue(true);
                      assertEquals(1, 2);
                      assertFalse(false);
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3705")
    @Test
    void ignoreMethodsWithTypeParameter() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.Collections emptyList()")),
          java(
            """
              import java.util.Collections;
              import java.util.List;

              public class Reproducer {
                  public void methodWithTypeParameter() {
                      List<Object> list = Collections.<Object>emptyList();
                  }
              }
              """
          )
        );
    }

    @Test
    void sameMethodLocallyNoStaticImport() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.Collections emptyList()")),
          java(
            """
              package com.helloworld;

              import java.util.Collections;
              import java.util.List;

              public class SameMethodNameLocally {
                  public void avoidCollision() {
                      List<Object> list = Collections.emptyList();
                  }

                  private int emptyList(String canHaveDifferentArguments) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4304")
    @Test
    void sameMethodImportedNoStaticImport() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.lang.String valueOf(..)")),
          java(
            """
              package com.helloworld;

              import static java.lang.Integer.valueOf;

              public class SameMethodNameImported {
                  public void avoidCollision() {
                      String a = String.valueOf("1");
                      int b = valueOf("1");
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4304")
    @Test
    void sameMethodsNoStaticImport() {
        rewriteRun(
          spec -> spec.recipes(
            new UseStaticImport("java.lang.String valueOf(..)"),
            new UseStaticImport("java.lang.Integer valueOf(..)")),
          java(
            """
              package com.helloworld;

              public class SameMethodNames {
                  public void avoidCollision() {
                      String a = String.valueOf("1");
                      int b = Integer.valueOf("1");
                  }
              }
              """,
            """
              package com.helloworld;

              import static java.lang.String.valueOf;

              public class SameMethodNames {
                  public void avoidCollision() {
                      String a = valueOf("1");
                      int b = Integer.valueOf("1");
                  }
              }
              """
          )
        );
    }

    @Test
    void doReplaceWhenWildcard() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.Collections *()")),
          java(
            """
              import java.util.Collections;
              import java.util.List;

              class SameMethodNameLocally {
                  void avoidCollision() {
                      List<Object> list = Collections.emptyList();
                  }
              }
              """,
            """
              import java.util.List;

              import static java.util.Collections.emptyList;

              class SameMethodNameLocally {
                  void avoidCollision() {
                      List<Object> list = emptyList();
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3663")
    @Test
    void javadocLinkUnchanged() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.Collections emptyList()")),
          java(
            """
              import java.util.Collections;
              import java.util.List;

              public class WithJavadoc {
                  /**
                   * This method uses {@link Collections#emptyList()}.
                   */
                  public void mustNotChangeTheJavadocAbove() {
                      List<Object> list = Collections.emptyList();
                  }
              }
              """,
            """
              import java.util.Collections;
              import java.util.List;

              import static java.util.Collections.emptyList;

              public class WithJavadoc {
                  /**
                   * This method uses {@link Collections#emptyList()}.
                   */
                  public void mustNotChangeTheJavadocAbove() {
                      List<Object> list = emptyList();
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3661")
    @Test
    void staticCall() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.function.Predicate *(..)")),
          //language=java
          java(
            """
              import java.util.function.Predicate;
              public class Reproducer {
                  void reproduce() {
                      Predicate<Object> predicate = x -> false;
                      Predicate staticPredicate = Predicate.not(predicate);
                  }
              }
              """,
            """
              import java.util.function.Predicate;

              import static java.util.function.Predicate.not;

              public class Reproducer {
                  void reproduce() {
                      Predicate<Object> predicate = x -> false;
                      Predicate staticPredicate = not(predicate);
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3661")
    @Test
    void nonStaticCall() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.function.Predicate *(..)")),
          //language=java
          java(
            """
              import java.util.function.Predicate;
              public class Reproducer {
                  void reproduce() {
                      Predicate<Object> predicate = x -> false;
                      boolean nonStatic = predicate.test(null);
                  }
              }
              """
          )
        );
    }

    @Test
    void noStaticImportOfMethodMatchingInstanceMethod() {
        // Cannot do a static import of Arrays.toString() because it is ambiguous with Object.toString()
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java..* *(..)")),
          java(
            """
              import java.util.Arrays;

              class A {
                  String s(String[] strings) {
                      return Arrays.toString(strings);
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4776")
    @Test
    void shouldNotImportDuplicateMethod() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("test.B *(..)")),
          java(
            """
              package test;

              public class A {
                  public static void method() {}
              }
              """
          ),
          java(
            """
              package test;

              public class B {
                  public static void method() {}
              }
              """
          ),
          java(
            """
              package test;

              import static test.A.method;

              public class Test {
                  public static void test() {
                      method();
                      test.B.method();
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/5816")
    @Test
    void importAMethodNameFromOneTypeOnly() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("*..* isDigit(..)")),
          java(
            """
              package rules;
              public class Rules {
                  public static boolean isDigit(char c) {
                      return c >= '0' && c <= '9';
                  }
              }
              """,
            spec -> spec.path("rules/Rules.java")
          ),
          java(
            """
              import rules.Rules;

              class Test {
                  boolean test(char c) {
                      return Rules.isDigit(c) || Character.isDigit(c) || Rules.isDigit('1');
                  }
              }
              """,
            """
              import static rules.Rules.isDigit;

              class Test {
                  boolean test(char c) {
                      return isDigit(c) || Character.isDigit(c) || isDigit('1');
                  }
              }
              """
          )
        );
    }

    @Test
    void methodOverloads() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("junit-jupiter-api"))
            .recipes(
              new UseStaticImport("org.junit.jupiter.api.Assertions fail()"),
              new UseStaticImport("org.junit.jupiter.api.Assertions fail(String)")
            ),
          java(
            """
              import org.junit.jupiter.api.Test;
              import org.junit.jupiter.api.Assertions;

              class SampleTest {
                  @Test
                  void sample() {
                      Assertions.fail();
                      Assertions.fail("Test failed");
                  }
              }
              """,
            """
              import org.junit.jupiter.api.Test;

              import static org.junit.jupiter.api.Assertions.fail;

              class SampleTest {
                  @Test
                  void sample() {
                      fail();
                      fail("Test failed");
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6275")
    @Test
    void shouldNotRemoveUsedStaticImport() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.Collections *(..)"))
            .typeValidationOptions(TypeValidation.all().identifiers(false).methodInvocations(false)),
          java(
            """
              import java.util.Collections;
              import java.util.Set;

              class Test extends TypeNotFound {
                  void test() {
                      Set<String> set = Collections.unmodifiableSet(newHashSetFromSuperType());
                  }
              }
              """,
            """
              import java.util.Set;

              import static java.util.Collections.unmodifiableSet;

              class Test extends TypeNotFound {
                  void test() {
                      Set<String> set = unmodifiableSet(newHashSetFromSuperType());
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite-static-analysis/issues/798")
    @Test
    void shouldAddStaticImportForSamePackageMethod() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("de..* *(..)")),
          java(
            """
              package de;

              public class ClassB {
                  public static String getSomething() {
                      return "something";
                  }
              }
              """
          ),
          java(
            """
              package de;

              public class ClassA {
                  static void methodA() {
                      System.out.println(ClassB.getSomething());
                  }
              }
              """,
            """
              package de;

              import static de.ClassB.getSomething;

              public class ClassA {
                  static void methodA() {
                      System.out.println(getSomething());
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereTheDeclaringTypeCannotBeImported() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("*..* method()")),
          java(
            """
              package a;

              class Base {
                  public static void method() {}
              }
              """
          ),
          java(
            """
              package a;

              public class Sub extends Base {
              }
              """
          ),
          java(
            """
              package b;

              import a.Sub;

              class Test {
                  void test() {
                      Sub.method();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereAnImportCannotReachTheMethod() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("a..* *(..)")),
          java(
            """
              package a;
              public class Base {
                  protected static void inherited() {}
              }
              """
          ),
          java(
            """
              package a.b;
              import a.Base;
              class Test extends Base {
                  private static class Hidden {
                      static void inHidden() {}
                  }
                  static class Nested {
                      private static void hidden() {}
                      static void visible() {}
                  }
                  void test() {
                      Hidden.inHidden();
                      Nested.hidden();
                      Nested.visible();
                      Base.inherited();
                  }
              }
              """,
            """
              package a.b;
              import a.Base;

              import static a.b.Test.Nested.visible;

              class Test extends Base {
                  private static class Hidden {
                      static void inHidden() {}
                  }
                  static class Nested {
                      private static void hidden() {}
                      static void visible() {}
                  }
                  void test() {
                      Hidden.inHidden();
                      Nested.hidden();
                      visible();
                      Base.inherited();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereTheDeclaringTypeIsInTheUnnamedPackage() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("Util method()")),
          java(
            """
              class Util {
                  static void method() {}
              }
              """
          ),
          java(
            """
              class Test {
                  void test() {
                      Util.method();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereAnAnonymousClassDeclaresTheMethod() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.Collections emptyList()")),
          java(
            """
              import java.util.Collections;
              import java.util.List;

              class Test {
                  void m() {
                      Object o = new Object() {
                          List<Object> emptyList() {
                              return null;
                          }

                          List<Object> list() {
                              return Collections.emptyList();
                          }
                      };
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereAnEnumHasTheMethodWithoutDeclaringIt() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.util.concurrent.TimeUnit values()")),
          java(
            """
              import java.util.concurrent.TimeUnit;

              enum Level {
                  LOW, HIGH;

                  static int units() {
                      return TimeUnit.values().length;
                  }
              }
              """
          )
        );
    }

    @Test
    void keepReceiverThatIsEvaluated() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("a.Lib count()")),
          java(
            """
              package a;

              public class Lib {
                  public static Lib create() {
                      return new Lib();
                  }

                  public static int count() {
                      return 1;
                  }
              }
              """
          ),
          java(
            """
              import a.Lib;

              class Test {
                  Lib lib;

                  int m() {
                      return Lib.create().count() + (lib = new Lib()).count() + new Lib().count();
                  }
              }
              """
          )
        );
    }

    @Test
    void dropVariableAndQualifiedTypeName() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("a.Lib count()")),
          java("package a; public class Lib { public static int count() { return 1; } }"),
          java(
            """
              class Test {
                  int m(a.Lib lib) {
                      return lib.count() + a.Lib.count();
                  }
              }
              """,
            """
              import static a.Lib.count;

              class Test {
                  int m(a.Lib lib) {
                      return count() + count();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereTheImportWouldHideAWildcardImport() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("a.Lib count()")),
          java("package a; public class Lib { public static int count() { return 1; } }"),
          java("package a; public class Other { public static int count(int i) { return i; } }"),
          java(
            """
              import a.Lib;

              import static a.Other.*;

              class Test {
                  int n = Lib.count();
                  int o = count(3);
              }
              """
          ),
          java(
            """
              import a.Lib;

              import static a.Other.*;

              class NoOtherCall {
                  int n = Lib.count();
              }
              """,
            """
              import static a.Lib.count;
              import static a.Other.*;

              class NoOtherCall {
                  int n = count();
              }
              """
          )
        );
    }

    @Test
    void keepQualifiedWhereTheImportWouldHideAFieldOrType() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("a.Lib *()")),
          java(
            """
              package a;

              public class Lib {
                  public static int count = 9;
                  public static int count() { return 1; }
                  public static int size() { return 2; }
                  public static int kind() { return 3; }
                  public static class kind { public static int k = 4; }
              }
              """
          ),
          java(
            """
              package a;

              public class Other {
                  public static int count = 7;
                  public static int size = 8;
                  public static class kind { public static int k = 5; }
              }
              """
          ),
          java(
            """
              import a.Lib;

              import static a.Other.*;

              class Hidden {
                  int n = Lib.count() + count;
                  int o = Lib.kind() + kind.k;
              }
              """
          ),
          java(
            """
              import a.Lib;

              import static a.Other.*;

              class LibHasNoSuchField {
                  int n = Lib.size() + size;
              }
              """,
            """
              import static a.Lib.size;
              import static a.Other.*;

              class LibHasNoSuchField {
                  int n = size() + size;
              }
              """
          ),
          java(
            """
              import a.Lib;

              import static a.Other.*;

              class FieldOfItsOwn {
                  int count = 3;
                  int n = Lib.count() + count + size;
              }
              """,
            """
              import static a.Lib.count;
              import static a.Other.*;

              class FieldOfItsOwn {
                  int count = 3;
                  int n = count() + count + size;
              }
              """
          )
        );
    }

    @Test
    void keepYieldQualified() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.lang.Thread yield()")),
          java(
            """
              class Test {
                  void m() {
                      Thread.yield();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepNameOfClassInTheSameFile() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("a.Lib *()")),
          java(
            """
              package a;

              class Lib {
                  static int one() { return 1; }
              }

              class Test {
                  int n = Lib.one();
              }
              """
          )
        );
    }

    @Test
    void keepNamedImportsWhereAStarWouldClash() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.lang.StrictMath *(..)")),
          java(
            """
              import static java.lang.Math.*;

              class Test {
                  double d = StrictMath.sin(1) + StrictMath.cos(1) + StrictMath.tan(1);
                  int i = max(1, 2);
              }
              """,
            """
              import static java.lang.Math.*;
              import static java.lang.StrictMath.cos;
              import static java.lang.StrictMath.sin;
              import static java.lang.StrictMath.tan;

              class Test {
                  double d = sin(1) + cos(1) + tan(1);
                  int i = max(1, 2);
              }
              """,
            spec -> spec.markers(JavaSourceSet.build("main", emptyList()))
          )
        );
    }

    @Test
    void foldWhereNoUsedNameClashes() {
        rewriteRun(
          spec -> spec.recipe(new UseStaticImport("java.lang.StrictMath *(..)")),
          java(
            """
              import static java.util.Collections.*;

              class Test {
                  double d = StrictMath.sin(1) + StrictMath.cos(1) + StrictMath.tan(1);
                  Object o = emptyList();
              }
              """,
            """
              import static java.lang.StrictMath.*;
              import static java.util.Collections.*;

              class Test {
                  double d = sin(1) + cos(1) + tan(1);
                  Object o = emptyList();
              }
              """,
            spec -> spec.markers(JavaSourceSet.build("main", emptyList()))
          )
        );
    }
}
