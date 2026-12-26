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
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.search.FindTypes;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.scala.marker.FunctionApplication;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class FindTypesTest implements RewriteTest {

    @Test
    void companionApplyAndDeclaredType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("scala.collection.mutable..*", false)),
          scala(
            """
              import scala.collection.mutable
              object A {
                val a: mutable.ArrayBuffer[Int] = null
                val m = scala.collection.mutable.Map[String, Int]()
                val b = mutable.ArrayBuffer[Int]()
              }
              """,
            """
              import scala.collection.mutable
              object A {
                val a: /*~~>*/mutable.ArrayBuffer[Int] = null
                val m = /*~~>*/scala.collection.mutable.Map[String, Int]()
                val b = /*~~>*/mutable.ArrayBuffer[Int]()
              }
              """
          )
        );
    }

    @Test
    void exactCompanionType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("scala.collection.mutable.Map", false)),
          scala(
            """
              object A {
                val m = scala.collection.mutable.Map[String, Int]()
              }
              """,
            """
              object A {
                val m = /*~~>*/scala.collection.mutable.Map[String, Int]()
              }
              """
          )
        );
    }

    @Test
    void companionTypesInUse() {
        rewriteRun(
          scala(
            """
              import scala.collection.mutable
              object A {
                val m = scala.collection.mutable.Map[String, Int]()
                val b = mutable.ArrayBuffer[Int]()
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getTypesInUse().getTypesInUse())
                  .filteredOn(JavaType.FullyQualified.class::isInstance)
                  .map(t -> ((JavaType.FullyQualified) t).getFullyQualifiedName())
                  .contains("scala.collection.mutable.Map", "scala.collection.mutable.ArrayBuffer");
                assertThat(invocations(cu)).hasSize(2).allSatisfy(method -> {
                    assertThat(method.getSimpleName()).isEqualTo("apply");
                    assertThat(method.getMarkers().findFirst(FunctionApplication.class)).isPresent();
                    assertThat(TypeUtils.asFullyQualified(method.getSelect().getType()).getFullyQualifiedName())
                      .isIn("scala.collection.mutable.Map", "scala.collection.mutable.ArrayBuffer");
                    assertThat(method.getName().getType()).isSameAs(method.getMethodType());
                    assertThat(method.getMethodType().getDeclaringType().getFullyQualifiedName())
                      .isIn("scala.collection.MapFactory$Delegate", "scala.collection.IterableFactory");
                });
            })
          )
        );
    }

    @Test
    void standardCompanions() {
        rewriteRun(
          spec -> spec.recipes(
            new FindTypes("scala.collection.immutable.List", false),
            new FindTypes("scala.collection.immutable.Set", false),
            new FindTypes("scala.Some", false)),
          scala(
            """
              object A {
                val xs = List(1, 2)
                val ys = Set[Int](1, 2)
                val z = Some(1)
              }
              """,
            """
              object A {
                val xs = /*~~>*/List(1, 2)
                val ys = /*~~>*/Set[Int](1, 2)
                val z = /*~~>*/Some(1)
              }
              """
          )
        );
    }

    @Test
    void explicitApply() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("scala.collection.mutable.Map", false)),
          scala(
            """
              object A {
                val m = scala.collection.mutable.Map.apply[String, Int]()
              }
              """,
            """
              object A {
                val m = /*~~>*/scala.collection.mutable.Map.apply[String, Int]()
              }
              """
          )
        );
    }

    @Test
    void valueApplicationDoesNotReferenceItsReturnType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("scala.collection.mutable.Map", false)),
          scala(
            """
              object A {
                val factory = () => scala.collection.mutable.Map.empty[String, Int]
                val m = factory()
              }
              """,
            """
              object A {
                val factory = () => /*~~>*/scala.collection.mutable.Map.empty[String, Int]
                val m = factory()
              }
              """
          )
        );
    }

    @Test
    void localValueNamedLikeCompanionKeepsItsVariableType() {
        rewriteRun(
          scala(
            """
              object A {
                val List = scala.collection.immutable.List
                val xs = List(1)
                val ys = List[Int](1)
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(invocations(cu)).hasSize(2).allSatisfy(method ->
              assertThat(method.getSelect()).isInstanceOfSatisfying(J.Identifier.class, receiver -> {
                  assertThat(receiver.getFieldType()).isNotNull();
                  assertThat(TypeUtils.isOfClassType(receiver.getType(), "scala.collection.immutable.List$")).isTrue();
              })))
          )
        );
    }

    @Test
    void userDefinedCompanionReturningAnotherType() {
        rewriteRun(
          spec -> spec.recipe(new FindTypes("example.Factory", false)),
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
                val x = /*~~>*/Factory(1)
                val y = /*~~>*/example.Factory[String]("a")
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(cu.getTypesInUse().hasType("example.Factory", false)).isTrue())
          )
        );
    }

    @Test
    void thisInsideCompanionObjectKeepsModuleType() {
        rewriteRun(
          scala(
            """
              package example
              class Foo
              object Foo {
                def bar(x: Int): Int = x
                def baz: Int = this.bar(1)
                def qux: Int = Foo.this.bar(1)
              }
              """,
            spec -> spec.afterRecipe(cu -> assertThat(invocations(cu)).hasSize(2).allSatisfy(method ->
              assertThat(TypeUtils.isOfClassType(method.getSelect().getType(), "example.Foo")).isFalse()))
          )
        );
    }

    private static List<J.MethodInvocation> invocations(J tree) {
        List<J.MethodInvocation> invocations = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                invocations.add(method);
                return super.visitMethodInvocation(method, p);
            }
        }.visit(tree, 0);
        return invocations;
    }
}
