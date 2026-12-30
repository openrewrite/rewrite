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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.DependenciesTreeNode;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.NodeId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PeerDependency;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedPackage;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.PeerDependencyIssues;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.ProjectToResolve;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.entry;

/**
 * Port of pnpm 11.2.2's installing/deps-resolver/test/resolvePeers.ts, dedupeDepPaths.test.ts and
 * linkPathToPeerVersion.test.ts.
 */
class ResolvePeersTest {

    private final Map<NodeId, DependenciesTreeNode> tree = new LinkedHashMap<>();
    private final List<ProjectToResolve> projects = new ArrayList<>();

    private static ResolvedPackage pkg(String name, String version, String pkgIdWithPatchHash, String... peers) {
        ResolvedPackage pkg = new ResolvedPackage("", name, version);
        pkg.setPkgIdWithPatchHash(pkgIdWithPatchHash);
        Map<String, PeerDependency> peerDependencies = new LinkedHashMap<>();
        for (int i = 0; i < peers.length; i += 2) {
            boolean optional = peers[i].endsWith("?");
            PeerDependency peer = new PeerDependency(peers[i + 1]);
            if (optional) {
                peer.setOptional(true);
            }
            peerDependencies.put(optional ? peers[i].substring(0, peers[i].length() - 1) : peers[i], peer);
        }
        pkg.setPeerDependencies(peerDependencies);
        return pkg;
    }

    private void node(String nodeId, ResolvedPackage pkg, int depth, String... children) {
        DependenciesTreeNode node = new DependenciesTreeNode(pkg, depth);
        Map<String, NodeId> childNodeIds = new LinkedHashMap<>();
        for (int i = 0; i < children.length; i += 2) {
            childNodeIds.put(children[i], NodeId.of(children[i + 1]));
        }
        node.setChildren(childNodeIds);
        node.setInstallable(true);
        tree.put(NodeId.of(nodeId), node);
    }

    private void project(String id, String... directNodeIdsByAlias) {
        Map<String, NodeId> direct = new LinkedHashMap<>();
        for (int i = 0; i < directNodeIdsByAlias.length; i += 2) {
            direct.put(directNodeIdsByAlias[i], NodeId.of(directNodeIdsByAlias[i + 1]));
        }
        projects.add(new ProjectToResolve(id, "", direct, Collections.emptyList()));
    }

    private ResolvePeers.Result resolvePeers(boolean dedupePeers, String... allPeerDepNames) {
        Set<String> names = new LinkedHashSet<>(Arrays.asList(allPeerDepNames));
        return ResolvePeers.resolvePeers(names, projects, tree, false, false, dedupePeers, false, 1000, "",
          new LinkedHashMap<>(), new LinkedHashSet<>());
    }

    private void cyclicDependencies() {
        ResolvedPackage foo = pkg("foo", "1.0.0", "foo/1.0.0", "qar", "1.0.0", "zoo", "1.0.0");
        ResolvedPackage bar = pkg("bar", "1.0.0", "bar/1.0.0", "foo", "1.0.0", "zoo", "1.0.0");
        project("", "foo", ">foo/1.0.0>");
        node(">foo/1.0.0>", foo, 0, "bar", ">foo/1.0.0>bar/1.0.0>");
        node(">foo/1.0.0>bar/1.0.0>", bar, 1, "qar", ">foo/1.0.0>bar/1.0.0>qar/1.0.0>");
        node(">foo/1.0.0>bar/1.0.0>qar/1.0.0>", pkg("qar", "1.0.0", "qar/1.0.0", "foo", "1.0.0", "bar", "1.0.0"), 2,
          "zoo", ">foo/1.0.0>bar/1.0.0>qar/1.0.0>zoo/1.0.0>");
        node(">foo/1.0.0>bar/1.0.0>qar/1.0.0>zoo/1.0.0>", pkg("zoo", "1.0.0", "zoo/1.0.0", "qar", "1.0.0"), 3,
          "foo", ">foo/1.0.0>bar/1.0.0>qar/1.0.0>zoo/1.0.0>foo/1.0.0>",
          "bar", ">foo/1.0.0>bar/1.0.0>qar/1.0.0>zoo/1.0.0>bar/1.0.0>");
        node(">foo/1.0.0>bar/1.0.0>qar/1.0.0>zoo/1.0.0>foo/1.0.0>", foo, 4);
        node(">foo/1.0.0>bar/1.0.0>qar/1.0.0>zoo/1.0.0>bar/1.0.0>", bar, 4);
    }

    @Test
    void resolvePeerDependenciesOfCyclicDependencies() {
        cyclicDependencies();

        assertThat(resolvePeers(false, "foo", "bar", "qar", "zoo").getDependenciesGraph().keySet()).containsExactly(
          "foo/1.0.0",
          "bar/1.0.0(foo/1.0.0)",
          "qar/1.0.0(bar/1.0.0(foo/1.0.0))(foo/1.0.0)",
          "zoo/1.0.0(qar/1.0.0(bar/1.0.0(foo/1.0.0))(foo/1.0.0))",
          "foo/1.0.0(qar/1.0.0(bar/1.0.0(foo/1.0.0))(foo/1.0.0))" +
          "(zoo/1.0.0(qar/1.0.0(bar/1.0.0(foo/1.0.0))(foo/1.0.0)))",
          "bar/1.0.0(foo/1.0.0)(zoo/1.0.0(qar/1.0.0(bar/1.0.0(foo/1.0.0))(foo/1.0.0)))");
    }

