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
package org.openrewrite.ruby;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;

class RubyRangeTypeTest implements RewriteTest {
    @ParameterizedTest
    @ValueSource(strings = {
      "1..3", "1...3", "(1..)", "(1...)", "(..3)", "(...3)",
      "nil..nil", "nil...nil", "'a'..'z'", "'a'...'z'", "lower..upper",
      "lower()...upper()", "(-2)..(-1)", "1.5..3.5", "[]..[]",
      "Range = Object\n1..3", "module Custom; Range = Object; 1...3; end",
      "consume(1..3)", "values[1...3]", "case value; when 1..3; :yes; end",
      "if (r = 1..3); consume(r); end", "[1..3, 2...4]"
    })
    void rangeResult(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            List<Rb.Binary> ranges = binaries(cu);
            assertThat(ranges).isNotEmpty();
            for (Rb.Binary range : ranges) {
                assertThat(range.getOperator()).isIn(Rb.Binary.Type.RangeInclusive, Rb.Binary.Type.RangeExclusive);
                assertThat(TypeUtils.isOfClassType(range.getType(), "Range")).isTrue();
            }
            assertThat(cu.getTypesInUse().getTypesInUse())
              .anyMatch(type -> TypeUtils.isOfClassType(type, "Range"));
            assertThat(new RubyIsoVisitor<Void>().visit(cu, null)).isSameAs(cu);
        })));
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "if a..b; work; end", "if a...b; work; end",
      "work if a..b", "work unless a...b",
      "while a..b; break; end", "until a...b; break; end",
      "(a..b) ? left : right", "!(a...b)",
      "if (a..b) && c; work; end", "if c || (a...b); work; end"
    })
    void flipFlopResult(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            List<Rb.Binary> predicates = binaries(cu);
            assertThat(predicates).hasSize(1);
            Rb.Binary predicate = predicates.getFirst();
            assertThat(predicate.getOperator()).isIn(Rb.Binary.Type.FlipFlopInclusive, Rb.Binary.Type.FlipFlopExclusive);
            assertThat(predicate.getType()).isEqualTo(JavaType.Primitive.Boolean);
            assertThat(new RubyIsoVisitor<Void>().visit(cu, null)).isSameAs(cu);
        })));
    }

    @Test
    void onlyTheRangeResultIsAttributed() {
        rewriteRun(ruby("consume(lower()..upper()).custom", spec -> spec.afterRecipe(cu -> {
            Rb.Binary range = binaries(cu).getFirst();
            assertThat(TypeUtils.isOfClassType(range.getType(), "Range")).isTrue();
            new RubyIsoVisitor<Void>() {
                @Override public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Void p) {
                    assertThat(method.getMethodType()).isNull();
                    return super.visitMethodInvocation(method, p);
                }
            }.visit(cu, null);
        })));
    }

    @Test
    void independentRangeTypesAndStructuralEdits() {
        rewriteRun(ruby("[1..3, 2...4]", spec -> spec.afterRecipe(cu -> {
            List<Rb.Binary> ranges = binaries(cu);
            assertThat(ranges).hasSize(2);
            assertThat(ranges.get(0).getType()).isNotSameAs(ranges.get(1).getType());
            Rb.Binary first = ranges.getFirst();
            Rb.Binary edited = first.withOperator(Rb.Binary.Type.RangeExclusive)
              .withRight(first.getLeft());
            assertThat(TypeUtils.isOfClassType(edited.getType(), "Range")).isTrue();
            assertThat(first.getOperator()).isEqualTo(Rb.Binary.Type.RangeInclusive);
            assertThat(first.withType(first.getType())).isSameAs(first);
            assertThat(cu.printAll()).isEqualTo("[1..3, 2...4]");
        })));
    }

    @ParameterizedTest
    @ValueSource(strings = {"a <=> b", "a ** b", "a =~ b", "a !~ b"})
    void unrelatedOperatorDispatchIsNotGuessed(String source) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu -> {
            assertThat(binaries(cu)).hasSize(1);
            for (Rb.Binary binary : binaries(cu)) {
                assertThat(binary.getType()).isNull();
            }
        })));
    }

    static List<Rb.Binary> binaries(Rb.CompilationUnit cu) {
        List<Rb.Binary> result = new ArrayList<>();
        new RubyIsoVisitor<Void>() {
            @Override public Rb.Binary visitBinary(Rb.Binary binary, Void p) {
                result.add(binary);
                return super.visitBinary(binary, p);
            }
        }.visit(cu, null);
        return result;
    }
}
