/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.java;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.RecipesThatMadeChanges;
import org.openrewrite.table.SourcesFileResults;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.*;

import static java.util.Collections.newSetFromMap;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.java;
import static org.openrewrite.java.Assertions.withSourceTypesOnClasspath;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * {@link ChangeType} and {@link ChangePackage} rename the types that the repository declares on the
 * {@link JavaSourceSet} marker of every file, so that recipes after them read the new names off the file.
 */
class OwnTypesTest implements RewriteTest {

    /**
     * The names in the packages a and b that each file's marker lists, by the simple name of its class.
     */
    private final Map<String, List<String>> before = new HashMap<>();
    private final Map<String, List<String>> after = new HashMap<>();
    private final Set<JavaSourceSet> markers = newSetFromMap(new IdentityHashMap<>());

    @BeforeEach
    void clear() {
        before.clear();
        after.clear();
        markers.clear();
    }

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(sources -> {
            withSourceTypesOnClasspath().accept(sources);
            // The files of a source set share their marker
            JavaSourceSet shared = sources.getFirst().getMarkers().findFirst(JavaSourceSet.class).orElseThrow();
            sources.replaceAll(s -> JavaSourceSet.updateOnSourceFile(s, sourceSet -> shared));
        });
    }

    private Recipe reader(Map<String, List<String>> seen) {
        return toRecipe(() -> new JavaIsoVisitor<>() {
            @Override
            public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
                assertThat(cu.getMarkers().findAll(JavaSourceSet.class)).hasSize(1);
                if (ctx.getCycle() == 1) {
                    JavaSourceSet sourceSet = cu.getMarkers().findFirst(JavaSourceSet.class).orElseThrow();
                    seen.put(cu.getClasses().getFirst().getSimpleName(), names(sourceSet));
                    if (seen == after) {
                        markers.add(sourceSet);
                    }
                }
                return cu;
            }
        });
    }

    private static List<String> names(JavaSourceSet sourceSet) {
        return sourceSet.getClasspath().stream().map(JavaType.FullyQualified::getFullyQualifiedName)
          .filter(name -> name.startsWith("a.") || name.startsWith("b.")).sorted().collect(toList());
    }

    private void assertAfter(String... names) {
        assertThat(after.values()).isNotEmpty().allSatisfy(seen -> assertThat(seen).containsExactly(names));
    }

    @DocumentExample
    @Test
    void changeType() {
        rewriteRun(
          spec -> spec
            .recipes(reader(before), new ChangeType("a.Old", "a.New", null), reader(after))
            .expectedCyclesThatMakeChanges(1).cycles(2)
            .dataTable(SourcesFileResults.Row.class, rows ->
              assertThat(rows.stream().map(SourcesFileResults.Row::getSourcePath).collect(toSet())).hasSize(2))
            .afterRecipe(run -> assertThat(run.getChangeset().getAllResults())
              .as("only the declaring and the referencing file").hasSize(2)),
          java("package a; class First {}", spec -> spec.afterRecipe(cu -> {
              assertThat(names(cu.getMarkers().findFirst(JavaSourceSet.class).orElseThrow())).contains("a.New");
              assertThat(cu.getMarkers().findFirst(RecipesThatMadeChanges.class)).isEmpty();
          })),
          java(
            """
              package a;
              class References {
                  Old old;
              }
              """,
            """
              package a;
              class References {
                  New old;
              }
              """
          ),
          java(
            """
              package a;
              class Old {
                  static class Nested {
                  }
              }
              """,
            """
              package a;
              class New {
                  static class Nested {
                  }
              }
              """
          ),
          java("package a; class Last {}")
        );
        assertThat(before.values()).hasSize(4).allSatisfy(names -> assertThat(names)
          .containsExactly("a.First", "a.Last", "a.Old", "a.Old$Nested", "a.References"));
        assertThat(after).as("also the files before the declaring one").hasSize(4);
        assertAfter("a.First", "a.Last", "a.New", "a.New$Nested", "a.References");
        assertThat(markers).as("the files share the updated marker").hasSize(1);
    }

    @Test
    void nestedType() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Outer.Old", "a.Outer.Mid", null),
            new ChangeType("a.Outer.Mid", "a.Outer.New", null), reader(after)),
          java("package a; class First {}"),
          java(
            "package a; class Outer { static class Old { static class Deep {} } }",
            "package a; class Outer { static class New { static class Deep {} } }"
          )
        );
        assertAfter("a.First", "a.Outer", "a.Outer$New", "a.Outer$New$Deep");
    }

    @Test
    void ignoredDefinitionKeepsItsName() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "b.New", true), reader(after)),
          java("package b; public class New {}"),
          java("package a; public class Old {}")
        );
        assertAfter("a.Old", "b.New");
    }

    @Test
    void renamedAndMoved() {
        Map<String, List<String>> between = new HashMap<>();
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.New", null), reader(between),
            new ChangePackage("a", "b", null), new ChangeType("b.New", "b.Last", null), reader(after)),
          java("package a.other; class Other {}"),
          java("package a; public class Old {} class Beside {}", "package b; public class Last {} class Beside {}")
        );
        assertThat(between.get("Other")).containsExactly("a.Beside", "a.New", "a.other.Other");
        assertAfter("a.other.Other", "b.Beside", "b.Last");
    }

    @Test
    void typeOfADependencyStays() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.New", null), reader(after))
            .beforeRecipe(sources -> sources.replaceAll(s -> JavaSourceSet.updateOnSourceFile(s, sourceSet -> {
                List<JavaType.FullyQualified> library = List.of(JavaType.ShallowClass.build("a.Old"));
                return sourceSet.withClasspath(library).withGavToTypes(Map.of("g:a:1", library));
            }))),
          java("package c; class First {}")
        );
        assertAfter("a.Old");
    }

    @Test
    void typeOfTheJdkStays() {
        rewriteRun(
          spec -> spec.recipes(new ChangePackage("javax.annotation", "a.annotation", true), reader(after))
            .beforeRecipe(sources -> sources.replaceAll(s -> JavaSourceSet.updateOnSourceFile(s, sourceSet ->
              sourceSet.withClasspath(List.of(JavaType.ShallowClass.build("javax.annotation.processing.Processor")))))),
          java("package c; class First {}")
        );
        assertAfter();
    }

    @Test
    void sourceSetThatListsNoneOfItsOwnTypesStaysSo() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.New", null), reader(after))
            .beforeRecipe(sources -> sources.replaceAll(s -> JavaSourceSet.updateOnSourceFile(s, sourceSet ->
              sourceSet.withClasspath(List.of())))),
          java("package a; class First {}"),
          java("package a; class Old {}", "package a; class New {}")
        );
        assertAfter();
    }

    @Test
    void changePackage() {
        rewriteRun(
          spec -> spec.recipes(new ChangePackage("a.old", "b", true), reader(after))
            .afterRecipe(run -> assertThat(run.getChangeset().getAllResults()).hasSize(2)),
          java("package a; class First {}"),
          java(
            "package a.old; public class Moved { static class Nested {} }",
            "package b; public class Moved { static class Nested {} }"
          ),
          java("package a.old.sub; public class Deep {}", "package b.sub; public class Deep {}"),
          java("package a; class Last {}")
        );
        assertThat(after).hasSize(4);
        assertAfter("a.First", "a.Last", "b.Moved", "b.Moved$Nested", "b.sub.Deep");
    }
}
