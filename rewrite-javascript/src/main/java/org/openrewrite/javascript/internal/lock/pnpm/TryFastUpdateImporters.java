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
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateImporters.ts (pnpm 11.18.0): a project's changed
 * specifier its locked version still satisfies is written beside that version, without resolving.
 */
final class TryFastUpdateImporters {

    private TryFastUpdateImporters() {
    }

    static boolean hasChangedProjectSpecifiers(LockfileObject lockfile, List<Verification.Project> projects) {
        for (Verification.Project project : projects) {
            ProjectSnapshot importer = lockfile.getImporters().get(project.getId());
            if (importer == null) {
                continue;
            }
            Map<String, @Nullable Object> specifiers = getManifestSpecifiers(project.getManifest());
            for (Map.Entry<String, @Nullable Object> specifier : specifiers.entrySet()) {
                if (!Js.strictEquals(importer.getSpecifiers().get(specifier.getKey()), specifier.getValue())) {
                    return true;
                }
            }
            // 11.21.0 also takes a removed dependency, which before leaves the importer path to fail its up-to-date
            // check (PnpmRelease#dropsARemovedDependencyWithoutResolving, asked where the removal succeeds)
            for (String alias : importer.getSpecifiers().keySet()) {
                if (isNullish(specifiers.get(alias))) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean tryFastUpdateImporters(LockfileObject lockfile, List<Verification.Project> projects,
                                          PnpmRelease release) {
        LockfileObject candidate = lockfile.copy();
        Set<String> dropped = new LinkedHashSet<>();
        boolean changed = false;
        for (Verification.Project project : projects) {
            ProjectSnapshot importer = candidate.getImporters().get(project.getId());
            if (importer == null) {
                return false;
            }
            Map<String, @Nullable Object> manifestSpecifiers = getManifestSpecifiers(project.getManifest());
            for (Map.Entry<String, @Nullable Object> entry : manifestSpecifiers.entrySet()) {
                String alias = entry.getKey();
                Object specifier = entry.getValue();
                if (Js.strictEquals(importer.getSpecifiers().get(alias), specifier)) {
                    continue;
                }
                String reference = firstReference(importer, alias);
                String version = reference == null ? null : DepPath.removeSuffix(reference);
                if (!(specifier instanceof String) || release.underSemver(semver -> NodeSemver.validRange(
                        (String) specifier, NodeSemver.Options.DEFAULT.release(semver))) == null ||
                    version == null || NodeSemver.valid(version, NodeSemver.Options.DEFAULT) == null ||
                    !release.underSemver(semver -> NodeSemver.satisfies(version, (String) specifier,
                            NodeSemver.Options.DEFAULT.release(semver)))) {
                    return false;
                }
                importer.getSpecifiers().put(alias, (String) specifier);
                changed = true;
            }
            for (String alias : new ArrayList<>(importer.getSpecifiers().keySet())) {
                if (!isNullish(manifestSpecifiers.get(alias))) {
                    continue;
                }
                dropped.add(alias);
                importer.getSpecifiers().remove(alias);
                for (String depField : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
                    Map<String, @Nullable String> refs = importer.field(depField);
                    if (refs != null) {
                        refs.remove(alias);
                        if (refs.isEmpty()) {
                            importer.setField(depField, null);
                        }
                    }
                }
                changed = true;
            }
        }
        if (!changed) {
            return false;
        }
        if (!dropped.isEmpty()) {
            UpdateLockfile.pruneSharedLockfile(candidate, null);
            if (!peerSuffixesAreIndependentOf(candidate, dropped)) {
                return false;
            }
            TryFastUpdateCatalogs.pruneUnreferencedCatalogEntries(candidate, release);
            if (!release.dropsARemovedDependencyWithoutResolving()) {
                return false;
            }
        }
        lockfile.setImporters(candidate.getImporters());
        lockfile.setPackages(candidate.getPackages());
        lockfile.set("catalogs", candidate.getCatalogs() == null ? Js.UNDEFINED : candidate.getCatalogs());
        return true;
    }

    /**
     * {@code peerSuffixesAreIndependentOf} (11.21.0): no remaining package takes one of {@code dropped} as a peer, and
     * no peer suffix is a hash that hides it.
     */
    private static boolean peerSuffixesAreIndependentOf(LockfileObject lockfile, Set<String> dropped) {
        if (lockfile.getPackages() == null) {
            return true;
        }
        for (String depPath : lockfile.getPackages().keySet()) {
            int peersIndex = DepPath.indexOfDepPathSuffix(depPath).getPeersIndex();
            if (peersIndex == -1) {
                continue;
            }
            String peers = depPath.substring(peersIndex);
            String inner = peers.startsWith("(") ? peers.substring(1) : peers;
            inner = inner.endsWith(")") ? inner.substring(0, inner.length() - 1) : inner;
            for (String segment : inner.split("\\)\\(", -1)) {
                if (!segment.contains("@")) {
                    return false;
                }
            }
            for (String alias : dropped) {
                if (peers.contains(alias + "@")) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isNullish(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED;
    }

    // importer.optionalDependencies?.[alias] ?? importer.dependencies?.[alias] ?? importer.devDependencies?.[alias]
    private static @Nullable String firstReference(ProjectSnapshot importer, String alias) {
        for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> refs = importer.field(depField);
            if (refs != null && refs.get(alias) != null) {
                return refs.get(alias);
            }
        }
        return null;
    }

    // { ...manifest.devDependencies, ...manifest.dependencies, ...manifest.optionalDependencies }
    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> getManifestSpecifiers(Map<String, @Nullable Object> manifest) {
        Map<String, @Nullable Object> specifiers = new LinkedHashMap<>();
        for (String depField : new String[]{"devDependencies", "dependencies", "optionalDependencies"}) {
            Object deps = manifest.get(depField);
            if (deps instanceof Map) {
                specifiers.putAll((Map<String, @Nullable Object>) deps);
            }
        }
        return specifiers;
    }
}
