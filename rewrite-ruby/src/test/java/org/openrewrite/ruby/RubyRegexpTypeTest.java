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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

class RubyRegexpTypeTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "//", "/abc/", "/abc/im", "/a#{1}c/", "/#{1}/o",
      "%r{}", "%r{abc}", "%r{a#{1}c}i", "%r(abc)", "%r[abc]",
      "%r<abc>", "%r!abc!", "%r/abc/", "%r'abc'"
    })
    void regexpType(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            Rb.ComplexString regexp = (Rb.ComplexString) expression(cu);
            assertThat(TypeUtils.isOfClassType(regexp.getType(), "Regexp")).isTrue();
            assertThat(TypeUtils.isString(regexp.getType())).isFalse();
            assertThat(cu.getTypesInUse().getTypesInUse())
              .anyMatch(type -> TypeUtils.isOfClassType(type, "Regexp"));
            // Pattern fragments are strings; the enclosing expression is a Regexp.
            for (J part : regexp.getStrings()) {
                if (part instanceof J.Literal literal) {
                    assertThat(literal.getType()).isEqualTo(JavaType.Primitive.String);
                }
            }
            assertThat(new RubyIsoVisitor<Void>().visit(cu, null)).isSameAs(cu);
        })));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "'abc'", "\"abc\"", "\"a#{1}c\"", "%q{abc}", "%Q{a#{1}c}", "%{a#{1}c}",
      "`printf abc`", "`printf #{1}`", "%x{printf abc}", "%x{printf #{1}}",
      "<<~TEXT\nabc\nTEXT\n", "<<~TEXT\na#{1}c\nTEXT\n", "<<~'TEXT'\nabc\nTEXT\n"
    })
    void stringType(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            assertThat(expression(cu).getType()).isEqualTo(JavaType.Primitive.String);
            assertThat(new RubyIsoVisitor<Void>().visit(cu, null)).isSameAs(cu);
        })));
    }

    @Test
    void uriEscapeArgumentsHaveDistinctTypes() {
        rewriteRun(ruby(
          "URI.escape(\"a#{1} b\", /[^a-z]/)",
          spec -> spec.afterRecipe(cu -> {
              J.MethodInvocation call = (J.MethodInvocation) expression(cu);
              assertThat(call.getArguments()).hasSize(2);
              assertThat(call.getArguments().stream().filter(arg -> TypeUtils.isString(arg.getType())))
                .containsExactly(call.getArguments().getFirst());
              assertThat(TypeUtils.isOfClassType(call.getArguments().get(1).getType(), "Regexp")).isTrue();
          })
        ));
    }

    @Test
    void uriParserEscapingPatternIsNotAString() {
        rewriteRun(ruby(
          "URI::DEFAULT_PARSER.escape(segment.to_s, /[^A-Za-z0-9\\-._~]/)",
          spec -> spec.afterRecipe(cu -> {
              J.MethodInvocation call = (J.MethodInvocation) expression(cu);
              assertThat(TypeUtils.isOfClassType(call.getArguments().get(1).getType(), "Regexp")).isTrue();
              assertThat(call.getArguments().stream().filter(arg -> TypeUtils.isString(arg.getType()))).isEmpty();
          })
        ));
    }

    @Test
    void intrinsicTypeTracksDelimiterAndCannotBeOverridden() {
        rewriteRun(ruby("/abc/", spec -> spec.afterRecipe(cu -> {
            Rb.ComplexString regexp = (Rb.ComplexString) expression(cu);
            assertThat(regexp.withType(regexp.getType())).isSameAs(regexp);
            assertThat(regexp.withType(JavaType.Primitive.String)).isSameAs(regexp);
            assertThat(regexp.withType(null)).isSameAs(regexp);
            assertThat(TypeUtils.isOfClassType(regexp.withType(JavaType.Primitive.String).getType(), "Regexp"))
              .isTrue();
            Rb.ComplexString string = regexp.withDelimiter("\"");
            assertThat(string.getType()).isEqualTo(JavaType.Primitive.String);
            assertThat(string.withType(regexp.getType())).isSameAs(string);
        })));
    }

    private static Expression expression(Rb.CompilationUnit cu) {
        J statement = cu.getStatements().getFirst();
        return statement instanceof Rb.ExpressionStatement wrapped ? wrapped.getExpression() : (Expression) statement;
    }
}
