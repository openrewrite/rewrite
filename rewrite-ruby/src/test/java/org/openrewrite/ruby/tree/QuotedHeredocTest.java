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
package org.openrewrite.ruby.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

class QuotedHeredocTest implements RewriteTest {
    static Stream<Arguments> quotedDelimiters() {
        List<Arguments> cases = new ArrayList<>();
        for (String operator : List.of("<<", "<<-", "<<~")) {
            for (String quote : List.of("\"", "'", "`")) {
                for (String delimiter : List.of("begin;", "END DOC", "a.b-[]", "終わり！", "", "a\\b", "  END", "END  ")) {
                    cases.add(Arguments.of(operator, quote, delimiter));
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest
    @MethodSource("quotedDelimiters")
    void quotedTerminator(String operator, String quote, String delimiter) {
        String opener = operator + quote + delimiter + quote;
        String indentation = operator.equals("<<") ? "" : "  ";
        rewriteRun(
          ruby("value = " + opener + "\nbody\n" + indentation + delimiter + "\nputs value\n",
            spec -> spec.afterRecipe(cu -> {
                List<Rb.Heredoc> heredocs = new ArrayList<>();
                new RubyIsoVisitor<List<Rb.Heredoc>>() {
                    @Override
                    public Rb.Heredoc visitHeredoc(Rb.Heredoc heredoc, List<Rb.Heredoc> found) {
                        found.add(heredoc);
                        return super.visitHeredoc(heredoc, found);
                    }
                }.visit(cu, heredocs);
                assertThat(heredocs).singleElement().satisfies(h -> {
                    assertThat(h.getOpener()).isEqualTo(opener);
                    assertThat(h.getDelimiter()).isEqualTo(delimiter);
                });
            }))
        );
    }

    @Test
    void twoQuotedHeredocsInsideInterpolation() {
        rewriteRun(
          ruby(
            """
              value = "#{<<~"begin;"}\\n#{<<~'end;'}"
                first #{name}
              begin;
                last #{not_interpolated}
              end;
              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorStillExposesInterpolationToRecipes() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return "old_name".equals(m.getSimpleName()) ? m.withName(m.getName().withSimpleName("new_name")) : m;
              }
          })),
          ruby(
            """
              value = <<~"END DOC;"
                Hello #{old_name()}
              END DOC;
              puts value
              """,
            """
              value = <<~"END DOC;"
                Hello #{new_name()}
              END DOC;
              puts value
              """
          )
        );
    }

    @Test
    void quotedTerminatorWithCrLf() {
        rewriteRun(ruby("value = <<-\"END DOC;\"\r\nbody\r\n  END DOC;\r\nputs value\r\n"));
    }
}
