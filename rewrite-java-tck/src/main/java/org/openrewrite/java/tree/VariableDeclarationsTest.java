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
package org.openrewrite.java.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Issue;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MinimumJava11;
import org.openrewrite.java.MinimumJava17;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;

@SuppressWarnings("UnnecessaryLocalVariable")
class VariableDeclarationsTest implements RewriteTest {

    @Test
    void generic() {
        rewriteRun(
          java(
            """
              import java.util.Collections;
              import java.util.ArrayList;

              class Test {
                  void test() {
                      ArrayList<String> categories = new ArrayList<>();
                      Collections.sort(categories);
                  }
              }
              """
          )
        );
    }

    @Test
    void fieldDefinition() {
        rewriteRun(
          java(
            """
              class Test {
                  public String a = "";
              }
              """
          )
        );
    }

    @MinimumJava11
    @Test
    void finalVar() {
        rewriteRun(
          java(
            """
              class Test {
                  void test() {
                      final var a = "";
                  }
              }
              """
          )
        );
    }

    @Test
    void localVariableDefinition() {
        rewriteRun(
          java(
            """
              class Test {
                  String a = "";
              }
              """
          )
        );
    }

    @Test
    void fieldWithNoInitializer() {
        rewriteRun(
          java(
            """
              class Test {
                  public String a;
              }
              """
          )
        );
    }

    @SuppressWarnings("CStyleArrayDeclaration")
    @Test
    void arrayVariables() {
        rewriteRun(
          java(
            """
               class Test {
                  int n [ ];
                  String s [ ] [ ];
                  int [ ] n2;
                  String [ ] [ ] s2;
              }
              """
          )
        );
    }

