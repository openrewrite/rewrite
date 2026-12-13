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
import java.util.List;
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
