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
import org.openrewrite.javascript.internal.lock.LocaleCompare;
import org.openrewrite.javascript.internal.lock.pnpm.FinalizePeerContexts.PeerContextGraph;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.NodeId;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of @pnpm/installing.deps-resolver src/cyclicPeerContexts.ts (pnpm 11.28.12): which peers are in a cycle, and
 * the peers one package of a cycle is bound to given to the others.
 */
final class CyclicPeerContexts {

    /**
     * {@code isCyclic}: whether {@code peerId}, a node's peer by {@code alias}, is in a cycle with it.
     */
    interface CyclicPeerPredicate {
        boolean test(NodeId nodeId, String alias, NodeId peerId);
    }

    private final PeerContextGraph graph;
    private final CyclicPeerPredicate isCyclic;
    private final Map<String, Set<NodeId>> occurrences;
    private final Set<NodeId> modifiedNodes = new HashSet<>();
    private final Map<Set<NodeId>, Map<String, Boolean>> varyingPeers = new IdentityHashMap<>();

    private CyclicPeerContexts(PeerContextGraph graph, CyclicPeerPredicate isCyclic) {
        this.graph = graph;
        this.isCyclic = isCyclic;
        this.occurrences = getOccurrencesByPackage();
    }

    /**
     * {@code getCyclicPeerPredicate}: null where no peers form a cycle, neither by node nor by name.
     */
    static @Nullable CyclicPeerPredicate getCyclicPeerPredicate(PeerContextGraph graph) {
        Map<NodeId, Set<NodeId>> nodeEdges = new LinkedHashMap<>();
        Map<String, Set<String>> nameEdges = new LinkedHashMap<>();
        for (Map.Entry<NodeId, ResolvePeers.NodeWithResolvedPeers> record : graph.getPeerNodes().entrySet()) {
            Map<String, NodeId> peers = record.getValue().getAllResolvedPeers();
            Set<NodeId> owners = new LinkedHashSet<>();
            for (NodeId peer : peers.values()) {
                owners.add(graph.getPeerCacheOwner(peer));
            }
            nodeEdges.put(record.getKey(), owners);
            nameEdges.computeIfAbsent(record.getValue().getResolvedPackage().getName(), n -> new LinkedHashSet<>())
                    .addAll(peers.keySet());
        }
        Map<NodeId, Integer> nodeComponents = getComponents(nodeEdges);
        Set<String> cyclicNames = getCyclicKeys(nameEdges, getComponents(nameEdges));
        if (cyclicNames.isEmpty() && getCyclicKeys(nodeEdges, nodeComponents).isEmpty()) {
            return null;
        }
        return (nodeId, alias, peerId) -> cyclicNames.contains(alias) ||
                                          nodeComponents.containsKey(nodeId) &&
                                          nodeComponents.get(nodeId).equals(nodeComponents.get(peerId));
    }

    private static <K> Set<K> getCyclicKeys(Map<K, Set<K>> edges, Map<K, Integer> components) {
        Set<K> cyclic = new HashSet<>();
        for (Map.Entry<K, Set<K>> edge : edges.entrySet()) {
            for (K peer : edge.getValue()) {
                if (components.get(edge.getKey()).equals(components.get(peer))) {
                    cyclic.add(edge.getKey());
                    break;
                }
            }
        }
        return cyclic;
    }

    private static <K> Map<K, Integer> getComponents(Map<K, Set<K>> edges) {
        Map<K, Integer> indices = new LinkedHashMap<>();
        for (K key : edges.keySet()) {
            indices.putIfAbsent(key, indices.size());
        }
        for (Set<K> targets : edges.values()) {
            for (K target : targets) {
                indices.putIfAbsent(target, indices.size());
            }
        }
        List<List<Integer>> adjacency = new ArrayList<>();
        for (K key : indices.keySet()) {
            List<Integer> targets = new ArrayList<>();
            for (K target : edges.getOrDefault(key, Collections.emptySet())) {
                targets.add(indices.get(target));
            }
            adjacency.add(targets);
        }
        int[] componentOf = new DeduplicateDepPaths.StronglyConnectedComponents(adjacency).componentOf;
        Map<K, Integer> components = new HashMap<>();
        for (Map.Entry<K, Integer> index : indices.entrySet()) {
            components.put(index.getKey(), componentOf[index.getValue()]);
        }
        return components;
    }

    /**
     * {@code propagateCyclicPeerContexts}: each node of a cycle takes the peers of the cycle's other nodes that differ
     * between the occurrences of their package, until none is left to take.
     */
    static void propagateCyclicPeerContexts(PeerContextGraph graph, CyclicPeerPredicate isCyclic) {
        new CyclicPeerContexts(graph, isCyclic).propagate();
    }

    private void propagate() {
        List<NodeId> candidates = graph.sortedPeerNodeIds();
        boolean changed;
        do {
            changed = false;
            for (NodeId nodeId : candidates) {
                for (NodeId target : cyclicTargets(nodeId)) {
                    changed |= propagateTarget(nodeId, target);
                }
            }
        } while (changed);
    }

