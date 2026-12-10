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
import org.openrewrite.java.marker.Semicolon;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyVisitor;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

public class LambdaTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {
      "-> value { value }",
      "-> first, second { [first, second] }",
      "-> value = fallback() { value }",
      "-> key: 1 { key }",
      "-> *args, **kwargs, &block { block.call(args, kwargs) }",
      "-> value do value end",
      "-> value  { value }"
    })
    void unparenthesizedParameters(String source) {
        rewriteRun(
          ruby(source, spec -> spec.afterRecipe(cu -> new RubyVisitor<Integer>() {
              @Override
              public J visitLambda(J.Lambda lambda, Integer p) {
                  assertThat(lambda.getParameters().isParenthesized()).isFalse();
                  return super.visitLambda(lambda, p);
              }
          }.visit(cu, 0)))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"->(){ 1 }", "-> (  ) { 1 }", "-> (x, y) { x + y }"})
    void explicitParameterParentheses(String source) {
        rewriteRun(
          ruby(source, spec -> spec.afterRecipe(cu -> new RubyVisitor<Integer>() {
              @Override
              public J visitLambda(J.Lambda lambda, Integer p) {
                  assertThat(lambda.getParameters().isParenthesized()).isTrue();
                  return super.visitLambda(lambda, p);
              }
          }.visit(cu, 0)))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "->(arg; local) { local = arg; local }",
      "->(; local) { local = 1; local }",
      "->(arg ; first, second) do first = arg; second = first; second end"
    })
    void blockLocalParameters(String source) {
        rewriteRun(
          ruby(source, spec -> spec.afterRecipe(cu -> new RubyVisitor<Integer>() {
              @Override
              public J visitLambda(J.Lambda lambda, Integer p) {
                  assertThat(lambda.getParameters().getPadding().getParameters())
                    .filteredOn(parameter -> parameter.getMarkers().findFirst(Semicolon.class).isPresent())
                    .hasSize(1);
                  return super.visitLambda(lambda, p);
              }
          }.visit(cu, 0)))
        );
    }

    @Test
    void passBlock() {
        rewriteRun(
          ruby(
            """
              printer = lambda {|&b| puts b.call }
              printer.call { "hi" }
              """
          )
        );
    }

    @Test
    void lambdaNode() {
        rewriteRun(
          ruby(
            """
              add_one = ->(x){ x+1 }
              """
          )
        );
    }

    @Test
    void spaceBeforeBody() {
        rewriteRun(
          ruby(
            """
              noop = -> { }
              add_one = -> (x) { x + 1 }
              """
          )
        );
    }

    @Test
    void doEndBody() {
        rewriteRun(
          ruby(
            """
              find = ->(ids) do
                ids.first
              end
              """
          )
        );
    }

    @Test
    void doEndBodyWithoutParameters() {
        rewriteRun(
          ruby(
            """
              run = -> do
                1
              end
              """
          )
        );
    }

    /**
     * A lambda literal takes `it` and `_1` too, and writes no parameter list for either.
     */
    @Test
    void implicitParameters() {
        rewriteRun(
          ruby(
            """
              double = -> { it * 2 }
              triple = -> { _1 * 3 }
              """
          )
        );
    }
}
