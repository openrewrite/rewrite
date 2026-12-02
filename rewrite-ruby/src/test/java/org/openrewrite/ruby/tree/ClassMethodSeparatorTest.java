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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.marker.Colon2;
import org.openrewrite.ruby.marker.LocalVariableBinding;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.test.RewriteTest.toRecipe;

class ClassMethodSeparatorTest implements RewriteTest {
    static Stream<Arguments> declarations() {
        return Stream.of(
          Arguments.of("def self::log_open; @log ||= open_log; end\n", true),
          Arguments.of("def self::log_opened?; @log && !@log.closed?; end\n", true),
          Arguments.of("def self::echo(value); value; end\n", true),
          Arguments.of("def self::echo value; value; end\n", true),
          Arguments.of("def self::echo(value) = value\n", true),
          Arguments.of("def Widget::new(value); allocate(value); end\n", true),
          Arguments.of("def (Net::HTTP)::new(*args); super; end\n", true),
          Arguments.of("def (factory())::echo(value); value; end\n", true),
          Arguments.of("def self :: echo(value); value; end\n", true),
          Arguments.of("def self::value=(value); @value = value; end\n", true),
          Arguments.of("def self::[](key); @values[key]; end\n", true),
          Arguments.of("def self::[]=(key, value); @values[key] = value; end\n", true),
          Arguments.of("def self.echo(value); value; end\n", false),
          Arguments.of("def (Net::HTTP).new(value); value; end\n", false)
        );
    }

    @ParameterizedTest
    @MethodSource("declarations")
    void preservesSeparatorAndReceiver(String source, boolean colon) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            List<Rb.ClassMethod> methods = new ArrayList<>();
            new RubyIsoVisitor<List<Rb.ClassMethod>>() {
                @Override
                public Rb.ClassMethod visitClassMethod(Rb.ClassMethod method, List<Rb.ClassMethod> found) {
                    found.add(method);
                    return super.visitClassMethod(method, found);
                }
            }.visit(cu, methods);
            assertThat(methods).singleElement().satisfies(method -> {
                assertThat(method.getMarkers().findFirst(Colon2.class).isPresent()).isEqualTo(colon);
                assertThat(method.getReceiver()).isNotNull();
                assertThat(method.getMethod().getName().getSimpleName()).doesNotContain("::");
            });
        })));
    }

    @Test
    void compilerBoundParameterRemainsEditable() {
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new RubyIsoVisitor<ExecutionContext>() {
              @Override
              public J.Identifier visitIdentifier(J.Identifier identifier, ExecutionContext ctx) {
                  J.Identifier id = super.visitIdentifier(identifier, ctx);
                  return id.getMarkers().findFirst(LocalVariableBinding.class)
                    .filter(binding -> binding.getName().equals("value")).isPresent() ?
                    id.withSimpleName("renamed") : id;
              }
          })),
          ruby(
            "def self::echo(value); value; end\n",
            "def self::echo(renamed); renamed; end\n"
          )
        );
    }
}