    /**
     * resolvePeers.ts of 11.28.12 (pnpm/pnpm#18048).
     */
    @Test
    void theDepPathOfACyclicPeerNamesThePeersOfItsCycleFrom112812() {
        cyclicDependencies();

        Map<String, ResolvePeers.DependenciesGraphNode> graph = ResolvePeers.resolvePeers(
          new LinkedHashSet<>(Arrays.asList("foo", "bar", "qar", "zoo")), projects, tree, false, false, false, false,
          1000, "", new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of("11.28.12")).getDependenciesGraph();

        assertThat(graph.keySet()).containsExactlyInAnyOrder("bar/1.0.0(foo@1.0.0)",
          "bar/1.0.0(foo@1.0.0)(zoo@1.0.0)", "foo/1.0.0", "foo/1.0.0(qar@1.0.0)(zoo@1.0.0)",
          "qar/1.0.0(bar@1.0.0)(foo@1.0.0)", "zoo/1.0.0(qar@1.0.0)");
        assertThat(graph.get("zoo/1.0.0(qar@1.0.0)").getChildren()).containsOnly(
          entry("foo", "foo/1.0.0(qar@1.0.0)(zoo@1.0.0)"), entry("bar", "bar/1.0.0(foo@1.0.0)(zoo@1.0.0)"),
          entry("qar", "qar/1.0.0(bar@1.0.0)(foo@1.0.0)"));
    }

    @Test
    void aPackageWhosePeersResolveInOnlyOneOccurrenceIsResolvedThere() {
        ResolvedPackage foo = pkg("foo", "1.0.0", "foo/1.0.0", "qar", "1.0.0");
        ResolvedPackage bar = pkg("bar", "1.0.0", "bar/1.0.0");
        ResolvedPackage zoo = pkg("zoo", "1.0.0", "zoo/1.0.0");
        project("", "zoo", ">zoo/1.0.0>", "bar", ">bar/1.0.0>");
        node(">zoo/1.0.0>", zoo, 0, "foo", ">zoo/1.0.0>foo/1.0.0>");
        node(">zoo/1.0.0>foo/1.0.0>", foo, 1);
        node(">bar/1.0.0>", bar, 0, "zoo", ">bar/1.0.0>zoo/1.0.0>", "qar", ">bar/1.0.0>qar/1.0.0>");
        node(">bar/1.0.0>zoo/1.0.0>", zoo, 1, "foo", ">bar/1.0.0>zoo/1.0.0>foo/1.0.0>");
        node(">bar/1.0.0>zoo/1.0.0>foo/1.0.0>", foo, 2);
        node(">bar/1.0.0>qar/1.0.0>", pkg("qar", "1.0.0", "qar/1.0.0"), 1);

        List<String> depPaths = new ArrayList<>(resolvePeers(false, "foo", "bar", "qar", "zoo").getDependenciesGraph()
          .keySet());
        Collections.sort(depPaths);
        assertThat(depPaths).containsExactly("bar/1.0.0", "foo/1.0.0", "foo/1.0.0(qar/1.0.0)", "qar/1.0.0",
          "zoo/1.0.0", "zoo/1.0.0(qar/1.0.0)");
    }

    private Map<String, PeerDependencyIssues> peerDependencyIssues() {
        ResolvedPackage foo = pkg("foo", "1.0.0", "foo/1.0.0", "peer", "1");
        ResolvedPackage fooWithOptionalPeer = pkg("foo", "2.0.0", "foo/2.0.0", "peer?", "1");
        ResolvedPackage bar = pkg("bar", "1.0.0", "bar/1.0.0", "peer", "2");
        ResolvedPackage barWithOptionalPeer = pkg("bar", "2.0.0", "bar/2.0.0", "peer?", "2");
        ResolvedPackage qar = pkg("qar", "1.0.0", "qar/1.0.0", "peer", "^2.2.0");
        project("project1", "foo", ">project1>foo/1.0.0>");
        project("project2", "bar", ">project2>bar/1.0.0>");
        project("project3", "foo", ">project3>foo/1.0.0>", "bar", ">project3>bar/1.0.0>");
        project("project4", "bar", ">project4>bar/1.0.0>", "qar", ">project4>qar/1.0.0>");
        project("project5", "foo", ">project5>foo/1.0.0>", "bar", ">project5>bar/2.0.0>");
        project("project6", "foo", ">project6>foo/2.0.0>", "bar", ">project6>bar/2.0.0>");
        node(">project1>foo/1.0.0>", foo, 0);
        node(">project2>bar/1.0.0>", bar, 0);
        node(">project3>foo/1.0.0>", foo, 0);
        node(">project3>bar/1.0.0>", bar, 0);
        node(">project4>bar/1.0.0>", bar, 0);
        node(">project4>qar/1.0.0>", qar, 0);
        node(">project5>foo/1.0.0>", foo, 0);
        node(">project5>bar/2.0.0>", barWithOptionalPeer, 0);
        node(">project6>foo/2.0.0>", fooWithOptionalPeer, 0);
        node(">project6>bar/2.0.0>", barWithOptionalPeer, 0);
        return resolvePeers(false).getPeerDependencyIssuesByProjects();
    }

    @Test
    void findsPeerDependencyConflicts() {
        assertThat(peerDependencyIssues().get("project3").getConflicts()).containsExactly("peer");
    }

    @Test
    void findsConflictsWhenThePeerIsAnOptionalPeerOfOneDependency() {
        assertThat(peerDependencyIssues().get("project5").getConflicts()).containsExactly("peer");
    }

