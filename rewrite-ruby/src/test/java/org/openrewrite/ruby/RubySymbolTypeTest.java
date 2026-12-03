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
package org.openrewrite.ruby;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.test.RewriteTest;

import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

class RubySymbolTypeTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      ":name", ":Name", ":@name", ":@@name", ":$name", ":+", ":[]=", ":empty?", ":save!",
      ":'two words'", ":\"two words\"", ":\"\"", ":\"a#{1}b\"", ":\"#{1}\"", ":\"#@name\"",
      "%s(name)", "%s{two words}", "%s!name!", "%s[]", ":雪"
    })
    void symbolLiteralHasIntrinsicClass(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> assertSymbols(cu, 1))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "%i[one two]", "%I[one #{2}]", "[:one, :\"#{2}\"]",
      "{one: 1, \"two\": 2}", "{:'one' => 1, :\"#{2}\" => 2}",
      "call(one: 1, two: 2)", "alias :one :two", "undef :one, :two",
      "case value; in {one: 1, two: 2}; end"
    })
    void symbolContainersAndLabels(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> assertSymbols(cu, 2))));
    }

    @Test
    void literalTypeIsIndependentOfConstantLookupAndUnknownCalls() {
        rewriteRun(ruby(
          "class Box; Symbol = String; def pass; consume(:name, \"name\"); end; end",
          spec -> spec.afterRecipe(cu -> {
              assertSymbols(cu, 1);
              new RubyIsoVisitor<Void>() {
                  @Override
                  public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Void p) {
                      if (method.getSimpleName().equals("consume")) {
                          assertThat(TypeUtils.isOfClassType(method.getArguments().getFirst().getType(), "Symbol")).isTrue();
                          assertThat(TypeUtils.isString(method.getArguments().get(1).getType())).isTrue();
                          assertThat(method.getMethodType()).isNull();
                      }
                      return super.visitMethodInvocation(method, p);
                  }
              }.visit(cu, null);
          })
        ));
    }

    @ParameterizedTest
    @ValueSource(strings = {"%w[one two]", "%W[one #{2}]", "%w[]", "%W[]"})
    void stringArrayElementsRemainStrings(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            new RubyIsoVisitor<Void>() {
                @Override
                public Rb.DelimitedArray visitDelimitedArray(Rb.DelimitedArray array, Void p) {
                    for (var element : array.getElements()) {
                        if (!(element instanceof J.Empty)) {
                            assertThat(TypeUtils.isString(element.getType())).isTrue();
                        }
                    }
                    return super.visitDelimitedArray(array, p);
                }
            }.visit(cu, null);
        })));
    }

    @Test
    void symbolArrayElementsAreEditableByTheSameVisitorAsOtherSymbols() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public Rb.Symbol visitSymbol(Rb.Symbol symbol, ExecutionContext ctx) {
                  Rb.Symbol s = super.visitSymbol(symbol, ctx);
                  return s.getName() instanceof J.Identifier name && name.getSimpleName().equals("old") ?
                    s.withName(name.withSimpleName("updated")) : s;
              }
          })),
          ruby("values(:old, %i[ old other ], %I[old #{1}])",
            "values(:updated, %i[ updated other ], %I[updated #{1}])")
        );
    }

    private static void assertSymbols(Rb.CompilationUnit cu, int expected) {
        AtomicInteger count = new AtomicInteger();
        new RubyIsoVisitor<Void>() {
            @Override
            public Rb.Symbol visitSymbol(Rb.Symbol symbol, Void p) {
                count.incrementAndGet();
                assertThat(TypeUtils.isOfClassType(symbol.getType(), "Symbol")).isTrue();
                assertThat(TypeUtils.isString(symbol.getType())).isFalse();
                // The name is syntax, not a reference to a local with the symbol's type.
                if (symbol.getName() instanceof J.Identifier name) {
                    assertThat(name.getType()).isNull();
                    assertThat(name.getFieldType()).isNull();
                }
                return super.visitSymbol(symbol, p);
            }
        }.visit(cu, null);
        assertThat(count.get()).isEqualTo(expected);
        assertThat(cu.getTypesInUse().getTypesInUse()).anyMatch(type -> TypeUtils.isOfClassType(type, "Symbol"));
        assertThat(new RubyIsoVisitor<Void>().visit(cu, null)).isSameAs(cu);
    }
}
