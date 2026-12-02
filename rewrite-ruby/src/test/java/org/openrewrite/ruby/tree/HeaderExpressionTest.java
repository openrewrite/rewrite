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
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.RubyParser;
import org.openrewrite.ruby.RubyVisitor;
import org.openrewrite.ruby.marker.LocalScope;
import org.openrewrite.ruby.marker.LocalVariableBinding;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HeaderExpressionTest {
    @Test
    void classNamespaceIsAnEditableOuterScopeRead() {
        Rb.CompilationUnit cu = parse("namespace = Module.new\nclass namespace::C; end\n");
        assertThat(reads(cu, "namespace")).hasSize(1);
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
        assertThat(rename(cu, "namespace", "receiver").printAll())
          .isEqualTo("receiver = Module.new\nclass receiver::C; end\n");
    }

    @Test
    void rescueSetterReceiverIsAnEditableRead() {
        Rb.CompilationUnit cu = parse("target = Object.new\nbegin; fail; rescue => target&.error; end\n");
        assertThat(reads(cu, "target")).hasSize(1);
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
        assertThat(rename(cu, "target", "receiver").printAll())
          .isEqualTo("receiver = Object.new\nbegin; fail; rescue => receiver&.error; end\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "class Api::V1::Controller < ApplicationController\nend\n",
      "class ::TopLevel; end\n",
      "class ::Api::C; class Inner; end; end\n",
      "class Api::Outer; class Nested::Inner; end; end\n",
      "class namespace()::C < superclass(); end\n",
      "namespace = Object; class (namespace)::C; end\n",
      "café = Module.new; class café::Δ; end\n",
      "namespace = Module.new\r\nclass namespace::C # comment\r\nend\r\n",
      "target = Object.new; begin; work; rescue => target.error; end\n",
      "target = Object.new; begin; work; rescue => target::error; end\n",
      "targets = []; index = 0; begin; work; rescue => targets[index]; end\n",
      "begin; work; rescue ArgumentError, TypeError => fetch_target().error; handle; ensure; finish; end\n",
      "begin; work; rescue => Namespace::Error; end\n",
      "def work; fail; rescue => receiver().error; handle; else; done; ensure; finish; end\n",
      "items.each do |target|; work; rescue => target&.error; handle; end\n",
      "begin\n work\nrescue ( # types\n TypeError) => receiver().error # target\n handle\nrescue StandardError => local\n handle(local)\nelse\n done\nensure\n finish\nend\n"
    })
    void expressionHeadersRoundTripAndHaveCompleteCoverage(String source) {
        Rb.CompilationUnit cu = parse(source);
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
        assertThat(new RubyIsoVisitor<Integer>().visit(cu, 0)).isSameAs(cu);
    }

    @Test
    void namespaceAndSuperclassReadsBelongToTheOuterScope() {
        Rb.CompilationUnit cu = parse("owner = Class.new\nitems.each do |arg|\n class owner::C < owner\n  inner = 1\n end\nend\n");
        List<LocalVariableBinding> reads = reads(cu, "owner");
        assertThat(reads).hasSize(2).allSatisfy(b -> {
            assertThat(b.getDepth()).isEqualTo(1);
            assertThat(b.getScopeId()).isEqualTo(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getScopeId());
        });
    }

    @Test
    void rescueReceiverRetainsItsCapturedBinding() {
        Rb.CompilationUnit cu = parse("target = Object.new\nitems.each { |ignored| begin; work; rescue => target.error; end }\n");
        assertThat(reads(cu, "target")).hasSize(1).allSatisfy(b -> {
            assertThat(b.getDepth()).isEqualTo(1);
            assertThat(b.getScopeId()).isEqualTo(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getScopeId());
        });
    }

    @Test
    void ordinaryClassVisitorsCanRenameTheTerminalName() {
        Rb.CompilationUnit cu = parse("class Api::C; class Inner; end; end\n");
        List<String> names = new ArrayList<>();
        SourceFile after = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration declaration, Integer p) {
                names.add(declaration.getSimpleName());
                J.ClassDeclaration c = super.visitClassDeclaration(declaration, p);
                return c.getSimpleName().equals("C") ? c.withName(c.getName().withSimpleName("D")) : c;
            }
        }.visitNonNull(cu, 0);
        assertThat(names).containsExactly("C", "Inner");
        assertThat(after.printAll()).isEqualTo("class Api::D; class Inner; end; end\n");
    }

    @Test
    void deletingTheDeclarationDeletesTheQualifiedWrapper() {
        Rb.CompilationUnit cu = parse("class Api::C; end\n");
        SourceFile after = (SourceFile) new RubyVisitor<Integer>() {
            @Override public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration declaration, Integer p) {
                return null;
            }
        }.visitNonNull(cu, 0);
        assertThat(after.printAll()).isEqualTo("\n");
    }

    @Test
    void methodCallsInBothKindsOfHeaderAreVisibleAndEditable() {
        String source = "class namespace()::C; end\nbegin; work; rescue error_type() => receiver().error; handle; end\n";
        List<String> names = new ArrayList<>();
        SourceFile after = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Integer p) {
                names.add(call.getSimpleName());
                J.MethodInvocation m = super.visitMethodInvocation(call, p);
                return m.withName(m.getName().withSimpleName("new_" + m.getSimpleName()));
            }
        }.visitNonNull(parse(source), 0);
        assertThat(names).containsExactlyInAnyOrder("namespace", "error_type", "receiver");
        String expected = source.replace("namespace()", "new_namespace()").replace("error_type()", "new_error_type()")
          .replace("receiver()", "new_receiver()");
        assertThat(after.printAll()).isEqualTo(expected);
        parse(expected);
    }

    @Test
    void indexAndSafeNavigationTargetsAreRealExpressionTrees() {
        Rb.CompilationUnit cu = parse("target = Object.new; slots = []; key = 0; begin; work; rescue TypeError => target&.error; handle; rescue => slots[key]; done; end\n");
        Rb.Rescue rescue = rescues(cu).get(0);
        assertThat(rescue.getGuardedTry().getCatches()).isEmpty();
        assertThat(rescue.getClauses()).hasSize(2);
        assertThat(rescue.getClauses().get(0).getReference()).isInstanceOf(J.FieldAccess.class);
        assertThat(rescue.getClauses().get(1).getReference()).isInstanceOf(J.ArrayAccess.class);
        assertThat(reads(cu, "slots")).hasSize(1);
        assertThat(reads(cu, "key")).hasSize(1);
        SourceFile after = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override public J.FieldAccess visitFieldAccess(J.FieldAccess access, Integer p) {
                J.FieldAccess f = super.visitFieldAccess(access, p);
                return f.withName(f.getName().withSimpleName("failure"));
            }
        }.visitNonNull(cu, 0);
        assertThat(after.printAll()).isEqualTo(cu.printAll().replace("&.error", "&.failure"));
    }

    @Test
    void legacyTryViewCanChangeBodiesWithoutFlatteningTargets() {
        Rb.CompilationUnit cu = parse("target = Object.new; begin; work; rescue => target&.error; handle; end\n");
        Rb.Rescue rescue = rescues(cu).get(0);
        assertThat(rescue.withTry(rescue.getTry())).isSameAs(rescue);
        J.Try legacy = rescue.getTry();
        J.Try.Catch c = legacy.getCatches().get(0);
        J.Try edited = legacy.withCatches(List.of(c.withBody(c.getBody().withPrefix(Space.format("  ")))));
        Rb.Rescue changed = rescue.withTry(edited);
        assertThat(changed.getClauses()).hasSize(1);
        assertThat(changed.getClauses().get(0).getReference()).isSameAs(rescue.getClauses().get(0).getReference());
        assertThat(changed.getClauses().get(0).getBody().getPrefix().getWhitespace()).isEqualTo("  ");
        assertThat(rescue.withTry(legacy.withCatches(List.of())).getClauses()).isEmpty();
    }

    @Test
    void legacyTryViewRejectsAnOpaqueComplexTargetEdit() {
        Rb.Rescue rescue = rescues(parse("begin; work; rescue => receiver().error; end\n")).get(0);
        J.Try legacy = rescue.getTry();
        J.Try.Catch c = legacy.getCatches().get(0);
        J.VariableDeclarations param = c.getParameter().getTree();
        J.VariableDeclarations.NamedVariable v = param.getVariables().get(0);
        J.Try.Catch edited = c.withParameter(c.getParameter().withTree(param.withVariables(
          List.of(v.withName(v.getName().withSimpleName("other().error"))))));
        assertThatThrownBy(() -> rescue.withTry(legacy.withCatches(List.of(edited))))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("withReference");
        assertThatThrownBy(() -> rescue.withClauses(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theFiveArgumentLegacyRescueConstructorStillWorks() {
        Rb.Rescue rescue = rescues(parse("begin; work; rescue Error => e; handle(e); end\n")).get(0);
        assertThat(rescue.getClauses()).isNull();
        Rb.Rescue old = new Rb.Rescue(rescue.getId(), rescue.getPrefix(), rescue.getMarkers(), rescue.getTry(), rescue.getElse());
        assertThat(old.printTrimmed(new org.openrewrite.ruby.internal.RubyPrinter<>())).isEqualTo(
          rescue.printTrimmed(new org.openrewrite.ruby.internal.RubyPrinter<>()));
    }

    @Test
    void allActualTreeIdsRemainUniqueAndHeaderSearchFencesHaveRealCursors() {
        Rb.CompilationUnit cu = parse("target = Object.new; class namespace()::C; end; begin; work; rescue Error, Other => target&.error; handle; end\n");
        Set<UUID> ids = new HashSet<>();
        Map<UUID, Class<?>> marked = new LinkedHashMap<>();
        SourceFile after = (SourceFile) new RubyVisitor<Integer>() {
            @Override public J preVisit(J tree, Integer p) {
                assertThat(ids.add(tree.getId())).as("duplicate tree id on %s", tree.getClass()).isTrue();
                return tree;
            }
            @Override public J postVisit(J tree, Integer p) {
                if (tree instanceof Rb.QualifiedClass || tree instanceof Rb.RescueClause ||
                    tree instanceof J.ClassDeclaration || tree instanceof J.FieldAccess || tree instanceof J.MultiCatch ||
                    tree.getMarkers().findFirst(LocalVariableBinding.class).isPresent()) {
                    UUID id = Tree.randomId(); marked.put(id, tree.getClass());
                    return tree.withMarkers(tree.getMarkers().add(new SearchResult(id, null)));
                }
                return tree;
            }
        }.visitNonNull(cu, 0);
        String text = after.printAll(new PrintOutputCapture<>(0, new PrintOutputCapture.MarkerPrinter() {
            @Override public String beforeSyntax(org.openrewrite.marker.Marker marker, org.openrewrite.Cursor cursor,
                                                  java.util.function.UnaryOperator<String> wrapper) {
                if (!(marker instanceof SearchResult)) return "";
                assertThat(cursor.getParentOrThrow().getValue().getClass()).isEqualTo(marked.get(marker.getId()));
                return "{{" + marker.getId() + "}}";
            }
            @Override public String afterSyntax(org.openrewrite.marker.Marker marker, org.openrewrite.Cursor cursor,
                                                 java.util.function.UnaryOperator<String> wrapper) {
                return marker instanceof SearchResult ? "{{" + marker.getId() + "}}" : "";
            }
        }));
        for (UUID id : marked.keySet()) assertThat(text.split("\\Q{{" + id + "}}\\E", -1)).hasSize(3);
        assertThat(text.replaceAll("\\{\\{[0-9a-f-]{36}}}", "")).isEqualTo(cu.printAll());
    }

    private static List<Rb.Rescue> rescues(Rb.CompilationUnit cu) {
        List<Rb.Rescue> rescues = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override public Rb.Rescue visitRescue(Rb.Rescue rescue, Integer p) {
                rescues.add(rescue);
                return super.visitRescue(rescue, p);
            }
        }.visit(cu, 0);
        return rescues;
    }

    private static List<LocalVariableBinding> reads(Rb.CompilationUnit cu, String name) {
        List<LocalVariableBinding> reads = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override public J.Identifier visitIdentifier(J.Identifier id, Integer p) {
                id.getMarkers().findAll(LocalVariableBinding.class).stream()
                  .filter(b -> b.getName().equals(name) && b.getRole() == LocalVariableBinding.Role.Read)
                  .forEach(reads::add);
                return super.visitIdentifier(id, p);
            }
        }.visit(cu, 0);
        return reads;
    }

    private static Rb.CompilationUnit rename(Rb.CompilationUnit cu, String oldName, String newName) {
        return (Rb.CompilationUnit) new RubyIsoVisitor<Integer>() {
            @Override public J.Identifier visitIdentifier(J.Identifier id, Integer p) {
                J.Identifier i = super.visitIdentifier(id, p);
                if (i.getMarkers().findAll(LocalVariableBinding.class).stream().noneMatch(b -> b.getName().equals(oldName))) return i;
                return i.withSimpleName(newName).withMarkers(i.getMarkers().withMarkers(ListUtils.map(i.getMarkers().getMarkers(),
                  m -> m instanceof LocalVariableBinding && ((LocalVariableBinding) m).getName().equals(oldName) ?
                    ((LocalVariableBinding) m).withName(newName) : m)));
            }
        }.visitNonNull(cu, 0);
    }

    private static Rb.CompilationUnit parse(String source) {
        SourceFile sourceFile = RubyParser.builder().build().parse(source).findFirst().orElseThrow();
        assertThat(sourceFile).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(sourceFile.printAll()).isEqualTo(source);
        return (Rb.CompilationUnit) sourceFile;
    }
}