    @Test
    void ignoresConflictsBetweenMissingOptionalPeers() {
        assertThat(peerDependencyIssues().get("project6").getConflicts()).isEmpty();
    }

    @Test
    void picksTheSingleWantedPeerRange() {
        Map<String, PeerDependencyIssues> issues = peerDependencyIssues();
        assertThat(issues.get("project1").getIntersections()).containsExactly(entry("peer", "1"));
        assertThat(issues.get("project2").getIntersections()).containsExactly(entry("peer", "2"));
    }

    @Test
    void intersectsTwoCompatibleRanges() {
        assertThat(peerDependencyIssues().get("project4").getIntersections())
          .containsExactly(entry("peer", ">=2.2.0 <3.0.0-0"));
    }

    private Map<String, PeerDependencyIssues> unmetPeerDependencyIssues() {
        project("project1", "foo", ">project1>foo/1.0.0>", "peer1", ">project1>peer1/1.0.0-rc.0>", "peer2",
          ">project1>peer2/1.1.0-rc.0>");
        node(">project1>foo/1.0.0>", pkg("foo", "1.0.0", "foo/1.0.0", "peer1", "*", "peer2", ">=1"), 0);
        node(">project1>peer1/1.0.0-rc.0>", pkg("peer1", "1.0.0-rc.0", "peer/1.0.0-rc.0"), 0);
        node(">project1>peer2/1.1.0-rc.0>", pkg("peer2", "1.1.0-rc.0", "peer/1.1.0-rc.0"), 0);
        return resolvePeers(false).getPeerDependencyIssuesByProjects();
    }

    @Test
    void noBadPeerForAPrereleaseUnderStar() {
        PeerDependencyIssues issues = unmetPeerDependencyIssues().get("project1");
        assertThat(issues == null || !issues.getBad().containsKey("peer1")).isTrue();
    }

    @Test
    void noBadPeerForAPrereleaseThatSatisfiesTheRange() {
        PeerDependencyIssues issues = unmetPeerDependencyIssues().get("project1");
        assertThat(issues == null || !issues.getBad().containsKey("peer2")).isTrue();
    }

    @Test
    void reportsWhereABadPeerIsResolvedFrom() {
        project("project", "foo", ">project>foo/1.0.0>");
        node(">project>foo/1.0.0>", pkg("foo", "1.0.0", "foo/1.0.0"), 0, "dep", ">project>foo/1.0.0>dep/1.0.0>",
          "bar", ">project>foo/1.0.0>bar/1.0.0>");
        node(">project>foo/1.0.0>dep/1.0.0>", pkg("dep", "1.0.0", "dep/1.0.0"), 1);
        node(">project>foo/1.0.0>bar/1.0.0>", pkg("bar", "1.0.0", "bar/1.0.0", "dep", "10"), 1);
        assertThat(resolvePeers(false, "dep").getPeerDependencyIssuesByProjects().get("project").getBad().get("dep")
          .get(0).getResolvedFrom()).containsExactly(new ResolvePeers.ParentPackage("foo", "1.0.0"));
    }

    @Test
    void resolvePeerDependenciesWithNpmAliases() {
        ResolvedPackage foo = pkg("foo", "1.0.0", "foo/1.0.0", "bar", "1.0.0");
        ResolvedPackage fooAlias = pkg("foo", "2.0.0", "foo/2.0.0", "bar", "2.0.0");
        ResolvedPackage bar = pkg("bar", "1.0.0", "bar/1.0.0");
        ResolvedPackage barAlias = pkg("bar", "2.0.0", "bar/2.0.0");
        project("", "foo", ">foo/1.0.0>", "bar", ">bar/1.0.0>", "foo-next", ">foo/2.0.0>", "bar-next",
          ">bar/2.0.0>");
        node(">foo/1.0.0>", foo, 0, "bar", ">foo/1.0.0>bar/1.0.0>");
        node(">foo/1.0.0>bar/1.0.0>", bar, 1);
        node(">foo/2.0.0>", fooAlias, 0, "bar", ">foo/2.0.0>bar/2.0.0>");
        node(">foo/2.0.0>bar/2.0.0>", barAlias, 1);
        node(">bar/1.0.0>", bar, 0);
        node(">bar/2.0.0>", barAlias, 0);

        List<String> depPaths = new ArrayList<>(resolvePeers(false, "bar").getDependenciesGraph().keySet());
        Collections.sort(depPaths);
        assertThat(depPaths).containsExactly("bar/1.0.0", "bar/2.0.0", "foo/1.0.0(bar/1.0.0)", "foo/2.0.0(bar/2.0.0)");
    }

    @Test
    void dedupePeersUsesVersionOnlySuffixesWithoutNestedDepPaths() {
        project("", "react", ">react/18.0.0>", "@emotion/react", ">@emotion/react/11.0.0>", "@emotion/styled",
          ">@emotion/styled/11.0.0>");
        node(">react/18.0.0>", pkg("react", "18.0.0", "react/18.0.0"), 0);
        node(">@emotion/react/11.0.0>", pkg("@emotion/react", "11.0.0", "@emotion/react/11.0.0", "react", ">=16"), 0);
        node(">@emotion/styled/11.0.0>", pkg("@emotion/styled", "11.0.0", "@emotion/styled/11.0.0", "react", ">=16",
          "@emotion/react", ">=11"), 0);

        List<String> depPaths = new ArrayList<>(resolvePeers(true, "react", "@emotion/react", "@emotion/styled")
          .getDependenciesGraph().keySet());
        Collections.sort(depPaths);
        assertThat(depPaths).containsExactly("@emotion/react/11.0.0(react@18.0.0)",
          "@emotion/styled/11.0.0(@emotion/react@11.0.0)(react@18.0.0)", "react/18.0.0");
    }

