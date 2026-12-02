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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.RubyParser;
import org.openrewrite.ruby.marker.LocalScope;
import org.openrewrite.ruby.marker.LocalVariableBinding;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HeredocInterpolationTest {
    @Test
    void readsInsideHeredocsRemainVisibleAfterTheirLexicalFrameCloses() {
        Rb.CompilationUnit cu = parse("items.each { |arg| puts <<~TEXT }\n  value #{arg}\nTEXT\n");
        List<LocalVariableBinding> bindings = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                identifier.getMarkers().findFirst(LocalVariableBinding.class).ifPresent(bindings::add);
                return super.visitIdentifier(identifier, p);
            }
        }.visit(cu, 0);
        assertThat(bindings).hasSize(2);
        assertThat(bindings.get(0).getBindingId()).isEqualTo(bindings.get(1).getBindingId());
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
    }

    @Test
    void recipesVisitCallsInsideHeredocInterpolation() {
        Rb.CompilationUnit cu = parse("value = <<~TEXT\n  #{old_api(1)}\nTEXT\n");
        SourceFile after = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Integer p) {
                J.MethodInvocation m = super.visitMethodInvocation(call, p);
                return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
            }
        }.visitNonNull(cu, 0);
        assertThat(after.printAll()).isEqualTo("value = <<~TEXT\n  #{new_api(1)}\nTEXT\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "value = <<TEXT\n#{old_api(1)}\nTEXT\n",
      "value = <<-TEXT\n  #{old_api(1)}\n  TEXT\n",
      "value = <<~\"TEXT\"\n  a #{old_api(1)} b\nTEXT\n",
      "value = <<~`SHELL`\n  echo #{old_api(1)}\nSHELL\n",
      "puts(<<~A, <<~B)\n  #{old_api(1)}\nA\n  #{old_api(2)}\nB\n",
      "value = <<~OUTER\n  #{old_api(<<~INNER)}\n    #{old_api(1)}\n  INNER\nOUTER\n",
      "value = <<~TEXT\n  #{old_api(<<~TEXT)}\n    #{old_api(1)}\n  TEXT\nTEXT\n",
      "puts(<<~A, <<~B)\n  #{old_api(<<~C)}\n    #{old_api(1)}\n  C\nA\n  #{old_api(2)}\nB\n",
      "value = <<~TEXT\n  #{ # comment\n    old_api(1)\n  }\nTEXT\n",
      "value = <<~TEXT\n  #{old_api(1); old_api(2)}\nTEXT\n",
      "value = <<~TEXT\r\n  あ #{old_api(1)}\r\nTEXT\r\n",
      "value = <<~TEXT\n  #{old_api(1)}\nTEXT",
      "value = <<~TEXT\n  #{old_api(<<~INNER)\n    first\n  INNER\n  }\nTEXT\n",
      "value = <<~TEXT\n  #{<<~INNER if flag}\n    first\n    second\n  INNER\n  after #{old_api(1)}\nTEXT\n"
    })
    void editsInterpolationWithoutMovingDelimitersOrAdjacentBodies(String source) {
        Rb.CompilationUnit cu = parse(source);
        Rb.CompilationUnit after = renameCalls(cu);
        String expected = source.replace("old_api", "new_api");
        assertThat(after.printAll()).isEqualTo(expected);
        assertThat(parse(expected).getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "value = <<~'TEXT'\n  #{old_api(1)}\nTEXT\n",
      "value = <<~TEXT\n  \\#{old_api(1)}\nTEXT\n",
      "value = <<~TEXT\n  literal text\nTEXT\n"
    })
    void literalTextDoesNotBecomeAnExpression(String source) {
        Rb.CompilationUnit cu = parse(source);
        assertThat(renameCalls(cu)).isSameAs(cu);
    }

    @Test
    void multilineLiteralBodiesKeepTheWholeLiteralVisitorApi() {
        List<J.Literal> literals = new ArrayList<>();
        Rb.CompilationUnit cu = parse("value = <<~TEXT\n  first\n  second\nTEXT\n");
        new RubyIsoVisitor<Integer>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, Integer p) {
                literals.add(literal);
                return super.visitLiteral(literal, p);
            }
        }.visit(cu, 0);
        assertThat(literals).singleElement().satisfies(literal -> {
            assertThat(literal.getValueSource()).isEqualTo("  first\n  second\n");
            assertThat(literal.getValue()).isEqualTo("first\nsecond");
        });
    }

    @Test
    void shortInterpolationsKeepTheirSource() {
        parse("value = <<~TEXT\n  #@name / #$global / #$1\nTEXT\n");
    }

    @Test
    void wholeLiteralApiStillReplacesTheCompleteBody() {
        Rb.CompilationUnit after = (Rb.CompilationUnit) new RubyIsoVisitor<Integer>() {
            @Override
            public Rb.Heredoc visitHeredoc(Rb.Heredoc heredoc, Integer p) {
                return heredoc.withValue(heredoc.getValue().withValue("replacement\n").withValueSource("replacement\n"));
            }
        }.visitNonNull(parse("value = <<~TEXT\n  #{old_api(1)}\nTEXT\n"), 0);
        assertThat(after.printAll()).isEqualTo("value = <<~TEXT\nreplacement\nTEXT\n");
    }

    @Test
    void deferredNestedScopesKeepTheCorrectCapturedOwners() {
        Rb.CompilationUnit cu = parse("outer = 1\nitems.each { |arg| puts <<~TEXT }\n  #{proc { arg + outer }}\nTEXT\n");
        List<LocalVariableBinding> bindings = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override
            public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                identifier.getMarkers().findFirst(LocalVariableBinding.class).ifPresent(bindings::add);
                return super.visitIdentifier(identifier, p);
            }
        }.visit(cu, 0);
        LocalVariableBinding parameter = bindings.stream().filter(b -> b.getRole() == LocalVariableBinding.Role.Parameter).findFirst().orElseThrow();
        assertThat(bindings).filteredOn(b -> b.getRole() == LocalVariableBinding.Role.Read && b.getName().equals("arg"))
          .singleElement().satisfies(b -> {
              assertThat(b.getBindingId()).isEqualTo(parameter.getBindingId());
              assertThat(b.getDepth()).isEqualTo(1);
          });
        assertThat(bindings).filteredOn(b -> b.getRole() == LocalVariableBinding.Role.Read && b.getName().equals("outer"))
          .singleElement().satisfies(b -> assertThat(b.getDepth()).isEqualTo(2));
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
    }

    private static Rb.CompilationUnit renameCalls(Rb.CompilationUnit cu) {
        return (Rb.CompilationUnit) new RubyIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Integer p) {
                J.MethodInvocation m = super.visitMethodInvocation(call, p);
                return m.getSimpleName().equals("old_api") ? m.withName(m.getName().withSimpleName("new_api")) : m;
            }
        }.visitNonNull(cu, 0);
    }

    private static Rb.CompilationUnit parse(String source) {
        SourceFile parsed = RubyParser.builder().build().parse(source).findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(parsed.printAll()).isEqualTo(source);
        return (Rb.CompilationUnit) parsed;
    }
}
