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

import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.pnpm.NonLocalSubdeps.ParentIdentity;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ChildId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.MissingPeerInfo;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PkgAddress;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedPackage;
import org.openrewrite.javascript.internal.lock.YarnpkgSemverUtils;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * Port of @pnpm/installing.deps-resolver src/optionalPeerCandidates.ts (pnpm 11.29.0): which version known to the
 * install an importer may take a missing optional peer at.
 */
final class OptionalPeerCandidates {

    private OptionalPeerCandidates() {
    }

    /**
     * {@code DetachedPeerResolutions}: the required peers of candidates that are resolved only to read their
     * manifests, by {@code name@spec} and, their peers, by {@code name@version}; a version is null where the spec did
     * not resolve.
     */
    static final class DetachedPeerResolutions {
        final Map<String, String[]> pending = new LinkedHashMap<>();
        final Map<String, Map<String, MissingPeerInfo>> peers = new LinkedHashMap<>();
        final Map<String, @Nullable String> versions = new LinkedHashMap<>();
    }

    /**
     * What a required peer is hoisted at: a version, nothing known yet, or no version at all.
     */
    @Value
    static class HoistedVersion {
        static final HoistedVersion UNKNOWN = new HoistedVersion(null, false);
        static final HoistedVersion UNRESOLVED = new HoistedVersion(null, true);

        @Nullable
        String version;

        boolean unresolved;
    }

    /**
     * {@code pickHoistedVersion}: a spec whose version or peers are unknown is added to the pending ones, its pick
     * the exact version it names, if any.
     */
    static HoistedVersion pickHoistedVersion(DetachedPeerResolutions detached,
                                             BiPredicate<String, String> knowsPeers, String name, String spec) {
        String exactVersion = NodeSemver.valid(spec.split(" \\|\\| ", -1)[0], NodeSemver.Options.DEFAULT);
        if (exactVersion != null && knowsPeers.test(name, exactVersion)) {
            return new HoistedVersion(exactVersion, false);
        }
        String key = name + "@" + spec;
        if (detached.versions.containsKey(key)) {
            String version = detached.versions.get(key);
            return version == null ? HoistedVersion.UNRESOLVED : new HoistedVersion(version, false);
        }
        detached.pending.put(key, new String[]{name, exactVersion != null ? exactVersion : spec});
        return exactVersion == null ? HoistedVersion.UNKNOWN : new HoistedVersion(exactVersion, false);
    }

    /**
     * The version a required peer is hoisted at for the packages that declare it.
     */
    @FunctionalInterface
    interface RequiredPeerVersionPicker {
        HoistedVersion pick(String name, String range, List<ParentIdentity> declaringParents);
    }

    /**
     * {@code pickMergedPeerVersions}: the version of each required peer of the wave's merge, null where one would
     * stay unmet; {@code declaringWave} is the packages of the wave, as {@code missingPeersOfWave} lists their
     * missing peers.
     */
    static @Nullable Map<String, String> pickMergedPeerVersions(Map<String, MissingPeerInfo> merged,
                                                                List<Map<String, MissingPeerInfo>> missingPeersOfWave,
                                                                List<ParentIdentity> declaringWave,
                                                                RequiredPeerVersionPicker pickVersion) {
        for (Map<String, MissingPeerInfo> missingPeers : missingPeersOfWave) {
            for (Map.Entry<String, MissingPeerInfo> peer : missingPeers.entrySet()) {
                if (!peer.getValue().isOptional() && !merged.containsKey(peer.getKey())) {
                    return null;
                }
            }
        }
        Map<String, String> versions = new LinkedHashMap<>();
        for (Map.Entry<String, MissingPeerInfo> peer : merged.entrySet()) {
            if (peer.getValue().isOptional()) {
                continue;
            }
            List<ParentIdentity> declaringParents = new ArrayList<>();
            for (int i = 0; i < missingPeersOfWave.size(); i++) {
                MissingPeerInfo declared = missingPeersOfWave.get(i).get(peer.getKey());
                if (declared != null && !declared.isOptional()) {
                    declaringParents.add(declaringWave.get(i));
                }
            }
            HoistedVersion picked = pickVersion.pick(peer.getKey(), peer.getValue().getRange(), declaringParents);
            if (picked.isUnresolved()) {
                return null;
            }
            if (picked.getVersion() != null) {
                versions.put(peer.getKey(), picked.getVersion());
            }
        }
        return versions;
    }

    /**
     * {@code acceptsOptionalPeerCandidate}: whether hoisting the candidate leaves every peer it brings in satisfied,
     * its missing required peers hoisted with it a wave at a time.
     */
    @RequiredArgsConstructor
    static final class Acceptance implements BiPredicate<String, String> {
        private final BiFunction<String, String, @Nullable Map<String, MissingPeerInfo>> getCandidatePeers;
        private final BiFunction<List<Map<String, MissingPeerInfo>>, List<ParentIdentity>,
                @Nullable Map<String, String>> pickRequiredPeerVersions;
        private final Map<String, String> providedVersions;
        private final PnpmRelease release;

