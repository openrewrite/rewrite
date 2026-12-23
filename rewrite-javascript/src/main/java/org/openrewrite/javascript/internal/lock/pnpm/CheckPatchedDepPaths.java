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
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of @pnpm/lockfile.fs src/checkPatchedDepPaths.ts (pnpm 11.28.3): whether the {@code (patch_hash=...)}
 * segments of a lock's dependency paths agree with its own {@code patchedDependencies}.
 */
final class CheckPatchedDepPaths {

    static final String UP_TO_DATE = "up-to-date";
    static final String STALE = "stale";
    static final String INDETERMINATE = "indeterminate";

    private static final String OK = "ok";
    private static final String PATCH_HASH_PREFIX = "(patch_hash=";

    private final Map<String, PatchingConfig.PatchGroup> patchGroups;
    private final Set<String> unusableNames;
    private final Set<String> patchedNames;
    private final boolean peersCarryPatchHashes;
    private final Map<String, PackageSnapshot> packages;
    private final Map<String, String> verdicts = new HashMap<>();
    private final PnpmRelease release;

    private CheckPatchedDepPaths(LockfileObject lockfile, PnpmRelease release) {
        this.release = release;
        Map<String, String> usable = new LinkedHashMap<>();
        unusableNames = new LinkedHashSet<>();
        Object patchedDependencies = lockfile.getPatchedDependencies();
        if (patchedDependencies instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) patchedDependencies).entrySet()) {
                String key = String.valueOf(entry.getKey());
                String hash = Js.string(entry.getValue());
                try {
                    PatchingConfig.groupPatchedDependencies(Collections.singletonMap(key, hash), release);
                    usable.put(key, hash);
                } catch (PnpmError e) {
                    if (!isUnusablePatchConfig(e)) {
                        throw e;
                    }
                    String name = DepPath.parse(key, release).getName();
                    unusableNames.add(name != null ? name : key);
                }
            }
        }
        patchGroups = PatchingConfig.groupPatchedDependencies(usable, release);
        patchedNames = new LinkedHashSet<>(patchGroups.keySet());
        patchedNames.addAll(unusableNames);
        Object settings = lockfile.getSettings();
        Object dedupePeers = settings instanceof Map ? ((Map<?, ?>) settings).get("dedupePeers") : null;
        peersCarryPatchHashes = !Boolean.TRUE.equals(dedupePeers);
        packages = lockfile.getPackages() == null ? Collections.emptyMap() : lockfile.getPackages();
    }

    /**
     * {@code checkPatchedDepPaths}: {@link #UP_TO_DATE}, {@link #STALE} where a path disagrees with the patch its
     * package has, or {@link #INDETERMINATE} where one cannot be judged.
     */
    static String checkPatchedDepPaths(LockfileObject lockfile, PnpmRelease release) {
        CheckPatchedDepPaths ctx = new CheckPatchedDepPaths(lockfile, release);
        boolean indeterminate = false;
        for (String depPath : ctx.depPathsToJudge(lockfile)) {
            String verdict = ctx.judgeWithPeers(depPath);
            if (STALE.equals(verdict)) {
                return STALE;
            }
            indeterminate |= INDETERMINATE.equals(verdict);
        }
        return indeterminate ? INDETERMINATE : UP_TO_DATE;
    }

    private String judgeWithPeers(String depPath) {
        String cached = verdicts.get(depPath);
        if (cached != null) {
            return cached;
        }
        String verdict = OK;
        List<String> level = Collections.singletonList(depPath);
        while (!level.isEmpty() && !STALE.equals(verdict)) {
            List<String> nextLevel = new ArrayList<>();
            for (String path : level) {
                verdict = worseVerdict(verdict, judgeOwnHash(path, nextLevel));
            }
            level = nextLevel;
        }
        verdicts.put(depPath, verdict);
        return verdict;
    }

    // the path's own verdict, its peers to judge after it added to peers
    private String judgeOwnHash(String depPath, List<String> peers) {
        Suffix suffix = splitSuffix(depPath);
        if (depPath.contains(PATCH_HASH_PREFIX) && !isPatchHashLeadingSuffix(suffix)) {
            return INDETERMINATE;
        }
        boolean infersUnmarkedPeers = peersCarryPatchHashes && DepPath.parse(depPath, release).getVersion() != null;
        if (suffix != null) {
            for (String segment : suffix.segments) {
                if (segment.startsWith(PATCH_HASH_PREFIX)) {
                    continue;
                }
                String peer = segment.substring(1, segment.length() - 1);
                if (segment.contains(PATCH_HASH_PREFIX) || infersUnmarkedPeers && isPatchedRegistryPeer(peer)) {
                    peers.add(peer);
                }
            }
        }
        return judge(depPath);
    }

    private static boolean isPatchHashLeadingSuffix(@Nullable Suffix suffix) {
        if (suffix == null || suffix.locator.contains(PATCH_HASH_PREFIX)) {
            return false;
        }
        for (int i = 1; i < suffix.segments.size(); i++) {
            if (suffix.segments.get(i).startsWith(PATCH_HASH_PREFIX)) {
                return false;
            }
        }
        return true;
    }

    // 11.28.3 judges a bare peer segment, which a cycle collapses to name@version, as no patched path
    // (PnpmRelease#judgesOnlyAPeerWithItsOwnPeersAsPatched)
    private boolean isPatchedRegistryPeer(String peer) {
        DepPath.DependencyPath parsed = DepPath.parse(peer, release);
        return parsed.getName() != null && parsed.getVersion() != null &&
               (parsed.getPeerDepGraphHash() != null || !release.judgesOnlyAPeerWithItsOwnPeersAsPatched()) &&
               patchedNames.contains(parsed.getName());
    }

    private static String worseVerdict(String left, String right) {
        if (STALE.equals(left) || STALE.equals(right)) {
            return STALE;
        }
        return INDETERMINATE.equals(left) || INDETERMINATE.equals(right) ? INDETERMINATE : OK;
    }

    private static final class Suffix {
        final String locator;
        final List<String> segments;

        Suffix(String locator, List<String> segments) {
            this.locator = locator;
            this.segments = segments;
        }
    }

    // the trailing run of balanced, back-to-back segments, null where one does not balance
    private static @Nullable Suffix splitSuffix(String depPath) {
        List<String> segments = new ArrayList<>();
        int end = depPath.length();
        while (end > 0 && depPath.charAt(end - 1) == ')') {
            int start = findSegmentStart(depPath, end);
            if (start < 0) {
                return null;
            }
            segments.add(depPath.substring(start, end));
            end = start;
        }
        Collections.reverse(segments);
        return new Suffix(depPath.substring(0, end), segments);
    }

    private static int findSegmentStart(String depPath, int end) {
        int depth = 0;
        for (int start = end - 1; start >= 0; start--) {
            if (depPath.charAt(start) == ')') {
                depth++;
            } else if (depPath.charAt(start) == '(') {
                depth--;
                if (depth == 0) {
                    return start;
                }
            }
        }
        return -1;
    }

    private String judge(String depPath) {
        DepPath.DependencyPath parsed = DepPath.parse(depPath, release);
        String name = parsed.getName();
        if (name == null || unusableNames.contains(name)) {
            return INDETERMINATE;
        }
        PackageSnapshot snapshot = packages.get(depPath);
        String version = snapshot != null && snapshot.getVersion() != null ? snapshot.getVersion() :
                parsed.getVersion();
        if (version == null && patchSelectsOnVersion(patchGroups.get(name))) {
            return INDETERMINATE;
        }
        String patchHash = parsed.getPatchHash();
        String recordedHash = patchHash == null ? null :
                patchHash.substring(PATCH_HASH_PREFIX.length(), patchHash.length() - 1);
        try {
            PatchingConfig.PatchInfo patch = PatchingConfig.getPatchInfo(patchGroups, name, version != null ?
                    version : parsed.getNonSemverVersion() != null ? parsed.getNonSemverVersion() : "", release);
            String hash = patch == null ? null : patch.getHash();
            return hash == null ? recordedHash == null ? OK : STALE : hash.equals(recordedHash) ? OK : STALE;
        } catch (PnpmError e) {
            if (!isUnusablePatchConfig(e)) {
                throw e;
            }
            return INDETERMINATE;
        }
    }

    private static boolean patchSelectsOnVersion(PatchingConfig.@Nullable PatchGroup group) {
        return group != null && (!group.exact.isEmpty() || !group.range.isEmpty());
    }

    private static boolean isUnusablePatchConfig(PnpmError e) {
        return "ERR_PNPM_PATCH_NON_SEMVER_RANGE".equals(e.getCode()) ||
               "ERR_PNPM_PATCH_KEY_CONFLICT".equals(e.getCode());
    }

    private List<String> depPathsToJudge(LockfileObject lockfile) {
        List<String> depPaths = new ArrayList<>();
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            referencesToJudge(importer.getDependencies(), depPaths);
            referencesToJudge(importer.getDevDependencies(), depPaths);
            referencesToJudge(importer.getOptionalDependencies(), depPaths);
        }
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            if (mayBePatched(entry.getKey())) {
                depPaths.add(entry.getKey());
            }
            referencesToJudge(entry.getValue().getDependencies(), depPaths);
            referencesToJudge(entry.getValue().getOptionalDependencies(), depPaths);
        }
        return depPaths;
    }

    private void referencesToJudge(@Nullable Map<String, @Nullable String> deps, List<String> depPaths) {
        if (deps == null) {
            return;
        }
        for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
            String reference = dep.getValue();
            if (reference == null) {
                continue;
            }
            if (!reference.contains("@") && !patchedNames.contains(dep.getKey()) &&
                !reference.contains(PATCH_HASH_PREFIX)) {
                continue;
            }
            String depPath = DepPath.refToRelative(reference, dep.getKey());
            if (depPath != null && mayBePatched(depPath)) {
                depPaths.add(depPath);
            }
        }
    }

    private boolean mayBePatched(String depPath) {
        int at = depPath.indexOf('@', 1);
        return depPath.contains(PATCH_HASH_PREFIX) ||
               patchedNames.contains(at == -1 ? depPath.substring(0, depPath.length() - 1) :
                       depPath.substring(0, at)) ||
               peersCarryPatchHashes && namesAPatchedPeer(depPath);
    }

    private boolean namesAPatchedPeer(String depPath) {
        if (!depPath.contains("(")) {
            return false;
        }
        for (String name : patchedNames) {
            if (depPath.contains("(" + name + "@")) {
                return true;
            }
        }
        return false;
    }
}
