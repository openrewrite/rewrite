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
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.test.RewriteTest.toRecipe;

@SuppressWarnings("ConstantConditions")
class JavaTemplateSubstitutionsTest implements RewriteTest {

    @DocumentExample
    @SuppressWarnings("InfiniteRecursion")
    @Test
    void any() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext executionContext) {
                  if ("test".equals(method.getSimpleName())) {
                      var s = method.getBody().getStatements().getFirst();
                      return JavaTemplate.builder("test(#{any()})")
                        .contextSensitive()
                        .build()
                        .apply(getCursor(), s.getCoordinates().replace(), s);
                  }
                  return method;
              }
          }).withMaxCycles(1)),
          java(
            """
              class Test {
                  void test(int n) {
                      value();
                  }

                  int value() {
                      return 0;
                  }
              }
              """,
            """
              class Test {
                  void test(int n) {
                      test(value());
                  }

                  int value() {
                      return 0;
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("InfiniteRecursion")
    @Test
    void array() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext executionContext) {
                  if ("test".equals(method.getSimpleName())) {
                      var s = method.getBody().getStatements().getFirst();
                      return JavaTemplate.builder("test(#{anyArray()})")
                        .contextSensitive()
                        .build()
                        .apply(getCursor(), s.getCoordinates().replace(), s);
                  }
                  return method;
              }
          }).withMaxCycles(1)),
          java(
            """
              class Test {
                  void test(int[][] n) {
                      array();
                  }

                  int[][] array() {
                      return new int[0][0];
                  }
              }
              """,
            """
              class Test {
                  void test(int[][] n) {
                      test(array());
                  }

                  int[][] array() {
                      return new int[0][0];
                  }
              }
              """
          )
        );
    }

    @Test
    void annotation() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext executionContext) {
                  if ("test".equals(method.getSimpleName())) {
                      return JavaTemplate.apply("#{} void test2() {}", getCursor(), method.getCoordinates().replace(), method.getLeadingAnnotations().getFirst());
                  }
                  return method;
              }
          })),
          java(
            """
              class Test {
                  @SuppressWarnings("ALL") void test() {
                  }
              }
              """,
            """
              class Test {

                  @SuppressWarnings("ALL")
                  void test2() {
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings({"ResultOfMethodCallIgnored", "InfiniteRecursion"})
    @Test
    void methodInvocation() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext executionContext) {
                  var s = method.getBody().getStatements().getFirst();
                  return JavaTemplate.builder("test(#{any(java.util.Collection)}, #{any(int)})")
                    .contextSensitive()
                    .build()
                    .apply(getCursor(), s.getCoordinates().replace(), s,
                      ((J.VariableDeclarations) method.getParameters().get(1)).getVariables().getFirst().getName());
              }
          }).withMaxCycles(1)),
          java(
            """
              import java.util.*;
              class Test {
                  void test(Collection<?> c, Integer n) {
                      Collections.emptyList();
                  }
              }
              """,
            """
              import java.util.*;
              class Test {
                  void test(Collection<?> c, Integer n) {
                      test(Collections.emptyList(), n);
                  }
              }
              """
          )
        );
    }

    @SuppressWarnings("ConstantConditions")
    @Test
    void block() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext executionContext) {
                  var s = method.getBody().getStatements().getFirst();
                  return JavaTemplate.apply("if(true) #{}", getCursor(), s.getCoordinates().replace(), method.getBody());
              }
          }).withMaxCycles(1)),
          java(
            """
              class Test {
                  void test() {
                      int n;
                  }
              }
              """,
            """
              class Test {
                  void test() {
                      if (true) {
                          int n;
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void arrayAccess() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitArrayAccess(J.ArrayAccess arrayAccess, ExecutionContext executionContext) {
                  return JavaTemplate.builder("Some.method()")
                    .javaParser(JavaParser.fromJavaVersion()
                      .dependsOn(
                        """
                          public class Some {
                              public static int method() {
                                  return 0;
                              }
                          }
                          """
                      )
                    )
                    .build()
                    .apply(getCursor(), arrayAccess.getCoordinates().replace());
              }
          })),
          java(
            """
              public class Test {
                  int[] arrayAccess = new int[1];
                  int i = arrayAccess[0];
              }
              """,
            """
              public class Test {
                  int[] arrayAccess = new int[1];
                  int i = Some.method();
              }
              """
          )
        );
    }

    @SuppressWarnings("ConstantConditions")
    @Test
    void binary() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitBinary(J.Binary binary, ExecutionContext executionContext) {
                  if (binary.getOperator() == J.Binary.Type.Equal) {
                      return JavaTemplate.builder("Some.method()")
                        .javaParser(JavaParser.fromJavaVersion()
                          .dependsOn(
                            """
                              public class Some {
                                  public static boolean method() {
                                      return true;
                                  }
                              }
                              """
                          )
                        )
                        .build()
                        .apply(getCursor(), binary.getCoordinates().replace());
                  }
                  return super.visitBinary(binary, executionContext);
              }
          })),
          java(
            """
              public class Test {
                  boolean binary = 1 == 1;
              }
              """,
            """
              public class Test {
                  boolean binary = Some.method();
              }
              """
          )
        );
    }

    @Test
    void nullLiteral() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (!"old".equals(method.getSimpleName())) {
                      return method;
                  }
                  return JavaTemplate.builder("replacement(#{any()}, 0)")
                    .contextSensitive()
                    .build()
                    .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().getFirst());
              }
          })),
          java(
            """
              class Test {
                  void replacement(String s, int i) {
                  }

                  void old(String s) {
                  }

                  void test() {
                      old(null);
                  }
              }
              """,
            """
              class Test {
                  void replacement(String s, int i) {
                  }

                  void old(String s) {
                  }

                  void test() {
                      replacement(null, 0);
                  }
              }
              """
          )
        );
    }

    @Test
    void literal() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitLiteral(J.Literal literal, ExecutionContext executionContext) {
                  if ("literal".equals(literal.getValue())) {
                      return JavaTemplate.builder("Some.method()")
                        .javaParser(JavaParser.fromJavaVersion()
                          .dependsOn(
                            """
                              public class Some {
                                  public static String method() {
                                      return "";
                                  }
                              }
                              """
                          )
                        )
                        .build()
                        .apply(getCursor(), literal.getCoordinates().replace());
                  }
                  return super.visitLiteral(literal, executionContext);
              }
          })),
          java(
            """
              public class Test {
                  String literal = "literal";
              }
              """,
            """
              public class Test {
                  String literal = Some.method();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/1985")
    @Test
    void newArray() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitNewArray(J.NewArray newArray, ExecutionContext executionContext) {
                  if (((J.Literal) newArray.getDimensions().getFirst().getIndex()).getValue().equals(1)) {
                      return JavaTemplate.builder("Some.method()")
                        .javaParser(JavaParser.fromJavaVersion()
                          .logCompilationWarningsAndErrors(true)
                          .dependsOn("""
                                public class Some {
                                    public static int[] method() {
                                        return new int[0];
                                    }
                                }
                            """)
                        )
                        .build()
                        .apply(getCursor(), newArray.getCoordinates().replace());
                  }
                  return super.visitNewArray(newArray, executionContext);
              }
          })),
          java(
            """
              public class Test {
                  int[] array = new int[1];
              }
              """,
            """
              public class Test {
                  int[] array = Some.method();
              }
              """
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/2128")
    @Test
    void arrayTernaryToMethodAccess() {
        rewriteRun(
          // the template types an argument by the position it is moved from
          spec -> spec.recipeQualityValidation(RecipeQualityValidation.builder().parserTypedTrees(false).build())
            .recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitTernary(J.Ternary ternary, ExecutionContext executionContext) {
                  maybeAddImport("java.util.Arrays");
                  return JavaTemplate.builder("Arrays.asList(#{any()})")
                    .imports("java.util.Arrays")
                    .build()
                    .apply(getCursor(), ternary.getCoordinates().replace(), ternary);
              }
          }).withMaxCycles(1)),
          java(
            """
              abstract class Test {
                  abstract String[] array();

                  void test(boolean condition) {
                      Object any = condition ? array() : new String[]{"Hello!"};
                  }
              }
              """,
            """
              import java.util.Arrays;

              abstract class Test {
                  abstract String[] array();

                  void test(boolean condition) {
                      Object any = Arrays.asList(condition ? array() : new String[]{"Hello!"});
                  }
              }
              """
          )
        );
    }

    @Test
    void anyIsGenericWithUnknownType() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  return JavaTemplate.apply("System.out.println(#{any()})", getCursor(), method.getCoordinates().replace(), method);
              }
          }).withMaxCycles(1)),
          java(
            """
              import java.util.Map;
              class Test {
               void test(Map<String, ?> map) {
                map.get("test");
               }
              }
              """,
            """
              import java.util.Map;
              class Test {
               void test(Map<String, ?> map) {
                System.out.println(map.get("test"));
               }
              }
              """
          )
        );
    }

    @Test
    void anyWithInferredIntersectionType() {
        MethodMatcher println = new MethodMatcher("java.io.PrintStream println(..)");
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (println.matches(method)) {
                      return method;
                  }
                  return JavaTemplate.apply("System.out.println(#{any()});", getCursor(), method.getCoordinates().replace(), method);
              }
          })),
          java(
            """
              import java.util.List;
              import java.util.Objects;
              class Test {
                  void test(boolean flag) {
                      List.of(1, 2.0);
                      Objects.requireNonNull(flag ? "a" : 1);
                  }
              }
              """,
            """
              import java.util.List;
              import java.util.Objects;
              class Test {
                  void test(boolean flag) {
                      System.out.println(List.of(1, 2.0));
                      System.out.println(Objects.requireNonNull(flag ? "a" : 1));
                  }
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(new JavaIsoVisitor<List<String>>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, List<String> types) {
                    if (println.matches(method)) {
                        types.add(String.valueOf(method.getMethodType()));
                        types.add(String.valueOf(method.getArguments().getFirst().getType()));
                    }
                    return method;
                }
            }.reduce(cu, new ArrayList<>())).containsExactly(
              "java.io.PrintStream{name=println,return=void,parameters=[java.lang.Object]}",
              "java.util.List<java.lang.Number & java.lang.Comparable<Generic{? extends java.lang.Number & java.lang.Comparable<Generic{?}> & java.lang.constant.Constable & java.lang.constant.ConstantDesc}> & java.lang.constant.Constable & java.lang.constant.ConstantDesc>",
              "java.io.PrintStream{name=println,return=void,parameters=[java.lang.Object]}",
              "java.io.Serializable & java.lang.Comparable<Generic{? extends java.io.Serializable & java.lang.Comparable<Generic{?}> & java.lang.constant.Constable & java.lang.constant.ConstantDesc}> & java.lang.constant.Constable & java.lang.constant.ConstantDesc"
            ))
          )
        );
    }

    @Test
    void anyWithExtendsObjectWildcardTypeArgument() {
        MethodMatcher println = new MethodMatcher("java.io.PrintStream println(..)");
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (println.matches(method)) {
                      return method;
                  }
                  return JavaTemplate.apply("System.out.println(#{any()});", getCursor(), method.getCoordinates().replace(), method);
              }
          })),
          java(
            """
              import java.util.Map;
              abstract class Test {
                  abstract Map.Entry<String, ? extends Object> entry();
                  void test() {
                      entry();
                  }
              }
              """,
            """
              import java.util.Map;
              abstract class Test {
                  abstract Map.Entry<String, ? extends Object> entry();
                  void test() {
                      System.out.println(entry());
                  }
              }
              """
          )
        );
    }

    @Test
    void anyWithAParenthesizedArgument() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("count".equals(method.getSimpleName())) {
                      return JavaTemplate.apply("java.util.Collections.frequency(#{any()}, #{any()})",
                        getCursor(), method.getCoordinates().replace(), method.getArguments().toArray());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          java(
            """
              import java.util.List;
              abstract class Test {
                  abstract int count(List<String> values, String value);
                  int test(List<String> values, String value) {
                      return count((values), value);
                  }
              }
              """,
            """
              import java.util.List;
              abstract class Test {
                  abstract int count(List<String> values, String value);
                  int test(List<String> values, String value) {
                      return java.util.Collections.frequency((values), value);
                  }
              }
              """
          )
        );
    }

    @Test
    void throwNewException() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation methodInvocation, ExecutionContext executionContext) {
                  return JavaTemplate.apply("throw new RuntimeException()", getCursor(), methodInvocation.getCoordinates().replace());
              }
          })),
          java(
            """
              public class Test {
                  void test() {
                      System.out.println("Hello");
                  }
              }
              """,
            """
              public class Test {
                  void test() {
                      throw new RuntimeException();
                  }
              }
              """
          )
        );
    }

    @Test
    void methodArgumentsReplacementWhenMethodInvocationIsNotAStatement() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(BigDecimalSetScaleVisitor::new)),
          java(
            """
              import java.math.BigDecimal;

              class A {
                  static String s = String.valueOf("Value: " + BigDecimal.ONE.setScale(0, BigDecimal.ROUND_DOWN));
              }
              """,
            """
              import java.math.BigDecimal;
              import java.math.RoundingMode;

              class A {
                  static String s = String.valueOf("Value: " + BigDecimal.ONE.setScale(0, RoundingMode.DOWN));
              }
              """
          )
        );
    }

    @Test
    void methodArgumentsReplacementInAStatement() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(BigDecimalSetScaleVisitor::new)),
          java(
            """
              import java.math.BigDecimal;

              class A {
                  public static void b() {
                      BigDecimal.ONE.setScale(0, BigDecimal.ROUND_DOWN);
                  }
              }
              """,
            """
              import java.math.BigDecimal;
              import java.math.RoundingMode;

              class A {
                  public static void b() {
                      BigDecimal.ONE.setScale(0, RoundingMode.DOWN);
                  }
              }
              """
          )
        );
    }

    private static class BigDecimalSetScaleVisitor extends JavaVisitor<ExecutionContext> {
        // Modelled after org.openrewrite.staticanalysis.BigDecimalRoundingConstantsToEnums.BIG_DECIMAL_SET_SCALE
        @Override
        public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            var m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
            if ("setScale".equals(m.getName().getSimpleName())) {
                var secondArgument = (J.FieldAccess) m.getArguments().get(1);
                if ("ROUND_DOWN".equals(secondArgument.getName().getSimpleName())) {
                    maybeAddImport("java.math.RoundingMode");
                    return JavaTemplate.builder("#{any(int)}, #{}")
                      .imports("java.math.RoundingMode")
                      .build()
                      .apply(updateCursor(m), m.getCoordinates().replaceArguments(), m.getArguments().getFirst(), "RoundingMode.DOWN");
                }
            }
            return m;
        }
    }

    @Test
    void changeVarargsToList() {
        rewriteRun(
          // Mimics what a Refaster template would generate for varargs
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation elem, ExecutionContext ctx) {
                  JavaTemplate.Matcher matcher;
                  JavaTemplate before = JavaTemplate.builder("java.util.stream.Stream.of(#{value:anyArray(T)}).toList()")
                    .bindType("java.util.List<T>")
                    .genericTypes("T").build();
                  if ((matcher = before.matcher(getCursor())).find()) {
                      maybeRemoveImport("java.util.stream.Stream");
                      return JavaTemplate.builder("java.util.Arrays.asList(#{value:anyArray(T)})")
                        .bindType("java.util.List<T>")
                        .genericTypes("T")
                        .build()
                        .apply(getCursor(), elem.getCoordinates().replace(), matcher.parameter(0));
                  }
                  return super.visitMethodInvocation(elem, ctx);
              }
          })),
          //language=java
          java(
            """
              import java.util.List;
              import java.util.stream.Stream;
              
              class Example {
                  List<String> test() {
                      return Stream.of("a", "b", "c").toList();
                  }
              }
              """,
            """
              import java.util.List;
              
              class Example {
                  List<String> test() {
                      return java.util.Arrays.asList("a", "b", "c");
                  }
              }
              """
          )
        );
    }

    @Test
    void parameterKeepsItsComments() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("foo".equals(method.getSimpleName())) {
                      return JavaTemplate.builder("bar(#{any(int)})")
                        .contextSensitive()
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method.getArguments().getFirst());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          java(
            """
              class Test {
                  void foo(int n) {}
                  void bar(int n) {}
                  void test() {
                      foo(/* keep */ 1);
                  }
              }
              """,
            """
              class Test {
                  void foo(int n) {}
                  void bar(int n) {}
                  void test() {
                      bar(/* keep */ 1);
                  }
              }
              """
          )
        );
    }

    @Test
    void replacedExpressionPassedAsParameterKeepsItsCommentsOnce() {
        rewriteRun(
          // the template doesn't retype the call that its replacement is an argument of
          spec -> spec.recipeQualityValidation(RecipeQualityValidation.builder().parserTypedTrees(false).build())
            .recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitIdentifier(J.Identifier ident, ExecutionContext ctx) {
                  if ("o".equals(ident.getSimpleName()) && getCursor().getParentTreeCursor().getValue() instanceof J.MethodInvocation m &&
                      "println".equals(m.getSimpleName())) {
                      return JavaTemplate.builder("String.valueOf(#{any()})")
                        .build()
                        .apply(getCursor(), ident.getCoordinates().replace(), ident);
                  }
                  return ident;
              }
          })),
          java(
            """
              class Test {
                  void test(Object o) {
                      System.out.println(/* keep */ o);
                  }
              }
              """,
            """
              class Test {
                  void test(Object o) {
                      System.out.println(/* keep */ String.valueOf(o));
                  }
              }
              """
          )
        );
    }

    @Test
    void replacedStatementPassedAsParameterKeepsItsCommentsInPlace() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaVisitor<>() {
              @Override
              public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if ("toString".equals(method.getSimpleName()) && getCursor().getParentTreeCursor().getParentTreeCursor().getValue() instanceof J.MethodDeclaration) {
                      return JavaTemplate.builder("if (o != null) {\n#{any()};\n}")
                        .contextSensitive()
                        .build()
                        .apply(getCursor(), method.getCoordinates().replace(), method);
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          java(
            """
              class Test {
                  void test(Object o) {
                      // keep
                      o.toString();
                  }
              }
              """,
            """
              class Test {
                  void test(Object o) {
                      // keep
                      if (o != null) {
                          o.toString();
                      }
                  }
              }
              """
          )
        );
    }

    @Test
    void preservesSpacingInsideSubstitutedExpression() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new JavaIsoVisitor<>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                  if (method.getSimpleName().equals("print")) {
                      return JavaTemplate.apply("System.out.println( #{any(String)} )", getCursor(),
                        method.getCoordinates().replace(), method.getArguments().getFirst());
                  }
                  return super.visitMethodInvocation(method, ctx);
              }
          })),
          java(
            """
              class T {
                  void print(String readLine) {
                      System.out.print("ip:"+readLine);
                  }
              }
              """,
            """
              class T {
                  void print(String readLine) {
                      System.out.println("ip:"+readLine);
                  }
              }
              """
          )
        );
    }
}
