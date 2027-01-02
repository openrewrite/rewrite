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
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.config.DeclarativeRecipe.BellwetherDecorated;
import org.openrewrite.config.DeclarativeRecipe.PreconditionBellwether;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.quark.Quark;

import java.nio.file.Path;
import java.util.*;

import static org.openrewrite.config.DeclarativeRecipe.isScanningRequired;

/**
 * Which files the YAML preconditions above a recipe apply to, recorded while scanning. It never keeps a file, so this
 * can be unknown when a precondition depends on every source file.
 */
@Incubating(since = "8.146.0")
@RequiredArgsConstructor
public class ScannedPreconditions {
    private final Cursor rootCursor;
    private final ExecutionContext ctx;

    private final Map<DeclarativeRecipe, Map<Path, Applicability>> applicabilities = new IdentityHashMap<>();

    /**
     * The small markers of files that a precondition depending on every source file may apply to.
     */
    private final Map<Path, Markers> markers = new HashMap<>();
    private final Map<DeclarativeRecipe, Map<Path, Applicability>> applicabilitiesByMarkers = new IdentityHashMap<>();
    private final Map<Recipe, Set<TreeVisitor<?, ExecutionContext>>> alternatives = new IdentityHashMap<>();

    public enum Applicability {
        APPLICABLE,
        NOT_APPLICABLE,

        /**
         * A precondition depends on every source file, and on more than the project that the file belongs to.
         */
        UNKNOWN
    }

    /**
     * @param recipe The recipe scanning the file, as it appears in the recipe tree that is running.
     */
    public void scan(Recipe recipe, SourceFile sourceFile) {
        for (PreconditionBellwether bellwether : bellwethers(recipe)) {
            DeclarativeRecipe declarative = bellwether.getDeclarativeRecipe();
            applicabilities.computeIfAbsent(declarative, k -> new HashMap<>())
                    .computeIfAbsent(sourceFile.getSourcePath(), k -> applicability(declarative, sourceFile));
        }
    }

    /**
     * Have the recipe also visit files that the preconditions don't apply to, where this visitor makes a change. Like
     * {@link Preconditions#or}, with the preconditions as the other visitor. It is only called for those files, and
     * only once every file has been scanned.
     */
    public void or(Recipe recipe, TreeVisitor<?, ExecutionContext> visitor) {
        alternatives.computeIfAbsent(undecorated(recipe), k -> new LinkedHashSet<>()).add(visitor);
    }

    @Nullable
    TreeVisitor<?, ExecutionContext> getAlternative(Recipe recipe) {
        Set<TreeVisitor<?, ExecutionContext>> visitors = alternatives.get(undecorated(recipe));
        //noinspection unchecked
        return visitors == null ? null : Preconditions.or(visitors.toArray(new TreeVisitor[0]));
    }

    private static Recipe undecorated(Recipe recipe) {
        Recipe r = recipe;
        while (r instanceof BellwetherDecorated) {
            r = ((BellwetherDecorated) r).getDelegate();
        }
        return r;
    }

    private Applicability applicability(DeclarativeRecipe declarative, SourceFile sourceFile) {
        List<Recipe> preconditions = declarative.getPreconditions();
        List<Recipe> decidedByFile = ListUtils.filter(preconditions, p -> !isScanningRequired(p));
        if (!isApplicable(decidedByFile, declarative, sourceFile)) {
            return Applicability.NOT_APPLICABLE;
        }
        if (decidedByFile.size() == preconditions.size()) {
            return Applicability.APPLICABLE;
        }
        markers.computeIfAbsent(sourceFile.getSourcePath(), k -> sourceFile.getMarkers().withMarkers(
                ListUtils.filter(sourceFile.getMarkers().getMarkers(), m -> !(m instanceof Heavyweight))));
        return Applicability.UNKNOWN;
    }

    /**
     * Some preconditions, such as whether a module has a dependency, only look at the project that a file belongs to. That is
     * so when they answer differently for a file with nothing but its markers and for one without any.
     */
    private Applicability applicabilityByMarkers(DeclarativeRecipe declarative, Path path) {
        List<Recipe> decidedByEveryFile = ListUtils.filter(declarative.getPreconditions(), DeclarativeRecipe::isScanningRequired);
        boolean withMarkers = isApplicable(decidedByEveryFile, declarative, quark(path, markers.getOrDefault(path, Markers.EMPTY)));
        boolean withoutMarkers = isApplicable(decidedByEveryFile, declarative, quark(path, Markers.EMPTY));
        return withMarkers == withoutMarkers ? Applicability.UNKNOWN :
                withMarkers ? Applicability.APPLICABLE : Applicability.NOT_APPLICABLE;
    }

    private static SourceFile quark(Path path, Markers markers) {
        return new Quark(Tree.randomId(), path, markers, null, null);
    }

    /**
     * Only call this once every file has been scanned.
     *
     * @return Whether the recipe can change the file, which it can't if it didn't scan it.
     */
    public Applicability getApplicability(Recipe recipe, Path path) {
        Applicability applicability = Applicability.APPLICABLE;
        for (PreconditionBellwether bellwether : bellwethers(recipe)) {
            Applicability a = applicabilities.getOrDefault(bellwether.getDeclarativeRecipe(), Collections.emptyMap())
                    .getOrDefault(path, Applicability.NOT_APPLICABLE);
            if (a == Applicability.UNKNOWN) {
                a = applicabilitiesByMarkers.computeIfAbsent(bellwether.getDeclarativeRecipe(), k -> new HashMap<>())
                        .computeIfAbsent(path, k -> applicabilityByMarkers(bellwether.getDeclarativeRecipe(), path));
            }
            if (a == Applicability.NOT_APPLICABLE) {
                return a;
            } else if (a == Applicability.UNKNOWN) {
                applicability = a;
            }
        }
        return applicability;
    }

    /**
     * Whether the preconditions apply to a file as it is now. Only call this once every file has been scanned.
     */
    public boolean isApplicable(Recipe recipe, SourceFile sourceFile) {
        return bellwethers(recipe).stream()
                .map(PreconditionBellwether::getDeclarativeRecipe)
                .allMatch(declarative -> isApplicable(declarative.getPreconditions(), declarative, sourceFile));
    }

    /**
     * Whether the recipe visits a file as it is now, because the preconditions apply to it or {@link #or} adds it. Only
     * call this for the recipe that {@link RecipeRunCycle#getCurrentRecipe()} returns.
     */
    public boolean isVisited(Recipe recipe, SourceFile sourceFile) {
        if (isApplicable(recipe, sourceFile)) {
            return true;
        }
        TreeVisitor<?, ExecutionContext> alternative = getAlternative(recipe);
        return alternative != null && alternative.isAcceptable(sourceFile, ctx) && alternative.visit(sourceFile, ctx) != sourceFile;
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
