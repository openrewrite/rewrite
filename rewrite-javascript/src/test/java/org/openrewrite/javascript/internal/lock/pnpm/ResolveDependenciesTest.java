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
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.Host;
import org.openrewrite.javascript.internal.lock.pnpm.PreferredVersions.Selector;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.InfoFromLockfile;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.MissingPeerInfo;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.WantedDependency;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.entry;

/**
 * Port of pnpm 11.2.2's installing/deps-resolver tests replaceVersionInPref, unwrapPackageName, hoistPeers,
 * parentIdsContainSequence, getManifestFromResponse and validatePeerDependencies, with the case pnpm 11.5.1 adds to
 * hoistPeers for the releases that have it.
 */
class ResolveDependenciesTest {

    private static final List<String> NO_PREFIXES = Collections.emptyList();

    @Test
    void replaceVersionInBareSpecifier() {
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("^1.0.0", "1.1.0", NO_PREFIXES))
          .isEqualTo("1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("npm:foo@^1.0.0", "1.1.0", NO_PREFIXES))
          .isEqualTo("npm:foo@1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("npm:@foo/bar@^1.0.0", "1.1.0", NO_PREFIXES))
          .isEqualTo("npm:@foo/bar@1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("npm:foo", "1.1.0", NO_PREFIXES))
          .isEqualTo("npm:foo@1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("npm:@foo/bar", "1.1.0", NO_PREFIXES))
          .isEqualTo("npm:@foo/bar@1.1.0");
    }

    @Test
    void replaceVersionInBareSpecifierUnderNamedRegistryPrefixes() {
        List<String> prefixes = Arrays.asList("gh:", "work:");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("gh:^1.0.0", "1.1.0", prefixes))
          .isEqualTo("gh:1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("gh:@acme/foo@^1.0.0", "1.1.0", prefixes))
          .isEqualTo("gh:@acme/foo@1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("gh:@acme/foo", "1.1.0", prefixes))
          .isEqualTo("gh:@acme/foo@1.1.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("work:@corp/lib@^2.0.0", "2.1.0", prefixes))
          .isEqualTo("work:@corp/lib@2.1.0");
    }

    @Test
    void replaceVersionInBareSpecifierLeavesUnrecognizedPrefixes() {
        for (String spec : new String[]{"workspace:^1.0.0", "workspace:./pkg", "file:./pkg", "link:../pkg",
          "catalog:", "github:owner/repo", "https://example.com/tarball.tgz"}) {
            assertThat(ResolveDependencies.replaceVersionInBareSpecifier(spec, "1.1.0", NO_PREFIXES)).isEqualTo(spec);
        }
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("gh:^1.0.0", "1.1.0", NO_PREFIXES))
          .isEqualTo("gh:^1.0.0");
        assertThat(ResolveDependencies.replaceVersionInBareSpecifier("work:^1.0.0", "1.1.0",
          Collections.singletonList("gh:"))).isEqualTo("work:^1.0.0");
    }

    @Test
    void unwrapPackageName() {
        assertThat(ResolveDependencies.unwrapPackageName("is-positive", "^3.1.0"))
          .containsExactly("is-positive", "^3.1.0");
        assertThat(ResolveDependencies.unwrapPackageName("my-alias", "npm:is-positive@^3.1.0"))
          .containsExactly("is-positive", "^3.1.0");
        assertThat(ResolveDependencies.unwrapPackageName("my-alias", "npm:@pnpm.e2e/foo@^100.0.0"))
          .containsExactly("@pnpm.e2e/foo", "^100.0.0");
        assertThat(ResolveDependencies.unwrapPackageName("my-alias", "npm:is-positive"))
          .containsExactly("is-positive", "*");
        assertThat(ResolveDependencies.unwrapPackageName("my-alias", "npm:@pnpm.e2e/foo"))
          .containsExactly("@pnpm.e2e/foo", "*");
    }

    @Test
    void parentIdsContainSequence() {
        assertThat(ResolveDependencies.parentIdsContainSequence(Arrays.asList(".", "b", "a", "c", "b", "a"), "a", "b"))
          .isTrue();
    }

    private static PackageRequester.PackageResponse response(@Nullable Map<String, @Nullable Object> manifest) {
        return new PackageRequester.PackageResponse(new NpmResolver.ResolveResult(), false, null, manifest, false);
    }

    private static InfoFromLockfile currentPkg(@Nullable String name, @Nullable String version) {
        InfoFromLockfile info = new InfoFromLockfile("");
        info.setName(name);
        info.setVersion(version);
        return info;
    }

    @Test
    void manifestFromTheResponse() {
        Map<String, @Nullable Object> manifest = new LinkedHashMap<>();
        manifest.put("name", "foo");
        manifest.put("version", "1.0.0");
        assertThat(ResolveDependencies.getManifestFromResponse(response(manifest),
          new WantedDependency("foo", "foo", false, false), null))
          .containsExactly(entry("name", "foo"), entry("version", "1.0.0"));
    }

    @Test
    void manifestFromTheCurrentPackage() {
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("node", "runtime:^22.0.0", false, false), currentPkg("node", "22.20.0")))
          .containsExactly(entry("name", "node"), entry("version", "22.20.0"));
    }

    @Test
    void manifestDefaultsTo000() {
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("foo", "foo@^1.0.0", false, false), null))
          .containsExactly(entry("name", "foo"), entry("version", "0.0.0"));
    }

