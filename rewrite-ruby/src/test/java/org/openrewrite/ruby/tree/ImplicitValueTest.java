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
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Space;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.ruby.RubyVisitor;
import org.openrewrite.ruby.marker.ImplicitValue;
import org.openrewrite.ruby.marker.LocalVariableBinding;
import org.openrewrite.ruby.RubyIsoVisitor;
import org.openrewrite.ruby.RubyParser;
import org.openrewrite.ruby.marker.LocalScope;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.openrewrite.Tree.randomId;

import static org.assertj.core.api.Assertions.assertThat;

class ImplicitValueTest {
    @Test
    void implicitCallsAreVisibleToOrdinaryMethodVisitors() {
        Rb.CompilationUnit cu = parse("{session:}\n");
        List<String> calls = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                calls.add(method.getSimpleName());
                return super.visitMethodInvocation(method, p);
            }
        }.visit(cu, 0);
        assertThat(calls).containsExactly("session");
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
    }

    @Test
    void changedMethodRemainsACallWhenItsNewNameIsALocal() {
        Rb.CompilationUnit cu = parse("current_session = :local\n{session:}\n");
        SourceFile after = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                J.MethodInvocation m = super.visitMethodInvocation(method, p);
                return m.getSimpleName().equals("session") ? m.withName(m.getName().withSimpleName("current_session")) : m;
            }
        }.visitNonNull(cu, 0);
        assertThat(after.printAll()).isEqualTo("current_session = :local\n{session: current_session()}\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "{session:, Object:}\n",
      "consume(session:, Object:)\n",
      "x = 1; consume(x:); {x:}\n",
      "value => {x:}\n",
      "case value; in {x:, nested: {y:}}; [x, y]; end\n",
      "x = 1; proc { {x:} }\n",
      "{π:}\n",
      "café = 1; consume(café:)\n",
      "{session: , # after omitted value\r\n Object: }\r\n",
      "consume(\n  session:, # label\n  Object:,\n)\n"
    })
    void shorthandPrintsWithoutChangingFormatting(String source) {
        Rb.CompilationUnit cu = parse(source);
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
        assertThat(pairs(cu)).filteredOn(pair -> pair.getMarkers().findFirst(ImplicitValue.class).isPresent())
          .isNotEmpty().allSatisfy(pair -> {
            assertThat(pair.getMarkers().findFirst(ImplicitValue.class)).isPresent();
            assertThat(pair.getValue()).isNotInstanceOf(J.Empty.class);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "case value; in \"a\":; a; end\n",
      "case value; in 'a':; a; end\n",
      "value => {\"a\":}\n",
      "value in {\"a\":}\n",
      "value => {\"café\":}\n"
    })
    void quotedPatternKeysKeepTheirShorthand(String source) {
        parse(source);
    }

    @Test
    void quotedPatternKeyRetainsCompilerBinding() {
        Rb.CompilationUnit cu = parse("case value; in \"a\":; a; end\n");
        J.Identifier target = (J.Identifier) pairs(cu).getFirst().getValue();
        assertThat(target.getSimpleName()).isEqualTo("a");
        LocalVariableBinding binding = target.getMarkers().findFirst(LocalVariableBinding.class).orElseThrow();
        assertThat(binding.getRole()).isEqualTo(LocalVariableBinding.Role.Write);
        List<LocalVariableBinding.Role> roles = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override public J.Identifier visitIdentifier(J.Identifier identifier, Integer p) {
                identifier.getMarkers().findFirst(LocalVariableBinding.class)
                  .filter(b -> b.getBindingId().equals(binding.getBindingId()))
                  .ifPresent(b -> roles.add(b.getRole()));
                return super.visitIdentifier(identifier, p);
            }
        }.visit(cu, 0);
        assertThat(roles).containsExactly(LocalVariableBinding.Role.Write, LocalVariableBinding.Role.Read);
        assertThat(cu.getMarkers().findFirst(LocalScope.class).orElseThrow().getUnresolvedReferences()).isZero();
    }

    @Test
    void renamedQuotedPatternTargetExpandsWithoutChangingItsKey() {
        assertEdited("value => {\"a\":}\n", "value => {\"a\": b}\n",
          pair -> pair.withValue(((J.Identifier) pair.getValue()).withSimpleName("b")));
    }

    @Test
    void renamedQuotedKeyExpandsWithoutChangingItsTarget() {
        assertEdited("value => {\"a\":}\n", "value => {\"b\": a}\n", pair -> {
            Rb.Symbol key = (Rb.Symbol) pair.getKey();
            return pair.withKey(key.withName(((J.Identifier) key.getName()).withSimpleName("b")));
        });
    }

    @Test
    void changingQuotedKeyDelimiterDoesNotHideTheTarget() {
        assertEdited("value => {\"a\":}\n", "value => {'a': a}\n",
          pair -> pair.withKey(((Rb.Symbol) pair.getKey()).withDelimiter("'")));
    }

    @Test
    void quotingOrdinaryHashKeyKeepsItsValueExplicit() {
        assertEdited("a = 1; {a:}\n", "a = 1; {\"a\": a}\n",
          pair -> pair.withKey(((Rb.Symbol) pair.getKey()).withDelimiter("\"")));
    }

    @Test
    void localReadsAndPatternTargetsRetainTheirCompilerBinding() {
        List<Rb.Hash.KeyValue> values = pairs(parse("x = 1; {x:}; value => {y:}\n"));
        assertThat(values).hasSize(2);
        assertThat(values.get(0).getValue().getMarkers().findFirst(LocalVariableBinding.class).orElseThrow().getRole())
          .isEqualTo(LocalVariableBinding.Role.Read);
        assertThat(values.get(1).getValue().getMarkers().findFirst(LocalVariableBinding.class).orElseThrow().getRole())
          .isEqualTo(LocalVariableBinding.Role.Write);
        assertThat(pairs(parse("{session:, Object:}\n")))
          .allSatisfy(pair -> assertThat(pair.getValue().getMarkers().findFirst(LocalVariableBinding.class)).isEmpty());
    }

    @Test
    void renamedLocalReadExpandsWithoutRenamingItsKey() {
        assertEdited("x = 1; y = 2; {x:}\n", "x = 1; y = 2; {x: y}\n",
          pair -> pair.withValue(((J.Identifier) pair.getValue()).withSimpleName("y")));
    }

    @Test
    void renamedPatternTargetExpandsWithoutRenamingItsKey() {
        assertEdited("value => {x:}\n", "value => {x: y}\n",
          pair -> pair.withValue(((J.Identifier) pair.getValue()).withSimpleName("y")));
    }

    @Test
    void renamedConstantExpandsWithoutRenamingItsKey() {
        assertEdited("{Object:}\n", "{Object: String}\n",
          pair -> pair.withValue(((J.Identifier) pair.getValue()).withSimpleName("String")));
    }

    @Test
    void changedKeyPreservesTheOriginalCall() {
        assertEdited("{session:}\n", "{token: session()}\n", pair -> {
            Rb.Symbol key = (Rb.Symbol) pair.getKey();
            return pair.withKey(key.withName(((J.Identifier) key.getName()).withSimpleName("token")));
        });
    }

    @Test
    void changingBothNamesKeepsMethodDispatchExplicit() {
        assertEdited("current_session = :local; {session:}\n", "current_session = :local; {current_session: current_session()}\n", pair -> {
            Rb.Symbol key = (Rb.Symbol) pair.getKey();
            J.MethodInvocation call = (J.MethodInvocation) pair.getValue();
            return pair.withKey(key.withName(((J.Identifier) key.getName()).withSimpleName("current_session")))
              .withValue(call.withName(call.getName().withSimpleName("current_session")));
        });
    }

    @Test
    void changedCallArgumentsAndSelectArePrinted() {
        assertEdited("{session:}\n", "{session: session(1)}\n", pair ->
          pair.withValue(((J.MethodInvocation) pair.getValue()).withArguments(List.of(
            new J.Literal(randomId(), Space.EMPTY, org.openrewrite.marker.Markers.EMPTY,
              1, "1", null, org.openrewrite.java.tree.JavaType.Primitive.Int)))));
        assertEdited("{session:}\n", "{session: receiver.session()}\n", pair -> {
            J.MethodInvocation call = (J.MethodInvocation) pair.getValue();
            return pair.withValue(call.withSelect(call.getName().withSimpleName("receiver")));
        });
    }

    @Test
    void aReplacementExpressionIsPrinted() {
        assertEdited("{session:}\n", "{session: nil}\n", pair -> pair.withValue(
          new J.Literal(randomId(), Space.EMPTY, org.openrewrite.marker.Markers.EMPTY,
            null, "nil", null, org.openrewrite.java.tree.JavaType.Primitive.Null)));
    }

    @Test
    void addedValueWhitespaceIsRetained() {
        assertEdited("{session:}\n", "{session:  session()}\n",
          pair -> pair.withValue(pair.getValue().withPrefix(Space.format("  "))));
    }

    @Test
    void searchMarkersOnEverySemanticChildHaveMatchingFencesAndRealCursors() {
        Rb.CompilationUnit cu = parse("x = 1; {session:, x:, Object:}\n");
        Map<UUID, String> trees = new LinkedHashMap<>();
        SourceFile marked = (SourceFile) new RubyVisitor<Integer>() {
            @Override public J postVisit(J tree, Integer p) {
                if (getCursor().firstEnclosing(Rb.Hash.KeyValue.class) != null) {
                    UUID id = randomId();
                    trees.put(id, tree.getClass().getSimpleName());
                    return tree.withMarkers(tree.getMarkers().add(new SearchResult(id, null)));
                }
                return tree;
            }
        }.visitNonNull(cu, 0);
        String fenced = marked.printAll(new PrintOutputCapture<>(0, new PrintOutputCapture.MarkerPrinter() {
            @Override public String beforeSyntax(org.openrewrite.marker.Marker marker, org.openrewrite.Cursor cursor,
                                                 UnaryOperator<String> wrapper) {
                if (!(marker instanceof SearchResult)) return "";
                assertThat(cursor.getParentOrThrow().getValue().getClass().getSimpleName()).isEqualTo(trees.get(marker.getId()));
                return "{{" + marker.getId() + "}}";
            }
            @Override public String afterSyntax(org.openrewrite.marker.Marker marker, org.openrewrite.Cursor cursor,
                                                UnaryOperator<String> wrapper) {
                return marker instanceof SearchResult ? "{{" + marker.getId() + "}}" : "";
            }
        }));
        assertThat(trees).isNotEmpty();
        for (UUID id : trees.keySet()) {
            assertThat(fenced.split("\\Q{{" + id + "}}\\E", -1)).hasSize(3);
        }
        assertThat(fenced.replaceAll("\\{\\{[0-9a-f-]{36}}}", "")).isEqualTo(cu.printAll());
    }

    private static List<Rb.Hash.KeyValue> pairs(Rb.CompilationUnit cu) {
        List<Rb.Hash.KeyValue> pairs = new ArrayList<>();
        new RubyIsoVisitor<Integer>() {
            @Override public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue pair, Integer p) {
                pairs.add(pair);
                return super.visitKeyValue(pair, p);
            }
        }.visit(cu, 0);
        return pairs;
    }

    private static void assertEdited(String before, String expected, UnaryOperator<Rb.Hash.KeyValue> edit) {
        Rb.CompilationUnit cu = parse(before);
        SourceFile after = (SourceFile) new RubyIsoVisitor<Integer>() {
            @Override public Rb.Hash.KeyValue visitKeyValue(Rb.Hash.KeyValue pair, Integer p) {
                return edit.apply(super.visitKeyValue(pair, p));
            }
        }.visitNonNull(cu, 0);
        assertThat(after.printAll()).isEqualTo(expected);
        parse(expected);
    }

    private static Rb.CompilationUnit parse(String source) {
        SourceFile file = RubyParser.builder().build().parse(source).findFirst().orElseThrow();
        assertThat(file).isInstanceOf(Rb.CompilationUnit.class);
        assertThat(file.printAll()).isEqualTo(source);
        return (Rb.CompilationUnit) file;
    }
}
