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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of pnpm11/installing/deps-installer/src/install/droppedEdges.ts (pnpm 11.22.0): what the edges a fast update
 * severed pointed at, each named the way a peer suffix names a package, {@code name@version}, or {@code name@} where
 * the reference pins no version a suffix segment can be compared with.
 */
final class DroppedEdges {

    private DroppedEdges() {
    }

    static void recordDroppedEdge(Set<String> dropped, String alias, @Nullable String reference,
                                  PnpmRelease release) {
        dropped.add(droppedPeerId(alias, reference, release));
    }

    /**
     * {@code peerSuffixesAreIndependentOf}: no surviving package resolves a peer through one of {@code dropped}, and
     * no peer suffix is a hash that names nothing.
     */
    static boolean peerSuffixesAreIndependentOf(LockfileObject lockfile, Set<String> dropped) {
        if (lockfile.getPackages() == null) {
            return true;
        }
        for (String depPath : lockfile.getPackages().keySet()) {
            int peersIndex = DepPath.indexOfDepPathSuffix(depPath).getPeersIndex();
            if (peersIndex != -1 && !peerSuffixIsIndependentOf(depPath.substring(peersIndex), dropped)) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code peerContextsAreIndependentOf} (11.28.12): no surviving package that declares peers is one of
     * {@code dropped}, whose other copies peer dedupe may have bound alike, nor resolves a peer through one.
     */
    static boolean peerContextsAreIndependentOf(LockfileObject lockfile, Set<String> dropped, PnpmRelease release) {
        if (lockfile.getPackages() == null) {
            return true;
        }
        for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
            if (declaresPeers(entry.getValue()) && isDropped(entry.getKey(), dropped, release)) {
                return false;
            }
        }
        return peerSuffixesAreIndependentOf(lockfile, dropped);
    }

    /**
     * {@code includeDroppedSubtrees} (11.28.12): {@code dropped} and every package reached from one of them.
     */
    static Set<String> includeDroppedSubtrees(LockfileObject lockfile, Set<String> dropped, PnpmRelease release) {
        Set<String> affected = new LinkedHashSet<>(dropped);
        Map<String, PackageSnapshot> packages = lockfile.getPackages();
        if (packages == null) {
            return affected;
        }
        Deque<String> pending = new ArrayDeque<>();
        for (String depPath : packages.keySet()) {
            if (isDropped(depPath, dropped, release)) {
                pending.push(depPath);
            }
        }
        Set<String> visited = new HashSet<>();
        while (!pending.isEmpty()) {
            String depPath = pending.pop();
            PackageSnapshot snapshot = packages.get(depPath);
            if (!visited.add(depPath) || snapshot == null) {
                continue;
            }
            String name = DepPath.parse(depPath, release).getName();
            if (name != null) {
                recordDroppedEdge(affected, name, depPath, release);
            }
            childPaths(snapshot).forEach(pending::push);
        }
        return affected;
    }

    /**
     * {@code peerSensitivePackages} (11.28.12): the packages that declare peers and every package that reaches one.
     */
    static Set<String> peerSensitivePackages(LockfileObject lockfile) {
        Set<String> sensitive = new HashSet<>();
        if (lockfile.getPackages() == null) {
            return sensitive;
        }
        Map<String, List<String>> parents = new HashMap<>();
        Deque<String> pending = new ArrayDeque<>();
        for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
            if (declaresPeers(entry.getValue())) {
                pending.push(entry.getKey());
            }
            for (String child : childPaths(entry.getValue())) {
                parents.computeIfAbsent(child, c -> new ArrayList<>()).add(entry.getKey());
            }
        }
        while (!pending.isEmpty()) {
            String depPath = pending.pop();
            if (sensitive.add(depPath)) {
                parents.getOrDefault(depPath, Collections.emptyList()).forEach(pending::push);
            }
        }
        return sensitive;
    }

    private static boolean declaresPeers(PackageSnapshot snapshot) {
        return !Js.ownKeys(snapshot.getPeerDependencies()).isEmpty();
    }

    private static boolean isDropped(String depPath, Set<String> dropped, PnpmRelease release) {
        String name = DepPath.parse(depPath, release).getName();
        return name != null && (dropped.contains(droppedPeerId(name, depPath, release)) ||
                                dropped.contains(name + "@"));
    }

    private static List<String> childPaths(PackageSnapshot snapshot) {
        List<String> children = new ArrayList<>();
        for (Map<String, @Nullable String> dependencies : Arrays.asList(snapshot.getDependencies(),
                snapshot.getOptionalDependencies())) {
            if (dependencies != null) {
                dependencies.forEach((alias, reference) -> {
                    String child = reference == null ? null : DepPath.refToRelative(reference, alias);
                    if (child != null) {
                        children.add(child);
                    }
                });
            }
        }
        return children;
    }

    private static String droppedPeerId(String alias, @Nullable String reference, PnpmRelease release) {
        String depPath = reference == null ? null : DepPath.refToRelative(reference, alias);
        if (depPath == null) {
            return alias + "@";
        }
        DepPath.DependencyPath parsed = DepPath.parse(depPath, release);
        if (parsed.getName() == null) {
            return alias + "@";
        }
        if (parsed.getVersion() == null) {
            return parsed.getName() + "@";
        }
        return parsed.getRegistryName() == null ? parsed.getName() + "@" + parsed.getVersion() :
                parsed.getName() + "@" + parsed.getRegistryName() + ":" + parsed.getVersion();
    }

    private static boolean peerSuffixIsIndependentOf(String peers, Set<String> dropped) {
        for (String peerId : peerIdsIn(peers)) {
            int versionIndex = peerId.indexOf('@', 1) + 1;
            if (versionIndex == 0 || dropped.contains(peerId) || dropped.contains(peerId.substring(0, versionIndex))) {
                return false;
            }
        }
        return true;
    }

    // the ids a peer suffix names at every nesting depth, without its patch_hash= segments
    private static List<String> peerIdsIn(String peers) {
        List<String> ids = new ArrayList<>();
        for (String segment : peers.split("\\(", -1)) {
            for (String part : segment.split("\\)", -1)) {
                if (!part.isEmpty() && !part.startsWith("patch_hash=")) {
                    ids.add(part);
                }
            }
        }
        return ids;
    }
}
