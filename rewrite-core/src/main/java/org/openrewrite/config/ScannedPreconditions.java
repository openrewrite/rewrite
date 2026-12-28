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

import lombok.RequiredArgsConstructor;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Incubating;
import org.openrewrite.Recipe;
import org.openrewrite.Singleton;
import org.openrewrite.SourceFile;
import org.openrewrite.config.DeclarativeRecipe.BellwetherDecorated;
import org.openrewrite.config.DeclarativeRecipe.PreconditionBellwether;
import org.openrewrite.internal.ListUtils;

import java.nio.file.Path;
import java.util.*;

import static org.openrewrite.config.DeclarativeRecipe.isScanningRequired;

/**
 * Which files the YAML preconditions above a recipe hold for, recorded while scanning. It never keeps a file, so the
 * answer is unknown when a precondition depends on every source file.
 */
@Incubating(since = "8.146.0")
@RequiredArgsConstructor
public class ScannedPreconditions {
    private final Cursor rootCursor;
    private final ExecutionContext ctx;

    private final Map<DeclarativeRecipe, Map<Path, Answer>> answers = new IdentityHashMap<>();

    private enum Answer {
        MET, NOT_MET, UNKNOWN
    }

    /**
     * @param recipe The recipe scanning the file, as it appears in the recipe tree that is running.
     */
    public void scanned(Recipe recipe, SourceFile sourceFile) {
        for (PreconditionBellwether bellwether : bellwethers(recipe)) {
            DeclarativeRecipe declarative = bellwether.getDeclarativeRecipe();
            answers.computeIfAbsent(declarative, k -> new HashMap<>())
                    .computeIfAbsent(sourceFile.getSourcePath(), k -> answer(declarative, sourceFile));
        }
    }

    private Answer answer(DeclarativeRecipe declarative, SourceFile sourceFile) {
        List<Recipe> preconditions = declarative.getPreconditions();
        List<Recipe> decidedByFile = ListUtils.filter(preconditions, p -> !isScanningRequired(p));
        if (!isApplicable(decidedByFile, declarative, sourceFile)) {
            return Answer.NOT_MET;
        }
        return decidedByFile.size() == preconditions.size() ? Answer.MET : Answer.UNKNOWN;
    }

    /**
     * @param ifUnknown What to return when a precondition depends on every source file.
     * @return False for a file that the recipe didn't scan.
     */
    public boolean isMet(Recipe recipe, Path path, boolean ifUnknown) {
        return bellwethers(recipe).stream()
                .map(b -> answers.getOrDefault(b.getDeclarativeRecipe(), Collections.emptyMap()).getOrDefault(path, Answer.NOT_MET))
                .allMatch(answer -> answer == Answer.MET || ifUnknown && answer == Answer.UNKNOWN);
    }

    /**
     * Whether the preconditions hold for a file as it is now. Only call this once every file has been scanned.
     */
    public boolean isMet(Recipe recipe, SourceFile sourceFile) {
        return bellwethers(recipe).stream()
                .map(PreconditionBellwether::getDeclarativeRecipe)
                .allMatch(declarative -> isApplicable(declarative.getPreconditions(), declarative, sourceFile));
    }

    private boolean isApplicable(List<Recipe> preconditions, DeclarativeRecipe declarative, SourceFile sourceFile) {
        // Singleton remembers the recipe position that first evaluates it, so evaluating it here would disable the
        // recipe it guards. Its repeats are already removed from the recipe list.
        List<Recipe> evaluated = ListUtils.filter(preconditions, p -> !(p instanceof Singleton));
        return evaluated.isEmpty() || declarative.andVisitors(evaluated, rootCursor, ctx).visit(sourceFile, ctx) != sourceFile;
    }

    private static List<PreconditionBellwether> bellwethers(Recipe recipe) {
        List<PreconditionBellwether> bellwethers = new ArrayList<>();
        for (Recipe r = recipe; r instanceof BellwetherDecorated; r = ((BellwetherDecorated) r).getDelegate()) {
            bellwethers.add(((BellwetherDecorated) r).getBellwether());
        }
        return bellwethers;
    }
}