    @Test
    void dedupePeersGivesTransitivePeersVersionOnlySuffixes() {
        project("", "a", ">a/1.0.0>", "c", ">c/1.0.0>");
        node(">a/1.0.0>", pkg("a", "1.0.0", "a/1.0.0"), 0, "b", ">a/1.0.0>b/1.0.0>");
        node(">a/1.0.0>b/1.0.0>", pkg("b", "1.0.0", "b/1.0.0", "c", "1.0.0"), 1);
        node(">c/1.0.0>", pkg("c", "1.0.0", "c/1.0.0"), 0);

        List<String> depPaths = new ArrayList<>(resolvePeers(true, "c").getDependenciesGraph().keySet());
        Collections.sort(depPaths);
        assertThat(depPaths).containsExactly("a/1.0.0(c@1.0.0)", "b/1.0.0(c@1.0.0)", "c/1.0.0");
    }

    @Test
    void dedupePeersKeepsAnInstancePerPeerVersionAcrossProjects() {
        ResolvedPackage plugin = pkg("plugin", "1.0.0", "plugin/1.0.0", "react", ">=16");
        project("project-a", "react", ">project-a>react/17.0.0>", "plugin", ">project-a>plugin/1.0.0>");
        project("project-b", "react", ">project-b>react/18.0.0>", "plugin", ">project-b>plugin/1.0.0>");
        node(">project-a>react/17.0.0>", pkg("react", "17.0.0", "react/17.0.0"), 0);
        node(">project-a>plugin/1.0.0>", plugin, 0);
        node(">project-b>react/18.0.0>", pkg("react", "18.0.0", "react/18.0.0"), 0);
        node(">project-b>plugin/1.0.0>", plugin, 0);

        ResolvePeers.Result result = resolvePeers(true, "react");
        List<String> depPaths = new ArrayList<>(result.getDependenciesGraph().keySet());
        Collections.sort(depPaths);
        assertThat(depPaths).containsExactly("plugin/1.0.0(react@17.0.0)", "plugin/1.0.0(react@18.0.0)",
          "react/17.0.0", "react/18.0.0");
        assertThat(result.getDependenciesByProjectId().get("project-a").get("plugin"))
          .isEqualTo("plugin/1.0.0(react@17.0.0)");
        assertThat(result.getDependenciesByProjectId().get("project-b").get("plugin"))
          .isEqualTo("plugin/1.0.0(react@18.0.0)");
    }

    @Test
    void packagesAreNotDeduplicatedWhenVersionsDoNotMatch() {
        ResolvedPackage foo = pkg("foo", "1.0.0", "foo/1.0.0", "bar", "1.0.0 || 2.0.0", "baz?", "1.0.0 || 2.0.0");
        project("project1", "foo", ">project1>foo/1.0.0>", "bar", ">project1>bar/1.0.0>");
        project("project2", "foo", ">project2>foo/1.0.0>", "bar", ">project2>bar/1.0.0>", "baz",
          ">project2>baz/1.0.0>");
        project("project3", "foo", ">project3>foo/1.0.0>", "bar", ">project3>bar/2.0.0>");
        project("project4", "foo", ">project4>foo/1.0.0>", "bar", ">project4>bar/2.0.0>", "baz",
          ">project4>baz/2.0.0>");
        node(">project1>foo/1.0.0>", foo, 0);
        node(">project1>bar/1.0.0>", pkg("bar", "1.0.0", "bar/1.0.0"), 0);
        node(">project2>foo/1.0.0>", foo, 0);
        node(">project2>bar/1.0.0>", pkg("bar", "1.0.0", "bar/1.0.0"), 0);
        node(">project2>baz/1.0.0>", pkg("baz", "1.0.0", "baz/1.0.0"), 0);
        node(">project3>foo/1.0.0>", foo, 0);
        node(">project3>bar/2.0.0>", pkg("bar", "2.0.0", "bar/2.0.0"), 0);
        node(">project4>foo/1.0.0>", foo, 0);
        node(">project4>bar/2.0.0>", pkg("bar", "2.0.0", "bar/2.0.0"), 0);
        node(">project4>baz/2.0.0>", pkg("baz", "2.0.0", "baz/2.0.0"), 0);

        Map<String, Map<String, String>> byProject = ResolvePeers.resolvePeers(
          new LinkedHashSet<>(Arrays.asList("bar", "baz")), projects, tree, false, true, false, false, 1000, "",
          new LinkedHashMap<>(), new LinkedHashSet<>()).getDependenciesByProjectId();
        assertThat(byProject.get("project1").get("foo")).isEqualTo(byProject.get("project2").get("foo"));
        assertThat(byProject.get("project1").get("foo")).isNotEqualTo(byProject.get("project3").get("foo"));
        assertThat(byProject.get("project3").get("foo")).isEqualTo(byProject.get("project4").get("foo"));
    }

