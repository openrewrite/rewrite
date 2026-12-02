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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

class MultipleValueControlFlowTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "def values; return [], []; end",
      "def values; return [1], [2]; end",
      "def values; return [[1, 2]], 3; end",
      "def values; return %w[a], []; end",
      "def values; return [], [] if empty?; end",
      "loop { break [], [] }",
      "[1].map { next [], [] }",
      "def values; return [], # first value\n  []; end"
    })
    void multipleValuesPreserveTheirOwnDelimiters(String source) {
        rewriteRun(ruby(source));
    }

    @ParameterizedTest
    @ValueSource(strings = {"return", "break", "next"})
    void twoEmptyArraysRemainDistinctValues(String keyword) {
        String source = keyword.equals("return") ? "def values; return [], []; end" : "loop { " + keyword + " [], [] }";
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            new RubyIsoVisitor<Integer>() {
                private void check(org.openrewrite.java.tree.Expression value) {
                    assertThat(value).isInstanceOf(Rb.Array.class);
                    Rb.Array array = (Rb.Array) value;
                    assertThat(array.getElements()).hasSize(2).allMatch(e -> e instanceof Rb.Array);
                }
                @Override public J.Return visitReturn(J.Return r, Integer p) {
                    if (keyword.equals("return")) check(r.getExpression());
                    return super.visitReturn(r, p);
                }
                @Override public Rb.Break visitBreak(Rb.Break b, Integer p) {
                    check(b.getValue()); return super.visitBreak(b, p);
                }
                @Override public Rb.Next visitNext(Rb.Next n, Integer p) {
                    check(n.getValue()); return super.visitNext(n, p);
                }
            }.visit(cu, 0);
        })));
    }
}
