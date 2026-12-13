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
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Port of @pnpm/installing.deps-resolver src/lockedPeerVersions.ts (pnpm 11.28.7): the peer versions the wanted lock
 * pinned for an importer, which the optional-peer hoist prefers.
 */
final class LockedPeerVersions {

    private LockedPeerVersions() {
    }

    /**
     * {@code getImporterLockedPeerVersions}: by peer name, the versions the lock pinned on the importer's direct
     * dependencies, or on every snapshot for an importer it does not list.
     */
    static Map<String, Set<String>> getImporterLockedPeerVersions(LockfileObject lockfile, String importerId) {
        Map<String, Set<String>> versions = new LinkedHashMap<>();
        ProjectSnapshot importer = lockfile.getImporters().get(importerId);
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
            for (Map.Entry<String, String> peer : getLockedPeerVersionsOfKey(lockfile, depPath)) {
                versions.computeIfAbsent(peer.getKey(), n -> new LinkedHashSet<>()).add(peer.getValue());
            }
        }
        return versions;
    }

    // the peer name/version pairs the lock pinned for depPath, the peers of every provider its suffix names too
    private static List<Map.Entry<String, String>> getLockedPeerVersionsOfKey(LockfileObject lockfile, String depPath) {
        List<Map.Entry<String, String>> versions = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        List<String> pending = new ArrayList<>(Collections.singletonList(depPath));
        while (!pending.isEmpty()) {
            String key = pending.remove(pending.size() - 1);
            if (!visited.add(key)) {
                continue;
            }
            for (Map.Entry<String, String> peer : getLockedPeerKeys(lockfile, key)) {
                String provider = peer.getValue();
                String providerWithoutPeers = DepPath.removePeersSuffix(provider);
                versions.add(new AbstractMap.SimpleEntry<>(peer.getKey(),
                        providerWithoutPeers.substring(providerWithoutPeers.indexOf('@', 1) + 1)));
                if (!providerWithoutPeers.equals(provider)) {
                    pending.add(provider);
                }
            }
        }
        return versions;
    }

    private static List<Map.Entry<String, String>> getLockedPeerKeys(LockfileObject lockfile, String depPath) {
        DepPath.PeerBindings bindings = DepPath.parsePeerBindings(depPath);
        if (bindings == null) {
            return Collections.emptyList();
        }
        PackageSnapshot snapshot = lockfile.getPackages() == null ? null : lockfile.getPackages().get(depPath);
        if (bindings.isHashed()) {
            return getHashedPeerKeys(lockfile, snapshot);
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

    // a hashed suffix's peers: the declared ones, from the package's own edges, and its transitive ones, from the
    // descendants that declare them
    private static List<Map.Entry<String, String>> getHashedPeerKeys(LockfileObject lockfile,
                                                                     @Nullable PackageSnapshot snapshot) {
        if (snapshot == null) {
            return Collections.emptyList();
        }
        List<Map.Entry<String, String>> keys = new ArrayList<>(getPeerEdgeKeys(snapshot,
                name -> declaresPeer(snapshot, name)));
        if (snapshot.getTransitivePeerDependencies() != null) {
            for (String peerName : snapshot.getTransitivePeerDependencies()) {
                for (String provider : getTransitivePeerProviders(lockfile, snapshot, peerName)) {
                    keys.add(new AbstractMap.SimpleEntry<>(peerName, provider));
                }
            }
        }
        return keys;
    }

    private static List<String> getTransitivePeerProviders(LockfileObject lockfile, PackageSnapshot snapshot,
                                                           String peerName) {
        List<String> providers = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        List<PackageSnapshot> pending = new ArrayList<>(Collections.singletonList(snapshot));
        while (!pending.isEmpty()) {
            PackageSnapshot next = pending.remove(pending.size() - 1);
            for (Map.Entry<String, PackageSnapshot> child : getUnvisitedChildSnapshots(lockfile, next, visited)) {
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

    // a child's edges to the peer it declares, those of the providers its suffix binds where it names them
    private static List<String> getBoundPeerEdgeProviders(String childKey, PackageSnapshot child, String peerName) {
        if (!declaresPeer(child, peerName)) {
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

    private static List<Map.Entry<String, PackageSnapshot>> getUnvisitedChildSnapshots(LockfileObject lockfile,
                                                                                       PackageSnapshot snapshot,
                                                                                       Set<String> visited) {
        List<Map.Entry<String, PackageSnapshot>> children = new ArrayList<>();
        for (Map.Entry<String, String> edge : getDependencyEdges(snapshot)) {
            String childKey = DepPath.refToRelative(edge.getValue(), edge.getKey());
            PackageSnapshot child = childKey == null || lockfile.getPackages() == null ? null :
                    lockfile.getPackages().get(childKey);
            if (childKey == null || child == null || visited.contains(childKey)) {
                continue;
            }
            visited.add(childKey);
            children.add(new AbstractMap.SimpleEntry<>(childKey, child));
        }
        return children;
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
}
