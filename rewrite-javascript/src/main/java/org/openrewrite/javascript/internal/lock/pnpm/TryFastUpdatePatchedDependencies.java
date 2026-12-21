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

import lombok.Value;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdatePatchedDependencies.ts (pnpm 11.22.0): a changed
 * {@code patchedDependencies} absorbed without resolving, the affected packages' keys and the references to them moved
 * to the new patch hashes.
 */
final class TryFastUpdatePatchedDependencies {

    private TryFastUpdatePatchedDependencies() {
    }

    @Value
    static class Options {
        @Nullable Map<String, @Nullable Object> patchedDependencies;
        boolean allowUnusedPatches;
    }

    static boolean tryFastUpdatePatchedDependencies(LockfileObject lockfile, Options opts, PnpmRelease release) {
        Map<String, @Nullable Object> recorded = asMap(lockfile.getPatchedDependencies());
        Map<String, @Nullable Object> current = opts.getPatchedDependencies() == null ? new LinkedHashMap<>() :
                opts.getPatchedDependencies();
        if (!hasChangedKeys(recorded, current)) {
            return false;
        }
        Map<String, PatchingConfig.PatchGroup> groups = groupsFromHashes(current, release);
        if (groups == null || !everyConfiguredPatchIsApplied(lockfile, opts, release)) {
            return false;
        }
        Map<String, String> rekeys = planRekeys(lockfile, groups, release);
        if (rekeys == null) {
            return false;
        }
        applyRekeys(lockfile, rekeys);
        lockfile.set("patchedDependencies", current.isEmpty() ? Js.UNDEFINED : current);
        return true;
    }

    /**
     * {@code everyConfiguredPatchIsApplied}: every configured patch still has a package to apply to, which a resolution
     * would otherwise report as {@code ERR_PNPM_UNUSED_PATCH}; true under {@code allowUnusedPatches}.
     */
    static boolean everyConfiguredPatchIsApplied(LockfileObject lockfile, Options opts, PnpmRelease release) {
        if (opts.isAllowUnusedPatches()) {
            return true;
        }
        Map<String, @Nullable Object> configured = opts.getPatchedDependencies();
        if (configured == null || configured.isEmpty()) {
            return true;
        }
        Map<String, PatchingConfig.PatchGroup> groups = groupsFromHashes(configured, release);
        if (groups == null) {
            return false;
        }
        Set<String> applied = appliedPatchKeys(lockfile, groups, release);
        return applied != null && applied.containsAll(PatchingConfig.allPatchKeys(groups));
    }

