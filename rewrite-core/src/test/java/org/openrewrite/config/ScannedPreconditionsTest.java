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
package org.openrewrite.config;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.openrewrite.*;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.scheduling.RecipeRunCycle;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainText;

import java.net.URI;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.config.ScannedPreconditions.Applicability.*;

class ScannedPreconditionsTest {
    private final ExecutionContext ctx = new InMemoryExecutionContext();
    private final Cursor rootCursor = new Cursor(null, Cursor.ROOT_VALUE);
    private final ScannedPreconditions preconditions = new ScannedPreconditions(rootCursor, ctx);
    private final PlainText a = text("a.txt");
    private final PlainText b = text("b.txt");

    @Test
    void decidedDuringTheScan() {
        Recipe gated = gated(new FindPath("a.txt"));
        preconditions.scan(gated, a);
        preconditions.scan(gated, b);

        assertThat(preconditions.getApplicability(gated, a.getSourcePath())).isEqualTo(APPLICABLE);
        assertThat(preconditions.getApplicability(gated, b.getSourcePath())).isEqualTo(NOT_APPLICABLE);
    }

    @Test
    void dependsOnEveryFile() {
        DeclarativeRecipe declarative = declarative(new HasTwoFiles());
        Recipe gated = declarative.getRecipeList().get(1);
        DeclarativeRecipe.Accumulator acc = declarative.getAccumulator(rootCursor, ctx);
        preconditions.scan(gated, a);
        preconditions.scan(gated, b);
        declarative.getScanner(acc).visit(a, ctx, rootCursor);
        declarative.getScanner(acc).visit(b, ctx, rootCursor);

        assertThat(preconditions.getApplicability(gated, a.getSourcePath())).isEqualTo(UNKNOWN);
        assertThat(preconditions.isApplicable(gated, a)).as("with the file at hand").isTrue();
    }

    @Test
    void dependsOnTheProjectOfAFile() {
        DeclarativeRecipe declarative = declarative(new IsMarkedLikeAnotherFile());
        Recipe gated = declarative.getRecipeList().get(1);
        PlainText marked = a.withMarkers(Markers.build(java.util.List.of(new InProject(Tree.randomId()))));
        DeclarativeRecipe.Accumulator acc = declarative.getAccumulator(rootCursor, ctx);
        for (PlainText file : java.util.List.of(marked, b)) {
            preconditions.scan(gated, file);
            declarative.getScanner(acc).visit(file, ctx, rootCursor);
        }

        assertThat(preconditions.getApplicability(gated, marked.getSourcePath())).isEqualTo(APPLICABLE);
        assertThat(preconditions.getApplicability(gated, b.getSourcePath())).isEqualTo(UNKNOWN);
    }

    @Test
    void visitsFilesThatAnotherVisitorChanges() {
        AtomicInteger asked = new AtomicInteger();
        Recipe upgrade = new AlsoVisits("b.txt", asked);
        DeclarativeRecipe recipe = new DeclarativeRecipe("test.Gated", "Gated", "Gated.", java.util.Set.of(), null,
                URI.create("test"), false, java.util.List.of());
        recipe.addPrecondition(new FindPath("a.txt"));
        recipe.addUninitialized(upgrade);
        recipe.initialize(name -> null);

        java.util.List<Result> results = recipe.run(new org.openrewrite.internal.InMemoryLargeSourceSet(
                java.util.List.of(a, b, text("c.txt"))), ctx, 1, 1).getChangeset().getAllResults();

        assertThat(results).extracting(r -> r.getAfter().getSourcePath().toString()).containsExactlyInAnyOrder("a.txt", "b.txt");
        assertThat(asked).as("not asked where the preconditions apply").hasValue(2);
    }

    @Test
    void notScanned() {
        assertThat(preconditions.getApplicability(gated(new FindPath("a.txt")), a.getSourcePath())).isEqualTo(NOT_APPLICABLE);
    }

    private static Recipe gated(Recipe precondition) {
        return declarative(precondition).getRecipeList().get(1);
    }

    private static DeclarativeRecipe declarative(Recipe precondition) {
        DeclarativeRecipe recipe = new DeclarativeRecipe("test.Gated", "Gated", "Gated.", java.util.Set.of(), null,
                URI.create("test"), false, java.util.List.of());
        recipe.addPrecondition(precondition);
        recipe.addUninitialized(new FindAndReplace("x", "y", null, null, null, null, null, null));
        recipe.initialize(name -> null);
        return recipe;
    }

    private static PlainText text(String path) {
        return PlainText.builder().sourcePath(Path.of(path)).text("x").build();
    }

    static class FindPath extends Recipe {
        private final String path;

        FindPath(String path) {
            this.path = path;
        }

        @Override
        public String getDisplayName() {
            return "Find path";
        }

        @Override
        public String getDescription() {
            return "Find path.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    return tree instanceof SourceFile s && s.getSourcePath().toString().equals(path) ? SearchResult.found(tree) : tree;
                }
            };
        }
    }

    static class HasTwoFiles extends ScanningRecipe<AtomicInteger> {
        @Override
        public String getDisplayName() {
            return "Has two files";
        }

        @Override
        public String getDescription() {
            return "Has two files.";
        }

        @Override
        public AtomicInteger getInitialValue(ExecutionContext ctx) {
            return new AtomicInteger();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(AtomicInteger acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    acc.incrementAndGet();
                    return tree;
                }
            };
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(AtomicInteger acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    return tree != null && acc.get() == 2 ? SearchResult.found(tree) : tree;
                }
            };
        }
    }

    record InProject(UUID id) implements Marker {
        @Override
        public UUID getId() {
            return id;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <M extends Marker> M withId(UUID id) {
            return (M) new InProject(id);
        }
    }

    static class IsMarkedLikeAnotherFile extends ScanningRecipe<AtomicInteger> {
        @Override
        public String getDisplayName() {
            return "Is marked like another file";
        }

        @Override
        public String getDescription() {
            return "Is marked like another file.";
        }

        @Override
        public AtomicInteger getInitialValue(ExecutionContext ctx) {
            return new AtomicInteger();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(AtomicInteger acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    if (tree != null && tree.getMarkers().findFirst(InProject.class).isPresent()) {
                        acc.incrementAndGet();
                    }
                    return tree;
                }
            };
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(AtomicInteger acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    return tree != null && acc.get() > 0 && tree.getMarkers().findFirst(InProject.class).isPresent() ?
                            SearchResult.found(tree) : tree;
                }
            };
        }
    }

    static class AlsoVisits extends ScanningRecipe<AtomicInteger> {
        private final String path;
        private final AtomicInteger asked;

        AlsoVisits(String path, AtomicInteger asked) {
            this.path = path;
            this.asked = asked;
        }

        @Override
        public String getDisplayName() {
            return "Also visits";
        }

        @Override
        public String getDescription() {
            return "Also visits.";
        }

        @Override
        public AtomicInteger getInitialValue(ExecutionContext ctx) {
            return new AtomicInteger();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(AtomicInteger acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
                    if (acc.getAndIncrement() == 0) {
                        cycle.getPreconditions().or(cycle.getCurrentRecipe(), new TreeVisitor<>() {
                            @Override
                            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                                asked.incrementAndGet();
                                return new FindPath(path).getVisitor().visit(tree, ctx);
                            }
                        });
                    }
                    return tree;
                }
            };
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(AtomicInteger acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    return tree instanceof PlainText text ? text.withText("y") : tree;
                }
            };
        }
    }
}
