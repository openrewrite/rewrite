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
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

public class UnaryTest implements RewriteTest {

    @ParameterizedTest
    @ValueSource(strings = {"!", "not", "~"})
    void logical(String op) {
        rewriteRun(
          ruby(
            """
              %s 42
              """.formatted(op)
          )
        );
    }

    @Test
    void defined() {
        rewriteRun(
          ruby(
            """
              defined? d
              """
          )
        );
    }

    @Test
    void definedHasStringOrNilResult() {
        rewriteRun(
          ruby(
            """
              defined?(Object)
              """,
            spec -> spec.afterRecipe(cu -> {
                List<JavaType> types = new ArrayList<>();
                new RubyIsoVisitor<Integer>() {
                    @Override
                    public Rb.Unary visitUnary(Rb.Unary unary, Integer p) {
                        if (unary.getOperator() == Rb.Unary.Type.Defined) {
                            types.add(unary.getType());
                        }
                        return super.visitUnary(unary, p);
                    }
                }.visit(cu, 0);
                assertThat(types).singleElement().isInstanceOfSatisfying(JavaType.MultiCatch.class,
                  union -> assertThat(union.getThrowableTypes())
                    .containsExactly(JavaType.Primitive.String, JavaType.Primitive.Null));
            })
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"not(true)", "not (true)", "not((true))", "not()"})
    void parenthesizedNot(String source) {
        rewriteRun(
          ruby(source + "\n")
        );
    }

    @Test
    void editParenthesizedNotOperand() {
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
              """,
            """
              not(new_api())
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "defined? x",
      "defined?(x)",
      "defined? (x)",
      "defined? (;x)",
      "defined? (x; y)",
      "defined? (;x; y;)",
      "defined? ( )",
      "defined? ((;x))",
      "defined? ( # expression\n ; old_api()\n)"
    })
    void definedParentheses(String source) {
        rewriteRun(
          ruby(source + "\n")
        );
    }

    @Test
    void editDefinedStatementSequence() {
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
              defined? (;old_api())
              """,
            """
              defined? (;new_api())
              """
          )
        );
    }
}
