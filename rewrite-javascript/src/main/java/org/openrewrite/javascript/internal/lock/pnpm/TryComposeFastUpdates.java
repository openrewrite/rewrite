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
package org.openrewrite.javascript.internal.lock.pnpm;

import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import lombok.Value;
import org.jspecify.annotations.Nullable;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryComposeFastUpdates.ts (pnpm 11.22.0): every handler with
 * drift it can absorb applied to one candidate in place of a full resolution, removals first, then the shared graph
 * epilogue, patches, settings, and the catalogs and overrides rewrites that consult the resolver.
 */
final class TryComposeFastUpdates {

    private TryComposeFastUpdates() {
    }

    /**
     * {@code GraphEdits}: what the handlers severed, and whether an edge moved into or out of the optional ones.
     */
    @Getter
    @Setter
    static final class GraphEdits {
        private final Set<String> dropped = new LinkedHashSet<>();
        private boolean optionalFlagsAreStale;
    }

    @Value
    @Builder
    static class Drift {
        boolean importers;
        boolean ignoredOptionalDependencies;
        boolean patchedDependencies;
        boolean settings;
        boolean catalogs;
        boolean overrides;
    }

    @Value
    @Builder
    static class Options {
        Drift drift;
        TryFastUpdateImporters.FastImportersUpdateOptions importers;
        @Nullable List<@Nullable Object> ignoredOptionalDependencies;
        TryFastUpdatePatchedDependencies.Options patchedDependencies;
        TryFastUpdateSettings.Options settings;
        Map<String, @Nullable Map<String, @Nullable Object>> catalogs;
        Map<String, String> configuredOverrides;
        TryFastUpdateOverrides.@Nullable Options rewrite;
        PnpmRelease release;
    }

    static boolean tryComposeFastUpdates(LockfileObject candidate, Options opts) {
        PnpmRelease release = opts.getRelease();
        GraphEdits edits = new GraphEdits();
        if (opts.getDrift().isImporters() &&
            !TryFastUpdateImporters.tryFastUpdateImporters(candidate, opts.getImporters(), edits)) {
            return false;
        }
        if (opts.getDrift().isIgnoredOptionalDependencies() &&
            !TryFastUpdateIgnoredOptionalDependencies.tryFastUpdateIgnoredOptionalDependencies(candidate,
                    opts.getIgnoredOptionalDependencies(), edits, release)) {
            return false;
        }
        if (!finishGraphEdits(candidate, edits, release)) {
            return false;
        }
        if (opts.getDrift().isPatchedDependencies() &&
            !TryFastUpdatePatchedDependencies.tryFastUpdatePatchedDependencies(candidate,
                    opts.getPatchedDependencies(), release)) {
            return false;
        }
        if (opts.getDrift().isSettings() &&
            !TryFastUpdateSettings.tryFastUpdateSettings(candidate, opts.getSettings())) {
            return false;
        }
        if (opts.getDrift().isCatalogs() && !applyCatalogsUpdate(candidate, opts)) {
            return false;
        }
        if (opts.getDrift().isOverrides() &&
            !TryFastUpdateOverrides.tryFastUpdateOverrides(candidate, opts.getRewrite())) {
            return false;
        }
        return opts.getPatchedDependencies().getPatchedDependencies() == null ||
               TryFastUpdatePatchedDependencies.everyConfiguredPatchIsApplied(candidate,
                       opts.getPatchedDependencies(), release);
    }

    // the range-only rewrite first, so the entries it settles never reach the resolver
    private static boolean applyCatalogsUpdate(LockfileObject candidate, Options opts) {
        boolean rewroteRanges = TryFastUpdateCatalogs.tryFastUpdateCatalogs(candidate, opts.getCatalogs(),
                opts.getConfiguredOverrides(), opts.getRelease());
        TryFastUpdateCatalogVersions.CatalogVersionRewrite rewrite =
                TryFastUpdateCatalogVersions.tryFastUpdateCatalogVersions(candidate, opts.getCatalogs(),
                        opts.getRewrite());
        if (rewrite == TryFastUpdateCatalogVersions.CatalogVersionRewrite.APPLIED) {
            return true;
        }
        return rewrite == TryFastUpdateCatalogVersions.CatalogVersionRewrite.NOTHING_TO_MOVE && rewroteRanges;
    }

    // the prune, which recomputes each package's optional flag, then the peer suffix check over the survivors
    private static boolean finishGraphEdits(LockfileObject candidate, GraphEdits edits, PnpmRelease release) {
        Set<String> affected = edits.getDropped().isEmpty() ? edits.getDropped() :
                DroppedEdges.includeDroppedSubtrees(candidate, edits.getDropped(), release);
        if (!edits.getDropped().isEmpty() || edits.isOptionalFlagsAreStale()) {
            UpdateLockfile.pruneSharedLockfile(candidate, null);
        }
        if (!edits.getDropped().isEmpty()) {
            if (!DroppedEdges.peerSuffixesAreIndependentOf(candidate, edits.getDropped()) ||
                !DroppedEdges.peerContextsAreIndependentOf(candidate, affected, release) &&
                release.resolvesThePeerContextsAFastUpdateChanges()) {
                return false;
            }
            TryFastUpdateCatalogs.pruneUnreferencedCatalogEntries(candidate, release);
        }
        return true;
    }
}
