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
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.Markers;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.ruby.Assertions.ruby;

class RubyDefinedTypeTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "defined?(Object)",
      "defined?(MissingConstantForDefinedOracle)",
      "defined?(missing_name_for_defined_oracle)",
      "defined?(nil)",
      "defined?(true)",
      "defined?(false)",
      "defined?(self)",
      "defined?(1)",
      "defined?(\"text\")",
      "x = 1; defined?(x)",
      "@x = 1; defined?(@x)",
      "defined?(@missing_for_defined_oracle)",
      "$defined_oracle = 1; defined?($defined_oracle)",
      "defined?($missing_for_defined_oracle)",
      "def known; raise \"must not execute\"; end; defined?(known)",
      "def probe; defined?(yield); end; probe",
      "def probe; defined?(yield); end; probe {}",
      "class Parent; def probe; end; end; class Child < Parent; def probe; defined?(super); end; end; Child.new.probe",
      "defined?(x = 1)",
      "defined?(Object.new)",
      "defined?([])",
      "defined?(1 + 2)"
    })
    void definedHasStringOrNilResult(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            List<Rb.Unary> nodes = definedNodes(cu);
            assertThat(nodes).hasSize(1);
            assertDefinedType(nodes.getFirst().getType());
        })));
    }

    @Test
    void intrinsicTypeCannotRetypeItsOperand() {
        Rb.CompilationUnit cu = parse("defined?(1)");
        Rb.Unary defined = definedNodes(cu).getFirst();
        Object operandType = defined.getExpression().getType();
        assertThat(defined.<Rb.Unary>withType(JavaType.Primitive.Boolean)).isSameAs(defined);
        assertThat(defined.<Rb.Unary>withType(null)).isSameAs(defined);
        assertThat(defined.getExpression().getType()).isSameAs(operandType);
        assertDefinedType(defined.getType());
    }

    @Test
    void mutableUnionCannotCorruptOtherOccurrencesOrFutureReads() {
        Rb.CompilationUnit cu = parse("defined?(Object); defined?(missing)");
        List<Rb.Unary> nodes = definedNodes(cu);
        assertDefinedType(nodes.getFirst().getType());
        ((JavaType.MultiCatch) nodes.getFirst().getType()).unsafeSet(List.of(JavaType.Primitive.Boolean));
        nodes.forEach(node -> assertDefinedType(node.getType()));
    }

    @Test
    void noOpVisitorKeepsTreeIdentity() {
        Rb.CompilationUnit cu = parse("defined?(Object); defined?(missing)");
        assertThat(new RubyIsoVisitor<Integer>().visit(cu, 0)).isSameAs(cu);
        definedNodes(cu).forEach(node -> assertDefinedType(node.getType()));
    }

    @Test
    void patternPinStillUsesOperandType() {
        J.Identifier operand = new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, List.of(),
          "value", JavaType.Primitive.Int, null);
        Rb.Unary pin = new Rb.Unary(randomId(), Space.EMPTY, Markers.EMPTY, Rb.Unary.Type.Pin, operand);
        assertThat(pin.getType()).isEqualTo(JavaType.Primitive.Int);
        assertThat(pin.<Rb.Unary>withType(JavaType.Primitive.Int)).isSameAs(pin);
        Rb.Unary changed = pin.withType(JavaType.Primitive.String);
        assertThat(changed.getType()).isEqualTo(JavaType.Primitive.String);
        assertThat(changed.getExpression().getType()).isEqualTo(JavaType.Primitive.String);
    }

    static void assertDefinedType(JavaType type) {
        assertThat(type).isInstanceOfSatisfying(JavaType.MultiCatch.class, union ->
          assertThat(union.getThrowableTypes()).containsExactly(JavaType.Primitive.String, JavaType.Primitive.Null));
    }

    static List<Rb.Unary> definedNodes(SourceFile source) {
        List<Rb.Unary> nodes = new ArrayList<>();
        new RubyVisitor<Integer>() {
            @Override public J visitUnary(Rb.Unary unary, Integer p) {
                if (unary.getOperator() == Rb.Unary.Type.Defined) {
                    nodes.add(unary);
                }
                return super.visitUnary(unary, p);
            }
        }.visit(source, 0);
        return nodes;
    }

    private static Rb.CompilationUnit parse(String source) {
        SourceFile parsed = RubyParser.builder().build().parse(source).findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(Rb.CompilationUnit.class);
        return (Rb.CompilationUnit) parsed;
    }
}
