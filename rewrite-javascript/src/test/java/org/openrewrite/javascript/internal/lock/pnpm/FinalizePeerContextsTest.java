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
import org.junit.jupiter.api.Test;
import org.openrewrite.javascript.internal.lock.pnpm.FinalizePeerContexts.PeerContextGraph;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.DependenciesTreeNode;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.NodeId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedPackage;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.NodeWithResolvedPeers;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * installing/deps-resolver/test/finalizePeerContexts.test.ts and cyclicPeerContexts.test.ts of pnpm 11.28.12.
 */
class FinalizePeerContextsTest {

    private int lookups;

    private final Map<NodeId, NodeWithResolvedPeers> peerNodes = new LinkedHashMap<NodeId, NodeWithResolvedPeers>() {
        @Override
        public @Nullable NodeWithResolvedPeers get(Object key) {
            lookups++;
            return super.get(key);
        }
    };
    private final Map<NodeId, DependenciesTreeNode> tree = new LinkedHashMap<>();
    private final Map<NodeId, String> pathsByNodeId = new LinkedHashMap<>();

    private void occurrence(String name, String nodeId, String... peers) {
        ResolvedPackage pkg = new ResolvedPackage("", name, "1.0.0");
        pkg.setPkgIdWithPatchHash(name + "@1.0.0");
        pkg.setPeerDependencies(new LinkedHashMap<>());
        DependenciesTreeNode node = new DependenciesTreeNode(pkg, 0);
        node.setChildren(new LinkedHashMap<>());
        node.setInstallable(true);
        Map<String, NodeId> resolvedPeers = new LinkedHashMap<>();
        for (int i = 0; i < peers.length; i += 2) {
            resolvedPeers.put(peers[i], NodeId.of(peers[i + 1]));
        }
        tree.put(NodeId.of(nodeId), node);
        pathsByNodeId.put(NodeId.of(nodeId), name + "@1.0.0");
        peerNodes.put(NodeId.of(nodeId), new NodeWithResolvedPeers(node, new LinkedHashMap<>(), false, resolvedPeers,
          resolvedPeers, new LinkedHashMap<>(), Collections.emptyList()));
    }

    private void propagateAllBut(String alias) {
        CyclicPeerContexts.propagateCyclicPeerContexts(
          new PeerContextGraph(peerNodes, new LinkedHashMap<>(), tree, pathsByNodeId),
          (nodeId, peer, peerId) -> !alias.equals(peer));
    }

    private Map<String, NodeId> peersOf(String nodeId) {
        return peerNodes.get(NodeId.of(nodeId)).getAllResolvedPeers();
    }

    @Test
    void aLongPeerChainEndingInACycleIsFinalizedWithoutTheCallStack() {
        // given
        int count = 10_000;
        for (int i = 0; i < count; i++) {
            int peer = Math.min(i + 1, count - 1);
            occurrence("provider" + i, "" + i, "provider" + peer, "" + peer);
        }
        ResolvePeers.Ctx ctx = new ResolvePeers.Ctx(Collections.emptySet(), new LinkedHashMap<>(), tree,
          new LinkedHashMap<>(), pathsByNodeId, new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>(),
          new ResolvePeers.PeerDependencyIssues(), new LinkedHashSet<>(), false, 1, new ArrayDeque<>(),
          new ArrayList<>(), new ArrayList<>(), new int[]{0}, PnpmRelease.of("11.28.12"), null,
          Collections.emptyList());
        ctx.peerNodes.putAll(peerNodes);

        // when
        FinalizePeerContexts.finalizePeerContexts(ctx);

        // then
        assertThat(ctx.depGraph).hasSize(count);
        assertThat(ctx.pathsByNodeId.get(NodeId.of("0"))).matches("provider0@1\\.0\\.0\\([a-f0-9]{32}\\)");
        assertThat(ctx.depGraph.get(ctx.pathsByNodeId.get(NodeId.of("0"))).getChildrenNodeIds())
          .containsEntry("provider1", NodeId.of("1"));
        assertThat(ctx.depGraph.get(ctx.pathsByNodeId.get(NodeId.of("9999"))).getChildrenNodeIds())
          .containsEntry("provider9999", NodeId.of("9999"));
    }

    @Test
    void eachOccurrenceOfACycleTakesTheContextItIsBoundTo() {
        // given
        occurrence("external", "external");
        occurrence("other", "other");
        occurrence("source", "source0", "target", "target0");
        occurrence("source", "source1", "target", "target1");
        occurrence("target", "target0", "source", "source0", "external", "external");
        occurrence("target", "target1", "source", "source1", "external", "other");
        Map<String, NodeId> first = peersOf("source0");

        // when
        propagateAllBut("external");

        // then
        assertThat(peersOf("source0")).containsEntry("external", NodeId.of("external"));
        assertThat(peersOf("source1")).containsEntry("external", NodeId.of("other"));
        assertThat(first).doesNotContainKey("external");
    }

    @Test
    void equivalentOccurrencesOfACycleAreComparedOnce() {
        // when
        int small = lookupsOfEquivalentCycles(40);
        int large = lookupsOfEquivalentCycles(80);

        // then
        assertThat(large).isLessThan(small * 3);
        assertThat(peersOf("source0")).doesNotContainKey("external");
    }

    private int lookupsOfEquivalentCycles(int count) {
        peerNodes.clear();
        tree.clear();
        pathsByNodeId.clear();
        occurrence("external", "external");
        for (int i = 0; i < count; i++) {
            occurrence("source", "source" + i, "target", "target" + i);
            occurrence("target", "target" + i, "source", "source" + i, "external", "external");
        }
        lookups = 0;
        propagateAllBut("external");
        return lookups;
    }
}
