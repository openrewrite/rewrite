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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * installing/deps-resolver/test/lockedPeerVersions.test.ts of pnpm 11.28.7 and 11.28.12.
 */
class LockedPeerVersionsTest {

    private static final String HASH = "0123456789abcdef0123456789abcdef";

    @Test
    void anExplicitSuffixPinsItsProvidersAndTheirs() {
        Map<String, Set<String>> expected = new LinkedHashMap<>();
        expected.put("b", Collections.singleton("2.0.0"));
        expected.put("c", Collections.singleton("1.0.0"));
        assertThat(lockedPeerVersions("1.0.0(b@2.0.0(c@1.0.0))", "", "")).isEqualTo(expected);
    }

    @Test
    void aPeerAnNpmAliasProvidesIsPinnedUnderTheDeclaredName() {
        assertThat(lockedPeerVersions("1.0.0(provider@1.0.0)",
          "  a@1.0.0:\n" +
          "    resolution: {integrity: sha512-a}\n" +
          "    peerDependencies:\n" +
          "      peer: npm:provider@1\n",
          "  a@1.0.0(provider@1.0.0):\n" +
          "    dependencies:\n" +
          "      peer: provider@1.0.0\n"))
          .isEqualTo(Collections.singletonMap("peer", Collections.singleton("1.0.0")));
    }

    @Test
    void aHashedSuffixPinsTheProvidersItsSnapshotEdgesName() {
        assertThat(lockedPeerVersions("1.0.0(" + HASH + ")",
          "  a@1.0.0:\n" +
          "    resolution: {integrity: sha512-a}\n" +
          "    peerDependencies:\n" +
          "      peer: ^2.0.0\n",
          "  a@1.0.0(" + HASH + "):\n" +
          "    dependencies:\n" +
          "      peer: 2.0.0\n" +
          "      other: 1.0.0\n"))
          .isEqualTo(Collections.singletonMap("peer", Collections.singleton("2.0.0")));
    }

    @Test
    void aHashedSuffixIgnoresATransitivePeerThatAChildResolvedFromItsOwnDependencies() {
        assertThat(lockedPeerVersions("1.0.0(" + HASH + ")",
          "  a@1.0.0:\n" +
          "    resolution: {integrity: sha512-a}\n" +
          "  child@1.0.0:\n" +
          "    resolution: {integrity: sha512-child}\n" +
          "    peerDependencies:\n" +
          "      peer: ^2.0.0\n" +
          "  own-dep-child@1.0.0:\n" +
          "    resolution: {integrity: sha512-own}\n" +
          "    peerDependencies:\n" +
          "      peer: ^1.0.0\n",
          "  a@1.0.0(" + HASH + "):\n" +
          "    dependencies:\n" +
          "      child: 1.0.0(peer@2.0.0)\n" +
          "      own-dep-child: 1.0.0\n" +
          "    transitivePeerDependencies:\n" +
          "      - peer\n" +
          "  child@1.0.0(peer@2.0.0):\n" +
          "    dependencies:\n" +
          "      peer: 2.0.0\n" +
          "  own-dep-child@1.0.0:\n" +
          "    dependencies:\n" +
          "      peer: 1.0.0\n"))
          .isEqualTo(Collections.singletonMap("peer", Collections.singleton("2.0.0")));
    }

    @Test
    void aDependencyNamedAfterAnObjectPrototypeMemberIsNoPeer() {
        assertThat(lockedPeerVersions("1.0.0(" + HASH + ")",
          "  a@1.0.0:\n" +
          "    resolution: {integrity: sha512-a}\n" +
          "    peerDependencies: {}\n",
          "  a@1.0.0(" + HASH + "):\n" +
          "    dependencies:\n" +
          "      constructor: 1.0.0\n"))
          .isEmpty();
    }

    private static Map<String, Set<String>> lockedPeerVersions(String version, String packages, String snapshots) {
        return LockedPeerVersions.getImporterLockedPeerVersions(lockfile(version, packages, snapshots), ".");
    }

    private static LockfileObject lockfile(String version, String packages, String snapshots) {
        String lock = "lockfileVersion: '9.0'\n\nimporters:\n  .:\n    dependencies:\n      a:\n" +
                      "        specifier: 1.0.0\n        version: " + version + "\n" +
                      (packages.isEmpty() ? "" : "\npackages:\n" + packages) +
                      (snapshots.isEmpty() ? "" : "\nsnapshots:\n" + snapshots);
        return LockfileReader.read(lock).getLockfile();
    }

    /**
     * 11.28.12's: a provider whose own suffix the dep path leaves out, as peer cycles are, gives its peers too, where
     * the dep path names no other version of them.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {"none, 1.0.0, 4.0.0", "1.0.0, 1.0.0, 4.0.0", "3.0.0, 3.0.0, none"})
    void recoversATruncatedTransitiveProviderWithoutReplacingAnEncodedPin(
      @Nullable String encodedNested, String nested, @Nullable String deep) {
        String version = "1.0.0(peer@2.0.0)" + (encodedNested == null ? "" : "(nested@" + encodedNested + ")");
        Map<String, Set<String>> expected = new LinkedHashMap<>();
        expected.put("peer", Collections.singleton("2.0.0"));
        expected.put("nested", Collections.singleton(nested));
        if (deep != null) {
            expected.put("deep", Collections.singleton(deep));
        }
        assertThat(LockedPeerVersions.getImporterLockedPeerVersions(lockfile(version,
            "  child@1.0.0:\n" +
            "    resolution: {integrity: sha512-child}\n" +
            "    peerDependencies:\n" +
            "      peer: '*'\n" +
            "  peer@2.0.0:\n" +
            "    resolution: {integrity: sha512-peer}\n" +
            "    peerDependencies:\n" +
            "      nested: '*'\n",
            "  a@" + version + ":\n" +
            "    dependencies:\n" +
            "      child: 1.0.0(peer@2.0.0)\n" +
            "    transitivePeerDependencies:\n" +
            "      - peer\n" +
            "  child@1.0.0(peer@2.0.0):\n" +
            "    dependencies:\n" +
            "      peer: 2.0.0(nested@1.0.0)\n" +
            "  peer@2.0.0(nested@1.0.0):\n" +
            "    dependencies:\n" +
            "      nested: 1.0.0(deep@4.0.0)\n"), ".", Collections.emptyMap())).isEqualTo(expected);
    }

    @Test
    void aNewImporterTakesEveryPackagesPinsButNoDependencyThatIsNoPeer() {
        LockfileObject lockfile = lockfile("1.0.0",
          "  owner@1.0.0:\n" +
          "    resolution: {integrity: sha512-owner}\n" +
          "    peerDependencies:\n" +
          "      ordinary: '*'\n" +
          "      peer: '*'\n",
          "  owner@1.0.0(patch_hash=abc)(" + HASH + "):\n" +
          "    dependencies:\n" +
          "      ordinary: 1.0.0\n" +
          "      peer: 2.0.0\n");
        Map<String, Set<String>> takenPeers = Collections.singletonMap("owner@1.0.0(patch_hash=abc)",
          Collections.singleton("peer"));
        assertThat(LockedPeerVersions.getImporterLockedPeerVersions(lockfile, null, takenPeers))
          .isEqualTo(Collections.singletonMap("peer", Collections.singleton("2.0.0")));
        assertThat(LockedPeerVersions.getImporterLockedPeerVersions(lockfile, ".", takenPeers)).isEmpty();
    }
}