    // a linked local package, a depth -1 node, shadowing a peer provider the consumer inherits (11.26.0's test)
    private void linkedPackageShadowingAnInheritedPeerProvider() {
        project(".", "typescript", ">typescript/1.0.0>", "parser", ">parser/1.0.0>", "umbrella", ">umbrella/1.0.0>");
        node(">typescript/1.0.0>", pkg("typescript", "1.0.0", "typescript/1.0.0"), 0);
        node(">parser/1.0.0>", pkg("parser", "1.0.0", "parser/1.0.0", "typescript", "*"), 0);
        node(">umbrella/1.0.0>", pkg("umbrella", "1.0.0", "umbrella/1.0.0"), 0,
          "plugin", ">umbrella/1.0.0>plugin/1.0.0>", "parser", "link:../parser");
        node(">umbrella/1.0.0>plugin/1.0.0>", pkg("plugin", "1.0.0", "plugin/1.0.0", "parser", "*", "typescript", "*"),
          1);
        node("link:../parser", new ResolvedPackage("", "parser", "1.0.0"), -1);
    }

    @Test
    void aLinkedLocalPackageShadowingAnInheritedPeerProvider() {
        // given
        linkedPackageShadowingAnInheritedPeerProvider();

        // when
        ResolvePeers.Result result = ResolvePeers.resolvePeers(new LinkedHashSet<>(Arrays.asList("typescript", "parser")),
          projects, tree, false, false, false, false, 1000, "", new LinkedHashMap<>(), new LinkedHashSet<>(),
          PnpmRelease.of("11.26.0"));

        // then
        assertThat(new TreeSet<>(result.getDependenciesGraph().keySet())).containsExactly(
          "parser/1.0.0(typescript/1.0.0)",
          "plugin/1.0.0(parser/1.0.0(typescript/1.0.0))(typescript/1.0.0)",
          "typescript/1.0.0",
          "umbrella/1.0.0(typescript/1.0.0)");
    }

    @Test
    void aLinkedLocalPackageShadowingAnInheritedPeerProviderIsATypeErrorBefore11260() {
        // given
        linkedPackageShadowingAnInheritedPeerProvider();

        // when
        Throwable thrown = catchThrowable(() -> ResolvePeers.resolvePeers(
          new LinkedHashSet<>(Arrays.asList("typescript", "parser")), projects, tree, false, false, false, false, 1000,
          "", new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of("11.25.0")));

        // then
        assertThat(thrown).isInstanceOf(JsError.class).hasMessageContaining("Cannot convert undefined or null to object");
    }

    // three variants of a child no one of which covers the other two, each project's parent taking one (11.27.1's
    // test)
    private Map<String, Map<String, String>> parentsOverChildVariants(String release) {
        ResolvedPackage child = pkg("child", "1.0.0", "child/1.0.0", "optPeer?", "1.0.0", "other?", "1.0.0");
        ResolvedPackage parent = pkg("parent", "1.0.0", "parent/1.0.0");
        project("projectOptPeer", "parent", ">projectOptPeer>parent/1.0.0>", "optPeer", ">projectOptPeer>optPeer/1.0.0>");
        project("projectOther", "parent", ">projectOther>parent/1.0.0>", "other", ">projectOther>other/1.0.0>");
        project("projectBare", "parent", ">projectBare>parent/1.0.0>");
        for (String projectId : new String[]{"projectOptPeer", "projectOther", "projectBare"}) {
            node(">" + projectId + ">parent/1.0.0>", parent, 0, "child", ">" + projectId + ">parent/1.0.0>child/1.0.0>");
            node(">" + projectId + ">parent/1.0.0>child/1.0.0>", child, 0);
        }
        node(">projectOptPeer>optPeer/1.0.0>", pkg("optPeer", "1.0.0", "optPeer/1.0.0"), 0);
        node(">projectOther>other/1.0.0>", pkg("other", "1.0.0", "other/1.0.0"), 0);
        return ResolvePeers.resolvePeers(new LinkedHashSet<>(Arrays.asList("optPeer", "other")), projects, tree, false,
          true, false, false, 1000, "", new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of(release))
          .getDependenciesByProjectId();
    }

    @Test
    void aParentWhoseChildCarriesAPeerSuffixAbsorbsTheBareVariantFrom11271() {
        // given
        String release = "11.27.1";

        // when
        Map<String, Map<String, String>> byProject = parentsOverChildVariants(release);

        // then
        assertThat(byProject.get("projectOptPeer").get("parent")).isEqualTo("parent/1.0.0(optPeer/1.0.0)");
        assertThat(byProject.get("projectOther").get("parent")).isEqualTo("parent/1.0.0(other/1.0.0)");
        assertThat(byProject.get("projectBare").get("parent")).isEqualTo("parent/1.0.0(other/1.0.0)");
    }

    @Test
    void aParentWhoseChildCarriesAPeerSuffixKeepsTheBareVariantBefore11271() {
        // given
        String release = "11.27.0";

        // when
        Map<String, Map<String, String>> byProject = parentsOverChildVariants(release);

        // then
        assertThat(byProject.get("projectBare").get("parent")).isEqualTo("parent/1.0.0");
    }

    private static ResolvePeers.DependenciesGraphNode graphNode(String pkgIdWithPatchHash, @Nullable String next,
                                                               String... resolvedPeerNames) {
        ResolvedPackage pkg = new ResolvedPackage("", pkgIdWithPatchHash, "1.0.0");
        pkg.setPkgIdWithPatchHash(pkgIdWithPatchHash);
        ResolvePeers.DependenciesGraphNode node = new ResolvePeers.DependenciesGraphNode(pkgIdWithPatchHash, pkg);
        if (next != null) {
            node.getChildren().put("next", next);
        }
        node.getResolvedPeerNames().addAll(Arrays.asList(resolvedPeerNames));
        return node;
    }