    private List<NodeId> cyclicTargets(NodeId nodeId) {
        List<Map.Entry<String, NodeId>> peers = new ArrayList<>(
                graph.getPeerNodes().get(nodeId).getAllResolvedPeers().entrySet());
        peers.removeIf(peer -> !isCyclic.test(nodeId, peer.getKey(), graph.getPeerCacheOwner(peer.getValue())));
        peers.sort(Comparator.comparing(Map.Entry::getKey, LocaleCompare::en));
        List<NodeId> targets = new ArrayList<>();
        for (Map.Entry<String, NodeId> peer : peers) {
            targets.add(graph.getPeerCacheOwner(peer.getValue()));
        }
        return targets;
    }

    private Map<String, Set<NodeId>> getOccurrencesByPackage() {
        Map<String, Set<NodeId>> byPackage = new LinkedHashMap<>();
        for (NodeId nodeId : graph.getPathsByNodeId().keySet()) {
            NodeId owner = graph.getPeerCacheOwner(nodeId);
            String pkgId = graph.pkgIdOf(owner);
            if (pkgId != null) {
                byPackage.computeIfAbsent(pkgId, id -> new LinkedHashSet<>()).add(owner);
            }
        }
        return byPackage;
    }

    private boolean propagateTarget(NodeId nodeId, NodeId targetId) {
        ResolvePeers.NodeWithResolvedPeers resolvedNode = graph.getPeerNodes().get(nodeId);
        ResolvePeers.NodeWithResolvedPeers target = graph.getPeerNodes().get(targetId);
        if (target == null) {
            return false;
        }
        Set<NodeId> occurrencesOfTarget = occurrences.get(target.getResolvedPackage().getPkgIdWithPatchHash());
        boolean changed = false;
        for (Map.Entry<String, NodeId> peer : target.getAllResolvedPeers().entrySet()) {
            NodeId owner = graph.getPeerCacheOwner(peer.getValue());
            if (!canPropagatePeer(nodeId, resolvedNode, peer.getKey(), owner) ||
                !peerVariesAcrossOccurrences(owner, peer.getKey(), occurrencesOfTarget)) {
                continue;
            }
            if (modifiedNodes.add(nodeId)) {
                resolvedNode.setAllResolvedPeers(new LinkedHashMap<>(resolvedNode.getAllResolvedPeers()));
            }
            resolvedNode.getAllResolvedPeers().put(peer.getKey(), peer.getValue());
            varyingPeers.clear();
            changed = true;
        }
        return changed;
    }

    private boolean peerVariesAcrossOccurrences(NodeId owner, String alias, Set<NodeId> occurrencesOfTarget) {
        Map<String, Boolean> aliases = varyingPeers.computeIfAbsent(occurrencesOfTarget, o -> new HashMap<>());
        Boolean varies = aliases.get(alias);
        if (varies == null) {
            varies = false;
            for (NodeId other : occurrencesOfTarget) {
                NodeId otherPeer = graph.resolvedPeersOf(other).get(alias);
                if (otherPeer == null || !isSamePeerOccurrence(owner, otherPeer)) {
                    varies = true;
                    break;
                }
            }
            aliases.put(alias, varies);
        }
        return varies;
    }

    private boolean canPropagatePeer(NodeId nodeId, ResolvePeers.NodeWithResolvedPeers resolvedNode, String alias,
                                     NodeId owner) {
        ResolveDependencies.ResolvedPackage resolvedPackage = resolvedNode.getResolvedPackage();
        if (resolvedNode.getAllResolvedPeers().containsKey(alias) ||
            resolvedPackage.getPeerDependencies().containsKey(alias) || owner.equals(nodeId)) {
            return false;
        }
        if (!alias.equals(resolvedPackage.getName())) {
            return true;
        }
        String peerPkgId = graph.pkgIdOf(owner);
        return peerPkgId != null && !peerPkgId.equals(resolvedPackage.getPkgIdWithPatchHash());
    }

    @Value
    private static class OccurrencePair {
        NodeId left;
        NodeId right;
    }

    private boolean isSamePeerOccurrence(NodeId left, NodeId right) {
        Set<OccurrencePair> visited = new HashSet<>();
        List<OccurrencePair> pending = new ArrayList<>(Collections.singletonList(new OccurrencePair(left, right)));
        while (!pending.isEmpty()) {
            OccurrencePair next = pending.remove(pending.size() - 1);
            OccurrencePair pair = new OccurrencePair(graph.getPeerCacheOwner(next.getLeft()),
                    graph.getPeerCacheOwner(next.getRight()));
            if (!pair.getLeft().equals(pair.getRight()) && visited.add(pair) && !comparePeerTargets(pair, pending)) {
                return false;
            }
        }
        return true;
    }

    private boolean comparePeerTargets(OccurrencePair pair, Collection<OccurrencePair> pending) {
        String leftPkgId = graph.pkgIdOf(pair.getLeft());
        if (leftPkgId == null || !leftPkgId.equals(graph.pkgIdOf(pair.getRight()))) {
            return false;
        }
        Map<String, NodeId> leftPeers = graph.resolvedPeersOf(pair.getLeft());
        Map<String, NodeId> rightPeers = graph.resolvedPeersOf(pair.getRight());
        if (leftPeers.size() != rightPeers.size()) {
            return false;
        }
        for (Map.Entry<String, NodeId> peer : leftPeers.entrySet()) {
            NodeId other = rightPeers.get(peer.getKey());
            if (other == null) {
                return false;
            }
            pending.add(new OccurrencePair(peer.getValue(), other));
        }
        return true;
    }
}
