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
import org.openrewrite.java.tree.J;
import org.openrewrite.ruby.marker.ImplicitValue;
import org.openrewrite.ruby.internal.PrismSource;
import org.openrewrite.ruby.internal.RubyLocalBindings;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import org.openrewrite.ruby.marker.LocalScope;
import org.openrewrite.ruby.marker.LocalVariableBinding;
import org.openrewrite.ruby.tree.Rb;

import java.util.*;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class RubyLocalBindingsTest {
    @Test
    void capturesRetainCompilerDepthAndBindingIdentity() {
        View v = view("""
          outer = 1
          items.each do |arg|
            value = outer + arg
            items.each { puts outer, value, arg }
          end
          puts outer
          """);
        assertThat(v.ids("outer")).hasSize(1);
        assertThat(v.ids("arg")).hasSize(1);
        assertThat(v.ids("value")).hasSize(1);
        assertThat(v.named("outer")).extracting(LocalVariableBinding::getDepth).contains(0, 1, 2);
        assertThat(v.named("arg")).extracting(LocalVariableBinding::getRole)
          .contains(LocalVariableBinding.Role.Parameter, LocalVariableBinding.Role.Read);
        assertThat(v.scopes).filteredOn(s -> s.getKind() == LocalScope.Kind.Block).hasSize(2);
        assertThat(v.root().getParentScopeId()).isNull();
    }

    @Test
    void parameterShadowsOuterLocal() {
        View v = view("x = 1\nproc { |x| puts x }\nputs x\n");
        assertThat(v.ids("x")).hasSize(2);
        LocalVariableBinding parameter = v.named("x").stream()
          .filter(b -> b.getRole() == LocalVariableBinding.Role.Parameter).findFirst().orElseThrow();
        assertThat(v.named("x")).filteredOn(b -> b.getScopeId().equals(parameter.getScopeId())).hasSize(2);
    }

    @Test
    void blockLocalShadowsAndCanBeCaptured() {
        View v = view("x = 1\nproc { |arg; x| x = arg; proc { puts x } }\nputs x\n");
        assertThat(v.ids("x")).hasSize(2);
        LocalVariableBinding local = v.named("x").stream()
          .filter(b -> b.getRole() == LocalVariableBinding.Role.BlockLocal).findFirst().orElseThrow();
        assertThat(v.named("x")).filteredOn(b -> b.getBindingId().equals(local.getBindingId()))
          .extracting(LocalVariableBinding::getRole)
          .containsExactly(LocalVariableBinding.Role.BlockLocal, LocalVariableBinding.Role.Write, LocalVariableBinding.Role.Read);
    }

    @Test
    void methodClassModuleAndSingletonScopesAreIsolated() {
        View v = view("""
          x = 1
          class C
            x = 2
            def f(x)
              x
            end
          end
          module M
            x = 3
          end
          class << self
            x = 4
          end
          def g
            x = 5
          end
          x
          """);
        assertThat(v.ids("x")).hasSize(6);
        assertThat(v.scopes).filteredOn(s -> s.getKind() != LocalScope.Kind.Block && s.getKind() != LocalScope.Kind.Lambda)
          .allSatisfy(s -> assertThat(s.getParentScopeId()).isNull());
    }

    @Test
    void methodParameterKindsAndDefaultReads() {
        View v = view("""
          def f(input, value = input, *rest, key:, optional: value, **opts, &blk)
            [input, value, rest, key, optional, opts, blk]
          end
          """);
        for (String name : List.of("input", "value", "rest", "key", "optional", "opts", "blk")) {
            assertThat(v.ids(name)).hasSize(1);
            assertThat(v.named(name)).extracting(LocalVariableBinding::getRole).contains(LocalVariableBinding.Role.Read);
        }
        assertThat(v.named("key")).extracting(LocalVariableBinding::getRole).contains(LocalVariableBinding.Role.KeywordParameter);
        assertThat(v.named("input")).extracting(LocalVariableBinding::getRole).contains(LocalVariableBinding.Role.Parameter);
    }

    @Test
    void receiversAreResolvedBeforeEnteringAnIsolatedScope() {
        View v = view("""
          obj = Object.new
          def obj.work(arg)
            arg
          end
          class << obj
            value = 1
          end
          """);
        assertThat(v.ids("obj")).hasSize(1);
        assertThat(v.named("obj")).hasSize(3);
        assertThat(v.named("obj")).allSatisfy(b -> assertThat(b.getScopeId()).isEqualTo(v.root().getScopeId()));
    }

    @Test
    void numberedAndItParametersHaveCompilerOwnedBindings() {
        View v = view("items.map { _1 + _2 }\nitems.map { it }\n");
        for (String name : List.of("_1", "_2", "it")) {
            assertThat(v.named(name)).hasSize(1).allSatisfy(b ->
              assertThat(b.getRole()).isEqualTo(LocalVariableBinding.Role.ImplicitParameter));
        }
    }

    @Test
    void shorthandReadsAreRetainedOnTheUnprintedValue() {
        View v = view("def f(arg)\n consume(arg:)\n {arg:}\nend\n");
        assertThat(v.named("arg")).hasSize(3);
        assertThat(v.implicitValueBindings).hasSize(2)
          .allSatisfy(b -> assertThat(b.getRole()).isEqualTo(LocalVariableBinding.Role.Read));
    }

    @Test
    void writesAndForTargetsUseTheSameScope() {
        View v = view("""
          count = 0
          count += 1
          count ||= 0
          count &&= 1
          for item in items
            count = count + item
          end
          """);
        assertThat(v.scopes).hasSize(1);
        assertThat(v.ids("count")).hasSize(1);
        assertThat(v.named("count")).filteredOn(b -> b.getRole() == LocalVariableBinding.Role.ReadWrite).hasSize(3);
        assertThat(v.ids("item")).hasSize(1);
    }

    @Test
    void utf8NamesAndScopeOffsetsUseSourceCharacterOffsets() {
        String source = "café = 1\nproc { |δ| puts café, δ }\n";
        View v = view(source);
        assertThat(v.ids("café")).hasSize(1);
        assertThat(v.ids("δ")).hasSize(1);
        assertThat(v.scopes).filteredOn(s -> s.getKind() == LocalScope.Kind.Block)
          .extracting(LocalScope::getStartOffset).containsExactly(source.indexOf('{'));
    }

    @Test
    void methodNamesAndNonlocalVariablesAreNotGuessed() {
        View v = view("puts x\nx = 1\nputs x\nobj.x\n@x = 2\nputs @x\n");
        assertThat(v.named("x")).hasSize(2);
        assertThat(v.bindings).noneMatch(b -> b.getName().startsWith("@"));
        assertThat(v.methodNames).filteredOn(i -> i.getSimpleName().equals("x"))
          .allSatisfy(i -> assertThat(i.getMarkers().findFirst(LocalVariableBinding.class)).isEmpty());
    }

    @Test
    void qualifiedClassNamespaceCompletesCompilerCoverage() {
        View v = view("obj = Object\nclass obj::Inner\nend\n");
        assertThat(v.named("obj")).extracting(LocalVariableBinding::getRole)
          .containsExactly(LocalVariableBinding.Role.Write, LocalVariableBinding.Role.Read);
        assertThat(v.ids("obj")).hasSize(1);
    }

    @Test
    void unrepresentedCompilerOccurrencesStillMakeCoverageIncomplete() {
        String source = "value = 1\nvalue\n";
        RubyLocalBindings omitted = new RubyLocalBindings(StandardCharsets.UTF_8);
        omitted.expect(RubyParser.parse(Path.of("coverage.rb"), new PrismSource(source, StandardCharsets.UTF_8)).value);
        Rb.CompilationUnit parsed = (Rb.CompilationUnit) RubyParser.builder().build().parse(source).findFirst().orElseThrow();
        // A parser path that fails to bind either occurrence must fail closed, even though the
        // complete parser now represents every occurrence in the former regression fixture.
        assertThat(omitted.finish(parsed).getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences())
          .isEqualTo(2);
    }

    @Test
    void namedRegexpCapturesRetainTheirImplicitWrites() {
        View v = view("/(?<first>x)(?<second>y)/ =~ value\nputs first, second\n");
        for (String name : List.of("first", "second")) {
            assertThat(v.ids(name)).hasSize(1);
            assertThat(v.named(name)).extracting(LocalVariableBinding::getRole)
              .containsExactly(LocalVariableBinding.Role.Write, LocalVariableBinding.Role.Read);
        }
    }

    @Test
    void heredocCallsAreVisibleAndComplete() {
        View v = inspect("""
          items.each do |arg|
            value = <<~DOC
              #{eval("arg")}
            DOC
          end
          """);
        assertThat(v.root().getUnresolvedReferences()).isZero();
        assertThat(v.methodNames).anyMatch(i -> i.getSimpleName().equals("eval"));
    }

    @Test
    void bindingsAreLocalToOneParse() {
        View a = view("x = 1\nx\n");
        View b = view("x = 1\nx\n");
        assertThat(a.ids("x")).doesNotContainAnyElementsOf(b.ids("x"));
    }

    private static View view(String source) {
        View view = inspect(source);
        assertThat(view.root().getUnresolvedReferences()).as("compiler occurrences missing from the LST").isZero();
        return view;
    }

    private static View inspect(String source) {
        Object parsed = RubyParser.builder().build().parse(source).findFirst().orElseThrow();
        assertThat(parsed).isInstanceOf(Rb.CompilationUnit.class);
        Rb.CompilationUnit cu = (Rb.CompilationUnit) parsed;
        assertThat(cu.printAll()).isEqualTo(source);
        View view = new View();
        new RubyVisitor<Integer>() {
            @Override public J preVisit(J tree, Integer p) {
                for (LocalVariableBinding binding : tree.getMarkers().findAll(LocalVariableBinding.class)) {
                    if (view.seenBindings.add(binding.getId())) {
                        view.bindings.add(binding);
                    }
                }
                for (LocalScope scope : tree.getMarkers().findAll(LocalScope.class)) {
                    if (view.seenScopes.add(scope.getId())) {
                        view.scopes.add(scope);
                    }
                }
                if (tree instanceof Rb.Hash.KeyValue && tree.getMarkers().findFirst(ImplicitValue.class).isPresent()) {
                    view.implicitValueBindings.addAll(((Rb.Hash.KeyValue) tree).getValue().getMarkers().findAll(LocalVariableBinding.class));
                }
                return tree;
            }
            @Override public J visitMethodInvocation(J.MethodInvocation method, Integer p) {
                view.methodNames.add(method.getName());
                assertThat(method.getMethodType()).isNull();
                return super.visitMethodInvocation(method, p);
            }
        }.visit(cu, 0);
        return view;
    }

    private static class View {
        final Set<UUID> seenBindings = new HashSet<>();
        final Set<UUID> seenScopes = new HashSet<>();
        final List<LocalVariableBinding> bindings = new ArrayList<>();
        final List<LocalScope> scopes = new ArrayList<>();
        final List<LocalVariableBinding> implicitValueBindings = new ArrayList<>();
        final List<J.Identifier> methodNames = new ArrayList<>();
        List<LocalVariableBinding> named(String name) {
            return bindings.stream().filter(b -> b.getName().equals(name)).collect(Collectors.toList());
        }
        Set<UUID> ids(String name) {
            return named(name).stream().map(LocalVariableBinding::getBindingId).collect(Collectors.toSet());
        }
        LocalScope root() {
            return scopes.stream().filter(s -> s.getKind() == LocalScope.Kind.Program).findFirst().orElseThrow();
        }
    }
}
