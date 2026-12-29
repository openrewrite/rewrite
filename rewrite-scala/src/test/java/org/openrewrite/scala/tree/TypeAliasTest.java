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
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.ScalaVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

class TypeAliasTest implements RewriteTest {

    @Test
    void alias() {
        rewriteRun(
          scala(
            """
              object T {
                type Str = String
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> assertThat(aliases).singleElement().satisfies(a -> {
                assertThat(a.getName().getSimpleName()).isEqualTo("Str");
                assertThat(a.getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("type");
                assertThat(a.getTypeParameters()).isNull();
                assertThat(a.getLowerBound()).isNull();
                assertThat(a.getUpperBound()).isNull();
                assertThat(a.getInitializer()).isInstanceOf(J.Identifier.class);
                assertThat(((J.Identifier) a.getInitializer()).getSimpleName()).isEqualTo("String");
                assertThat(a.getType()).isInstanceOf(JavaType.FullyQualified.class);
                assertThat(((JavaType.FullyQualified) a.getType()).getFullyQualifiedName()).isEqualTo("java.lang.String");
            })))
          )
        );
    }

    @Test
    void parameterizedAlias() {
        rewriteRun(
          scala(
            """
              object T {
                type Pair[A] = (A, A)
                type F[+A, -B] = A => B
                type K[F[_]] = F[Int]
                type M[ K , V ] = Map[K, V]
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(4);
                assertThat(aliases.get(0).getTypeParameters()).hasSize(1);
                assertThat(aliases.get(0).getInitializer()).isInstanceOf(S.TupleType.class);
                assertThat(aliases.get(1).getTypeParameters()).hasSize(2);
                assertThat(aliases.get(1).getInitializer()).isInstanceOf(S.FunctionType.class);
                assertThat(aliases.get(2).getTypeParameters()).singleElement()
                  .satisfies(tp -> assertThat(tp.getName()).isInstanceOf(J.ParameterizedType.class));
                assertThat(aliases.get(3).getTypeParameters()).hasSize(2);
            }))
          )
        );
    }

    @Test
    void boundedTypeParameter() {
        rewriteRun(
          scala(
            """
              object T {
                type Sorted[A <: Comparable[A]] = List[A]
              }
              """
          )
        );
    }

    @Test
    void abstractMember() {
        rewriteRun(
          scala(
            """
              trait T {
                type A
                type F[_]
                type G[X] <: Iterable[X]
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(3);
                assertThat(aliases.get(0).getInitializer()).isNull();
                assertThat(aliases.get(0).getUpperBound()).isNull();
                assertThat(aliases.get(1).getTypeParameters()).hasSize(1);
                assertThat(aliases.get(2).getTypeParameters()).hasSize(1);
                assertThat(aliases.get(2).getUpperBound()).isInstanceOf(J.ParameterizedType.class);
            }))
          )
        );
    }

    @Test
    void boundedAbstractMember() {
        rewriteRun(
          scala(
            """
              trait T {
                type U <: AnyRef
                type L >: Null
                type B >: Null <: AnyRef
                type C   >:   Null   <:   AnyRef
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(4);
                assertThat(aliases.get(0).getLowerBound()).isNull();
                assertThat(((J.Identifier) aliases.get(0).getUpperBound()).getSimpleName()).isEqualTo("AnyRef");
                assertThat(((J.Identifier) aliases.get(1).getLowerBound()).getSimpleName()).isEqualTo("Null");
                assertThat(aliases.get(1).getUpperBound()).isNull();
                assertThat(aliases.get(2).getLowerBound()).isNotNull();
                assertThat(aliases.get(2).getUpperBound()).isNotNull();
                assertThat(aliases.get(2).getInitializer()).isNull();
            }))
          )
        );
    }

    @Test
    void modifiersAndAnnotations() {
        rewriteRun(
          scala(
            """
              trait Base {
                type T
              }
              object O extends Base {
                private type P = Int
                protected[O] type Q = Int
                override type T = Int
                final type F = Int
                opaque type Id = Long
                @deprecated type D = Int
                @deprecated("old", "1.0")
                private  opaque  type E = Int
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(8);
                assertThat(aliases.get(1).getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("private", "type");
                assertThat(aliases.get(2).getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("protected[O]", "type");
                assertThat(aliases.get(3).getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("override", "type");
                assertThat(aliases.get(4).getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("final", "type");
                assertThat(aliases.get(5).getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("opaque", "type");
                assertThat(aliases.get(5).getModifiers().get(0).getType()).isEqualTo(J.Modifier.Type.LanguageExtension);
                assertThat(aliases.get(6).getLeadingAnnotations()).singleElement()
                  .satisfies(a -> assertThat(a.getSimpleName()).isEqualTo("deprecated"));
                assertThat(aliases.get(7).getLeadingAnnotations()).hasSize(1);
                assertThat(aliases.get(7).getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("private", "opaque", "type");
            }))
          )
        );
    }

    @Test
    void infixModifier() {
        rewriteRun(
          scala(
            """
              object T {
                infix type or[A, B] = Either[A, B]
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> assertThat(aliases).singleElement()
              .satisfies(a -> assertThat(a.getModifiers()).extracting(J.Modifier::getKeyword).containsExactly("infix", "type")))))
        );
    }

    @Test
    void boundedOpaqueType() {
        rewriteRun(
          scala(
            """
              object T {
                opaque type Pos <: Int = Int
                opaque type NonNull >: Null <: AnyRef = String
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(2);
                assertThat(aliases.get(0).getLowerBound()).isNull();
                assertThat(aliases.get(0).getUpperBound()).isInstanceOf(J.Identifier.class);
                assertThat(aliases.get(0).getInitializer()).isInstanceOf(J.Identifier.class);
                assertThat(aliases.get(1).getLowerBound()).isInstanceOf(J.Identifier.class);
                assertThat(aliases.get(1).getUpperBound()).isInstanceOf(J.Identifier.class);
                assertThat(aliases.get(1).getInitializer()).isInstanceOf(J.Identifier.class);
            }))
          )
        );
    }

    @Test
    void varianceOnWildcardTypeParameter() {
        rewriteRun(
          scala(
            """
              object T {
                type F[+_] = Int
                type G[-_, _] = Int
              }
              """
          )
        );
    }

    @Test
    void typeLambda() {
        rewriteRun(
          scala(
            """
              object T {
                type L = [X] =>> List[X]
                type E[A] = [B] =>>  Either[A, B]
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(2);
                assertThat(aliases.get(0).getTypeParameters()).isNull();
                assertThat(aliases.get(0).getInitializer()).isInstanceOfSatisfying(S.TypeLambda.class, l -> {
                    assertThat(l.getTypeParameters()).hasSize(1);
                    assertThat(l.getBody()).isInstanceOf(J.ParameterizedType.class);
                });
                assertThat(aliases.get(1).getTypeParameters()).hasSize(1);
                assertThat(aliases.get(1).getInitializer()).isInstanceOf(S.TypeLambda.class);
            }))
          )
        );
    }

    @Test
    void typeLambdaAsTypeArgument() {
        rewriteRun(
          scala(
            """
              trait Functor[F[_]]
              object T {
                def f(x: Functor[[X] =>> Either[String, X]]): Unit = ()
              }
              """
          )
        );
    }

    @Test
    void matchType() {
        rewriteRun(
          scala(
            """
              object T {
                type Elem[X] = X match { case List[t] => t; case _ => X }
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> assertThat(aliases).singleElement().satisfies(a -> {
                assertThat(a.getUpperBound()).isNull();
                assertThat(a.getInitializer()).isInstanceOfSatisfying(S.MatchType.class, m -> {
                    assertThat(m.getSelector()).isInstanceOf(J.Identifier.class);
                    assertThat(m.getCases().getStatements()).hasSize(2).allSatisfy(c -> assertThat(c).isInstanceOf(J.Case.class));
                    J.Case first = (J.Case) m.getCases().getStatements().get(0);
                    assertThat(first.getCaseLabels()).singleElement().isInstanceOf(J.ParameterizedType.class);
                    assertThat(first.getBody()).isInstanceOf(J.Identifier.class);
                });
            })))
          )
        );
    }

    @Test
    void boundedIndentedMatchType() {
        rewriteRun(
          scala(
            """
              object T {
                type Elem[X] <: AnyRef = X match
                  case Int => String
                  case List[t] => (t, t)
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> assertThat(aliases).singleElement().satisfies(a -> {
                assertThat(a.getUpperBound()).isInstanceOf(J.Identifier.class);
                assertThat(a.getInitializer()).isInstanceOfSatisfying(S.MatchType.class, m -> {
                    assertThat(m.getCases().getStatements()).hasSize(2);
                    assertThat(((J.Case) m.getCases().getStatements().get(1)).getBody()).isInstanceOf(S.TupleType.class);
                });
            })))
          )
        );
    }

    @Test
    void multiLineMatchType() {
        rewriteRun(
          scala(
            """
              object T {
                type Elem[X] = X match {
                  case String => Char
                  case Array[t] => t
                }
              }
              """
          )
        );
    }

    @Test
    void wildcardsInRightHandSide() {
        rewriteRun(
          scala(
            """
              object T {
                type A = Option[_]
                type B = List[? <: Number]
              }
              """
          )
        );
    }

    @Test
    void scala2Existential() {
        rewriteRun(
          scala(
            """
              object T {
                type E = List[T] forSome { type T }
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases -> {
                assertThat(aliases).hasSize(2);
                assertThat(aliases.get(0).getInitializer()).isInstanceOf(S.ExistentialType.class);
            }))
          )
        );
    }

    @Test
    void namesThatAreNotIdentifiers() {
        rewriteRun(
          scala(
            """
              object T {
                type ~>[F[_], G[_]] = [X] =>> F[X] => G[X]
                type `type` = Int
                type typeName = Int
              }
              """,
            spec -> spec.afterRecipe(cu -> withTypeAliases(cu, aliases ->
              assertThat(aliases).extracting(a -> a.getName().getSimpleName()).containsExactly("~>", "type", "typeName")))
          )
        );
    }

    @Test
    void commentsAndSemicolons() {
        rewriteRun(
          scala(
            """
              object T {
                /* doc */ private /* a */ type /* b */ A /* c */ = /* d */ Int; type B = String
                type C // trailing
              }
              """
          )
        );
    }

    @Test
    void memberOfARefinement() {
        rewriteRun(
          scala(
            """
              object T {
                def f(x: AnyRef { type T = Int }): Unit = ()
              }
              """
          )
        );
    }

    @Test
    void childrenAreVisited() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaVisitor<>() {
              @Override
              public J visitIdentifier(J.Identifier identifier, org.openrewrite.ExecutionContext ctx) {
                  return identifier.getSimpleName().equals("Int") ? identifier.withSimpleName("Long") : identifier;
              }
          })),
          scala(
            """
              object T {
                type A[X] = Map[Int, X]
                type B >: Int <: Int
                type C = [X] =>> Int
                type D[X] = X match { case Int => Int }
              }
              """,
            """
              object T {
                type A[X] = Map[Long, X]
                type B >: Long <: Long
                type C = [X] =>> Long
                type D[X] = X match { case Long => Long }
              }
              """
          )
        );
    }

    private static void withTypeAliases(J cu, Consumer<List<S.TypeAlias>> assertions) {
        List<S.TypeAlias> aliases = new ArrayList<>();
        new ScalaIsoVisitor<Integer>() {
            @Override
            public S.TypeAlias visitTypeAlias(S.TypeAlias typeAlias, Integer p) {
                aliases.add(typeAlias);
                return super.visitTypeAlias(typeAlias, p);
            }
        }.visit(cu, 0);
        assertions.accept(aliases);
    }
}
