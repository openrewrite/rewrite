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
package org.openrewrite.scala.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.RemoveAnnotation;
import org.openrewrite.java.RenameVariable;
import org.openrewrite.java.search.FindFieldsOfType;
import org.openrewrite.java.tree.J;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.format.AutoFormat;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ConstructorModifiersTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {
      "class A private (x: Int)",
      "class A  protected[b]  (x: Int , y: Int,\n)",
      "class A private /* a */ [b] (x: Int)",
      "class A[T] @Deprecated() private[this](val x: T)",
      "class A @Deprecated @Inject()(x: Int)(using y: Int) extends B",
      "class A /* a */ private /* b */ (x: Int) {\n  private val y = x\n}",
      "class A private extends B",
      "class A private",
      "class A private ()",
      "class A private { private def f = 1 }",
      "class A private:\n  def f = 1",
      "class A @Deprecated()\n  private (x: Int)",
      "enum A {\n  case C private (x: Int)\n}",
      "trait privateOrd\ngiven privateOrd with {}",
      "class A\nprivate class C"
    })
    void constructor(String declaration) {
        rewriteRun(
          scala(
            "package b\n\ntrait B\n" + declaration + "\n"
          )
        );
    }

    @Test
    void modifiersAndAnnotationsBelongToConstructor() {
        rewriteRun(
          scala(
            "class A @Deprecated() private (x: Int)",
            spec -> spec.afterRecipe(cu -> {
                J.ClassDeclaration a = cu.getClasses().get(0);
                assertThat(a.getModifiers()).isEmpty();
                assertThat(a.getLeadingAnnotations()).isEmpty();

                assertThat(a.getPrimaryConstructor()).singleElement().isInstanceOfSatisfying(J.MethodDeclaration.class, constructor -> {
                    assertThat(constructor.isConstructor()).isTrue();
                    assertThat(constructor.getMethodType()).hasToString("A{name=<constructor>,return=A,parameters=[int]}");
                    assertThat(constructor.getModifiers()).singleElement().extracting(J.Modifier::getType).isEqualTo(J.Modifier.Type.Private);
                    assertThat(constructor.getLeadingAnnotations()).singleElement().extracting(J.Annotation::getSimpleName).isEqualTo("Deprecated");
                    assertThat(constructor.getParameters()).singleElement().isInstanceOf(J.VariableDeclarations.class);
                });
            })
          )
        );
    }

    @Test
    void removeAnnotation() {
        rewriteRun(
          spec -> spec.recipe(new RemoveAnnotation("@java.lang.Deprecated")),
          scala(
            "class A @Deprecated() private extends B",
            "class A private extends B"
          )
        );
    }

    @Test
    void renameField() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaIsoVisitor<>() {
              @Override
              public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                  if ("x".equals(variable.getSimpleName())) {
                      doAfterVisit(new RenameVariable<>(variable, "y"));
                  }
                  return super.visitVariable(variable, ctx);
              }
          })),
          scala(
            "class A private (val x: Int) {\n  def f = x\n}",
            "class A private (val y: Int) {\n  def f = y\n}"
          )
        );
    }

    @Test
    void changeTypeOfClass() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("a.A", "a.B", false)),
          scala(
            "package a\nclass A private (x: Int)",
            "package a\nclass B private (x: Int)"
          )
        );
    }

    @Test
    void findField() {
        rewriteRun(
          spec -> spec.recipe(new FindFieldsOfType("java.io.File", null)),
          scala(
            "class A private (val x: java.io.File)",
            "class A private (/*~~>*/val x: java.io.File)"
          )
        );
    }

    @Test
    void autoFormat() {
        rewriteRun(
          spec -> spec.recipe(new AutoFormat()),
          scala(
            """
              class A @Deprecated() private (x: Int,y: Int)

              class B @Deprecated() private (
                    x: Int,
                    y: Int
              ) {
                def f = x
              }

              class C private extends D

              class E @Deprecated()
                  private (x: Int)
              """,
            """
              class A @Deprecated() private (x: Int, y: Int)

              class B @Deprecated() private (
                x: Int,
                y: Int
              ) {
                def f = x
              }

              class C private extends D

              class E @Deprecated()
                private (x: Int)
              """
          )
        );
    }
}
