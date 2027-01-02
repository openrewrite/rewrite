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
import org.openrewrite.java.tree.J;
import org.openrewrite.scala.ScalaIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.scala.Assertions.scala;

class MacroTest implements RewriteTest {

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
      "'{ ${ x } + 1 }",
      "'{ ${ Expr(x) } + 1 }",
      "'{ ${ x @ Expr(_) }: Int }",
      "'{ (a: Int) => $f(a): Int }",
      "'{ type t; $x: `t` }",
      "'{ type t; type u; $x: (t => u) }",
      "'[Int]",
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
                case '[Int | t] => 4
              }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Class<?>> types = new ArrayList<>();
                new ScalaIsoVisitor<List<Class<?>>>() {
                    @Override
                    public S.Macro visitMacro(S.Macro macro, List<Class<?>> found) {
                        J.Block block = (J.Block) ((S.StatementExpression) macro.getExpression()).getStatement();
                        found.add(((S.ExpressionStatement) block.getStatements().get(0)).getExpression().getClass());
                        return macro;
                    }
                }.visit(cu, types);

                assertThat(types).containsExactly(
                  S.FunctionType.class, S.TupleType.class, J.ParenthesizedTypeTree.class, S.UnionType.class);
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
                List<S.Macro> macros = new ArrayList<>();
                new ScalaIsoVisitor<List<S.Macro>>() {
                    @Override
                    public S.Macro visitMacro(S.Macro macro, List<S.Macro> found) {
                        found.add(macro);
                        return (S.Macro) super.visitMacro(macro, found);
                    }
                }.visit(cu, macros);

                assertThat(macros).extracting(S.Macro::getKind).containsExactly(
                  S.Macro.Kind.Splice, S.Macro.Kind.QuoteIdent, S.Macro.Kind.QuoteBlock, S.Macro.Kind.SpliceIdent);
                assertThat(macros).extracting(m -> String.valueOf(m.getType())).containsExactly(
                  "int", "scala.quoted.Expr<int>", "scala.quoted.Expr<int>", "int");

                assertThat(((J.Identifier) macros.get(1).getExpression()).getSimpleName()).isEqualTo("x");
                assertThat(((J.Identifier) macros.get(3).getExpression()).getSimpleName()).isEqualTo("x");

                S.StatementExpression quoted = (S.StatementExpression) macros.get(2).getExpression();
                assertThat(((J.Block) quoted.getStatement()).getStatements())
                  .hasSize(2)
                  .first().isInstanceOf(J.VariableDeclarations.class);
            })
          )
        );
    }
}
