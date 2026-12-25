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
package org.openrewrite;

import lombok.Value;
import lombok.With;
import org.junit.jupiter.api.Test;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.marker.BuildTool;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.RecipesThatMadeChanges;
import org.openrewrite.marker.SourceSet;
import org.openrewrite.table.RecipeRunStats;
import org.openrewrite.table.SourcesFileResults;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextVisitor;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * An edit that only updates the source set marker of a file is no change of the file.
 */
class SourceSetUpdateTest {
    private final List<String> read = new ArrayList<>();
    private int runs;

    @Value
    @With
    private static class TestSourceSet implements SourceSet {
        UUID id;
        String name;
    }

    private static PlainText file(String path, Marker marker) {
        PlainText text = PlainText.builder().sourcePath(java.nio.file.Path.of(path)).text("text").build();
        return text.withMarkers(text.getMarkers().add(marker));
    }

    private static PlainText sourceSetFile(String path) {
        return file(path, new TestSourceSet(randomId(), "old"));
    }

    private Recipe edit(UnaryOperator<PlainText> edit) {
        return toRecipe(() -> new PlainTextVisitor<>() {
            @Override
            public PlainText visitText(PlainText text, ExecutionContext ctx) {
                runs++;
                return edit.apply(text);
            }
        }).withCausesAnotherCycle(true);
    }

    private static PlainText updateSourceSet(PlainText text) {
        return text.withMarkers(text.getMarkers().map(m ->
          m instanceof TestSourceSet s && "old".equals(s.getName()) ? s.withName("new") : m));
    }

    private Recipe readSourceSet() {
        return toRecipe(() -> new PlainTextVisitor<>() {
            @Override
            public PlainText visitText(PlainText text, ExecutionContext ctx) {
                assertThat(text.getMarkers().findFirst(RecipesThatMadeChanges.class)).isEmpty();
                text.getMarkers().findFirst(SourceSet.class).ifPresent(s -> read.add(s.getName()));
                return text;
            }
        });
    }

    private static RecipeRun run(List<SourceFile> files, Recipe... recipes) {
        return new RecipeScheduler().scheduleRun(new org.openrewrite.config.CompositeRecipe(List.of(recipes)),
          new InMemoryLargeSourceSet(files), new InMemoryExecutionContext(t -> {
              throw new AssertionError(t);
          }), 3, 1);
    }

    private static List<String> changedPaths(RecipeRun run) {
        return run.getChangeset().getAllResults().stream()
          .map(r -> r.getAfter().getSourcePath().toString()).collect(toList());
    }

    @Test
    void noResultNoStatsAndNoOtherCycle() {
        RecipeRun run = run(List.of(sourceSetFile("a.txt"), sourceSetFile("b.txt")),
          edit(SourceSetUpdateTest::updateSourceSet), readSourceSet());

        assertThat(run.getChangeset().size()).isZero();
        assertThat(run.getDataTableRows(SourcesFileResults.class.getName())).isEmpty();
        assertThat(run.<RecipeRunStats.Row>getDataTableRows(RecipeRunStats.class.getName()))
          .isNotEmpty().allSatisfy(row -> assertThat(row.getSourceFilesChanged()).isZero());
        assertThat(runs).as("one cycle for each file").isEqualTo(2);
        assertThat(read).as("the next recipe reads the updated marker").containsExactly("new", "new");
    }

    @Test
    void onlyTheFileWhoseTextChangesIsAResult() {
        RecipeRun run = run(List.of(sourceSetFile("a.txt"), sourceSetFile("b.txt")),
          edit(text -> {
              PlainText updated = updateSourceSet(text);
              return text.getSourcePath().endsWith("b.txt") ? updated.withText("changed") : updated;
          }));

        assertThat(changedPaths(run)).containsExactly("b.txt");
        assertThat(run.<RecipeRunStats.Row>getDataTableRows(RecipeRunStats.class.getName()))
          .anySatisfy(row -> assertThat(row.getSourceFilesChanged()).isOne())
          .noneSatisfy(row -> assertThat(row.getSourceFilesChanged()).isGreaterThan(1));
    }

    @Test
    void anUpdateAfterAChangeIsPartOfTheResult() {
        RecipeRun run = run(List.of(sourceSetFile("a.txt")),
          edit(text -> text.withText("changed")), edit(SourceSetUpdateTest::updateSourceSet));

        Result result = run.getChangeset().getAllResults().getFirst();
        assertThat(result.getAfter().getMarkers().findFirst(SourceSet.class).orElseThrow().getName()).isEqualTo("new");
        assertThat(result.getAfter().getMarkers().findFirst(RecipesThatMadeChanges.class).orElseThrow().getRecipes())
          .as("the recipe that updated the marker didn't change the file").hasSize(1);
    }

    @Test
    void aResultMadeOfAnUpdateNamesNoRecipe() {
        // As a source set does that keeps every edited file, not only those that changed
        PlainText before = sourceSetFile("a.txt");
        PlainText after = updateSourceSet(before);
        assertThat(new Result(before, after).getRecipes()).isEmpty();
        BuildTool buildTool = new BuildTool(randomId(), BuildTool.Type.Gradle, "8.0");
        assertThat(new Result(before.withMarkers(before.getMarkers().add(buildTool)),
          after.withMarkers(after.getMarkers().add(buildTool.withVersion("9.0").withVersion("8.0")))).getRecipes())
          .as("a file read again has other instances of its markers").isEmpty();
        assertThatExceptionOfType(UnknownSourceFileChangeException.class)
          .isThrownBy(() -> new Result(before, before.withText("changed").withText("text")));
        assertThatExceptionOfType(UnknownSourceFileChangeException.class)
          .isThrownBy(() -> new Result(before, after.withText("changed")));
    }

    @Test
    void aMovedFileIsAResult() {
        RecipeRun run = run(List.of(sourceSetFile("a.txt")),
          edit(text -> updateSourceSet(text).withSourcePath(java.nio.file.Path.of("c.txt"))));
        assertThat(changedPaths(run)).containsExactly("c.txt");
    }

    @Test
    void anotherMarkersUpdateStaysAResult() {
        RecipeRun run = run(List.of(file("a.txt", new BuildTool(randomId(), BuildTool.Type.Gradle, "8.0"))),
          edit(text -> text.withMarkers(text.getMarkers().map(m ->
            m instanceof BuildTool b && "8.0".equals(b.getVersion()) ? b.withVersion("9.0") : m))));
        assertThat(changedPaths(run)).containsExactly("a.txt");
    }
}
