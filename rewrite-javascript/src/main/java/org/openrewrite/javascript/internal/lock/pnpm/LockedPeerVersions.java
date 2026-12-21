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

import java.util.AbstractMap;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Port of @pnpm/installing.deps-resolver src/lockedPeerVersions.ts (pnpm 11.28.7, and 11.28.12's beside it): the peer
 * versions the wanted lock pinned for an importer, which the hoist of its missing peers prefers.
 */
final class LockedPeerVersions {
    private final LockfileObject lockfile;

    // each package's peers as this install resolved them, null before 11.28.12
    private final @Nullable Map<String, Set<String>> takenPeers;

    private final Map<PackageSnapshot, List<Map.Entry<String, PackageSnapshot>>> children = new IdentityHashMap<>();

    private LockedPeerVersions(LockfileObject lockfile, @Nullable Map<String, Set<String>> takenPeers) {
        this.lockfile = lockfile;
        this.takenPeers = takenPeers;
    }

    /**
     * {@code createImporterLockedPeerVersions} (11.28.12): the peers the install's packages take, captured after every
     * importer's initial resolution, by which each importer's pins are read once.
     */
    static final class ByImporter {
        private final LockfileObject lockfile;
        private final @Nullable Set<String> originalImporterIds;
        private final Map<String, Set<String>> takenPeers = new HashMap<>();
        private final Map<@Nullable String, Map<String, Set<String>>> byImporter = new HashMap<>();
        private final Map<String, Map<String, Set<String>>> byImporterBefore = new HashMap<>();

        ByImporter(LockfileObject lockfile, @Nullable Set<String> originalImporterIds,
                   Collection<ResolveDependencies.ResolvedPackage> resolvedPkgs) {
            this.lockfile = lockfile;
            this.originalImporterIds = originalImporterIds;
            for (ResolveDependencies.ResolvedPackage pkg : resolvedPkgs) {
                takenPeers.put(pkg.getPkgIdWithPatchHash(), new HashSet<>(pkg.getPeerDependencies().keySet()));
            }
        }

        Map<String, Set<String>> of(String importerId) {
            boolean listed = originalImporterIds == null ? lockfile.getImporters().containsKey(importerId) :
                    originalImporterIds.contains(importerId);
            return byImporter.computeIfAbsent(listed ? importerId : null, id ->
                    getImporterLockedPeerVersions(lockfile, id, takenPeers));
        }

        /**
         * The pins the hoist of the importer's optional peers {@code peerNames} reads: from 11.28.12 these, before
         * {@link #getImporterLockedPeerVersions(LockfileObject, String)}'s
         * ({@link PnpmRelease#readsLockedPeerVersionsByResolvedManifests}).
         */
        Map<String, Set<String>> ofOptionalPeers(String importerId, Set<String> peerNames, PnpmRelease release) {
            Map<String, Set<String>> before = byImporterBefore.computeIfAbsent(importerId, id ->
                    getImporterLockedPeerVersions(lockfile, id));
            if (!PnpmRelease.maybe(release::readsLockedPeerVersionsByResolvedManifests)) {
                return before;
            }
            Map<String, Set<String>> from = of(importerId);
            for (String peerName : peerNames) {
                if (!Objects.equals(before.get(peerName), from.get(peerName))) {
                    return release.readsLockedPeerVersionsByResolvedManifests() ? from : before;
                }
            }
            return before;
        }
    }

    /**
     * {@code getImporterLockedPeerVersions} before 11.28.12: by peer name, the versions the lock pinned on the
     * importer's direct dependencies, or on every snapshot for an importer it does not list.
     */
    static Map<String, Set<String>> getImporterLockedPeerVersions(LockfileObject lockfile, String importerId) {
        return new LockedPeerVersions(lockfile, null).ofImporter(importerId);
    }

    /**
     * {@code getImporterLockedPeerVersions} from 11.28.12, a package in {@code takenPeers} taking the peers it names.
     */
    static Map<String, Set<String>> getImporterLockedPeerVersions(LockfileObject lockfile, @Nullable String importerId,
                                                                  Map<String, Set<String>> takenPeers) {
        return new LockedPeerVersions(lockfile, takenPeers).ofImporter(importerId);
    }

    private Map<String, Set<String>> ofImporter(@Nullable String importerId) {
        Map<String, Set<String>> versions = new LinkedHashMap<>();
        ProjectSnapshot importer = importerId == null ? null : lockfile.getImporters().get(importerId);
        List<String> depPaths = new ArrayList<>();
        if (importer == null) {
            if (lockfile.getPackages() != null) {
                depPaths.addAll(lockfile.getPackages().keySet());
            }
        } else {
            for (Map<String, @Nullable String> deps : Arrays.asList(importer.getDependencies(),
                    importer.getOptionalDependencies(), importer.getDevDependencies())) {
                if (deps == null) {
                    continue;
                }
                for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
                    String depPath = dep.getValue() == null ? null :
                            DepPath.refToRelative(dep.getValue(), dep.getKey());
                    if (depPath != null) {
                        depPaths.add(depPath);
                    }
                }
            }
        }
        for (String depPath : depPaths) {
            for (Map.Entry<String, String> peer : new Traversal().getLockedPeerVersionsOfKey(depPath)) {
                versions.computeIfAbsent(peer.getKey(), n -> new LinkedHashSet<>()).add(peer.getValue());
            }
        }
        return versions;
    }

    // the peer name/version pairs the lock pinned for a dep path, the peers of every provider its suffix names too;
    // from 11.28.12 also those of the providers whose own suffix the dep path leaves out, where they agree with it
    private final class Traversal {
        private final List<Map.Entry<String, String>> versions = new ArrayList<>();
        private final Set<String> visited = new HashSet<>();
        private List<String> recovered = new ArrayList<>();

        List<Map.Entry<String, String>> getLockedPeerVersionsOfKey(String depPath) {
            collectLockedPeerPins(new ArrayList<>(Collections.singletonList(depPath)), Collections.emptyMap());
            Map<String, Set<String>> encodedVersions = new HashMap<>();
            for (Map.Entry<String, String> peer : versions) {
                encodedVersions.computeIfAbsent(peer.getKey(), n -> new HashSet<>()).add(peer.getValue());
            }
            while (!recovered.isEmpty()) {
                List<String> pending = recovered;
                recovered = new ArrayList<>();
                collectLockedPeerPins(pending, encodedVersions);
            }
            return versions;
        }

        private void collectLockedPeerPins(List<String> pending, Map<String, Set<String>> encodedVersions) {
            while (!pending.isEmpty()) {
                String key = pending.remove(pending.size() - 1);
                if (!visited.add(key)) {
                    continue;
                }
                DepPath.PeerBindings bindings = takenPeers == null ? null : DepPath.parsePeerBindings(key);
                boolean recoverContext = bindings != null && !bindings.isHashed();
                for (Map.Entry<String, String> peer : getLockedPeerKeys(key)) {
                    String provider = peer.getValue();
                    String providerWithoutPeers = DepPath.removePeersSuffix(provider);
                    if (!providerWithoutPeers.equals(provider)) {
                        pending.add(provider);
                    }
                    String version = providerWithoutPeers.substring(providerWithoutPeers.indexOf('@', 1) + 1);
                    Set<String> encoded = encodedVersions.get(peer.getKey());
                    if (encoded == null) {
                        versions.add(new AbstractMap.SimpleEntry<>(peer.getKey(), version));
                    }
                    if (recoverContext && (encoded == null || encoded.contains(version))) {
                        recovered.addAll(getSnapshotPeerProviders(key, peer.getKey(), provider));
                    }
                }
            }
        }
    }

    // the dep paths with a suffix that the snapshot of key binds to the provider its own suffix names without one
    private List<String> getSnapshotPeerProviders(String key, String name, String provider) {
        PackageSnapshot snapshot = lockfile.getPackages() == null ? null : lockfile.getPackages().get(key);
        if (snapshot == null || !DepPath.removePeersSuffix(provider).equals(provider)) {
            return Collections.emptyList();
        }
        String reference = null;
        for (Map<String, @Nullable String> deps : Arrays.asList(snapshot.getDependencies(),
                snapshot.getOptionalDependencies())) {
            if (deps != null && deps.containsKey(name)) {
                reference = deps.get(name);
                break;
            }
        }
        String direct = reference == null ? null : DepPath.refToRelative(reference, name);
        List<String> providers = direct != null ? Collections.singletonList(direct) :
                snapshot.getTransitivePeerDependencies() != null &&
                snapshot.getTransitivePeerDependencies().contains(name) ?
                        getTransitivePeerProviders(snapshot, name) : Collections.emptyList();
        List<String> withPeers = new ArrayList<>();
        for (String candidate : providers) {
            if (!candidate.equals(provider) && DepPath.removePeersSuffix(candidate).equals(provider)) {
                withPeers.add(candidate);
            }
        }
        return withPeers;
    }

    private List<Map.Entry<String, String>> getLockedPeerKeys(String depPath) {
        DepPath.PeerBindings bindings = DepPath.parsePeerBindings(depPath);
        if (bindings == null) {
            return Collections.emptyList();
        }
        PackageSnapshot snapshot = lockfile.getPackages() == null ? null : lockfile.getPackages().get(depPath);
        if (bindings.isHashed()) {
            return getHashedPeerKeys(depPath, snapshot);
        }
        List<String> providers = bindings.providers();
        List<String> names = new ArrayList<>();
        for (String provider : providers) {
            names.add(provider.substring(0, provider.indexOf('@', 1)));
        }
        if (snapshot != null) {
            restoreAliasedPeerNames(snapshot, providers, names);
        }
        List<Map.Entry<String, String>> keys = new ArrayList<>();
        for (int i = 0; i < providers.size(); i++) {
            keys.add(new AbstractMap.SimpleEntry<>(names.get(i), providers.get(i)));
        }
        return keys;
    }

    // the names an npm alias installs a provider under, which the suffix names by the package it resolved to
    private static void restoreAliasedPeerNames(PackageSnapshot snapshot, List<String> providers, List<String> names) {
        List<Map.Entry<String, String>> edges = getDependencyEdges(snapshot);
        boolean aliased = false;
        for (Map.Entry<String, String> edge : edges) {
            aliased |= edge.getValue().equals(DepPath.refToRelative(edge.getValue(), edge.getKey()));
        }
        if (!aliased) {
            return;
        }
        Map<String, ProviderAliases> aliasesByProvider = new LinkedHashMap<>();
        for (Map.Entry<String, String> edge : edges) {
            String target = DepPath.refToRelative(edge.getValue(), edge.getKey());
            if (target == null) {
                continue;
            }
            aliasesByProvider.computeIfAbsent(DepPath.removePeersSuffix(target), t -> new ProviderAliases())
                    .record(edge.getKey(), declaresPeer(snapshot, edge.getKey()));
        }
        for (int i = 0; i < providers.size(); i++) {
            ProviderAliases aliases = aliasesByProvider.get(DepPath.removePeersSuffix(providers.get(i)));
            String alias = aliases == null ? null : aliases.claim();
            if (alias != null) {
                names.set(i, alias);
            }
        }
    }

    // the names one provider is installed under: the declared peer edges claim segments first, then the one ordinary
    // edge, unless several compete, which nothing in the lock tells apart
    private static final class ProviderAliases {
        final List<String> declaredPeers = new ArrayList<>();
        int claimed;
        @Nullable String ordinary;
        int ordinaries;

        void record(String alias, boolean declaresPeer) {
            if (declaresPeer) {
                declaredPeers.add(alias);
                return;
            }
            ordinaries++;
            if (ordinaries == 1) {
                ordinary = alias;
            }
        }

        @Nullable
        String claim() {
            if (claimed < declaredPeers.size()) {
                return declaredPeers.get(claimed++);
            }
            if (ordinaries == 1) {
                String claimedOrdinary = ordinary;
                ordinary = null;
                return claimedOrdinary;
            }
            return null;
        }
    }

    // a hashed suffix's peers: those the package takes, from its own edges, and its transitive ones, from the
    // descendants that take them
    private List<Map.Entry<String, String>> getHashedPeerKeys(String depPath, @Nullable PackageSnapshot snapshot) {
        if (snapshot == null) {
            return Collections.emptyList();
        }
        List<Map.Entry<String, String>> keys = new ArrayList<>(getPeerEdgeKeys(snapshot,
                name -> takesPeer(depPath, snapshot, name)));
        if (snapshot.getTransitivePeerDependencies() != null) {
            for (String peerName : snapshot.getTransitivePeerDependencies()) {
                for (String provider : getTransitivePeerProviders(snapshot, peerName)) {
                    keys.add(new AbstractMap.SimpleEntry<>(peerName, provider));
                }
            }
        }
        return keys;
    }

    private List<String> getTransitivePeerProviders(PackageSnapshot snapshot, String peerName) {
        List<String> providers = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        List<PackageSnapshot> pending = new ArrayList<>(Collections.singletonList(snapshot));
        while (!pending.isEmpty()) {
            PackageSnapshot next = pending.remove(pending.size() - 1);
            for (Map.Entry<String, PackageSnapshot> child : getUnvisitedChildSnapshots(next, visited)) {
                List<String> childProviders = getBoundPeerEdgeProviders(child.getKey(), child.getValue(), peerName);
                if (!childProviders.isEmpty()) {
                    providers.addAll(childProviders);
                } else if (child.getValue().getTransitivePeerDependencies() != null &&
                           child.getValue().getTransitivePeerDependencies().contains(peerName)) {
                    pending.add(child.getValue());
                }
            }
        }
        return providers;
    }

    // a child's edges to the peer it takes, those of the providers its suffix binds where it names them
    private List<String> getBoundPeerEdgeProviders(String childKey, PackageSnapshot child, String peerName) {
        if (!takesPeer(childKey, child, peerName)) {
            return Collections.emptyList();
        }
        DepPath.PeerBindings bindings = DepPath.parsePeerBindings(childKey);
        if (bindings == null) {
            return Collections.emptyList();
        }
        Set<String> bound = bindings.boundProviders();
        List<String> providers = new ArrayList<>();
        for (Map.Entry<String, String> key : getPeerEdgeKeys(child, peerName::equals)) {
            if (bound == null || bound.contains(DepPath.removePeersSuffix(key.getValue()))) {
                providers.add(key.getValue());
            }
        }
        return providers;
    }

    private List<Map.Entry<String, PackageSnapshot>> getUnvisitedChildSnapshots(PackageSnapshot snapshot,
                                                                                Set<String> visited) {
        List<Map.Entry<String, PackageSnapshot>> unvisited = new ArrayList<>();
        for (Map.Entry<String, PackageSnapshot> child : children.computeIfAbsent(snapshot, this::getChildSnapshots)) {
            if (visited.add(child.getKey())) {
                unvisited.add(child);
            }
        }
        return unvisited;
    }

    private List<Map.Entry<String, PackageSnapshot>> getChildSnapshots(PackageSnapshot snapshot) {
        List<Map.Entry<String, PackageSnapshot>> childSnapshots = new ArrayList<>();
        for (Map.Entry<String, String> edge : getDependencyEdges(snapshot)) {
            String childKey = DepPath.refToRelative(edge.getValue(), edge.getKey());
            PackageSnapshot child = childKey == null || lockfile.getPackages() == null ? null :
                    lockfile.getPackages().get(childKey);
            if (child != null) {
                childSnapshots.add(new AbstractMap.SimpleEntry<>(childKey, child));
            }
        }
        return childSnapshots;
    }

    private static List<Map.Entry<String, String>> getPeerEdgeKeys(PackageSnapshot snapshot, Predicate<String> isPeer) {
        List<Map.Entry<String, String>> keys = new ArrayList<>();
        for (Map.Entry<String, String> edge : getDependencyEdges(snapshot)) {
            if (!isPeer.test(edge.getKey())) {
                continue;
            }
            String provider = DepPath.refToRelative(edge.getValue(), edge.getKey());
            if (provider != null) {
                keys.add(new AbstractMap.SimpleEntry<>(edge.getKey(), provider));
            }
        }
        return keys;
    }

    private static List<Map.Entry<String, String>> getDependencyEdges(PackageSnapshot snapshot) {
        List<Map.Entry<String, String>> edges = new ArrayList<>();
        for (Map<String, @Nullable String> deps : Arrays.asList(snapshot.getDependencies(),
                snapshot.getOptionalDependencies())) {
            if (deps == null) {
                continue;
            }
            for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
                if (dep.getValue() != null) {
                    edges.add(new AbstractMap.SimpleEntry<>(dep.getKey(), dep.getValue()));
                }
            }
        }
        return edges;
    }

    private static boolean declaresPeer(PackageSnapshot snapshot, String name) {
        return snapshot.getPeerDependencies() instanceof Map &&
               ((Map<?, ?>) snapshot.getPeerDependencies()).containsKey(name);
    }

    // the peers this install resolved the package with, else those its snapshot declares
    private boolean takesPeer(String depPath, PackageSnapshot snapshot, String name) {
        Set<String> taken = takenPeers == null ? null : takenPeers.get(DepPath.removePeersSuffix(depPath));
        return taken == null ? declaresPeer(snapshot, name) : taken.contains(name);
    }
}
