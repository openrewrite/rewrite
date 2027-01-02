/*
 * Copyright 2025 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.scala;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.ChangeMethodName;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.InlineMethodCalls;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.RemoveAnnotation;
import org.openrewrite.java.RemoveImport;
import org.openrewrite.java.search.FindMethods;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.java.tree.J;
import org.openrewrite.scala.tree.S;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.sbt;
import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * Tests that common OpenRewrite Java recipes work correctly on Scala LSTs.
 * Since Scala extends from J, these recipes should work out of the box once
 * the Scala parser produces fully type-attributed ASTs.
 */
class RecipeCompatibilityTest implements RewriteTest {

    // ---- FindTypes ----

    @Test
    void findTypesInFieldDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.ArrayList", false)),
          scala(
            """
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String]()
              }
              """,
            """
              import java.util.ArrayList

              class MyClass {
                val list = new /*~~>*/ArrayList[String]()
              }
              """
          )
        );
    }

    @Test
    void findTypesWithWildcard() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util..*", false)),
          scala(
            """
              import java.util.List
              import java.util.ArrayList

              class MyClass {
                val list: List[String] = new ArrayList[String]()
              }
              """,
            """
              import java.util.List
              import java.util.ArrayList

              class MyClass {
                val list: /*~~>*/List[String] = new /*~~>*/ArrayList[String]()
              }
              """
          )
        );
    }

    @Test
    void findFullyQualifiedGenericType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.LinkedList", false)),
          scala(
            """
              class MyClass {
                val x: java.util.LinkedList[String] = null
              }
              """,
            """
              class MyClass {
                val x: /*~~>*/java.util.LinkedList[String] = null
              }
              """
          )
        );
    }

    @Test
    void findTypesSkipsMemberNamedClass() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("Html", false)),
          scala(
            """
              class Html(val `class`: String)
              """
          ),
          scala(
            """
              object O {
                def f(h: Html) = h.`class`
              }
              """,
            """
              object O {
                def f(h: /*~~>*/Html) = h.`class`
              }
              """
          )
        );
    }

    @Test
    void findTypesInTypeParameterBounds() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("java.util.LinkedList", false)),
          scala(
            """
              import java.util.LinkedList

              object T {
                def f[A <: LinkedList[String]](a: A): A = a
                def g[A >: LinkedList[String]](a: A): A = a
              }
              """,
            """
              import java.util.LinkedList

              object T {
                def f[A <: /*~~>*/LinkedList[String]](a: A): A = a
                def g[A >: /*~~>*/LinkedList[String]](a: A): A = a
              }
              """
          )
        );
    }

    // ---- FindMethods ----

    @Test
    void findMethodInvocation() {
        rewriteRun(
          spec -> spec.recipe(new FindMethods("java.util.ArrayList add(..)", false)),
          scala(
            """
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String]()
                list.add("hello")
              }
              """,
            """
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String]()
                /*~~>*/list.add("hello")
              }
              """
          )
        );
    }

    @Test
    void findStaticMethodCall() {
        rewriteRun(
          spec -> spec.recipe(new FindMethods("java.util.Collections emptyList()", false)),
          scala(
            """
              import java.util.Collections

              class MyClass {
                val list = Collections.emptyList()
              }
              """,
            """
              import java.util.Collections

              class MyClass {
                val list = /*~~>*/Collections.emptyList()
              }
              """
          )
        );
    }

    // ---- ChangeMethodName ----

    @Test
    void changeMethodNameOnInvocation() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("java.util.ArrayList add(..)", "insert", null, null)),
          scala(
            """
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String]()
                list.add("hello")
              }
              """,
            """
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String]()
                list.insert("hello")
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameOnUnqualifiedInvocation() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("MyClass greet(..)", "hello", null, null)),
          scala(
            """
              class MyClass {
                def greet(name: String): String = name
                def run = greet("world")
              }
              """,
            """
              class MyClass {
                def hello(name: String): String = name
                def run = hello("world")
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameOnInheritedCallWithoutParentheses() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeMethodName("java.util.ArrayList size()", "length", null, null),
            new ChangeMethodName("java.util.ArrayList clear()", "wipe", null, null)
          ),
          scala(
            """
              import java.util.ArrayList

              class A extends ArrayList[String] {
                def n = size
                def reset(): Unit = {
                  clear
                }
              }
              """,
            """
              import java.util.ArrayList

              class A extends ArrayList[String] {
                def n = length
                def reset(): Unit = {
                  wipe
                }
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameOnImportedCallWithoutParentheses() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("java.lang.Thread currentThread()", "current", null, null)),
          scala(
            """
              import java.lang.Thread.currentThread

              class A {
                def t = currentThread
              }
              """,
            """
              import java.lang.Thread.current

              class A {
                def t = current
              }
              """
          )
        );
    }

    @Test
    void changeMethodNameOnCallWithoutParenthesesThroughImportedMembers() {
        rewriteRun(
          spec -> spec.recipe(new ChangeMethodName("java.util.ArrayList size()", "length", null, null)),
          scala(
            """
              import java.util.ArrayList

              class A {
                val list = new ArrayList[String]()
                import list._
                def n = size
              }
              """,
            """
              import java.util.ArrayList

              class A {
                val list = new ArrayList[String]()
                import list._
                def n = length
              }
              """
          )
        );
    }

    // ---- ChangeType ----

    @Test
    void changeTypeInFieldDeclaration() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          scala(
            """
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String]()
              }
              """,
            """
              import java.util.LinkedList

              class MyClass {
                val list = new LinkedList[String]()
              }
              """
          )
        );
    }

    @Test
    void changeTypeInFileWithClassWithoutBody() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", null)),
          scala(
            """
              import java.util.ArrayList

              case class Point(x: Int, y: Int)

              class MyClass {
                val list = new ArrayList[String]()
              }
              """,
            """
              import java.util.LinkedList

              case class Point(x: Int, y: Int)

              class MyClass {
                val list = new LinkedList[String]()
              }
              """
          )
        );
    }

    @Test
    void changeJavaLangType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.lang.Integer", "java.lang.Long", true)),
          scala(
            """
              class MyClass {
                val num: Integer = 1
              }
              """,
            """
              class MyClass {
                val num: Long = 1
              }
              """
          )
        );
    }

    @Test
    void removeAnnotationFromClass() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          scala(
            """
              @Deprecated
              class MyClass {
                val n = 1
              }
              """,
            """
              class MyClass {
                val n = 1
              }
              """
          )
        );
    }

    @Test
    void changeTypeWithMemberImports() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          scala(
            """
              import scala.language.implicitConversions
              import scala.math.Pi
              import java.util.Collections.emptyList
              import java.util.ArrayList

              class MyClass {
                val list = new ArrayList[String](emptyList[String]())
                val pi = Pi
              }
              """,
            """
              import scala.language.implicitConversions
              import scala.math.Pi
              import java.util.Collections.emptyList
              import java.util.LinkedList

              class MyClass {
                val list = new LinkedList[String](emptyList[String]())
                val pi = Pi
              }
              """
          )
        );
    }

    // ---- InlineMethodCalls ----

    @Test
    void inlineMethodCallsLeavesScalaUnchanged() {
        rewriteRun(
          spec -> spec
            .recipe(new InlineMethodCalls(
              "com.google.common.primitives.Longs compare(long, long)",
              "Long.compare(a, b)",
              null,
              null,
              null))
            .parser(ScalaParser.builder().classpath("guava")),
          scala(
            """
              import com.google.common.primitives.Longs

              class A {
                def c(a: Long, b: Long): Int = Longs.compare(a, b)
              }
              """
          )
        );
    }

    // ---- RemoveImport ----

    @Test
    void removeLastImportKeepsItsCommentBeforeTheClass() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.ArrayList"))),
          scala(
            """
              import scala.math.Pi
              // keep me
              import java.util.ArrayList

              class MyClass {
                val pi = Pi
              }
              """,
            """
              import scala.math.Pi
              // keep me

              class MyClass {
                val pi = Pi
              }
              """
          )
        );
    }

    @Test
    void removeImportWithValueImports() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.ArrayList"))),
          scala(
            """
              import scala.language.implicitConversions
              import scala.math.Pi
              import java.util.ArrayList

              class MyClass {
                val pi = Pi
              }
              """,
            """
              import scala.language.implicitConversions
              import scala.math.Pi

              class MyClass {
                val pi = Pi
              }
              """
          )
        );
    }

    @Test
    void removeImportWithMethodImport() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.ArrayList"))),
          scala(
            """
              import java.util.Collections.emptyList
              import java.util.ArrayList

              class MyClass {
                val list = emptyList[String]()
              }
              """,
            """
              import java.util.Collections.emptyList

              class MyClass {
                val list = emptyList[String]()
              }
              """
          )
        );
    }

    @Test
    void removeImportKeepsUsedMethodImport() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.Collections.emptyList"))),
          scala(
            """
              import java.util.Collections.emptyList

              class MyClass {
                val list = emptyList[String]()
              }
              """
          )
        );
    }

    @Test
    void removeImportKeepsUsedValueImport() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("scala.math.Pi"))),
          scala(
            """
              import scala.math.Pi

              class MyClass {
                val pi = Pi
              }
              """
          )
        );
    }

    @Test
    void removeImportRemovesUnusedMethodImport() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.Collections.emptyList"))),
          scala(
            """
              import java.util.Collections.emptyList
              import scala.math.Pi

              class MyClass {
                val pi = Pi
              }
              """,
            """
              import scala.math.Pi

              class MyClass {
                val pi = Pi
              }
              """
          )
        );
    }

    @Test
    void removeImportOfOwnerRemovesUnusedMemberImports() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.Collections"))),
          scala(
            """
              import java.util.Collections.emptyList
              import java.util.Collections.EMPTY_SET
              import scala.math.Pi

              class MyClass {
                val pi = Pi
              }
              """,
            """
              import scala.math.Pi

              class MyClass {
                val pi = Pi
              }
              """
          )
        );
    }

    @Test
    void removeImportOfOwnerKeepsUsedMemberImport() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RemoveImport<>("java.util.Collections"))),
          scala(
            """
              import java.util.Collections.emptyList
              import java.util.Collections.EMPTY_SET

              class MyClass {
                val list = emptyList[String]()
              }
              """,
            """
              import java.util.Collections.emptyList

              class MyClass {
                val list = emptyList[String]()
              }
              """
          )
        );
    }

    @Nested
    class ExpressionReplacingStatement implements RewriteTest {

        @Override
        public void defaults(RecipeSpec spec) {
            spec.recipe(toRecipe(() -> new JavaVisitor<>() {
                @Override
                public J visitUnary(J.Unary unary, ExecutionContext ctx) {
                    J j = super.visitUnary(unary, ctx);
                    if (j instanceof J.Unary u && u.getOperator() == J.Unary.Type.Not &&
                        u.getExpression() instanceof J.Parentheses<?> parens &&
                        parens.getTree() instanceof J.Binary b && b.getOperator() == J.Binary.Type.Equal) {
                        return b.withOperator(J.Binary.Type.NotEqual).withPrefix(u.getPrefix());
                    }
                    return j;
                }
            }));
        }

        @Test
        void isWrapped() {
            rewriteRun(
              scala(
                """
                  class Demo {
                    def a(a: Int, b: Int): Boolean = !(a == b)

                    def b(a: Int, b: Int): Unit = {
                      !(a == b)
                      if (a > b) !(a == b) else !(b == a)
                      while (a > b) !(a == b)
                    }
                  }
                  """,
                """
                  class Demo {
                    def a(a: Int, b: Int): Boolean = a != b

                    def b(a: Int, b: Int): Unit = {
                      a != b
                      if (a > b) a != b else b != a
                      while (a > b) a != b
                    }
                  }
                  """,
                spec -> spec.afterRecipe(cu -> assertThat(notEqualsWrappedInExpressionStatement(cu))
                  .containsExactly(true, true, true, true, true))
              )
            );
        }

        @Test
        void topLevelIsWrapped() {
            rewriteRun(
              sbt(
                """
                  val a = 1
                  val b = 2
                  !(a == b)
                  """,
                """
                  val a = 1
                  val b = 2
                  a != b
                  """,
                spec -> spec.afterRecipe(cu -> assertThat(notEqualsWrappedInExpressionStatement(cu))
                  .containsExactly(true))
              )
            );
        }

        @Test
        void methodArgumentIsNotWrapped() {
            rewriteRun(
              scala(
                """
                  class Demo {
                    def a(a: Int, b: Int): Unit = println(!(a == b))
                  }
                  """,
                """
                  class Demo {
                    def a(a: Int, b: Int): Unit = println(a != b)
                  }
                  """,
                spec -> spec.afterRecipe(cu -> assertThat(notEqualsWrappedInExpressionStatement(cu))
                  .containsExactly(false))
              )
            );
        }

        private List<Boolean> notEqualsWrappedInExpressionStatement(S.CompilationUnit cu) {
            List<Boolean> wrapped = new ArrayList<>();
            new ScalaIsoVisitor<Integer>() {
                @Override
                public J.Binary visitBinary(J.Binary binary, Integer p) {
                    if (binary.getOperator() == J.Binary.Type.NotEqual) {
                        wrapped.add(getCursor().getParentTreeCursor().getValue() instanceof S.ExpressionStatement);
                    }
                    return super.visitBinary(binary, p);
                }
            }.visit(cu, 0);
            return wrapped;
        }
    }
}
