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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.LockFileRegeneration.Kind;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.LockScenario;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Pnpm9Test {

    /**
     * The supported pnpm 9 releases without native recordings of their own, each with the recorded release whose
     * recordings test it: no question of {@link PnpmRelease} tells them apart
     * ({@link #anAliasAnswersEveryQuestionAsItsRecording}).
     */
    private static final Map<String, String> RECORDED_AS = Map.ofEntries(
      // v9.0.0..v9.0.3: lockfile v6 conversion (refused), the dependency graph's installable flags (node_modules only),
      // a hint to ERR_PNPM_BAD_PM_VERSION, reporting
      Map.entry("9.0.1", "9.0.0"), Map.entry("9.0.2", "9.0.0"), Map.entry("9.0.3", "9.0.0"),
      // v9.0.5..v9.0.6: an up-to-date lockfile v6 and git IDs (refused), tests
      Map.entry("9.0.5", "9.0.6"),
      // v9.3.0..v9.4.0: package-manager-strict-version read (refused), the workspace patterns read in getConfig
      // (alike), braces 3.0.3 (brace patterns refused), the store's package content check (nothing fetched), reporting
      Map.entry("9.3.0", "9.4.0"),
      // v9.7.0..v9.7.1: npm-conf 2.3.1's environment hoist-pattern (refused), reporting
      Map.entry("9.7.0", "9.7.1"),
      // v9.9.0..v9.11.0: the peers cache shared across projects (no lock it changes), version-switch failures under
      // manage-package-manager-versions (refused), semver 7.6.3 and micromatch 4.0.8 (alike for the lock), reporting
      Map.entry("9.9.0", "9.10.0"), Map.entry("9.11.0", "9.10.0"),
      // v9.12.0..v9.12.2: cycles of workspace projects in a filtered lock (headless only), messages
      Map.entry("9.12.1", "9.12.0"), Map.entry("9.12.2", "9.12.0"),
      // v9.12.3..v9.13.0: a leaf's shared tree node, the parents of a missing peer (messages), the self-managed
      // switch (refused), reporting
      Map.entry("9.13.0", "9.12.3"),
      // v9.13.2..v9.15.0: another package manager under managed versions (refused), tarball URLs (refused), reporting
      Map.entry("9.13.2", "9.15.0"), Map.entry("9.14.0", "9.15.0"), Map.entry("9.14.1", "9.15.0"),
      Map.entry("9.14.2", "9.15.0"), Map.entry("9.14.3", "9.15.0"), Map.entry("9.14.4", "9.15.0"),
      // v9.15.1..v9.15.9: update --latest, catalogs of a filtered install (refused), semver 7.7.0 and fast-glob 3.3.3
      // (alike for the lock), a packageManager version that is not clean under manage-package-manager-versions
      // (refused), reporting
      Map.entry("9.15.1", "9.15.9"), Map.entry("9.15.2", "9.15.9"), Map.entry("9.15.3", "9.15.9"),
      Map.entry("9.15.4", "9.15.9"), Map.entry("9.15.5", "9.15.9"), Map.entry("9.15.6", "9.15.9"),
      Map.entry("9.15.7", "9.15.9"), Map.entry("9.15.8", "9.15.9")
    );

    static Stream<String> pnpm9Releases() {
        return PnpmReleases.all().stream().filter(r -> r.startsWith("9.") && PnpmReleases.isProven(r));
    }

    private static String recorded(String version) {
        return RECORDED_AS.getOrDefault(version, version);
    }

    private static PnpmScenarios.Scenario upgrade(String version) {
        String name = "pnpm" + recorded(version).replace(".", "") + "-upgrade";
        return PnpmScenarios.discover().stream()
          .filter(s -> s.getName().equals(name))
          .findFirst().orElseThrow(() -> new AssertionError("no scenario " + name));
    }

    // the recording's inputs as a project that names the release it is replayed as, which its recording names
    private static PnpmLockRegenerator.Inputs pinnedTo(PnpmLockRegenerator.Inputs inputs, String version) {
        String recorded = recorded(version);
        if (recorded.equals(version)) {
            return inputs;
        }
        String pin = "\"packageManager\": \"pnpm@" + recorded + "\"";
        assertThat(inputs.getManifests().get("")).contains(pin);
        Map<String, String> manifests = new LinkedHashMap<>();
        for (Map.Entry<String, String> manifest : inputs.getManifests().entrySet()) {
            manifests.put(manifest.getKey(), manifest.getValue().replace(pin,
              "\"packageManager\": \"pnpm@" + version + "\""));
        }
        return inputs.toBuilder().clearManifests().manifests(manifests).build();
    }

    @Test
    void everySupportedReleaseIsRecordedOrAliasedToARecording() {
        for (Map.Entry<String, String> alias : RECORDED_AS.entrySet()) {
            assertThat(PnpmReleases.isProven(alias.getKey())).as(alias.getKey()).isTrue();
            assertThat(RECORDED_AS).as(alias.getValue()).doesNotContainKey(alias.getValue());
        }
        for (String version : pnpm9Releases().collect(Collectors.toList())) {
            assertThat(PnpmScenarios.discover()).as(version)
              .filteredOn(s -> s.getName().startsWith("pnpm" + version.replace(".", "") + "-"))
              .hasSize(RECORDED_AS.containsKey(version) ? 0 : nativeRecordings(version));
        }
    }

    @Test
    void anAliasAnswersEveryQuestionAsItsRecording() {
        assertThat(Pnpm10Test.questionsTellingApart("9.0.0", "9.0.4")).containsExactlyInAnyOrder(
          "ignoresTheEnginesPnpmOfDependencies", "replacesOnlyTheVersionOfALockedSpecifier");
        assertThat(Pnpm10Test.questionsTellingApart("9.0.4", "9.0.6")).containsExactlyInAnyOrder(
          "appendsTheLockedVersionToAnAliasWithoutOne", "hoistsAPrereleasePeerVersion");
        assertThat(Pnpm10Test.questionsTellingApart("9.0.6", "9.1.0"))
          .containsExactly("hoistsAnOptionalPeerInItsRanges");
        assertThat(Pnpm10Test.questionsTellingApart("9.1.0", "9.1.1"))
          .containsExactly("providesPeersUnderAnAliasedChildsName");
        assertThat(Pnpm10Test.questionsTellingApart("9.1.1", "9.1.2"))
          .containsExactly("readsALockedPackageFromItsSnapshot");
        assertThat(Pnpm10Test.questionsTellingApart("9.1.2", "9.1.3"))
          .containsExactly("resolvesTheRepeatedChildrenFirst");
        assertThat(Pnpm10Test.questionsTellingApart("9.1.3", "9.1.4")).isEmpty();
        assertThat(Pnpm10Test.questionsTellingApart("9.1.4", "9.2.0"))
          .containsExactly("comparesThePinnedPnpmVersionOnlyUnderStrictVersion");
        assertThat(Pnpm10Test.questionsTellingApart("9.2.0", "9.4.0"))
          .containsExactly("shortensAPeersSuffixLongerThanItsMaxLength");
        assertThat(Pnpm10Test.questionsTellingApart("9.4.0", "9.5.0"))
          .containsExactlyInAnyOrder("readsCatalogs", "takesTheProjectOutsideAWorkspaceAsAWorkspacePackage");
        assertThat(Pnpm10Test.questionsTellingApart("9.5.0", "9.6.0"))
          .containsExactlyInAnyOrder("resolvesCatalogsInOverrides", "failsAnOverrideSelectorAsParseOverridesDoes");
        assertThat(Pnpm10Test.questionsTellingApart("9.6.0", "9.7.1"))
          .containsExactlyInAnyOrder("parsesThePackageManagerInGetConfig", "installsThePeersOfHoistedOptionalPeers");
        assertThat(Pnpm10Test.questionsTellingApart("9.7.1", "9.8.0"))
          .containsExactly("skipsPlatformEntriesThatAreNoString");
        assertThat(Pnpm10Test.questionsTellingApart("9.8.0", "9.10.0"))
          .containsExactly("keepsAnInheritedPeerProviderTheChildMatches");
        assertThat(Pnpm10Test.questionsTellingApart("9.11.0", "9.12.0")).containsExactlyInAnyOrder(
          "settlesACyclicPeersPathAsItsNameAndVersion", "fetchesFullMetadataForTheRootManifestsLibc",
          "removesADependencyAnOverrideSetsToADash");
        assertThat(Pnpm10Test.questionsTellingApart("9.12.2", "9.12.3"))
          .containsExactly("readsAPackageManagerWithoutAVersion");
        assertThat(Pnpm10Test.questionsTellingApart("9.13.0", "9.13.2"))
          .containsExactly("findsPeerCyclesAmongAliases");
        assertThat(Pnpm10Test.questionsTellingApart("9.15.0", "9.15.1"))
          .containsExactly("leavesOutAPackageAsItsOwnPeer");
        for (Map.Entry<String, String> alias : RECORDED_AS.entrySet()) {
            assertThat(Pnpm10Test.questionsTellingApart(alias.getKey(), alias.getValue())).as(alias.getKey()).isEmpty();
        }
    }

    @Test
    void supportsOnlyTheRecordedPnpm9Releases() {
        for (String version : pnpm9Releases().collect(Collectors.toList())) {
            assertThat(PnpmReleases.runs(version)).hasToString(version);
        }
        for (String version : new String[]{"7.33.0", "9.13.1", "^9.0.0"}) {
            assertThatThrownBy(() -> PnpmReleases.installs(version)).isInstanceOf(CannotKnow.class);
        }
    }

    @ParameterizedTest
    @MethodSource("pnpm9Releases")
    void reproducesNativeRecordings(String version) {
        String prefix = "pnpm" + recorded(version).replace(".", "") + "-";
        int count = 0;
        for (PnpmScenarios.Scenario scenario : PnpmScenarios.discover()) {
            if (!scenario.getName().startsWith(prefix)) {
                continue;
            }
            count++;
            ScenarioRegistry registry = new ScenarioRegistry(scenario, "after");
            Result result = new PnpmLockRegenerator(pinnedTo(PnpmScenarioTest.inputs(scenario, scenario.file("before"),
              scenario.otherLocks(LockScenario.Phase.BEFORE), version), version), registry).regenerate();
            assertThat(result.isSuccess()).as(scenario.getName() + ": " + result.getErrorMessage()).isTrue();
            assertThat(result.getLockFileContent()).as(scenario.getName()).isEqualTo(scenario.file("after"));
        }
        assertThat(count).isGreaterThanOrEqualTo(nativeRecordings(version));
    }

    // the 8 native scenarios but catalog-workspace before catalogs (9.5.0), and registry-alias where its locked alias
    // is requested by its own name (before 9.0.4), whose edits the release fails
    private static int nativeRecordings(String version) {
        PnpmRelease release = PnpmRelease.of(version);
        return 8 - (release.readsCatalogs() ? 0 : 1) - (release.replacesOnlyTheVersionOfALockedSpecifier() ? 0 : 1);
    }

    /**
     * The project's packageExtensions, as pnpm checksums them in the lock: from 10.0.0 (pnpm/pnpm#8533) the sha256 of
     * their object-hash; before, the md5 hex of their deep-sorted JSON.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.9", "10.0.0"})
    void aPackageExtensionsChecksum(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-extensions-checksum", version);
    }

    /**
     * A peer suffix longer than peers-suffix-max-length, as pnpm hashed it: from 10.0.0 the sha256 hex; before, the
     * md5 in base32.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.9", "10.0.0"})
    void aLongPeerSuffix(String version) {
        PnpmRecording.assertRecorded("pnpm9/peer-suffix-hash", version);
    }

    /**
     * eslint-import-resolver-vite below 2.0.1, whose dependencies @yarnpkg/extensions 2.0.3 adds from 10.0.0; pnpm 9's
     * 2.0.1 has no entry for it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.9", "10.0.0"})
    void theCompatibilityDatabase(String version) {
        PnpmRecording.assertRecorded("pnpm9/compat-db-eslint-import-resolver-vite", version);
    }

    /**
     * A package that names itself among its peerDependencies, as pnpm resolved it: from 9.15.1 (pnpm/pnpm#8892) no
     * peer of itself; before, a peer its lock entry lists and its snapshot resolves to itself.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.1", "10.0.0"})
    void aPackageThatIsItsOwnPeer(String version) {
        PnpmRecording.assertRecorded("pnpm9/self-peer", version);
    }

    /**
     * A project peer that is no range, as pnpm took it: from 10.0.0 (pnpm/pnpm#8942) an invalid peer; before, a
     * dependency auto-install-peers installs.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.9", "10.0.0"})
    void aProjectPeerThatIsNoRange(String version) {
        PnpmRecording.assertRecorded("pnpm9/project-peer-not-a-range", version);
    }

    /**
     * A packageManager that names no version, as pnpm read it: before 9.7.0 a project's manifest check reads it, from
     * 9.7.0 (pnpm/pnpm#8363) getConfig, whose TypeError fails every command until 9.12.3 (pnpm/pnpm#8697) reads it as
     * a name.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.6.0", "9.7.0", "9.12.0", "9.12.2", "9.12.3", "9.15.9"})
    void aPackageManagerWithoutAVersion(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-manager-without-version", version);
    }

    /**
     * Another package manager without a version: rejected before 9.7.0, a TypeError from 9.7.0 (pnpm/pnpm#8363).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.6.0", "9.7.0", "9.12.0"})
    void anotherPackageManagerWithoutAVersion(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-manager-yarn-without-version", version);
    }

    /**
     * A workspace whose root pins another package manager: before 9.7.0 the projects of a workspace are read without
     * package-manager-strict, so pnpm warns; from 9.7.0 (pnpm/pnpm#8363) it rejects the pin.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.6.0", "9.7.0", "9.12.0"})
    void anotherPackageManagerInAWorkspace(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-manager-other-in-a-workspace", version);
    }

    /**
     * An optional peer hoisted from one project, whose own peer another project's dependency names: from 9.7.0
     * (pnpm/pnpm#8330) pnpm installs the peers of a hoisted optional peer too; before, it hoists optional peers once.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.6.0", "9.7.0", "9.12.0"})
    void thePeersOfAHoistedOptionalPeer(String version) {
        PnpmRecording.assertRecorded("pnpm9/optional-peer-peers", version);
    }

    /**
     * A dependency whose cpu lists null: a TypeError before 9.8.0; from 9.8.0 (pnpm/pnpm#8431) pnpm skips the entries
     * that are no string.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.7.1", "9.8.0", "9.12.0"})
    void aPlatformListWithNull(String version) {
        PnpmRecording.assertRecorded("pnpm9/platform-null-entry", version);
    }

    /**
     * An optional dependency whose os is an object: not installable before 9.8.0, so locked and skipped; from 9.8.0
     * (pnpm/pnpm#8431) a failure the optional dependency is left out of the lock for.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.7.1", "9.8.0", "9.12.0"})
    void aPlatformThatIsNoList(String version) {
        PnpmRecording.assertRecorded("pnpm9/platform-object", version);
    }

    /**
     * A dependency whose engines.pnpm the running release does not satisfy, under engine-strict:
     * ERR_PNPM_UNSUPPORTED_ENGINE before 9.0.4; installed from 9.0.4 (pnpm/pnpm#7968).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.5.0"})
    void aDependencysEnginesPnpmUnderEngineStrict(String version) {
        PnpmRecording.assertRecorded("pnpm9/engines-pnpm-strict", version);
    }

    /**
     * An optional dependency whose engines.pnpm the running release does not satisfy, with a child no version
     * satisfies: left out with its child before 9.0.4; ERR_PNPM_NO_MATCHING_VERSION from 9.0.4 (pnpm/pnpm#7968).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.5.0"})
    void anOptionalDependencysEnginesPnpm(String version) {
        PnpmRecording.assertRecorded("pnpm9/engines-pnpm-optional", version);
    }

    /**
     * A locked npm: alias with a range, which before 9.0.4 takes the locked version as its whole specifier and so is
     * requested by its alias: ERR_PNPM_FETCH_404; from 9.0.4 the aliased package (pnpm/pnpm#7967).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.5.0"})
    void aLockedAlias(String version) {
        PnpmRecording.assertRecorded("pnpm9/locked-alias", version);
    }

    /**
     * A locked npm: alias without a version: ERR_PNPM_FETCH_404 before 9.0.5, whose replaceVersionInPref appends the
     * locked version to it (pnpm/pnpm#7982).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.0.6", "9.5.0"})
    void aLockedAliasWithoutAVersion(String version) {
        PnpmRecording.assertRecorded("pnpm9/locked-alias-without-version", version);
    }

    /**
     * A locked dist-tag that has moved, which stays at the locked version before 9.0.4 and follows the tag from 9.0.4
     * (pnpm/pnpm#7967).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.5.0"})
    void aLockedDistTag(String version) {
        PnpmRecording.assertRecorded("pnpm9/locked-dist-tag", version);
    }

    /**
     * A missing required peer whose only other version is a prerelease, which pnpm hoists at the highest stable version
     * before 9.0.5 and at the prerelease from 9.0.5 (pnpm/pnpm#7981).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.0.6", "9.5.0"})
    void aPrereleasePeer(String version) {
        PnpmRecording.assertRecorded("pnpm9/prerelease-peer", version);
    }

    /**
     * A missing optional peer whose only preferred version is outside its range, which pnpm hoists before 9.1.0 and
     * leaves out from 9.1.0 (pnpm/pnpm#8028).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.6", "9.1.0", "9.5.0"})
    void anOptionalPeerOutsideItsRange(String version) {
        PnpmRecording.assertRecorded("pnpm9/optional-peer-range", version);
    }

    /**
     * A sibling aliased to a peer's name, which provides that peer before 9.1.1 and not from 9.1.1 (pnpm/pnpm#8060).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.1.0", "9.1.1", "9.5.0"})
    void anAliasedSiblingOfAPeersName(String version) {
        PnpmRecording.assertRecorded("pnpm9/aliased-peer-provider", version);
    }

    /**
     * A project outside a workspace pinning another pnpm version: ERR_PNPM_BAD_PM_VERSION before 9.2.0, which only
     * compares it under package-manager-strict-version (pnpm/pnpm#8166); installed by the release it pins.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.0.4", "9.1.4", "9.2.0", "9.5.0"})
    void aPinOfAnotherPnpmVersion(String version) {
        PnpmRecording.assertRecorded("pnpm9/pinned-pnpm-version", version);
    }

    /**
     * A workspace pinning another pnpm version, which pnpm 9 only warns of.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.4", "9.1.4", "9.2.0"})
    void aPinOfAnotherPnpmVersionInAWorkspace(String version) {
        PnpmRecording.assertRecorded("pnpm9/pinned-pnpm-version-workspace", version);
    }

    /**
     * A project pinning a range of pnpm versions, which before 9.2.0 no version equals: ERR_PNPM_BAD_PM_VERSION.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.0.0", "9.1.4", "9.2.0"})
    void aPinOfARangeOfPnpmVersions(String version) {
        PnpmRecording.assertRecorded("pnpm9/pinned-pnpm-range", version);
    }

    /**
     * A packageManager of pnpm without a version, which before 9.2.0 fails with a TypeError, in a workspace or not.
     */
    @ParameterizedTest
    @CsvSource({"pnpm9/pnpm-without-version, 9.0.0", "pnpm9/pnpm-without-version, 9.1.4",
      "pnpm9/pnpm-without-version, 9.2.0", "pnpm9/pnpm-without-version-workspace, 9.0.0",
      "pnpm9/pnpm-without-version-workspace, 9.2.0"})
    void pnpmWithoutAVersion(String recording, String version) {
        PnpmRecording.assertRecorded(recording, version);
    }

    /**
     * A workspace project's packageManager of pnpm without a version, which reading its manifest splits before 9.2.0,
     * as cannot-know.
     */
    @ParameterizedTest
    @CsvSource({"9.1.4, true", "9.2.0, false"})
    void refusesAProjectsPnpmWithoutAVersionBefore920(String version, boolean refused) {
        // given
        PnpmScenarios.Scenario scenario = upgrade(version);
        PnpmLockRegenerator.Inputs inputs = PnpmScenarioTest.inputs(scenario, scenario.file("before"),
          Collections.emptyMap(), version);
        Map<String, String> manifests = new LinkedHashMap<>(pinnedTo(inputs, version).getManifests());
        manifests.put("packages/a", "{\"name\": \"a\", \"packageManager\": \"pnpm\"}");

        // when
        Result result = new PnpmLockRegenerator(pinnedTo(inputs, version).toBuilder().clearManifests()
          .manifests(manifests).build(), new ScenarioRegistry(scenario, "after")).regenerate();

        // then
        assertThat(result.getFailure() != null && result.getFailure().getDetail().contains("without a version"))
          .as(String.valueOf(result.getFailure())).isEqualTo(refused);
    }

    /**
     * A peers suffix longer than 1000 characters, which pnpm hashes from 9.3.0 (pnpm/pnpm#8177); before, it keeps it
     * whole.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.2.0", "9.3.0", "9.4.0", "9.5.0"})
    void aLongPeersSuffix(String version) {
        PnpmRecording.assertRecorded("pnpm9/long-peers-suffix", version);
    }

    /**
     * A project outside a workspace that depends on itself as {@code workspace:*}: ERR_PNPM_WORKSPACE_PKG_NOT_FOUND
     * before 9.5.0; a link to itself from 9.5.0 (pnpm/pnpm#8248).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.2.0", "9.4.0", "9.5.0"})
    void aProjectOutsideAWorkspaceOnItself(String version) {
        PnpmRecording.assertRecorded("pnpm9/workspace-self", version);
    }

    /**
     * A project outside a workspace that depends on its own name under link-workspace-packages, which the registry
     * resolves before 9.5.0 and the project itself from 9.5.0 (pnpm/pnpm#8248).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.2.0", "9.4.0", "9.5.0"})
    void aProjectOutsideAWorkspaceLinkingItself(String version) {
        PnpmRecording.assertRecorded("pnpm9/linked-self", version);
    }

    /**
     * A {@code catalog:} dependency, which pnpm resolves from the workspace's catalog from 9.5.0 (pnpm/pnpm#8122).
     */
    @Test
    void aCatalogDependency() {
        PnpmRecording.assertRecorded("pnpm9/catalog-dependency", "9.5.0");
    }

    /**
     * A {@code catalog:} dependency before 9.5.0, which pnpm takes to the resolvers, as cannot-know.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.2.0", "9.4.0"})
    void refusesACatalogDependencyBefore950(String version) {
        // when
        Result result = PnpmRecording.of("pnpm9/catalog-dependency").regenerate(version);

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).as(result.getFailure().getDetail()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("a catalog: dependency");
    }

    /**
     * What pnpm does not read before the release that brought it, as cannot-know: the workspace's catalogs and a lock
     * of them before 9.5.0, peers-suffix-max-length and a lock of it before 9.3.0.
     */
    @ParameterizedTest
    @CsvSource({
      "9.2.0, catalogs, true", "9.4.0, catalogs, true", "9.5.0, catalogs, false",
      "9.2.0, peersSuffixMaxLength, true", "9.4.0, peersSuffixMaxLength, false"
    })
    void refusesWhatThisReleaseDoesNotRead(String version, String setting, boolean refused) {
        // given
        PnpmScenarios.Scenario scenario = upgrade(version);
        PnpmLockRegenerator.Inputs inputs = pinnedTo(PnpmScenarioTest.inputs(scenario, scenario.file("before"),
          Collections.emptyMap(), version), version);
        String lock = scenario.file("before");
        PnpmLockRegenerator.Inputs[] read = "catalogs".equals(setting) ? new PnpmLockRegenerator.Inputs[]{
          inputs.toBuilder().files(Map.of("pnpm-workspace.yaml", "packages: ['.']\ncatalog:\n  is-odd: ^3.0.0\n"))
            .build(),
          inputs.toBuilder().lock(lock + "\ncatalogs:\n  default:\n    is-odd:\n      specifier: ^3.0.0\n" +
                                  "      version: 3.0.1\n").build()
        } : new PnpmLockRegenerator.Inputs[]{
          inputs.toBuilder().files(Map.of(".npmrc", "peers-suffix-max-length=1000\n")).build(),
          inputs.toBuilder().lock(lock.replace("settings:\n", "settings:\n  peersSuffixMaxLength: 1000\n")).build()
        };

        for (PnpmLockRegenerator.Inputs each : read) {
            // when
            Result result = new PnpmLockRegenerator(each, new ScenarioRegistry(scenario, "after")).regenerate();

            // then
            if (refused) {
                assertThat(result.getFailure()).isNotNull();
                assertThat(result.getFailure().getKind()).as(result.getFailure().getDetail())
                  .isEqualTo(Kind.CANNOT_KNOW);
                assertThat(result.getFailure().getDetail()).contains("does not");
            } else {
                assertThat(result.getFailure()).isNull();
            }
        }
    }

    /**
     * An override whose selector does not parse: ERR_PNPM_INVALID_OVERRIDES_SELECTOR before 9.6.0;
     * ERR_PNPM_INVALID_SELECTOR from 9.6.0 (pnpm/pnpm#8321).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.6.0", "9.12.0"})
    void anOverrideSelectorThatDoesNotParse(String version) {
        PnpmRecording.assertRecorded("pnpm9/override-selector", version);
    }

    /**
     * An override to {@code catalog:}, which pnpm resolves from the catalog from 9.6.0 (pnpm/pnpm#8321).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.6.0", "9.12.0"})
    void anOverrideToTheCatalog(String version) {
        PnpmRecording.assertRecorded("pnpm9/catalog-override", version);
    }

    /**
     * An override to {@code catalog:} before 9.6.0, which the lock records as given and the overridden dependency takes
     * to the resolvers, as cannot-know.
     */
    @Test
    void refusesAnOverrideToTheCatalogBefore960() {
        // when
        Result result = PnpmRecording.of("pnpm9/catalog-override").regenerate("9.5.0");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).as(result.getFailure().getDetail()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("an override to a catalog");
    }

    /**
     * A project whose packageManager is no string, which reading its manifest splits before 9.7.0, as cannot-know.
     */
    @ParameterizedTest
    @CsvSource({"9.5.0, true", "9.6.0, true", "9.7.1, false"})
    void refusesAPackageManagerThatIsNoStringBefore970(String version, boolean refused) {
        // given
        PnpmScenarios.Scenario scenario = upgrade(version);
        PnpmLockRegenerator.Inputs inputs = PnpmScenarioTest.inputs(scenario, scenario.file("before"),
          Collections.emptyMap(), version);
        Map<String, String> manifests = new LinkedHashMap<>(pinnedTo(inputs, version).getManifests());
        manifests.put("packages/a", "{\"name\": \"a\", \"packageManager\": 1}");

        // when
        Result result = new PnpmLockRegenerator(pinnedTo(inputs, version).toBuilder().clearManifests()
          .manifests(manifests).build(), new ScenarioRegistry(scenario, "after")).regenerate();

        // then
        assertThat(result.getFailure() != null && result.getFailure().getDetail().contains("no string"))
          .as(String.valueOf(result.getFailure())).isEqualTo(refused);
    }

    /**
     * A dependency's child that matches the peer provider its parent inherited: from 9.9.0 (pnpm/pnpm#8457) the
     * inherited provider stays; before, the child replaces it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.8.0", "9.9.0", "9.12.0"})
    void aChildMatchingTheInheritedPeerProvider(String version) {
        PnpmRecording.assertRecorded("pnpm9/inherited-peer-provider", version);
    }

    /**
     * A package that is a peer of its own dependency through an alias: from 9.12.0 (pnpm/pnpm#8584) the nodes waiting
     * on a cyclic peer take its name and version; before, its dependency path.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.9.0", "9.11.0", "9.12.0"})
    void aCyclicPeerThroughAnAlias(String version) {
        PnpmRecording.assertRecorded("pnpm9/cyclic-peer-alias", version);
    }

    /**
     * A dependency with libc under the root's supportedArchitectures.libc: from 9.12.0 (pnpm/pnpm#8569) pnpm fetches
     * full metadata, whose libc it locks; before, abbreviated metadata, which has none.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.11.0", "9.12.0"})
    void libcUnderTheRootsSupportedArchitectures(String version) {
        PnpmRecording.assertRecorded("pnpm9/libc-full-metadata", version);
    }

    /**
     * An os of negations alone, which pnpm refuses under several supportedArchitectures until 11.0.2
     * (pnpm/pnpm#11375).
     */
    @Test
    void aNegatedOsOfSeveralArchitectures() {
        PnpmRecording.assertRecorded("pnpm9/negated-os-of-several-architectures", "9.15.9");
    }

    /**
     * A named catalog that is null, whose entries pnpm fails to read from 9.5.0 on, the first release with catalogs.
     */
    @Test
    void aNamedCatalogThatIsNull() {
        PnpmRecording.assertRecorded("pnpm9/null-named-catalog", "9.5.0");
    }

    /**
     * An override to {@code -}: from 9.12.0 (pnpm/pnpm#8576) it removes the dependency; before, a dist-tag that does
     * not exist.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.5.0", "9.11.0", "9.12.0"})
    void anOverrideToADash(String version) {
        PnpmRecording.assertRecorded("pnpm9/override-dash", version);
    }

    /**
     * A cycle of peers below a dependency, which pnpm cut alike whether it found its cycles among dependency tree
     * nodes (before 9.13.1, pnpm/pnpm#8755) or aliases (from 9.13.2, pnpm/pnpm#8760).
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.12.0", "9.12.3", "9.13.0", "9.13.2", "9.15.9"})
    void aCycleOfPeers(String version) {
        PnpmRecording.assertRecorded("pnpm9/peer-cycle", version);
    }

    /**
     * A packageManager pin of another pnpm release, which pnpm 9 run directly neither switches to nor checks.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.9"})
    void aPinOfAnotherPnpmRelease(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-manager-other-pnpm", version);
    }

    /**
     * A packageManager pin of another package manager, which pnpm 9 rejects.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.15.0", "9.15.9"})
    void aPinOfAnotherPackageManager(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-manager-yarn", version);
    }

    /**
     * {@code pnpm add} of a dependency the default catalog holds, as real pnpm saved it: from 10.0.0 (pnpm/pnpm#8870)
     * {@code catalog:}; before, the specifier as given.
     */
    @ParameterizedTest
    @CsvSource({"9.15.0, ^1.0.0", "9.15.9, ^1.0.0", "10.0.0, catalog:"})
    void addingADependencyOfTheDefaultCatalog(String version, String saved) {
        // given
        Map<String, Object> workspace = Map.of("catalog", Map.of("is-positive", "^1.0.0"));

        // when
        Install.Saved result = Install.installSome("is-positive", "^1.0.0", workspace, PnpmRelease.of(version));

        // then
        assertThat(result.getBareSpecifier()).isEqualTo(saved);
    }

    /**
     * The inputs pnpm 9 reads otherwise than any release the port follows: its npm-conf's defaults from NODE_ENV and
     * COREPACK_ENABLE_STRICT, the package manager settings of a release that does not switch by default, a lockfile
     * v6 it converts and a lock of a setting it does not have.
     */
    @ParameterizedTest
    @MethodSource("pnpm9Releases")
    void refusesWhatPnpm9ReadsOtherwise(String version) {
        PnpmScenarios.Scenario scenario = upgrade(version);
        PnpmLockRegenerator.Inputs inputs = PnpmScenarioTest.inputs(scenario, scenario.file("before"),
          Collections.emptyMap(), version);
        String lock = scenario.file("before");
        for (PnpmLockRegenerator.Inputs refused : new PnpmLockRegenerator.Inputs[]{
          inputs.toBuilder().env(Map.of("NODE_ENV", "production")).build(),
          inputs.toBuilder().env(Map.of("COREPACK_ENABLE_STRICT", "0")).build(),
          inputs.toBuilder().files(Map.of(".npmrc", "manage-package-manager-versions=true\n")).build(),
          inputs.toBuilder().files(Map.of(".npmrc", "package-manager-strict-version=true\n")).build(),
          inputs.toBuilder().lock(lock.replace("lockfileVersion: '9.0'", "lockfileVersion: '6.0'")).build(),
          inputs.toBuilder().lock(lock.replace("settings:\n", "settings:\n  injectWorkspacePackages: true\n")).build()
        }) {
            Result result = new PnpmLockRegenerator(pinnedTo(refused, version),
              new ScenarioRegistry(scenario, "after")).regenerate();
            assertThat(result.getFailure()).as(version).isNotNull();
            assertThat(result.getFailure().getKind()).as(result.getFailure().getDetail()).isEqualTo(Kind.CANNOT_KNOW);
            assertThat(result.getFailure().getDetail()).contains("pnpm 9 native profile");
        }
    }
}
