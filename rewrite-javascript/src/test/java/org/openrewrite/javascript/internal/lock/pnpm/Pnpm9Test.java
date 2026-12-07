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
              .hasSize(RECORDED_AS.containsKey(version) ? 0 : 8);
        }
    }

    @Test
    void anAliasAnswersEveryQuestionAsItsRecording() {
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
        for (String version : new String[]{"9.0.0", "9.11.0", "9.13.1", "^9.0.0"}) {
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
        assertThat(count).isGreaterThanOrEqualTo(8);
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
     * A packageManager that names no version, as pnpm read it: from 9.12.3 (pnpm/pnpm#8697) a name; before, a
     * TypeError that fails every command.
     */
    @ParameterizedTest
    @ValueSource(strings = {"9.12.0", "9.12.2", "9.12.3", "9.15.9"})
    void aPackageManagerWithoutAVersion(String version) {
        PnpmRecording.assertRecorded("pnpm9/package-manager-without-version", version);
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
