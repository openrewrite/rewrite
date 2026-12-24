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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedPackage;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.DependenciesGraphNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Port of pnpm 11.28.13's installing/deps-resolver/test/deduplicateCycles.test.ts and
 * deduplicateUnboundOptionalPeers.test.ts.
 */
class DeduplicateDepPathsTest {

    private static final PnpmRelease RELEASE = PnpmRelease.of("11.28.13");

    private final Map<String, DependenciesGraphNode> depGraph = new LinkedHashMap<>();
    private final List<Set<String>> groups = new ArrayList<>();

    private String node(String depPath, Map<String, String> children, String... resolvedPeerNames) {
        String pkgId = depPath.replaceAll("[(#].*$", "");
        ResolvedPackage pkg = new ResolvedPackage(pkgId, pkgId.substring(0, pkgId.indexOf('@')), "1.0.0");
        pkg.setPkgIdWithPatchHash(pkgId);
        DependenciesGraphNode node = new DependenciesGraphNode(depPath, pkg);
        node.getChildren().putAll(children);
        node.getResolvedPeerNames().addAll(Arrays.asList(resolvedPeerNames));
        depGraph.put(depPath, node);
        return depPath;
    }

    private static Map<String, String> children(String... aliasesAndDepPaths) {
        Map<String, String> children = new LinkedHashMap<>();
        for (int i = 0; i < aliasesAndDepPaths.length; i += 2) {
            children.put(aliasesAndDepPaths[i], aliasesAndDepPaths[i + 1]);
        }
        return children;
    }

    private static Set<String> group(String... depPaths) {
        return new LinkedHashSet<>(Arrays.asList(depPaths));
    }

    private void cycleGraph(int size, int count, int... peerVersions) {
        for (int index = 0; index < size * count; index++) {
            String name = "node-" + index;
            String child = "node-" + (index / size * size + (index + 1) % size);
            Set<String> group = new LinkedHashSet<>();
            group.add(node(name + "@1.0.0", children(child, child + "@1.0.0")));
            for (int peerVersion : peerVersions) {
                String peer = "peer@" + peerVersion + ".0.0";
                group.add(node(name + "@1.0.0(" + peer + ")",
                  children(child, child + "@1.0.0(" + peer + ")", "peer", peer), "peer"));
            }
            groups.add(group);
        }
        for (int peerVersion : peerVersions) {
            node("peer@" + peerVersion + ".0.0", children());
        }
        for (int index = 0; index < 2000; index++) {
            node("unrelated-" + index + "@1.0.0", children("leaf", "leaf@1.0.0"));
        }
    }

    @ParameterizedTest
    @CsvSource({"2, false, 1", "2, true, 1", "128, false, 1", "2, false, 128"})
    void theVariantsOfACycleCollapseTogether(int size, boolean reverse, int count) {
        // given
        cycleGraph(size, count, 1);
        if (reverse) {
            Collections.reverse(groups);
        }

        // when
        Map<String, String> replacements = DeduplicateDepPaths.deduplicateAll(depGraph, Collections.emptyMap(),
          groups, RELEASE);

        // then
        for (int index = 0; index < size * count; index++) {
            assertThat(replacements).containsEntry("node-" + index + "@1.0.0",
              "node-" + index + "@1.0.0(peer@1.0.0)");
        }
        assertThat(depGraph.get("unrelated-0@1.0.0").getChildren()).containsEntry("leaf", "leaf@1.0.0");
    }

    @Test
    void aParentOfACycleWaitsForTheCyclicVariantsToSettle() {
        // given
        cycleGraph(2, 1, 1, 2);
        groups.add(0, group(
          node("ancestor@1.0.0", children("child", "node-0@1.0.0")),
          node("ancestor@1.0.0(peer@1.0.0)", children("child", "node-0@1.0.0(peer@1.0.0)"), "peer")));

        // when
        Map<String, String> replacements = DeduplicateDepPaths.deduplicateAll(depGraph, Collections.emptyMap(),
          groups, RELEASE);

        // then
        String parent = replacements.getOrDefault("ancestor@1.0.0", "ancestor@1.0.0");
        assertThat(replacements).containsEntry("node-0@1.0.0", "node-0@1.0.0(peer@2.0.0)");
        assertThat(depGraph.get(parent).getChildren()).containsEntry("child", "node-0@1.0.0(peer@2.0.0)");
    }

    private Map<String, String> deduplicateOverAVariantThatLeavesAPeerUnbound(PnpmRelease release) {
        node("p@1.0.0", children());
        node("q@1.0.0", children());
        node("e@1.0.0", children());
        String x0 = node("x@1.0.0", children());
        String x1 = node("x@1.0.0(q@1.0.0)", children("q", "q@1.0.0"), "q");
        String unbound = node("a@1.0.0", children("x", x0));
        String extra = node("a@1.0.0#extra", children("x", x0, "e", "e@1.0.0"));
        String bound = node("a@1.0.0(p@1.0.0)", children("x", x1, "e", "e@1.0.0", "p", "p@1.0.0"), "p");
        return DeduplicateDepPaths.deduplicateAll(depGraph,
          Collections.singletonMap(unbound, Collections.singleton("p")),
          Arrays.asList(group(unbound, extra, bound), group(x0, x1)), release);
    }

    @Test
    void aVariantThatAbsorbsOneLeavingAPeerUnboundDoesNotCollapseIntoOneThatResolvesIt() {
        // when
        Map<String, String> replacements = deduplicateOverAVariantThatLeavesAPeerUnbound(RELEASE);

        // then
        assertThat(replacements).containsEntry("a@1.0.0", "a@1.0.0#extra").doesNotContainKey("a@1.0.0#extra");
    }

    @Test
    void aVariantThatLeavesAPeerUnboundCollapsesIntoOneThatResolvesItBefore112812() {
        // when
        Map<String, String> replacements =
          deduplicateOverAVariantThatLeavesAPeerUnbound(PnpmRelease.of("11.28.11"));

        // then
        assertThat(replacements).containsEntry("a@1.0.0#extra", "a@1.0.0(p@1.0.0)")
          .containsEntry("a@1.0.0", "a@1.0.0(p@1.0.0)");
    }
}
