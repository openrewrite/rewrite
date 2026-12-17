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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Markers;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.marker.ImplicitValue;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * See <a href="https://stackoverflow.com/a/8198831">this explanation</a> for why
 * there are two different key-value delimiters for hashes in Ruby.
 */
public class HashTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {"=>", ":"})
    void hash(String delimiter) {
        rewriteRun(
          ruby(
            """
              {a%s 1}
              """.formatted(delimiter)
          )
        );
    }

    @Test
    void colonHashWithSymbolValue() {
        rewriteRun(
          ruby(
            """
              {a: :b}
              """
          )
        );
    }

    @Test
    void hashIter() {
        rewriteRun(
          ruby(
            """
              hash = {:a=>1, :b=>2, :c=>3}
              hash.each do |key,value|
                  puts "#{key} => #{value}"
              end
              """
          )
        );
    }

    @Test
    void empty() {
        rewriteRun(
          ruby(
            """
              {}
              """
          )
        );
    }

    @Test
    void keywordArg() {
        rewriteRun(
          ruby(
            """
              expect(**kw)
              """
          )
        );
    }

    @Test
    void interpolatedStringLabel() {
        rewriteRun(
          ruby(
            """
              h = { "#{prefix}_URL": 1 }
              """
          )
        );
    }

    @Test
    void interpolatedStringLabelInArgument() {
        rewriteRun(
          ruby(
            """
              f(a, "#{x}": 1)
              """
          )
        );
    }

    @Test
    void interpolatedStringRocketKey() {
        rewriteRun(
          ruby(
            """
              h = { "#{prefix}_URL" => 1, :"#{prefix}" => 2 }
              """
          )
        );
    }

    @Test
    void stringLabel() {
        rewriteRun(
          ruby(
            """
              h = { "literal": 1, 'single': 2 }
              """
          )
        );
    }

    @Test
    void bracketedConstructorWithTrailingComma() {
        rewriteRun(
          ruby(
            """
              x = Hash[
                'a': 1,
              ]
              """
          )
        );
    }

    @Test
    void bracketedConstructorWithoutTrailingComma() {
        rewriteRun(
          ruby(
            """
              x = Hash[
                'a': 1
              ]
              """
          )
        );
    }

    @Test
    void hashKey() {
        rewriteRun(
          ruby(
            """
              expect(metrics[0].data).to eq({} => 0)
              expect(metrics[0].data).to eq({a: 1} => 0)
              x = {{} => 0}
              """
          )
        );
    }

    @Test
    void shorthandValues() {
        rewriteRun(
          ruby(
            """
              café = 1
              {café:, session:, Object: , # after omitted value
               π: }
              """,
            spec -> spec.afterRecipe(cu -> {
                List<Expression> values = new ArrayList<>();
                new RubyIsoVisitor<List<Expression>>() {
                    @Override
                    public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue pair, List<Expression> found) {
                        found.add(pair.getValue());
                        assertThat(pair.getMarkers().findFirst(ImplicitValue.class)).isPresent();
                        return super.visitKeyValue(pair, found);
                    }
                }.visit(cu, values);
                assertThat(values).hasSize(4);
                assertThat(values.get(0)).isInstanceOf(J.Identifier.class);
                assertThat(values.get(1)).isInstanceOf(J.Identifier.class);
                assertThat(values.get(2)).isInstanceOf(J.Identifier.class);
                assertThat(values.get(3)).isInstanceOf(J.Identifier.class);
            })
          )
        );
    }

    @Test
    void renamedValueUsesRecipeWhitespace() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue keyValue, ExecutionContext ctx) {
                  Rb.Hash.KeyValue pair = super.visitKeyValue(keyValue, ctx);
                  if (!(pair.getValue() instanceof J.Identifier)) {
                      return pair;
                  }
                  return pair.withValue(((J.Identifier) pair.getValue()).withSimpleName("y").withPrefix(Space.SINGLE_SPACE));
              }
          })),
          ruby(
            """
              x = 1; y = 2; {x:}
              """,
            """
              x = 1; y = 2; {x: y}
              """
          )
        );
    }

    @Test
    void renamedKeyPreservesOriginalValue() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue keyValue, ExecutionContext ctx) {
                  Rb.Hash.KeyValue pair = super.visitKeyValue(keyValue, ctx);
                  Rb.Symbol key = (Rb.Symbol) pair.getKey();
                  return pair.withKey(key.withName(((J.Identifier) key.getName()).withSimpleName("token")))
                    .withValue(pair.getValue().withPrefix(Space.SINGLE_SPACE));
              }
          })),
          ruby(
            """
              {session:}
              """,
            """
              {token: session}
              """
          )
        );
    }

    @Test
    void quotingHashKeyMakesValueExplicit() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue keyValue, ExecutionContext ctx) {
                  Rb.Hash.KeyValue pair = super.visitKeyValue(keyValue, ctx);
                  return pair.withKey(((Rb.Symbol) pair.getKey()).withDelimiter("\""));
              }
          })),
          ruby(
            """
              a = 1; {a:}
              """,
            """
              a = 1; {"a":a}
              """
          )
        );
    }

    @Test
    void replacementValueRetainsItsWhitespace() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue keyValue, ExecutionContext ctx) {
                  Rb.Hash.KeyValue pair = super.visitKeyValue(keyValue, ctx);
                  if (!(pair.getValue() instanceof J.Identifier)) {
                      return pair;
                  }
                  return pair.withValue(new J.Literal(Tree.randomId(), Space.format("  "), Markers.EMPTY,
                    null, "nil", null, JavaType.Primitive.Null));
              }
          })),
          ruby(
            """
              {session:}
              """,
            """
              {session:  nil}
              """
          )
        );
    }

}
