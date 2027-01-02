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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JLeftPadded;
import org.openrewrite.marker.Markers;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.scala.ScalaVisitor;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.scala.Assertions.scala;
import static org.openrewrite.test.RewriteTest.toRecipe;

class QuoteTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {
      "'{ }",
      "'{1}",
      "' { 1 }",
      "'{ $ { x } }",
      "'{ /*1*/ 1 /*2*/ }",
      "'{ val a = 1; a + 1; }",
      "'{ { 1 } }",
      "'{ { 1 }; 2 }",
      "'{ (x: Int) => x + 1 }",
      "'{ $x + $x }",
      "'{ ${ x } + ${/*1*/ x /*2*/} }",
      "'{ ${ val y = x; y } }",
      "'{ $f(1) }",
      "'{ ${ f }( 1 ) }",
      "'{ ($x).toString }",
      "'{ $x.toString }",
      "'{ 1 }.asExprOf[Int]",
      "'{ ${ g('x, '{ 1 }) } }",
      "'{ ${ g('true, 'null) } }",
      "'{ class A { def a = $x } }",
      "'{\n    val a = $x // one\n    a // two\n  }",
      "Type.of(using '[Int])",
      "Type.of(using '[ /*1*/ List[Int] /*2*/ ])"
    })
    void quotedCode(String quote) {
        rewriteRun(
          scala(
            """
              import scala.quoted.*

              def m(x: Expr[Int], f: Expr[Int => Int], g: (Expr[Int], Expr[Int]) => Expr[Int])(using Quotes) =
                %s
              """.formatted(quote)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "'{ 1 }",
      "'{ $x: Int }",
      "'{ $x + $y }",
      "'{ $_ + 1 }",
      "'{ ${ x } + 1 }",
      "'{ ${ Expr(x) } + 1 }",
      "'{ ${ x @ Expr(_) }: Int }",
      "'{ (a: Int) => $f(a): Int }",
      "'{ type t; $x: `t` }",
      "'{ type t; type u; $x: (t => u) }",
      "'[Int]",
      "' [Int]",
      "'[ List[t] ]",
      "'[ type t <: Int; List[t] ]",
      "'[ type t; t => t ]",
      "'[ _ ]",
      "'[ t *: ts ]"
    })
    void quotePattern(String pattern) {
        rewriteRun(
          scala(
            """
              import scala.quoted.*

              def m(e: Any)(using Quotes) = e match {
                case %s => 1
                case _ => 2
              }
              """.formatted(pattern)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "${ impl('x) }",
      "${impl('x)}",
      "${ impl( 'x ) } // end",
      "${\n    impl('x)\n  }",
      "{ ${ impl('x) } }"
    })
    void inlineMethodBody(String body) {
        rewriteRun(
          scala(
            """
              import scala.quoted.*

              object A {
                inline def m(inline x: Int): Int = %s
                def impl(x: Expr[Int])(using Quotes): Expr[Int] = x
              }
              """.formatted(body)
          )
        );
    }

    @Test
    void quotedTypesAreTypeTrees() {
        rewriteRun(
          scala(
            """
              import scala.quoted.*

              def m(e: Any)(using Quotes) = e match {
                case '[(Int, t) => Int] => 1
                case '[(Int, t)] => 2
                case '[(Int => t)] => 3
                case '[type t; Int | t] => 4
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<S.Quote.Type> types = new ArrayList<>();
                new ScalaIsoVisitor<Integer>() {
                    @Override
                    public S.Quote.Type visitQuoteType(S.Quote.Type type, Integer p) {
                        types.add(type);
                        return super.visitQuoteType(type, p);
                    }
                }.visit(cu, 0);

                assertThat(types).extracting(t -> (Object) t.getTypeExpression().getClass()).containsExactly(
                  S.FunctionType.class, S.TupleType.class, J.ParenthesizedTypeTree.class, S.UnionType.class);
                assertThat(types.get(3).getDefinitions()).hasSize(1);
            })
          )
        );
    }

    @Test
    void quotesAndSplicesHoldTypedCode() {
        rewriteRun(
          scala(
            """
              import scala.quoted.*

              object A {
                inline def m(inline x: Int): Int = ${ impl('x) }
                def impl(x: Expr[Int])(using Quotes): Expr[Int] = '{ val a = $x; a }
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<S.Quote> quotes = new ArrayList<>();
                List<S.Splice> splices = new ArrayList<>();
                new ScalaIsoVisitor<Integer>() {
                    @Override
                    public S.Quote visitQuote(S.Quote quote, Integer p) {
                        quotes.add(quote);
                        return super.visitQuote(quote, p);
                    }

                    @Override
                    public S.Splice visitSplice(S.Splice splice, Integer p) {
                        splices.add(splice);
                        return super.visitSplice(splice, p);
                    }
                }.visit(cu, 0);

                assertThat(quotes).extracting(q -> String.valueOf(q.getType()))
                  .containsExactly("scala.quoted.Expr<int>", "scala.quoted.Expr<int>");
                assertThat(((J.Identifier) quotes.get(0).getBody()).getSimpleName()).isEqualTo("x");
                assertThat(((J.Block) quotes.get(1).getBody()).getStatements())
                  .hasSize(2)
                  .first().isInstanceOf(J.VariableDeclarations.class);

                assertThat(splices).extracting(s -> String.valueOf(s.getType())).containsExactly("int", "int");
                assertThat(splices.get(0).getBody()).isInstanceOf(J.Block.class);
                J.Identifier spliced = (J.Identifier) splices.get(1).getBody();
                assertThat(spliced.getSimpleName()).isEqualTo("x");
                assertThat(String.valueOf(spliced.getType())).isEqualTo("scala.quoted.Expr<int>");
            })
          )
        );
    }

    @Test
    void replacedNameGetsBraces() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new ScalaVisitor<>() {
              @Override
              public J visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                  return "old".equals(identifier.getSimpleName()) ?
                    new J.FieldAccess(randomId(), identifier.getPrefix(), Markers.EMPTY, identifier.withSimpleName("a"),
                      JLeftPadded.build(identifier.withSimpleName("b")), null) :
                    identifier;
              }
          })).typeValidationOptions(TypeValidation.none()),
          scala(
            """
              import scala.quoted.*

              object O {
                inline def m: Int = ${ impl('old) }
                def n(using Quotes) = '{ $old + 1 }
              }
              """,
            """
              import scala.quoted.*

              object O {
                inline def m: Int = ${ impl('{a.b}) }
                def n(using Quotes) = '{ ${a.b} + 1 }
              }
              """
          )
        );
    }
}
