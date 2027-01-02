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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.Issue;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class ReplaceConstantTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ReplaceConstant("com.google.common.base.Charsets", "UTF_8", "\"UTF_8\""));
    }

    @DocumentExample
    @Test
    void replaceConstant() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("guava")),
          java(
            """
              import com.google.common.base.Charsets;
              class Test {
                  Object o = Charsets.UTF_8;
              }
              """,
            """
              class Test {
                  Object o = "UTF_8";
              }
              """
          )
        );
    }

    @Test
    void replaceStaticallyImportedConstant() {
        rewriteRun(
          // the recipe doesn't retype the call whose argument it replaces, which then calls println(String)
          spec -> spec.recipeQualityValidation(RecipeQualityValidation.builder().parserTypedTrees(false).build())
            .parser(JavaParser.fromJavaVersion().classpath("guava")),
          java(
            """
              import static com.google.common.base.Charsets.UTF_8;
              class Test {
                  Object o = UTF_8;
                  void foo() {
                      System.out.println(UTF_8);
                  }
              }
              """,
            """
              class Test {
                  Object o = "UTF_8";
                  void foo() {
                      System.out.println("UTF_8");
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceConstantStaticallyImportedThroughSubtype() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("example.Settings", "KEY", "\"key\""))
            .parser(JavaParser.fromJavaVersion().dependsOn(
              """
                package example;
                public interface Settings {
                    String KEY = "key";
                }
                """,
              """
                package example;
                public class Environment implements Settings {}
                """
            )),
          java(
            """
              import static example.Environment.KEY;
              class Test {
                  Object o = KEY;
              }
              """,
            """
              class Test {
                  Object o = "key";
              }
              """
          )
        );
    }

    @Test
    void keepReceiverThatIsEvaluated() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("a.Lib", "MAX", "5")),
          java("package a; public class Lib { public static final int MAX = 5; }"),
          java(
            """
              import a.Lib;

              class Test {
                  int calls;
                  Lib lib;
                  Lib next(int i) {
                      calls++;
                      return lib;
                  }
                  int first = next(Lib.MAX).MAX;
                  int second = lib.MAX;
                  int third = a.Lib.MAX;
              }
              """,
            """
              import a.Lib;

              class Test {
                  int calls;
                  Lib lib;
                  Lib next(int i) {
                      calls++;
                      return lib;
                  }
                  int first = next(5).MAX;
                  int second = 5;
                  int third = 5;
              }
              """
          )
        );
    }

    @Test
    void replaceConstantInLambda() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("guava")),
          java(
            """
              import java.util.function.Supplier;
              import static com.google.common.base.Charsets.UTF_8;

              class Test {
                  void run(Supplier<Object> supplier) {
                  }

                  void method() {
                      run(() -> UTF_8);
                  }
              }
              """,
            """
              import java.util.function.Supplier;

              class Test {
                  void run(Supplier<Object> supplier) {
                  }

                  void method() {
                      run(() -> "UTF_8");
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1752")
    @Test
    void doesNotChangeOriginalVariableDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("com.constant.B", "VAR", "\"newValue\"")),
          java(
            """
              package com.constant;
              public class B {
                  public static final String VAR = "default";
                  void method() {
                      String VAR = "";
                  }
              }
              """
          ),
          java(
            """
              package com.abc;
              import com.constant.B;
              class A {
                  String v = B.VAR;
                  private String method() {
                      return B.VAR;
                  }
              }
              """,
            """
              package com.abc;
              class A {
                  String v = "newValue";
                  private String method() {
                      return "newValue";
                  }
              }
              """
          )
        );
    }

    @Test
    void instanceName() {
        assertThat(new ReplaceConstant(
          "org.testcontainers.containers.localstack.LocalStackContainer$Service", "EC2", "\"ec2\"").getInstanceName())
          .isEqualTo("Replace `LocalStackContainer.Service.EC2` with `\"ec2\"`");
        assertThat(new ReplaceConstant(null, null, null).getInstanceName())
          .isEqualTo("Replace constant with literal value");
    }

    @Test
    void replaceStaticallyImportedConstantInLocalVariable() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("guava")),
          java(
            """
              import static com.google.common.base.Charsets.UTF_8;
              class Test {
                  void foo() {
                      Object o = UTF_8;
                  }
              }
              """,
            """
              class Test {
                  void foo() {
                      Object o = "UTF_8";
                  }
              }
              """
          )
        );
    }

    @Test
    void keepLocalVariableNamedLikeConstant() {
        rewriteRun(
          spec -> spec.parser(JavaParser.fromJavaVersion().classpath("guava")),
          java(
            """
              import static com.google.common.base.Charsets.UTF_8;
              class Test {
                  void foo() {
                      Object UTF_8 = "local";
                      Object o = UTF_8;
                  }

                  void bar() {
                      Object p = UTF_8;
                  }
              }
              """,
            """
              class Test {
                  void foo() {
                      Object UTF_8 = "local";
                      Object o = UTF_8;
                  }

                  void bar() {
                      Object p = "UTF_8";
                  }
              }
              """
          )
        );
    }

    @CsvSource(textBlock = """
      long,   5,          5L
      long,   -5,         -5L
      long,   5L,         5L
      long,   0xFFFFFFFF, (long) 0xFFFFFFFF
      short,  5,          (short) 5
      char,   65,         (char) 65
      double, 5,          (double) 5
      float,  1.5,        (float) 1.5
      int,    5,          5
      """)
    @ParameterizedTest
    void literalOfTheConstantsType(String type, String literal, String replacement) {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("a.Lib", "MAX", literal)),
          java("package a; public class Lib { public static final %s MAX = %s; }".formatted(type, replacement)),
          java(
            """
              import a.Lib;

              class Test {
                  String s = String.valueOf(Lib.MAX);
              }
              """,
            """
              class Test {
                  String s = String.valueOf(%s);
              }
              """.formatted(replacement)
          )
        );
    }

    @Test
    void negativeLiteralAfterMinus() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceConstant("a.Lib", "MIN", "-5")),
          java("package a; public class Lib { public static final int MIN = -5; }"),
          java(
            """
              import a.Lib;

              class Test {
                  int a = 1-Lib.MIN;
                  int b = 1 - Lib.MIN;
                  int c = -Lib.MIN;
                  int d = Lib.MIN-1;
                  int e = 1-Lib.MIN*2;
                  int f = 1-Lib.MIN%3*2;
                  int g = 1 -Lib.MIN*2;
                  int h = 1- Lib.MIN*2;
                  int i = 1-2*Lib.MIN;
                  boolean j = -Lib.MIN*2 > 1;
              }
              """,
            """
              class Test {
                  int a = 1-(-5);
                  int b = 1 - -5;
                  int c = -(-5);
                  int d = -5-1;
                  int e = 1-(-5)*2;
                  int f = 1-(-5)%3*2;
                  int g = 1 -(-5)*2;
                  int h = 1- -5*2;
                  int i = 1-2*-5;
                  boolean j = -(-5)*2 > 1;
              }
              """
          )
        );
    }
}