    private static @Nullable Map<String, String> planRekeys(LockfileObject lockfile,
                                                            Map<String, PatchingConfig.PatchGroup> groups,
                                                            PnpmRelease release) {
        Map<String, String> rekeys = new LinkedHashMap<>();
        Map<String, PackageSnapshot> packages = lockfile.getPackages() == null ? new LinkedHashMap<>() :
                lockfile.getPackages();
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            String depPath = entry.getKey();
            String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(depPath, entry.getValue(), release);
            String name = nameVer[0];
            String version = nameVer[1];
            DepPath.SuffixIndex suffix = DepPath.indexOfDepPathSuffix(depPath);
            if (version == null || nameVer[2] != null || nameVer[3] != null) {
                if (groups.get(name) != null || suffix.getPatchHashIndex() != -1) {
                    return null;
                }
                continue;
            }
            PatchingConfig.PatchInfo patch;
            try {
                patch = PatchingConfig.getPatchInfo(groups, Js.string(name), version, release);
            } catch (PnpmError e) {
                return null;
            }
            String base = DepPath.removeSuffix(depPath);
            String peers = suffix.getPeersIndex() == -1 ? "" : depPath.substring(suffix.getPeersIndex());
            String moved = base + (patch == null ? "" : "(patch_hash=" + patch.getHash() + ")") + peers;
            if (!moved.equals(depPath)) {
                rekeys.put(depPath, moved);
            }
        }
        if (rekeys.isEmpty()) {
            return rekeys;
        }
        List<String> movedBases = new ArrayList<>();
        for (String depPath : rekeys.keySet()) {
            movedBases.add(DepPath.removeSuffix(depPath));
        }
        for (String depPath : packages.keySet()) {
            int peersIndex = DepPath.indexOfDepPathSuffix(depPath).getPeersIndex();
            if (peersIndex == -1) {
                continue;
            }
            String peers = depPath.substring(peersIndex);
            if (peerSuffixIsOpaque(peers)) {
                return null;
            }
            for (String base : movedBases) {
                if (peers.contains(base)) {
                    return null;
                }
            }
        }
        return rekeys;
    }

    // the short hash pnpm puts in place of joined peer segments longer than peersSuffixMaxLength
    private static boolean peerSuffixIsOpaque(String peers) {
        String inner = peers.startsWith("(") ? peers.substring(1) : peers;
        inner = inner.endsWith(")") ? inner.substring(0, inner.length() - 1) : inner;
        for (String segment : inner.split("\\)\\(", -1)) {
            if (!segment.contains("@")) {
                return true;
            }
        }
        return false;
    }

    private static void applyRekeys(LockfileObject lockfile, Map<String, String> rekeys) {
        if (rekeys.isEmpty()) {
            return;
        }
        Map<String, PackageSnapshot> packages = lockfile.getPackages() == null ? new LinkedHashMap<>() :
                lockfile.getPackages();
        for (PackageSnapshot snapshot : packages.values()) {
            rewriteReferences(snapshot.getDependencies(), rekeys);
            rewriteReferences(snapshot.getOptionalDependencies(), rekeys);
        }
        Map<String, PackageSnapshot> rekeyed = new LinkedHashMap<>();
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            String moved = rekeys.get(entry.getKey());
            rekeyed.put(moved == null ? entry.getKey() : moved, entry.getValue());
        }
        lockfile.setPackages(rekeyed);
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            rewriteReferences(importer.getDependencies(), rekeys);
            rewriteReferences(importer.getDevDependencies(), rekeys);
            rewriteReferences(importer.getOptionalDependencies(), rekeys);
        }
    }

    private static void rewriteReferences(@Nullable Map<String, @Nullable String> references,
                                          Map<String, String> rekeys) {
        if (references == null) {
            return;
        }
        for (Map.Entry<String, @Nullable String> entry : references.entrySet()) {
            String reference = entry.getValue();
            String depPath = reference == null ? null : DepPath.refToRelative(reference, entry.getKey());
            String moved = depPath == null ? null : rekeys.get(depPath);
            if (moved == null) {
                continue;
            }
            entry.setValue(depPath.equals(reference) ? moved : moved.substring((entry.getKey() + "@").length()));
        }
    }

    private static boolean hasChangedKeys(Map<String, @Nullable Object> recorded,
                                          Map<String, @Nullable Object> current) {
        Set<String> keys = new LinkedHashSet<>(recorded.keySet());
        keys.addAll(current.keySet());
        for (String key : keys) {
            if (!Js.strictEquals(recorded.get(key), current.get(key))) {
                return true;
            }
        }
        return false;
    }

    // groupPatchedDependencies over the hashes, null where a key's version is neither a version nor a range
    private static @Nullable Map<String, PatchingConfig.PatchGroup> groupsFromHashes(
            Map<String, @Nullable Object> hashes, PnpmRelease release) {
        Map<String, String> byKey = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : hashes.entrySet()) {
            byKey.put(entry.getKey(), Js.string(entry.getValue()));
        }
        try {
            return PatchingConfig.groupPatchedDependencies(byKey, release);
        } catch (PnpmError e) {
            return null;
        }
    }

    // the configured patch keys a locked package matches, null where one matches more than one range
    private static @Nullable Set<String> appliedPatchKeys(LockfileObject lockfile,
                                                          Map<String, PatchingConfig.PatchGroup> groups,
                                                          PnpmRelease release) {
        Set<String> applied = new HashSet<>();
        if (lockfile.getPackages() == null) {
            return applied;
        }
        for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
            String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(entry.getKey(), entry.getValue(), release);
            if (nameVer[1] == null) {
                continue;
            }
            PatchingConfig.PatchInfo patch;
            try {
                patch = PatchingConfig.getPatchInfo(groups, Js.string(nameVer[0]), nameVer[1], release);
            } catch (PnpmError e) {
                return null;
            }
            if (patch != null) {
                applied.add(patch.getKey());
            }
        }
        return applied;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> asMap(@Nullable Object value) {
        return value instanceof Map ? (Map<String, @Nullable Object>) value : new LinkedHashMap<>();
    }
}