        @Override
        public boolean test(String name, String version) {
            Map<String, String> versions = new LinkedHashMap<>(providedVersions);
            versions.put(name, version);
            List<Map<String, MissingPeerInfo>> peersOfHoisted = new ArrayList<>();
            Map<String, String> wave = Collections.singletonMap(name, version);
            while (!wave.isEmpty()) {
                List<Map<String, MissingPeerInfo>> missingPeersOfWave = new ArrayList<>();
                List<ParentIdentity> knownWave = new ArrayList<>();
                for (Map.Entry<String, String> hoisted : wave.entrySet()) {
                    Map<String, MissingPeerInfo> peers = getCandidatePeers.apply(hoisted.getKey(), hoisted.getValue());
                    if (peers == null) {
                        continue;
                    }
                    if (!peersAcceptVersions(peers, versions, release)) {
                        return false;
                    }
                    peersOfHoisted.add(peers);
                    Map<String, MissingPeerInfo> missing = new LinkedHashMap<>(peers);
                    missing.keySet().removeAll(versions.keySet());
                    missingPeersOfWave.add(missing);
                    knownWave.add(new ParentIdentity(hoisted.getKey(), hoisted.getValue()));
                }
                Map<String, String> picked = pickRequiredPeerVersions.apply(missingPeersOfWave, knownWave);
                if (picked == null) {
                    return false;
                }
                versions.putAll(picked);
                wave = picked;
            }
            for (Map<String, MissingPeerInfo> peers : peersOfHoisted) {
                if (!peersAcceptVersions(peers, versions, release)) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * No peer is there outside its range.
     */
    static boolean peersAcceptVersions(@Nullable Map<String, MissingPeerInfo> peers, Map<String, String> versions,
                                       PnpmRelease release) {
        if (peers == null) {
            return true;
        }
        for (Map.Entry<String, MissingPeerInfo> peer : peers.entrySet()) {
            String version = versions.get(peer.getKey());
            String range = ReadPackageHook.getPeerVersionRange(peer.getValue().getRange(), release);
            if (version != null && !release.underSemver(semver ->
                    YarnpkgSemverUtils.satisfiesWithPrereleases(version, range, true, semver))) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code pickVersionsInClosure}: the preferred versions of the names that the importer's own dependency closure
     * resolves, or that are provided to it.
     */
    static Map<String, Map<String, PreferredVersions.Selector>> pickVersionsInClosure(
            Map<String, List<ChildId>> childrenByParentId, Map<String, ResolvedPackage> resolvedPkgsById,
            Map<String, String> extraVersions, Set<String> names,
            Map<String, Map<String, PreferredVersions.Selector>> preferredVersions, Collection<PkgAddress> roots) {
        Map<String, Set<String>> closureVersions = new LinkedHashMap<>();
        for (Map.Entry<String, String> extra : extraVersions.entrySet()) {
            closureVersions.computeIfAbsent(extra.getKey(), k -> new HashSet<>()).add(extra.getValue());
        }
        Set<String> visited = new HashSet<>();
        Deque<String> pending = new ArrayDeque<>();
        for (PkgAddress root : roots) {
            pending.add(root.getPkgId());
        }
        while (!pending.isEmpty()) {
            String pkgId = pending.removeLast();
            ResolvedPackage pkg = resolvedPkgsById.get(pkgId);
            if (pkg == null || !visited.add(pkgId)) {
                continue;
            }
            closureVersions.computeIfAbsent(pkg.getName(), k -> new HashSet<>()).add(pkg.getVersion());
            for (ChildId child : childrenByParentId.getOrDefault(pkgId, Collections.emptyList())) {
                if (child.isLinked()) {
                    closureVersions.computeIfAbsent(child.getLinkedName(), k -> new HashSet<>())
                            .add(child.getLinkedVersion());
                } else {
                    pending.add(child.getId());
                }
            }
        }
        Map<String, Map<String, PreferredVersions.Selector>> picked = new LinkedHashMap<>();
        for (String name : names) {
            Map<String, PreferredVersions.Selector> kept = new LinkedHashMap<>(
                    preferredVersions.getOrDefault(name, Collections.emptyMap()));
            kept.keySet().retainAll(closureVersions.getOrDefault(name, Collections.emptySet()));
            if (!kept.isEmpty()) {
                picked.put(name, kept);
            }
        }
        return picked;
    }

    /**
     * {@code recordingRejections}: {@code accepts}, adding the name of every candidate it rejects.
     */
    static BiPredicate<String, String> recordingRejections(BiPredicate<String, String> accepts,
                                                           Set<String> rejected) {
        return (name, version) -> {
            boolean accepted = accepts.test(name, version);
            if (!accepted) {
                rejected.add(name);
            }
            return accepted;
        };
    }
}