    @Test
    void manifestNameFromTheBareSpecifierWithoutAlias() {
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency(null, "@scope/package@^1.0.0", false, false), null))
          .containsExactly(entry("name", "package@^1.0.0"), entry("version", "0.0.0"));
    }

    @Test
    void currentPackageWithOnlyAName() {
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("foo", "foo", false, false), currentPkg("foo", null)))
          .containsExactly(entry("name", "foo"), entry("version", "0.0.0"));
    }

    @Test
    void currentPackageWithOnlyAVersion() {
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("foo", "foo", false, false), currentPkg(null, "1.0.0")))
          .containsExactly(entry("name", "foo"), entry("version", "0.0.0"));
    }

    /**
     * getManifestFromResponse.test.ts of 11.28.0 (pnpm/pnpm#15535): no version is synthesized, nor a locked 0.0.0
     * taken, the resolution stamping 0.0.0 after the readPackage hooks.
     */
    @Test
    void noVersionIsSynthesizedFrom11280() {
        PnpmRelease release = PnpmRelease.of("11.28.0");
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("foo", "foo@^1.0.0", false, false), null, release))
          .containsExactly(entry("name", "foo"));
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("foo", "foo", false, false), currentPkg("foo", "0.0.0"), release))
          .containsExactly(entry("name", "foo"));
        assertThat(ResolveDependencies.getManifestFromResponse(response(null),
          new WantedDependency("foo", "foo", false, false), currentPkg("foo", "0.0.0"), PnpmRelease.of("11.27.1")))
          .containsExactly(entry("name", "foo"), entry("version", "0.0.0"));
    }

    private static Map<String, @Nullable Object> manifest(@Nullable String name, String... peers) {
        Map<String, @Nullable Object> peerDependencies = new LinkedHashMap<>();
        for (int i = 0; i < peers.length; i += 2) {
            peerDependencies.put(peers[i], peers[i + 1]);
        }
        Map<String, @Nullable Object> manifest = new LinkedHashMap<>();
        if (name != null) {
            manifest.put("name", name);
        }
        manifest.put("peerDependencies", peerDependencies);
        return manifest;
    }

    @Test
    void acceptsPeerSpecificationsThatMakeSense() {
        ResolveDependencyTree.validatePeerDependencies("/repo/packages/pkg", manifest(null,
          "semver-range", ">=1.2.3 || ^3.2.1", "workspace-scheme", "workspace:^", "catalog-scheme", "catalog:",
          "combine-all", ">=1.2.3 || ^3.2.1 || workspace:^ || catalog:"));
    }

    @Test
    void forbidsAliasesFileAndLinkSchemes() {
        for (String spec : new String[]{"bar@1.2.3", "file:../foo", "link:../foo"}) {
            assertThatThrownBy(() -> ResolveDependencyTree.validatePeerDependencies("/repo/packages/pkg",
              manifest(null, "foo", spec)))
              .hasMessage("The peerDependencies field named 'foo' of package '/repo/packages/pkg' has an invalid " +
                          "value: '" + spec + "'");
            assertThatThrownBy(() -> ResolveDependencyTree.validatePeerDependencies("/repo/packages/pkg",
              manifest("my-pkg", "foo", spec)))
              .hasMessage("The peerDependencies field named 'foo' of package 'my-pkg' has an invalid value: '" + spec +
                          "'");
        }
    }

    @Test
    void picksAnAlreadyAvailablePrereleaseVersion() {
        assertThat(hoistPeers(false, preferred("foo", "1.0.0-beta.0", Selector.of("version")), "foo", "*"))
          .containsExactly(entry("foo", "1.0.0-beta.0"));
    }

    @Test
    void respectsPeerDepRangeWhenPreferredVersionsExist() {
        Map<String, Map<String, Selector>> preferred = preferred("chai", "5.2.1", Selector.of("version"));
        preferred.get("chai").put("4.3.0", Selector.of("version"));
        assertThat(hoistPeers(true, preferred, "chai", "4.3.0")).containsExactly(entry("chai", "4.3.0"));
    }

    @Test
    void fallsBackToRangeWhenNoPreferredVersionSatisfiesIt() {
        assertThat(hoistPeers(true, preferred("chai", "5.2.1", Selector.of("version")), "chai", "4.3.0"))
          .containsExactly(entry("chai", "4.3.0"));
    }

    @Test
    void picksHighestPreferredVersionForDeduplicationWhenRangeIsNotExact() {
        Map<String, Map<String, Selector>> preferred = preferred("foo", "2.0.0", Selector.of("version"));
        preferred.get("foo").put("2.1.0", Selector.of("version"));
        preferred.get("foo").put("3.0.0", Selector.of("version"));
        assertThat(hoistPeers(true, preferred, "foo", "^2.0.0")).containsExactly(entry("foo", "3.0.0"));
    }

    @Test
    void reusesHigherPreferredVersionWhenRangeIsNotExact() {
        assertThat(hoistPeers(true, preferred("foo", "2.0.0", Selector.of("version")), "foo", "1"))
          .containsExactly(entry("foo", "2.0.0"));
    }

    @Test
    void returnsValidSpecifierWhenGivenOnlyRangePreferredVersionSelectors() {
        assertThat(hoistPeers(true, preferred("foo", "^2.0.0", Selector.of("range")), "foo", "2"))
          .containsExactly(entry("foo", "^2.0.0"));
    }

    @Test
    void handlesWorkspaceProtocolRangeWithoutThrowing() {
        assertThat(hoistPeers(true, preferred("foo", "1.0.0", Selector.of("version")), "foo", "workspace:*"))
          .containsExactly(entry("foo", "1.0.0"));
    }

    @Test
    void handlesVersionSelectorWithWeight() {
        assertThat(hoistPeers(true, preferred("foo", "1.0.0", Selector.of("version", 1)), "foo", "1"))
          .containsExactly(entry("foo", "1.0.0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"11.2.2", "11.5.0", "11.5.1", "11.28.5"})
    void getHoistableOptionalPeersOnlyPicksAVersionThatSatisfiesAllOptionalRanges(String pnpmVersion) {
        Map<String, Map<String, Selector>> preferred = preferred("foo", "1.0.0", Selector.of("version"));
        for (String version : Arrays.asList("2.0.0", "2.1.0", "3.0.0")) {
            preferred.get("foo").put(version, Selector.of("version"));
        }
        assertThat(ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("foo", Arrays.asList("2", "2.1")), preferred, pnpmVersion))
          .containsExactly(entry("foo", "2.1.0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"11.2.2", "11.5.0", "11.5.1", "11.28.5"})
    void getHoistableOptionalPeersPicksTheHighestVersionThatSatisfiesAllTheOptionalRanges(String pnpmVersion) {
        Map<String, Map<String, Selector>> preferred = preferred("foo", "2.1.0", Selector.of("version"));
        preferred.get("foo").put("2.1.1", Selector.of("version"));
        assertThat(ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("foo", Arrays.asList("2", "2.1")), preferred, pnpmVersion))
          .containsExactly(entry("foo", "2.1.1"));
    }

    // pnpm 11.5.1's hoistPeers.test.ts: the version the lock seeded, a selector with a weight, is a candidate
    private static Map<String, Map<String, Selector>> jsdomLockedAbove() {
        Map<String, Map<String, Selector>> preferred = preferred("jsdom", "26.1.0", Selector.of("version"));
        preferred.get("jsdom").put("27.4.0", Selector.of("version", 1));
        return preferred;
    }

    /**
     * pnpm 11.5.1's case (pnpm/pnpm#12075), which every later release keeps.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.5.1", "11.15.1", "11.28.5", ">=11.5.1 <12", "11.5.1 || 11.28.5"})
    void getHoistableOptionalPeersHandlesVersionSelectorWithWeight(String pnpmVersion) {
        assertThat(ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("jsdom", Collections.singletonList("*")), jsdomLockedAbove(), pnpmVersion))
          .containsExactly(entry("jsdom", "27.4.0"));
    }

    /**
     * The same call before 11.5.1, where a selector with a weight is no {@code 'version'}: recorded with 11.5.0,
     * which rewrites the peer to the version resolved in the run (release-11.5.0-ws-optional-peer-sibling-lowers), and
     * with 11.2.2 and 11.5.0, which drop it (small- and release-11.5.0-optional-peer-provider-removed).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.0.6", "11.2.2", "11.5.0", "11.0.6 - 11.5.0"})
    void getHoistableOptionalPeersSkipsAVersionSelectorWithWeightBefore1151(String pnpmVersion) {
        assertThat(ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("jsdom", Collections.singletonList("*")), jsdomLockedAbove(), pnpmVersion))
          .containsExactly(entry("jsdom", "26.1.0"));
        assertThat(ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("jsdom", Collections.singletonList("27")), jsdomLockedAbove(), pnpmVersion))
          .isEmpty();
    }

    /**
     * A range with releases on both sides of 11.5.1 is either: the same answer from both is the answer, and two
     * answers are what the engine cannot know.
     */
    @ParameterizedTest
    @ValueSource(strings = {"^11.0.6", "11.2.2 || 11.15.1", "11.0.6 - 11"})
    void getHoistableOptionalPeersOfAReleaseOnEitherSideOf1151MustAgree(String pnpmVersion) {
        Map<String, Map<String, Selector>> preferred = preferred("foo", "2.1.0", Selector.of("version"));
        preferred.get("foo").put("1.0.0", Selector.of("version", 1));
        assertThat(ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("foo", Collections.singletonList("2")), preferred, pnpmVersion))
          .containsExactly(entry("foo", "2.1.0"));
        assertThatThrownBy(() -> ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("jsdom", Collections.singletonList("*")), jsdomLockedAbove(), pnpmVersion))
          .isInstanceOfSatisfying(CannotKnow.class, e -> assertThat(e.getSubject())
            .contains("jsdom@27.4.0 from 11.5.1", "jsdom@26.1.0 before", "one of " + pnpmVersion));
        assertThatThrownBy(() -> ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("jsdom", Collections.singletonList("27")), jsdomLockedAbove(), pnpmVersion))
          .isInstanceOfSatisfying(CannotKnow.class, e -> assertThat(e.getSubject())
            .contains("jsdom@27.4.0 from 11.5.1", "none before"));
    }

    /**
     * pnpm 11.28.7's hoistPeers.test.ts: the version the importer locked, a locked version no longer in the graph
     * (pnpm/pnpm#14895), a stale locked version (pnpm/pnpm#16443) and a version only the lock holds.
     */
    @Test
    void getHoistableOptionalPeersPicksByTheLockfileTiers() {
        assertThat(pickOptionalPeer(Arrays.asList("1.0.0", "2.0.0"), Collections.singleton("1.0.0"), null))
          .isEqualTo("1.0.0");
        assertThat(pickOptionalPeer(Collections.singletonList("1.0.0"), Collections.singleton("2.0.0"), null))
          .isEqualTo("1.0.0");
        assertThat(pickOptionalPeer(Arrays.asList("1.0.0", "1.0.1"), Collections.singleton("1.0.1"),
          Collections.singleton("1.0.1"))).isEqualTo("1.0.0");
        assertThat(pickOptionalPeer(Arrays.asList("1.0.0", "1.0.1"), null, Collections.singleton("1.0.1")))
          .isEqualTo("1.0.0");
    }

    private static @Nullable String pickOptionalPeer(List<String> candidates, @Nullable Set<String> locked,
                                                     @Nullable Set<String> lockfileOnly) {
        Map<String, Map<String, Selector>> preferred = new LinkedHashMap<>();
        preferred.put("peer", new LinkedHashMap<>());
        for (String candidate : candidates) {
            preferred.get("peer").put(candidate, Selector.of("version"));
        }
        ResolveDependencies.WorkspaceRootDeps workspaceRootDeps = new ResolveDependencies.WorkspaceRootDeps(
          new ArrayList<>(), new ArrayList<>(),
          lockfileOnly == null ? null : Collections.singletonMap("peer", lockfileOnly), null);
        return ResolveDependencies.getHoistableOptionalPeers(
          Collections.singletonMap("peer", Collections.singletonList("*")), preferred, "11.28.7", workspaceRootDeps,
          PnpmRelease.of("11.28.7"), (name, version) -> true,
          Collections.singletonMap("peer", locked == null ? Collections.emptySet() : locked)).get("peer");
    }

    @Test
    void lockedVersionSatisfiesChecksThePackageANamedRegistrySpecNames() {
        PnpmRelease release = PnpmRelease.of("11.28.7");
        assertThat(lockedVersionSatisfies("foo", "work:bar@^1.0.0", release)).isTrue();
        assertThat(lockedVersionSatisfies("foo", "work:baz@^1.0.0", release)).isFalse();
        assertThat(lockedVersionSatisfies("foo", "work:^1.0.0", release)).isFalse();
        assertThat(lockedVersionSatisfies("bar", "work:^1.0.0", release)).isTrue();
    }

    @Test
    void lockedVersionSatisfiesTakesTheRangeOfANamedRegistrySpecBefore11287() {
        PnpmRelease release = PnpmRelease.of("11.28.6");
        assertThat(lockedVersionSatisfies("foo", "work:baz@^1.0.0", release)).isTrue();
        assertThat(lockedVersionSatisfies("foo", "work:^1.0.0", release)).isTrue();
    }

    @Test
    void lockedVersionSatisfiesCannotJudgeASpecThatIsNotARange() {
        assertThat(ResolveDependencies.lockedVersionSatisfies("foo", "latest", "foo", "1.0.0", null,
          RegistryKeys.defaults(PnpmRelease.of("11.28.7")))).isNull();
    }

    @Test
    void aPlainRangeIsSatisfiedOnlyByALockedPackageOfTheAliasFrom11286() {
        assertThat(ResolveDependencies.getRangeOfLockedPackage("ajv", "^8.0.0", "alt", null,
          PnpmRelease.of("11.28.6"))).isNull();
        assertThat(ResolveDependencies.getRangeOfLockedPackage("ajv", "^8.0.0", "ajv", null,
          PnpmRelease.of("11.28.6"))).isEqualTo("^8.0.0");
        assertThat(ResolveDependencies.getRangeOfLockedPackage("ajv", "github:org/alt", "alt", null,
          PnpmRelease.of("11.28.6"))).isEqualTo("github:org/alt");
        assertThat(ResolveDependencies.getRangeOfLockedPackage("ajv", "^8.0.0", "alt", null,
          PnpmRelease.of("11.28.5"))).isEqualTo("^8.0.0");
    }

    private static @Nullable Boolean lockedVersionSatisfies(String alias, String bareSpecifier, PnpmRelease release) {
        return ResolveDependencies.lockedVersionSatisfies(alias, bareSpecifier, "bar", "1.2.0", "work",
          RegistryKeys.defaults(release));
    }

    /**
     * missingPeers.test.ts of 11.28.12 (pnpm/pnpm#17753).
     */
    @ParameterizedTest
    @ValueSource(strings = {"file:../b", "link:../b", "../b", "..\\b", "./b", "/packages/b", "~/b", "npm:other@1.0.0",
      "workspace:*", "workspace:other@^1", "http://example.test/b.tgz", "https://example.test/b.tgz",
      "git+https://example.test/b.git", "git+ssh://git@example.test/b.git", "github:example/b", "gitlab:example/b",
      "bitbucket:example/b", "example/b", "catalog:default", "work:^1.0.0", "work:other@1.0.0"})
    void aPeerOfASourceIsHoistedAsWrittenFrom112812(String range) {
        Map<String, Map<String, Selector>> preferred = preferred("b", "1.0.0", Selector.of("version"));
        preferred.get("b").put("2.0.0", Selector.of("version", 1000));
        for (boolean highestMatch : new boolean[]{false, true}) {
            Map<String, MissingPeerInfo> merged = mergePeers("11.28.12", highestMatch, range, range);
            assertThat(merged).containsExactly(entry("b", new MissingPeerInfo(range, false)));
            List<Map.Entry<String, MissingPeerInfo>> missing = new ArrayList<>(merged.entrySet());
            assertThat(ResolveDependencies.hoistPeers(true, preferred, Collections.emptyList(), missing, null,
              PnpmRelease.of("11.28.12"))).containsExactly(entry("b", range));
            assertThat(ResolveDependencies.hoistPeers(false, preferred, Collections.emptyList(), missing, null,
              PnpmRelease.of("11.28.12"))).isEmpty();
        }
    }

    @Test
    void aPeerOfASourceTakesAPreferredVersionBefore112812() {
        assertThat(ResolveDependencies.hoistPeers(true, preferred("b", "1.0.0", Selector.of("version")),
          Collections.emptyList(), new ArrayList<>(mergePeers("11.28.11", true, "file:../b").entrySet()), null,
          PnpmRelease.of("11.28.11"))).containsExactly(entry("b", "1.0.0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest", "next"})
    void aPeerOfATagStillTakesAPreferredVersionFrom112812(String range) {
        assertThat(ResolveDependencies.hoistPeers(true, preferred("b", "1.0.0", Selector.of("version")),
          Collections.emptyList(), new ArrayList<>(mergePeers("11.28.12", false, range).entrySet()), null,
          PnpmRelease.of("11.28.12"))).containsExactly(entry("b", "1.0.0"));
    }

    @ParameterizedTest
    @CsvSource({"file:../packages/b, file:../libs/b", "link:../b, link:../c", "../b, ../c", "file:../b, ^1.0.0",
      "^1.0.0, file:../b", "npm:b@^1, npm:b@^2", "latest, next", "file:../lib 1.0.0, file:../lib 2.0.0",
      "file:../a 1.0.0, file:../b 1.0.0", "../a 1.0.0, ../b 2.0.0", "..\\a, ..\\b"})
    void peerRangesOfSourcesAreNotJoinedFrom112812(String first, String second) {
        assertThat(mergePeers("11.28.12", false, first, second)).isEmpty();
        assertThat(mergePeers("11.28.12", true, first, second)).isEmpty();
        assertThat(mergePeers("11.28.11", true, first, second))
          .containsExactly(entry("b", new MissingPeerInfo(first + " || " + second, false)));
    }

    @Test
    void conflictingPeerRangesAreJoinedOnlyFromTheHighestMatch() {
        assertThat(mergePeers("11.28.12", false, "^1.0.0", "^2.0.0")).isEmpty();
        assertThat(mergePeers("11.28.12", true, "^1.0.0", "^2.0.0"))
          .containsExactly(entry("b", new MissingPeerInfo("^1.0.0 || ^2.0.0", false)));
    }

    /**
     * collectMissingRequiredPeers.test.ts of 11.28.12: the conflict of the importer's whole graph leaves the peer out
     * of the merge with what its direct dependencies miss.
     */
    @ParameterizedTest
    @CsvSource({"file:../a, file:../b, file:../c", "npm:a@1, npm:b@1, npm:c@1", "file:../a, file:../b, ^1",
      "^1, file:../b, ^2"})
    void aConflictOfTheGraphLeavesAPeerOutOfALaterMergeFrom112812(String first, String second, String sibling) {
        PnpmRelease release = PnpmRelease.of("11.28.12");
        Set<String> conflicts = new HashSet<>();
        assertThat(ResolveDependencies.mergePkgsDeps(Arrays.asList(peer(first), peer(second)), true, conflicts,
          release)).isEmpty();
        assertThat(ResolveDependencies.mergePkgsDeps(Collections.singletonList(peer(sibling)), true, conflicts,
          release)).isEmpty();
        assertThat(conflicts).containsExactly("b");
    }

    private static Map<String, String> takenPeers(String pnpmVersion, String... peers) {
        Map<String, Map<String, @Nullable Object>> catalogs = new LinkedHashMap<>();
        catalogs.put("default", Collections.singletonMap("foo", "^1.0.0"));
        catalogs.put("tools", Collections.singletonMap("foo", "npm:other@1.0.0"));
        ResolveDependencies.ResolutionContext ctx = new ResolveDependencies.ResolutionContext(new LockfileObject(), "",
          new PackageRequester(null, new LinkedHashMap<>(), Host.UNKNOWN, false, false, null, null, null, null));
        ctx.setRelease(PnpmRelease.of(pnpmVersion));
        ctx.setCatalogs(catalogs);
        Map<String, String> taken = new LinkedHashMap<>();
        ResolveDependencies.peerDependenciesWithoutOwn(manifest("pkg", peers), ctx)
          .forEach((name, peer) -> taken.put(name, peer.getVersion()));
        return taken;
    }

    /**
     * getPeerSet.test.ts of 11.28.12.
     */
    @Test
    void theCatalogRangesOfTakenPeersAreResolvedFrom112812() {
        assertThat(takenPeers("11.28.12", "bar", "^2.0.0", "foo", "catalog:"))
          .containsExactly(entry("bar", "^2.0.0"), entry("foo", "^1.0.0"));
        assertThat(takenPeers("11.28.12", "foo", "catalog:default")).containsExactly(entry("foo", "^1.0.0"));
        assertThat(takenPeers("11.28.12", "foo", "catalog:tools")).containsExactly(entry("foo", "npm:other@1.0.0"));
        assertThat(takenPeers("11.28.11", "foo", "catalog:tools")).containsExactly(entry("foo", "catalog:tools"));
        assertThatThrownBy(() -> takenPeers("11.28.12", "foo", "catalog:missing"))
          .hasMessageContaining("No catalog entry 'foo' was found for catalog 'missing'.");
    }

    private static Map<String, MissingPeerInfo> peer(String range) {
        return Collections.singletonMap("b", new MissingPeerInfo(range, false));
    }

    private static Map<String, MissingPeerInfo> mergePeers(String pnpmVersion, boolean highestMatch,
                                                           String... ranges) {
        List<Map<String, MissingPeerInfo>> pkgsDeps = new ArrayList<>();
        for (String range : ranges) {
            pkgsDeps.add(peer(range));
        }
        return ResolveDependencies.mergePkgsDeps(pkgsDeps, highestMatch, null, PnpmRelease.of(pnpmVersion));
    }

    private static Map<String, Map<String, Selector>> preferred(String name, String spec, Selector selector) {
        Map<String, Selector> selectors = new LinkedHashMap<>();
        selectors.put(spec, selector);
        Map<String, Map<String, Selector>> preferred = new LinkedHashMap<>();
        preferred.put(name, selectors);
        return preferred;
    }

    private static Map<String, String> hoistPeers(boolean autoInstallPeers,
                                                  Map<String, Map<String, Selector>> preferred,
                                                  String peerName, String range) {
        List<Map.Entry<String, MissingPeerInfo>> missing = Collections.singletonList(
          new SimpleEntry<>(peerName, new MissingPeerInfo(range, false)));
        return ResolveDependencies.hoistPeers(autoInstallPeers, preferred, Collections.emptyList(), missing);
    }

    /**
     * hoistPeers.test.ts of 11.28.12 (pnpm/pnpm#18016): the versions the install resolved, then the importer's pin,
     * then the highest the lock holds.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
      "11.28.12, none, *, 1.0.0", "11.28.12, 2.0.0, *, 2.0.0", "11.28.12, 1.0.0 2.0.0, *, 2.0.0",
      "11.28.12, none, ^2.0.0, 2.0.0", "11.28.11, none, *, 2.0.0"})
    void anImportersPinOfARequiredPeerIsAFallbackForResolvedVersionsFrom112812(
      String release, @Nullable String resolved, String range, String expected) {
        Set<String> lockfileOnly = new HashSet<>(Arrays.asList("1.0.0", "2.0.0"));
        if (resolved != null) {
            lockfileOnly.removeAll(Arrays.asList(resolved.split(" ")));
        }
        assertThat(hoistPinnedPeer(release, range, lockfileOnly, peer -> Collections.singleton("1.0.0")))
          .containsExactly(entry("peer", expected));
    }

    @Test
    void anImportersPinsAreNotReadWhereAResolvedVersionSatisfiesThePeer() {
        assertThat(hoistPinnedPeer("11.28.12", "*", Collections.emptySet(), peer -> {
            throw new AssertionError("unexpected importer pin lookup");
        })).containsExactly(entry("peer", "2.0.0"));
    }

    private static Map<String, String> hoistPinnedPeer(String release, String range, Set<String> lockfileOnly,
                                                       Function<String, @Nullable Set<String>> lockedVersions) {
        Map<String, Map<String, Selector>> preferred = preferred("peer", "1.0.0", Selector.of("version"));
        preferred.get("peer").put("2.0.0", Selector.of("version"));
        return ResolveDependencies.hoistPeers(true, preferred, Collections.emptyList(), Collections.singletonList(
            new SimpleEntry<>("peer", new MissingPeerInfo(range, false))), null,
          Collections.singletonMap("peer", lockfileOnly), lockedVersions, PnpmRelease.of(release));
    }
}
