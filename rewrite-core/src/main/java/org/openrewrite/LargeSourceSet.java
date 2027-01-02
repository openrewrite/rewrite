/*
 * Copyright 2023 the original author or authors.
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

import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * A source set that may be too large to be materialized in memory.
 * It contains operations for filtering and mapping that are optimized
 * for large repositories, though the same operations work on small repositories.
 * <p>
 * A large source set must always track of its initial state to be
 * able to produce {@link #getChangeset()} from that initial state
 * through any number of transformations to some end state.
 */
public interface LargeSourceSet {

    /**
     * Called by {@link RecipeScheduler} at the beginning of a scan/generate/edit cycle.
     *
     * @param definitelyLastCycle {@code true} if this is definitely the last cycle of a recipe; when called with a
     *                            value of {@code false} the next call to {@link #afterCycle(boolean)} could still be
     *                            called with {@code true}. This depends on whether any of the recipes requested an
     *                            additional cycle.
     */
    default void beforeCycle(boolean definitelyLastCycle) {
    }

    /**
     * Maintain context about what recipe is performing an edit or generating code.
     *
     * @param recipeStack A stack rooted at the currently operating recipe and extending up its containing recipes
     *                    to top-level recipe that a developer is running directly.
     */
    void setRecipe(List<Recipe> recipeStack);

    /**
     * Execute a transformation on all items.
     *
     * @param map A transformation on T
     * @return A new source set if the map function results in any changes, otherwise this source set is returned.
     */
    LargeSourceSet edit(UnaryOperator<@Nullable SourceFile> map);

    /**
     * Concatenate new items. Where possible, implementations should not iterate the entire source set in order
     * to accomplish this, since the ordering of {@link SourceFile} is not significant.
     *
     * @param ls The new item to insert
     * @return A new source set with the new item inserted.
     */
    LargeSourceSet generate(@Nullable Collection<? extends SourceFile> ls);

    /**
     * Called by {@link RecipeScheduler} at the conclusion of a scan/generate/edit cycle.
     */
    default void afterCycle(boolean lastCycle) {
    }

    /**
     * @return The set of changes (encompassing adds, edits, and deletions)
     * to the initial state.
     */
    Changeset getChangeset();

    /**
     * Get the original source file, before any edits. Returns null if it is not present.
     *
     * @param sourcePath The path of the source file to retrieve.
     * @return The original source file. Null if not present.
     */
    @Nullable
    SourceFile getBefore(Path sourcePath);

    /**
     * Get a source file as it is now, with the edits of earlier cycles. An implementation that edits files in place
     * returns it as it was when the cycle began. The default is only right in the first cycle.
     *
     * @param sourcePath The path the source file has now.
     * @return The source file, or null if there is none at that path.
     */
    @Incubating(since = "8.152.0")
    default @Nullable SourceFile getSourceFile(Path sourcePath) {
        return getBefore(sourcePath);
    }

    /**
     * Called when a recipe's {@code generate()} produces a file whose path collides with
     * an existing source file or with another generated file. The generated file is silently
     * dropped. Implementations may override this to detect the collision (e.g. the test
     * framework raises an assertion failure).
     *
     * @param sourcePath    The colliding source path.
     * @param existingFile  {@code true} if the collision is with an existing source file,
     *                      {@code false} if it's with another generated file.
     */
    default void onGenerateCollision(Path sourcePath, boolean existingFile) {
    }

    /**
     * Called when a recipe's {@code generate()} produces a file whose path is structurally invalid
     * (for example absolute, empty, not normalized, or outside the source root). The generated file
     * is dropped. Implementations may override this to detect the problem (e.g. the test framework
     * raises an assertion failure).
     *
     * @param sourcePath The invalid source path.
     */
    default void onGenerateInvalidPath(Path sourcePath) {
    }
}
