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
package org.openrewrite.csharp;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RewriteTest;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/**
 * One type whose declaration is spread across several files, which C# writes with {@code partial}.
 * <p>
 * The capability matrix records this for Go, C#, TypeScript and Python, and the relation corpus
 * reaches only the form where both declarations sit in one file, because a case there is one file by
 * construction. In C# the cross-file form is what code generation produces: a WinForms form beside
 * {@code Form1.Designer.cs}, a XAML class beside its generated {@code .g.cs}, and the hand-written
 * half of every source generator added since C# 9. Java cannot state it at all, so there is no Java
 * rule to inherit.
 * <p>
 * <strong>Unguarded, the model is right, and the direction is worth naming.</strong> Each file's
 * {@code J.ClassDeclaration} holds only the half that file wrote — correctly, since that is what the
 * file says — while the {@code JavaType.Class} every one of them points at carries the members of
 * both. Everywhere else in {@code doc/type-conformance.md} the syntax is faithful and the semantics
 * are Java's. Here the semantics are the language's own, assembled across compilation units, and it
 * is the syntax that no single tree holds whole.
 * <p>
 * <strong>Guarded, the model holds two configurations at once.</strong> Conditional compilation is
 * covered by parsing the {@code 2^N} permutations of the preprocessor symbols a file mentions, so
 * within one file a member behind an undefined {@code #if} stays reachable. That is per file, and
 * assembling a partial type is across files, and the two do not compose. Assembly itself is fine —
 * each half sees the other's unguarded members — but a guarded member reaches only the file that
 * wrote it, so one {@code Widget} carries three members and the other carries two in the same parse,
 * and the view missing it is the generated half, where a migration recipe works.
 * <p>
 * Neither answer is wrong on its own, which is what makes it hard to see. Both are roslyn's: three
 * members is what it reports with {@code FEATURE} defined and two is what it reports with no symbols
 * defined. {@code PartialGuardOracleTests} on the C# side records both, with the invariant that
 * matters here — roslyn binds one symbol per compilation, so its answer never depends on which file
 * asks. A member set that varies by file is therefore not a wrong answer but an answer to a question
 * the compiler has no form for.
 * <p>
 * Nothing about the type's shape differs between those two files. What differs is what the model
 * says the type means, which is why this is a semantic-model result and not a type one.
 * <p>
 * Both are the configuration finding that {@code GolangParser} shows for whole files, arriving a
 * level down. Go excludes a file and attributes nothing in it, which is at least absent; here a type
 * is populated differently from two directions and looks complete from each.
 */
class OneTypeFromManyFilesTest implements RewriteTest {

    @BeforeAll
    static void setUpFactory() {
        CSharpPrinterParityTest.setUpFactory();
    }

    @AfterEach
    void tearDown() {
        org.openrewrite.csharp.rpc.CSharpRewriteRpc.resetCurrent();
    }

    private static final Path FIRST_PATH = Paths.get("Partial.cs");
    private static final Path SECOND_PATH = Paths.get("Partial.Generated.cs");

    private static final String FIRST = """
      partial class Partial { public int First; }

      class Probe
      {
          Partial partial;
      }
      """;

    private static final String SECOND = """
      partial class Partial { public string Second; }
      """;

    /** A hand-written half guarding one member, the way a multi-targeted project guards it. */
    private static final String HANDWRITTEN = """
      partial class Widget
      {
          public int Always;
      #if FEATURE
          public string Guarded;
      #endif
      }
      """;

    /** The generated half, unguarded, as a source generator emits it, and the probe with it. */
    private static final String GENERATED = """
      partial class Widget { public int Generated; }

      class Probe
      {
          Widget widget;
      }
      """;

    /** The same guard inside one declaration rather than around it, in a single file. */
    private static final String GUARD_WITHIN_ONE_FILE = """
      partial class Partial
      {
          public int Always;
      #if FEATURE
          public string Conditional;
      #endif
      }

      class Probe
      {
          Partial partial;
      }
      """;

    /**
     * Unguarded: the stored type carries both halves, read from either file. A recipe reaching the
     * type through a field, its own declaration, or the other file's declaration gets the same type.
     */
    @Test
    void theStoredTypeCarriesMembersFromEveryFile() {
        List<SourceFile> parsed = parse(FIRST_PATH, FIRST, SECOND_PATH, SECOND);
        assertThat(parsed).as("both files are returned, each as its own SourceFile").hasSize(2);

        Map<String, List<String>> views = new LinkedHashMap<>();
        for (SourceFile sf : parsed) {
            views.putAll(partialViewsOf(sf));
        }
        assertThat(views)
                .as("every view of the type reaches both halves%n  %s", views)
                .hasSize(3)
                .allSatisfy((view, members) ->
                        assertThat(members).as("%s", view).containsExactly("First", "Second"));
    }

