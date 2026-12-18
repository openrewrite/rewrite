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

import java.util.AbstractMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsScope.lookupPackageSnapshot;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileExoticSubdepsPeers.ts (pnpm 11.29.0): whether a
 * dependency the lock records is a peer its parent took from a project, which its suffix names.
 */
final class VerifyLockfileExoticSubdepsPeers {

    private static final int MAX_VISITED_SNAPSHOTS = 1024;
    private static final int MAX_CHILD_INSPECTIONS = 65_536;
    private static final int MAX_NAME_CHECKS = 262_144;

    private final Map<String, PackageSnapshot> packages;
    private final Set<String> allowedPeerProviders;
    private final boolean dedupePeers;
    private final PnpmRelease release;
    private final VerifyLockfileExoticSubdepsPeersSearch search;

    VerifyLockfileExoticSubdepsPeers(Map<String, PackageSnapshot> packages, Set<String> allowedPeerProviders,
                                     boolean dedupePeers, PnpmRelease release) {
        this.packages = packages;
        this.allowedPeerProviders = allowedPeerProviders;
        this.dedupePeers = dedupePeers;
        this.release = release;
        this.search = new VerifyLockfileExoticSubdepsPeersSearch(packages, dedupePeers, release);
    }

    /**
     * {@code PeerCandidate}: the dep path, or the {@code link:} peer id, that may have provided a peer.
     */
    @Value
    static class PeerCandidate {
        @Nullable
        String depPath;

        /**
         * {@code formatted}: how a suffix that cuts a cycle names {@code depPath}.
         */
        @Nullable
        String formatted;

        @Nullable
        String linkPeerId;
    }

    @Value
    static class PeerSlot {
        String peerName;
        List<PeerCandidate> targets;
    }

    static final class ParentPeerState {
        private final String parentDepPath;
        private final PackageSnapshot parentSnapshot;
        private final DepPath.@Nullable PeerBindings bindings;
        private @Nullable Set<String> resolvedProviders;
        private boolean resolved;

        ParentPeerState(String parentDepPath, PackageSnapshot parentSnapshot) {
            this.parentDepPath = parentDepPath;
            this.parentSnapshot = parentSnapshot;
            this.bindings = DepPath.parsePeerBindings(parentDepPath);
        }
    }

    boolean isPeerSatisfactionEdge(String alias, String childDepPath, @Nullable PackageSnapshot childSnapshot,
                                   ParentPeerState parent) {
        if (parent.bindings == null || !allowedPeerProviders.contains(childDepPath) ||
            !(ResolveDependencies.asMap(parent.parentSnapshot.getPeerDependencies()).get(alias) instanceof String)) {
            return false;
        }
        if (!parent.resolved) {
            parent.resolvedProviders = resolveBoundProviders(parent, parent.bindings);
            parent.resolved = true;
        }
        Set<String> providers = parent.resolvedProviders;
        if (providers == null) {
            return false;
        }
        if (providers.contains(childDepPath) || providers.contains(DepPath.removePeersSuffix(childDepPath))) {
            return true;
        }
        if (!dedupePeers && !search.isCyclicLockfilePeer(parent.parentDepPath, alias, childDepPath)) {
            return false;
        }
        String childNameVer = snapshotPeerNameVer(childDepPath, childSnapshot, release);
        return childNameVer != null && providers.contains(childNameVer);
    }

    private @Nullable Set<String> resolveBoundProviders(ParentPeerState parent, DepPath.PeerBindings bindings) {
        if (bindings.getHash() == null) {
            return new HashSet<>(bindings.providers());
        }
        List<PeerSlot> slots = collectPeerSlots(parent.parentDepPath, parent.parentSnapshot);
        return slots == null || slots.isEmpty() ? null :
                search.recoverHashedPeerProviders(parent.parentDepPath, "(" + bindings.getHash() + ")", slots);
    }

