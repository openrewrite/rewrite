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
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.marker.LocalVariableBinding;
import org.openrewrite.test.RewriteTest;

import java.util.UUID;

import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ForDestructuringTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "a",
      "a, b",
      "a, *rest",
      "*rest",
      "a, *",
      "*, last",
      "a, *rest, z",
      "(a, b)",
      "a, (b, c)",
      "((a, b), c)",
      "a,",
      "a, b,",
      "(a,)",
      "(a, *rest)",
      "(*rest)",
      "@a, $b",
      "box.value",
      "box[0]",
      "box.value, *rest",
      "box[0], *rest",
      "[box][0], *rest",
      "a, (b, *rest), z",
      "a, # target\n *rest",
      "α, *λοιπά"
    })
    void targets(String target) {
        rewriteRun(ruby("for " + target + " in values\n  nil\nend\n"));
    }

    @Test
    void renameLoopBindingThroughBodyAndEnclosingScope() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<>() {
              UUID loopBinding;

              @Override
              public J.Identifier visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                  J.Identifier id = super.visitIdentifier(identifier, ctx);
                  for (LocalVariableBinding binding : id.getMarkers().findAll(LocalVariableBinding.class)) {
                      if (loopBinding == null && binding.getName().equals("rest") &&
                          binding.getRole() == LocalVariableBinding.Role.Write) {
                          loopBinding = binding.getBindingId();
                      }
                      if (binding.getBindingId().equals(loopBinding)) {
                          return id.withSimpleName("remaining");
                      }
                  }
                  return id;
              }
          })),
          ruby(
            """
              for head, *rest in rows
                rest.each { |item| puts item }
                ->(rest) { rest }
              end
              puts rest
              """,
            """
              for head, *remaining in rows
                remaining.each { |item| puts item }
                ->(rest) { rest }
              end
              puts remaining
              """
          )
        );
    }
}
