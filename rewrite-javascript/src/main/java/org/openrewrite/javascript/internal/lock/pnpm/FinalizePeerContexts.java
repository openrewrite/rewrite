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
import org.openrewrite.javascript.internal.lock.pnpm.CyclicPeerContexts.CyclicPredicate;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.DependenciesTreeNode;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.NodeId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.DependenciesGraphNode;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.NodeWithResolvedPeers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of @pnpm/installing.deps-resolver src/finalizePeerContexts.ts (pnpm 11.28.12): the dep paths of the packages
 * with peers derived again once all have settled, where the peers of some form a cycle.
 */
final class FinalizePeerContexts {

    /**
     * {@code PeerContextGraph}: the nodes with resolved peers, and the dep path of every node.
     */
    @Value
    static class PeerContextGraph {
        Map<NodeId, NodeWithResolvedPeers> peerNodes;
        Map<NodeId, NodeId> peersCacheOwnerByNodeId;
        Map<NodeId, DependenciesTreeNode> dependenciesTree;
        Map<NodeId, String> pathsByNodeId;

        NodeId getPeerCacheOwner(NodeId nodeId) {
            NodeId owner = peersCacheOwnerByNodeId.get(nodeId);
            while (owner != null && !owner.equals(nodeId)) {
                nodeId = owner;
                owner = peersCacheOwnerByNodeId.get(nodeId);
            }
            return nodeId;
        }

        @Nullable
        String pkgIdOf(NodeId nodeId) {
            DependenciesTreeNode node = dependenciesTree.get(nodeId);
            return node == null || node.getDepth() == -1 ? null : node.getResolvedPackage().getPkgIdWithPatchHash();
        }

        Map<String, NodeId> resolvedPeersOf(NodeId nodeId) {
            NodeWithResolvedPeers node = peerNodes.get(nodeId);
            return node == null ? Collections.emptyMap() : node.getAllResolvedPeers();
        }

        List<NodeId> sortedPeerNodeIds() {
            List<NodeId> nodeIds = new ArrayList<>(peerNodes.keySet());
            nodeIds.sort(Comparator.comparing(NodeId::toString));
            return nodeIds;
        }
    }

    private final PeerContextGraph graph;
    private final CyclicPredicate<NodeId> isCyclic;
    private final boolean dedupePeers;
    private final int peersSuffixMaxLength;
    private final PnpmRelease release;

    private FinalizePeerContexts(PeerContextGraph graph, CyclicPredicate<NodeId> isCyclic, ResolvePeers.Ctx ctx) {
        this.graph = graph;
        this.isCyclic = isCyclic;
        this.dedupePeers = ctx.dedupePeers;
        this.peersSuffixMaxLength = ctx.peersSuffixMaxLength;
        this.release = ctx.release;
    }

    /**
     * {@code finalizePeerContexts} ({@link PnpmRelease#finalizesCyclicPeerContexts}), asked where it leaves another
     * graph.
     */
    static void finalizePeerContexts(ResolvePeers.Ctx ctx) {
        if (ctx.peerNodes.isEmpty() || !PnpmRelease.maybe(ctx.release::finalizesCyclicPeerContexts)) {
            return;
        }
        PeerContextGraph graph = new PeerContextGraph(ctx.peerNodes, ctx.peersCacheOwnerByNodeId, ctx.dependenciesTree,
                new LinkedHashMap<>(ctx.pathsByNodeId));
        CyclicPredicate<NodeId> isCyclic = CyclicPeerContexts.getCyclicPeerPredicate(graph);
        if (isCyclic == null) {
            return;
        }
        if (!ctx.dedupePeers) {
            CyclicPeerContexts.propagateCyclicPeerContexts(graph, isCyclic);
        }
        Map<String, DependenciesGraphNode> depGraph = new LinkedHashMap<>(ctx.depGraph);
        Map<String, Set<String>> depPathsByPkgId = new LinkedHashMap<>();
        FinalizePeerContexts finalizing = new FinalizePeerContexts(graph, isCyclic, ctx);
        finalizing.rebuildPeerNodes(depGraph, depPathsByPkgId, finalizing.calculateFinalPaths());
        if (graph.getPathsByNodeId().equals(ctx.pathsByNodeId) &&
            contentOf(depGraph, graph.getPathsByNodeId()).equals(contentOf(ctx.depGraph, ctx.pathsByNodeId)) ||
            !ctx.release.finalizesCyclicPeerContexts()) {
            return;
        }
        replace(ctx.depGraph, depGraph);
        replace(ctx.depPathsByPkgId, depPathsByPkgId);
        replace(ctx.pathsByNodeId, graph.getPathsByNodeId());
    }

    private static <K, V> void replace(Map<K, V> map, Map<K, V> with) {
        map.clear();
        map.putAll(with);
    }

    // each dep path's children and peers, as the lock records them
    private static Map<String, List<Object>> contentOf(Map<String, DependenciesGraphNode> depGraph,
                                                       Map<NodeId, String> pathsByNodeId) {
        Map<String, List<Object>> content = new HashMap<>();
        for (Map.Entry<String, DependenciesGraphNode> node : depGraph.entrySet()) {
            Map<String, Object> children = new HashMap<>();
            for (Map.Entry<String, NodeId> child : node.getValue().getChildrenNodeIds().entrySet()) {
                String path = pathsByNodeId.get(child.getValue());
                children.put(child.getKey(), path == null ? child.getValue() : path);
            }
            content.put(node.getKey(), Arrays.asList(children, node.getValue().getTransitivePeerDependencies(),
                    node.getValue().getResolvedPeerNames()));
        }
        return content;
    }