    static @Nullable String snapshotPeerNameVer(String depPath, @Nullable PackageSnapshot snapshot,
                                                PnpmRelease release) {
        DepPath.DependencyPath info = DepPath.parse(depPath, release);
        String version = snapshot != null && snapshot.getVersion() != null ? snapshot.getVersion() : info.getVersion();
        if (!Js.truthy(info.getName()) || !Js.truthy(version)) {
            return null;
        }
        return info.getName() + "@" + (info.getRegistryName() == null ? "" : info.getRegistryName() + ":") + version;
    }

    private @Nullable List<PeerSlot> collectPeerSlots(String parentDepPath, PackageSnapshot parentSnapshot) {
        Set<String> peerNames = collectSnapshotPeerNames(parentSnapshot);
        List<String> transitiveNames = new ArrayList<>();
        if (parentSnapshot.getTransitivePeerDependencies() != null) {
            transitiveNames.addAll(peerNames);
            transitiveNames.retainAll(new HashSet<>(parentSnapshot.getTransitivePeerDependencies()));
        }
        Map<String, List<PeerCandidate>> descendants = transitiveNames.isEmpty() ? Collections.emptyMap() :
                new DescendantWalk(transitiveNames).collect(parentSnapshot);
        if (descendants == null) {
            return null;
        }
        String selfIdentity = DepPath.removePeersSuffix(parentDepPath);
        String selfName = DepPath.parse(DepPath.removeSuffix(parentDepPath)).getName();
        List<PeerSlot> slots = new ArrayList<>();
        for (String peerName : peerNames) {
            List<PeerCandidate> targets = new ArrayList<>();
            pushUniqueCandidate(targets, resolveSnapshotPeerCandidate(parentSnapshot, peerName));
            for (PeerCandidate descendant : descendants.getOrDefault(peerName, Collections.emptyList())) {
                pushUniqueCandidate(targets, descendant);
            }
            if (peerName.equals(selfName)) {
                targets.removeIf(target -> target.getDepPath() != null &&
                                           DepPath.removePeersSuffix(target.getDepPath()).equals(selfIdentity));
            }
            if (!targets.isEmpty()) {
                slots.add(new PeerSlot(peerName, targets));
            }
        }
        return slots;
    }

    /**
     * {@code collectSnapshotPeerNames}: the peers a snapshot declares and takes for its dependencies, in code unit
     * order.
     */
    static Set<String> collectSnapshotPeerNames(PackageSnapshot snapshot) {
        Set<String> names = new TreeSet<>();
        names.addAll(ResolveDependencies.asMap(snapshot.getPeerDependencies()).keySet());
        names.addAll(ResolveDependencies.asMap(snapshot.getPeerDependenciesMeta()).keySet());
        if (snapshot.getTransitivePeerDependencies() != null) {
            names.addAll(snapshot.getTransitivePeerDependencies());
        }
        return names;
    }

    /**
     * {@code collectDescendantTargets}: what the descendants of a package took as the peers it passes on to them, null
     * past a limit.
     */
    @RequiredArgsConstructor
    private final class DescendantWalk {
        private final List<String> transitiveNames;
        private final Map<String, List<PeerCandidate>> byPeer = new HashMap<>();
        private final Map<String, Set<String>> visited = new HashMap<>();
        private final Deque<Map.Entry<PackageSnapshot, Set<String>>> pending = new ArrayDeque<>();
        private int inspections;
        private int nameChecks;

        private @Nullable Map<String, List<PeerCandidate>> collect(PackageSnapshot root) {
            pending.push(new AbstractMap.SimpleEntry<>(root, new LinkedHashSet<>(transitiveNames)));
            while (!pending.isEmpty()) {
                Map.Entry<PackageSnapshot, Set<String>> next = pending.pop();
                if (!expand(next.getKey(), next.getValue())) {
                    return null;
                }
            }
            return byPeer;
        }

