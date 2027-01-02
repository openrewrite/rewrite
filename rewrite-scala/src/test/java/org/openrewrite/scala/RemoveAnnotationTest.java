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
import org.openrewrite.java.RemoveAnnotation;
import org.openrewrite.java.tree.J;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class RemoveAnnotationTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new RemoveAnnotation("@java.lang.Deprecated"));
    }

    @Test
    void keepsSpaceBetweenNameAndType() {
        rewriteRun(
          scala(
            """
              @Deprecated class A(x: Int, y: Int) {
                @Deprecated def f(x: Int): Int = List(x).map((i: Int) => i).head
                def g(@Deprecated x: Int) = x
                def h = {
                  @Deprecated var x: Int = 1
                  x
                }
              }
              """,
            """
              class A(x: Int, y: Int) {
                def f(x: Int): Int = List(x).map((i: Int) => i).head
                def g(x: Int) = x
                def h = {
                  var x: Int = 1
                  x
                }
              }
              """
          )
        );
    }

    @Test
    void fromParameter() {
        rewriteRun(
          scala(
            """
              class A(@Deprecated x: Int, @Deprecated var y: Int, @Deprecated private val z: Int) {
                def g(i: Int, @Deprecated x: Int) = x
                def h(@Deprecated @inline x: Int, @inline @Deprecated y: Int) = x
                def k(x: Int)(@Deprecated y: Int, @Deprecated z: Int) = x
              }
              class B private (@Deprecated x: Int)
              """,
            """
              class A(x: Int, var y: Int, private val z: Int) {
                def g(i: Int, x: Int) = x
                def h(@inline x: Int, @inline y: Int) = x
                def k(x: Int)(y: Int, z: Int) = x
              }
              class B private (x: Int)
              """
          )
        );
    }

    @Test
    void fromVar() {
        rewriteRun(
          scala(
            """
              class A {
                @Deprecated var x: Int = 1
                @Deprecated
                var y = 1
                @Deprecated private var z: Int = 1
              }
              """,
            """
              class A {
                var x: Int = 1
                var y = 1
                private var z: Int = 1
              }
              """
          )
        );
    }

    @Test
    void fromObject() {
        rewriteRun(
          scala(
            """
              @Deprecated object A {
                @Deprecated
                object B
                @Deprecated case object C
              }
              """,
            """
              object A {
                object B
                case object C
              }
              """
          )
        );
    }

    @Test
    void fromPrimaryConstructor() {
        rewriteRun(
          scala(
            """
              trait B
              class A @Deprecated() extends B
              class C @Deprecated() (x: Int)
              class D @Deprecated() private (x: Int)
              """,
            """
              trait B
              class A extends B
              class C (x: Int)
              class D private (x: Int)
              """,
            spec -> spec.afterRecipe(cu ->
              assertThat(cu.getClasses().get(2).getPrimaryConstructor()).singleElement().isInstanceOf(J.VariableDeclarations.class))
          )
        );
    }
}
