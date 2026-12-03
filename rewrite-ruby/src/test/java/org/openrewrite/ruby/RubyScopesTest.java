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
import org.openrewrite.Cursor;
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.tree.Rb;
import org.openrewrite.test.RewriteTest;

import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.ruby.Assertions.ruby;
import static org.openrewrite.ruby.RubyScopes.*;

class RubyScopesTest implements RewriteTest {
    private void analyze(String source, Consumer<Analysis> assertions) {
        rewriteRun(ruby(source, spec -> spec.afterRecipe(cu ->
          assertions.accept(RubyScopes.analyze(new Cursor(null, cu))))));
    }

    private static List<Reference> uses(Analysis analysis, Declaration declaration) {
        return analysis.getReferences().stream().filter(r -> r.getDeclaration() == declaration).toList();
    }

    private static Declaration declaration(Analysis analysis, String name, DeclarationKind kind) {
        return analysis.getDeclarations().stream()
          .filter(d -> d.getName().equals(name) && d.getKind() == kind).findFirst().orElseThrow();
    }

    @Test
    void regexpCapturesReportHiddenLocalWrites() {
        analyze(
          """
            items.each do |value|
              /(?<value>x)/ =~ input
            end
            """,
          a -> assertThat(a.getUnsupported()).singleElement().satisfies(u ->
            assertThat(u.getReason()).contains("Regexp named captures"))
        );
    }