        private boolean expand(PackageSnapshot current, Set<String> active) {
            for (Map.Entry<String, @Nullable String> dep : dependencyEntries(current)) {
                if (++inspections > MAX_CHILD_INSPECTIONS) {
                    return false;
                }
                String childDepPath = dep.getValue() == null ? null :
                        DepPath.refToRelative(dep.getValue(), dep.getKey());
                PackageSnapshot child = childDepPath == null ? null : lookupPackageSnapshot(packages, childDepPath);
                if (child == null) {
                    continue;
                }
                Set<String> next = recordDescendantPeers(childDepPath, child, active);
                if (next == null || visited.size() > MAX_VISITED_SNAPSHOTS) {
                    return false;
                }
                if (!next.isEmpty()) {
                    pending.push(new AbstractMap.SimpleEntry<>(child, next));
                }
            }
            return true;
        }

        private @Nullable Set<String> recordDescendantPeers(String childDepPath, PackageSnapshot child,
                                                            Set<String> active) {
            Set<String> matched = new HashSet<>();
            for (Map.Entry<String, @Nullable String> dep : dependencyEntries(child)) {
                matched.add(dep.getKey());
                nameChecks++;
            }
            Set<String> propagated = new HashSet<>();
            if (child.getTransitivePeerDependencies() != null) {
                propagated.addAll(child.getTransitivePeerDependencies());
                nameChecks += child.getTransitivePeerDependencies().size();
            }
            if (nameChecks > MAX_NAME_CHECKS) {
                return null;
            }
            Set<String> next = new LinkedHashSet<>();
            for (String peerName : active) {
                if ((matched.contains(peerName) || propagated.contains(peerName)) &&
                    visitChildPeerHit(childDepPath, child, peerName, propagated.contains(peerName))) {
                    next.add(peerName);
                }
            }
            return next;
        }

        private boolean visitChildPeerHit(String childDepPath, PackageSnapshot child, String peerName,
                                          boolean propagates) {
            if (visited.getOrDefault(childDepPath, Collections.emptySet()).contains(peerName)) {
                return false;
            }
            PeerCandidate candidate = resolveSnapshotPeerCandidate(child, peerName);
            if (candidate == null && !propagates) {
                return false;
            }
            visited.computeIfAbsent(childDepPath, d -> new HashSet<>()).add(peerName);
            pushUniqueCandidate(byPeer.computeIfAbsent(peerName, p -> new ArrayList<>()), candidate);
            return propagates;
        }
    }

    private static List<Map.Entry<String, @Nullable String>> dependencyEntries(PackageSnapshot snapshot) {
        List<Map.Entry<String, @Nullable String>> entries = new ArrayList<>();
        if (snapshot.getDependencies() != null) {
            entries.addAll(snapshot.getDependencies().entrySet());
        }
        if (snapshot.getOptionalDependencies() != null) {
            entries.addAll(snapshot.getOptionalDependencies().entrySet());
        }
        return entries;
    }

    /**
     * The reference {@code snapshot} records for {@code alias}, a dependency before an optional one.
     */
    static @Nullable String dependencyRef(PackageSnapshot snapshot, String alias) {
        String ref = snapshot.getDependencies() == null ? null : snapshot.getDependencies().get(alias);
        return ref != null || snapshot.getOptionalDependencies() == null ? ref :
                snapshot.getOptionalDependencies().get(alias);
    }

    private static @Nullable PeerCandidate resolveSnapshotPeerCandidate(PackageSnapshot snapshot, String peerName) {
        String ref = dependencyRef(snapshot, peerName);
        if (ref == null) {
            return null;
        }
        String depPath = DepPath.refToRelative(ref, peerName);
        return depPath != null ? new PeerCandidate(depPath, null, null) :
                new PeerCandidate(null, null, peerName + "@" + ResolvePeers.linkPathToPeerVersion(
                        ref.substring("link:".length())));
    }

    private static void pushUniqueCandidate(List<PeerCandidate> targets, @Nullable PeerCandidate candidate) {
        if (candidate != null && !targets.contains(candidate)) {
            targets.add(candidate);
        }
    }
}