    /**
     * dedupeDepPaths.test.ts of 11.28.11 (pnpm/pnpm#17669).
     */
    private Map<String, Map<String, String>> directAndNestedCopies(
      String release, Map<String, ResolvePeers.DependenciesGraphNode> graph) {
        ResolvedPackage child = pkg("child", "1.0.0", "child/1.0.0", "optPeer?", "1.0.0", "other?", "1.0.0");
        ResolvedPackage parent = pkg("parent", "1.0.0", "parent/1.0.0");
        project("projectOptPeer", "parent", ">projectOptPeer>parent/1.0.0>",
          "optPeer", ">projectOptPeer>optPeer/1.0.0>");
        project("projectOther", "child", ">projectOther>parent/1.0.0>child/1.0.0>",
          "other", ">projectOther>other/1.0.0>");
        project("projectBare", "parent", ">projectBare>parent/1.0.0>",
          "child", ">projectBare>parent/1.0.0>child/1.0.0>");
        for (String projectId : new String[]{"projectOptPeer", "projectOther", "projectBare"}) {
            node(">" + projectId + ">parent/1.0.0>", parent, 0, "child", ">" + projectId + ">parent/1.0.0>child/1.0.0>");
            node(">" + projectId + ">parent/1.0.0>child/1.0.0>", child, 0);
        }
        node(">projectOptPeer>optPeer/1.0.0>", pkg("optPeer", "1.0.0", "optPeer/1.0.0"), 0);
        node(">projectOther>other/1.0.0>", pkg("other", "1.0.0", "other/1.0.0"), 0);
        ResolvePeers.Result result = ResolvePeers.resolvePeers(new LinkedHashSet<>(Arrays.asList("optPeer", "other")),
          projects, tree, false, true, false, false, 1000, "", new LinkedHashMap<>(), new LinkedHashSet<>(),
          PnpmRelease.of(release));
        graph.putAll(result.getDependenciesGraph());
        return result.getDependenciesByProjectId();
    }

    @Test
    void directAndNestedCopiesStayOnTheSameOptionalPeerVariantFrom112811() {
        // given
        Map<String, ResolvePeers.DependenciesGraphNode> graph = new LinkedHashMap<>();

        // when
        Map<String, String> direct = directAndNestedCopies("11.28.11", graph).get("projectBare");

        // then
        assertThat(graph.get(direct.get("parent")).getChildren().get("child")).isEqualTo(direct.get("child"));
    }

    @Test
    void directAndNestedCopiesMayBeOnDifferentOptionalPeerVariantsBefore112811() {
        // given
        Map<String, ResolvePeers.DependenciesGraphNode> graph = new LinkedHashMap<>();

        // when
        Map<String, String> direct = directAndNestedCopies("11.28.10", graph).get("projectBare");

        // then
        assertThat(graph.get(direct.get("parent")).getChildren().get("child")).isNotEqualTo(direct.get("child"));
    }

    /**
     * resolvePeers.ts of 11.28.13 (pnpm/pnpm#18163): project "b" declares plugin, every other one gets it hoisted from
     * its toolkit.
     */
    private Map<String, Map<String, String>> projectsWithAHoistedProvider(String linterPluginRange, boolean withHost,
                                                                          String release, String... projectIds) {
        node("plugin/1.0.0", pkg("plugin", "1.0.0", "plugin/1.0.0"), 1);
        node(">toolkit/1.0.0>", pkg("toolkit", "1.0.0", "toolkit/1.0.0"), 0,
          "uses-plugin", ">toolkit/1.0.0>uses-plugin/1.0.0>", "plugin", "plugin/1.0.0");
        node(">toolkit/1.0.0>uses-plugin/1.0.0>",
          pkg("uses-plugin", "1.0.0", "uses-plugin/1.0.0", "plugin?", "^1.0.0"), 1);
        for (String id : projectIds) {
            Map<String, NodeId> direct = new LinkedHashMap<>();
            node(">" + id + ">linter/2.0.0>",
              pkg("linter", "2.0.0", "linter/2.0.0", "plugin?", linterPluginRange), 0);
            direct.put("linter", NodeId.of(">" + id + ">linter/2.0.0>"));
            if (withHost) {
                node(">" + id + ">host/1.0.0>", pkg("host", "1.0.0", "host/1.0.0", "linter", "*"), 0);
                direct.put("host", NodeId.of(">" + id + ">host/1.0.0>"));
            } else if (!"b".equals(id)) {
                direct.put("toolkit", NodeId.of(">toolkit/1.0.0>"));
            }
            direct.put("plugin", NodeId.of("plugin/1.0.0"));
            projects.add(new ProjectToResolve(id, "", direct, Collections.emptyList(), null, null, null,
              "b".equals(id) ? null : Collections.singleton(NodeId.of("plugin/1.0.0")), null));
        }
        return ResolvePeers.resolvePeers(new LinkedHashSet<>(Arrays.asList("plugin", "linter")), projects, tree, false,
          false, false, false, 1000, "", new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of(release))
          .getDependenciesByProjectId();
    }

    @ParameterizedTest
    @CsvSource({
      "^2.0.0, 11.28.12, linter/2.0.0(plugin/1.0.0)",
      "^2.0.0, 11.28.13, linter/2.0.0",
      ">=1.0.0, 11.28.13, linter/2.0.0(plugin/1.0.0)",
    })
    void anOptionalPeerIsBoundToAHoistedProviderOnlyInItsRangeFrom112813(String range, String release,
                                                                         String depPath) {
        // when
        Map<String, Map<String, String>> byProject = projectsWithAHoistedProvider(range, false, release, ".");

        // then
        assertThat(byProject.get(".").get("linter")).isEqualTo(depPath);
    }