    private void rebuildPeerNodes(Map<String, DependenciesGraphNode> depGraph,
                                  Map<String, Set<String>> depPathsByPkgId, Map<NodeId, String> finalPaths) {
        Map<NodeId, String> pathsByNodeId = graph.getPathsByNodeId();
        for (NodeId nodeId : graph.getPeerNodes().keySet()) {
            depGraph.remove(pathsByNodeId.get(nodeId));
        }
        for (Map.Entry<NodeId, NodeWithResolvedPeers> record : graph.getPeerNodes().entrySet()) {
            String depPath = finalPaths.get(record.getKey());
            pathsByNodeId.put(record.getKey(), depPath);
            ResolvePeers.addToGraph(depGraph, depPathsByPkgId, graph.getDependenciesTree(), record.getValue(), depPath,
                    release);
        }
        for (Map.Entry<NodeId, String> path : pathsByNodeId.entrySet()) {
            String finalPath = finalPaths.get(graph.getPeerCacheOwner(path.getKey()));
            if (finalPath != null) {
                path.setValue(finalPath);
                DependenciesTreeNode node = graph.getDependenciesTree().get(path.getKey());
                DependenciesGraphNode graphNode = depGraph.get(finalPath);
                graphNode.setDepth(Math.min(graphNode.getDepth(), node.getDepth()));
            }
        }
        for (DependenciesGraphNode node : depGraph.values()) {
            depPathsByPkgId.computeIfAbsent(node.getResolvedPackage().getPkgIdWithPatchHash(),
                    id -> new LinkedHashSet<>()).add(node.getDepPath());
        }
    }

    private Map<NodeId, String> calculateFinalPaths() {
        Map<NodeId, String> finalPaths = new HashMap<>();
        for (NodeId nodeId : getPeerFinalizationOrder()) {
            NodeWithResolvedPeers resolvedNode = graph.getPeerNodes().get(nodeId);
            List<DepPath.PeerId> peerIds = new ArrayList<>();
            for (Map.Entry<String, NodeId> peer : resolvedNode.getAllResolvedPeers().entrySet()) {
                peerIds.add(peerIdOf(nodeId, peer.getKey(), graph.getPeerCacheOwner(peer.getValue()), finalPaths));
            }
            finalPaths.put(nodeId, resolvedNode.getResolvedPackage().getPkgIdWithPatchHash() +
                                   DepPath.createPeerDepGraphHash(peerIds, peersSuffixMaxLength, release));
        }
        return finalPaths;
    }

    private DepPath.PeerId peerIdOf(NodeId nodeId, String alias, NodeId peer, Map<NodeId, String> finalPaths) {
        if (peer.isLink()) {
            return DepPath.PeerId.of(alias,
                    ResolvePeers.linkPathToPeerVersion(((String) peer.getId()).substring("link:".length())));
        }
        DependenciesTreeNode node = graph.getDependenciesTree().get(peer);
        if (node != null && (dedupePeers || isCyclic.test(nodeId, alias, peer))) {
            return DepPath.PeerId.of(node.getResolvedPackage().getName(),
                    ResolvePeers.peerVersionOfResolvedPackage(node.getResolvedPackage(), release));
        }
        return DepPath.PeerId.of(finalPaths.getOrDefault(peer, graph.getPathsByNodeId().get(peer)));
    }

    // each node after the peers whose whole paths its own holds
    private List<NodeId> getPeerFinalizationOrder() {
        List<NodeId> order = new ArrayList<>();
        Set<NodeId> visited = new HashSet<>();
        List<NodeId> pending = graph.sortedPeerNodeIds();
        Collections.reverse(pending);
        List<Boolean> expanded = new ArrayList<>(Collections.nCopies(pending.size(), false));
        while (!pending.isEmpty()) {
            NodeId nodeId = pending.remove(pending.size() - 1);
            if (expanded.remove(expanded.size() - 1)) {
                order.add(nodeId);
                continue;
            }
            if (!visited.add(nodeId)) {
                continue;
            }
            pending.add(nodeId);
            expanded.add(true);
            if (!dedupePeers) {
                List<NodeId> targets = getFullPeerPathTargets(nodeId);
                Collections.reverse(targets);
                pending.addAll(targets);
                expanded.addAll(Collections.nCopies(targets.size(), false));
            }
        }
        return order;
    }

    private List<NodeId> getFullPeerPathTargets(NodeId nodeId) {
        List<NodeId> targets = new ArrayList<>();
        for (Map.Entry<String, NodeId> peer : graph.getPeerNodes().get(nodeId).getAllResolvedPeers().entrySet()) {
            NodeId owner = graph.getPeerCacheOwner(peer.getValue());
            if (graph.getPeerNodes().containsKey(owner) && !isCyclic.test(nodeId, peer.getKey(), owner)) {
                targets.add(owner);
            }
        }
        return targets;
    }
}