    /**
     * Unguarded: the syntax is per file, which is the half no single tree holds. A recipe editing a
     * class body is editing one part of the type rather than the type.
     */
    @Test
    void eachFilesSyntaxHoldsOnlyItsOwnHalf() {
        Map<String, List<String>> bodies = new LinkedHashMap<>();
        for (SourceFile sf : parse(FIRST_PATH, FIRST, SECOND_PATH, SECOND)) {
            new CSharpIsoVisitor<Integer>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                    if ("Partial".equals(cd.getSimpleName())) {
                        bodies.put(sf.getSourcePath().toString(), fieldNamesIn(cd));
                    }
                    return super.visitClassDeclaration(cd, p);
                }
            }.visit(sf, 0);
        }
        assertThat(bodies).as("%s", bodies).containsExactly(
                entry(FIRST_PATH.toString(), List.of("First")),
                entry(SECOND_PATH.toString(), List.of("Second")));
    }

    /**
     * The permutation working, within one file: the guarded member is represented even though no
     * symbol is defined, because the file is parsed under both branches.
     */
    @Test
    void aGuardWithinOneFileStillYieldsItsMember() {
        Map<String, List<String>> views = partialViewsOf(
                parse(Paths.get("Inline.cs"), GUARD_WITHIN_ONE_FILE).get(0));
        assertThat(views.values())
                .as("the guarded member is reachable from the one file that holds both branches%n  %s", views)
                .allSatisfy(members ->
                        assertThat(members).containsExactly("Always", "Conditional"));
    }

    /**
     * The defect, in the shape code generation produces: the guard sits on a member of the
     * hand-written half and the generated half is plain. Cross-file assembly itself composes —
     * each file sees the other's unguarded members — but the guarded member reaches only the file
     * that wrote it, so the type means two things in one parse. The view missing it is the
     * generated file, which is where a migration recipe does its work. Each set on its own is one
     * roslyn would report under some configuration; what roslyn cannot report is both at once, which
     * {@code PartialGuardOracleTests} pins. This records the behaviour so a fix turns it red rather
     * than going unnoticed.
     */
    @Test
    void aGuardedMemberReachesOnlyTheFileThatWroteIt() {
        Map<String, List<String>> declared = new LinkedHashMap<>();
        for (SourceFile sf : parse(Paths.get("Widget.cs"), HANDWRITTEN,
                Paths.get("Widget.g.cs"), GENERATED)) {
            new CSharpIsoVisitor<Integer>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                    if ("Widget".equals(cd.getSimpleName()) && cd.getType() instanceof JavaType.Class c) {
                        declared.put(sf.getSourcePath().toString(), memberNames(c));
                    }
                    return super.visitClassDeclaration(cd, p);
                }
            }.visit(sf, 0);
        }

        assertThat(declared)
                .as("one type, two member sets, decided by which file reaches it%n  %s", declared)
                .containsExactly(
                        entry("Widget.cs", List.of("Always", "Generated", "Guarded")),
                        entry("Widget.g.cs", List.of("Always", "Generated")));
    }

    /** Every view of {@code Partial} in one file: its own declaration, and the probe field. */
    private static Map<String, List<String>> partialViewsOf(SourceFile sf) {
        Map<String, List<String>> views = new LinkedHashMap<>();
        new CSharpIsoVisitor<Integer>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                if ("Partial".equals(cd.getSimpleName()) && cd.getType() instanceof JavaType.Class c) {
                    views.put(sf.getSourcePath() + " declaration", memberNames(c));
                }
                return super.visitClassDeclaration(cd, p);
            }

            @Override
            public J.VariableDeclarations.NamedVariable visitVariable(
                    J.VariableDeclarations.NamedVariable v, Integer p) {
                if ("partial".equals(v.getSimpleName()) && v.getVariableType() != null &&
                    v.getVariableType().getType() instanceof JavaType.Class c) {
                    views.put(sf.getSourcePath() + " field", memberNames(c));
                }
                return super.visitVariable(v, p);
            }
        }.visit(sf, 0);
        return views;
    }

    private static List<String> fieldNamesIn(J.ClassDeclaration cd) {
        List<String> names = new ArrayList<>();
        for (org.openrewrite.java.tree.Statement statement : cd.getBody().getStatements()) {
            if (statement instanceof J.VariableDeclarations vd) {
                vd.getVariables().forEach(v -> names.add(v.getSimpleName()));
            }
        }
        return names;
    }

    private static List<String> memberNames(JavaType.Class type) {
        return type.getMembers().stream().map(JavaType.Variable::getName).sorted().toList();
    }

    private static List<SourceFile> parse(Object... pathsAndSources) {
        List<Parser.Input> inputs = new ArrayList<>();
        for (int i = 0; i < pathsAndSources.length; i += 2) {
            inputs.add(Parser.Input.fromString((Path) pathsAndSources[i],
                    (String) pathsAndSources[i + 1]));
        }
        return CSharpParser.builder().build()
                .parseInputs(inputs, null,
                        new InMemoryExecutionContext(Throwable::printStackTrace))
                .toList();
    }
}
