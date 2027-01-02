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
package org.openrewrite.scala;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.PathUtils;
import org.openrewrite.java.ChangeType;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class ChangeTypeTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.recipe(new ChangeType("java.util.ArrayList", "java.util.concurrent.CopyOnWriteArrayList", null));
    }

    @Test
    void companionApply() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("scala.collection.mutable.ArrayBuffer", "scala.collection.mutable.ListBuffer", true)),
          scala(
            """
              import scala.collection.mutable.ArrayBuffer
              object A {
                val xs = ArrayBuffer(1, 2)
                val ys = ArrayBuffer[Int](1, 2)
                val zs = scala.collection.mutable.ArrayBuffer[Int]()
              }
              """,
            """
              import scala.collection.mutable.ListBuffer

              object A {
                val xs = ListBuffer(1, 2)
                val ys = ListBuffer[Int](1, 2)
                val zs = ListBuffer[Int]()
              }
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource({
      "scala.collection.immutable.List, scala.collection.immutable.Vector, List, Vector",
      "scala.collection.immutable.Set, scala.collection.immutable.List, Set, List",
      "scala.Some, scala.Option, Some, Option"
    })
    void standardCompanionApply(String oldType, String newType, String oldName, String newName) {
        rewriteRun(
          spec -> spec.recipe(new ChangeType(oldType, newType, true)),
          scala(
            """
              object A {
                val x = %s(1)
                val y = %s[Int](1)
              }
              """.formatted(oldName, oldName),
            """
              object A {
                val x = %s(1)
                val y = %s[Int](1)
              }
              """.formatted(newName, newName)
          )
        );
    }

    @Test
    void userDefinedCompanionApply() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("example.Factory", "example.Replacement", true)),
          scala(
            """
              package example
              class Replacement
              object Replacement {
                def apply[A](a: A): Option[A] = Some(a)
              }
              """
          ),
          scala(
            """
              package example
              class Factory
              object Factory {
                def apply[A](a: A): Option[A] = Some(a)
              }
              object A {
                val x = Factory(1)
                val y = example.Factory[String]("a")
              }
              """,
            """
              package example
              class Factory
              object Factory {
                def apply[A](a: A): Option[A] = Some(a)
              }
              object A {
                val x = Replacement(1)
                val y = Replacement[String]("a")
              }
              """
          )
        );
    }

    @Test
    void importOfTheTypeIsReplacedAmongTheLeadingImports() {
        rewriteRun(
          scala(
            """
              import java.util.ArrayList

              class A {
                val a = new ArrayList[String]()
              }
              """,
            """
              import java.util.concurrent.CopyOnWriteArrayList

              class A {
                val a = new CopyOnWriteArrayList[String]()
              }
              """
          ),

          scala(
            """
              class B
              import java.util.ArrayList
              class C {
                val a = new ArrayList[String]()
              }
              """,
            """
              import java.util.concurrent.CopyOnWriteArrayList

              class B
              class C {
                val a = new CopyOnWriteArrayList[String]()
              }
              """
          )
        );
    }

    @Test
    void selectorMovesToTargetPackage() {
        rewriteRun(
          scala(
            """
              import java.util.{ArrayList, Map}

              class A {
                val a = new ArrayList[String]()
                val m: Map[String, String] = null
              }
              """,
            """
              import java.util.Map
              import java.util.concurrent.CopyOnWriteArrayList

              class A {
                val a = new CopyOnWriteArrayList[String]()
                val m: Map[String, String] = null
              }
              """
          )
        );
    }

    @Test
    void selectorStaysInSamePackage() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", null)),
          scala(
            """
              import java.util.{ArrayList, Map}

              class A {
                val a = new ArrayList[String]()
                val m: Map[String, String] = null
              }
              """,
            """
              import java.util.{LinkedList, Map}

              class A {
                val a = new LinkedList[String]()
                val m: Map[String, String] = null
              }
              """
          )
        );
    }

    @Test
    void renamingSelectorKeepsAlias() {
        rewriteRun(
          scala(
            """
              import java.util.{ArrayList => AL}

              class A {
                val a = new AL[String]()
              }
              """,
            """
              import java.util.concurrent.{CopyOnWriteArrayList => AL}

              class A {
                val a = new AL[String]()
              }
              """
          )
        );
    }

    @Test
    void importInClassBody() {
        rewriteRun(
          scala(
            """
              class A {
                import java.util.ArrayList
                val a = new ArrayList[String]()
              }
              """,
            """
              import java.util.concurrent.CopyOnWriteArrayList

              class A {
                val a = new CopyOnWriteArrayList[String]()
              }
              """
          )
        );
    }

    @Test
    void wildcardStillInUse() {
        rewriteRun(
          scala(
            """
              import java.util._

              class A {
                val a = new ArrayList[String]()
                val m: Map[String, String] = null
              }
              """,
            """
              import java.util._
              import java.util.concurrent.CopyOnWriteArrayList

              class A {
                val a = new CopyOnWriteArrayList[String]()
                val m: Map[String, String] = null
              }
              """
          )
        );
    }

    @Test
    void sameSimpleNameInAnotherPackage() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.List", "scala.collection.immutable.List", null)),
          scala(
            """
              import java.util.{List, Map}

              class A {
                val a: List[String] = null
                val m: Map[String, String] = null
              }
              """,
            """
              import java.util.Map

              class A {
                val a: List[String] = null
                val m: Map[String, String] = null
              }
              """
          )
        );
    }

    @Test
    void renamingTheDefinitionMovesTheFile() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("a.Foo", "b.Bar", null)),
          scala(
            """
              package a

              class Foo
              """,
            """
              package b

              class Bar
              """,
            spec -> spec.path("a/Foo.scala").afterRecipe(cu ->
              assertThat(PathUtils.separatorsToUnix(cu.getSourcePath().toString())).isEqualTo("b/Bar.scala"))
          )
        );
    }

    @Test
    void typeAliasRightHandSide() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.LinkedList", "java.util.ArrayList", true)),
          scala(
            """
              object T {
                type L = java.util.LinkedList[String]
                val x: java.util.LinkedList[String] = null
              }
              """,
            """
              import java.util.ArrayList

              object T {
                type L = ArrayList[String]
                val x: ArrayList[String] = null
              }
              """
          )
        );
    }

    @Test
    void changesTypeInTypeParameterBounds() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.LinkedList", "java.util.ArrayList", true)),
          scala(
            """
              import java.util.LinkedList

              object T {
                def f[A <: LinkedList[String]](a: A): A = a
                def g[A >: LinkedList[String]](a: A): A = a
              }
              """,
            """
              import java.util.ArrayList

              object T {
                def f[A <: ArrayList[String]](a: A): A = a
                def g[A >: ArrayList[String]](a: A): A = a
              }
              """
          )
        );
    }

    @Test
    void keepsPackageClauseAroundPackageOfMovedType() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("org.old.app.A", "org.old.web.A", false)),
          scala(
            """
              package org.old
              package app

              class A
              """,
            """
              package org.old
              package web

              class A
              """,
            spec -> spec.path("org/old/app/A.scala")
          )
        );
    }
}
