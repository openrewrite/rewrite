/*
 * Copyright 2023 the original author or authors.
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
package org.openrewrite.ruby.tree;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

public class SymbolTest implements RewriteTest {

    @Test
    void literal() {
        rewriteRun(
          ruby(
            """
              :sym
              """,
            spec -> spec.afterRecipe(cu -> assertSymbols(cu, 1))
          )
        );
    }

    @Test
    void interpolated() {
        rewriteRun(
          ruby(
            """
              :"#{next}"
              """,
            spec -> spec.afterRecipe(cu -> assertSymbols(cu, 1))
          )
        );
    }

    @Test
    void delimited() {
        rewriteRun(
          ruby(
            """
              :"sym"
              """
          )
        );
    }

    @Test
    void delimitedHashKeyWhichIsImplicitlyASymbol() {
        rewriteRun(
          ruby(
            """
              { "modules.v1": "/v1/modules/" }
              """
          )
        );
    }

    @Test
    void arbitraryDelimiter() {
        rewriteRun(
          ruby(
            """
              %s[sym ]
              """,
            spec -> spec.afterRecipe(cu -> assertSymbols(cu, 1))
          )
        );
    }

    /**
     * See the meaning of <a href="https://docs.ruby-lang.org/en/3.2/syntax/literals_rdoc.html#label-25i+and+-25I-3A+Symbol-Array+Literals">
     * non-interpolable symbol arrays</a>
     */
    @Test
    void nonInterpolableSymbolArrays() {
        rewriteRun(
          ruby(
            // equivalent to [:foo, :bar, :baz]
            """
              %i[ foo bar baz ]
              prints "hi"
              """,
            spec -> spec.afterRecipe(cu -> assertSymbols(cu, 3))
          )
        );
    }

    /**
     * See the meaning of <a href="https://docs.ruby-lang.org/en/3.2/syntax/literals_rdoc.html#label-25i+and+-25I-3A+Symbol-Array+Literals">
     * interpolable symbol arrays</a>
     */
    @Test
    void interpolableSymbolArrays() {
        rewriteRun(
          ruby(
            // equivalent to [:"2"]
            """
              %I(#{1 + 1})
              """,
            spec -> spec.afterRecipe(cu -> assertSymbols(cu, 1))
          )
        );
    }

    @Test
    void renameSymbolArrayElement() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<>() {
              @Override
              public Rb.Symbol visitSymbol(Rb.Symbol symbol, ExecutionContext ctx) {
                  Rb.Symbol s = super.visitSymbol(symbol, ctx);
                  return s.getName() instanceof J.Identifier name && "old".equals(name.getSimpleName()) ?
                    s.withName(name.withSimpleName("updated")) : s;
              }
          })),
          ruby(
            """
              values(:old, %i[ old other ], %I[old #{1}])
              """,
            """
              values(:updated, %i[ updated other ], %I[updated #{1}])
              """
          )
        );
    }

    private static void assertSymbols(Rb.CompilationUnit cu, int expected) {
        List<@Nullable JavaType> types = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override
            public Rb.Symbol visitSymbol(Rb.Symbol symbol, Integer p) {
                types.add(symbol.getType());
                return super.visitSymbol(symbol, p);
            }
        }.visit(cu, 0);
        assertThat(types).hasSize(expected)
          .allSatisfy(type -> assertThat(TypeUtils.isOfClassType(type, "Symbol")).isTrue());
    }
}
