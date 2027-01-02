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
package org.openrewrite.maven.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.TreeVisitor;
import org.openrewrite.config.ScannedPreconditions;
import org.openrewrite.scheduling.RecipeRunCycle;

import java.nio.file.Path;
import java.util.Collection;

import static org.openrewrite.config.ScannedPreconditions.Applicability.APPLICABLE;

/**
 * Whether the recipe that is running may change a version in one file that other files use, going by which of those files
 * its preconditions apply to.
 */
public final class ApplicableFiles {
    /**
     * False when the host running this recipe is older than the recipe. Files the preconditions don't apply to then stay as
     * they are.
     */
    private static final boolean ALTERNATIVES_SUPPORTED = hasAlternatives();

    private ApplicableFiles() {
    }

    private static boolean hasAlternatives() {
        try {
            ScannedPreconditions.class.getMethod("or", Recipe.class, TreeVisitor.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * @param alternative Also visits a file the preconditions don't apply to, for a version in it that other files use.
     */
    public static void scan(SourceFile file, @Nullable TreeVisitor<?, ExecutionContext> alternative, ExecutionContext ctx) {
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        Recipe recipe = cycle == null ? null : cycle.getCurrentRecipe();
        if (recipe != null) {
            cycle.getPreconditions().scan(recipe, file);
            if (alternative != null && ALTERNATIVES_SUPPORTED) {
                cycle.getPreconditions().or(recipe, alternative);
            }
        }
    }

    public static boolean isAll(Collection<Path> files, ExecutionContext ctx) {
        return !files.isEmpty() && count(files, ctx) == files.size();
    }

    /**
     * Whether a version has to stay, because only some of the files using it are to change and none of those declaring it.
     */
    public static boolean isOnlySome(Collection<Path> declaring, Collection<Path> using, ExecutionContext ctx) {
        if (declaring.isEmpty() || count(declaring, ctx) > 0) {
            return false;
        }
        int applicable = count(using, ctx);
        return applicable > 0 && applicable < using.size();
    }

    private static int count(Collection<Path> files, ExecutionContext ctx) {
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        Recipe recipe = cycle == null ? null : cycle.getCurrentRecipe();
        if (recipe == null) {
            return files.size();
        }
        ScannedPreconditions preconditions = cycle.getPreconditions();
        int count = 0;
        for (Path file : files) {
            if (preconditions.getApplicability(recipe, file) == APPLICABLE) {
                count++;
            }
        }
        return count;
    }
}
