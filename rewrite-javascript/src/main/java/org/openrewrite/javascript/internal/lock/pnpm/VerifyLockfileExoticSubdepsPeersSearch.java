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
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsPeers.PeerCandidate;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsPeers.PeerSlot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;

import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsPeers.collectSnapshotPeerNames;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsPeers.dependencyRef;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsPeers.snapshotPeerNameVer;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsScope.lookupPackageSnapshot;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileExoticSubdepsPeersSearch.ts (pnpm 11.29.0): the
 * peer providers a hashed suffix stands for, found by hashing what the lock records.
 */
@RequiredArgsConstructor
final class VerifyLockfileExoticSubdepsPeersSearch {

    private static final int MAX_COMBINATIONS = 4096;
    private static final int MAX_CYCLE_VISITS = 65_536;

    private final Map<String, PackageSnapshot> packages;
    private final boolean dedupePeers;
    private final PnpmRelease release;

    private CyclicPeerContexts.@Nullable CyclicPredicate<String> cyclicPredicate;
    private boolean cyclicPredicateBuilt;

    @Value
    private static class FormattedCandidate {
        @Nullable
        String provider;

        String segment;
    }

    // SlotMapper
    private interface SlotMapper extends BiFunction<String, PeerCandidate, @Nullable FormattedCandidate> {
    }

    @Nullable
    Set<String> recoverHashedPeerProviders(String parentDepPath, String expectedHash, List<PeerSlot> slots) {
        for (SlotMapper mapper : buildCandidateMappers(parentDepPath)) {
            Set<String> matched = searchCombinations(slots, expectedHash, mapper);
            if (matched != null) {
                return matched;
            }
        }
        List<PeerSlot> mixedSlots = dedupePeers ? null : expandMixedCycleCutSlots(parentDepPath, slots);
        return mixedSlots == null ? null :
                searchCombinations(mixedSlots, expectedHash, (peerName, candidate) -> mapDefaultCandidate(candidate));
    }

    boolean isCyclicLockfilePeer(String parentDepPath, String alias, String peerDepPath) {
        if (!cyclicPredicateBuilt) {
            cyclicPredicate = CyclicPeerContexts.createCyclicPeerPredicate(buildPeerGraphEntries());
            cyclicPredicateBuilt = true;
        }
        return cyclicPredicate != null && cyclicPredicate.test(parentDepPath, alias, peerDepPath);
    }

    private static FormattedCandidate mapDefaultCandidate(PeerCandidate candidate) {
        if (candidate.getDepPath() == null) {
            return new FormattedCandidate(null, candidate.getLinkPeerId());
        }
        return candidate.getFormatted() == null ?
                new FormattedCandidate(candidate.getDepPath(), candidate.getDepPath()) :
                new FormattedCandidate(DepPath.removePeersSuffix(candidate.getDepPath()), candidate.getFormatted());
    }

    private static FormattedCandidate mapBareCandidate(PeerCandidate candidate) {
        if (candidate.getDepPath() == null) {
            return mapDefaultCandidate(candidate);
        }
        String bare = DepPath.removePeersSuffix(candidate.getDepPath());
        return new FormattedCandidate(bare, bare);
    }

    private @Nullable FormattedCandidate mapNameVer(PeerCandidate candidate) {
        if (candidate.getDepPath() == null) {
            return mapDefaultCandidate(candidate);
        }
        String segment = nameVer(candidate.getDepPath());
        return segment == null ? null :
                new FormattedCandidate(DepPath.removePeersSuffix(candidate.getDepPath()), segment);
    }

    private @Nullable String nameVer(String depPath) {
        return snapshotPeerNameVer(depPath, lookupPackageSnapshot(packages, depPath), release);
    }