    @ParameterizedTest
    @CsvSource({"a, b", "b, a"})
    void aHoistedProviderDoesNotChangeTheBindingOfAProjectThatDeclaresIt(String first, String second) {
        // when
        Map<String, Map<String, String>> byProject = projectsWithAHoistedProvider("^2.0.0", false, "11.28.13",
          first, second);

        // then
        assertThat(byProject.get("a").get("linter")).isEqualTo("linter/2.0.0");
        assertThat(byProject.get("b").get("linter")).isEqualTo("linter/2.0.0(plugin/1.0.0)");
    }

    @ParameterizedTest
    @CsvSource({"a, b", "b, a"})
    void aConsumerOfAPeerBoundThroughAnotherProviderIsNotReused(String first, String second) {
        // when
        Map<String, Map<String, String>> byProject = projectsWithAHoistedProvider("^2.0.0", true, "11.28.13",
          first, second);

        // then
        assertThat(byProject.get("a").get("host")).isEqualTo("host/1.0.0(linter/2.0.0)");
        assertThat(byProject.get("b").get("host")).isEqualTo("host/1.0.0(linter/2.0.0(plugin/1.0.0))");
    }

    @Test
    void aDeepChainOfPeerSuffixedChildrenIsCompatible() {
        // given
        Map<String, ResolvePeers.DependenciesGraphNode> depGraph = new LinkedHashMap<>();
        int depth = 30_000;
        for (int level = 0; level < depth; level++) {
            boolean last = level + 1 == depth;
            String pkgIdWithPatchHash = "pkg" + level + "/1.0.0";
            depGraph.put(pkgIdWithPatchHash + "(peer/1.0.0)", graphNode(pkgIdWithPatchHash,
              last ? null : "pkg" + (level + 1) + "/1.0.0(peer/1.0.0)", "peer"));
            depGraph.put(pkgIdWithPatchHash, graphNode(pkgIdWithPatchHash,
              last ? null : "pkg" + (level + 1) + "/1.0.0"));
        }

        // when
        boolean compatible = ResolvePeers.isCompatibleAndHasMoreDeps(depGraph, "pkg0/1.0.0(peer/1.0.0)", "pkg0/1.0.0",
          PnpmRelease.of("11.27.1"));

        // then
        assertThat(compatible).isTrue();
    }

    @Test
    void linkPathToPeerVersion() {
        String[][] rows = {
          {"../packages/b", "packages+b"}, {"./packages/b", "packages+b"}, {"packages/b", "packages+b"},
          {"../../a/b", "..+a+b"}, {"a/b/c", "a+b+c"}, {"abc", "abc"}, {"..", "+"}, {"...", "+"},
          {".hidden/pkg", "hidden+pkg"}, {"..\\packages\\b", "packages+b"}, {"a/b\\c", "a+b+c"},
          {"foo+bar", "foo+bar"}, {"foo++bar", "foo+bar"}, {"+foo", "foo"}, {"foo+", "foo"}, {"foo.", "foo"},
          {"abc...", "abc"}, {"", ""},
        };
        for (String[] row : rows) {
            assertThat(ResolvePeers.linkPathToPeerVersion(row[0])).as(row[0]).isEqualTo(row[1]);
        }
    }

    /**
     * "locked peer provider preferences" of 11.28.12: the lock records consumer, under wrapper, with peer 2.0.0, which
     * retainer keeps in the graph; the project's own peer is 1.0.0.
     */
    private void lockedPeerProvider(String peerName) {
        node(">peer/1.0.0>", pkg("peer", "1.0.0", "peer/1.0.0"), 0);
        tree.get(NodeId.of(">peer/1.0.0>")).setPreviousDepPath("peer/1.0.0");
        node(">retainer/1.0.0>", pkg("retainer", "1.0.0", "retainer/1.0.0"), 0,
          peerName, ">retainer/1.0.0>peer/2.0.0>");
        retainedPeer(pkg(peerName, "2.0.0", "peer/2.0.0"));
        node(">wrapper/1.0.0>", pkg("wrapper", "1.0.0", "wrapper/1.0.0"), 0,
          "consumer", ">wrapper/1.0.0>consumer/1.0.0>");
        node(">wrapper/1.0.0>consumer/1.0.0>", pkg("consumer", "1.0.0", "consumer/1.0.0", peerName, ">=1"), 1);
        tree.get(NodeId.of(">wrapper/1.0.0>consumer/1.0.0>")).setLockedPeerContext(
          Collections.singletonMap(peerName, "peer/2.0.0"));
    }

    private void retainedPeer(ResolvedPackage pkg, String... children) {
        pkg.setLeaf(true);
        node(">retainer/1.0.0>peer/2.0.0>", pkg, 1, children);
        tree.get(NodeId.of(">retainer/1.0.0>peer/2.0.0>")).setPreviousDepPath("peer/2.0.0");
    }

    private Set<String> resolveFromTheLockedPeerContexts(String release, String peerName) {
        Set<String> names = Collections.singleton(peerName);
        ResolvePeers.Result first = ResolvePeers.resolvePeers(names, projects, tree, false, false, false, false, 1000,
          "", new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of(release));
        return ResolvePeers.resolvePeers(names, projects, tree, false, false, false, false, 1000, "",
          new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of(release), first).getDependenciesGraph().keySet();
    }

