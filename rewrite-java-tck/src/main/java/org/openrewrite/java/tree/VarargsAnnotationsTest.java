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
package org.openrewrite.java.tree;

import org.junit.jupiter.api.Test;
import org.openrewrite.Cursor;
import org.openrewrite.Issue;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MinimumJava17;
import org.openrewrite.java.service.AnnotationService;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

/**
 * Type annotations written immediately before a varargs ellipsis, as in {@code Object @A ... args},
 * belong to {@link J.VariableDeclarations#getVarargsAnnotations()}.
 */
@Issue("https://github.com/openrewrite/rewrite/issues/3881")
class VarargsAnnotationsTest implements RewriteTest {

    @Test
    void annotationOnEllipsis() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  void m(Object @A ... args) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations args = onlyVarargsParameter(cu);
                assertThat(args.getTypeExpression()).isInstanceOf(J.Identifier.class);
                assertThat(args.getVarargsAnnotations()).singleElement()
                  .satisfies(a -> assertThat(TypeUtils.isOfClassType(a.getType(), "A")).isTrue());
                assertThat(args.getVarargs()).isEqualTo(Space.SINGLE_SPACE);
                assertThat(args.getVariables().get(0).getType()).isInstanceOf(JavaType.Array.class);
                assertThat(args).hasToString("Object @A ... args");
            })
          )
        );
    }

    @Test
    void annotationOnEllipsisWithLaterBracket() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  void m(Object @A ... args) {
                      args[0] = null;
                  }
              }
              """
          )
        );
    }

    @Test
    void annotationOnEllipsisAfterAnnotatedDimension() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              @Target(ElementType.TYPE_USE)
              @interface B {
              }

              class Test {
                  void m(Object @A [] @B ... args) {
                      args[0] = null;
                  }

                  void n(Object @A [] @A ... args) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations args = onlyVarargsParameter(cu);
                assertThat(args.getTypeExpression()).hasToString("Object @A []");
                assertThat(args.getVarargsAnnotations()).singleElement()
                  .satisfies(a -> assertThat(a.getSimpleName()).isEqualTo("B"));
            })
          )
        );
    }

    @Test
    void annotationOnEllipsisAfterSeveralDimensions() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  void m(int [] @A [ ] @A ... args) {
                  }

                  void n(int[][] @A ... args) {
                  }
              }
              """
          )
        );
    }

    @Test
    void guavaNullableVarargs() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target({ElementType.TYPE_USE, ElementType.TYPE_PARAMETER})
              @interface Nullable {
              }

              final class Strings {
                  public static String lenientFormat(
                      @Nullable String template, @Nullable Object @Nullable ... args) {
                      template = String.valueOf(template); // null -> "null"

                      if (args == null) {
                          args = new Object[] {"(Object[])null"};
                      } else {
                          for (int i = 0; i < args.length; i++) {
                              args[i] = String.valueOf(args[i]);
                          }
                      }
                      return template;
                  }
              }

              final class Preconditions {
                  public static void checkArgument(
                      boolean expression,
                      @Nullable String errorMessageTemplate,
                      @Nullable Object @Nullable ... errorMessageArgs) {
                      if (!expression) {
                          throw new IllegalArgumentException(Strings.lenientFormat(errorMessageTemplate, errorMessageArgs));
                      }
                  }

                  public static void checkState(
                      boolean expression,
                      @Nullable String errorMessageTemplate,
                      @Nullable Object @Nullable ... errorMessageArgs) {
                      if (!expression) {
                          throw new IllegalStateException(Strings.lenientFormat(errorMessageTemplate, errorMessageArgs));
                      }
                  }

                  public static <T> T checkNotNull(
                      T reference, @Nullable String errorMessageTemplate, @Nullable Object @Nullable ... errorMessageArgs) {
                      if (reference == null) {
                          throw new NullPointerException(Strings.lenientFormat(errorMessageTemplate, errorMessageArgs));
                      }
                      return reference;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<J.VariableDeclarations> varargs = varargsParameters(cu);
                assertThat(varargs).hasSize(4).allSatisfy(args -> {
                    assertThat(args.getVarargsAnnotations()).singleElement()
                      .satisfies(a -> assertThat(TypeUtils.isOfClassType(a.getType(), "Nullable")).isTrue());

                    AnnotationService service = new AnnotationService();
                    assertThat(service.getAllAnnotations(new Cursor(null, args)))
                      .extracting(J.Annotation::getSimpleName)
                      .containsExactly("Nullable", "Nullable");
                });
            })
          )
        );
    }

    @Test
    void severalAnnotationsAndComments() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              @Target(ElementType.TYPE_USE)
              @interface B {
                  int value();
              }

              class Test {
                  void m(Object /* a */ @A /* b */ @B(1)/* c */... args) {
                  }

                  void n(Object@A@B(value = 2)...args) {
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                J.VariableDeclarations args = varargsParameters(cu).get(0);
                assertThat(args.getVarargsAnnotations())
                  .extracting(J.Annotation::getSimpleName)
                  .containsExactly("A", "B");
            })
          )
        );
    }

    @Test
    void qualifiedAndParameterizedElementTypes() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;
              import java.util.List;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  void m(java.lang.Object @A ... args) {
                  }

                  void n(List<@A String> @A ... lists) {
                  }

                  void o(Object @Test.B ... args) {
                  }

                  @Target(ElementType.TYPE_USE)
                  @interface B {
                  }
              }
              """
          )
        );
    }

    @Test
    void lambdaParameter() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  interface F {
                      void apply(Object... args);
                  }

                  F f = (Object @A ... args) -> {
                      args[0] = null;
                  };
              }
              """
          )
        );
    }

    @MinimumJava17
    @Test
    void recordComponent() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              record R(String name, Object @A ... args) {
                  Object first() {
                      return args[0];
                  }
              }
              """
          )
        );
    }

    @Test
    void varargsWithoutEllipsisAnnotationsAreUnchanged() {
        rewriteRun(
          java(
            """
              import java.lang.annotation.ElementType;
              import java.lang.annotation.Target;

              @Target(ElementType.TYPE_USE)
              @interface A {
              }

              class Test {
                  void a(Object... args) {
                  }

                  void b(String[]... args) {
                  }

                  void c(@A Object... args) {
                  }

                  void d(Object @A [] ... args) {
                  }

                  void e(final @A Object ... args) {
                  }

                  void f(Object @A [] args) {
                      args[0] = null;
                  }

                  void g(@A Object @A [] args) {
                      args[0] = null;
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<J.VariableDeclarations> parameters = new ArrayList<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Integer p) {
                        parameters.add(multiVariable);
                        return multiVariable;
                    }
                }.visit(cu, 0);
                assertThat(parameters).hasSize(7).allSatisfy(v -> assertThat(v.getVarargsAnnotations()).isNull());
                assertThat(parameters.get(0).getTypeExpression()).isInstanceOf(J.Identifier.class);
                assertThat(parameters.get(1).getTypeExpression()).isInstanceOf(J.ArrayType.class);
                assertThat(parameters.subList(0, 5)).allSatisfy(v -> assertThat(v.getVarargs()).isNotNull());
                assertThat(parameters.subList(5, 7)).allSatisfy(v -> assertThat(v.getVarargs()).isNull());
            })
          )
        );
    }

    private static J.VariableDeclarations onlyVarargsParameter(J.CompilationUnit cu) {
        return varargsParameters(cu).get(0);
    }

    private static List<J.VariableDeclarations> varargsParameters(J.CompilationUnit cu) {
        List<J.VariableDeclarations> varargs = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Integer p) {
                if (multiVariable.getVarargs() != null) {
                    varargs.add(multiVariable);
                }
                return super.visitVariableDeclarations(multiVariable, p);
            }
        }.visit(cu, 0);
        return varargs;
    }
}
