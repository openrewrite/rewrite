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
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeTree;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.marker.TypeParameterVariance;
import org.openrewrite.test.RewriteTest;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class ParameterizedTypeTest implements RewriteTest {

    @Test
    void simpleParameterizedType() {
        rewriteRun(
          scala(
            """
            object Test {
              val list: List[String] = List("a", "b", "c")
            }
            """
          )
        );
    }

    @Test
    void arrayTypeAnnotationIsParameterizedType() {
        rewriteRun(
          scala(
            """
            object Test {
              val args: Array[String] = Array.empty[String]
            }
            """,
            spec -> spec.afterRecipe(cu -> {
                AtomicReference<TypeTree> typeExpression = new AtomicReference<>();

                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations multiVariable, Integer p) {
                        J.VariableDeclarations.NamedVariable variable = multiVariable.getVariables().get(0);
                        if ("args".equals(variable.getSimpleName())) {
                            typeExpression.set(multiVariable.getTypeExpression());
                        }
                        return super.visitVariableDeclarations(multiVariable, p);
                    }
                }.visit(cu, 0);

                assertThat(typeExpression.get())
                  .as("Array[String] should parse as a parameterized type annotation")
                  .isInstanceOf(J.ParameterizedType.class);

                J.ParameterizedType arrayType = (J.ParameterizedType) typeExpression.get();
                assertThat(arrayType.getClazz()).isInstanceOf(J.Identifier.class);
                assertThat(((J.Identifier) arrayType.getClazz()).getSimpleName()).isEqualTo("Array");
                assertThat(arrayType.getTypeParameters()).hasSize(1);
                assertThat(arrayType.getTypeParameters().get(0)).isInstanceOf(J.Identifier.class);
                assertThat(((J.Identifier) arrayType.getTypeParameters().get(0)).getSimpleName()).isEqualTo("String");
                assertThat(arrayType.getType()).isInstanceOf(JavaType.Array.class);
                JavaType.Array attributedType = (JavaType.Array) arrayType.getType();
                assertThat(attributedType.getElemType()).isInstanceOf(JavaType.FullyQualified.class);
                assertThat(((JavaType.FullyQualified) attributedType.getElemType()).getFullyQualifiedName())
                  .isEqualTo("java.lang.String");
            })
          )
        );
    }

    @Test
    void multipleTypeParameters() {
        rewriteRun(
          scala(
            """
            object Test {
              val map: Map[String, Int] = Map("one" -> 1, "two" -> 2)
            }
            """
          )
        );
    }

    @Test
    void nestedParameterizedTypes() {
        rewriteRun(
          scala(
            """
            object Test {
              val nested: List[Option[String]] = List(Some("a"), None, Some("b"))
            }
            """
          )
        );
    }

    @Test
    void parameterizedTypeInMethodSignature() {
        rewriteRun(
          scala(
            """
            object Test {
              def getList(): List[Int] = List(1, 2, 3)

              def processMap(m: Map[String, Any]): Unit = {
                println(m)
              }
            }
            """
          )
        );
    }

    @Test
    void parameterizedTypeInNew() {
        rewriteRun(
          scala(
            """
            object Test {
              val list = new ArrayList[String]()
              val map = new HashMap[Int, String]()
            }
            """
          )
        );
    }

    @Test
    void wildcardType() {
        rewriteRun(
          scala(
            """
            object Test {
              def process(list: List[_]): Unit = {
                println(list.size)
              }
            }
            """
          )
        );
    }

    @Test
    void boundedTypeParameters() {
        rewriteRun(
          scala(
            """
            object Test {
              def sort[T <: Comparable[T]](list: List[T]): List[T] = {
                list.sorted
              }
            }
            """
          )
        );
    }

    @Test
    void boundedTypeParameterWithContextBound() {
        rewriteRun(
          scala(
            """
            trait Actor
            trait ClassTag[T]
            trait Lower
            trait Upper

            class ActorRefProvider[T <: Actor: ClassTag]
            class UpperBound[T <: Upper: ClassTag]
            class LowerBound[T >: Lower: ClassTag]
            class LowerAndUpperBound[T >: Lower <: Upper: ClassTag]
            class MultipleContextBounds[T <: Upper: ClassTag: Ordering]
            """
          )
        );
    }

    @Test
    void varianceAnnotations() {
        rewriteRun(
          scala(
            """
            object Test {
              class Container[+T](value: T)
              class MutableContainer[-T]

              val container: Container[String] = new Container("test")
            }
            """
          )
        );
    }

    @Test
    void typeProjection() {
        rewriteRun(
          scala(
            """
            object Test {
              trait Outer {
                type Inner
              }

              def process(x: Outer#Inner): Unit = {}
            }
            """
          )
        );
    }

    @Test
    void typeArgumentsOnProjectionFromParameterizedType() {
        rewriteRun(
          scala(
            """
            class Outer[F] {
              class Inner[A, B]
            }

            object Test {
              def process(x: Outer[Int]#Inner[Int, String], y: Outer[Int]#Inner /* [ */ [Int, String]): Unit = {}
            }
            """
          )
        );
    }

    @Test
    void typeArgumentsOnQuotedName() {
        rewriteRun(
          scala(
            """
            class `a b`[T]

            object Test {
              def process(x: `a b`[Int], y: `a b` [Int]): Unit = {}
            }
            """
          )
        );
    }

    @Test
    void wildcardWithTypeParameters() {
        rewriteRun(
          scala(
            """
            trait Test[F[_[_], _], G[+_[_[_]]]] {
              def lift[H[_[_]]](x: Int): Int = x
            }
            """
          )
        );
    }

    @Test
    void higherKindedTypes() {
        rewriteRun(
          scala(
            """
            object Test {
              def transform[F[_], A, B](fa: F[A])(f: A => B): F[B] = ???
            }
            """
          )
        );
    }

    @Test
    void covariantHigherKindedTypeParameter() {
        rewriteRun(
          scala(
            """
            object Test {
              def lift[F[+_]](f: F[Int]): F[Int] = f
            }
            """
          )
        );
    }

    @Test
    void contravariantHigherKindedTypeParameter() {
        rewriteRun(
          scala(
            """
            object Test {
              def lift[F[-_]](f: F[Int]): F[Int] = f
            }
            """
          )
        );
    }

    @Test
    void nestedHigherKindedTypeParameterVariance() {
        rewriteRun(
          scala(
            """
            trait Test[F[ +_, -_, _ ], G[H[+_]]] {
              val x: Int = 1
            }
            """
          )
        );
    }

    @Test
    void whitespaceBetweenVarianceAndWildcard() {
        rewriteRun(
          scala(
            """
            object Test {
              def lift[F[+ _], G[- /* c */ _]](f: F[Int]): F[Int] = f
            }
            """
          )
        );
    }

    @Test
    void wildcardVarianceIsMarker() {
        rewriteRun(
          scala(
            """
            trait Test[F[+_, -_, _]] {
              val x: Int = 1
            }
            """,
            spec -> spec.afterRecipe(cu -> {
                java.util.List<String> variances = new java.util.ArrayList<>();
                new ScalaIsoVisitor<Integer>() {
                    @Override
                    public S.Wildcard visitWildcard(S.Wildcard wildcard, Integer p) {
                        variances.add(wildcard.getMarkers().findFirst(TypeParameterVariance.class)
                          .map(v -> v.isCovariant() ? "+" : "-")
                          .orElse(""));
                        return super.visitWildcard(wildcard, p);
                    }
                }.visit(cu, 0);
                assertThat(variances).containsExactly("+", "-", "");
            })
          )
        );
    }

    @Test
    void higherKindedUpperBound() {
        rewriteRun(
          scala(
            """
            trait F[CC[X] <: Iterable[X]]
            """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getStatements().getFirst()).isInstanceOf(J.ClassDeclaration.class);
                J.ClassDeclaration declaration = (J.ClassDeclaration) cu.getStatements().getFirst();
                J.TypeParameter parameter = declaration.getTypeParameters().getFirst();
                assertThat(parameter.getName()).isInstanceOfSatisfying(J.ParameterizedType.class, name -> {
                    assertThat(name.getClazz()).isInstanceOfSatisfying(J.Identifier.class, identifier ->
                      assertThat(identifier.getSimpleName()).isEqualTo("CC"));
                    assertThat(name.getTypeParameters()).singleElement()
                      .isInstanceOfSatisfying(J.Identifier.class, inner ->
                        assertThat(inner.getSimpleName()).isEqualTo("X"));
                });
                assertThat(parameter.getBounds()).singleElement()
                  .isInstanceOfSatisfying(J.TypeBound.class, bound -> {
                      assertThat(bound.getKind()).isEqualTo(J.TypeBound.Kind.Upper);
                      assertThat(bound.getBoundedType()).isInstanceOf(J.ParameterizedType.class);
                  });
            })
          )
        );
    }

    @Test
    void higherKindedLowerBound() {
        rewriteRun(
          scala(
            """
            def f[CC[X] >: Nil.type]: Int = 0
            """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getStatements().getFirst()).isInstanceOf(J.MethodDeclaration.class);
                J.MethodDeclaration declaration = (J.MethodDeclaration) cu.getStatements().getFirst();
                assertThat(declaration.getTypeParameters().getFirst().getBounds()).singleElement()
                  .isInstanceOfSatisfying(J.TypeBound.class, bound ->
                    assertThat(bound.getKind()).isEqualTo(J.TypeBound.Kind.Lower));
            })
          )
        );
    }

    @Test
    void higherKindedLowerAndUpperBounds() {
        rewriteRun(
          scala(
            """
            trait F[CC[X] >: List[X] <: Iterable[X]]
            """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getStatements().getFirst()).isInstanceOf(J.ClassDeclaration.class);
                J.ClassDeclaration declaration = (J.ClassDeclaration) cu.getStatements().getFirst();
                assertThat(declaration.getTypeParameters().getFirst().getBounds())
                  .allSatisfy(bound -> assertThat(bound).isInstanceOf(J.TypeBound.class))
                  .extracting(bound -> ((J.TypeBound) bound).getKind())
                  .containsExactly(J.TypeBound.Kind.Lower, J.TypeBound.Kind.Upper);
            })
          )
        );
    }

    @Test
    void higherKindedContextBound() {
        rewriteRun(
          scala(
            """
            trait Functor[F[_]]
            def f[F[_]: Functor]: Int = 0
            """,
            spec -> spec.afterRecipe(cu -> {
                assertThat(cu.getStatements().get(1)).isInstanceOf(J.MethodDeclaration.class);
                J.MethodDeclaration declaration = (J.MethodDeclaration) cu.getStatements().get(1);
                assertThat(declaration.getTypeParameters().getFirst().getBounds()).singleElement()
                  .isInstanceOfSatisfying(J.Identifier.class, bound ->
                    assertThat(bound.getSimpleName()).isEqualTo("Functor"));
            })
          )
        );
    }

    @Test
    void higherKindedTypeAndContextBounds() {
        rewriteRun(
          scala(
            """
            trait Functor[F[_]]
            def f[F[X] >: List[X] <: Iterable[X] : Functor]: Int = 0
            """
          )
        );
    }

    @Test
    void higherKindedTypeParamNotCrammedIntoIdentifier() {
        // visitTypeParameter — `F[_]` must be modeled as J.ParameterizedType, not crammed into the name
        assertNoTypeArgInIdentifier(
          """
          trait Functor[F[_]] {
            val x: Int = 1
          }
          """
        );
    }

    @Test
    void multipleHigherKindedParamsNotCrammedIntoIdentifier() {
        assertNoTypeArgInIdentifier(
          """
          trait Iso[F[_], G[_]] {
            val x: Int = 1
          }
          """
        );
    }

    private void assertNoTypeArgInIdentifier(String source) {
        rewriteRun(
          scala(
            source,
            spec -> spec.afterRecipe(cu -> {
                java.util.List<String> identifierNames = new java.util.ArrayList<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                        identifierNames.add(identifier.getSimpleName());
                        return super.visitIdentifier(identifier, p);
                    }
                }.visit(cu, 0);
                assertThat(identifierNames)
                  .as("higher-kinded type-param brackets should not be crammed into an identifier name")
                  .allSatisfy(name -> assertThat(name).doesNotContain("[", "]", "_"));
            })
          )
        );
    }

    @Test
    void significantCharactersInComments() {
        // visitAppliedTypeTree — `[` in block comment between type constructor and type args
        rewriteRun(
          scala(
            """
              val xs: List /* [ */ [Int] = List(1)
              """
          )
        );
    }
}
