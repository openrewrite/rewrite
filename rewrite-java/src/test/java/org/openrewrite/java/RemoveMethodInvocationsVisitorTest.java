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

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.Recipe;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings({"ResultOfMethodCallIgnored", "CodeBlock2Expr", "RedundantThrows", "Convert2MethodRef", "EmptyTryBlock", "CatchMayIgnoreException", "EmptyFinallyBlock", "StringBufferReplaceableByString", "UnnecessaryLocalVariable"})
class RemoveMethodInvocationsVisitorTest implements RewriteTest {

    @DocumentExample
    @Test
    void removeFromEnd() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder toString()"))
          ,
          //language=java
          java(
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.append("Hello")
                          .append(" ")
                          .append("World")
                          .reverse()
                          .append(" ")
                          .reverse()
                          .append("Yeah")
                          .toString();
                  }
              }
              """,
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.append("Hello")
                          .append(" ")
                          .append("World")
                          .reverse()
                          .append(" ")
                          .reverse()
                          .append("Yeah");
                  }
              }
              """
          )
        );
    }

    private Recipe createRemoveMethodsRecipe(String... methods) {
        return toRecipe(() -> new RemoveMethodInvocationsVisitor(List.of(methods)));
    }

    @Test
    void removeMultipleMethodsFromEnd() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder toString()", "java.lang.StringBuilder append(java.lang.String)")),
          //language=java
          java(
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.append("Hello")
                          .append(" ")
                          .append("World")
                          .reverse()
                          .append(" ")
                          .reverse()
                          .append("Yeah")
                          .toString();
                  }
              }
              """,
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.reverse()
                          .reverse();
                  }
              }
              """
          )
        );
    }

    @Test
    void removeFromMiddle() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder reverse()")),
          //language=java
          java(
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.append("Hello")
                          .append(" ")
                          .append("World")
                          .reverse()
                          .append(" ")
                          .reverse()
                          .append("Yeah")
                          .toString();
                  }
              }
              """,
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.append("Hello")
                          .append(" ")
                          .append("World")
                          .append(" ")
                          .append("Yeah")
                          .toString();
                  }
              }
              """
          )
        );
    }

    @Test
    void removeEntireStatement() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          //language=java
          java(
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      sb.append("Hello");
                  }
              }
              """,
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                  }
              }
              """
          )
        );
    }

    @Test
    void removeWithoutSelect() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("Test foo()")),
          //language=java
          java(
            """
              public class Test {
                  void foo() {}
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      foo();
                  }
              }
              """,
            """
              public class Test {
                  void foo() {}
                  void method() {
                      StringBuilder sb = new StringBuilder();
                  }
              }
              """
          )
        );
    }

    @Test
    void removeFromWithinArguments() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          //language=java
          java(
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      StringBuilder sb2 = new StringBuilder();
                      sb.append(1)
                          .append(((java.util.function.Supplier<Character>) () -> sb2
                              .append("foo")
                              .append('b')
                              .toString()
                              .charAt(0)))
                          .append(2)
                          .toString();
                  }
              }
              """,
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      StringBuilder sb2 = new StringBuilder();
                      sb.append(1)
                          .append(((java.util.function.Supplier<Character>) () -> sb2
                              .append('b')
                              .toString()
                              .charAt(0)))
                          .append(2)
                          .toString();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepSelectForAssignment() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          //language=java
          java(
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      StringBuilder sb2 = sb.append("foo");
                      sb2.append("bar");
                      sb2.reverse();
                  }
              }
              """,
            """
              public class Test {
                  void method() {
                      StringBuilder sb = new StringBuilder();
                      StringBuilder sb2 = sb;
                      sb2.reverse();
                  }
              }
              """
          )
        );
    }

    @Test
    void chainedCallsAsParameter() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              class Test {
                  void method() {
                      print(new StringBuilder()
                          .append("Hello")
                          .append(" ")
                          .append("World")
                          .reverse()
                          .append(" ")
                          .reverse()
                          .append("Yeah")
                          .toString());
                  }
                  void print(String str) {}
              }
              """,
            """
              class Test {
                  void method() {
                      print(new StringBuilder()
                          .reverse()
                          .reverse()
                          .toString());
                  }
                  void print(String str) {}
              }
              """
          )
        );
    }

    @Test
    void removeFromLambda() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.List;

              public class Test {
                  void method(List<String> names) {
                      names.forEach(name -> new StringBuilder()
                          .append("hello")
                          .append(" ")
                          .append(name)
                          .reverse()
                          .toString());
                  }
              }
              """,
            """
              import java.util.List;

              public class Test {
                  void method(List<String> names) {
                      names.forEach(name -> new StringBuilder()
                          .reverse()
                          .toString());
                  }
              }
              """
          )
        );
    }

    @Test
    void complexCase() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.List;
              import java.util.function.Consumer;

              public class Test {
                  void method(List<String> names) {
                      this.consume(s -> names.forEach(name -> {
                                  new StringBuilder()
                                      .append("hello")
                                      .append(" ")
                                      .append(name)
                                      .reverse()
                                      .toString();
                              }
                          )
                      ).toString();
                  }
                  StringBuilder consume(Consumer<String> consumer) {return new StringBuilder();}
              }
              """,
            """
              import java.util.List;
              import java.util.function.Consumer;

              public class Test {
                  void method(List<String> names) {
                      this.consume(s -> names.forEach(name -> {
                                  new StringBuilder()
                                      .reverse()
                                      .toString();
                              }
                          )
                      ).toString();
                  }
                  StringBuilder consume(Consumer<String> consumer) {return new StringBuilder();}
              }
              """
          )
        );
    }

    @Test
    void returnEmptyLambdaBody() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.function.Consumer;

              public class Test {
                  public void method() throws Exception {
                      this.customize(sb -> sb
                          .append("Hello")
                      );
                  }

                  public void customize(Consumer<StringBuilder> securityContextCustomizer) {
                  }
              }
              """,
            """
              import java.util.function.Consumer;

              public class Test {
                  public void method() throws Exception {
                      this.customize(sb -> {}
                      );
                  }

                  public void customize(Consumer<StringBuilder> securityContextCustomizer) {
                  }
              }
              """
          )
        );
    }

    @Test
    void keepEnclosingCallWhenBlockLambdaBecomesEmpty() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.List;

              public class Test {
                  void method(List<String> names, StringBuilder sb) {
                      names.forEach(name -> {
                          sb.append(name);
                      });
                  }
              }
              """,
            """
              import java.util.List;

              public class Test {
                  void method(List<String> names, StringBuilder sb) {
                      names.forEach(name -> {
                      });
                  }
              }
              """
          )
        );
    }

    @Test
    void keepEnclosingCallWhenExpressionLambdaBecomesEmpty() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.concurrent.ExecutorService;

              public class Test {
                  void method(ExecutorService executor, StringBuilder sb) {
                      executor.execute(() -> sb.append("x"));
                  }
              }
              """,
            """
              import java.util.concurrent.ExecutorService;

              public class Test {
                  void method(ExecutorService executor, StringBuilder sb) {
                      executor.execute(() -> {});
                  }
              }
              """
          )
        );
    }

    @Test
    void emptyExpressionLambdaWithVoidBody() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.List clear()")),
          // language=java
          java(
            """
              import java.util.List;
              import java.util.function.Consumer;

              public class Test {
                  Consumer<List<String>> c = list -> list.clear();
              }
              """,
            """
              import java.util.List;
              import java.util.function.Consumer;

              public class Test {
                  Consumer<List<String>> c = list -> {};
              }
              """
          )
        );
    }

    @Test
    void keepExpressionLambdaWithValueBody() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.List add(java.lang.Object)")),
          // language=java
          java(
            """
              import java.util.List;
              import java.util.function.Predicate;

              public class Test {
                  Predicate<List<Object>> p = list -> list.add("x");
              }
              """
          )
        );
    }

    @Test
    void keepEnclosingCallsOfNestedLambdas() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.List;
              import java.util.function.Consumer;

              public class Test {
                  void method() {
                      this.consume(names -> names.forEach(name -> {
                          new StringBuilder().append(name);
                      }));
                  }
                  void consume(Consumer<List<String>> consumer) {}
              }
              """,
            """
              import java.util.List;
              import java.util.function.Consumer;

              public class Test {
                  void method() {
                      this.consume(names -> names.forEach(name -> {
                      }));
                  }
                  void consume(Consumer<List<String>> consumer) {}
              }
              """
          )
        );
    }

    @Test
    void lambdaAssignment() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              import java.util.function.Consumer;

              public class Test {
                  public void method() {
                      StringBuilder sb = new StringBuilder();
                      Consumer<String> consumer = name -> {
                          sb.append(name);
                      };
                      consumer.accept("hello");
                  }
              }
              """,
            """
              import java.util.function.Consumer;

              public class Test {
                  public void method() {
                      StringBuilder sb = new StringBuilder();
                      Consumer<String> consumer = name -> {
                      };
                      consumer.accept("hello");
                  }
              }
              """
          )
        );
    }

    @Test
    void tryCatchBlocks() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          // language=java
          java(
            """
              public class Test {
                  public void method() {
                      StringBuilder sb = new StringBuilder();
                      try {
                          sb.append("Hello");
                      } catch (Exception e) {
                          sb.append("Hello");
                      } finally {
                          sb.append("Hello");
                      }
                  }
              }
              """,
            """
              public class Test {
                  public void method() {
                      StringBuilder sb = new StringBuilder();
                      try {
                      } catch (Exception e) {
                      } finally {
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void removeStaticMethodFromImport() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("org.junit.jupiter.api.Assertions assertTrue(..)")),
          // language=java
          java(
            """
              import static org.junit.jupiter.api.Assertions.assertTrue;

              class Test {
                  void method() {
                      assertTrue(true);
                  }
              }
              """,
            """
              class Test {
                  void method() {
                  }
              }
              """
          )
        );
    }

    @Test
    void keepStaticMethodFromImportWithAssignment() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.Collections emptyList()")),
          // language=java
          java(
            """
              import java.util.List;

              import static java.util.Collections.emptyList;

              class Test {
                  void method() {
                      List<Object> emptyList = emptyList();
                      emptyList.isEmpty();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepStaticMethodFromImportClassField() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.Collections emptyList()")),
          // language=java
          java(
            """
              import java.util.List;

              import static java.util.Collections.emptyList;

              class Test {
                  List<Object> emptyList = emptyList();
                  void method() {
                      emptyList.isEmpty();
                  }
              }
              """
          )
        );
    }

    @Test
    void removeStaticMethod() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("org.junit.jupiter.api.Assertions assertTrue(..)")),
          // language=java
          java(
            """
              import org.junit.jupiter.api.Assertions;

              class Test {
                  void method() {
                      Assertions.assertTrue(true);
                  }
              }
              """,
            """
              class Test {
                  void method() {
                  }
              }
              """
          )
        );
    }

    @Test
    void removeStaticMethodCalledOnFullyQualifiedType() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("org.junit.jupiter.api.Assertions assertTrue(..)")),
          // language=java
          java(
            """
              class Test {
                  void method() {
                      org.junit.jupiter.api.Assertions.assertTrue(true);
                  }
              }
              """,
            """
              class Test {
                  void method() {
                  }
              }
              """
          )
        );
    }

    @Test
    void keepStaticMethodWithAssignment() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.Collections emptyList()")),
          // language=java
          java(
            """
              import java.util.List;
              import java.util.Collections;

              class Test {
                  void method() {
                      List<Object> emptyList = Collections.emptyList();
                      emptyList.size();
                  }
              }
              """
          )
        );
    }

    @Test
    void keepStaticMethodClassField() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.Collections emptyList()")),
          // language=java
          java(
            """
              import java.util.List;
              import java.util.Collections;

              class Test {
                  List<Object> emptyList = Collections.emptyList();
                  void method() {
                      emptyList.size();
                  }
              }
              """
          )
        );
    }

    @Test
    void emptyBodyWithoutBraces() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          //language=java
          java(
            """
              class Test {
                  void method(StringBuilder sb, int n) {
                      if (n > 0) sb.append("a");
                      sb.reverse();
                      if (n > 1) sb.append("a");
                      else sb.append("b");
                      for (int i = 0; i < n; i++) sb.append("c");
                      while (n-- > 0) sb.append("d");
                      switch (n) {
                          case 1 -> sb.append("e");
                          default -> sb.reverse();
                      }
                  }
              }
              """,
            """
              class Test {
                  void method(StringBuilder sb, int n) {
                      if (n > 0) {}
                      sb.reverse();
                      if (n > 1) {}
                      else {}
                      for (int i = 0; i < n; i++) {}
                      while (n-- > 0) {}
                      switch (n) {
                          case 1 -> {}
                          default -> sb.reverse();
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void keepCallsWhoseValueIsUsed() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.util.List isEmpty()", "java.util.List add(java.lang.Object)")),
          //language=java
          java(
            """
              import java.util.List;

              class Test {
                  void method(List<String> list, boolean b) {
                      if (list.isEmpty()) {
                          b = true;
                      }
                      if (!list.isEmpty() && b) {
                          b |= list.add("x");
                      }
                      while (b && list.isEmpty()) {
                          assert list.add("x");
                      }
                      for (; list.isEmpty(); ) {
                          b = switch (list.size()) {
                              case 1 -> list.add("x");
                              default -> false;
                          };
                      }
                      do {
                          b = false;
                      } while (list.isEmpty());
                  }
              }
              """
          )
        );
    }

    @Test
    void keepReceiverAsValueOfLambda() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("java.lang.StringBuilder append(java.lang.String)")),
          //language=java
          java(
            """
              import java.util.function.Consumer;
              import java.util.function.UnaryOperator;

              class Test {
                  interface Customizer extends Consumer<StringBuilder> {
                  }

                  UnaryOperator<StringBuilder> value = sb -> sb.append("a");
                  Customizer statement = sb -> sb.append("a");
              }
              """,
            """
              import java.util.function.Consumer;
              import java.util.function.UnaryOperator;

              class Test {
                  interface Customizer extends Consumer<StringBuilder> {
                  }

                  UnaryOperator<StringBuilder> value = sb -> sb;
                  Customizer statement = sb -> {};
              }
              """
          )
        );
    }

    @Test
    void emptyLambdaOfUnqualifiedCall() {
        rewriteRun(
          spec -> spec.recipe(createRemoveMethodsRecipe("Test log()")),
          //language=java
          java(
            """
              class Test {
                  Runnable r = () -> log();

                  void log() {
                  }
              }
              """,
            """
              class Test {
                  Runnable r = () -> {};

                  void log() {
                  }
              }
              """
          )
        );
    }
}
