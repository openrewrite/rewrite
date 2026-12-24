/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.java.marker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.java.ChangePackage;
import org.openrewrite.java.ChangeType;
import org.openrewrite.java.CreateEmptyJavaClass;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.java.Assertions.*;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * A recipe that renames a type a source set declares changes the files that declare or name it and no other, while the
 * recipes after it see the new name in every file.
 */
class DeclaredTypeChangesTest implements RewriteTest {

    /**
     * The types under {@code a} and {@code b} that each reader saw, by the simple name of the file's first class
     */
    private final Map<String, List<String>> before = new HashMap<>();
    private final Map<String, List<String>> after = new HashMap<>();

    @BeforeEach
    void clear() {
        before.clear();
        after.clear();
    }

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withSourceTypesOnClasspath());
    }

    private static Recipe reader(Map<String, List<String>> seen) {
        return toRecipe(() -> new JavaIsoVisitor<>() {
            @Override
            public J.CompilationUnit visitCompilationUnit(J.CompilationUnit cu, ExecutionContext ctx) {
                if (ctx.getCycle() == 1) {
                    // A generated file has no marker
                    JavaSourceSet.current(cu, ctx).ifPresent(sourceSet ->
                      seen.put(cu.getClasses().getFirst().getSimpleName(), names(sourceSet)));
                }
                return cu;
            }
        });
    }

    private static List<String> names(JavaSourceSet sourceSet) {
        return sourceSet.getClasspath().stream().map(JavaType.FullyQualified::getFullyQualifiedName)
          .filter(name -> name.startsWith("a.") || name.startsWith("b.")).sorted().collect(toList());
    }

    @DocumentExample
    @Test
    void changeType() {
        List<JavaSourceSet> markers = new ArrayList<>();
        rewriteRun(
          spec -> spec
            .recipes(reader(before), new ChangeType("a.Old", "a.New", null), reader(after))
            .expectedCyclesThatMakeChanges(1).cycles(2)
            .afterRecipe(run -> {
                // Only the declaring and the referencing file are results
                assertThat(run.getChangeset().getAllResults()).hasSize(2);
                run.getChangeset().getAllResults().forEach(r ->
                  markers.add(r.getAfter().getMarkers().findFirst(JavaSourceSet.class).orElseThrow()));
            }),
          // Visited by every recipe before the declaring file is visited by any
          java("package a; class First {}"),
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
              """,
            spec -> spec.path("src/main/java/a/Old.java").afterRecipe(cu ->
              assertThat(cu.getSourcePath()).endsWithRaw(java.nio.file.Path.of("a/New.java")))
          ),
          java("package a; class Last {}")
        );
        assertThat(before.values()).hasSize(4).allSatisfy(names -> assertThat(names)
          .containsExactly("a.First", "a.Last", "a.Old", "a.Old$Nested", "a.References"));
        assertThat(after.values()).hasSize(4).allSatisfy(names -> assertThat(names)
          .containsExactly("a.First", "a.Last", "a.New", "a.New$Nested", "a.References"));
        assertThat(markers).as("the markers of changed files keep the names from before the run")
          .allSatisfy(marker -> assertThat(names(marker)).contains("a.Old").doesNotContain("a.New"));
    }

    @Test
    void theOtherTypesOfTheFileMoveToTheNewPackage() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "b.New", null), reader(after)),
          java("package a; class First {}"),
          java(
            "package a; public class Old {} class Beside { static class Nested {} }",
            "package b; public class New {} class Beside { static class Nested {} }"
          )
        );
        assertThat(after.get("First")).containsExactly("a.First", "b.Beside", "b.Beside$Nested", "b.New");
    }

    @Test
    void nestedType() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Outer$Old", "a.Outer$New", null), reader(after)),
          java("package a; class First {}"),
          java(
            "package a; class Outer { static class Old { static class Deep {} } }",
            "package a; class Outer { static class New { static class Deep {} } }"
          )
        );
        assertThat(after.get("First")).containsExactly("a.First", "a.Outer", "a.Outer$New", "a.Outer$New$Deep");
    }

    @Test
    void ignoredDefinitionKeepsItsName() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "b.New", true), reader(after)),
          java("package b; public class New {}"),
          java("package a; public class Old {}"),
          java(
            """
              package a;
              
              class References {
                  Old old;
              }
              """,
            """
              package a;
              
              import b.New;
              
              class References {
                  New old;
              }
              """
          )
        );
        assertThat(after.values()).allSatisfy(names -> assertThat(names)
          .containsExactly("a.Old", "a.References", "b.New"));
    }

    @Test
    void renamedTwice() {
        Map<String, List<String>> between = new HashMap<>();
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.Mid", null), reader(between),
            new ChangeType("a.Mid", "a.New", null), reader(after)).expectedCyclesThatMakeChanges(1),
          java("package a; class First {}"),
          java("package a; class Old {}", "package a; class New {}")
        );
        assertThat(between.get("First")).containsExactly("a.First", "a.Mid");
        assertThat(after.get("First")).containsExactly("a.First", "a.New");
    }

    @Test
    void renamedAndMovedByRecipesThatEachScanTheOriginal() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.New", null), new ChangePackage("a", "b", null),
            new ChangeType("b.New", "b.Last", null), reader(after)),
          java("package a.other; class First {}"),
          java(
            "package a; public class Old {} class Beside {}",
            "package b; public class Last {} class Beside {}"
          )
        );
        assertThat(after.get("First")).containsExactly("a.other.First", "b.Beside", "b.Last");
    }

    @Test
    void aDependencysTypeOfTheNameStays() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.New", null), reader(after))
            .beforeRecipe(sources -> sources.replaceAll(s -> JavaSourceSet.updateOnSourceFile(s, sourceSet ->
              sourceSet.withGavToTypes(Map.of("g:a:1", List.of(JavaType.ShallowClass.build("a.Old"))))))),
          java("package a; class First {}"),
          java("package a; class Old {}", "package a; class New {}")
        );
        assertThat(after.get("First")).containsExactly("a.First", "a.New", "a.Old");
    }

    @Test
    void aSourceSetThatListsNoneOfItsOwnTypesStaysSo() {
        rewriteRun(
          spec -> spec.recipes(new ChangeType("a.Old", "a.New", null), reader(after))
            .beforeRecipe(sources -> sources.replaceAll(s -> JavaSourceSet.updateOnSourceFile(s, sourceSet ->
              sourceSet.withClasspath(List.of())))),
          java("package a; class First {}"),
          java("package a; class Old {}", "package a; class New {}")
        );
        assertThat(after.get("First")).isEmpty();
    }

    @Test
    void changePackage() {
        rewriteRun(
          spec -> spec.recipes(reader(before), new ChangePackage("a.old", "b", true), reader(after)),
          java("package a; class First {}"),
          java(
            "package a.old; public class Moved { static class Nested {} }",
            "package b; public class Moved { static class Nested {} }"
          ),
          java("package a.old.sub; public class Deep {}", "package b.sub; public class Deep {}")
        );
        assertThat(before.get("First")).containsExactly("a.First", "a.old.Moved", "a.old.Moved$Nested", "a.old.sub.Deep");
        assertThat(after.get("First")).containsExactly("a.First", "b.Moved", "b.Moved$Nested", "b.sub.Deep");
    }

    @Test
    void createdClass() {
        rewriteRun(
          spec -> spec.recipes(reader(before), new CreateEmptyJavaClass("src/main/java", "a", "public", "Created", null, null),
            reader(after)).validateRecipeSerialization(false),
          java("package a; class First {}"),
          java(null, "package a;\n\npublic class Created {\n}", spec -> spec.path("src/main/java/a/Created.java"))
        );
        assertThat(before.get("First")).containsExactly("a.First");
        assertThat(after.get("First")).containsExactly("a.Created", "a.First");
    }
}
