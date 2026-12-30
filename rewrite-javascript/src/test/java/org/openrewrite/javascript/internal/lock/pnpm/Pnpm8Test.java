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
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.LockFileRegeneration.Kind;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.CannotKnow;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What real pnpm 8 releases wrote over projects recorded against a stub registry
 * ({@code src/test/resources/pnpm/pnpm8/<name>/}): the lock-level settings and the package fields pnpm 8 records,
 * its peers, its config defaults and readPackage hook. A release of {@link PnpmReleases#PROVEN} without recordings
 * of its own is replayed by a recorded one it answers every question of {@link PnpmRelease} as.
 */
class Pnpm8Test {

    private static final Map<String, String> RECORDED_AS = Map.ofEntries(
      // v8.15.2..v8.15.3: autoInstallPeersFromHighestMatch in @pnpm/core only, no setting (#7654), the ip
      // dependency removed, overrides of pnpm's own package.json
      Map.entry("8.15.3", "8.15.2"),
      // v8.15.4..v8.15.5: the Node version of a headless install (#7801), the peer issues the reporter renders by
      // peerDependencyRules (the patched manifests leave none of them), runNpm's COREPACK_ENABLE_STRICT (#7747),
      // licenses; v8.15.3..v8.15.4's side-effects cache, store index and tar unpacking (#7705, #7708, #7694, #7677),
      // and a dependencies field a pnpmfile removes (#7704, pnpmfiles refused)
      Map.entry("8.15.4", "8.15.5"),
      // v8.15.6..v8.15.9: dlx (#7916, reverted), config get on arrays (#7917), the not built dependencies listed,
      // publish tags (#7862), tar, script-shell (#7945), bin scripts written in a race (#8126), the repository's own
      // lock (semver 7.6.2 and braces 3.0.3 of third-party packages, alike for the lock)
      Map.entry("8.15.7", "8.15.9"), Map.entry("8.15.8", "8.15.9")
    );

    static Stream<String> pnpm8Releases() {
        return PnpmReleases.all().stream().filter(r -> r.startsWith("8.") && PnpmReleases.isProven(r));
    }

    private static String recorded(String version) {
        return RECORDED_AS.getOrDefault(version, version);
    }

    private static Path recordings() {
        try {
            return Paths.get(Objects.requireNonNull(Pnpm8Test.class.getResource("/pnpm/pnpm8")).toURI());
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static List<String> recordingsOf(String version) {
        try (Stream<Path> dirs = Files.list(recordings())) {
            return dirs.filter(dir -> Files.isRegularFile(dir.resolve("outcomes/" + version + ".yaml")) ||
                                      Files.isRegularFile(dir.resolve("outcomes/" + version + ".err")))
              .map(dir -> "pnpm8/" + dir.getFileName())
              .sorted()
              .collect(Collectors.toList());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Stream<Arguments> recordingsAsAnAlias() {
        List<Arguments> out = new ArrayList<>();
        for (Map.Entry<String, String> alias : RECORDED_AS.entrySet()) {
            for (String recording : recordingsOf(alias.getValue())) {
                out.add(Arguments.of(alias.getKey(), recording));
            }
        }
        return out.stream();
    }

    @Test
    void everySupportedReleaseIsRecordedOrAliasedToARecording() {
        assertThat(pnpm8Releases()).containsExactly("8.0.0", "8.1.0", "8.1.1", "8.2.0", "8.3.0", "8.3.1", "8.4.0",
          "8.5.0", "8.5.1", "8.6.0", "8.6.1", "8.6.2", "8.6.3", "8.6.4", "8.6.5", "8.6.6",
          "8.6.7", "8.6.8", "8.6.9", "8.6.10", "8.6.11", "8.6.12", "8.7.0", "8.7.1", "8.7.2", "8.7.3", "8.7.4",
          "8.7.5", "8.7.6", "8.8.0", "8.9.0", "8.9.1", "8.9.2", "8.10.0", "8.10.1", "8.10.2", "8.10.3", "8.10.4",
          "8.10.5", "8.11.0", "8.12.0", "8.12.1", "8.13.0", "8.13.1", "8.14.0", "8.14.1", "8.14.2", "8.14.3", "8.15.0",
          "8.15.1", "8.15.2", "8.15.3", "8.15.4", "8.15.5", "8.15.6", "8.15.7", "8.15.8", "8.15.9");
        for (Map.Entry<String, String> alias : RECORDED_AS.entrySet()) {
            assertThat(PnpmReleases.isProven(alias.getKey())).as(alias.getKey()).isTrue();
            assertThat(RECORDED_AS).as(alias.getValue()).doesNotContainKey(alias.getValue());
        }
        for (String version : pnpm8Releases().collect(Collectors.toList())) {
            if (RECORDED_AS.containsKey(version)) {
                assertThat(recordingsOf(version)).as(version).isEmpty();
            } else {
                assertThat(recordingsOf(version)).as(version).isNotEmpty();
            }
        }
    }

    @Test
    void anAliasAnswersEveryQuestionAsItsRecording() {
        assertThat(Pnpm10Test.questionsTellingApart("8.15.5", "8.15.6"))
          .containsExactly("takesPeerDependenciesIntoTheProjectsGraph");
        assertThat(Pnpm10Test.questionsTellingApart("8.15.2", "8.15.5")).isEmpty();
        assertThat(Pnpm10Test.questionsTellingApart("8.15.6", "8.15.9")).isEmpty();
        for (Map.Entry<String, String> alias : RECORDED_AS.entrySet()) {
            assertThat(Pnpm10Test.questionsTellingApart(alias.getKey(), alias.getValue())).as(alias.getKey())
              .isEmpty();
        }
    }

    @Test
    void supportsOnlyTheProvenPnpm8Releases() {
        for (String version : pnpm8Releases().collect(Collectors.toList())) {
            assertThat(PnpmReleases.runs(version)).hasToString(version);
        }
        assertThatThrownBy(() -> PnpmReleases.runs("7.33.0")).isInstanceOf(CannotKnow.class);
    }

    @ParameterizedTest
    @MethodSource("recordingsAsAnAlias")
    void aRecordingReplayedAsAnAlias(String version, String recording) {
        PnpmRecording recorded = PnpmRecording.of(recording);
        Result result = recorded.regenerate(version);
        String lock = recorded.lock(recorded(version));
        if (lock != null) {
            assertThat(result.isSuccess()).as(result.getErrorMessage()).isTrue();
            assertThat(result.getLockFileContent()).isEqualTo(lock);
            return;
        }
        assertThat(result.getFailure()).as(result.getLockFileContent()).isNotNull();
        assertThat(result.getFailure().getKind()).isNotEqualTo(Kind.CANNOT_KNOW);
        String error = recorded.error(recorded(version));
        if (error != null) {
            assertThat(result.getFailure().getDetail()).contains(error);
        }
    }

    /**
     * A lock whose settings.autoInstallPeers the config no longer matches: from 8.6.0 (pnpm/pnpm#6557) an outdated
     * setting, resolved in full, which installs the missing peer; before, the lock is up to date, written as it was.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.5.1", "8.6.0", "8.6.2", "8.15.9"})
    void aLockOfAnotherAutoInstallPeers(String version) {
        PnpmRecording.assertRecorded("pnpm8/settings-compared", version);
    }

    /**
     * packageExtensions whose keys are not sorted: their checksum is the md5 of the JSON as it is before 8.6.10, of
     * the deep-sorted JSON from 8.6.10 (pnpm/pnpm#6839).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.9", "8.6.10", "8.15.9"})
    void aPackageExtensionsChecksum(String version) {
        PnpmRecording.assertRecorded("pnpm8/package-extensions-unsorted", version);
    }

    /**
     * A locked package the registry deprecated after the lock was written: pnpm 8 resolves no locked package and
     * reads its manifest from the tarball, which has no deprecated, so the lock keeps none.
     */
    @Test
    void aLockedPackageDeprecatedSince() {
        PnpmRecording.assertRecorded("pnpm8/locked-deprecated", "8.15.9");
    }

    /**
     * A locked package whose engines the running Node does not satisfy, under engine-strict: pnpm 8 checks no locked
     * package it does not resolve.
     */
    @Test
    void aLockedPackageOfAnotherEngine() {
        PnpmRecording.assertRecorded("pnpm8/locked-engines", "8.15.9");
    }

    /**
     * A package whose dependency a removed packageExtensions gave it: pnpm 8 keeps the dependencies its previous
     * snapshot records (pnpm/pnpm#7662), and the package they name.
     */
    @Test
    void aPackagesPreviousDependencies() {
        PnpmRecording.assertRecorded("pnpm8/previous-dependencies", "8.15.9");
    }

    /**
     * Packages with install scripts under onlyBuiltDependencies: pnpm 8 records the list and requiresBuild of the
     * packages it allows to build, an optional one whatever its scripts, until 9.0.0 (pnpm/pnpm#7710).
     */
    @Test
    void onlyBuiltDependencies() {
        PnpmRecording.assertRecorded("pnpm8/only-built", "8.15.9");
    }

    /**
     * The same packages under neverBuiltDependencies, which leaves out of requiresBuild the packages it names.
     */
    @Test
    void neverBuiltDependencies() {
        PnpmRecording.assertRecorded("pnpm8/never-built", "8.15.9");
    }

    /**
     * An empty onlyBuiltDependencies, which pnpm 8 records as it is and lets no package build.
     */
    @Test
    void anEmptyOnlyBuiltDependencies() {
        PnpmRecording.assertRecorded("pnpm8/no-built-lists", "8.15.9");
    }

    /**
     * A neverBuiltDependencies other than the lock's: an outdated setting, whose packages lose and gain requiresBuild.
     */
    @Test
    void aChangedNeverBuiltDependencies() {
        PnpmRecording.assertRecorded("pnpm8/built-list-changed", "8.15.9");
    }

    /**
     * An os of negations alone, which pnpm refuses under several supportedArchitectures until 11.0.2
     * (pnpm/pnpm#11375).
     */
    @Test
    void aNegatedOsOfSeveralArchitectures() {
        PnpmRecording.assertRecorded("pnpm8/negated-os-of-several-architectures", "8.15.9");
    }

    /**
     * ignoredOptionalDependencies, which pnpm reads from 9.0.0 (pnpm/pnpm#7714): pnpm 8 never reads it, keeping the
     * optional dependency and writing no list to the lock.
     */
    @Test
    void ignoredOptionalDependencies() {
        PnpmRecording.assertRecorded("pnpm8/ignored-optional", "8.15.9");
    }

    /**
     * A peer that has peers of its own: pnpm 8 suffixes each package with its peers' names and versions, flat, until
     * 9.0.0 nests the peer's own suffix (pnpm/pnpm#7606).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void aPeerSuffixIsFlat(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-suffix-flat", version);
    }

    /**
     * A missing peer another package provides, under auto-install-peers=false: pnpm 8 hoists no peer without
     * auto-install-peers, where 9.0.0 does under dedupe-peer-dependents (pnpm/pnpm#7841).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void aMissingPeerWithoutAutoInstallPeers(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-not-hoisted-without-auto-install-peers", version);
    }

    /**
     * A missing peer whose range a higher version in the graph does not satisfy: pnpm 8 hoists the peer at its range,
     * where 9.0.0 takes the highest version present (pnpm/pnpm#7812).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void aMissingPeerHoistedAtItsRange(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-hoisted-at-its-range", version);
    }

    /**
     * A missing optional peer another package provides: pnpm 8 neither tracks nor hoists an optional peer
     * (pnpm/pnpm#7830, #7837).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void aMissingOptionalPeer(String version) {
        PnpmRecording.assertRecorded("pnpm8/optional-peer-not-hoisted", version);
    }

    /**
     * A workspace project's range another project satisfies: link-workspace-packages defaults to true in pnpm 8,
     * which links it (pnpm/pnpm#7485).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void aWorkspaceProjectLinkedByDefault(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-linked-by-default", version);
    }

    /**
     * allowedVersions, ignoreMissing and allowAny, which in pnpm 8 rewrite the peers of the manifests pnpm reads, and
     * so the lock, until 9.0.0 (pnpm/pnpm#7758).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void peerDependencyRules(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-dependency-rules", version);
    }

    /**
     * allowedVersions of a parent's range, which widens the peer of that parent only.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void peerDependencyRulesOfAParent(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-dependency-rules-by-parent", version);
    }

    /**
     * connect-mongo 5.0.0, which @yarnpkg/extensions 2.0.0-rc.22, pnpm 8's, gives a peer on express-session, where
     * 2.0.1, 9.0.0's, gives it only below 5.0.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.2", "8.15.9"})
    void aCompatibilityDatabaseEntry(String version) {
        PnpmRecording.assertRecorded("pnpm8/compat-db-connect-mongo", version);
    }

    /**
     * Workspace projects only a peer makes cyclic, under disallow-workspace-cycles: the projects graph has peer edges
     * from 8.15.6 (pnpm/pnpm#7821), which fails on the cycle; before, pnpm installs.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.15.5", "8.15.6"})
    void aWorkspaceCycleOfAPeer(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-peer-cycle", version);
    }

    /**
     * A deprecation longer than a line: js-yaml folds it under lineWidth 1000 until 8.15.2, which never wraps.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.11.0", "8.15.1", "8.15.2"})
    void aLongDeprecation(String version) {
        PnpmRecording.assertRecorded("pnpm8/long-deprecated", version);
    }

    /**
     * Optional peers that are also the package's own dependencies, and peerDependenciesMeta entries of no peer: until
     * 8.15.2 (pnpm/pnpm#7583) the lock takes the manifest's peerDependenciesMeta, each optional entry.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.11.0", "8.15.1", "8.15.2"})
    void peerDependenciesMetaOfOwnDependencies(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-meta-own-dep", version);
    }

    /**
     * A bundledDependencies array, bundleDependencies true and bundleDependencies false: from 8.13.1
     * (pnpm/pnpm#7412) both spellings and true leave the bundled dependencies unresolved and a boolean is written,
     * false too until 8.15.1 (pnpm/pnpm#7580).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.11.0", "8.13.0", "8.13.1", "8.15.0", "8.15.1", "8.15.2"})
    void bundledDependenciesSpellings(String version) {
        PnpmRecording.assertRecorded("pnpm8/bundled-spellings", version);
    }

    /**
     * An empty pnpm-workspace.yaml beside a package.json in another directory, which every pnpm 8 release takes as a
     * project: getConfig leaves the patterns unset, so findPackages takes every package.json.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.10.2", "8.10.3", "8.10.5", "8.15.9"})
    void anEmptyWorkspaceManifest(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-manifest-empty", version);
    }

    /**
     * A pnpm-workspace.yaml that loads as null, which readWorkspaceManifest rejects as no object in 8.10.3 and
     * 8.10.4 (pnpm/pnpm#7278, #7310); before, find-packages reads no packages from it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.10.2", "8.10.3", "8.10.4", "8.10.5"})
    void aNullWorkspaceManifest(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-manifest-null", version);
    }

    /**
     * A pnpm-workspace.yaml whose packages is null, which pnpm rejects from 8.10.3 (pnpm/pnpm#7278); before,
     * findPackages takes its own patterns.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.10.2", "8.10.3", "8.15.9"})
    void aWorkspaceManifestOfNullPackages(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-manifest-packages-null", version);
    }

    /**
     * resolutions beside pnpm.overrides: from 8.9.0 (pnpm/pnpm#7174) the overrides are both, before pnpm.overrides
     * alone.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.8.0", "8.9.0", "8.15.9"})
    void resolutionsBesideOverrides(String version) {
        PnpmRecording.assertRecorded("pnpm8/resolutions-merged", version);
    }

    /**
     * Cyclic workspace projects under disallow-workspace-cycles, a setting from 8.9.0 (pnpm/pnpm#7144); before, the
     * cycle only warns.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.8.0", "8.9.0", "8.15.9"})
    void aWorkspaceCycle(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-cycle", version);
    }

    /**
     * A dist-tag specifier locked at a version the tag no longer points at: from 8.8.0 (pnpm/pnpm#7054) the locked
     * reference satisfies it; before, it is resolved again.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.7.6", "8.8.0", "8.15.9"})
    void aLockedDistTag(String version) {
        PnpmRecording.assertRecorded("pnpm8/locked-dist-tag", version);
    }

    /**
     * pnpm.supportedArchitectures leaving out the platform of an optional dependency whose own dependency has no
     * matching version: from 8.10.0 (pnpm/pnpm#7214) the dependency is not installable, so the failure is
     * swallowed; before, installability is the host's, which a platform the host does not report satisfies, as the
     * recording's darwin host did.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.9.2", "8.10.0", "8.15.9"})
    void supportedArchitectures(String version) {
        PnpmRecording.assertRecorded("pnpm8/supported-architectures", version);
    }

    /**
     * A registry package whose metadata has no integrity: until 8.10.0 its resolution keeps the registry
     * (pnpm/pnpm#7262).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.7.0", "8.10.0", "8.10.1", "8.15.9"})
    void aResolutionWithoutIntegrity(String version) {
        PnpmRecording.assertRecorded("pnpm8/no-integrity", version);
    }

    /**
     * A registry package whose tarball is on another host: until 8.11.0 (pnpm/pnpm#7318) its package id is the
     * tarball's host, which keys it in the lock (the recording's {@code 127.0.0.1+5801/foo@1.0.0}), a key the engine
     * refuses to write.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.2", "8.10.5", "8.11.0", "8.15.9"})
    void aTarballOnAnotherHost(String version) {
        if (PnpmRelease.of(version).keysAPackageByItsRegistry()) {
            PnpmRecording.assertRecorded("pnpm8/off-host-tarball", version);
            return;
        }
        PnpmRecording recording = PnpmRecording.of("pnpm8/off-host-tarball");
        assertThat(recording.lock(version)).contains("127.0.0.1+5801/foo@1.0.0:");
        Result result = recording.regenerate(version);
        assertThat(result.getFailure()).as(result.getLockFileContent()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
    }

    /**
     * A peer two direct dependencies provide, one under an alias at a higher version: from 8.6.4 (pnpm/pnpm#6709) the
     * provider that is no alias wins; before, the higher version.
     */
    /**
     * Two missing peer ranges whose intersection bounds a prerelease ({@code ^2.2.2} and {@code <3.0.0-beta.1}): until
     * 8.6.4 semver-range-intersect runs on node-semver 6.3.0, whose {@code >=2.2.2 <3.0.0-beta.1} takes
     * {@code 3.0.0-alpha}, a version the port, which intersects under node-semver 7, cannot pick; from 8.6.4 the
     * intersection is {@code >=2.2.2 <3.0.0-0}, which no version satisfies.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.0.0", "8.5.1", "8.6.0", "8.6.3", "8.6.4", "8.15.9"})
    void peerRangesIntersectedAtAPrerelease(String version) {
        if (PnpmRelease.of(version).intersectsPeerRangesUnderSemver7()) {
            PnpmRecording.assertRecorded("pnpm8/peer-range-prerelease", version);
            return;
        }
        PnpmRecording recording = PnpmRecording.of("pnpm8/peer-range-prerelease");
        assertThat(recording.lock(version)).contains("/p@3.0.0-alpha:");
        Result result = recording.regenerate(version);
        assertThat(result.getFailure()).as(result.getLockFileContent()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
    }

    /**
     * A {@code workspace:} dependency on a name no workspace package has: from 8.6.0 (pnpm/pnpm#6598)
     * WORKSPACE_PKG_NOT_FOUND; before, NO_MATCHING_VERSION_INSIDE_WORKSPACE with the converted pref.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.0.0", "8.5.1", "8.6.0", "8.15.9"})
    void aWorkspacePackageNotFound(String version) {
        PnpmRecording.assertRecorded("pnpm8/workspace-package-not-found", version);
    }

    /**
     * exclude-links-from-lockfile with a {@code link:} dependency: from 8.6.0 (pnpm/pnpm#6570) the link is left out
     * of the lock; before, the setting is not read, and the link stays.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.0.0", "8.5.1", "8.6.0", "8.15.9"})
    void excludeLinksFromLockfile(String version) {
        PnpmRecording.assertRecorded("pnpm8/exclude-links-from-lockfile", version);
    }

    /**
     * A lock holding a package whose scope has a parenthesis ({@code /@a(b)/foo@1.0.0(bar@1.0.0)}), with a dependency
     * added: until 8.1.1 (pnpm/pnpm#6349) pnpm takes the key for an invalid relative dependency path and fails, which
     * the engine leaves cannot-know; from 8.1.1 it reads the key.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.0.0", "8.1.0", "8.1.1", "8.5.1", "8.15.9"})
    void aLockedScopeWithAParenthesis(String version) {
        if (PnpmRelease.of(version).readsAParenthesisInALockedPackageName()) {
            PnpmRecording.assertRecorded("pnpm8/locked-scope-parenthesis", version);
            return;
        }
        PnpmRecording recording = PnpmRecording.of("pnpm8/locked-scope-parenthesis");
        assertThat(recording.error(version)).contains("is an invalid relative dependency path");
        Result result = recording.regenerate(version);
        assertThat(result.getFailure()).as(result.getLockFileContent()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
    }

    /**
     * A complete lockfileVersion {@code '6.0'} lock with nothing changed: 8.6.0 and 8.6.1 take only their own
     * {@code '6.1'} as up to date (pnpm/pnpm#6557), so they resolve it in full, and 8.6.0 dedupes its peer dependents
     * anew; from 8.6.2 (pnpm/pnpm#6664) it is up to date and written as it was.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.1", "8.6.2", "8.15.9"})
    void aLockOfVersion60(String version) {
        PnpmRecording.assertRecorded("pnpm8/lock-version-6-0", version);
    }

    /**
     * The complete lockfileVersion {@code '6.1'} lock 8.6.1 wrote, with nothing changed: up to date for 8.6.0 and
     * 8.6.1, whose own version it is, and from 8.6.2, which takes it beside {@code '6.0'} (pnpm/pnpm#6664).
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.1", "8.6.2", "8.15.9"})
    void aLockOfVersion61(String version) {
        PnpmRecording.assertRecorded("pnpm8/lock-version-6-1", version);
    }

    /**
     * Two variants of a package with peers, one whose children's aliases include the other's while their children
     * differ ({@code p@1.0.0} beside {@code p@2.0.0}): until 8.6.1 (pnpm/pnpm#6606) dedupe-peer-dependents compares the
     * aliases and merges the smaller into the larger; from 8.6.1 it compares the dep paths and keeps both.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.1", "8.6.2", "8.15.9"})
    void peerDependentsDedupedByTheirChildren(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-dedupe-aliases", version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.2", "8.6.3", "8.6.4", "8.15.9"})
    void aPeerProvidedUnderAnAlias(String version) {
        PnpmRecording.assertRecorded("pnpm8/peer-provider-alias", version);
    }

    /**
     * A range a version one subtree picked also admits, deeper in another subtree: until 8.6.6 (pnpm/pnpm#6742) the
     * preferred versions a subtree inherits share their maps with every other, so it takes that version.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.2", "8.6.5", "8.6.6", "8.15.9"})
    void preferredVersionsSharedBetweenSubtrees(String version) {
        PnpmRecording.assertRecorded("pnpm8/preferred-versions-shared", version);
    }

    /**
     * A version override whose range intersects the dependency's without containing it: from 8.6.12 (pnpm/pnpm#6904)
     * it applies; before, the dependency's range must be a subset of the override's.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.2", "8.6.11", "8.6.12", "8.15.9"})
    void anOverrideOfAnIntersectingRange(String version) {
        PnpmRecording.assertRecorded("pnpm8/override-subset", version);
    }

    /**
     * Ranges of {@code ||} groups, which node-semver 7.5.3 (pnpm 8.6.4 to 8.6.7) parses untrimmed: every pnpm 8
     * release resolves them alike.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.2", "8.6.4", "8.6.7", "8.6.8", "8.15.9"})
    void rangesOfOrGroups(String version) {
        PnpmRecording.assertRecorded("pnpm8/semver-or-groups", version);
    }

    /**
     * A workspace project linked under a dist-tag: 8.6.8 (pnpm/pnpm#6791) takes the lock as up to date, where before
     * it resolves in full, which writes the same lock.
     */
    @ParameterizedTest
    @ValueSource(strings = {"8.6.0", "8.6.2", "8.6.7", "8.6.8", "8.15.9"})
    void aLinkedDistTag(String version) {
        PnpmRecording.assertRecorded("pnpm8/linked-dist-tag", version);
    }
}
