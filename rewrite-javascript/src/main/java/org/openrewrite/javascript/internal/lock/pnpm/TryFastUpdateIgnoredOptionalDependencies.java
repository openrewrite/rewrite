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

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateIgnoredOptionalDependencies.ts (pnpm 11.22.0):
 * the optional dependencies a widened {@code ignoredOptionalDependencies} now ignores removed from importers and
 * packages alike without resolving, the severed edges recorded for the shared epilogue.
 */
final class TryFastUpdateIgnoredOptionalDependencies {

    private TryFastUpdateIgnoredOptionalDependencies() {
    }

    static boolean tryFastUpdateIgnoredOptionalDependencies(
            LockfileObject lockfile, @Nullable List<@Nullable Object> ignoredOptionalDependencies,
            TryComposeFastUpdates.GraphEdits edits, PnpmRelease release) {
        Set<String> previous = strings(lockfile.getIgnoredOptionalDependencies());
        Set<String> current = strings(ignoredOptionalDependencies);
        List<String> addedPatterns = new ArrayList<>();
        for (String pattern : current) {
            if (!previous.contains(pattern)) {
                addedPatterns.add(pattern);
            }
        }
        boolean previousIgnoresByDefault = !previous.isEmpty();
        for (String pattern : previous) {
            previousIgnoresByDefault &= pattern.startsWith("!");
        }
        if (previous.size() == current.size() || !current.containsAll(previous) || previousIgnoresByDefault) {
            return false;
        }
        for (String pattern : addedPatterns) {
            if (pattern.startsWith("!")) {
                return false;
            }
        }
        Predicate<String> isIgnored = Matcher.createMatcher(new ArrayList<>(strings(ignoredOptionalDependencies)),
                release);
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            removeIgnoredOptionalDependencies(importer.getOptionalDependencies(), importer.getDependencies(),
                    importer.getSpecifiers(), isIgnored, edits, release);
            if (importer.getOptionalDependencies() != null && importer.getOptionalDependencies().isEmpty()) {
                importer.setOptionalDependencies(null);
            }
            if (importer.getDependencies() != null && importer.getDependencies().isEmpty()) {
                importer.setDependencies(null);
            }
        }
        if (lockfile.getPackages() != null) {
            for (PackageSnapshot snapshot : lockfile.getPackages().values()) {
                removeIgnoredOptionalDependencies(snapshot.getOptionalDependencies(), snapshot.getDependencies(), null,
                        isIgnored, edits, release);
                if (snapshot.getOptionalDependencies() != null && snapshot.getOptionalDependencies().isEmpty()) {
                    snapshot.setOptionalDependencies(null);
                }
                if (snapshot.getDependencies() != null && snapshot.getDependencies().isEmpty()) {
                    snapshot.setDependencies(null);
                }
            }
        }
        List<String> sorted = new ArrayList<>(current);
        sorted.sort(String::compareTo);
        lockfile.set("ignoredOptionalDependencies", new ArrayList<@Nullable Object>(sorted));
        return true;
    }

    private static void removeIgnoredOptionalDependencies(@Nullable Map<String, @Nullable String> optionalDependencies,
                                                          @Nullable Map<String, @Nullable String> dependencies,
                                                          @Nullable Map<String, @Nullable String> specifiers,
                                                          Predicate<String> isIgnored,
                                                          TryComposeFastUpdates.GraphEdits edits,
                                                          PnpmRelease release) {
        if (optionalDependencies == null) {
            return;
        }
        List<String> removed = new ArrayList<>();
        for (String dependency : optionalDependencies.keySet()) {
            if (isIgnored.test(dependency)) {
                removed.add(dependency);
            }
        }
        for (String dependency : removed) {
            for (Map<String, @Nullable String> references : Arrays.asList(optionalDependencies, dependencies)) {
                if (references == null || references.get(dependency) == null) {
                    continue;
                }
                DroppedEdges.recordDroppedEdge(edits.getDropped(), dependency, references.get(dependency), release);
                references.remove(dependency);
            }
            if (specifiers != null) {
                specifiers.remove(dependency);
            }
        }
    }

    private static Set<String> strings(@Nullable Object list) {
        Set<String> out = new LinkedHashSet<>();
        if (list instanceof List) {
            for (Object item : (List<?>) list) {
                out.add(Js.string(item));
            }
        }
        return out;
    }
}