    private List<SlotMapper> buildCandidateMappers(String parentDepPath) {
        return Arrays.asList((peerName, candidate) -> mapDefaultCandidate(candidate),
                (peerName, candidate) -> mapBareCandidate(candidate),
                (peerName, candidate) -> candidate.getDepPath() != null &&
                                         (dedupePeers ||
                                          isCyclicLockfilePeer(parentDepPath, peerName, candidate.getDepPath())) ?
                        mapNameVer(candidate) : mapDefaultCandidate(candidate));
    }

    private List<CyclicPeerContexts.PeerGraphEntry<String>> buildPeerGraphEntries() {
        List<CyclicPeerContexts.PeerGraphEntry<String>> entries = new ArrayList<>();
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            String packageName = DepPath.parse(entry.getKey(), release).getName();
            if (DepPath.parsePeerBindings(entry.getKey()) != null && Js.truthy(packageName)) {
                entries.add(new CyclicPeerContexts.PeerGraphEntry<>(entry.getKey(), packageName,
                        collectSnapshotPeerGraphEdges(entry.getValue())));
            }
        }
        return entries;
    }

    private static Map<String, @Nullable String> collectSnapshotPeerGraphEdges(PackageSnapshot snapshot) {
        Map<String, @Nullable String> edges = new LinkedHashMap<>();
        for (String alias : collectSnapshotPeerNames(snapshot)) {
            String ref = dependencyRef(snapshot, alias);
            if (ref != null) {
                edges.put(alias, DepPath.refToRelative(ref, alias));
            } else if (snapshot.getTransitivePeerDependencies() != null &&
                       snapshot.getTransitivePeerDependencies().contains(alias)) {
                edges.put(alias, null);
            }
        }
        return edges;
    }

    private @Nullable List<PeerSlot> expandMixedCycleCutSlots(String parentDepPath, List<PeerSlot> slots) {
        CycleProbe probe = new CycleProbe(DepPath.removePeersSuffix(parentDepPath));
        boolean changed = false;
        List<PeerSlot> expanded = new ArrayList<>();
        for (PeerSlot slot : slots) {
            List<PeerCandidate> variants = new ArrayList<>(slot.getTargets());
            Set<String> seen = new HashSet<>();
            for (PeerCandidate target : slot.getTargets()) {
                seen.add(mapDefaultCandidate(target).getSegment());
            }
            for (PeerCandidate candidate : slot.getTargets()) {
                String depPath = candidate.getDepPath();
                if (depPath == null) {
                    continue;
                }
                String bare = DepPath.removePeersSuffix(depPath);
                String nameVer = nameVer(depPath);
                if (bare.equals(depPath) && (nameVer == null || nameVer.equals(depPath)) ||
                    !isCyclicLockfilePeer(parentDepPath, slot.getPeerName(), depPath) &&
                    !probe.mayReachPackageCycle(depPath)) {
                    continue;
                }
                for (String cutFormatted : new String[]{nameVer, bare}) {
                    if (cutFormatted != null && seen.add(cutFormatted)) {
                        variants.add(new PeerCandidate(depPath, cutFormatted, null));
                        changed = true;
                    }
                }
            }
            expanded.add(new PeerSlot(slot.getPeerName(), variants));
        }
        return changed ? expanded : null;
    }

    @RequiredArgsConstructor
    private final class CycleProbe {
        private final String consumerBare;
        private int remainingVisits = MAX_CYCLE_VISITS;

        private boolean mayReachPackageCycle(String providerDepPath) {
            String providerBare = DepPath.removePeersSuffix(providerDepPath);
            PackageSnapshot root = lookupPackageSnapshot(packages, providerDepPath);
            if (root == null) {
                return true;
            }
            Deque<String> pending = new ArrayDeque<>();
            pushDirectDepPaths(pending, root);
            Set<String> visited = new HashSet<>();
            while (!pending.isEmpty()) {
                String current = pending.pop();
                String currentBare = DepPath.removePeersSuffix(current);
                if (currentBare.equals(providerBare) || currentBare.equals(consumerBare)) {
                    return true;
                }
                if (visited.contains(current)) {
                    continue;
                }
                PackageSnapshot snapshot = lookupPackageSnapshot(packages, current);
                if (remainingVisits-- <= 0 || snapshot == null) {
                    return true;
                }
                visited.add(current);
                pushDirectDepPaths(pending, snapshot);
            }
            return false;
        }

        private void pushDirectDepPaths(Deque<String> pending, PackageSnapshot snapshot) {
            for (Map<String, @Nullable String> deps : Arrays.asList(snapshot.getDependencies(),
                    snapshot.getOptionalDependencies())) {
                if (deps != null) {
                    for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
                        String depPath = dep.getValue() == null ? null :
                                DepPath.refToRelative(dep.getValue(), dep.getKey());
                        if (depPath != null) {
                            pending.push(depPath);
                        }
                    }
                }
            }
        }
    }

    private static final class SearchFrame {
        private int nextTarget;
        private final int omitted;
        private final int chosenLen;

        private SearchFrame(int omitted, int chosenLen) {
            this.omitted = omitted;
            this.chosenLen = chosenLen;
        }
    }

    // the first combination, with the fewest peers left out, whose hash is the one the suffix records
    private @Nullable Set<String> searchCombinations(List<PeerSlot> slots, String expectedHash, SlotMapper mapper) {
        List<List<FormattedCandidate>> mappedSlots = new ArrayList<>();
        for (PeerSlot slot : slots) {
            Set<FormattedCandidate> formatted = new LinkedHashSet<>();
            for (PeerCandidate candidate : slot.getTargets()) {
                FormattedCandidate mapped = mapper.apply(slot.getPeerName(), candidate);
                if (mapped != null) {
                    formatted.add(mapped);
                }
            }
            if (!formatted.isEmpty()) {
                mappedSlots.add(new ArrayList<>(formatted));
            }
        }
        int remaining = MAX_COMBINATIONS;
        List<FormattedCandidate> chosen = new ArrayList<>();
        for (int omitted = 0; omitted < mappedSlots.size(); omitted++) {
            Deque<SearchFrame> frames = new ArrayDeque<>();
            frames.push(new SearchFrame(omitted, 0));
            while (remaining > 0 && !frames.isEmpty()) {
                int depth = frames.size() - 1;
                SearchFrame frame = frames.peek();
                chosen.subList(frame.chosenLen, chosen.size()).clear();
                if (frame.omitted > mappedSlots.size() - depth) {
                    frames.pop();
                } else if (depth == mappedSlots.size()) {
                    frames.pop();
                    if (!chosen.isEmpty()) {
                        remaining--;
                        if (hashOf(chosen).equals(expectedHash)) {
                            return providersOf(chosen);
                        }
                    }
                } else {
                    List<FormattedCandidate> targets = mappedSlots.get(depth);
                    if (frame.nextTarget < targets.size()) {
                        chosen.add(targets.get(frame.nextTarget));
                        frames.push(new SearchFrame(frame.omitted, chosen.size()));
                    } else if (frame.nextTarget == targets.size() && frame.omitted > 0) {
                        frames.push(new SearchFrame(frame.omitted - 1, chosen.size()));
                    } else {
                        frames.pop();
                    }
                    frame.nextTarget++;
                }
            }
        }
        return null;
    }

    private String hashOf(List<FormattedCandidate> chosen) {
        List<DepPath.PeerId> segments = new ArrayList<>();
        for (FormattedCandidate candidate : chosen) {
            segments.add(DepPath.PeerId.of(candidate.getSegment()));
        }
        return DepPath.createPeerDepGraphHash(segments, 0, release);
    }

    private static Set<String> providersOf(List<FormattedCandidate> chosen) {
        Set<String> providers = new HashSet<>();
        for (FormattedCandidate candidate : chosen) {
            if (candidate.getProvider() != null) {
                providers.add(candidate.getProvider());
            }
        }
        return providers;
    }
}