    @Test
    void multipleDeclarationOneAssignment() {
        rewriteRun(
          java(
            """
              class Test {
                  void test() {
                      int i , j = 0;
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("CStyleArrayDeclaration")
    @Test
    void multipleDeclaration() {
        rewriteRun(
          java(
            """
              class Test {
                  void test() {
                      Integer[] m = { 0 }, n[] = { { 0 } };
                  }
              }
              """
          )
        );
    }

    /**
     * The JDK does NOT preserve the order of modifiers in its AST representation
     */
    @Test
    void modifierOrdering() {
        rewriteRun(
          java(
            """
              class Test {
                  public /* static */ final static Integer n = 0;
              }
              """
          )
        );
    }

    @Test
    void primitiveClassType() {
        rewriteRun(
          java(
            """
              class Test {
                  public String fred;
                  public Class<?> a = boolean.class;
              }
              """
          )
        );
    }

    @Test
    void voidClassType() {
        rewriteRun(
          java(
            """
              @interface Test {
                  Class<?> interfaceClass() default void.class;
              }
              """
          )
        );
    }

    @MinimumJava17
    @Test
    void implicitlyDeclaredLocalVariable() {
        rewriteRun(
          java(
            """
              class Test {
                  void test() {
                      var a = "";
                      var/* comment */b = "";
                      /*comment*/var c = "";
                      var     d = "";
                      long /* yep */ i /* comments */, /*everywhere*/ j;
                  }
              }
              """
          )
        );
    }

    @MinimumJava17
    @Test
    void string() {
        rewriteRun(
          java(
            """
              public class Test {
                  static {
                      var a = "";
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Object o) {
                    assertThat(requireNonNull(multiVariable.getTypeAsFullyQualified()).getFullyQualifiedName())
                      .isEqualTo("java.lang.String");
                    return multiVariable;
                }
            }.visit(cu, 0))
          )
        );
    }

    @MinimumJava17
    @Test
    void typeOnVarKeyword() {
        rewriteRun(
          java(
            """
              import java.util.Date;
              public class Test {
                  static {
                      var a = new Date();
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> new JavaIsoVisitor<>() {
                @Override
                public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Object o) {
                    TypeTree typeExpression = multiVariable.getTypeExpression();
                    assertThat(typeExpression).isNotNull();
                    assertThat(typeExpression.getMarkers().findFirst(JavaVarKeyword.class)).isPresent();
                    assertThat(requireNonNull(TypeUtils.asFullyQualified(typeExpression.getType()))
                      .getFullyQualifiedName()).isEqualTo("java.util.Date");
                    return multiVariable;
                }
            }.visit(cu, 0))
          )
        );
    }

    @MinimumJava11
    @Test
    void unknownVar() {
        rewriteRun(
          spec -> spec.typeValidationOptions(TypeValidation.all().identifiers(false).methodDeclarations(false)),
          java(
            """
              class Test {
                  void test(Unknown b) {
                      final var a = b;
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/pull/6372")
    @MinimumJava11
    @ParameterizedTest
    @ValueSource(strings = {
      "(var j)",
      "(Object j)",
      "j",
      "(j)",
      "vari",
      "(vari)",
      "var",
      "  var  ",
      "(var)",
      "(  var  )",
      "(var var)",
      "(  var var  )",
      "(  @Deprecated  var var  )",
      "(Object var)",
      "(  Object var  )"
    })
    void lambdaParameterVariableDeclarations(String variableDeclaration) {
        rewriteRun(
          java(
            format(
              """
                import java.util.function.Consumer;

                class Foo {
                    void main() {
                        Consumer<Object> i = %s -> {};
                    }
                }
                """,
              variableDeclaration)
          )
        );
    }

    @MinimumJava11
    @ParameterizedTest
    @ValueSource(strings = {
      "i, j",
      "i, var",
      "  i  , var  ",
      "var, i",
      "  var  , i  ",
      "var i, var j",
      "  var i  , var j  ",
      "var i, var var",
      "  var i  , var var  ",
      "var var, var i",
      "  var var  , var i  "
    })
    void multiLambdaParametersVariableDeclarations(String variableDeclarations) {
        rewriteRun(
          java(
            format(
              """
                import java.util.function.BiFunction;

                class Foo {
                    void main() {
                        BiFunction<Object, Object, Object> f = (%s) -> null;
                    }
                }
                """,
              variableDeclarations)
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6577")
    @Test
    void finalModifierWithNewlineBeforeType() {
        rewriteRun(
          java(
            """
              class Test {
                  void method(final
                              String param) {
                  }
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6577")
    @Test
    void finalModifierWithCRLFBeforeType() {
        rewriteRun(
          java(
            "class Test {\r\n" +
            "    void method(final\r\n" +
            "                String param) {\r\n" +
            "    }\r\n" +
            "}"
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6577")
    @Test
    void multipleModifiersWithNewline() {
        rewriteRun(
          java(
            """
              class Test {
                  public static final
                  String field = "";
              }
              """
          )
        );
    }

    @Test
    void sameNamedLocalsInSiblingScopesKeepOwnFlagsAndAnnotations() {
        rewriteRun(
          java(
            """
              import java.util.function.Consumer;

              class Test {
                  void test(boolean b) {
                      if (b) {
                          @Deprecated final int x = 1;
                      } else {
                          int x = 2;
                          x++;
                      }
                      Consumer<String> c1 = (final String v) -> {};
                      Consumer<String> c2 = v -> v = "";
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<JavaType.Variable> types = new ArrayList<>();
                new JavaIsoVisitor<List<JavaType.Variable>>() {
                    @Override
                    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, List<JavaType.Variable> acc) {
                        if (variable.getSimpleName().equals("x") || variable.getSimpleName().equals("v")) {
                            acc.add(requireNonNull(variable.getVariableType()));
                        }
                        return super.visitVariable(variable, acc);
                    }
                }.visit(cu, types);

                assertThat(types).hasSize(4);
                JavaType.Variable finalX = types.get(0);
                JavaType.Variable plainX = types.get(1);
                assertThat(finalX.hasFlags(Flag.Final)).isTrue();
                assertThat(finalX.getAnnotations()).hasSize(1);
                assertThat(plainX.hasFlags(Flag.Final)).isFalse();
                assertThat(plainX.getAnnotations()).isEmpty();
                assertThat(types.get(2).hasFlags(Flag.Final)).isTrue();
                assertThat(types.get(3).hasFlags(Flag.Final)).isFalse();
            })
          )
        );
    }

    @Test
    void modifiersWithTurkishDefaultLocale() {
        Locale defaultLocale = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr-TR"));
        try {
            rewriteRun(
              java(
                """
                  class Test {
                      private static final int A = 1;
                  }
                  """
              )
            );
        } finally {
            Locale.setDefault(defaultLocale);
        }
    }
}
