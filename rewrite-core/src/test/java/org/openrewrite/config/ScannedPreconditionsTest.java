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
import org.openrewrite.marker.SearchResult;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainText;

import java.net.URI;
import java.nio.file.Path;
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
}