    @Test
    void readsWritesAndCaptures() {
        analyze(
          """
            items.each do |value, unused|
              value = 1
              value += 2
              value ||= 3
              consume(value)
              other.each { consume(value) }
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              Declaration value = declaration(a, "value", DeclarationKind.PARAMETER);
              assertThat(uses(a, value)).extracting(Reference::getAccess)
                .containsExactly(Access.WRITE, Access.READ_WRITE, Access.READ_WRITE, Access.READ, Access.READ);
              assertThat(uses(a, value)).extracting(Reference::isCaptured)
                .containsExactly(false, false, false, false, true);
              assertThat(uses(a, declaration(a, "unused", DeclarationKind.PARAMETER))).isEmpty();
              assertThat(a.scopeOf(value.getTree())).isSameAs(value.getScope());
              assertThat(value.getTree()).isInstanceOf(J.Identifier.class);
          }
        );
    }

    @Test
    void parametersAndBlockLocalsShadowCaptures() {
        analyze(
          """
            value = 1
            items.each do |value|
              other.each { consume(value) }
              other.each { |value| consume(value) }
              other.each { |; value| value = 2; consume(value) }
              consume(value)
            end
            consume(value)
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).filteredOn(d -> d.getName().equals("value")).hasSize(4);
              Declaration parameter = declaration(a, "value", DeclarationKind.PARAMETER);
              assertThat(uses(a, parameter)).extracting(Reference::isCaptured).containsExactly(true, false);
              Declaration local = declaration(a, "value", DeclarationKind.BLOCK_LOCAL);
              assertThat(uses(a, local)).extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ);
              assertThat(uses(a, declaration(a, "value", DeclarationKind.LOCAL))).hasSize(2);
          }
        );
    }

    @Test
    void assignmentsCaptureOnlyPreviouslyDeclaredLocals() {
        analyze(
          """
            items.each { early = 1; consume(early) }
            early = 2
            items.each { early = 3; consume(early) }
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              List<Declaration> declarations = a.getDeclarations();
              assertThat(declarations).hasSize(2);
              assertThat(uses(a, declarations.get(0))).hasSize(2).allMatch(r -> !r.isCaptured());
              assertThat(uses(a, declarations.get(1))).extracting(Reference::isCaptured)
                .containsExactly(false, true, true);
          }
        );
    }

    @Test
    void methodAndClassBodiesAreIsolatedButHeadersAreOutside() {
        analyze(
          """
            items.each do |value|
              def value.work(arg = value)
                value
                arg
              end
              class Example < value
                value
              end
              module ExampleModule
                value
              end
              class << value
                value
              end
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              Declaration value = declaration(a, "value", DeclarationKind.PARAMETER);
              assertThat(uses(a, value)).hasSize(3).allMatch(r -> !r.isCaptured());
              assertThat(a.getScopes()).extracting(Scope::getKind).containsExactly(
                ScopeKind.FILE, ScopeKind.BLOCK, ScopeKind.METHOD, ScopeKind.CLASS,
                ScopeKind.MODULE, ScopeKind.SINGLETON_CLASS);
              assertThat(uses(a, declaration(a, "arg", DeclarationKind.PARAMETER))).hasSize(1);
          }
        );
    }

    @Test
    void defaultsResolveWithinTheirOwnParameterScope() {
        analyze(
          """
            outer = 1
            items.each do |first, second = first, third = outer|
              consume(second, third)
            end
            fn = ->(first, second = first) { consume(second, outer) }
            def work(first, second = first)
              second
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).filteredOn(d -> d.getName().equals("first"))
                .allSatisfy(d -> assertThat(uses(a, d)).hasSize(1));
              assertThat(uses(a, declaration(a, "outer", DeclarationKind.LOCAL)))
                .extracting(Reference::isCaptured).containsExactly(false, true, true);
          }
        );
    }

    @Test
    void laterBlockParametersAndBlockLocalsShadowDefaults() {
        analyze(
          """
            value = 10
            items.each { |first, second = value, value = 20| consume(second) }
            items.each { |first, second = value; value| consume(second) }
            fn = ->(first, second = value, value = 20) { consume(second) }
            def work(first = value, value = 20)
              first
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "value", DeclarationKind.LOCAL)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE);
              assertThat(uses(a, declaration(a, "value", DeclarationKind.BLOCK_LOCAL))).hasSize(1);
              assertThat(a.getDeclarations()).filteredOn(d -> d.getName().equals("value") &&
                d.getScope().getKind() == ScopeKind.METHOD).allSatisfy(d -> assertThat(uses(a, d)).isEmpty());
              assertThat(a.getDeclarations()).filteredOn(d -> d.getName().equals("value") &&
                d.getScope().getKind() == ScopeKind.LAMBDA).allSatisfy(d -> assertThat(uses(a, d)).hasSize(1));
          }
        );
    }

    @Test
    void laterParametersDoNotTurnEarlierBareCallsIntoReads() {
        analyze(
          """
            items.each { |first = arg, arg = 9| consume(first) }
            fn = ->(first = arg, arg = 9) { first }
            """,
          a -> assertThat(a.getDeclarations()).filteredOn(d -> d.getName().equals("arg"))
            .hasSize(2).allSatisfy(d -> assertThat(uses(a, d)).isEmpty())
        );
    }

    @Test
    void defaultsWritingLaterParametersDoNotWriteTheirOuterNames() {
        analyze(
          """
            arg = 3
            items.each { |first = (arg = 7), arg = 9| consume(first) }
            """,
          a -> {
              assertThat(uses(a, declaration(a, "arg", DeclarationKind.LOCAL)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE);
              assertThat(uses(a, declaration(a, "arg", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE);
          }
        );
    }

    @Test
    void parenthesizedPatternTargetsWriteTheirBindings() {
        analyze(
          """
            items.each do |arg|
              [1] => ([Integer] => arg)
            end
            """,
          a -> assertThat(uses(a, declaration(a, "arg", DeclarationKind.PARAMETER)))
            .extracting(Reference::getAccess).containsExactly(Access.WRITE)
        );
    }

    @Test
    void destructuredSplatKeywordAndBlockParameters() {
        analyze(
          """
            items.each do |(first, (second, *rest)), *tail, key:, option: first, **options, &block|
              consume(first, second, rest, tail, key, option, options, block)
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).extracting(Declaration::getName)
                .containsExactly("first", "second", "rest", "tail", "key", "option", "options", "block");
              assertThat(a.getDeclarations()).filteredOn(d -> d.getKind() == DeclarationKind.KEYWORD_PARAMETER)
                .extracting(Declaration::getName).containsExactly("key", "option", "options");
              assertThat(uses(a, declaration(a, "first", DeclarationKind.PARAMETER))).hasSize(2);
              assertThat(a.getDeclarations()).allSatisfy(d -> assertThat(uses(a, d)).isNotEmpty());
          }
        );
    }

    @Test
    void implicitNumberedAndItParametersHaveScopeIdentity() {
        analyze(
          """
            items.each { consume(_1, _2) }
            items.each { consume(it) }
            fn = -> { consume(_1) }
            it = 1
            items.each { consume(it) }
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).filteredOn(d -> d.getKind() == DeclarationKind.IMPLICIT_PARAMETER)
                .extracting(Declaration::getName).containsExactly("_1", "_2", "it", "_1");
              assertThat(a.getDeclarations()).filteredOn(d -> d.getKind() == DeclarationKind.IMPLICIT_PARAMETER)
                .allSatisfy(d -> assertThat(d.getTree()).isSameAs(d.getScope().getTree()));
              assertThat(uses(a, declaration(a, "it", DeclarationKind.LOCAL)))
                .extracting(Reference::isCaptured).containsExactly(false, true);
          }
        );
    }

    @Test
    void forTargetsWriteExistingBindingsWithoutIntroducingScope() {
        analyze(
          """
            items.each do |first, rest, receiver|
              for first in items
                consume(first)
              end
              for first, rest in pairs
                consume(rest)
              end
              for first, *rest in pairs
                consume(first, rest, receiver)
              end
              consume(first, rest)
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getScopes()).hasSize(2);
              assertThat(a.getDeclarations()).hasSize(3);
              assertThat(uses(a, declaration(a, "first", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(
                  Access.WRITE, Access.READ, Access.WRITE, Access.WRITE, Access.READ, Access.READ);
              assertThat(uses(a, declaration(a, "receiver", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.READ);
          }
        );
    }

    @Test
    void patternTargetsPinsGuardsAndShorthandValues() {
        analyze(
          """
            items.each do |value, pinned|
              case subject
              in [^pinned, value] if value
                consume(value)
              end
              subject => {value:}
              consume(value:)
              {value:}
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "value", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(
                  Access.WRITE, Access.READ, Access.READ, Access.WRITE, Access.READ, Access.READ);
              assertThat(uses(a, declaration(a, "pinned", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.READ);
          }
        );
    }

    @Test
    void patternCapturesStructsAndRest() {
        analyze(
          """
            case subject
            in Point[first, *rest] => whole
              consume(first, rest, whole)
            end
            subject in {key:, **other}
            consume(key, other)
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).extracting(Declaration::getName)
                .containsExactly("first", "rest", "whole", "key", "other");
              assertThat(a.getDeclarations()).allSatisfy(d -> assertThat(uses(a, d))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ));
          }
        );
    }

    @Test
    void rescueLocalWritesItsExistingBinding() {
        analyze(
          """
            items.each do |error|
              begin
                work
              rescue Error => error
                consume(error)
              end
              consume(error)
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "error", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ, Access.READ);
          }
        );
    }

    @Test
    void opaqueClassAndRescueTargetsReportUncertainty() {
        analyze(
          """
            items.each do |value|
              class value::Nested
              end
              begin
                work
              rescue Error => value.error
                work
              end
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).hasSize(2)
                .allMatch(u -> u.getScope().getKind() == ScopeKind.BLOCK);
              assertThat(uses(a, declaration(a, "value", DeclarationKind.PARAMETER))).isEmpty();
          }
        );
    }

    @Test
    void namesAndSymbolsAreNotLocalReads() {
        analyze(
          """
            items.each do |value|
              value()
              receiver.value
              :value
              {value: 1}
              alias value other
              undef value
              @value = 1
              $value = 1
              self
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "value", DeclarationKind.PARAMETER))).isEmpty();
          }
        );
    }

    @Test
    void constantClassNamespacesAndStructuredModuleHeaders() {
        analyze(
          """
            items.each do |value|
              class ::Outer::Nested
                work
              end
              module value::Nested
                work
              end
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "value", DeclarationKind.PARAMETER))).hasSize(1);
          }
        );
    }

    @Test
    void nonlocalAssignmentTargetsReadTheirReceiverAndIndex() {
        analyze(
          """
            items.each do |receiver, index, value|
              receiver.value = value
              receiver[index] += value
              for receiver.value, *rest in pairs
                consume(rest)
              end
              for (value, *rest) in pairs
                consume(value)
              end
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "receiver", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.READ, Access.READ, Access.READ);
              assertThat(uses(a, declaration(a, "index", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.READ);
              assertThat(uses(a, declaration(a, "value", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.READ, Access.READ, Access.WRITE, Access.READ);
          }
        );
    }

    @Test
    void multipleAssignmentsAndReadModifyWriteTargets() {
        analyze(
          """
            items.each do |first, second, rest|
              first, (second, *rest) = source
              first &&= second
              second **= first
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "first", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ_WRITE, Access.READ);
              assertThat(uses(a, declaration(a, "second", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ, Access.READ_WRITE);
              assertThat(uses(a, declaration(a, "rest", DeclarationKind.PARAMETER)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE);
          }
        );
    }

    @Test
    void numberedParametersIncludePrecedingImplicitArguments() {
        analyze(
          """
            items.each { consume(_2) }
            items.each { -> { consume(_1) } }
            items.each { |explicit| -> { consume(explicit) } }
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).extracting(Declaration::getName)
                .containsExactly("_1", "_2", "_1", "explicit");
              assertThat(uses(a, a.getDeclarations().get(0))).isEmpty();
              assertThat(uses(a, a.getDeclarations().get(2))).hasSize(1).allMatch(r -> !r.isCaptured());
              assertThat(uses(a, declaration(a, "explicit", DeclarationKind.PARAMETER)))
                .hasSize(1).allMatch(Reference::isCaptured);
          }
        );
    }

    @Test
    void anonymousParametersBindNoName() {
        analyze(
          """
            items.each { |*, **, &| work }
            fn = ->() { work }
            def delegate(...)
              target(...)
            end
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(a.getDeclarations()).extracting(Declaration::getName).containsExactly("fn");
          }
        );
    }

    @Test
    void bareCallsBeforeDeclarationsDoNotBecomeLocalReads() {
        analyze(
          """
            consume(value)
            value = 1
            consume(value)
            consume(value())
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              assertThat(uses(a, declaration(a, "value", DeclarationKind.LOCAL)))
                .extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ);
          }
        );
    }

    @Test
    void modifierBodiesResolveBeforeTheirConditions() {
        analyze(
          """
            consume(first) if first = work
            consume(second) unless second = work
            consume(third) while third = work
            consume(fourth) until fourth = work
            consume(first, second, third, fourth)
            """,
          a -> {
              assertThat(a.getUnsupported()).isEmpty();
              for (String name : List.of("first", "second", "third", "fourth")) {
                  assertThat(uses(a, declaration(a, name, DeclarationKind.LOCAL)))
                    .extracting(Reference::getAccess).containsExactly(Access.WRITE, Access.READ);
              }
          }
        );
    }

    @Test
    void editedNestedParameterChangesTheCapturedBinding() {
        rewriteRun(
          ruby(
            """
              items.each do |value|
                items.each do |other|
                  consume(value)
                end
              end
              """,
            spec -> spec.afterRecipe(cu -> new RubyVisitor<Integer>() {
                @Override
                public J visitBlock(Rb.Block block, Integer p) {
                    if (getCursor().getParentOrThrow().firstEnclosing(Rb.Block.class) == null) {
                        return super.visitBlock(block, p);
                    }
                    Analysis before = RubyScopes.analyze(getCursor());
                    Declaration captured = declaration(before, "value", DeclarationKind.PARAMETER);
                    assertThat(uses(before, captured)).hasSize(1).allMatch(Reference::isCaptured);
                    Rb.Block changed = (Rb.Block) new RubyIsoVisitor<Integer>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                            return identifier.getSimpleName().equals("other") ?
                              identifier.withSimpleName("value") : identifier;
                        }
                    }.visitNonNull(block, 0);
                    Analysis after = RubyScopes.analyze(new Cursor(getCursor().getParent(), changed));
                    assertThat(uses(after, declaration(after, "value", DeclarationKind.PARAMETER))).isEmpty();
                    assertThat(after.getReferences()).hasSize(1).allMatch(r -> !r.isCaptured());
                    assertThat(after.getReferences().getFirst().getDeclaration().getScope().getTree())
                      .isSameAs(changed);
                    return block;
                }
            }.visit(cu, 0))
          )
        );
    }

    @Test
    void recomputesFromEditedBlockOnTheSameCursorPath() {
        rewriteRun(
          ruby(
            """
              items.each do |value|
                consume(value)
              end
              """,
            spec -> spec.afterRecipe(cu -> new RubyVisitor<Integer>() {
                @Override
                public J visitBlock(Rb.Block block, Integer p) {
                    Analysis before = RubyScopes.analyze(getCursor());
                    Declaration original = declaration(before, "value", DeclarationKind.PARAMETER);
                    assertThat(uses(before, original)).hasSize(1);

                    Rb.Block renamed = (Rb.Block) new RubyIsoVisitor<Integer>() {
                        @Override
                        public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                            return identifier.getSimpleName().equals("value") ?
                              identifier.withSimpleName("renamed") : identifier;
                        }
                    }.visitNonNull(block, 0);
                    Cursor edited = new Cursor(getCursor().getParent(), renamed);
                    Analysis after = RubyScopes.analyze(edited);
                    Declaration replacement = declaration(after, "renamed", DeclarationKind.PARAMETER);
                    assertThat(replacement.getTree().getId()).isEqualTo(original.getTree().getId());
                    assertThat(replacement.getTree()).isNotSameAs(original.getTree());
                    assertThat(uses(after, replacement)).hasSize(1);
                    assertThat(after.getDeclarations()).noneMatch(d -> d.getName().equals("value"));

                    Rb.Block removed = renamed.withBody(renamed.getBody().withStatements(List.of()));
                    Analysis empty = RubyScopes.analyze(new Cursor(getCursor().getParent(), removed));
                    assertThat(uses(empty, declaration(empty, "renamed", DeclarationKind.PARAMETER))).isEmpty();
                    assertThat(uses(before, original)).hasSize(1);
                    return block;
                }
            }.visit(cu, 0))
          )
        );
    }
}
