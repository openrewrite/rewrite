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
import org.openrewrite.Issue;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

class ChangeMethodInvocationReturnTypeTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ChangeMethodInvocationReturnType("java.lang.Integer parseInt(String)", "long"))
          // the recipe models a library whose method returns a new type, which the test's classpath doesn't have
          .recipeQualityValidation(RecipeQualityValidation.builder().parserTypedTrees(false).build());
    }

    @DocumentExample
    @Test
    void replaceVariableAssignment() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar() {
                      int one = Integer.parseInt("1");
                  }
              }
              """,
            """
              class Foo {
                  void bar() {
                      long one = Integer.parseInt("1");
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    assertThat(variable.getType()).isEqualTo(JavaType.Primitive.Long);
                    assertThat(variable.getName().getFieldType()).isEqualTo(variable.getVariableType());
                    return variable;
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void shouldOnlyChangeTargetMethodAssignments() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar() {
                      int zero = Integer.valueOf("0");
                      int one = Integer.parseInt("1");
                      int two = Integer.valueOf("2");
                  }
              }
              """,
            """
              class Foo {
                  void bar() {
                      int zero = Integer.valueOf("0");
                      long one = Integer.parseInt("1");
                      int two = Integer.valueOf("2");
                  }
              }
              """
          )
        );
    }

    @Test
    void shouldNotChangeVariableTypeWhenMatchIsNestedInInitializer() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar() {
                      int direct = Integer.parseInt("1");
                      // Integer.parseInt(...) is only an argument here, not the initializer of `s`
                      String s = String.valueOf(Integer.parseInt("2"));
                  }
              }
              """,
            """
              class Foo {
                  void bar() {
                      long direct = Integer.parseInt("1");
                      // Integer.parseInt(...) is only an argument here, not the initializer of `s`
                      String s = String.valueOf(Integer.parseInt("2"));
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceParenthesizedInitializer() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar() {
                      int one = (Integer.parseInt("1"));
                  }
              }
              """,
            """
              class Foo {
                  void bar() {
                      long one = (Integer.parseInt("1"));
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceTernaryInitializerWithMatchInBothBranches() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar(boolean flag) {
                      int one = flag ? Integer.parseInt("1") : Integer.parseInt("2");
                  }
              }
              """,
            """
              class Foo {
                  void bar(boolean flag) {
                      long one = flag ? Integer.parseInt("1") : Integer.parseInt("2");
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceTernaryInitializerWithMatchInOneBranch() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar(boolean flag) {
                      int one = flag ? (Integer.parseInt("1")) : 0;
                  }
              }
              """,
            """
              class Foo {
                  void bar(boolean flag) {
                      long one = flag ? (Integer.parseInt("1")) : 0;
                  }
              }
              """
          )
        );
    }

    @Test
    void shouldNotChangeVariableTypeWhenInitializerIsTypeCast() {
        rewriteRun(
          //language=java
          java(
            """
              class Foo {
                  void bar() {
                      int direct = Integer.parseInt("1");
                      // the cast, not the matched invocation, determines the type of `one`
                      int one = (int) Integer.parseInt("2");
                  }
              }
              """,
            """
              class Foo {
                  void bar() {
                      long direct = Integer.parseInt("1");
                      // the cast, not the matched invocation, determines the type of `one`
                      int one = (int) Integer.parseInt("2");
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceVariableAssignmentFullyQualified() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.math.BigInteger"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static Integer bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              class Foo {
                  void foo() {
                      Integer one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;

              import java.math.BigInteger;

              class Foo {
                  void foo() {
                      BigInteger one = Bar.bar();
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceVariableAssignmentWithGenericReturnType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.util.Set<java.lang.String>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  import java.util.List;
                  public class Bar {
                      public static List<String> bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              import java.util.List;
              class Foo {
                  void foo() {
                      List<String> one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;

              import java.util.Set;

              class Foo {
                  void foo() {
                      Set<java.lang.String> one = Bar.bar();
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceVariableAssignmentWithNestedGenericReturnType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.util.Map<java.lang.String, java.util.List<java.lang.Integer>>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  import java.util.List;
                  public class Bar {
                      public static List<String> bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              import java.util.List;
              class Foo {
                  void foo() {
                      List<String> one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;
              import java.util.List;
              import java.util.Map;

              class Foo {
                  void foo() {
                      Map<java.lang.String, List<java.lang.Integer>> one = Bar.bar();
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceVariableAssignmentWithDeeplyNestedGenericReturnType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.util.Map<java.lang.String, java.util.Map<java.lang.Integer, java.lang.Long>>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  import java.util.Map;
                  public class Bar {
                      public static Map<String, String> bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              import java.util.Map;
              class Foo {
                  void foo() {
                      Map<String, String> one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;
              import java.util.Map;
              class Foo {
                  void foo() {
                      Map<java.lang.String, Map<java.lang.Integer, java.lang.Long>> one = Bar.bar();
                  }
              }
              """
          )
        );
    }

    @Test
    void replaceParameterizedReturnTypeWithRaw() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.lang.Object"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  import java.util.List;
                  public class Bar {
                      public static List<String> bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              import java.util.List;
              class Foo {
                  void foo() {
                      List<String> one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;
              class Foo {
                  void foo() {
                      java.lang.Object one = Bar.bar();
                  }
              }
              """
          )
        );
    }

    @Test
    void newReturnTypeIsResolvedAgainstTheClasspath() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.util.ArrayList<java.lang.String>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  import java.util.List;
                  public class Bar {
                      public static List<String> bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              import java.util.List;
              class Foo {
                  void foo() {
                      List<String> one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;

              import java.util.ArrayList;

              class Foo {
                  void foo() {
                      ArrayList<java.lang.String> one = Bar.bar();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("one".equals(variable.getSimpleName())) {
                        JavaType.Parameterized type = (JavaType.Parameterized) variable.getType();
                        assertThat(type.getType()).isNotInstanceOf(JavaType.ShallowClass.class);
                    }
                    return super.visitVariable(variable, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void resolvesExternalRawTypeWithExternalTypeArgument() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "jakarta.validation.ConstraintViolation<org.springframework.http.ResponseEntity>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static Object bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              class Foo {
                  void foo() {
                      Object one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;
              import jakarta.validation.ConstraintViolation;
              import org.springframework.http.ResponseEntity;

              class Foo {
                  void foo() {
                      ConstraintViolation<ResponseEntity> one = Bar.bar();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("one".equals(variable.getSimpleName())) {
                        JavaType.Parameterized type = (JavaType.Parameterized) variable.getType();
                        assertThat(type.getType()).isNotInstanceOf(JavaType.ShallowClass.class);
                        assertThat(type.getTypeParameters().get(0)).isNotInstanceOf(JavaType.ShallowClass.class);
                    }
                    return super.visitVariable(variable, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"mockwebserver3.MockResponse.Builder", "mockwebserver3.MockResponse$Builder"})
    void nestedNewReturnType(String newReturnType) {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("mockwebserver3.MockResponse setResponseCode(int)", newReturnType))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package mockwebserver3;
                  public class MockResponse {
                      public MockResponse setResponseCode(int code) {
                          return this;
                      }
                      public static class Builder {
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import mockwebserver3.MockResponse;
              class Foo {
                  void foo() {
                      MockResponse response = new MockResponse().setResponseCode(200);
                  }
              }
              """,
            """
              import mockwebserver3.MockResponse;
              class Foo {
                  void foo() {
                      MockResponse.Builder response = new MockResponse().setResponseCode(200);
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("response".equals(variable.getSimpleName())) {
                        assertThat(variable.getType()).satisfies(t ->
                          assertThat(((JavaType.FullyQualified) t).getFullyQualifiedName())
                            .isEqualTo("mockwebserver3.MockResponse$Builder"));
                    }
                    return super.visitVariable(variable, p);
                }

                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                    assertThat(method.getMethodType()).satisfies(t ->
                      assertThat(((JavaType.FullyQualified) t.getReturnType()).getFullyQualifiedName())
                        .isEqualTo("mockwebserver3.MockResponse$Builder"));
                    return super.visitMethodInvocation(method, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void nestedNewReturnTypeAlreadyInPlaceIsNotChanged() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("mockwebserver3.MockResponse setResponseCode(int)", "mockwebserver3.MockResponse$Builder"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package mockwebserver3;
                  public class MockResponse {
                      public Builder setResponseCode(int code) {
                          return null;
                      }
                      public static class Builder {
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import mockwebserver3.MockResponse;
              class Foo {
                  void foo() {
                      MockResponse.Builder response = new MockResponse().setResponseCode(200);
                  }
              }
              """
          )
        );
    }

    @Test
    void twoLevelNestedNewReturnType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "bar.Outer.Middle.Inner"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static Object bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              class Foo {
                  void foo() {
                      Object one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;
              import bar.Outer;

              class Foo {
                  void foo() {
                      Outer.Middle.Inner one = Bar.bar();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("one".equals(variable.getSimpleName())) {
                        assertThat(variable.getType()).satisfies(t ->
                          assertThat(((JavaType.FullyQualified) t).getFullyQualifiedName())
                            .isEqualTo("bar.Outer$Middle$Inner"));
                    }
                    return super.visitVariable(variable, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void nestedNewReturnTypeWithTypeParameters() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "bar.Outer.Inner<java.lang.String>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static Object bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              class Foo {
                  void foo() {
                      Object one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;
              import bar.Outer;

              class Foo {
                  void foo() {
                      Outer.Inner<java.lang.String> one = Bar.bar();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("one".equals(variable.getSimpleName())) {
                        JavaType.Parameterized type = (JavaType.Parameterized) variable.getType();
                        assertThat(type.getType().getFullyQualifiedName()).isEqualTo("bar.Outer$Inner");
                        assertThat(type.getTypeParameters().get(0)).isNotInstanceOf(JavaType.ShallowClass.class);
                    }
                    return super.visitVariable(variable, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void newReturnTypeMayUseSimpleNamesForJavaLangTypeArguments() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar bar()", "java.util.List<String>"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static Object bar() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;
              class Foo {
                  void foo() {
                      Object one = Bar.bar();
                  }
              }
              """,
            """
              import bar.Bar;

              import java.util.List;

              class Foo {
                  void foo() {
                      List<String> one = Bar.bar();
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/8478")
    @Test
    void nestedNewReturnTypeInsideAnonymousClassArgument() {
        // Both the anonymous class in argument position and the member following the enclosing
        // method are load-bearing; without either one this templates cleanly.
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("okhttp3.mockwebserver.MockResponse setResponseCode(int)", "mockwebserver3.MockResponse.Builder"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package okhttp3.mockwebserver;
                  public class MockResponse {
                      public MockResponse setResponseCode(int code) {
                          return this;
                      }
                  }
                  """,
                """
                  package okhttp3.mockwebserver;
                  public class RecordedRequest {
                  }
                  """,
                """
                  package okhttp3.mockwebserver;
                  public abstract class Dispatcher {
                      public abstract MockResponse dispatch(RecordedRequest request);
                  }
                  """,
                """
                  package okhttp3.mockwebserver;
                  public class MockWebServer {
                      public void setDispatcher(Dispatcher dispatcher) {
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import okhttp3.mockwebserver.Dispatcher;
              import okhttp3.mockwebserver.MockResponse;
              import okhttp3.mockwebserver.MockWebServer;
              import okhttp3.mockwebserver.RecordedRequest;

              class Foo {
                  void foo() {
                      MockWebServer server = new MockWebServer();
                      server.setDispatcher(new Dispatcher() {
                          @Override
                          public MockResponse dispatch(RecordedRequest request) {
                              MockResponse response = new MockResponse().setResponseCode(200);
                              return response;
                          }
                      });
                  }

                  void trailing() {
                  }
              }
              """,
            """
              import okhttp3.mockwebserver.Dispatcher;
              import okhttp3.mockwebserver.MockResponse;
              import okhttp3.mockwebserver.MockWebServer;
              import okhttp3.mockwebserver.RecordedRequest;

              class Foo {
                  void foo() {
                      MockWebServer server = new MockWebServer();
                      server.setDispatcher(new Dispatcher() {
                          @Override
                          public MockResponse dispatch(RecordedRequest request) {
                              mockwebserver3.MockResponse.Builder response = new MockResponse().setResponseCode(200);
                              return response;
                          }
                      });
                  }

                  void trailing() {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<Integer>() {
                @Override
                public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                    if ("response".equals(variable.getSimpleName())) {
                        assertThat(variable.getType()).satisfies(t ->
                          assertThat(((JavaType.FullyQualified) t).getFullyQualifiedName())
                            .isEqualTo("mockwebserver3.MockResponse$Builder"));
                    }
                    return super.visitVariable(variable, p);
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void newReturnTypeOnATryWithResourcesVariable() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar reader()", "java.io.LineNumberReader"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static java.io.BufferedReader reader() {
                          return null;
                      }
                  }
                  """
              )
            ),
          //language=java
          java(
            """
              import bar.Bar;

              import java.io.BufferedReader;

              class Foo {
                  void foo() throws Exception {
                      try (BufferedReader one = Bar.reader()) {
                      }
                  }
              }
              """,
            """
              import bar.Bar;

              import java.io.LineNumberReader;

              class Foo {
                  void foo() throws Exception {
                      try (LineNumberReader one = Bar.reader()) {
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void retypesOnlyAVariableThatCannotHoldTheReturnTypeTheCallAlreadyHas() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeMethodName("java.util.logging.LogRecord getThreadID()", "getLongThreadID", null, null),
            new ChangeMethodInvocationReturnType("java.util.logging.LogRecord getLongThreadID()", "long")),
          //language=java
          java(
            """
              import java.util.logging.LogRecord;

              class Foo {
                  void foo(LogRecord record) {
                      int id = record.getThreadID();
                      Object boxed = record.getThreadID();
                      var inferred = record.getThreadID();
                  }
              }
              """,
            """
              import java.util.logging.LogRecord;

              class Foo {
                  void foo(LogRecord record) {
                      long id = record.getLongThreadID();
                      Object boxed = record.getLongThreadID();
                      var inferred = record.getLongThreadID();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepsADeclarationThatIsNotKnownToMisfitTheReturnTypeTheCallAlreadyHas() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodInvocationReturnType("bar.Bar names()", "java.util.List"))
            .parser(JavaParser.fromJavaVersion()
              //language=java
              .dependsOn(
                """
                  package bar;
                  public class Bar {
                      public static java.util.List names() {
                          return null;
                      }
                  }
                  """
              )
            )
            .typeValidationOptions(TypeValidation.builder().identifiers(false).variableDeclarations(false).build()),
          //language=java
          java(
            """
              import bar.Bar;

              import java.util.List;

              class Foo {
                  void foo() {
                      List<String> unchecked = Bar.names();

                      Missing unresolved = Bar.names();
                  }
              }
              """
          )
        );
    }

    @Test
    void instanceName() {
        assertThat(new ChangeMethodInvocationReturnType("java.lang.Integer parseInt(String)", "long").getInstanceName())
          .isEqualTo("Change method invocation return type `java.lang.Integer parseInt(String)` to `long`");
    }
}
