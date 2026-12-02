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
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

class StatementDelimitersTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "box::value = nil",
      "box = obj; box :: value = 1",
      "box.foo = box.Foo = box::baz = nil",
      "box::value = old_api()",
      "box::value = <<~TEXT\n  value\nTEXT",
      "box.value = 1",
      "box&.value = 1",
      "box::value += 1",
      "box::value ||= 1",
      "defined? x",
      "defined?(x)",
      "defined? (x)",
      "defined? (;x)",
      "defined? (x; y)",
      "defined? (;x; y;)",
      "defined? ( )",
      "defined? ((;x))",
      "defined? ( # expression\n ; old_api()\n)",
      "begin; work; rescue then retry; end",
      "begin; work; rescue Error then handle; end",
      "begin; work; rescue Error => e then handle(e); end",
      "begin; work; rescue => e then handle(e); end",
      "begin; work; rescue Error, Other => e then handle(e); end",
      "begin; work; rescue *errors then handle; end",
      "begin; work; rescue then; end",
      "begin; work; rescue Error then\n # body\n handle\nend",
      "begin; work; rescue Error # header\n then handle; end",
      "begin; work; rescue Error => box.error then handle; end",
      "begin; work; rescue Error => box::error then handle; end",
      "begin; work; rescue => box[0] then handle; end",
      "begin; work; rescue Error => box.error then handle; rescue Other => e then handle(e); end",
      "begin; work; rescue then handle; else success; ensure cleanup; end",
      "def work; risky; rescue Error => e then handle(e); end",
      "items.each do; work; rescue Error then handle; end",
      "begin; work; rescue then_method; handle; end",
      "begin; work; rescue Error then; else; ensure; end"
    })
    void syntax(String source) {
        rewriteRun(ruby(source + "\n"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"+", "-", "*", "/", "%", "**", "&", "|", "^", "<<", ">>", "&&", "||"})
    void compoundAssignments(String operator) {
        for (String selector : new String[]{".", "::", "&."}) {
            rewriteRun(ruby("box" + selector + "value " + operator + "= 1\n"));
        }
    }

    @Test
    void delimitersRetainEditableChildren() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, ExecutionContext ctx) {
                  J.MethodInvocation m = super.visitMethodInvocation(call, ctx);
                  return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
              }

              @Override
              public J.FieldAccess visitFieldAccess(J.FieldAccess field, ExecutionContext ctx) {
                  J.FieldAccess f = super.visitFieldAccess(field, ctx);
                  return f.getSimpleName().equals("old") ? f.withName(f.getName().withSimpleName("updated")) : f;
              }
          })),
          ruby(
            """
              box::old = old_api()
              defined? (;old_api())
              begin
                old_api()
              rescue Error => e then old_api(e)
              end
              begin
                work
              rescue Error => box.error then old_api()
              end
              """,
            """
              box::updated = new_api()
              defined? (;new_api())
              begin
                new_api()
              rescue Error => e then new_api(e)
              end
              begin
                work
              rescue Error => box.error then new_api()
              end
              """
          )
        );
    }
}
