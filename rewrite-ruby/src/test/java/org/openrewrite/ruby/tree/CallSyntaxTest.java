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
package org.openrewrite.ruby.tree;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ruby.marker.SafeNavigation;
import org.openrewrite.ruby.marker.Colon2;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.test.RewriteTest.toRecipe;

class CallSyntaxTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "not(true)",
      "not( true )",
      "not(false || true)",
      "not(not(false))",
      "not((true))",
      "not()",
      "not (true)",
      "!(true)",
      "not( # operand\n true # end\n)",
      "not(λ)",
      "not(<<~TEXT)\n  value\nTEXT",
      "box.[]=(nil, 1){}",
      "box.[]=(value)",
      "box.[]=(1, 2)",
      "box.[]= 1, 2",
      "box&.[]=(1, 2)",
      "box::[]=(1, 2)",
      "box.[]=(1, 2) do |item| item end",
      "box[1] = 2",
      "box[1, 2] = value",
      "box[1] { |amount| amount * 2 }",
      "box[1] do |amount|\n amount * 2\nend",
      "box[] {}",
      "box[  ] { nil }",
      "box[1, 2,] { |x| x }",
      "box[1, &block]",
      "box[&block]",
      "box[&nil]",
      "box = obj; box [1] { |x| x }",
      "box[old_api()] { old_api() }",
      "box[ # index\n 1, # last\n] { |x| x }",
      "box[1] { |x| x }[2] { |y| y }",
      "box[1] { |x| x }.size",
      "box.[](1) { |x| x }",
      "box&.[](1) { |x| x }",
      "box[α] { |β| β }"
    })
    void syntax(String source) {
        rewriteRun(ruby(source + "\n"));
    }

    @Test
    void editsArgumentsBlocksAndParenthesizedNot() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }
          })),
          ruby(
            """
              not(old_api())
              box[old_api()] { |item| old_api(item) }
              box.[]=(old_api(), 1) { old_api() }
              """,
            """
              not(new_api())
              box[new_api()] { |item| new_api(item) }
              box.[]=(new_api(), 1) { new_api() }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"&.", "::"})
    void explicitSelectorAddedByRecipeIsNotHidden(String selector) {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  if (!m.getSimpleName().equals("[]")) {
                      return m;
                  }
                  if (selector.equals("&.")) {
                      return m.getMarkers().findFirst(SafeNavigation.class).isPresent() ? m :
                        m.withMarkers(m.getMarkers().add(new SafeNavigation(randomId())));
                  }
                  return m.getMarkers().findFirst(Colon2.class).isPresent() ? m :
                    m.withMarkers(m.getMarkers().add(new Colon2(randomId())));
              }
          })),
          ruby("box[1] { |item| item }", "box" + selector + "[](1) { |item| item }")
        );
    }

    @Test
    void renamedBracketCallPrintsMethodName() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("[]") ? m.withName(m.getName().withSimpleName("fetch")) : m;
              }
          })),
          ruby("box[1] { |item| item }", "box.fetch(1) { |item| item }")
        );
    }
}