    private void projectWithItsOwnPeer() {
        project("", "peer", ">peer/1.0.0>", "retainer", ">retainer/1.0.0>", "wrapper", ">wrapper/1.0.0>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"constructor", "toString"})
    void aLockedProviderNamedAfterAnObjectPrototypeMemberIsNotKeptOutsideTheParentScope(String peerName) {
        // given
        lockedPeerProvider(peerName);
        node(">wrapper/1.0.0>consumer/1.0.0>",
          pkg("consumer", "1.0.0", "consumer/1.0.0", peerName + "?", ">=1"), 1);
        tree.get(NodeId.of(">wrapper/1.0.0>consumer/1.0.0>")).setLockedPeerContext(
          Collections.singletonMap(peerName, "peer/2.0.0"));
        project("", "retainer", ">retainer/1.0.0>", "wrapper", ">wrapper/1.0.0>");

        // when
        Set<String> depPaths = resolveFromTheLockedPeerContexts("11.28.12", peerName);

        // then
        assertThat(depPaths).contains("consumer/1.0.0").doesNotContain("consumer/1.0.0(peer/2.0.0)");
    }

    @ParameterizedTest
    @CsvSource({
      "11.28.11, true, consumer/1.0.0(peer/2.0.0)", "11.28.12, true, consumer/1.0.0(peer/1.0.0)",
      "11.28.11, false, consumer/1.0.0(peer/2.0.0)", "11.28.12, false, consumer/1.0.0(peer/1.0.0)",
    })
    void aBareProviderWithAnUnboundPeerOrAChildIsNotKeptFrom112812(String release, boolean unboundPeer,
                                                                   String depPath) {
        // given
        lockedPeerProvider("peer");
        if (unboundPeer) {
            retainedPeer(pkg("peer", "2.0.0", "peer/2.0.0", "missing?", "*"));
        } else {
            retainedPeer(pkg("peer", "2.0.0", "peer/2.0.0"), "child", ">peer/1.0.0>");
        }
        projectWithItsOwnPeer();

        // when
        Set<String> depPaths = resolveFromTheLockedPeerContexts(release, "peer");

        // then
        assertThat(depPaths).filteredOn(path -> path.startsWith("consumer/")).containsExactly(depPath);
    }

    @ParameterizedTest
    @CsvSource({"11.28.11, consumer/1.0.0(peer/1.0.0)", "11.28.12, consumer/1.0.0(peer/2.0.0)"})
    void aLockedProviderIsTakenFromAnOccurrenceThatKeptItsPathFrom112812(String release, String depPath) {
        // given
        lockedPeerProvider("peer");
        tree.get(NodeId.of(">peer/1.0.0>")).setPreviousDepPath("peer/2.0.0");
        projectWithItsOwnPeer();

        // when
        Set<String> depPaths = resolveFromTheLockedPeerContexts(release, "peer");

        // then
        assertThat(depPaths).filteredOn(path -> path.startsWith("consumer/")).containsExactly(depPath);
    }

    @Test
    void aConsumerWhosePathIsTheLockedOneStaysAsItIs() {
        // given
        lockedPeerProvider("peer");
        tree.get(NodeId.of(">wrapper/1.0.0>consumer/1.0.0>")).setPreviousDepPath("consumer/1.0.0(peer/1.0.0)");
        projectWithItsOwnPeer();

        // when
        Set<String> depPaths = resolveFromTheLockedPeerContexts("11.28.12", "peer");

        // then
        assertThat(depPaths).contains("consumer/1.0.0(peer/1.0.0)").doesNotContain("consumer/1.0.0(peer/2.0.0)");
    }

    @Test
    void aChangedDependencyOfAnAncestorKeepsItsCurrentPeers() {
        // given
        lockedPeerProvider("peer");
        tree.get(NodeId.of(">wrapper/1.0.0>")).setDependencyNamesWhoseCurrentProviderMustWin(
          Collections.singleton("consumer"));
        projectWithItsOwnPeer();

        // when
        Set<String> depPaths = resolveFromTheLockedPeerContexts("11.28.12", "peer");

        // then
        assertThat(depPaths).contains("consumer/1.0.0(peer/1.0.0)").doesNotContain("consumer/1.0.0(peer/2.0.0)");
    }

    @Test
    void finalizingACycleKeepsTheDepthOfADirectDependencyOfAnotherProject() {
        // given
        ResolvedPackage consumer = pkg("consumer", "1.0.0", "consumer@1.0.0", "provider", "*");
        node("wrapper", pkg("wrapper", "1.0.0", "wrapper@1.0.0"), 0, "consumer", "nested-consumer");
        node("nested-consumer", consumer, 1);
        node("direct-consumer", consumer, 0);
        node("provider", pkg("provider", "1.0.0", "provider@1.0.0"), 0);
        node("left", pkg("left", "1.0.0", "left@1.0.0", "right", "*"), 0);
        node("right", pkg("right", "1.0.0", "right@1.0.0", "left", "*"), 0);
        project("first", "wrapper", "wrapper", "provider", "provider", "left", "left", "right", "right");
        project("second", "consumer", "direct-consumer", "provider", "provider");

        // when
        ResolvePeers.Result result = ResolvePeers.resolvePeers(
          new LinkedHashSet<>(Arrays.asList("provider", "left", "right")), projects, tree, false, false, false, false,
          1000, "", new LinkedHashMap<>(), new LinkedHashSet<>(), PnpmRelease.of("11.28.12"));

        // then
        assertThat(result.getDependenciesGraph().get("consumer@1.0.0(provider@1.0.0)").getDepth()).isZero();
    }
}
