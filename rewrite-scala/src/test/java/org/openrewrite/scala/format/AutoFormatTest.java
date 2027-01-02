/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.scala.format;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.style.SpacesStyle;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.style.IntelliJ;
import org.openrewrite.scala.tree.S;
import org.openrewrite.style.NamedStyles;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static java.util.Collections.emptySet;
import static java.util.Collections.singletonList;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

class AutoFormatTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new AutoFormat());
    }

    @Test
    void keepsChainedPackageClausesAtTheMargin() {
        rewriteRun(
          scala(
            """
              package com.example
              package app

              class A
              """
          )
        );
    }

    @Test
    void formatsWholeCompilationUnit() {
        rewriteRun(
          scala(
            """
              package com.example
              import scala.collection.mutable.ArrayBuffer
              object Test {
                  def describe(x:Any):String=x  match {
                        case 1 =>"one"
                        case n: Int =>
                             val m = n+1
                             s"int $m"
                        case _ => "other"
                  }
                  def sum(xs:Int*):Int=xs.sum
              }
              """,
            """
              package com.example

              import scala.collection.mutable.ArrayBuffer

              object Test {
                def describe(x: Any): String = x match {
                  case 1 => "one"
                  case n: Int =>
                    val m = n + 1
                    s"int $m"
                  case _ => "other"
                }

                def sum(xs: Int*): Int = xs.sum
              }
              """
          )
        );
    }

    @Test
    void alignsEndMarkersWithWhatTheyClose() {
        rewriteRun(
          scala(
            """
              object Test:
                  class A:
                      def f(a: Boolean): Unit =
                          if a then
                              println(1)
                          end if
                          // done
                      end f
                  end A
              end Test
              """,
            """
              object Test:
                class A:
                  def f(a: Boolean): Unit =
                    if a then
                      println(1)
                    end if
                    // done
                  end f
                end A
              end Test
              """
          )
        );
    }

    @Test
    void indentsTheBodyOfAnIndentedPackage() {
        rewriteRun(
          scala(
            """
              object First

              package a:
                  package b:
                      def x = 1
                  end b
              end a
              """,
            """
              object First

              package a:
                package b:
                  def x = 1
                end b
              end a
              """
          )
        );
    }

    @Test
    void leavesFormattedCodeUnchanged() {
        rewriteRun(
          scala(
            """
              package com.example

              import scala.util.Try

              trait Shape {
                def area: Double
                def name: String
              }

              case class Circle(radius: Double) extends Shape {
                def area: Double = math.Pi * radius * radius

                def name: String = "circle"
              }

              object Shapes {
                def describe(shape: Shape): String = shape match {
                  case Circle(r) if r > 10 => "big circle"
                  case c: Circle =>
                    val area = c.area
                    s"circle of $area"
                  case _ => "unknown"
                }

                def parse(s: String): Option[Int] =
                  Try(s.toInt).toOption
                    .filter(_ > 0)
                    .map { n =>
                      n * 2
                    }
              }
              """
          )
        );
    }

    @Test
    void reindentsBracelessScala3Syntax() {
        rewriteRun(
          scala(
            """
              class A:
                  def f(x: Int) =
                          if x > 0 then
                                x
                          else
                                -x
              """,
            """
              class A:
                def f(x: Int) =
                  if x > 0 then
                    x
                  else
                    -x
              """
          )
        );
    }

    @Test
    void indentsChainedCallsAndArguments() {
        rewriteRun(
          scala(
            """
              object A {
                val xs = List(1, 2, 3)
                        .map(_ + 1)
                    .filter { x =>
                            x > 2
                        }
                val y = Seq(
                      1,
                   2
                      )
              }
              """,
            """
              object A {
                val xs = List(1, 2, 3)
                  .map(_ + 1)
                  .filter { x =>
                    x > 2
                  }
                val y = Seq(
                  1,
                  2
                )
              }
              """
          )
        );
    }

    @Test
    void alignsCatchAndFinallyWithTry() {
        rewriteRun(
          scala(
            """
              object A {
                def f(): Int =
                    try {
                          risky()
                    } catch {
                        case e: Exception =>
                                0
                    } finally {
                            cleanup()
                    }
                def risky(): Int = 1
                def cleanup(): Unit = ()
              }
              """,
            """
              object A {
                def f(): Int =
                  try {
                    risky()
                  } catch {
                    case e: Exception =>
                      0
                  } finally {
                    cleanup()
                  }

                def risky(): Int = 1

                def cleanup(): Unit = ()
              }
              """
          )
        );
    }

    @Test
    void limitsConsecutiveBlankLines() {
        rewriteRun(
          scala(
            """
              object A {
                val a = 1




                val b = 2
                def f(): Int = {
                  val c = 1



                  c
                }
              }
              """,
            """
              object A {
                val a = 1


                val b = 2

                def f(): Int = {
                  val c = 1


                  c
                }
              }
              """
          )
        );
    }

    @Test
    void formatsOnlyTheRequestedSubtree() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
                  if ("g".equals(m.getSimpleName())) {
                      return autoFormat(m, ctx, getCursor().getParentOrThrow());
                  }
                  return m;
              }
          })),
          scala(
            """
              object A {
                def f(x:Int) = x+1
                def g(x:Int) =
                        x+1
              }
              """,
            """
              object A {
                def f(x:Int) = x+1
                def g(x: Int) =
                  x + 1
              }
              """
          )
        );
    }

    @Test
    void indentsSubtreeRelativeToTabIndentedAncestors() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
              @Override
              public J.MethodDeclaration visitMethodDeclaration(J.MethodDeclaration method, ExecutionContext ctx) {
                  J.MethodDeclaration m = super.visitMethodDeclaration(method, ctx);
                  if ("g".equals(m.getSimpleName())) {
                      return autoFormat(m, ctx, getCursor().getParentOrThrow());
                  }
                  return m;
              }
          })),
          scala(
            "object A {\n\tobject B {\n\t\tdef g(x:Int) = {\n\t\t\tx+1\n\t\t}\n\t}\n}\n",
            "object A {\n\tobject B {\n    def g(x: Int) = {\n      x + 1\n    }\n\t}\n}\n"
          )
        );
    }

    @Test
    void leavesBlankLinesAfterStopAfterUnchanged() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
              @Override
              public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                  Statement first = classDecl.getBody().getStatements().get(0);
                  return (J.ClassDeclaration) autoFormat(classDecl, first, ctx, getCursor().getParentOrThrow());
              }
          })),
          scala(
            """
              object A {
                def f(x: Int) = x + 1

                val a = 1




                val b  =  2
              }
              """
          )
        );
    }

    @Test
    void keepsSpaceBeforeOperandStartingWithOperatorCharacter() {
        SpacesStyle spaces = IntelliJ.spaces();
        SpacesStyle noSpaces = spaces.withAroundOperators(spaces.getAroundOperators()
          .withMultiplicative(false)
          .withAssignment(false));
        NamedStyles styles = new NamedStyles(randomId(), "test", "test", "test", emptySet(), singletonList(noSpaces));
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
              @Override
              public S.CompilationUnit visitCompilationUnit(S.CompilationUnit cu, ExecutionContext ctx) {
                  return (S.CompilationUnit) new AutoFormatVisitor<ExecutionContext>()
                    .visitNonNull(cu.withMarkers(cu.getMarkers().add(styles)), ctx);
              }
          })),
          scala(
            """
              object A {
                val b = 2
                val a = b * -b
              }
              """,
            """
              object A {
                val b=2
                val a=b* -b
              }
              """
          )
        );
    }
}
