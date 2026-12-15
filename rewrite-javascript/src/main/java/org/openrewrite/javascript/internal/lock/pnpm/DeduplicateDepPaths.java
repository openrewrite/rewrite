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
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.DependenciesGraphNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Port of @pnpm/installing.deps-resolver src/deduplicateDepPaths.ts (pnpm 11.28.12), what peer-dependent dedupe is
 * from 11.28.11 on ({@link PnpmRelease#settlesChildVariantsBeforePeerDedupe}).
 */
final class DeduplicateDepPaths {

    private final Map<String, DependenciesGraphNode> depGraph;

    /**
     * {@code UnboundOptionalPeers}: the optional peers a variant leaves unbound because a project rejected their
     * candidate.
     */
    private final Map<String, Set<String>> unboundOptionalPeers;

    private final PnpmRelease release;

    private DeduplicateDepPaths(Map<String, DependenciesGraphNode> depGraph,
                                Map<String, Set<String>> unboundOptionalPeers, PnpmRelease release) {
        this.depGraph = depGraph;
        this.unboundOptionalPeers = new LinkedHashMap<>(unboundOptionalPeers);
        this.release = release;
    }

    static Map<String, String> deduplicateAll(Map<String, DependenciesGraphNode> depGraph,
                                              Map<String, Set<String>> unboundOptionalPeers,
                                              List<Set<String>> duplicates, PnpmRelease release) {
        return new DeduplicateDepPaths(depGraph, unboundOptionalPeers, release).deduplicateAll(duplicates);
    }

    private Map<String, String> deduplicateAll(List<Set<String>> duplicates) {
        Map<String, List<String[]>> incoming = incomingEdges();
        List<Set<String>> remaining = duplicates;
        Map<String, String> merged = new LinkedHashMap<>();
        while (true) {
            Map<String, String> depPathsMap = new LinkedHashMap<>();
            List<Set<String>> remainingDuplicates = deduplicateRound(remaining, depPathsMap);
            if (depPathsMap.isEmpty()) {
                return merged;
            }
            rewriteChildren(depPathsMap, incoming);
            transferUnboundOptionalPeers(depPathsMap);
            for (Map.Entry<String, String> collapsed : merged.entrySet()) {
                String target = depPathsMap.get(collapsed.getValue());
                if (target != null) {
                    collapsed.setValue(target);
                }
            }
            merged.putAll(depPathsMap);
            remaining = remainingDuplicates;
        }
    }

    private List<Set<String>> deduplicateRound(List<Set<String>> duplicates, Map<String, String> depPathsMap) {
        List<Set<String>> remainingDuplicates = deduplicateDepPaths(duplicates, depPathsMap);
        if (!depPathsMap.isEmpty()) {
            return remainingDuplicates;
        }
        collapseCycles(duplicates, depPathsMap);
        List<Set<String>> remaining = new ArrayList<>();
        for (Set<String> group : remainingDuplicates) {
            Set<String> paths = new LinkedHashSet<>(group);
            paths.removeAll(depPathsMap.keySet());
            remaining.add(paths);
        }
        return remaining;
    }

    private static final class CycleComponent {
        final List<Set<String>> groups = new ArrayList<>();
        final Set<Integer> dependencies = new LinkedHashSet<>();
        boolean cyclic;
    }

    private void collapseCycles(List<Set<String>> duplicates, Map<String, String> replacements) {
        List<CycleComponent> components = cycleComponents(duplicates);
        boolean[] changed = new boolean[components.size()];
        for (int index = 0; index < components.size(); index++) {
            CycleComponent component = components.get(index);
            for (int dependency : component.dependencies) {
                changed[index] |= changed[dependency];
            }
            if (changed[index] || !component.cyclic) {
                continue;
            }
            for (Set<String> group : component.groups) {
                String[] pair = compatiblePair(group);
                if (pair != null) {
                    replacements.put(pair[0], pair[1]);
                    changed[index] = true;
                    break;
                }
            }
        }
    }

    private String @Nullable [] compatiblePair(Set<String> group) {
        List<String> paths = sorted(group);
        while (!paths.isEmpty()) {
            String largest = paths.remove(paths.size() - 1);
            for (int i = paths.size() - 1; i >= 0; i--) {
                if (ResolvePeers.hasEveryChildVariant(depGraph, unboundOptionalPeers, largest, paths.get(i),
                        release)) {
                    return new String[]{paths.get(i), largest};
                }
            }
        }
        return null;
    }

    private List<CycleComponent> cycleComponents(List<Set<String>> duplicates) {
        List<Set<String>> groups = new ArrayList<>();
        for (Set<String> group : duplicates) {
            if (group.size() > 1) {
                groups.add(group);
            }
        }
        groups.sort(Comparator.comparing(this::pkgIdOf));
        Map<String, Integer> byId = new LinkedHashMap<>();
        for (int i = 0; i < groups.size(); i++) {
            byId.put(pkgIdOf(groups.get(i)), i);
        }
        List<List<Integer>> adjacency = new ArrayList<>();
        for (Set<String> group : groups) {
            adjacency.add(groupDependencies(group, byId));
        }
        StronglyConnectedComponents analysis = new StronglyConnectedComponents(adjacency);
        List<CycleComponent> components = new ArrayList<>();
        for (int size : analysis.componentSize) {
            CycleComponent component = new CycleComponent();
            component.cyclic = size > 1;
            components.add(component);
        }
        for (int index = 0; index < groups.size(); index++) {
            CycleComponent component = components.get(analysis.componentOf[index]);
            component.groups.add(groups.get(index));
            for (int child : adjacency.get(index)) {
                component.cyclic |= child == index;
                if (analysis.componentOf[child] != analysis.componentOf[index]) {
                    component.dependencies.add(analysis.componentOf[child]);
                }
            }
        }
        return components;
    }

    private String pkgIdOf(Set<String> group) {
        return depGraph.get(group.iterator().next()).getResolvedPackage().getPkgIdWithPatchHash();
    }

    private List<Integer> groupDependencies(Set<String> group, Map<String, Integer> byId) {
        Set<Integer> dependencies = new TreeSet<>();
        for (String variant : group) {
            for (String child : depGraph.get(variant).getChildren().values()) {
                DependenciesGraphNode node = depGraph.get(child);
                Integer index = node == null ? null : byId.get(node.getResolvedPackage().getPkgIdWithPatchHash());
                if (index != null) {
                    dependencies.add(index);
                }
            }
        }
        return new ArrayList<>(dependencies);
    }

    private void transferUnboundOptionalPeers(Map<String, String> depPathsMap) {
        if (unboundOptionalPeers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> collapsed : depPathsMap.entrySet()) {
            Set<String> names = unboundOptionalPeers.get(collapsed.getKey());
            if (names != null) {
                Set<String> all = new LinkedHashSet<>(unboundOptionalPeers.getOrDefault(collapsed.getValue(),
                        Collections.emptySet()));
                all.addAll(names);
                unboundOptionalPeers.put(collapsed.getValue(), all);
            }
        }
    }

    // each child's {parent dep path, alias}
    private Map<String, List<String[]>> incomingEdges() {
        Map<String, List<String[]>> incoming = new LinkedHashMap<>();
        for (Map.Entry<String, DependenciesGraphNode> node : depGraph.entrySet()) {
            for (Map.Entry<String, String> child : node.getValue().getChildren().entrySet()) {
                incoming.computeIfAbsent(child.getValue(), k -> new ArrayList<>())
                        .add(new String[]{node.getKey(), child.getKey()});
            }
        }
        return incoming;
    }

    private void rewriteChildren(Map<String, String> depPathsMap, Map<String, List<String[]>> incoming) {
        for (Map.Entry<String, String> collapsed : depPathsMap.entrySet()) {
            List<String[]> edges = incoming.remove(collapsed.getKey());
            if (edges == null) {
                continue;
            }
            for (String[] edge : edges) {
                depGraph.get(edge[0]).getChildren().put(edge[1], collapsed.getValue());
            }
            incoming.computeIfAbsent(collapsed.getValue(), k -> new ArrayList<>()).addAll(edges);
        }
    }

    private List<Set<String>> deduplicateDepPaths(List<Set<String>> duplicates, Map<String, String> depPathsMap) {
        List<Set<String>> remainingDuplicates = new ArrayList<>();
        for (Set<String> depPaths : duplicates) {
            Set<String> survivingDepPaths = collapseCompatibleDepPaths(depPaths, depPathsMap);
            if (survivingDepPaths.size() > 1) {
                remainingDuplicates.add(survivingDepPaths);
            }
        }
        return remainingDuplicates;
    }

    private List<String> sorted(Collection<String> depPaths) {
        List<String> sorted = new ArrayList<>(depPaths);
        sorted.sort(Comparator.comparingInt((String depPath) -> ResolvePeers.nodeDepsCount(depGraph.get(depPath)))
                .thenComparing(Comparator.naturalOrder()));
        return sorted;
    }

    private Set<String> collapseCompatibleDepPaths(Set<String> depPaths, Map<String, String> depPathsMap) {
        Set<String> survivingDepPaths = new LinkedHashSet<>(depPaths);
        List<String> currentDepPaths = sorted(depPaths);
        while (!currentDepPaths.isEmpty()) {
            String depPath1 = currentDepPaths.remove(currentDepPaths.size() - 1);
            List<String> nextDepPaths = new ArrayList<>();
            while (!currentDepPaths.isEmpty()) {
                String depPath2 = currentDepPaths.remove(currentDepPaths.size() - 1);
                if (depGraph.get(depPath1).getChildren().entrySet().containsAll(
                        depGraph.get(depPath2).getChildren().entrySet()) &&
                    ResolvePeers.hasEveryChildVariant(depGraph, unboundOptionalPeers, depPath1, depPath2, release)) {
                    depPathsMap.put(depPath2, depPath1);
                    survivingDepPaths.remove(depPath2);
                } else {
                    nextDepPaths.add(depPath2);
                }
            }
            currentDepPaths = sorted(nextDepPaths);
        }
        return survivingDepPaths;
    }

    /**
     * graph-sequencer's {@code computeStronglyConnectedComponents}: an iterative Tarjan walk, whose component
     * indices increase from dependencies to dependents.
     */
    private static final class StronglyConnectedComponents {
        private static final int NONE = -1;

        final int[] componentOf;
        final List<Integer> componentSize = new ArrayList<>();
        private final List<List<Integer>> adjacency;
        private final int[] discovery;
        private final int[] lowLink;
        private final boolean[] onStack;
        private final List<Integer> stack = new ArrayList<>();
        private final List<int[]> frames = new ArrayList<>();
        private int nextDiscovery;

        StronglyConnectedComponents(List<List<Integer>> adjacency) {
            this.adjacency = adjacency;
            this.componentOf = new int[adjacency.size()];
            this.discovery = new int[adjacency.size()];
            this.lowLink = new int[adjacency.size()];
            this.onStack = new boolean[adjacency.size()];
            Arrays.fill(discovery, NONE);
            for (int root = 0; root < adjacency.size(); root++) {
                if (discovery[root] == NONE) {
                    discoverNode(root);
                    walkFrames();
                }
            }
        }

        private void discoverNode(int node) {
            discovery[node] = nextDiscovery;
            lowLink[node] = nextDiscovery;
            nextDiscovery++;
            stack.add(node);
            onStack[node] = true;
            frames.add(new int[]{node, 0});
        }

        private void walkFrames() {
            while (!frames.isEmpty()) {
                int[] frame = frames.get(frames.size() - 1);
                int node = frame[0];
                int edgeIndex = frame[1]++;
                if (edgeIndex >= adjacency.get(node).size()) {
                    finishNode(node);
                    continue;
                }
                int to = adjacency.get(node).get(edgeIndex);
                if (discovery[to] == NONE) {
                    discoverNode(to);
                } else if (onStack[to]) {
                    lowLink[node] = Math.min(lowLink[node], discovery[to]);
                }
            }
        }

        private void finishNode(int node) {
            frames.remove(frames.size() - 1);
            if (!frames.isEmpty()) {
                int parent = frames.get(frames.size() - 1)[0];
                lowLink[parent] = Math.min(lowLink[parent], lowLink[node]);
            }
            if (lowLink[node] != discovery[node]) {
                return;
            }
            int size = 0;
            int member;
            do {
                member = stack.remove(stack.size() - 1);
                onStack[member] = false;
                componentOf[member] = componentSize.size();
                size++;
            } while (member != node);
            componentSize.add(size);
        }
    }
}
