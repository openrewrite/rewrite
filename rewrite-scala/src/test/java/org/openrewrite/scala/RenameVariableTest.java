/*
 * Copyright 2027 the original author or authors.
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

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.RenameVariable;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

class RenameVariableTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                if ("renamed".equals(variable.getSimpleName()) && variable.getInitializer() == null) {
                    doAfterVisit(new RenameVariable<>(variable, "z"));
                }
                return super.visitVariable(variable, ctx);
            }
        }));
    }

    @Test
    void constructorParameterInSupertypeArguments() {
        rewriteRun(
          scala(
            """
              class B(i: Int)
              trait C(i: Int)
              class A(renamed: Int) extends B(renamed) with C(renamed + 1)
              class P private (renamed: Int) extends B(renamed)
              """,
            """
              class B(i: Int)
              trait C(i: Int)
              class A(z: Int) extends B(z) with C(z + 1)
              class P private (z: Int) extends B(z)
              """
          )
        );
    }

    @Test
    void supertypeArgumentDoesNotReadMember() {
        rewriteRun(
          scala(
            """
              class B(i: Int)
              object O {
                val renamed = 1
                abstract class A(y: Int) extends B(renamed) {
                  val renamed: Int
                }
              }
              """,
            """
              class B(i: Int)
              object O {
                val renamed = 1
                abstract class A(y: Int) extends B(renamed) {
                  val z: Int
                }
              }
              """
          )
        );
    }

    @Test
    void parameterInDefaultValues() {
        rewriteRun(
          scala(
            """
              class A(renamed: Int)(y: Int = renamed)
              class P private (renamed: Int)(y: Int = renamed)
              object O {
                def f(renamed: Int)(y: Int = renamed) = y
              }
              """,
            """
              class A(z: Int)(y: Int = z)
              class P private (z: Int)(y: Int = z)
              object O {
                def f(z: Int)(y: Int = z) = y
              }
              """
          )
        );
    }

    @Test
    void defaultValueInSameClauseReadsOuterField() {
        rewriteRun(
          scala(
            """
              object O {
                val renamed = 1
                class A(renamed: Int, y: Int = renamed)
                def f(renamed: Int, y: Int = renamed) = y
              }
              """,
            """
              object O {
                val renamed = 1
                class A(z: Int, y: Int = renamed)
                def f(z: Int, y: Int = renamed) = y
              }
              """
          )
        );
    }

    @Test
    void constructorParameterSelectedFromInstance() {
        rewriteRun(
          scala(
            """
              class A(val renamed: Int) {
                def sum(other: A) = other.renamed + this.renamed
              }
              object O {
                def f(a: A) = a.renamed
              }
              """,
            """
              class A(val z: Int) {
                def sum(other: A) = other.z + this.z
              }
              object O {
                def f(a: A) = a.z
              }
              """
          )
        );
    }

    @Test
    void defaultValueInSameClauseReadsOuterLocal() {
        rewriteRun(
          scala(
            """
              object O {
                def g(x: Int) = {
                  val renamed = x
                  class A(renamed: Int, y: Int = renamed)
                  new A(1)
                }
              }
              """,
            """
              object O {
                def g(x: Int) = {
                  val renamed = x
                  class A(z: Int, y: Int = renamed)
                  new A(1)
                }
              }
              """
          )
        );
    }

    @Test
    void inheritedFieldOfSameNameSelectedFromInstance() {
        rewriteRun(
          scala(
            """
              class B(val x: Int) {
                val renamed = x
              }
              class A(renamed: Int) extends B(renamed)
              object O {
                def f(a: A) = a.renamed
              }
              """,
            """
              class B(val x: Int) {
                val renamed = x
              }
              class A(z: Int) extends B(z)
              object O {
                def f(a: A) = a.renamed
              }
              """
          )
        );
    }

    @Test
    void constructorParameterSelectedFromSubclass() {
        rewriteRun(
          scala(
            """
              class A(val renamed: Int)
              class S extends A(1)
              object O {
                def f(s: S) = s.renamed
              }
              """,
            """
              class A(val z: Int)
              class S extends A(1)
              object O {
                def f(s: S) = s.z
              }
              """
          )
        );
    }

    @Test
    void namedArgumentKeepsNameOfItsParameter() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
              @Override
              public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, ExecutionContext ctx) {
                  return "A".equals(classDecl.getSimpleName()) ? super.visitClassDeclaration(classDecl, ctx) : classDecl;
              }

              @Override
              public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                  if ("renamed".equals(variable.getSimpleName())) {
                      doAfterVisit(new RenameVariable<>(variable, "z"));
                  }
                  return super.visitVariable(variable, ctx);
              }
          })),
          scala(
            """
              class B(renamed: Int)
              class A(renamed: Int)(b: B = new B(renamed = renamed)) extends B(renamed = renamed)
              """,
            """
              class B(renamed: Int)
              class A(z: Int)(b: B = new B(renamed = z)) extends B(renamed = z)
              """
          )
        );
    }

    @Test
    void qualifierOfMemberNamedClass() {
        rewriteRun(
          scala(
            """
              class Html(val `class`: List[String])
              object O {
                def f(renamed: Html) = renamed.`class`
              }
              """,
            """
              class Html(val `class`: List[String])
              object O {
                def f(z: Html) = z.`class`
              }
              """
          )
        );
    }
}
