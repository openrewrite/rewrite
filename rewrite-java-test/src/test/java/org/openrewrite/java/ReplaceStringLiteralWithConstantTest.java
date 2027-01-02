/*
 * Copyright 2023 the original author or authors.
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

import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.Flag;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class ReplaceStringLiteralWithConstantTest implements RewriteTest {

    public static String EXAMPLE_STRING_CONSTANT = "Hello World!";
    public static String EXAMPLE_STRING_FQN = ReplaceStringLiteralWithConstantTest.class.getName() + ".EXAMPLE_STRING_CONSTANT";

    public interface Constants {
        String INHERITED_CONSTANT = "Inherited";
    }

    public static class ConstantsHolder implements Constants {
    }

    @Override
    public void defaults(RecipeSpec spec) {
        spec
          .parser(JavaParser.fromJavaVersion()
            .logCompilationWarningsAndErrors(true));
    }

    @DocumentExample
    @Test
    void shouldNotAddImportWhenUnnecessary() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(EXAMPLE_STRING_CONSTANT, EXAMPLE_STRING_FQN)),
          java(
            """
              package org.openrewrite.java;

              class Test {
                  Object o = "Hello World!";
              }
              """,
            """
              package org.openrewrite.java;

              class Test {
                  Object o = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
              }
              """
          )
        );
    }

    @Test
    void attributesInheritedConstantOfNestedClassAsDeclared() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(null,
            ReplaceStringLiteralWithConstantTest.class.getName() + ".ConstantsHolder.INHERITED_CONSTANT")),
          java(
            """
              package org.openrewrite.java;

              class Test {
                  Object o = "Inherited";
              }
              """,
            """
              package org.openrewrite.java;

              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest.ConstantsHolder;

              class Test {
                  Object o = ConstantsHolder.INHERITED_CONSTANT;
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.FieldAccess visitFieldAccess(J.FieldAccess fieldAccess, Integer p) {
                    if ("INHERITED_CONSTANT".equals(fieldAccess.getSimpleName())) {
                        JavaType.Variable field = fieldAccess.getName().getFieldType();
                        assertThat(field).isNotNull();
                        assertThat(((JavaType.FullyQualified) field.getOwner()).getFullyQualifiedName())
                          .isEqualTo(Constants.class.getName());
                        assertThat(field.getFlags()).contains(Flag.Public, Flag.Static, Flag.Final);
                        assertThat(TypeUtils.asFullyQualified(fieldAccess.getTarget().getType()).getFullyQualifiedName())
                          .isEqualTo(ConstantsHolder.class.getName());
                    }
                    return super.visitFieldAccess(fieldAccess, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void doNothingIfStringLiteralNotFound() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(EXAMPLE_STRING_CONSTANT, EXAMPLE_STRING_FQN)),
          java(
            """
              package org.openrewrite.java;

              class Test {
                  String s = "FooBar";
              }
              """
          )
        );
    }

    @Test
    void doNotReplaceDefinition() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(EXAMPLE_STRING_CONSTANT, EXAMPLE_STRING_FQN)),
          java(
            """
              package org.openrewrite.java;

              class ReplaceStringLiteralWithConstantTest {
                  static final String EXAMPLE_STRING_CONSTANT = "Hello World!";
              }
              """
          ));
    }

    @Test
    void replaceStringLiteralWithConstant() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(EXAMPLE_STRING_CONSTANT, EXAMPLE_STRING_FQN)),
          java(
            """
              class Test {
                  Object o = "Hello World!";
              }
              """,
            """
              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest;

              class Test {
                  Object o = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
              }
              """
          )
        );
    }

    @Test
    void replaceLiteralWithUserDefinedConstant() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant("newValue", EXAMPLE_STRING_FQN)),
          java(
            """
              package com.abc;

              class A {
                  String v = "newValue";
                  private String method() {
                      return "newValue";
                  }
              }
              """,
            """
              package com.abc;

              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest;

              class A {
                  String v = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
                  private String method() {
                      return ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceStringLiteralWithConstantValueWhenLiteralValueIsNotConfigured() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(null, EXAMPLE_STRING_FQN)),
          java(
            """
              class Test {
                  Object o = "Hello World!";
              }
              """,
            """
              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest;

              class Test {
                  Object o = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
              }
              """
          )
        );
    }

    @Test
    void replaceWhitespaceStringLiteralWhenLiteralValueIsConfiguredWhitespace() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(" ", EXAMPLE_STRING_FQN)),
          java(
            """
              class Test {
                  Object o = " ";
              }
              """,
            """
              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest;

              class Test {
                  Object o = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
              }
              """
          )
        );
    }

    @Test
    void replaceStringLiteralWithConstantValueWhenLiteralValueIsNotConfiguredYaml() {
        rewriteRun(
          spec -> spec.recipeFromYaml("""
              type: specs.openrewrite.org/v1beta/recipe
              name: org.openrewrite.ReplaceStringLiteralWithConstantList
              description: Replace string literals with constants.
              recipeList:
                  - org.openrewrite.java.ReplaceStringLiteralWithConstant:
                      fullyQualifiedConstantName: %s
              """.formatted(EXAMPLE_STRING_FQN),
            "org.openrewrite.ReplaceStringLiteralWithConstantList"),
          java(
            """
              class Test {
                  Object o = "Hello World!";
              }
              """,
            """
              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest;

              class Test {
                  Object o = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
              }
              """
          )
        );
    }

    @Test
    void replaceStringLiteralWithConstantValueWhenLiteralValueIsConfiguredYaml() {
        rewriteRun(
          spec -> spec.recipeFromYaml("""
              type: specs.openrewrite.org/v1beta/recipe
              name: org.openrewrite.ReplaceStringLiteralWithConstantList
              description: Replace string literals with constants.
              recipeList:
                  - org.openrewrite.java.ReplaceStringLiteralWithConstant:
                      literalValue: %s
                      fullyQualifiedConstantName: %s
              """.formatted("Hello Darkness!", EXAMPLE_STRING_FQN),
            "org.openrewrite.ReplaceStringLiteralWithConstantList"),
          java(
            """
              class Test {
                  Object o = "Hello Darkness!";
              }
              """,
            """
              import org.openrewrite.java.ReplaceStringLiteralWithConstantTest;

              class Test {
                  Object o = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT;
              }
              """
          )
        );
    }

    @Test
    void missingFieldNoError() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new JavaVisitor<>() {
              @Override
              public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                  // Circumvent validation to match use in rewrite-spring's ReplaceStringLiteralsWithMediaTypeConstants
                  doAfterVisit(new ReplaceStringLiteralWithConstant(null, EXAMPLE_STRING_FQN + "_xyz").getVisitor());
                  return super.visit(tree, ctx);
              }
          })),
          java(
            """
              package org.openrewrite.java;

              class Test {
                  Object o = "Hello World!";
              }
              """
          )
        );
    }

    @Test
    void switchCase() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(EXAMPLE_STRING_CONSTANT, EXAMPLE_STRING_FQN)),
          java(
            """
              package org.openrewrite.java;

              /** @noinspection ALL*/
              class Test {
                  void foo(String bar) {
                      int i = 0;
                      switch (bar) {
                          case "Hello World!":
                              i = 1;
                              break;
                          default:
                              i = 2;
                              break;
                      }
                  }
              }
              """,
            """
              package org.openrewrite.java;

              /** @noinspection ALL*/
              class Test {
                  void foo(String bar) {
                      int i = 0;
                      switch (bar) {
                          case ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT:
                              i = 1;
                              break;
                          default:
                              i = 2;
                              break;
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceAnnotationValue() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant(EXAMPLE_STRING_CONSTANT, EXAMPLE_STRING_FQN)),
          java(
            """
              package org.openrewrite.java;

              @interface Foo {
                  String bar();
                  String baz();
              }
              """
          ),
          java(
            """
              package org.openrewrite.java;

              class Test {
                  @Foo(bar = "Goodbye World!", baz = "Hello World!")
                  void foo(String bar) {
                  }
              }
              """,
            """
              package org.openrewrite.java;

              class Test {
                  @Foo(bar = "Goodbye World!", baz = ReplaceStringLiteralWithConstantTest.EXAMPLE_STRING_CONSTANT)
                  void foo(String bar) {
                  }
              }
              """
          )
        );
    }

    @Test
    void literalRightAfterAKeyword() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant("x", "p.K.V")),
          //language=java
          java(
            """
              package p;
              public class K {
                  public static final String V = "x";
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              class Test {
                  String m(String s) {
                      switch (s) {
                          case"x":
                              return"x";
                          case "y","x y":
                              return("x");
                          default:
                              return switch (s) {
                                  case "z": yield"x";
                                  default: yield "x";
                              };
                      }
                  }
              }
              """,
            """
              package p;
              class Test {
                  String m(String s) {
                      switch (s) {
                          case K.V:
                              return K.V;
                          case "y","x y":
                              return(K.V);
                          default:
                              return switch (s) {
                                  case "z": yield K.V;
                                  default: yield K.V;
                              };
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void literalRightAfterReturn() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant("x", "p.K.V")),
          //language=java
          java(
            """
              package p;
              public class K {
                  public static final String V = "x";
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              class Test {
                  static String m() {
                      return"x";
                  }
              }
              """,
            """
              package p;
              class Test {
                  static String m() {
                      return K.V;
                  }
              }
              """
          )
        );
    }

    @Test
    void constantOfTheSamePackageWhoseNameIsHidden() {
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant("x", "p.K.V")),
          //language=java
          java(
            """
              package p;
              public class K {
                  public static final String V = "x";
              }
              """
          ),
          //language=java
          java(
            """
              package q;
              public class K {
                  public static final String V = "other";
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              class Plain {
                  String s = "x";
              }
              """,
            """
              package p;
              class Plain {
                  String s = K.V;
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              class Nested {
                  String s = "x";
                  static class K {
                      static final String V = "other";
                  }
              }
              """,
            """
              package p;
              class Nested {
                  String s = p.K.V;
                  static class K {
                      static final String V = "other";
                  }
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              class Variable {
                  String m(q.K K) {
                      return "x";
                  }
              }
              """,
            """
              package p;
              class Variable {
                  String m(q.K K) {
                      return p.K.V;
                  }
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              class TypeParameter<K> {
                  String s = "x";
              }
              """,
            """
              package p;
              class TypeParameter<K> {
                  String s = p.K.V;
              }
              """
          ),
          //language=java
          java(
            """
              package p;
              import q.K;
              class Imported {
                  K k;
                  String s = "x";
              }
              """,
            """
              package p;
              import q.K;
              class Imported {
                  K k;
                  String s = p.K.V;
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "return\"x\"+s;",
      "return\"x\".concat(s);",
      "return\"x\".isEmpty()?s:null;",
      "assert\"x\".equals(s);return s;",
      "if(s==null)return s;else\"x\".trim();return s;",
      "do\"x\".trim();while(s==null);return s;",
      "return switch(s){case\"x\"+\"y\"->s;default->s;};"
    })
    void literalStartsWhatFollowsAKeyword(String body) {
        constantInBody(body, body.replaceFirst("\"x\"", " K.V"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "boolean b=\"x\"instanceof String;return s;",
      "boolean b=(Object)\"x\"instanceof String;return s;",
      "boolean b=s+\"x\"instanceof String;return s;"
    })
    void literalRightBeforeInstanceof(String body) {
        constantInBody(body, body.replaceFirst("\"x\"", "K.V "));
    }

    @Test
    @EnabledForJreRange(min = JRE.JAVA_21)
    void literalStartsAGuard() {
        constantInBody(
          "return switch((Object)s){case String t when\"x\".equals(t)->t;default->s;};",
          "return switch((Object)s){case String t when K.V.equals(t)->t;default->s;};");
    }

    private void constantInBody(String before, String after) {
        String test = """
          package p;
          class Test {
              String m(String s) {
                  %s
              }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new ReplaceStringLiteralWithConstant("x", "p.K.V")),
          //language=java
          java(
            """
              package p;
              public class K {
                  public static final String V = "x";
              }
              """
          ),
          java(test.formatted(before), test.formatted(after))
        );
    }
}
