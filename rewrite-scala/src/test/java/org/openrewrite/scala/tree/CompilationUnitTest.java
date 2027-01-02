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
package org.openrewrite.scala.tree;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.marker.Quoted;
import org.openrewrite.java.tree.J;
import org.openrewrite.scala.ScalaParser;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class CompilationUnitTest implements RewriteTest {

    @Test
    void packageWithSemicolonBeforeImport() {
        rewriteRun(
          scala(
            """
            package foo;import bar.X
            """
          )
        );
    }

    @Test
    void packageWithSemicolonBeforeStatement() {
        rewriteRun(
          scala(
            """
            package foo;class Bar
            """
          )
        );
    }

    @Test
    void trailingSemicolonWhenRhsOnNextLine() {
        // Dotty extends the val span to include the trailing ';' when the rhs is on
        // its own line, so the cursor moves past it; the ';' must still round-trip.
        rewriteRun(
          scala(
            """
            class Foo {
              val x =
                1;
            }
            """
          )
        );
    }

    @Test
    void emptyFile() {
        rewriteRun(
          scala("")
        );
    }

    @Test
    void singleStatement() {
        rewriteRun(
          scala("val x = 42")
        );
    }

    @Test
    void withPackage() {
        rewriteRun(
          scala(
            """
            package com.example

            val x = 42
            """
          )
        );
    }

    @Test
    void withNestedPackage() {
        rewriteRun(
          scala(
            """
            package com.example.scala

            val message = "Hello"
            """
          )
        );
    }

    @Test
    void packageWithBacktickedSegment() {
        rewriteRun(
          scala(
            """
            package com.example.`trait`

            val x = 42
            """,
            spec -> spec.afterRecipe(cu -> {
                // The backticks are source syntax only: the identifier's simple name is
                // bare and the quoting is carried by a Quoted marker.
                J.FieldAccess pkg = (J.FieldAccess) cu.getPackageDeclaration().getExpression();
                assertThat(pkg.getSimpleName()).isEqualTo("trait");
                assertThat(pkg.getName().getMarkers().findFirst(Quoted.class)).isPresent();
                assertThat(cu.getPackageDeclaration().getPackageName()).isEqualTo("com.example.trait");
            })
          )
        );
    }

    @Test
    void withImports() {
        rewriteRun(
          scala(
            """
            package com.example

            import scala.collection.mutable
            import java.util.List

            val x = 42
            """
          )
        );
    }

    @Test
    void multipleStatements() {
        rewriteRun(
          scala(
            """
            val x = 1
            val y = 2
            val z = x + y
            """
          )
        );
    }

    @Test
    void withComments() {
        rewriteRun(
          scala(
            """
            // This is a comment
            val x = 42

            /* Multi-line
               comment */
            val y = 84
            """
          )
        );
    }

    @Test
    void nestedBlockComment() {
        // Scala block comments nest, so the first */ only closes the inner comment.
        rewriteRun(
          scala(
            """
            /* outer /* inner */ still outer */
            class Foo
            """
          )
        );
    }

    @Test
    void withDocComment() {
        rewriteRun(
          scala(
            """
            /** This is a doc comment
              * for the value below
              */
            val important = 42
            """
          )
        );
    }

    @Test
    void multipleFilesGetDistinctPaths() {
        // Regression: sourcePathFromSourceText used to hard-code "file.scala" which caused
        // multi-file tests to collide on the same path and garble each other on print.
        rewriteRun(
          scala(
            """
            package com.example

            class A {
              def use(b: com.other.B): String = b.value
            }
            """
          ),
          scala(
            """
            package com.other

            class B {
              val value: String = "hi"
            }
            """
          )
        );
    }

    @Test
    void packageObjectWithMembers() {
        rewriteRun(
          scala(
            """
            package com.example

            package object pkg {
              type Alias = String

              val Constant: Int = 42
            }
            """,
            spec -> spec.path("package.scala")
          )
        );
    }

    @Test
    void packageWithBraces() {
        rewriteRun(
          scala(
            """
            package foo.bar {
              val x = 42
            }
            """
          )
        );
    }

    @Test
    void indentedPackage() {
        rewriteRun(
          scala(
            """
            package com.example:
              val x = 42
            """
          )
        );
    }

    @Test
    void indentedIfThenElse() {
        rewriteRun(
          scala(
            """
            val x =
              if true then
                1
              else
                2
            """
          )
        );
    }

    @Test
    void indentedWhileDo() {
        rewriteRun(
          scala(
            """
            object O:
              var i = 0
              while i < 10 do
                i = i + 1
            """
          )
        );
    }

    @Test
    void indentedForYield() {
        rewriteRun(
          scala(
            """
            object O:
              val xs =
                for i <- 1 to 10
                yield i * 2
            """
          )
        );
    }

    @Test
    void indentedTryCatch() {
        rewriteRun(
          scala(
            """
            val x =
              try
                42
              catch
                case _: Exception => 0
            """
          )
        );
    }

    @Test
    void indentedMatch() {
        rewriteRun(
          scala(
            """
            val x = 1 match
              case 1 => "one"
              case _ => "other"
            """
          )
        );
    }

    @Test
    void withTrailingWhitespace() {
        rewriteRun(
          scala(
            """
            val x = 42


            """
          )
        );
    }

    @Test
    void foldLeftWithColonPartialFunction() {
        rewriteRun(
          scala(
            """
            val x = List(1, 2, 3).foldLeft(0):
              case (acc, n) if n > 0 => acc + n
              case (acc, _) => acc
            """
          )
        );
    }

    @Test
    void curriedMethodWithColonLambda() {
        rewriteRun(
          scala(
            """
            val x = List(1, 2, 3).foldLeft(0): (acc, n) =>
              acc + n
            """
          )
        );
    }

    @Test
    void chainedMethodWithColonLambda() {
        rewriteRun(
          scala(
            """
            val x = List(1, 2).map: i =>
              i + 1
            """
          )
        );
    }

    @Test
    void topLevelMethodWithColonLambda() {
        rewriteRun(
          scala(
            """
            def f(g: Int => Int): Int = g(1)
            val x = f: i =>
              i + 1
            """
          )
        );
    }

    @Test
    void chainedMethodWithColonPartialFunction() {
        rewriteRun(
          scala(
            """
            val x = List(1, 2).map:
              case 1 => "one"
              case _ => "other"
            """
          )
        );
    }

    @Test
    void colonArgWithMultilineBlock() {
        rewriteRun(
          scala(
            """
            def f(body: => Int): Int = body
            val x = f:
              val y = 1
              y + 2
            """
          )
        );
    }

    @Test
    void typeApplyMethodWithColonArg() {
        rewriteRun(
          scala(
            """
            def f[A](g: A => A): Int = 0
            val x = f[Int]:
              n => n + 1
            """
          )
        );
    }

    @Test
    void contextFunctionWithWildcardParam() {
        rewriteRun(
          scala(
            """
            val f: Int ?=> Int = _ ?=> 1
            """
          )
        );
    }

    @Test
    void contextFunctionWithNamedParam() {
        rewriteRun(
          scala(
            """
            val f: Int ?=> Int = x ?=> x + 1
            """
          )
        );
    }

    @Test
    void nestedColonArgLambdas() {
        rewriteRun(
          scala(
            """
            def f(g: Int => Int => Int): Int = 0
            val x = f: a =>
              b =>
                a + b
            """
          )
        );
    }

    @Test
    void chainedPackageClauses() {
        rewriteRun(
          scala(
            """
            package org.example

            // the inner package
            package  a.`type`
            package c

            import scala.collection.mutable

            class A { def twice(x: Int): Int = x * 2 }
            """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getPackageDeclaration().getPackageName()).isEqualTo("org.example.a.type.c");
                assertThat(cu.getImports()).hasSize(1);
                assertThat(cu.getClasses()).singleElement().satisfies(c ->
                  assertThat(c.getType().getFullyQualifiedName()).isEqualTo("org.example.a.type.c.A"));
            })
          )
        );
    }

    @Test
    void chainedPackageClausesOnOneLine() {
        rewriteRun(
          scala(
            """
            package a; package b; class A
            """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getPackageDeclaration().getPackageName()).isEqualTo("a.b"))
          )
        );
    }

    @Test
    void indentedPackageAfterPackageClause() {
        rewriteRun(
          scala(
            """
            package a
            package b:
              class A
            """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getClasses()).hasSize(1))
          )
        );
    }

    @Test
    void twoBracedPackages() {
        rewriteRun(
          scala(
            """
            package a {
              val x = 42
            }

            package b {
              val y = 1
            }
            """
          )
        );
    }

    @Test
    void indentedPackagesNextToOtherStatements() {
        rewriteRun(
          scala(
            """
            object First

            package a.b /* : */ :
              class A

              package c:
                val x = 42
              end c
            end b

            package d:
              val y = 1

            @main def run = println(a.b.c.x)
            """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getStatements()).hasSize(4);
                S.PackageDeclaration ab = (S.PackageDeclaration) cu.getStatements().get(1);
                assertThat(ab.getName().getPackageName()).isEqualTo("a.b");
                assertThat(ab.getBody().getStatements()).hasSize(2)
                  .last().isInstanceOf(S.PackageDeclaration.class);
                assertThat(((S.PackageDeclaration) cu.getStatements().get(2)).getBody().getStatements()).hasSize(1);
            })
          )
        );
    }

    @Test
    void packagesInsideAnIndentedPackage() {
        rewriteRun(
          scala(
            """
            package outer:
              package inner:
                val x = 1
              package braced {
                val y = 2
              }
              end braced
            end outer
            """
          )
        );
    }

    @Test
    void spaceBeforePackageName() {
        rewriteRun(
          scala(
            """
            package  a
            package /* b */ b

            object First

            package /* c */ c:
              class C

            package  d {
              class D
            }
            """
          )
        );
    }

    @Test
    void nestedBracedPackages() {
        rewriteRun(
          scala(
            """
            package outer {
              package inner {
                val x = 1
              }

              val y = 2
            }
            """
          )
        );
    }

    @Test
    void classUsingAnonymousContextParameter() {
        rewriteRun(
          scala(
            """
            class Divider(using Executor)
            """
          )
        );
    }

    @Test
    void packageThenAnnotatedClass() {
        rewriteRun(
          scala(
            """
            package foo.bar
            @scala.annotation.meta.field
            case class ConfigProperty(key: String, defaultValue: Object = null) extends scala.annotation.Annotation
            """
          )
        );
    }

    @Test
    void packageThenAnnotatedObject() {
        rewriteRun(
          scala(
            """
            package foo.bar
            @deprecated
            object Logging
            """
          )
        );
    }

    @Test
    void packageThenAnnotatedVal() {
        rewriteRun(
          scala(
            """
            package foo.bar
            @deprecated
            val x = 1
            """
          )
        );
    }

    @Test
    void packageThenBlankLineThenAnnotatedClass() {
        rewriteRun(
          scala(
            """
            package foo.bar

            @deprecated
            class Logging
            """
          )
        );
    }

    @Test
    void docCommentOnAnnotatedClassBelongsToTheClass() {
        rewriteRun(
          scala(
            """
            package foo.bar
            /** A trait. */
            @deprecated
            trait Logging
            """,
            spec -> spec.afterRecipe(cu -> {
                J.ClassDeclaration logging = (J.ClassDeclaration) cu.getStatements().get(0);
                assertThat(logging.getComments()).hasSize(1);
                assertThat(logging.getPrefix().getWhitespace()).isEqualTo("\n");
                assertThat(logging.getLeadingAnnotations().get(0).getPrefix().getWhitespace()).isEmpty();
            })
          )
        );
    }

    @Test
    void semicolonSeparatedTopLevelValues() {
        rewriteRun(
            scala(
                """
                val a = 1; val b = 2
                """
            )
        );
    }

    @Test
    void semicolonSeparatedTopLevelDefinitions() {
        rewriteRun(
            scala(
                """
                trait T; class A; object O extends T
                """
            )
        );
    }

    @Test
    void semicolonSeparatedTopLevelImports() {
        rewriteRun(
            scala(
                """
                import scala.util.Try; import scala.util.Success; class A
                """
            )
        );
    }

    @Test
    void semicolonSeparatedTopLevelStatementsAfterPackage() {
        rewriteRun(
            scala(
                """
                package p

                class A; class B
                """
            )
        );
    }

    @Test
    void semicolonOnOwnLineBetweenTopLevelStatements() {
        rewriteRun(
            scala(
                """
                object O
                ;
                object P
                """
            )
        );
    }

    @Test
    void leadingSemicolonInFile() {
        rewriteRun(
            scala(
                """
                ; class A
                """
            )
        );
    }

    @Test
    void emptyStatementsInBracedPackage() {
        rewriteRun(
            scala(
                """
                package p { ; class A;; class B; }
                """
            )
        );
    }

    @Test
    void withClassesAppendsClassesBeyondTheExistingOnes() {
        ScalaParser parser = ScalaParser.builder().classpath(JavaParser.runtimeClasspath()).build();
        S.CompilationUnit one = (S.CompilationUnit) parser.parse("class A").toList().getFirst();
        S.CompilationUnit two = (S.CompilationUnit) parser.parse("class A\nclass B").toList().getFirst();

        S.CompilationUnit cu = one.withClasses(two.getClasses());

        assertThat(cu.printAll()).isEqualTo("class A\nclass B");
    }
}
