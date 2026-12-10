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
package org.openrewrite.scala.tree;

import org.junit.jupiter.api.Test;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.marker.UnderscoreWildcard;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class WildcardTest implements RewriteTest {

    @Test
    void unboundedUnderscore() {
        rewriteRun(
          scala(
            """
              object Test {
                def process(list: List[_]): Int = list.size
              }
              """,
            wildcards(ws -> {
                assertThat(ws).singleElement().satisfies(w -> {
                    assertThat(w.getBound()).isNull();
                    assertThat(w.getBoundedType()).isNull();
                    assertThat(w.getMarkers().findFirst(UnderscoreWildcard.class)).isPresent();
                });
            })
          )
        );
    }

    @Test
    void unboundedQuestionMark() {
        rewriteRun(
          scala(
            """
              object Test {
                def process(list: List[?]): Int = list.size
              }
              """,
            wildcards(ws -> {
                assertThat(ws).singleElement().satisfies(w -> {
                    assertThat(w.getBound()).isNull();
                    assertThat(w.getBoundedType()).isNull();
                    assertThat(w.getMarkers().findFirst(UnderscoreWildcard.class)).isEmpty();
                });
            })
          )
        );
    }

    @Test
    void upperBound() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(list: List[_ <: Number]): Int = list.size
                def b(list: List[? <: Number]): Int = list.size
              }
              """,
            wildcards(ws -> {
                assertThat(ws).hasSize(2).allSatisfy(w -> {
                    assertThat(w.getBound()).isEqualTo(J.Wildcard.Bound.Extends);
                    assertThat(w.getBoundedType()).isInstanceOf(J.Identifier.class);
                    assertThat(((J.Identifier) w.getBoundedType()).getSimpleName()).isEqualTo("Number");
                    assertThat(((J.Identifier) w.getBoundedType()).getType())
                      .satisfies(t -> assertThat(t).isInstanceOf(JavaType.FullyQualified.class));
                });
                assertThat(ws.get(0).getMarkers().findFirst(UnderscoreWildcard.class)).isPresent();
                assertThat(ws.get(1).getMarkers().findFirst(UnderscoreWildcard.class)).isEmpty();
            })
          )
        );
    }

    @Test
    void lowerBound() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(list: java.util.List[_ >: Integer]): Int = list.size
                def b(list: java.util.List[? >: Integer]): Int = list.size
              }
              """,
            wildcards(ws -> assertThat(ws).hasSize(2).allSatisfy(w -> {
                assertThat(w.getBound()).isEqualTo(J.Wildcard.Bound.Super);
                assertThat(w.getBoundedType()).isInstanceOf(J.Identifier.class);
                assertThat(((J.Identifier) w.getBoundedType()).getSimpleName()).isEqualTo("Integer");
            }))
          )
        );
    }

    @Test
    void whitespaceAndComments() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(list: List[ _ ]): Int = list.size
                def b(list: List[_/*c1*/<:/*c2*/Number]): Int = list.size
                def c(list: java.util.List[  ?   >:   Integer  ]): Int = list.size
              }
              """,
            wildcards(ws -> assertThat(ws).hasSize(3))
          )
        );
    }

    @Test
    void nestedAndParameterizedBounds() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(m: Map[String, List[_ <: Number]]): Int = m.size
                def b(list: List[_ <: Comparable[_]]): Int = list.size
                def c(list: List[_ <: java.io.Serializable]): Int = list.size
              }
              """,
            wildcards(ws -> {
                assertThat(ws).hasSize(4);
                assertThat(ws.get(1).getBoundedType()).isInstanceOf(J.ParameterizedType.class);
                assertThat(ws.get(2).getBound()).isNull();
                assertThat(ws.get(3).getBoundedType()).isInstanceOf(J.FieldAccess.class);
            })
          )
        );
    }

    @Test
    void typeArgumentsOutsideDeclarations() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(x: Any): Boolean = x.isInstanceOf[List[_]]
                def b(x: Any): Int = x match {
                  case l: List[?] => l.size
                  case m: Map[_, _ <: Number] => m.size
                  case _ => 0
                }
                val c = new java.util.ArrayList[_ <: Number]()
              }
              """,
            wildcards(ws -> assertThat(ws).hasSize(5))
          )
        );
    }

    @Test
    void typeParameterKindIsNotWildcard() {
        rewriteRun(
          scala(
            """
              trait Functor[F[_]] {
                def map[A, B](fa: F[A])(f: A => B): F[B]
              }
              """,
            wildcards(ws -> assertThat(ws).isEmpty())
          )
        );
    }

    @Test
    void lowerAndUpperBound() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(list: java.util.List[_ >: Integer <: Number]): Int = list.size
                def b(list: java.util.List[? >: Integer <: Number]): Int = list.size
              }
              """,
            doubleBoundedWildcards(ws -> {
                assertThat(ws).hasSize(2).allSatisfy(w -> {
                    assertThat(w.getLowerBound()).isInstanceOf(J.Identifier.class);
                    assertThat(((J.Identifier) w.getLowerBound()).getSimpleName()).isEqualTo("Integer");
                    assertThat(w.getUpperBound()).isInstanceOf(J.Identifier.class);
                    assertThat(((J.Identifier) w.getUpperBound()).getSimpleName()).isEqualTo("Number");
                });
                assertThat(ws.get(0).getMarkers().findFirst(UnderscoreWildcard.class)).isPresent();
                assertThat(ws.get(1).getMarkers().findFirst(UnderscoreWildcard.class)).isEmpty();
            })
          )
        );
    }

    @Test
    void lowerAndUpperBoundWithWhitespaceAndComments() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(list: java.util.List[ _  >:/*lo*/Integer   <:  /*hi*/ Number ]): Int = list.size
                def b(list: java.util.List[? >:Integer<:Number]): Int = list.size
              }
              """,
            doubleBoundedWildcards(ws -> assertThat(ws).hasSize(2))
          )
        );
    }

    @Test
    void lowerAndUpperBoundNestedAndParameterized() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(m: java.util.Map[_ >: Integer <: Number, List[_ <: Number]]): Int = m.size
                def b(list: java.util.List[_ >: Null <: Comparable[_ >: Integer <: Number]]): Int = list.size
              }
              """,
            doubleBoundedWildcards(ws -> {
                assertThat(ws).hasSize(3);
                assertThat(ws.get(1).getUpperBound()).isInstanceOf(J.ParameterizedType.class);
            })
          )
        );
    }

    @Test
    void changeTypeReachesBothBounds() {
        rewriteRun(
          spec -> spec.recipe(new ChangeType("java.util.ArrayList", "java.util.LinkedList", true)),
          scala(
            """
              import java.util.ArrayList

              object Test {
                def a(l: java.util.List[_ >: ArrayList[String] <: java.util.AbstractList[String]]): Int = l.size
                def b(l: java.util.List[_ >: Null <: ArrayList[String]]): Int = l.size
              }
              """,
            """
              import java.util.LinkedList

              object Test {
                def a(l: java.util.List[_ >: LinkedList[String] <: java.util.AbstractList[String]]): Int = l.size
                def b(l: java.util.List[_ >: Null <: LinkedList[String]]): Int = l.size
              }
              """
          )
        );
    }

    @Test
    void unmappableBoundRoundTrips() {
        rewriteRun(
          scala(
            """
              object Test {
                def a(list: List[_ <: [X] =>> List[X]]): Int = list.size
              }
              """
          )
        );
    }

    private static Consumer<SourceSpec<S.CompilationUnit>> wildcards(Consumer<List<J.Wildcard>> assertion) {
        return spec -> spec.afterRecipe(cu -> {
            List<J.Wildcard> found = new ArrayList<>();
            new ScalaIsoVisitor<Integer>() {
                @Override
                public J.Wildcard visitWildcard(J.Wildcard wildcard, Integer p) {
                    found.add(wildcard);
                    return super.visitWildcard(wildcard, p);
                }
            }.visit(cu, 0);
            assertion.accept(found);
        });
    }

    private static Consumer<SourceSpec<S.CompilationUnit>> doubleBoundedWildcards(Consumer<List<S.DoubleBoundedWildcard>> assertion) {
        return spec -> spec.afterRecipe(cu -> {
            List<S.DoubleBoundedWildcard> found = new ArrayList<>();
            new ScalaIsoVisitor<Integer>() {
                @Override
                public S.DoubleBoundedWildcard visitDoubleBoundedWildcard(S.DoubleBoundedWildcard wildcard, Integer p) {
                    found.add(wildcard);
                    return super.visitDoubleBoundedWildcard(wildcard, p);
                }
            }.visit(cu, 0);
            assertion.accept(found);
        });
    }
}
