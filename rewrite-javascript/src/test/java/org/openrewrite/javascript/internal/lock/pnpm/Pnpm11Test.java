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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.LockFileRegeneration.Kind;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.LockOnlyInstall;
import org.openrewrite.javascript.internal.lock.Rejected;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class Pnpm11Test {

    /**
     * A named catalog that is null is ERR_PNPM_INVALID_WORKSPACE_CONFIGURATION from 11.0.1 (pnpm/pnpm#11231); before,
     * pnpm fails reading its entries.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.0.0", "11.0.1"})
    void aNamedCatalogThatIsNull(String version) {
        PnpmRecording.assertRecorded("pnpm11/null-named-catalog", version);
    }

    /**
     * An env document whose pnpm the wanted range does not satisfy, as pnpm wrote it: from 11.0.1 (pnpm/pnpm#11392) it
     * records the release that runs; before, it is left as it is.
     */
    @ParameterizedTest
    @CsvSource({"env-document-with-a-stale-pnpm, 11.0.0", "env-document-with-a-stale-pnpm, 11.0.1",
      "env-document-with-a-stale-pnpm-under-error, 11.0.0", "env-document-with-a-stale-pnpm-under-error, 11.0.1",
      "env-document-with-a-satisfying-pnpm, 11.0.0", "env-document-with-a-satisfying-pnpm, 11.0.1"})
    void aStaleEnvDocumentIsRecordedAgainFrom1101(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The package manager a project asks for where corepack runs pnpm, checked and recorded in the env document from
     * 11.0.2 (pnpm/pnpm#11406); before, neither.
     */
    @ParameterizedTest
    @CsvSource({"env-document-with-a-stale-pnpm-under-corepack, 11.0.1",
      "env-document-with-a-stale-pnpm-under-corepack, 11.0.2",
      "env-document-with-a-stale-pnpm-to-download-under-corepack, 11.0.1",
      "env-document-with-a-stale-pnpm-to-download-under-corepack, 11.0.2", "other-pnpm-under-corepack, 11.0.1",
      "other-pnpm-under-corepack, 11.0.2", "other-pnpm-to-download-under-corepack, 11.0.1",
      "other-pnpm-to-download-under-corepack, 11.0.2", "other-pnpm-warned-about-under-corepack, 11.0.1",
      "other-pnpm-warned-about-under-corepack, 11.0.2", "other-package-manager-under-corepack, 11.0.1",
      "other-package-manager-under-corepack, 11.0.2"})
    void thePackageManagerIsCheckedUnderCorepackFrom1102(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An os or cpu list of negations under supportedArchitectures of several values and engineStrict: from 11.0.2
     * (pnpm/pnpm#11375) it is accepted where it negates none of them; before, always refused.
     */
    @ParameterizedTest
    @CsvSource({"negated-os-of-several-architectures, 11.0.1", "negated-os-of-several-architectures, 11.0.2",
      "negated-os-and-cpu-of-several-architectures, 11.0.1", "negated-os-and-cpu-of-several-architectures, 11.0.2",
      "locked-negated-os-of-several-architectures, 11.0.1", "locked-negated-os-of-several-architectures, 11.0.2",
      "negated-and-named-os-of-several-architectures, 11.0.1", "negated-and-named-os-of-several-architectures, 11.0.2",
      "negated-os-among-several-architectures, 11.0.1", "negated-os-among-several-architectures, 11.0.2"})
    void aNegatedPlatformOfSeveralArchitectures(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A git-hosted tarball, whose URL stays in the lock: from 11.0.3 (pnpm/pnpm#11410) also that of a package locked
     * with an integrity; before, the integrity alone.
     */
    @ParameterizedTest
    @CsvSource({"git-hosted-tarball, 11.0.2", "git-hosted-tarball, 11.0.3", "git-hosted-repository, 11.0.2",
      "git-hosted-repository, 11.0.3", "git-hosted-repository-with-an-integrity, 11.0.2",
      "git-hosted-repository-with-an-integrity, 11.0.3",
      "git-hosted-repository-under-lockfile-include-tarball-url, 11.0.2",
      "git-hosted-repository-under-lockfile-include-tarball-url, 11.0.3"})
    void aGitHostedTarballsUrlIsKeptFrom1103(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * pnpm-workspace.yaml's update.githubActionsServer that is no string, which pnpm reads from 11.17.0
     * (pnpm/pnpm#13230): ERR_PNPM_INVALID_SETTING; before, ignored.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.16.0", "11.17.0"})
    void aGithubActionsServerThatIsNoString(String version) {
        PnpmRecording.assertRecorded("pnpm11/github-actions-server", version);
    }

    /**
     * A new exact override of a transitive package whose dependency is locked below a version another package locks:
     * from 11.18.0 the override is written without resolving, the new version keeping the locked dependency
     * (pnpm/pnpm#13464); before, resolution moves it to the higher one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.17.0", "11.18.0"})
    void aNewExactOverrideKeepsTheLockedDependencies(String version) {
        PnpmRecording.assertRecorded("pnpm11/fast-override-keeps-locked-deps", version);
    }

    /**
     * A new exact override of a transitive package, the registry newer than the lock: the same lock with the override
     * written without resolving as with resolution.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.17.0", "11.18.0"})
    void aNewExactOverride(String version) {
        PnpmRecording.assertRecorded("pnpm11/fast-override-exact", version);
    }

    /**
     * A widened range its locked version still satisfies, while another package locks a higher one: from 11.18.0 the
     * specifier is written beside the locked version (pnpm/pnpm#13477); before, and from 11.22.0, which reuses the
     * highest locked version as resolution does (pnpm/pnpm#13779), it moves to the higher one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.17.0", "11.18.0", "11.22.0"})
    void aWidenedRangeKeepsItsLockedVersion(String version) {
        PnpmRecording.assertRecorded("pnpm11/fast-range-keeps-locked-version", version);
    }

    /**
     * A widened catalog entry its locked version still satisfies, while another package locks a higher one: from
     * 11.18.0 the catalog is written beside the locked version (pnpm/pnpm#13477); before, resolution moves it to the
     * higher one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.17.0", "11.18.0"})
    void aWidenedCatalogEntryKeepsItsLockedVersion(String version) {
        PnpmRecording.assertRecorded("pnpm11/fast-catalog-keeps-locked-version", version);
    }

    /**
     * An optional peer nobody declares, while the workspace root pins it below the version another project has:
     * from 11.18.0 it is hoisted at a version the root's specifier admits (pnpm/pnpm#13369); before, at the highest.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.17.0", "11.18.0"})
    void anOptionalPeerIsBoundedByTheRootsSpecifier(String version) {
        PnpmRecording.assertRecorded("pnpm11/optional-peer-bounded-by-root", version);
    }

    /**
     * A peer the workspace root provides as {@code link:./p}: from 11.18.0 it is hoisted into a project at the linked
     * package's version (pnpm/pnpm#13387); before, at the {@code link:} path relative to that project, a directory
     * the inputs cannot tell missing.
     */
    @Test
    void aLinkedRootDependencyIsHoistedByItsVersion() {
        PnpmRecording.assertRecorded("pnpm11/link-root-dep-hoisted-by-version", "11.18.0");
    }

    /**
     * An install through a pnpr server under {@code trustPolicy: no-downgrade}: before 11.18.0
     * ERR_PNPM_TRUST_POLICY_INCOMPATIBLE_WITH_PNPR.
     */
    @Test
    void aPnprServerRefusesTheTrustPolicyBefore11180() {
        PnpmRecording.assertRecorded("pnpm11/pnpr-server-trust-policy", "11.17.0");
    }

    /**
     * From 11.18.0 the pnpr server resolves under {@code trustPolicy: no-downgrade} (pnpm/pnpm#13279), which no input
     * says.
     */
    @Test
    void aPnprServerResolvesUnderTheTrustPolicyFrom11180() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/pnpr-server-trust-policy");

        // when
        Result result = recording.regenerate("11.18.0");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("pnpr server at http://localhost:9");
    }

    /**
     * A {@code latest} tag the release age filters out, while a mature version of a higher major is older: from
     * 11.19.0 the tag moves to the highest mature version at or below it (pnpm/pnpm#13044); before, to the higher
     * major.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.18.0", "11.19.0"})
    void anImmatureLatestFallsBackNoHigherThanItself(String version) {
        PnpmRecording.assertRecorded("pnpm11/latest-fallback-bounded", version);
    }

    /**
     * A package published with {@code "bundleDependencies": []}: from 11.19.0 its snapshot has no
     * {@code bundledDependencies} (pnpm/pnpm#13148); before, {@code bundledDependencies: []}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.18.0", "11.19.0"})
    void anEmptyBundledDependenciesArray(String version) {
        PnpmRecording.assertRecorded("pnpm11/empty-bundled-dependencies", version);
    }

    /**
     * vite-plugin-vue-devtools beside vue: from 11.19.0 the compatibility database (@yarnpkg/extensions 2.0.7) gives it
     * vue as a peer; before, 2.0.6 gives it none.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.18.0", "11.19.0"})
    void theCompatibilityDatabaseOf11190(String version) {
        PnpmRecording.assertRecorded("pnpm11/compatibility-database-207", version);
    }

    /**
     * Two projects depending on each other, one through {@code workspace:../b}, under {@code disallowWorkspaceCycles}:
     * from 11.19.0 the relative spec is an edge (pnpm/pnpm#13189), so ERR_PNPM_DISALLOW_WORKSPACE_CYCLES; before, no
     * cycle.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.18.0", "11.19.0"})
    void aRelativeWorkspaceSpecIsAnEdgeOfTheGraph(String version) {
        PnpmRecording.assertRecorded("pnpm11/relative-workspace-spec-cycle", version);
    }

    /**
     * An injected workspace project locked as {@code link:}, whose peer another project's new dependency makes
     * diverge: from 11.19.0 the untouched dependency keeps {@code link:} (pnpm/pnpm#13112); before, it becomes a
     * peer-suffixed {@code file:}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.18.0", "11.19.0"})
    void anUntargetedInjectedWorkspaceDependencyKeepsItsLink(String version) {
        PnpmRecording.assertRecorded("pnpm11/injected-workspace-link-kept", version);
    }

    /**
     * A dependency from a named registry: from 11.20.0 its dependency path is {@code is-odd@work:1.1.0}
     * (pnpm/pnpm#13528); before, {@code is-odd@1.1.0}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.19.0", "11.20.0"})
    void aNamedRegistryPackageIsKeyedByItsRegistry(String version) {
        PnpmRecording.assertRecorded("pnpm11/named-registry-package-key", version);
    }

    /**
     * An aliased dependency from a named registry at another origin than the default one: from 11.20.0 keyed by the
     * registry, its tarball URL checked against the named registry's; before, against the default one's.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.19.0", "11.20.0"})
    void aNamedRegistryPackagesTarballIsCheckedAgainstItsRegistry(String version) {
        PnpmRecording.assertRecorded("pnpm11/named-registry-other-origin", version);
    }

    /**
     * A lock written before 11.20.0 with a named registry dependency, installed with another dependency added: from
     * 11.20.0 the locked entry is keyed by its registry too.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.19.0", "11.20.0"})
    void aNamedRegistryPackageOfAnOlderLockIsKeyedByItsRegistry(String version) {
        PnpmRecording.assertRecorded("pnpm11/named-registry-old-lock", version);
    }

    /**
     * A named registry called {@code file}: from 11.20.0 ERR_PNPM_RESERVED_NAMED_REGISTRY_NAME; before, taken.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.19.0", "11.20.0"})
    void aNamedRegistryCalledAfterAReservedPrefix(String version) {
        PnpmRecording.assertRecorded("pnpm11/named-registry-reserved-alias", version);
    }

    /**
     * An env document that pins the release that runs, pnpm and @pnpm/exe, with another packageManagerDependencies
     * entry beside them: from 11.20.0 resolved again without it (pnpm/pnpm#13599); before, taken as it is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.19.0", "11.20.0"})
    void anEnvDocumentWithAnotherPackageManagerEntry(String version) {
        PnpmRecording.assertRecorded("pnpm11/env-document-extra-entry-" + version, version);
    }

    /**
     * A catalog entry moved to an exact version whose dependency another package locks higher: from 11.21.0 the move
     * is written without resolving, keeping the locked dependency (pnpm/pnpm#13689); before, resolution moves it to the
     * higher one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void anExactCatalogMoveKeepsTheLockedDependencies(String version) {
        PnpmRecording.assertRecorded("pnpm11/catalog-exact-move-keeps-locked-deps", version);
    }

    /**
     * A catalog entry moved to an exact version, the registry newer than the lock: the same lock rewritten without
     * resolving as with resolution.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void anExactCatalogMove(String version) {
        PnpmRecording.assertRecorded("pnpm11/catalog-exact-move", version);
    }

    /**
     * A removed dependency beside a widened range another package locks higher: from 11.21.0 both are written without
     * resolving, the range keeping its locked version (pnpm/pnpm#13698); before, the removal sends both to the
     * resolver.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void aRemovedDependencyBesideAWidenedRange(String version) {
        PnpmRecording.assertRecorded("pnpm11/removed-dependency-and-widened-range", version);
    }

    /**
     * A removed dependency, the registry newer than the lock, and one that held the higher version of another's
     * dependency: the same lock dropped without resolving as with resolution.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void aRemovedDependency(String version) {
        PnpmRecording.assertRecorded("pnpm11/removed-dependency", version);
        PnpmRecording.assertRecorded("pnpm11/removed-dependency-held", version);
    }

    /**
     * A custom dist-tag the release age filters out, while a mature version of its major above it is older: from
     * 11.21.0 the tag moves to the highest mature version at or below it (pnpm/pnpm#13706); before, to the one above.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void anImmatureCustomTagFallsBackNoHigherThanItself(String version) {
        PnpmRecording.assertRecorded("pnpm11/custom-tag-fallback-bounded", version);
    }

    /**
     * @angular/build: from 11.21.0 pnpm's own compatibility entries give it tslib (pnpm/pnpm#13727); before, nothing.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void pnpmsOwnCompatibilityEntries(String version) {
        PnpmRecording.assertRecorded("pnpm11/compatibility-pnpm-entries", version);
    }

    /**
     * Settings and patches 11.21.0 records without resolving, the registry newer than the lock: a newly ignored
     * optional dependency, dedupePeers and autoInstallPeers changed where no peer is, a patch's key changed, and a
     * widened range beside the project's own ignored optional dependency, each the same lock as with resolution.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.20.0", "11.21.0"})
    void settingsRecordedWithoutResolving(String version) {
        PnpmRecording.assertRecorded("pnpm11/ignored-optional-dependency", version);
        PnpmRecording.assertRecorded("pnpm11/inert-setting-dedupe-peers", version);
        PnpmRecording.assertRecorded("pnpm11/inert-setting-auto-install-peers", version);
        PnpmRecording.assertRecorded("pnpm11/patched-dependency-key", version);
        PnpmRecording.assertRecorded("pnpm11/ignored-own-optional-dependency", version);
    }

    /**
     * A new {@code parent>child} override of a transitive package whose dependency is locked below a version another
     * package locks: from 11.22.0 it is written without resolving, keeping the locked dependency (pnpm/pnpm#13797);
     * before, resolution moves it to the higher one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void aParentScopedOverrideKeepsTheLockedDependencies(String version) {
        PnpmRecording.assertRecorded("pnpm11/override-parent-keeps-locked-deps", version);
    }

    /**
     * An exact override together with a widened range, and an exact catalog move together with a removed dependency:
     * from 11.22.0 both are composed on one candidate without resolving (pnpm/pnpm#13766, #13804), the moved package
     * keeping its locked dependency; before, the second kind of change sends both to the resolver.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void changesOfTwoKindsAreComposed(String version) {
        PnpmRecording.assertRecorded("pnpm11/override-and-widened-range", version);
        PnpmRecording.assertRecorded("pnpm11/catalog-move-and-removal", version);
    }

    /**
     * A new workspace project whose dependency is locked at two versions: from 11.22.0 its importer is written from the
     * highest locked version that satisfies it (pnpm/pnpm#13803); before, resolution writes another one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void aNewWorkspaceProjectTakesTheLockedVersions(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-project-added", version);
    }

    /**
     * A removed workspace project, a dependency moved to devDependencies, an override of a range no locked version
     * satisfies, and an override leaving a patch unused: the same lock or failure written without resolving as with
     * resolution.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void otherChangesTheComposedUpdateAbsorbs(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-project-removed", version);
        PnpmRecording.assertRecorded("pnpm11/dependency-group-move", version);
        PnpmRecording.assertRecorded("pnpm11/override-range", version);
        PnpmRecording.assertRecorded("pnpm11/patch-unused-after-override", version);
    }

    /**
     * resolutionMode lowest-direct under the default minimumReleaseAge: from 11.22.0 the lowest mature version
     * (pnpm/pnpm#13831); before, the highest.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void lowestDirectUnderTheReleaseAge(String version) {
        PnpmRecording.assertRecorded("pnpm11/lowest-direct-under-release-age", version);
    }

    /**
     * A project whose {@code catalog:} dependency records a version the catalog entry moved past: from 11.22.0 it
     * re-resolves (pnpm/pnpm#13860); before, the lock is taken as up to date.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void aProjectTheCatalogEntryMovedPastReResolves(String version) {
        PnpmRecording.assertRecorded("pnpm11/catalog-entry-moved-past", version);
    }

    /**
     * An untargeted injected workspace dependency locked as {@code link:} under {@code dedupeInjectedDeps: false}: from
     * 11.22.0 it takes the peer-suffixed {@code file:} reference (pnpm/pnpm#13755); 11.19.0 to 11.21.0 keep the link.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.18.0", "11.21.0", "11.22.0"})
    void anInjectedLinkIsKeptOnlyWhenDedupingInjectedDeps(String version) {
        PnpmRecording.assertRecorded("pnpm11/injected-link-without-dedupe", version);
    }

    /**
     * A deprecation the registry no longer serves, the package re-resolved to the same version by an override edit:
     * from 11.22.0 the lock keeps it (pnpm/pnpm#13878); before, it drops it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void aRecordedDeprecationIsKept(String version) {
        PnpmRecording.assertRecorded("pnpm11/deprecation-kept", version);
    }

    /**
     * A packageExtensions range that is no string: from 11.22.0 ERR_PNPM_INVALID_SETTING when the config is read
     * (pnpm/pnpm#13856).
     */
    @Test
    void aPackageExtensionsRangeThatIsNoStringIsAnInvalidSetting() {
        PnpmRecording.assertRecorded("pnpm11/package-extensions-invalid", "11.22.0");
    }

    /**
     * Before 11.22.0 such a range reaches the resolution, where pnpm fails as whatever it meets first, which the
     * engine does not follow.
     */
    @Test
    void aPackageExtensionsRangeThatIsNoStringIsCannotKnowBefore11220() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/package-extensions-invalid");

        // when
        Result result = recording.regenerate("11.21.0");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("packageExtensions['a@1'].dependencies.b");
    }

    /**
     * An override change under an unchanged {@code catalog:} override, the overridden package's dependency locked
     * below another's: from 11.23.0 the change is written without resolving, keeping the locked dependency
     * (pnpm/pnpm#13979); before, the catalog override sends it to the resolver.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void anOverrideChangeUnderACatalogOverrideKeepsTheLockedDependencies(String version) {
        PnpmRecording.assertRecorded("pnpm11/catalog-override-unchanged", version);
    }

    /**
     * {@code minimumReleaseAgeExclude} as a single string, and a bare rule after an exact one: from 11.23.0 the string
     * is one entry (pnpm/pnpm#13737) and the bare rule exempts every version (pnpm/pnpm#13738); before, the string's
     * characters are entries and the exact version alone is exempt.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void releaseAgeExcludes(String version) {
        PnpmRecording.assertRecorded("pnpm11/release-age-exclude-string", version);
        PnpmRecording.assertRecorded("pnpm11/release-age-exclude-bare-after-exact", version);
    }

    /**
     * A packument whose {@code time} lacks a version it lists: from 11.23.0 the map is dropped and the version picked
     * (pnpm/pnpm#13750); before, the version without a time is immature.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void aPartialPublishTimeMapIsDropped(String version) {
        PnpmRecording.assertRecorded("pnpm11/partial-publish-times", version);
    }

    /**
     * A scoped package whose tarball URL encodes the scope slash, from a registry other than npmjs: from 11.23.0 the
     * URL is kept in the lock (pnpm/pnpm#13541); before, it is taken as canonical and left out.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void anEncodedScopeSlashIsCanonicalOnlyOnNpmjs(String version) {
        PnpmRecording.assertRecorded("pnpm11/encoded-scope-slash-tarball", version);
    }

    /**
     * A config dependency of the old {@code <version>+<integrity>} form whose packument puts the tarball at another
     * origin: from 11.23.0 the env document records the packument's URL (pnpm/pnpm#13767); before, the registry's.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void aMigratedConfigDependencyTakesItsTarballFromThePackument(String version) {
        PnpmRecording.assertRecorded("pnpm11/migrated-config-dependency", version);
    }

    /**
     * {@code virtualStoreType: bogus}, {@code pnpm_config_node_version} below a dependency's engines under
     * engineStrict, and trustPolicy over a packument without {@code time}: from 11.23.0 ERR_PNPM_INVALID_SETTING
     * (pnpm/pnpm#13945), ERR_PNPM_UNSUPPORTED_ENGINE (pnpm/pnpm#13874) and a skipped trust check (pnpm/pnpm#14019);
     * before, a lock, a lock and ERR_PNPM_MISSING_TIME.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void configurationReadFrom11230(String version) {
        PnpmRecording.assertRecorded("pnpm11/virtual-store-type-invalid", version);
        PnpmRecording.assertRecorded("pnpm11/node-version-env", version);
        PnpmRecording.assertRecorded("pnpm11/trust-policy-without-time", version);
    }

    /**
     * An env document missing the @pnpm/exe entry of the release that runs, under devEngines.packageManager with
     * onFail: error: from 11.23.0 syncEnvLockfile records the release again (pnpm/pnpm#14013); before, the locked pnpm
     * satisfying the range is enough.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.22.0", "11.23.0"})
    void anIncompleteEnvDocumentIsRecordedAgain(String version) {
        PnpmRecording.assertRecorded("pnpm11/env-document-without-exe-" + version, version);
    }

    /**
     * A range pin under onFail: download with no env document, which the running pnpm satisfies as the registry's
     * highest: from 11.25.0 that release keeps running and the env document records it with the pin as specifier
     * (pnpm/pnpm#14245).
     */
    @Test
    void aSatisfiedRangePinKeepsTheRunningReleaseFrom11250() {
        PnpmRecording.assertRecorded("pnpm11/range-pin-at-highest", "11.25.0");
    }

    /**
     * Before 11.25.0 the registry resolves the same range pin, to a release pnpm then switches to.
     */
    @Test
    void aSatisfiedRangePinSwitchesToTheRegistrysHighestBefore11250() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/range-pin-at-highest");

        // when
        Result result = recording.regenerate("11.24.0");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("pnpm 11.25.0, which pnpm 11.24.0 downloads");
    }

    /**
     * The same pin with a higher release in the registry: 11.25.0 keeps running but records the pin resolved from the
     * registry, so the next install hands over to that release.
     */
    @Test
    void aRangePinBelowTheRegistrysHighestHandsTheNextInstallOver() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/range-pin-below-highest");

        // when
        Result result = recording.regenerate("11.25.0");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("pnpm 11.26.0, which pnpm 11.25.0 downloads")
          .contains("second pnpm install");
    }

    /**
     * An env document written under an exact pin, the pin widened to a range it satisfies: from 11.25.0 the entries
     * are resolved again from the range, which they record as specifier (pnpm/pnpm#14245); before, the locked version
     * is enough.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.24.0", "11.25.0"})
    void aChangedPinRewritesTheEnvDocumentsSpecifier(String version) {
        PnpmRecording.assertRecorded("pnpm11/range-pin-stale-spec-" + version, version);
    }

    /**
     * A workspace package with {@code publishConfig: {directory: dist, linkDirectory: false}}, over a lock that has no
     * {@code linkDirectory}, unchanged and with a dependency added: from 11.26.0 its importer records
     * {@code linkDirectory: false}, the mismatch counting as drift (pnpm/pnpm#14517); before, the lock has no such
     * field.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.25.0", "11.26.0"})
    void aPublishDirectoryLinksOnlyWhereLinkDirectoryAllows(String version) {
        PnpmRecording.assertRecorded("pnpm11/link-directory-unchanged", version);
        PnpmRecording.assertRecorded("pnpm11/link-directory-added", version);
    }

    /**
     * A {@code workspace:*} and a {@code workspace:^} catalog entry naming a workspace project another one takes
     * through {@code catalog:}: from 11.26.0 the dependency links to the project, the catalog recording its version
     * (pnpm/pnpm#14332); before, ERR_PNPM_CATALOG_ENTRY_INVALID_WORKSPACE_SPEC.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.25.0", "11.26.0"})
    void aCatalogEntryMayUseTheWorkspaceProtocolFrom11260(String version) {
        PnpmRecording.assertRecorded("pnpm11/catalog-workspace", version);
        PnpmRecording.assertRecorded("pnpm11/catalog-workspace-caret", version);
    }

    /**
     * A workspace root pinning date-fns 2.30.0, a project taking a package with an optional date-fns ^4.0.0 peer, and
     * date-fns 4.4.0 elsewhere in the graph: from 11.26.0 the disjoint pin bounds nothing and the peer resolves to
     * 4.4.0 (pnpm/pnpm#13869); before, to the root's 2.30.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.25.0", "11.26.0"})
    void aDisjointRootPinBoundsNoOptionalPeerFrom11260(String version) {
        PnpmRecording.assertRecorded("pnpm11/optional-peer-disjoint-root", version);
    }

    /**
     * {@code pnpm add wrappy@1.0.1} under catalogMode strict with the catalog's {@code wrappy: ^1.0.0}: from 11.22.0
     * pnpm saves {@code catalog:} and resolves the entry to 1.0.1 (pnpm/pnpm#13716, pnpm/pnpm#13841), which a
     * lock-only install over the manifest would not, so the add is declined; before, ERR_PNPM_CATALOG_VERSION_MISMATCH.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void aWantedVersionTheCatalogsRangeCovers(String version) {
        // given
        Map<String, Object> workspace = Map.of("catalogMode", "strict", "catalog", Map.of("wrappy", "^1.0.0"));

        // when
        Throwable thrown = catchThrowable(() -> Install.installSome("wrappy", "1.0.1", workspace,
          PnpmRelease.of(version)));

        // then
        assertThat(thrown).isInstanceOf(Rejected.class);
        assertThat(LockOnlyInstall.PNPM.failure((Rejected) thrown).getDetail()).contains("11.21.0".equals(version) ?
          "ERR_PNPM_CATALOG_VERSION_MISMATCH" : "resolves the catalog entry wrappy@^1.0.0 to 1.0.1");
    }

    /**
     * {@code pnpm add wrappy@1.0.1} under catalogMode strict with the catalog's {@code wrappy: 1.0.1}: {@code catalog:}
     * before 11.22.0 and from it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.21.0", "11.22.0"})
    void aWantedVersionTheCatalogNames(String version) {
        // given
        Map<String, Object> workspace = Map.of("catalogMode", "strict", "catalog", Map.of("wrappy", "1.0.1"));

        // when
        Install.Saved saved = Install.installSome("wrappy", "1.0.1", workspace, PnpmRelease.of(version));

        // then
        assertThat(saved).isEqualTo(new Install.Saved("catalog:", null));
    }

    /**
     * {@code pnpm add file:./local} under catalogMode prefer: from 11.26.0 a project-relative path stays out of the
     * catalog (pnpm/pnpm#14442); before, it is cataloged.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.25.0", "11.26.0"})
    void aProjectRelativePathStaysOutOfTheCatalogFrom11260(String version) {
        // given
        Map<String, Object> workspace = Map.of("catalogMode", "prefer", "catalog", Map.of("keep", "1.0.0"));

        // when
        Install.Saved saved = Install.installSome("local", "file:./local", workspace, PnpmRelease.of(version));

        // then
        assertThat(saved.getCatalogName()).isEqualTo("11.25.0".equals(version) ? "default" : null);
    }

    /**
     * Two workspace projects sharing a local package at different depths, its child's required peer supplied beside
     * the shallower one only: from 11.27.0 the deeper one's chain is auto-installed the peer too
     * (pnpm/pnpm#14841); before, it keeps no peer context, and strictPeerDependencies fails on the missing peer.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.26.0", "11.27.0"})
    void aTransitivePeerSharedAtDifferentDepthsIsAutoInstalledFrom11270(String version) {
        PnpmRecording.assertRecorded("pnpm11/transitive-peers-depths", version);
        PnpmRecording.assertRecorded("pnpm11/transitive-peers-depths-reversed", version);
        PnpmRecording.assertRecorded("pnpm11/transitive-peers-depths-strict", version);
    }

    /**
     * An injected workspace package whose peer on another workspace project is {@code workspace:^} or
     * {@code workspace:~}: from 11.27.0 the shorthand is any version (pnpm/pnpm#14774); before, no version satisfies
     * it, and strictPeerDependencies fails on the unmet peer.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.26.0", "11.27.0"})
    void aWorkspaceShorthandPeerRangeIsAnyVersionFrom11270(String version) {
        PnpmRecording.assertRecorded("pnpm11/peer-workspace-caret-strict", version);
        PnpmRecording.assertRecorded("pnpm11/peer-workspace-tilde-strict", version);
    }

    /**
     * {@code lockfile: false} under a {@code devEngines.packageManager} download pin: 11.27.0 stops recording the pin
     * (pnpm/pnpm#14753), but a lock-only install fails on the setting either way.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.26.0", "11.27.0"})
    void aDisabledLockfileUnderADownloadPinFails(String version) {
        PnpmRecording.assertRecorded("pnpm11/lockfile-false-pin", version);
    }

    /**
     * A workspace root's {@code overrides: {local-dep: ./local-dep}} applied to {@code packages/foo}: from 11.27.1 the
     * bare path is measured from the workspace root (pnpm/pnpm#15134), {@code ../../local-dep}; before, it is written
     * into the package as it is, which names {@code packages/foo/local-dep}. Taken by the root project, both write it
     * as it is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.0", "11.27.1"})
    void aBarePathOverrideIsMeasuredFromTheWorkspaceFrom11271(String version) {
        PnpmRecording.assertRecorded("pnpm11/override-bare-path-both", version);
        PnpmRecording.assertRecorded("pnpm11/override-bare-path-root", version);
    }

    @Test
    void aBarePathOverrideReachesTheWorkspacesDirectory() {
        PnpmRecording.assertRecorded("pnpm11/override-bare-path", "11.27.1");
    }

    /**
     * A {@code tasks} entry with a field pnpm 11 does not read, or a {@code concurrency} of 0: from 11.25.0 both fail
     * with ERR_PNPM_INVALID_SETTING; from 11.27.1 the unknown field is left alone (pnpm/pnpm#15075), a field differing
     * from {@code dependsOn} only in case still fails. Before 11.25.0 the setting is not read.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.24.0", "11.25.0", "11.27.0", "11.27.1"})
    void aTaskSettingIsValidatedFrom11250(String version) {
        PnpmRecording.assertRecorded("pnpm11/tasks-unknown-field", version);
        PnpmRecording.assertRecorded("pnpm11/tasks-bad-concurrency", version);
    }

    @ParameterizedTest
    @ValueSource(strings = {"11.27.0", "11.27.1"})
    void aTaskSettingMisspelledInCaseFails(String version) {
        PnpmRecording.assertRecorded("pnpm11/tasks-case-typo", version);
        PnpmRecording.assertRecorded("pnpm11/tasks-valid", version);
    }

    /**
     * A directory named {@code pkg.tarXgz}, depended on as {@code file:./pkg.tarXgz} or {@code ./pkg.tarXgz}: from
     * 11.27.1 the local resolver reads the {@code .} of {@code .tar.gz} literally (pnpm/pnpm#15134), so it is a
     * directory; before, it is a tarball, whose read fails with EISDIR.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.0", "11.27.1"})
    void aTarballSuffixIsReadLiterallyFrom11271(String version) {
        PnpmRecording.assertRecorded("pnpm11/tarball-suffix-literal", version);
        PnpmRecording.assertRecorded("pnpm11/tarball-suffix-bare", version);
    }

    /**
     * An override selector with a trailing space: from 11.28.0 it is trimmed (pnpm/pnpm#15338), so {@code "is-odd "}
     * applies and the lock's key loses the space; before, a name with the space fails with ERR_PNPM_INVALID_SELECTOR.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anOverrideSelectorIsTrimmedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/override-selector-trimmed", version);
        PnpmRecording.assertRecorded("pnpm11/override-selector-trimmed-ranged", version);
    }

    /**
     * {@code abc-optional-peers>peer-c: "-"} on a package that declares peer-c only as an optional peer: from 11.28.0
     * the removal also drops peer-c's {@code peerDependenciesMeta} (pnpm/pnpm#15199), so peer-c a project depends on no
     * longer joins the package's peer suffix.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aRemovalOverrideDropsTheOptionalPeerFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/override-removal-drops-peer-meta", version);
        PnpmRecording.assertRecorded("pnpm11/override-removal-drops-peer-meta-root", version);
    }

    /**
     * A lock resolved under {@code overrides: {foo: 1.0.0}}, the override since removed: from 11.28.0 foo is resolved
     * again (pnpm/pnpm#15369) and takes 1.5.0; before, the locked 1.0.0 stays. A ranged or scoped selector keeps it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aRemovedOverridesTargetIsResolvedAgainFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/stale-override-target", version);
        PnpmRecording.assertRecorded("pnpm11/stale-override-target-alone", version);
        PnpmRecording.assertRecorded("pnpm11/stale-override-target-ranged", version);
        PnpmRecording.assertRecorded("pnpm11/stale-override-target-scoped", version);
    }

    /**
     * A lock carrying {@code untrackedPnpmfileReadPackageHook: false}, written where a global pnpmfile exists: from
     * 11.28.0, without one, the key is dropped (pnpm/pnpm#15187); before, it is kept.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anUntrackedPnpmfileHookKeyIsDroppedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/untracked-pnpmfile-hook", version);
    }

    /**
     * A lock with a {@code pnpmfileChecksum}, then {@code ignorePnpmfile: true}: from 11.28.0 the checksum no longer
     * makes the lock outdated (pnpm/pnpm#15603), so it is kept; before, it is dropped.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anIgnoredPnpmfileKeepsTheLockedChecksumFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/ignore-pnpmfile-keeps-checksum", version);
    }

    /**
     * foo {@code ^1.0.0} whose {@code latest}, 1.1.0, is deprecated: from 11.28.0 the newest version in range that is
     * not deprecated is taken (pnpm/pnpm#15259), 1.0.0, or 1.2.0 above a {@code latest} tag on 1.1.0; before,
     * {@code latest}. A deprecated prerelease {@code latest} under {@code *} gives way to a prerelease of the same
     * release, 2.0.0-beta.1 for 2.0.0-beta.2.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aDeprecatedLatestIsSkippedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/deprecated-latest-skipped", version);
        PnpmRecording.assertRecorded("pnpm11/deprecated-latest-skipped-upwards", version);
        PnpmRecording.assertRecorded("pnpm11/deprecated-latest-prerelease", version);
    }

    /**
     * parent's {@code foo: npm:bar@^1.0.0} locked to bar 1.0.0, with bar 1.1.0 in the lock for another package: from
     * 11.28.0 the alias keeps its locked 1.0.0 (pnpm/pnpm#15390); before, it is resolved again to 1.1.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anNpmAliasKeepsItsLockedVersionFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/alias-subdependency-pin", version);
    }

    /**
     * An auto-installed peer withdep whose child dep is locked to 1.0.0, with dep 1.1.0 in the lock for another
     * package: from 11.28.0 the child keeps 1.0.0 (pnpm/pnpm#15390); before, it moves to 1.1.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anAutoInstalledPeerKeepsItsLockedChildrenFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/locked-children-auto-installed-peer", version);
    }

    /**
     * bar's foo locked to 1.0.0 by an override since removed, the root's own foo {@code ^1.0.0} at 1.2.0: from 11.28.0
     * bar's foo moves up to the root's 1.2.0 (pnpm/pnpm#15382); before, 1.0.0 stays.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aLockedPinMovesUpToTheImportersDirectVersionFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/direct-dependency-version", version);
    }

    /**
     * Project a's foo {@code catalog:} on 1.0.0 beside project b's bar, whose foo is {@code ^1.0.0}: from 11.28.0 the
     * catalog entry is preferred (pnpm/pnpm#15518), so bar takes foo 1.0.0; before, 1.1.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aCatalogSpecifierIsPreferredFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/catalog-preferred-version", version);
    }

    /**
     * a, which depends on b and has b as an optional peer, under autoInstallPeers: from 11.28.0 b is kept as a's
     * dependency (pnpm/pnpm#15503); before, it is left to the peer resolution, which installs no optional peer.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aDependencyThatIsAlsoAnOptionalPeerIsKeptFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/optional-peer-dependency-kept", version);
    }

    /**
     * {@code is-positive: jsr:^1.0.0 || ^3.0.0}: from 11.28.0 the jsr resolver takes it (pnpm/pnpm#15443) and fails
     * with {@code ERR_PNPM_MISSING_JSR_PACKAGE_SCOPE}; before, the registry resolves {@code ^3.0.0}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aProtocolUnionLeavesTheRegistryFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/jsr-union", version);
    }

    /**
     * {@code lib: ^1.0.0} against the registry's {@code lib@1.0.0} and the workspace's {@code 1.0.0+build.1}: from
     * 11.28.0 a workspace version equal in precedence to the registry's pick is linked (pnpm/pnpm#15232); before, the
     * registry's is locked.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aWorkspaceVersionAsHighAsTheRegistryPickIsLinkedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-build-metadata-range", version);
    }

    /**
     * {@code lib: 1.0.0} with the workspace's {@code 1.0.0+build.1}: from 11.28.0 the exact version matches it as a
     * range (pnpm/pnpm#15340), so the project is linked; before, the registry's {@code lib@1.0.0} is locked.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anExactVersionMatchesAWorkspaceVersionByItsRangeFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-build-metadata-version", version);
    }

    /**
     * {@code workspace:*}, {@code workspace:^} and {@code workspace:1.0} of a project whose version is {@code 1.0}:
     * from 11.28.0 each links it (pnpm/pnpm#15365); before, pnpm fails with
     * {@code ERR_PNPM_NO_MATCHING_VERSION_INSIDE_WORKSPACE}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aNonSemverWorkspaceVersionIsMatchedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-non-semver-star", version);
        PnpmRecording.assertRecorded("pnpm11/workspace-non-semver-caret", version);
        PnpmRecording.assertRecorded("pnpm11/workspace-non-semver-exact", version);
    }

    /**
     * {@code a -> b: catalog:} with the catalog's {@code b: workspace:*} and {@code b -> a: workspace:*} under
     * disallowWorkspaceCycles: from 11.28.0 the catalog entry is an edge (pnpm/pnpm#15591), so pnpm fails with
     * {@code ERR_PNPM_DISALLOW_WORKSPACE_CYCLES}; before, it installs.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aCatalogEntryIsAnEdgeOfTheCycleCheckFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-cycle-through-catalog", version);
    }

    /**
     * {@code a -> b-alias: npm:b@^1.0.0} and {@code b -> a: workspace:*} under disallowWorkspaceCycles: from 11.28.0
     * the alias is an edge (pnpm/pnpm#15606), so pnpm fails with {@code ERR_PNPM_DISALLOW_WORKSPACE_CYCLES}; before,
     * it installs.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anNpmAliasIsAnEdgeOfTheCycleCheckFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-cycle-through-alias", version);
    }

    /**
     * {@code b: file:./b} whose own {@code c: link:c} became {@code link:c2}: from 11.28.0 the lock is out of date
     * (pnpm/pnpm#15356) and records {@code link:c2}; before, it is up to date and kept as it is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aLocalDirectorysMovedLinkIsResolvedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/local-subdependency-link-moved", version);
    }

    /**
     * {@code b: workspace:^1.0.0} injected while the project {@code b} moved to {@code 2.0.0}: from 11.28.0 the lock
     * is out of date (pnpm/pnpm#15435) and pnpm fails with {@code ERR_PNPM_NO_MATCHING_VERSION_INSIDE_WORKSPACE};
     * before, it is kept as it is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aStaleInjectedWorkspaceDependencyIsResolvedFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/injected-workspace-stale", version);
    }

    /**
     * {@code packages: [packages/*, packages/.dev/*, "!**}{@code /tool"]}: from 11.28.0 the negation leaves out
     * {@code packages/.dev/tool} (pnpm/pnpm#15306); before, it is an importer.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aNegatedPatternExcludesADotDirectoryFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-negated-dot-directory", version);
    }

    /**
     * {@code packages: ["**"]} with {@code modulesDir: vendor} and a manifest in {@code vendor/foo}: from 11.28.0 the
     * modules directory holds no project (pnpm/pnpm#15412); before, {@code vendor/foo} is an importer.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void theModulesDirHoldsNoProjectFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-custom-modules-dir", version);
    }

    /**
     * {@code b: link:./b} whose package.json has no version, and {@code a}'s peer {@code b: *} under
     * strictPeerDependencies: from 11.28.0 the link is {@code 0.0.0} (pnpm/pnpm#15472), which the peer admits;
     * before, pnpm fails with {@code ERR_PNPM_PEER_DEP_ISSUES}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aVersionlessLinkSatisfiesAPeerFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/versionless-link-peer", version);
    }

    /**
     * devEngines.runtime {@code node >=18} with {@code onFail: warn}, engineStrict, and a dependency whose engines
     * want Node.js 20: from 11.28.0 a range not downloaded leaves the host's Node.js (pnpm/pnpm#15256); before, its
     * lower bound 18.0.0 is the nodeVersion, and pnpm fails with {@code ERR_PNPM_UNSUPPORTED_ENGINE}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aRuntimeRangeNotDownloadedLeavesTheHostsNodeFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/engines-runtime-range-not-downloaded", version);
    }

    /**
     * devEngines.runtime {@code node ^22.0.0} downloaded and locked at 22.24.0, engineStrict, and a new dependency
     * whose engines want 22.12.0: from 11.28.0 engines are checked against the locked runtime (pnpm/pnpm#15612);
     * before, against the range's lower bound, and pnpm fails with {@code ERR_PNPM_UNSUPPORTED_ENGINE}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void enginesAreCheckedAgainstTheLockedRuntimeFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/engines-runtime-locked-node", version);
    }

    /**
     * pnpm_config__auth with an {@code @} entry for the default registry and then one for the registry the workspace
     * routes {@code @acme} to: from 11.28.0 the scope registry's entry is no default (pnpm/pnpm#15579); before, the
     * last entry is, and the lock records each tarball of the default registry's metadata.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anAuthEntryOfAScopeRegistryIsNoDefaultFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/auth-default-of-a-scope-registry", version);
    }

    /**
     * An env document that pins the release that runs with another entry pinning it too, recorded in packages and
     * snapshots: from 11.28.0 taken as it is (pnpm/pnpm#14958); before, resolved again without it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anEnvDocumentKeepsAnEntryOfTheSameVersionFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/env-document-same-version-entry-" + version, version);
    }

    /**
     * An env document that pins the release that runs, without the snapshot of @pnpm/exe: from 11.28.0 resolved again
     * (pnpm/pnpm#14958); before, taken as it is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void anEnvDocumentWithoutASnapshotIsResolvedAgainFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/env-document-without-a-snapshot-" + version, version);
    }

    /**
     * trustPolicy no-downgrade over {@code x@^1.0.0} whose 1.1.0 has no trust evidence after 1.0.0's staged publish:
     * from 11.28.0 the pick falls back to 1.0.0 (pnpm/pnpm#15553); before, pnpm fails with
     * {@code ERR_PNPM_TRUST_DOWNGRADE}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aTrustDowngradeFallsBackToAnOlderVersionFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/trust-downgrade-fallback", version);
    }

    /**
     * {@code app}'s peer {@code react ^18.0.0 || ^19.0.0}, auto-installed at 18.0.0 while {@code web} depends on
     * {@code ^18.0.0}, which {@code web} then moves to {@code ^19.0.0}: from 11.28.0 the stale pin is resolved again,
     * and {@code app} follows to 19.0.0 (pnpm/pnpm#15629); before, it stays at 18.0.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aStaleAutoInstalledPeerPinIsResolvedAgainFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/stale-auto-installed-peer-pin", version);
    }

    /**
     * A lock with git merge conflicts, both sides recording {@code overrides: {z: 1.0.0}}, which pnpm-workspace.yaml
     * no longer sets: from 11.28.0 the merged lock keeps its overrides (pnpm/pnpm#15488), so {@code z} is resolved
     * again as a removed override's target, to 1.1.0; before, the merge drops them, and {@code z} stays at 1.0.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aMergedLockKeepsItsOverridesFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/merged-lock-removed-override", version);
    }

    /**
     * {@code pkg: file:./pkg.tbz}, a directory: from 11.28.0 a {@code .tbz} names a local tarball (pnpm/pnpm#15313),
     * which pnpm fails to read as a directory ({@code expected a file}, pnpm/pnpm#15266); before, it is a directory
     * pnpm links.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.27.1", "11.28.0"})
    void aBzip2NamedDirectoryIsATarballFrom11280(String version) {
        PnpmRecording.assertRecorded("pnpm11/bzip2-named-directory", version);
    }

    /**
     * A root project named {@code @angular/build}, which pnpm's compatibility entries extend with {@code tslib}: from
     * 11.28.1 the database extends no project's manifest (pnpm/pnpm#13670); before, the root depends on tslib.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void theCompatibilityDatabaseExtendsNoProjectFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/compat-database-project-manifest", version);
    }

    /**
     * {@code x > m1 > m2 > shared@^1.0.0} locked at 1.0.0 beside {@code z}'s {@code shared@1.2.0}, then a new {@code w}
     * whose {@code shared@1.2.0} is a new edge: from 11.28.1 only an importer's update marks {@code shared} updated, so
     * {@code m2} keeps 1.0.0 (pnpm/pnpm#11461); before, {@code m2}'s edge is resolved again and moves to 1.2.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void aNewTransitiveEdgeKeepsTheLockedPinsOfItsAliasFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/transitive-update-keeps-locked-pins", version);
    }

    /**
     * resolutionMode time-based under minimumReleaseAge, {@code a}'s {@code b@^1.0.0} with no version under the
     * time-based cutoff, 1.0.0 immature and 1.1.0 mature: from 11.28.1 the lowest mature one, 1.1.0
     * (pnpm/pnpm#16304); before, the lowest of any age, 1.0.0, and pnpm fails with
     * {@code ERR_PNPM_NO_MATURE_MATCHING_VERSION}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void timeBasedFallsBackToTheReleaseAgeCutoffFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/time-based-release-age-fallback", version);
    }

    /**
     * The same, {@code b}'s only version 1.1.0 mature but after the time-based cutoff: from 11.28.1 its violation is
     * checked against minimumReleaseAge's cutoff, which it passes (pnpm/pnpm#16207); before, the time-based cutoff's
     * violation fails with {@code ERR_PNPM_NO_MATURE_MATCHING_VERSION}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void aTimeBasedPickIsCheckedAgainstTheReleaseAgeCutoffFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/time-based-release-age-recheck", version);
    }

    /**
     * {@code a}'s {@code consumer} with an optional peer {@code opt}, which {@code b} has at 1.0.0, whose own peer
     * {@code react@^17.0.0} {@code a} gives at 18.0.0: from 11.28.1 {@code a} hoists no {@code opt}
     * (pnpm/pnpm#15573); before, it hoists 1.0.0 over react 18.0.0.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void anOptionalPeerProviderWhoseOwnPeersTheImporterRejectsIsNotHoistedFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/optional-peer-provider-own-peers", version);
    }

    /**
     * The root's {@code typescript@2.0.0} and {@code parser}, and {@code shadow}'s own {@code typescript@1.0.0} and
     * {@code parser}, whose {@code wrapper > plugin} peers on both: from 11.28.1 the grandchild {@code plugin} closes
     * the peer diamond, so {@code shadow}'s own parser binds typescript 1.0.0 (pnpm/pnpm#15674); before, only a
     * direct child does, and plugin gets the root's parser over typescript 2.0.0. With and without dedupePeers.
     */
    @ParameterizedTest
    @CsvSource({"peer-diamond-deeper-descendant, 11.28.0", "peer-diamond-deeper-descendant, 11.28.1",
      "peer-diamond-deeper-descendant-dedupe-peers, 11.28.0", "peer-diamond-deeper-descendant-dedupe-peers, 11.28.1"})
    void aDeeperDescendantClosesThePeerDiamondFrom11281(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * engineStrict and nodeVersion 22.0.0 over a patched {@code foo@1.0.0} whose engines want {@code node >=99}: from
     * 11.28.1 its engines are checked once patched, which a lock-only install never does (pnpm/pnpm#15675); before,
     * pnpm fails with {@code ERR_PNPM_UNSUPPORTED_ENGINE}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void aPatchedPackagesEnginesAreCheckedOncePatchedFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/patched-package-engines", version);
    }

    /**
     * {@code a}'s {@code b: workspace:../b} under injectWorkspacePackages: from 11.28.1 an injected {@code file:b}
     * (pnpm/pnpm#15655); before, {@code link:../b}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void aWorkspacePathIsInjectedFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/injected-workspace-path", version);
    }

    /**
     * A lock whose {@code foo@1.0.0} snapshot key carries a patch hash other than its {@code patchedDependencies}
     * one: from 11.28.1 the lock disagrees with itself and is resolved in full (pnpm/pnpm#15336); before, it is up to
     * date and written back as it is.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void aStalePatchHashIsResolvedAgainFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/stale-patch-hash", version);
    }

    /**
     * The root's {@code foo} moved from 1.0.0 to {@code ^1.1.0}, which the lock holds patched for {@code bar}: from
     * 11.28.1 the importer fast path takes no patched version, and the root gets {@code 1.1.0(patch_hash=...)}
     * (pnpm/pnpm#15336); before, the fast path writes a bare {@code 1.1.0}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void theFastPathTakesNoPatchedVersionFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/fast-path-patched-version", version);
    }

    /**
     * pnpm-workspace.yaml's {@code patchedDependencies} as null and with a number for a patch file: from 11.28.1 each
     * is {@code ERR_PNPM_INVALID_PATCHED_DEPENDENCY} (pnpm/pnpm#11379); before, null is no patch.
     */
    @ParameterizedTest
    @CsvSource({"patched-dependencies-null, 11.28.0", "patched-dependencies-null, 11.28.1",
      "patched-dependencies-value-not-a-string, 11.28.1"})
    void thePatchedDependenciesSettingIsAnObjectOfStringsFrom11281(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code packages: false}: from 11.28.1 the workspace manifest is invalid (pnpm/pnpm#11181).
     */
    @Test
    void aFalsePackagesIsInvalidFrom11281() {
        PnpmRecording.assertRecorded("pnpm11/workspace-packages-false", "11.28.1");
    }

    /**
     * Before 11.28.1 such a packages passes the check and the projects reader fails on it as a TypeError.
     */
    @Test
    void aFalsePackagesIsCannotKnowBefore11281() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/workspace-packages-false");

        // when
        Result result = recording.regenerate("11.28.0");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("packages: false");
    }

    /**
     * {@code PNPM_CONFIG_WORKSPACE_DIR=sub}, sub holding its own pnpm-workspace.yaml: before 11.28.1 the variable is
     * not read, and the root's override applies.
     */
    @Test
    void thePnpmWorkspaceDirVariableIsNotReadBefore11281() {
        PnpmRecording.assertRecorded("pnpm11/workspace-dir-pnpm-env", "11.28.0");
    }

    /**
     * From 11.28.1 it names the workspace (pnpm/pnpm#16281), whose config the inputs rooted at the lock's do not hold.
     */
    @Test
    void thePnpmWorkspaceDirVariableNamesTheWorkspaceFrom11281() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/workspace-dir-pnpm-env");

        // when
        Result result = recording.regenerate("11.28.1");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("the config of the workspace in sub");
    }

    /**
     * A setting key {@code ${A:B-overrides}} with B unset: before 11.28.1 it reads B with the fallback, so the key is
     * overrides; from 11.28.1 A:B is a bare name, which fails the replacement (pnpm/pnpm#16225).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.1"})
    void anEnvPlaceholderNameWithAColonIsBareFrom11281(String version) {
        PnpmRecording.assertRecorded("pnpm11/env-placeholder-name-with-a-colon", version);
    }

    /**
     * {@code ${toString}} as a setting's key and as its value: before 11.28.1 it reads Object.prototype's toString;
     * from 11.28.1 it is unset, which fails the replacement (pnpm/pnpm#16225).
     */
    @ParameterizedTest
    @CsvSource({"env-placeholder-prototype-key, 11.28.0", "env-placeholder-prototype-key, 11.28.1",
      "env-placeholder-prototype-value, 11.28.0", "env-placeholder-prototype-value, 11.28.1"})
    void anEnvPlaceholderNamedAfterAPrototypeMemberIsUnsetFrom11281(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A dependency named {@code constructor}, which an importer's plain object of specifiers shadows: every release
     * to 11.28.6 fails on it as a TypeError.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.3"})
    void aDependencyNamedAfterAPrototypeMemberIsCannotKnow(String version) {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/prototype-named-dependency");

        // when
        Result result = recording.regenerate(version);

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("the dependency \"constructor\"");
    }

    /**
     * {@code allowBuilds} as an array: from 11.28.3 it is {@code ERR_PNPM_INVALID_ALLOW_BUILDS} (pnpm/pnpm#16398).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.2", "11.28.3"})
    void allowBuildsIsAnObjectFrom11283(String version) {
        PnpmRecording.assertRecorded("pnpm11/allow-builds-array", version);
    }

    /**
     * {@code allowUnusedPatches: "false"} beside an unused patch: before 11.28.4 the string is true; from 11.28.4 the
     * setting must be a boolean (pnpm/pnpm#16395).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.3", "11.28.4"})
    void allowUnusedPatchesIsABooleanFrom11284(String version) {
        PnpmRecording.assertRecorded("pnpm11/allow-unused-patches-string", version);
    }

    /**
     * {@code ignoredOptionalDependencies} and {@code requiredScripts} as strings: from 11.28.4 each must be an array
     * of strings (pnpm/pnpm#16394).
     */
    @ParameterizedTest
    @CsvSource({"ignored-optional-dependencies-string, 11.28.4", "required-scripts-string, 11.28.3",
      "required-scripts-string, 11.28.4"})
    void theStringArraySettingsAreArraysFrom11284(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code ignoredOptionalDependencies: [fsevent?]} over an optional fsevents: from 11.28.4 the {@code ?} matches
     * one character (pnpm/pnpm#15269), so fsevents leaves the lock.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.3", "11.28.4"})
    void aQuestionMarkMatchesOneCharacterFrom11284(String version) {
        PnpmRecording.assertRecorded("pnpm11/matcher-single-character-wildcard", version);
    }

    /**
     * {@code httpProxy} as a number and as null: from 11.28.5 each must be a string (pnpm/pnpm#16536); from 11.28.6
     * null leaves it unset (pnpm/pnpm#16763).
     */
    @ParameterizedTest
    @CsvSource({"http-proxy-number, 11.28.5", "http-proxy-number, 11.28.6", "http-proxy-null, 11.28.4",
      "http-proxy-null, 11.28.5", "http-proxy-null, 11.28.6"})
    void theProxySettingsAreStringsFrom11285(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Before 11.28.5 a proxy that is no string reaches the fetcher, which fails on it.
     */
    @Test
    void aProxyThatIsNoStringIsCannotKnowBefore11285() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/http-proxy-number");

        // when
        Result result = recording.regenerate("11.28.4");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("httpProxy that is no string");
    }

    /**
     * pnpm_config__auth with a {@code future} key beside {@code @}: from 11.28.6 it is skipped unless it holds an
     * authToken, which fails with a hint at {@code @future} (pnpm/pnpm#16826).
     */
    @ParameterizedTest
    @CsvSource({"auth-scope-key-without-at, 11.28.5", "auth-scope-key-without-at, 11.28.6",
      "auth-scope-key-without-at-with-token, 11.28.5", "auth-scope-key-without-at-with-token, 11.28.6"})
    void anAuthKeyThatIsNoScopeIsSkippedFrom11286(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code allowBuilds} as an array under a devEngines pin with onFail download: 11.28.5 fails on the config, and
     * so does 11.28.6 where the pin is the running release.
     */
    @ParameterizedTest
    @CsvSource({"config-failure-pinned-release, 11.28.5", "config-failure-pinned-running-release, 11.28.6"})
    void aConfigFailureStopsPnpmWithoutAnotherPinnedRelease(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * From 11.28.6 pnpm switches past the config to the release pinned (pnpm/pnpm#16826), whose run no recording
     * holds; the recorder's registry serves no pnpm, so its download failed and the config's error stood.
     */
    @Test
    void aConfigFailureSwitchesToAnotherPinnedReleaseFrom11286() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/config-failure-pinned-release");

        // when
        Result result = recording.regenerate("11.28.6");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("switches to (11.27.0) past a config it cannot read");
    }

    /**
     * A dist tag {@code latest} whose target {@code 1.0.0} is too new, beside {@code 1.0.0-beta.4} and {@code 0.0.1}:
     * from 11.28.3 the prerelease of the target's major ranks above the lower major (pnpm/pnpm#16407).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.2", "11.28.3"})
    void aDistTagFallsBackToAPrereleaseOfItsMajorFrom11283(String version) {
        PnpmRecording.assertRecorded("pnpm11/dist-tag-fallback-tiers", version);
    }

    /**
     * A workspace project whose one dependency is a workspace link, with {@code dependenciesMeta}: from 11.28.4 its
     * importer records the meta too (pnpm/pnpm#16364).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.3", "11.28.4"})
    void everyProjectRecordsItsDependenciesMetaFrom11284(String version) {
        PnpmRecording.assertRecorded("pnpm11/dependencies-meta-of-every-project", version);
    }

    /**
     * A locked package whose entry records a {@code peerDependenciesMeta} its packument lacks, reused while another
     * dependency is added: from 11.28.5 it keeps the lock's peers (pnpm/pnpm#16622).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.4", "11.28.5"})
    void aReusedPackageKeepsItsLockedPeersFrom11285(String version) {
        PnpmRecording.assertRecorded("pnpm11/locked-peers-kept", version);
    }

    /**
     * A provider moved to the version that depends on the lower {@code peerpkg}: from 11.28.5 the consumer's hoisted
     * peer follows the version the run resolved, not the one only the lock holds (pnpm/pnpm#16474).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.4", "11.28.5"})
    void aHoistedPeerFollowsItsProviderFrom11285(String version) {
        PnpmRecording.assertRecorded("pnpm11/hoisted-peer-follows-its-provider", version);
    }

    /**
     * A lock entry whose resolution is a {@code variations} one with no variant: from 11.28.5 it fails the lock's
     * verification (pnpm/pnpm#16611).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.4", "11.28.5"})
    void anEmptyVariationsResolutionFailsVerificationFrom11285(String version) {
        PnpmRecording.assertRecorded("pnpm11/variations-empty", version);
    }

    /**
     * A registry package's {@code patch:} dependency, a path-shaped specifier whose directory is missing: from
     * 11.28.5 it is {@code ERR_PNPM_UNSUPPORTED_PROTOCOL} (pnpm/pnpm#16592).
     */
    @Test
    void anUnsupportedProtocolFailsFrom11285() {
        PnpmRecording.assertRecorded("pnpm11/unsupported-protocol-in-a-missing-directory", "11.28.5");
    }

    /**
     * Before 11.28.5 pnpm links the missing directory, whose absence the inputs do not tell from a directory they
     * leave out.
     */
    @Test
    void anUnsupportedProtocolIsCannotKnowBefore11285() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/unsupported-protocol-in-a-missing-directory");

        // when
        Result result = recording.regenerate("11.28.4");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("the package.json of patch:got");
    }

    /**
     * {@code overrides: {foo>bar: "-"}} over a {@code foo} that names {@code bar} in {@code peerDependenciesMeta}
     * alone: from 11.28.6 the meta goes too (pnpm/pnpm#16682).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.5", "11.28.6"})
    void aRemovalOverrideRemovesAMetaOnlyPeerFrom11286(String version) {
        PnpmRecording.assertRecorded("pnpm11/removal-override-of-a-meta-only-peer", version);
    }

    /**
     * An optional peer {@code b} that the root depends on as {@code workspace:*}: from 11.28.6 the project hoists it
     * as that specifier, linking the workspace project (pnpm/pnpm#16707).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.5", "11.28.6"})
    void anOptionalPeerKeepsTheRootsWorkspaceSpecifierFrom11286(String version) {
        PnpmRecording.assertRecorded("pnpm11/workspace-optional-peer-provider", version);
    }

    /**
     * A package that depends on {@code bravo} and takes it as an optional peer, reached deeper first and then by a
     * parent that provides it: from 11.28.6 the occurrence that owns the children sets the peers, so the snapshot
     * keeps {@code bravo} (pnpm/pnpm#16903); from 11.28.0 to 11.28.5 it has neither.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.0", "11.28.5", "11.28.6"})
    void anOptionalPeerThatIsAlsoADependencyIsSetAtItsChildrenOwnerFrom11286(String version) {
        PnpmRecording.assertRecorded("pnpm11/optional-peer-also-a-dependency", version);
    }

    /**
     * A {@code devEngines.packageManager} range {@code ^11.28.0} under {@code minimumReleaseAge}, the running pnpm
     * published an hour ago and 11.28.0 long before: from 11.28.4 the env document records the newest mature release
     * of the range (pnpm/pnpm#16437); before, the running one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.3", "11.28.4"})
    void aRangePinRecordsAMaturePnpmFrom11284(String version) {
        PnpmRecording.assertRecorded("pnpm11/range-pin-records-a-mature-pnpm", version);
    }

    /**
     * The same range under {@code onFail: download}: 11.28.4 runs no syncEnvLockfile and records itself.
     */
    @Test
    void aRangePinUnderDownloadRecordsTheRunningPnpm() {
        PnpmRecording.assertRecorded("pnpm11/range-pin-under-download", "11.28.4");
    }

    /**
     * A config dependency {@code ^1.0.0} whose newest version is an hour old, under {@code minimumReleaseAge}: from
     * 11.28.6 it resolves to the mature 1.0.0 (pnpm/pnpm#16670).
     */
    @Test
    void aConfigDependencyResolvesUnderTheReleaseAgeFrom11286() {
        PnpmRecording.assertRecorded("pnpm11/config-dependency-release-age", "11.28.6");
    }

    /**
     * In 11.28.5 it resolves to 1.1.0, which the config dependency verifier then rejects (pnpm/pnpm#16613); pnpm
     * names the cutoff of the hour it ran, which the replay's own clock moves.
     */
    @Test
    void anImmatureConfigDependencyFailsItsVerificationIn11285() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/config-dependency-release-age");

        // when
        Result result = recording.regenerate("11.28.5");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.PM_REJECTS);
        assertThat(result.getFailure().getDetail()).contains("[ERR_PNPM_BAD_CONFIG_DEP] Configuration dependency " +
                                                             "\"cfg-x@1.1.0\" was published at " +
                                                             "2026-12-11T06:00:00.000Z, within the minimumReleaseAge " +
                                                             "cutoff");
    }

    /**
     * A packument of {@code a} whose name is {@code b}: from 11.28.7 it is {@code ERR_PNPM_REGISTRY_NAME_MISMATCH}
     * (pnpm/pnpm#16968).
     */
    @Test
    void aPackumentOfAnotherNameFailsFrom11287() {
        PnpmRecording.assertRecorded("pnpm11/registry-name-mismatch", "11.28.7");
    }

    /**
     * {@code overrides: {b: workspace:./packages/b}} in a workspace whose {@code packages/a} depends on {@code b}:
     * from 11.28.7 the path is anchored at the root, so a links {@code ../b} (pnpm/pnpm#17016).
     */
    @Test
    void aWorkspacePathOverrideIsAnchoredAtTheRootFrom11287() {
        PnpmRecording.assertRecorded("pnpm11/override-workspace-path", "11.28.7");
    }

    /**
     * Before 11.28.7 the path is passed on as written, to a directory below {@code packages/a} the inputs do not hold.
     */
    @Test
    void aWorkspacePathOverrideIsCannotKnowBefore11287() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/override-workspace-path");

        // when
        Result result = recording.regenerate("11.28.6");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("packages/a/packages/b");
    }

    /**
     * A package that depends on {@code bravo} and declares it an optional peer: from 11.28.7 its entry records the
     * peer (pnpm/pnpm#17067); then, adding {@code bravo} directly binds it, which the fast path leaves to the
     * resolver.
     */
    @ParameterizedTest
    @CsvSource({"declared-peers-recorded, 11.28.6", "declared-peers-recorded, 11.28.7",
      "declared-peer-added-directly, 11.28.6", "declared-peer-added-directly, 11.28.7"})
    void everyDeclaredPeerIsRecordedFrom11287(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The optional peer {@code p} a hoist picks, from 11.28.7 by the lock's tiers (pnpm/pnpm#17114): in
     * {@code optional-peer-tiers} the lock bound {@code a}'s {@code opt-user} to {@code p@1.0.1}, which only the lock
     * still holds, and {@code b} now resolves {@code p@1.0.0}, which outranks it; in {@code optional-peer-second}
     * {@code a} keeps {@code opt-user(p@1.0.0)} and adds {@code opt-two}, which takes the locked {@code p@1.0.0} over
     * the {@code p@1.0.1} {@code d} now resolves; in {@code optional-peer-unlisted} the new {@code c} has no locked
     * peers, so its {@code opt-user} takes the highest. Before, the highest of every version.
     */
    @ParameterizedTest
    @CsvSource({"optional-peer-tiers, 11.28.6", "optional-peer-tiers, 11.28.7",
      "optional-peer-second, 11.28.6", "optional-peer-second, 11.28.7",
      "optional-peer-unlisted, 11.28.6", "optional-peer-unlisted, 11.28.7"})
    void anOptionalPeerIsPickedByTheLockfileTiersFrom11287(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code lib}'s auto-installed peer {@code p}, which {@code app} names as 1.0.0: from 11.28.7 its pin is released
     * where any specifier of {@code p} rejects it, and the versions a specifier names exactly lose the lock's weight
     * (pnpm/pnpm#17077). In {@code stale-peer-pin-any} {@code p} is locked at 1.0.0 and {@code other} now names 2.0.0,
     * so it moves to 2.0.0, where before {@code app} still accepts the pin; in {@code stale-peer-pin-named} it is locked
     * at 2.0.0, which {@code app} rejects, and stays there as 1.0.0 loses the lock's weight.
     */
    @ParameterizedTest
    @CsvSource({"stale-peer-pin-any, 11.28.6", "stale-peer-pin-any, 11.28.7",
      "stale-peer-pin-named, 11.28.6", "stale-peer-pin-named, 11.28.7"})
    void aPeerPinIsReleasedWhereAnyOverlappingSpecifierRejectsItFrom11287(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Under {@code injectWorkspacePackages}, {@code consumer} depends on {@code n}, whose {@code q} takes its peer
     * {@code foo} from an ancestor, and now adds {@code foo@100.1.0}: from 11.28.7 {@code n} is recorded as the
     * injected copy it resolves to (pnpm/pnpm#17075); before, it keeps its locked {@code link:}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.6", "11.28.7"})
    void anInjectedWorkspaceDependencyIsRecordedAsItResolvesFrom11287(String version) {
        PnpmRecording.assertRecorded("pnpm11/injected-link-follows-peers", version);
    }

    /**
     * {@code sharedWorkspaceLockfile: false} and a patch of {@code is-odd}, which {@code a} depends on and {@code b}
     * does not: from 11.28.7 one check over every project's lock finds it used and {@code b}'s lock is written
     * (pnpm/pnpm#17155); in {@code unshared-unused-patch-everywhere} no project depends on it, so it is still
     * {@code ERR_PNPM_UNUSED_PATCH}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"unshared-unused-patch", "unshared-unused-patch-everywhere"})
    void theUnsharedProjectsPatchesAreVerifiedTogetherFrom11287(String recording) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, "11.28.7");
    }

    /**
     * Before 11.28.7 the root project's own install fails on the patch, and whether pnpm writes {@code b}'s lock before
     * it does is not in the port.
     */
    @Test
    void anUnsharedProjectsUnusedPatchIsCannotKnowBefore11287() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/unshared-unused-patch");

        // when
        Result result = recording.regenerate("11.28.6");

        // then
        assertThat(result.getFailure()).isNotNull();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("The following patches were not used: is-odd@1.0.0");
    }

    /**
     * {@code autoInstallPeersFromHighestMatch: "yes"} and {@code externalDependencies: foo}: from 11.28.7 each is
     * {@code ERR_PNPM_INVALID_SETTING} (pnpm/pnpm#17153).
     */
    @ParameterizedTest
    @CsvSource({"highest-match-string, 11.28.6", "highest-match-string, 11.28.7",
      "external-dependencies-string, 11.28.6", "external-dependencies-string, 11.28.7"})
    void theHighestMatchAndExternalDependenciesSettingsAreValidatedFrom11287(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Two workspace projects that depend on each other through {@code link:}, under {@code disallowWorkspaceCycles}:
     * from 11.28.7 the links are edges of the projects graph, so the cycle fails (pnpm/pnpm#17177).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.6", "11.28.7"})
    void aLinkDependencyIsAnEdgeOfTheProjectsGraphFrom11287(String version) {
        PnpmRecording.assertRecorded("pnpm11/link-workspace-cycle", version);
    }

    /**
     * A {@code 1.0.0+r1} specifier: from 11.28.7 registry revisions are {@code ERR_PNPM_REGISTRY_REVISIONS_UNSUPPORTED}
     * (pnpm/pnpm#17092).
     */
    @Test
    void aRegistryRevisionFailsFrom11287() {
        PnpmRecording.assertRecorded("pnpm11/registry-revision-spec", "11.28.7");
    }

    /**
     * A download pin of the running pnpm under {@code trustPolicy: no-downgrade}, an older release published by a
     * trusted publisher: from 11.28.7 the pin resolves under the trust policy and fails as a downgrade
     * (pnpm/pnpm#17038).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.6", "11.28.7"})
    void thePinnedPnpmResolvesUnderTheTrustPolicyFrom11287(String version) {
        PnpmRecording.assertRecorded("pnpm11/trust-policy-pinned-pnpm-" + version, version);
    }

    /**
     * A lock pinning {@code foo@1.0.0}, then {@code a} (foo 1.1.0) depending on {@code b} (foo ^1.0.0): from 11.28.7
     * the version resolved higher in the chain outweighs the lock's pin, so b takes 1.1.0 and one foo is left
     * (pnpm/pnpm#17090).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.6", "11.28.7"})
    void aResolvedVersionOutweighsTheLocksPinFrom11287(String version) {
        PnpmRecording.assertRecorded("pnpm11/preferred-version-weight-tiers", version);
    }

    /**
     * An env document that locks a config dependency the workspace no longer declares: from 11.28.7 it is dropped
     * (pnpm/pnpm#17149).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.6", "11.28.7"})
    void anUndeclaredConfigDependencyIsDroppedFrom11287(String version) {
        PnpmRecording.assertRecorded("pnpm11/config-dependency-undeclared", version);
    }

    /**
     * {@code file:./a} depending on {@code file:../b}, whose dependencies grew: from 11.28.7 the directory beneath is
     * checked too, so b's snapshot takes the new dependency (pnpm/pnpm#17141).
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.6", "11.28.7"})
    void aLocalDirectoryBeneathALocalDirectoryIsCheckedFrom11287(String version) {
        PnpmRecording.assertRecorded("pnpm11/local-directory-transitive", version);
    }

    /**
     * {@code namedRegistries} declaring a prefix for a registry the lock's plain keys resolved from: from 11.28.9 the
     * keys name it, without moving a version, in {@code registry-key-scope} and, with a dependency dropped too, in
     * {@code registry-key-drop}. Of two prefixes of one registry the smallest is written
     * ({@code registry-key-several}), {@code jsr:} and {@code work:} share a key ({@code registry-key-jsr}), and so do
     * a catalog's ({@code registry-key-catalog}); packages of two registries keep two ({@code registry-key-two},
     * pnpm/pnpm#17259).
     */
    @ParameterizedTest
    @CsvSource({"registry-key-scope, 11.28.8", "registry-key-scope, 11.28.9", "registry-key-scope, 11.28.11",
      "registry-key-drop, 11.28.8", "registry-key-drop, 11.28.9", "registry-key-drop, 11.28.11",
      "registry-key-several, 11.28.8", "registry-key-several, 11.28.9", "registry-key-several, 11.28.11",
      "registry-key-jsr, 11.28.8", "registry-key-jsr, 11.28.9", "registry-key-jsr, 11.28.11",
      "registry-key-catalog, 11.28.8", "registry-key-catalog, 11.28.9", "registry-key-catalog, 11.28.11",
      "registry-key-two, 11.28.8", "registry-key-two, 11.28.9", "registry-key-two, 11.28.11"})
    void aKeyNamesTheRegistryOfItsPackageFrom11289(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Prefixes that name the default registry: from 11.28.9 its packages' keys carry the smallest, from 11.28.11 none,
     * which rewrites the keys 11.28.9 wrote ({@code registry-key-default-qualified}); a package whose scope routes
     * elsewhere keeps the prefix ({@code registry-key-routed}, pnpm/pnpm#17581).
     */
    @ParameterizedTest
    @CsvSource({"registry-key-default, 11.28.8", "registry-key-default, 11.28.9", "registry-key-default, 11.28.11",
      "registry-key-default-qualified, 11.28.8", "registry-key-default-qualified, 11.28.9",
      "registry-key-default-qualified, 11.28.11", "registry-key-routed, 11.28.8", "registry-key-routed, 11.28.9",
      "registry-key-routed, 11.28.11"})
    void aPackageOfTheDefaultRegistryKeepsAPlainKeyFrom112811(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A download pin of the running pnpm, with a prefix that names the default registry: the env document's keys carry
     * it from 11.28.9 and no longer from 11.28.11.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.28.8", "11.28.9", "11.28.11"})
    void theEnvDocumentsKeysNameTheRegistryFrom11289(String version) {
        PnpmRecording.assertRecorded("pnpm11/registry-key-env-" + version, version);
    }

    /**
     * A lock 11.28.9 wrote with {@code work:1.0.0} for the plain {@code ^1.0.0} of a {@code file:} dependency's child,
     * which is up to date from 11.28.9 ({@code registry-key-local}), and for an importer's range edited to
     * {@code ^2.0.0}, which from 11.28.9 no longer is ({@code registry-key-broken}, pnpm/pnpm#17259).
     */
    @ParameterizedTest
    @CsvSource({"registry-key-local, 11.28.8", "registry-key-local, 11.28.9", "registry-key-local, 11.28.11",
      "registry-key-broken, 11.28.8", "registry-key-broken, 11.28.9", "registry-key-broken, 11.28.11"})
    void aQualifiedVersionIsCheckedAgainstAPlainRangeFrom11289(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An optional dependency its registry no longer has, which the lock holds from {@code work}: from 11.28.9 it fails
     * a {@code work:} specifier and no longer a plain range, which resolves from another registry (pnpm/pnpm#17365).
     */
    @ParameterizedTest
    @CsvSource({"registry-key-optional, 11.28.8", "registry-key-optional, 11.28.9", "registry-key-optional, 11.28.11",
      "registry-key-optional-plain, 11.28.8", "registry-key-optional-plain, 11.28.9",
      "registry-key-optional-plain, 11.28.11"})
    void aFailingOptionalDependencyIsKeptOnlyFromItsRegistryFrom11289(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A {@code workspace:./…} dependency whose package has a {@code catalog:} child: from 11.28.9 the catalog's entry
     * replaces it, before it is {@code ERR_PNPM_SPEC_NOT_SUPPORTED_BY_ANY_RESOLVER} (pnpm/pnpm#17297). The relative
     * {@code workspace:} path an injected package declares starts at that package, before at the project, outside the
     * workspace here (pnpm/pnpm#17289).
     */
    @ParameterizedTest
    @CsvSource({"workspace-path-catalog-child, 11.28.8", "workspace-path-catalog-child, 11.28.9",
      "workspace-path-child-injected, 11.28.9", "workspace-path-child-inject-workspace-packages, 11.28.9"})
    void aWorkspacePathResolvesAsAWorkspacePackageFrom11289(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An override that gives a registry package a {@code file:} directory, whose dependencies grew: from 11.28.10 the
     * lock takes the new one (pnpm/pnpm#17493); unchanged, the lock stays as it is.
     */
    @ParameterizedTest
    @CsvSource({"nested-directory-changed, 11.28.9", "nested-directory-changed, 11.28.10",
      "nested-directory-optional, 11.28.9", "nested-directory-optional, 11.28.10",
      "nested-directory-unchanged, 11.28.9", "nested-directory-unchanged, 11.28.10"})
    void aDirectoryBeneathARegistryPackageIsCheckedFrom112810(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code excludeLinksFromLockfile} over a lock whose {@code is-odd@3.0.1} the registry has deprecated since: from
     * 11.28.11 a range that links a workspace package and is not in the lock keeps the lock up to date, before it is
     * resolved again and takes the deprecation (pnpm/pnpm#17463, pnpm/pnpm#17626).
     */
    @ParameterizedTest
    @CsvSource({"excluded-link-plain-range, 11.28.10", "excluded-link-plain-range, 11.28.11",
      "excluded-link-catalog-range, 11.28.10", "excluded-link-catalog-range, 11.28.11"})
    void aLockWithoutItsWorkspaceLinksIsUpToDateFrom112811(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code *} locked at a prerelease, a later one published since: from 11.28.11 the lock is up to date
     * (pnpm/pnpm#17595).
     */
    @ParameterizedTest
    @CsvSource({"star-range-locked-prerelease, 11.28.10", "star-range-locked-prerelease, 11.28.11"})
    void aLockedPrereleaseSatisfiesAStarRangeFrom112811(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A relative override under {@code sharedWorkspaceLockfile: false}, its directory in both the workspace root and
     * the project: from 11.28.11 the root's is taken (pnpm/pnpm#17703).
     */
    @ParameterizedTest
    @CsvSource({"override-path-unshared-lock-link, 11.28.10", "override-path-unshared-lock-link, 11.28.11",
      "override-path-unshared-lock-file, 11.28.10", "override-path-unshared-lock-file, 11.28.11"})
    void anOverridePathStartsAtTheWorkspaceRootFrom112811(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code excludeLinksFromLockfile}: from 11.28.12 a {@code catalog:} dependency whose entry is {@code workspace:*}
     * is recorded, and a dependency that links a workspace package now loses its former entry (pnpm/pnpm#17850).
     */
    @ParameterizedTest
    @CsvSource({"excluded-link-catalog-workspace, 11.28.11", "excluded-link-catalog-workspace, 11.28.12",
      "excluded-link-stale-entry, 11.28.11", "excluded-link-stale-entry, 11.28.12"})
    void anExcludedLinkFollowsItsCatalogEntryFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A lock's link to a directory without a package.json is resolved again from 11.28.12, and one of a bare
     * {@code workspace:} to a prerelease and of {@code workspace:1} to the version {@code 1} no longer is
     * (pnpm/pnpm#17706).
     */
    @ParameterizedTest
    @CsvSource({"workspace-link-without-manifest, 11.28.11", "workspace-link-without-manifest, 11.28.12",
      "workspace-bare-range-prerelease, 11.28.11", "workspace-bare-range-prerelease, 11.28.12",
      "workspace-version-not-semver, 11.28.11", "workspace-version-not-semver, 11.28.12"})
    void aWorkspaceLinkIsJudgedAsTheResolverPicksFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code file:.\\lib}, which the lock writes with slashes: from 11.28.12 the lock is up to date (pnpm/pnpm#17720).
     */
    @ParameterizedTest
    @CsvSource({"file-dependency-backslash-path, 11.28.11", "file-dependency-backslash-path, 11.28.12"})
    void aBackslashPathIsUpToDateFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A {@code file:} dependency whose package has a {@code catalog:} child, in a lock that resolved it: from 11.28.12
     * the lock is resolved again, which is {@code ERR_PNPM_SPEC_NOT_SUPPORTED_BY_ANY_RESOLVER} (pnpm/pnpm#17722).
     */
    @ParameterizedTest
    @CsvSource({"file-dependency-catalog-child, 11.28.11", "file-dependency-catalog-child, 11.28.12"})
    void aCatalogChildOfAFileDependencyIsRefusedFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A workspace package injected anew, whose project the lock pins to an older version of its dependency: from
     * 11.28.12 the injected package takes that version (pnpm/pnpm#17896).
     */
    @ParameterizedTest
    @CsvSource({"injected-package-keeps-its-project-pins, 11.28.11",
      "injected-package-keeps-its-project-pins, 11.28.12"})
    void aNewlyInjectedPackageKeepsItsProjectsPinsFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A link to a project's {@code publishConfig.directory}, which has not been built: from 11.28.1 the lock is up to
     * date (pnpm/pnpm#15702).
     */
    @ParameterizedTest
    @CsvSource({"workspace-link-publish-directory, 11.28.0", "workspace-link-publish-directory, 11.28.1"})
    void aPublishDirectoryHasItsProjectsManifestFrom11281(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A project whose {@code publishConfig.directory} is another project's directory: from 11.28.12 that project's own
     * manifest judges a link to it.
     */
    @ParameterizedTest
    @CsvSource({"workspace-link-publish-directory-of-another-project, 11.28.11",
      "workspace-link-publish-directory-of-another-project, 11.28.12"})
    void aProjectsDirectoryKeepsItsManifestFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A project of another operating system whose engines do not match either: from 11.28.12 that is
     * {@code ERR_PNPM_UNSUPPORTED_ENGINE}, before only the platform is warned about (pnpm/pnpm#17789).
     */
    @ParameterizedTest
    @CsvSource({"project-engines-behind-platform, 11.28.11", "project-engines-behind-platform, 11.28.12",
      "workspace-engines-behind-platform, 11.28.11", "workspace-engines-behind-platform, 11.28.12"})
    void aPlatformMismatchHidesNoEnginesFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Under {@code engineStrict}, a project whose {@code engines.node} only the runtime it downloads for itself
     * satisfies: from 11.28.12 it is checked against that one, unless {@code nodeVersion} is set (pnpm/pnpm#17849).
     */
    @ParameterizedTest
    @CsvSource({"workspace-project-own-runtime, 11.28.11", "workspace-project-own-runtime, 11.28.12",
      "workspace-project-runtime-of-its-own-and-the-root, 11.28.11",
      "workspace-project-runtime-of-its-own-and-the-root, 11.28.12",
      "workspace-project-runtime-under-node-version, 11.28.11",
      "workspace-project-runtime-under-node-version, 11.28.12"})
    void aProjectsEnginesAreCheckedAgainstItsOwnRuntimeFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Under {@code engineStrict}, a project whose {@code engines.node} only the locked version of its runtime range, or
     * of the root's, satisfies: from 11.28.13 it is checked against that one, before against the lower bound
     * (pnpm/pnpm#18141).
     */
    @ParameterizedTest
    @CsvSource({"workspace-project-locked-runtime, 11.28.12", "workspace-project-locked-runtime, 11.28.13",
      "workspace-root-locked-runtime, 11.28.12", "workspace-root-locked-runtime, 11.28.13",
      "workspace-project-locked-runtime-own-lock, 11.28.12", "workspace-project-locked-runtime-own-lock, 11.28.13"})
    void aProjectsEnginesAreCheckedAgainstTheLockedRuntimeFrom112813(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An exact {@code engines.runtime} beside {@code devEngines.runtime}, neither of them downloaded: from 11.28.13
     * {@code nodeVersion} is the one of {@code engines}, before {@code devEngines} decides, even where its range names no
     * version (pnpm/pnpm#18141).
     */
    @ParameterizedTest
    @CsvSource({"engines-runtime-before-dev-engines, 11.28.12", "engines-runtime-before-dev-engines, 11.28.13",
      "exact-runtime-beside-a-range, 11.28.12", "exact-runtime-beside-a-range, 11.28.13"})
    void theRuntimeOfEnginesComesFirstFrom112813(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A package that asks for the Node.js runtime {@code ^24.0.0}, in a lock that has 24.5.0 for it: from 11.28.12 that
     * one is kept, before the newest of the range is resolved, which takes the index of the day (pnpm/pnpm#17986).
     */
    @ParameterizedTest
    @CsvSource({"locked-runtime-of-a-directory-package, 11.28.12", "locked-runtime-of-a-package, 11.28.12"})
    void aPackagesLockedRuntimeIsKeptInItsRangeFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A registry URL of the project that holds an environment variable: from 11.28.12
     * {@code ERR_PNPM_REGISTRY_ENV_NOT_EXPANDED}, before the registry is left out (pnpm/pnpm#17764).
     */
    @ParameterizedTest
    @CsvSource({"registry-from-environment, 11.28.11", "registry-from-environment, 11.28.12",
      "scoped-registry-from-environment, 11.28.11", "scoped-registry-from-environment, 11.28.12",
      "named-registry-from-environment, 11.28.11", "named-registry-from-environment, 11.28.12",
      "npmrc-registry-from-environment, 11.28.11", "npmrc-registry-from-environment, 11.28.12"})
    void aRegistryUrlTakesNothingFromTheEnvironmentFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code devEngines.packageManager} with {@code onFail: error}, a range the running pnpm satisfies: from 11.28.10 the
     * env document records the range, before the running release (pnpm/pnpm#17427).
     */
    @ParameterizedTest
    @CsvSource({"package-manager-pin-recorded-without-switch, 11.28.9",
      "package-manager-pin-recorded-without-switch, 11.28.10"})
    void aPinPnpmDoesNotSwitchToIsRecordedAsWrittenFrom112810(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A setting of pnpm-workspace.yaml that names an unset environment variable: {@code httpProxy} is left out from
     * 11.11.0 and {@code userAgent} from 11.28.0, before the install fails on it.
     */
    @ParameterizedTest
    @CsvSource({"proxy-from-environment, 11.10.0", "proxy-from-environment, 11.11.0",
      "user-agent-from-environment, 11.27.0", "user-agent-from-environment, 11.28.0"})
    void aRequestSettingTakesNothingFromTheEnvironment(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Projects whose copies of a package differ only in the optional peers below them: from 11.28.11 the variants of
     * the children settle before the parents are compared, and those of a cycle together (pnpm/pnpm#17669).
     */
    @ParameterizedTest
    @CsvSource({"dedupe-peers-through-a-shared-child, 11.28.10", "dedupe-peers-through-a-shared-child, 11.28.11",
      "dedupe-peers-through-nested-children, 11.28.10", "dedupe-peers-through-nested-children, 11.28.11",
      "dedupe-peers-in-a-cycle, 11.28.10", "dedupe-peers-in-a-cycle, 11.28.11"})
    void peerDedupeSettlesChildVariantsFirstFrom112811(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code dedupePeerDependents: false}, an optional peer that only another project of the workspace has: from
     * 11.28.12 it stays unbound, unless the project's own graph has it; the pin of a lock written otherwise goes too
     * (pnpm/pnpm#17726).
     */
    @ParameterizedTest
    @CsvSource({"optional-peer-of-another-project, 11.28.11", "optional-peer-of-another-project, 11.28.12",
      "locked-optional-peer-of-another-project, 11.28.11", "locked-optional-peer-of-another-project, 11.28.12",
      "optional-peer-in-the-projects-own-graph, 11.28.12"})
    void withoutPeerDedupeAnOptionalPeerComesFromTheProjectsOwnGraphFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An optional peer another project has, whose own required peers would have to be hoisted with it: from 11.28.12
     * it is taken only where each of them, and theirs, is satisfied in this project, before only where its own peers
     * accept what the project provides (pnpm/pnpm#17770, pnpm/pnpm#17788).
     */
    @ParameterizedTest
    @CsvSource({"optional-peer-with-an-unsatisfied-required-peer, 11.28.11",
      "optional-peer-with-an-unsatisfied-required-peer, 11.28.12",
      "optional-peer-with-a-satisfied-required-peer, 11.28.12",
      "optional-peer-with-conflicting-required-peers, 11.28.11",
      "optional-peer-with-conflicting-required-peers, 11.28.12",
      "optional-peer-with-compatible-required-peers, 11.28.12",
      "optional-peer-with-an-unsatisfied-fetched-peer, 11.28.11",
      "optional-peer-with-an-unsatisfied-fetched-peer, 11.28.12",
      "optional-peer-with-a-satisfied-fetched-peer, 11.28.12", "optional-peer-with-an-unresolvable-peer, 11.28.11",
      "optional-peer-with-an-unresolvable-peer, 11.28.12"})
    void anOptionalPeerIsTakenWithItsRequiredPeersFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An optional peer left unbound because its candidate was rejected, beside another project that binds it: from
     * 11.28.12 peer dedupe does not bind it again, nor does the dedupe of an injected project (pnpm/pnpm#17787).
     */
    @ParameterizedTest
    @CsvSource({"rejected-optional-peer-beside-a-bound-one, 11.28.11",
      "rejected-optional-peer-beside-a-bound-one, 11.28.12",
      "rejected-optional-peer-of-an-injected-project, 11.28.11",
      "rejected-optional-peer-of-an-injected-project, 11.28.12"})
    void peerDedupeKeepsARejectedOptionalPeerUnboundFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Two packages that ask for a peer from a directory, an alias or a tag: from 11.28.12 the peer is installed from
     * what they ask for, and not joined with {@code ||} where that differs (pnpm/pnpm#17753).
     */
    @ParameterizedTest
    @CsvSource({"directory-peer-range, 11.28.11", "directory-peer-range, 11.28.12",
      "directory-peer-range-from-highest-match, 11.28.12", "conflicting-directory-peer-ranges, 11.28.12",
      "alias-peer-range, 11.28.11", "alias-peer-range, 11.28.12", "tag-peer-range, 11.28.11",
      "tag-peer-range, 11.28.12"})
    void aPeerIsInstalledFromItsSourceFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Packages whose peers ask for {@code catalog:} and {@code catalog:default}: from 11.28.12 each is the range of
     * the catalog (pnpm/pnpm#17753).
     */
    @ParameterizedTest
    @CsvSource({"catalog-peer-range, 11.28.11", "catalog-peer-range, 11.28.12",
      "catalog-peer-range-from-highest-match, 11.28.11", "catalog-peer-range-from-highest-match, 11.28.12"})
    void aPeerOfACatalogHasItsRangeFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An optional peer whose package is in the project only because it was hoisted for another one, at a version out
     * of its range: from 11.28.13 it stays unbound there, while a project that declares that version still binds it
     * (pnpm/pnpm#18163).
     */
    @ParameterizedTest
    @CsvSource({"hoisted-provider-outside-an-optional-peer-range, 11.28.12",
      "hoisted-provider-outside-an-optional-peer-range, 11.28.13",
      "hoisted-provider-in-an-optional-peer-range, 11.28.13",
      "hoisted-provider-outside-a-nested-optional-peer-range, 11.28.12",
      "hoisted-provider-outside-a-nested-optional-peer-range, 11.28.13",
      "hoisted-provider-before-a-declared-one, 11.28.12", "hoisted-provider-before-a-declared-one, 11.28.13",
      "declared-provider-before-a-hoisted-one, 11.28.12", "declared-provider-before-a-hoisted-one, 11.28.13",
      "hoisted-provider-without-peer-dedupe, 11.28.12", "hoisted-provider-without-peer-dedupe, 11.28.13"})
    void anOptionalPeerIsNotBoundToAHoistedProviderOutOfItsRangeFrom112813(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A required peer that no version the install resolved satisfies: from 11.28.12 each project, and one new to the
     * lock by every package's, has it at the version its lock entries pin it at, before at the highest the lock holds
     * (pnpm/pnpm#18016).
     */
    @ParameterizedTest
    @CsvSource({"importer-pin-of-a-required-peer, 11.28.11", "importer-pin-of-a-required-peer, 11.28.12",
      "importer-pin-of-another-packages-peer, 11.28.11", "importer-pin-of-another-packages-peer, 11.28.12",
      "new-importer-pin-of-a-required-peer, 11.28.11", "new-importer-pin-of-a-required-peer, 11.28.12"})
    void aMissingRequiredPeerIsHoistedAtTheProjectsPinFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An auto-installed peer whose locked version a project's range records, beside another project's new range that
     * rejects it: from 11.28.12 it stays, unless that project names another version exactly (pnpm/pnpm#18044).
     */
    @ParameterizedTest
    @CsvSource({"peer-pin-in-a-projects-range, 11.28.11", "peer-pin-in-a-projects-range, 11.28.12",
      "peer-pin-in-a-projects-range-with-a-cycle, 11.28.11", "peer-pin-in-a-projects-range-with-a-cycle, 11.28.12",
      "peer-pin-overruled-by-an-exact-version, 11.28.12"})
    void aPeerPinAProjectsRangeRecordsStaysFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A project the lock does not list, whose optional peer packages of other projects are locked with: from 11.28.12
     * it is bound to the version they are pinned at, by a hashed suffix too (pnpm/pnpm#18053).
     */
    @ParameterizedTest
    @CsvSource({"new-importer-pins-of-peers, 11.28.11", "new-importer-pins-of-peers, 11.28.12",
      "new-importer-pins-of-hashed-peers, 11.28.11", "new-importer-pins-of-hashed-peers, 11.28.12",
      "locked-cyclic-peers-hashed, 11.28.12"})
    void aNewProjectTakesThePeerPinsOfTheWholeLockFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A peer provider the lock records for a package, still in the graph below dependencies that resolved as before:
     * from 11.28.12 it is kept though the project has a provider of its own, where that one did not change; where the
     * provider moved into a cycle it is not (pnpm/pnpm#18045).
     */
    @ParameterizedTest
    @CsvSource({"locked-provider-of-an-unchanged-importer, 11.28.11",
      "locked-provider-of-an-unchanged-importer, 11.28.12", "locked-provider-without-peer-dedupe, 11.28.11",
      "locked-provider-without-peer-dedupe, 11.28.12", "locked-provider-in-a-cycle, 11.28.11",
      "locked-provider-in-a-cycle, 11.28.12"})
    void aLockedPeerProviderIsKeptWhereItIsStillReachableFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An aliased package below which another version of it provides a peer: from 11.28.12 its dep path names that
     * peer, before it was taken for the package itself (pnpm/pnpm#18047).
     */
    @ParameterizedTest
    @CsvSource({"peer-of-its-own-name, 11.28.11", "peer-of-its-own-name, 11.28.12",
      "peer-of-its-own-name-without-peer-dedupe, 11.28.11", "peer-of-its-own-name-without-peer-dedupe, 11.28.12",
      "peer-of-its-own-name-hashed, 11.28.11", "peer-of-its-own-name-hashed, 11.28.12"})
    void anotherVersionOfAPackageIsNotItsOwnPeerFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Packages whose peers form a cycle: from 11.28.12 each dep path names what the rest of its cycle is bound to, so
     * that two bound otherwise no longer share one (pnpm/pnpm#18048).
     */
    @ParameterizedTest
    @CsvSource({"cyclic-peer-of-a-moved-provider, 11.28.11", "cyclic-peer-of-a-moved-provider, 11.28.12",
      "cyclic-peer-of-a-moved-provider-hashed, 11.28.11", "cyclic-peer-of-a-moved-provider-hashed, 11.28.12",
      "cyclic-peers-of-two-importers, 11.28.11", "cyclic-peers-of-two-importers, 11.28.12",
      "cyclic-peers-without-peer-dedupe, 11.28.11", "cyclic-peers-without-peer-dedupe, 11.28.12",
      "cyclic-peers-through-ancestors, 11.28.11", "cyclic-peers-through-ancestors, 11.28.12",
      "cyclic-peer-by-alias, 11.28.11", "cyclic-peer-by-alias, 11.28.12",
      "cyclic-optional-peers, 11.28.11", "cyclic-optional-peers, 11.28.12",
      "cyclic-peers-of-a-shared-provider, 11.28.11", "cyclic-peers-of-a-shared-provider, 11.28.12"})
    void theDepPathOfACyclicPeerNamesWhatItsCycleIsBoundToFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A selector with a range matches a {@code catalog:} dependency by its catalog's entry from 11.28.12, before only
     * one without a range does (pnpm/pnpm#17924).
     */
    @ParameterizedTest
    @CsvSource({"override-by-catalog-entry, 11.28.11", "override-by-catalog-entry, 11.28.12",
      "override-by-named-catalog-entry, 11.28.11", "override-by-named-catalog-entry, 11.28.12",
      "override-of-a-catalog-peer, 11.28.11", "override-of-a-catalog-peer, 11.28.12",
      "override-of-a-catalog-child, 11.28.11", "override-of-a-catalog-child, 11.28.12",
      "override-of-an-injected-catalog-child, 11.28.11", "override-of-an-injected-catalog-child, 11.28.12"})
    void anOverrideMatchesACatalogDependencyByItsEntryFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A path an override gives a package without a directory starts at the workspace root; a {@code workspace:} one
     * does from 11.28.12, before which pnpm looks for it from the project (pnpm/pnpm#17947).
     */
    @ParameterizedTest
    @CsvSource({"workspace-path-override-of-a-dependency, 11.28.12",
      "workspace-path-override-of-a-directory-child, 11.28.12", "file-override-of-a-dependency, 11.28.8",
      "file-override-of-a-dependency, 11.28.12", "file-override-of-a-dependency-injected, 11.28.8",
      "file-override-of-a-dependency-injected, 11.28.12"})
    void anOverridePathOfADependencyStartsAtTheWorkspaceRoot(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Of several override selectors that match, the narrowest is taken from 11.28.13, whatever the order they are
     * declared in (pnpm/pnpm#18071).
     */
    @ParameterizedTest
    @CsvSource({"override-selectors-nested, 11.28.12", "override-selectors-nested, 11.28.13",
      "override-selectors-star, 11.28.12", "override-selectors-star, 11.28.13",
      "override-selectors-overlapping, 11.28.12", "override-selectors-overlapping, 11.28.13",
      "override-selectors-chained, 11.28.12", "override-selectors-chained, 11.28.13",
      "override-selectors-parents, 11.28.12", "override-selectors-parents, 11.28.13"})
    void theNarrowestOverrideSelectorIsTakenFrom112813(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A path a directory package declares starts at that directory from 11.28.13, and is compared with the one the
     * lock records (pnpm/pnpm#18052).
     */
    @ParameterizedTest
    @CsvSource({"local-child-bare-path, 11.28.12", "local-child-bare-path, 11.28.13", "local-child-link, 11.28.12",
      "local-child-link, 11.28.13", "local-child-link-with-dependencies, 11.28.12",
      "local-child-link-with-dependencies, 11.28.13", "local-child-link-beside-a-peer, 11.28.13",
      "local-child-of-an-injected-project, 11.28.13",
      "local-child-bare-path-injected, 11.28.13", "local-child-of-a-nested-directory, 11.28.13",
      "local-child-bare-path-locked, 11.28.12", "local-child-bare-path-locked, 11.28.13"})
    void aPathADirectoryPackageDeclaresStartsAtItFrom112813(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A {@code catalog:} peer of a directory package is installed again where its catalog's entry no longer admits
     * the locked package from 11.28.13, unless a dependency in scope provides it (pnpm/pnpm#18129).
     */
    @ParameterizedTest
    @CsvSource({"catalog-peer-out-of-range, 11.28.12", "catalog-peer-out-of-range, 11.28.13",
      "catalog-peer-of-another-package, 11.28.12", "catalog-peer-of-another-package, 11.28.13",
      "catalog-peer-shadowing-a-dependency, 11.28.12", "catalog-peer-shadowing-a-dependency, 11.28.13",
      "catalog-peer-of-a-nested-directory, 11.28.12", "catalog-peer-of-a-nested-directory, 11.28.13",
      "catalog-peer-provided, 11.28.12", "catalog-peer-provided, 11.28.13"})
    void aCatalogPeerTheEntryNoLongerAdmitsIsResolvedAgainFrom112813(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A changed dependency whose locked packages have peers is resolved from 11.28.12, where before its locked key
     * was reused as it stands (pnpm/pnpm#17982).
     */
    @ParameterizedTest
    @CsvSource({"fast-update-adds-a-peer-dependent, 11.28.11", "fast-update-adds-a-peer-dependent, 11.28.12",
      "fast-update-retargets-a-peer-dependent, 11.28.11", "fast-update-retargets-a-peer-dependent, 11.28.12",
      "fast-update-of-a-new-project-with-peers, 11.28.11", "fast-update-of-a-new-project-with-peers, 11.28.12",
      "fast-update-removes-a-provider, 11.28.11", "fast-update-removes-a-provider, 11.28.12"})
    void aChangedDependencyWithPeersIsResolvedFrom112812(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A setting pnpm-workspace.yaml gives a type it does not take: from 11.25.0 the side-effects cache, which it may
     * not give a token either, and from 11.27.0 {@code nodeDownloadMirrors} fail the install.
     */
    @ParameterizedTest
    @CsvSource({"side-effects-cache-token-of-a-workspace, 11.24.0",
      "side-effects-cache-token-of-a-workspace, 11.25.0", "node-download-mirror-of-a-number, 11.26.0",
      "node-download-mirror-of-a-number, 11.27.0"})
    void theCacheAndMirrorSettingsAreValidated(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code strictSsl}, {@code localAddress}, {@code noProxy} and {@code sideEffectsCache.exclude} of a wrong type and
     * a task without a value fail from 11.29.0 (pnpm/pnpm#18083, #16535, #18081, #16765).
     */
    @ParameterizedTest
    @CsvSource({"strict-ssl-of-a-string, 11.28.13", "strict-ssl-of-a-string, 11.29.0",
      "local-address-of-a-number, 11.28.13", "local-address-of-a-number, 11.29.0", "no-proxy-of-a-list, 11.28.13",
      "no-proxy-of-a-list, 11.29.0", "side-effects-cache-exclude-of-a-string, 11.28.13",
      "side-effects-cache-exclude-of-a-string, 11.29.0", "task-without-a-value, 11.28.13",
      "task-without-a-value, 11.29.0"})
    void theNetworkSettingsAreValidatedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A setting that names an unset environment variable fails, but an {@code otp} from 11.29.0 on, which is left out
     * (pnpm/pnpm#13626).
     */
    @ParameterizedTest
    @CsvSource({"setting-of-an-unset-variable, 11.28.13", "setting-of-an-unset-variable, 11.29.0",
      "otp-of-an-unset-variable, 11.28.13", "otp-of-an-unset-variable, 11.29.0"})
    void anOtpOfAnUnsetVariableIsLeftOutFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A {@code pnpm_config_registry} that is no URL is ignored from 11.28.7 (pnpm/pnpm#16850), a blank number from
     * 11.29.0, where before it is 0: no release age, no peer suffix (pnpm/pnpm#18245).
     */
    @ParameterizedTest
    @CsvSource({"registry-variable-that-is-no-url, 11.28.6", "registry-variable-that-is-no-url, 11.28.7",
      "blank-release-age-variable, 11.28.13", "blank-release-age-variable, 11.29.0",
      "blank-peers-suffix-variable, 11.28.13", "blank-peers-suffix-variable, 11.29.0"})
    void anEnvironmentSettingThatDoesNotParseIsIgnored(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The project's .npmrc from 11.29.0 (pnpm/pnpm#18319): an unscoped {@code tokenHelper} fails the install, and a
     * certificate file that names an environment variable is left out.
     */
    @ParameterizedTest
    @CsvSource({"unscoped-token-helper, 11.28.13", "unscoped-token-helper, 11.29.0",
      "tls-file-of-a-variable, 11.29.0"})
    void theProjectNpmrcGivesNoTokenHelperFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A {@code minimumReleaseAge} that is no finite, non-negative number fails from 11.29.0, before the workspace is
     * checked for cycles (pnpm/pnpm#11232); {@code 1_440} is a string from there on (pnpm/pnpm#18247).
     */
    @ParameterizedTest
    @CsvSource({"negative-release-age-in-a-cyclic-workspace, 11.28.13",
      "negative-release-age-in-a-cyclic-workspace, 11.29.0", "minimum-release-age-with-an-underscore, 11.28.13",
      "minimum-release-age-with-an-underscore, 11.29.0"})
    void theReleaseAgeIsValidatedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * What reads as a number, and so is quoted in the lock: before 11.29.0 {@code 2024_01}, from there on {@code +.5}
     * (pnpm/pnpm#18247, #18279).
     */
    @ParameterizedTest
    @CsvSource({"project-directory-of-digits-and-an-underscore, 11.28.13",
      "project-directory-of-digits-and-an-underscore, 11.29.0", "project-directory-of-a-signed-fraction, 11.28.13",
      "project-directory-of-a-signed-fraction, 11.29.0", "override-of-digits-and-an-underscore, 11.28.13",
      "override-of-digits-and-an-underscore, 11.29.0"})
    void digitsAndAnUnderscoreAreNoNumberFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The lock's catalogs hold the entry a directory package's {@code catalog:} peer was taken from, from 11.29.0
     * (pnpm/pnpm#18324): the version it was taken at, of two the lowest as a string, or the range where it is linked.
     */
    @ParameterizedTest
    @CsvSource({"catalog-peer-of-an-injected-package, 11.28.13", "catalog-peer-of-an-injected-package, 11.29.0",
      "catalog-peer-taken-at-two-versions, 11.29.0", "catalog-peer-of-a-linked-package, 11.29.0",
      "removed-catalog-entry-of-a-peer, 11.28.13", "removed-catalog-entry-of-a-peer, 11.29.0",
      "project-removed-beside-a-catalog-peer, 11.28.13", "project-removed-beside-a-catalog-peer, 11.29.0"})
    void theCatalogEntryOfADirectoryPeerIsRecordedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A directory package's child that the lock links but the settings inject, or the other way round, is resolved
     * again from 11.29.0 (pnpm/pnpm#18119).
     */
    @ParameterizedTest
    @CsvSource({"workspace-child-turned-injected, 11.28.13", "workspace-child-turned-injected, 11.29.0",
      "bare-path-child-turned-injected, 11.28.13", "bare-path-child-turned-injected, 11.29.0",
      "workspace-child-injected-by-the-setting, 11.29.0", "bare-path-child-the-setting-does-not-inject, 11.29.0"})
    void aChildOfADirectoryIsLinkedOrInjectedAsTheSettingsSayFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * Under {@code linkWorkspacePackages: deep}, a directory package's child of a plain range that the lock records as
     * a project is checked against it from 11.29.0 (pnpm/pnpm#18203); before, it was always resolved again. The stray
     * {@code zz} stays where the lock is kept.
     */
    @ParameterizedTest
    @CsvSource({"range-child-linked-to-a-project, 11.28.13", "range-child-linked-to-a-project, 11.29.0",
      "range-child-injected-by-the-setting, 11.28.13", "range-child-injected-by-the-setting, 11.29.0",
      "range-child-turned-injected, 11.29.0", "range-child-with-a-stale-snapshot, 11.29.0",
      "tag-child-linked-to-a-project, 11.28.13", "tag-child-linked-to-a-project, 11.29.0",
      "child-linked-to-a-publish-directory-without-a-manifest, 11.28.13",
      "child-linked-to-a-publish-directory-without-a-manifest, 11.29.0",
      "child-linked-to-a-missing-publish-directory, 11.29.0"})
    void aRangeLinkedToAProjectIsCheckedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * {@code blockExoticSubdeps} rejects the exotic dependencies the lock records from 11.29.0 (pnpm/pnpm#18271), but
     * those of a project and those it provides as peers.
     */
    @ParameterizedTest
    @CsvSource({"lock-with-a-url-subdependency, 11.28.13", "lock-with-a-url-subdependency, 11.29.0",
      "lock-with-a-git-subdependency, 11.29.0", "lock-with-an-exotic-optional-subdependency, 11.29.0",
      "exotic-subdependency-of-a-trusted-lock, 11.29.0", "exotic-subdependency-the-setting-allows, 11.29.0",
      "exotic-subdependency-of-a-removed-dependency, 11.28.13", "exotic-subdependency-of-a-removed-dependency, 11.29.0",
      "dependency-added-beside-an-exotic-subdependency, 11.28.13",
      "dependency-added-beside-an-exotic-subdependency, 11.29.0", "exotic-dependency-of-an-injected-project, 11.29.0",
      "exotic-dependency-of-a-publish-directory, 11.29.0", "exotic-dependency-of-a-file-directory, 11.29.0",
      "exotic-peer-of-a-project, 11.29.0", "exotic-peer-of-a-removed-project, 11.28.13",
      "exotic-peer-of-a-removed-project, 11.29.0", "exotic-peer-behind-a-hashed-suffix, 11.29.0",
      "exotic-cyclic-peer-behind-a-hashed-suffix, 11.29.0", "exotic-deduplicated-peer-behind-a-hashed-suffix, 11.29.0",
      "forged-hashed-suffix-of-an-exotic-peer, 11.28.13", "forged-hashed-suffix-of-an-exotic-peer, 11.29.0",
      "exotic-deduplicated-peer, 11.29.0", "hashed-suffix-that-cuts-a-cycle-once, 11.29.0",
      "hashed-suffix-without-one-peer, 11.29.0", "hashed-suffix-without-its-exotic-peer, 11.29.0",
      "exotic-peer-an-override-installs, 11.28.13", "exotic-peer-an-override-installs, 11.29.0",
      "exotic-peer-an-override-installs-beside-a-new-dependency, 11.28.13",
      "exotic-peer-an-override-installs-beside-a-new-dependency, 11.29.0",
      "exotic-peer-an-override-installs-under-trust-lockfile, 11.29.0"})
    void theExoticSubdependenciesOfALockAreRejectedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A package of a registry may not depend on a place of the file system from 11.29.0 (pnpm/pnpm#18272), nor have one
     * hoisted as its peer, but for those the project's configuration or a local package makes.
     */
    @ParameterizedTest
    @CsvSource({"registry-package-with-a-link-dependency, 11.28.13", "registry-package-with-a-link-dependency, 11.29.0",
      "registry-package-with-a-workspace-path-dependency, 11.28.13",
      "registry-package-with-a-workspace-path-dependency, 11.29.0",
      "registry-package-with-an-optional-file-dependency, 11.29.0",
      "optional-registry-package-with-a-link-dependency, 11.28.13",
      "optional-registry-package-with-a-link-dependency, 11.29.0",
      "deep-registry-package-with-a-link-dependency, 11.29.0", "link-dependency-an-override-makes, 11.29.0",
      "file-dependency-an-override-replaces, 11.28.13", "file-dependency-an-override-replaces, 11.29.0",
      "file-dependency-an-override-of-another-parent-leaves, 11.29.0",
      "link-dependency-a-package-extension-adds, 11.29.0", "link-dependency-a-package-extension-repeats, 11.29.0",
      "deep-workspace-link-of-a-registry-package, 11.29.0", "file-dependency-of-a-local-package, 11.29.0",
      "registry-package-with-a-link-peer, 11.28.13", "registry-package-with-a-link-peer, 11.29.0",
      "link-peer-that-is-not-installed, 11.29.0", "link-peer-an-override-repeats, 11.29.0",
      "link-peer-an-override-of-another-parent-repeats, 11.29.0", "link-peer-a-package-extension-adds, 11.29.0",
      "optional-link-peer, 11.29.0", "link-peer-a-local-package-shares, 11.28.13",
      "link-peer-a-local-package-shares, 11.29.0", "link-peer-a-linked-package-shares, 11.28.13",
      "link-peer-a-linked-package-shares, 11.29.0", "link-peer-a-local-package-of-another-project-shares, 11.28.13",
      "link-peer-a-local-package-of-another-project-shares, 11.29.0",
      "link-peer-a-local-package-of-the-project-shares, 11.29.0",
      "link-peer-a-local-package-of-the-lock-shared, 11.28.13", "link-peer-a-local-package-of-the-lock-shared, 11.29.0",
      "optional-peer-candidate-with-a-link-peer, 11.28.13", "optional-peer-candidate-with-a-link-peer, 11.29.0",
      "optional-peer-candidate-with-a-link-peer-of-a-later-project, 11.28.13",
      "optional-peer-candidate-with-a-link-peer-of-a-later-project, 11.29.0",
      "optional-peer-candidate-with-an-overridden-link-peer, 11.29.0",
      "optional-peer-candidate-whose-parent-is-overridden, 11.29.0",
      "optional-peer-candidate-with-a-shared-link-peer, 11.29.0",
      "optional-peer-candidate-with-one-allowed-link-peer, 11.29.0",
      "optional-peer-candidate-whose-peer-has-a-link-dependency, 11.28.13",
      "optional-peer-candidate-whose-peer-has-a-link-dependency, 11.29.0"})
    void aLocalDependencyOfANonLocalPackageIsRejectedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A peer the lock records of a package whose tarball the project does not hold may be the package's own, which is
     * rejected from 11.29.0, or an extension's, which pnpm was recorded keeping.
     */
    @Test
    void whoseALocalPeerOfALockedTarballIsCannotBeKnownFrom11290() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/link-peer-a-package-extension-adds-to-a-tarball");

        // when
        Result result = recording.regenerate("11.29.0");

        // then
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("declares the peer b@link:./b");
        PnpmRecording.assertRecorded("pnpm11/link-peer-a-package-extension-adds-to-a-tarball", "11.28.13");
    }

    /**
     * The local dependencies and packages a lock records are rejected from 11.29.0 (pnpm/pnpm#18272), also under
     * {@code trustLockfile}, but for those the projects, their overrides and package extensions still make; before,
     * they were resolved again or kept.
     */
    @ParameterizedTest
    @CsvSource({"lock-with-a-link-of-a-removed-override, 11.28.13", "lock-with-a-link-of-a-removed-override, 11.29.0",
      "lock-with-a-link-of-a-moved-override, 11.29.0", "lock-with-a-directory-of-a-removed-override, 11.28.13",
      "lock-with-a-directory-of-a-removed-override, 11.29.0", "lock-with-a-link-an-override-makes, 11.29.0",
      "lock-with-a-link-of-a-removed-package-extension, 11.28.13",
      "lock-with-a-link-of-a-removed-package-extension, 11.29.0", "lock-with-a-link-a-package-extension-makes, 11.29.0",
      "lock-with-a-link-of-a-package-extension-of-another-version, 11.29.0",
      "lock-with-a-link-an-override-of-a-range-makes, 11.29.0",
      "lock-with-a-link-of-an-override-of-another-range, 11.28.13",
      "lock-with-a-link-of-an-override-of-another-range, 11.29.0",
      "lock-with-a-project-link-an-override-of-a-range-makes, 11.29.0",
      "lock-with-a-peer-link-an-override-of-a-range-makes, 11.29.0",
      "lock-with-a-deep-link-to-a-removed-project, 11.28.13", "lock-with-a-deep-link-to-a-removed-project, 11.29.0",
      "lock-with-a-deep-link-to-a-project, 11.29.0", "lock-with-a-link-to-a-removed-project, 11.29.0",
      "trusted-lock-with-a-local-subdependency, 11.28.13", "trusted-lock-with-a-local-subdependency, 11.29.0",
      "lock-with-a-local-subdependency-where-exotic-ones-are-allowed, 11.29.0",
      "lock-with-a-directory-subdependency, 11.28.13", "lock-with-a-directory-subdependency, 11.29.0",
      "project-link-for-a-registry-range, 11.28.13", "project-link-for-a-registry-range, 11.29.0",
      "project-directory-for-a-registry-range, 11.28.13", "project-directory-for-a-registry-range, 11.29.0",
      "project-link-for-a-registry-range-to-a-project, 11.29.0",
      "lock-with-a-directory-of-another-dependency-path, 11.28.13",
      "lock-with-a-directory-of-another-dependency-path, 11.29.0",
      "lock-with-a-local-repository-of-a-remote-dependency-path, 11.28.13",
      "lock-with-a-local-repository-of-a-remote-dependency-path, 11.29.0",
      "trusted-lock-with-a-local-tarball-of-a-registry-package, 11.29.0",
      "lock-with-a-local-link-of-a-removed-project, 11.29.0", "lock-with-a-local-link-of-a-project-beside, 11.28.13",
      "lock-with-a-local-link-of-a-project-beside, 11.29.0",
      "lock-with-a-local-subdependency-of-a-removed-project, 11.29.0",
      "trusted-lock-with-a-deep-link-to-a-removed-project, 11.28.13",
      "trusted-lock-with-a-deep-link-to-a-removed-project, 11.29.0",
      "lock-with-a-deep-link-to-a-publish-directory, 11.29.0",
      "lock-with-a-link-dependency-of-a-registry-package, 11.28.13",
      "lock-with-a-link-dependency-of-a-registry-package, 11.29.0",
      "lock-with-a-link-peer-of-a-registry-package, 11.28.13", "lock-with-a-link-peer-of-a-registry-package, 11.29.0",
      "link-peer-the-project-provides, 11.28.13", "link-peer-the-project-provides, 11.29.0",
      "optional-peer-candidate-with-an-extended-link-peer, 11.28.13",
      "optional-peer-candidate-with-an-extended-link-peer, 11.29.0",
      "optional-peer-candidate-with-a-link-peer-an-override-repeats, 11.28.13",
      "optional-peer-candidate-with-a-link-peer-an-override-repeats, 11.29.0"})
    void theLocalDependenciesOfALockAreCheckedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The lock an install resolves is checked before it is written, not only by the install after it.
     */
    @Test
    void theLocalDependenciesOfAResolvedLockAreRejectedBeforeItIsWrittenFrom11290() {
        // given
        PnpmRecording recording = PnpmRecording.of("pnpm11/link-peer-the-project-provides");

        // when
        Result result = recording.regenerate("11.29.0");

        // then
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.PM_REJECTS);
        assertThat(result.getFailure().getDetail()).contains("ERR_PNPM_LOCAL_SUBDEP_NOT_ALLOWED");
    }

    /**
     * The names of the lock's packages are checked beside its aliases from 11.29.0, both also under
     * {@code trustLockfile} (pnpm/pnpm#18256).
     */
    @ParameterizedTest
    @CsvSource({"trusted-lock-with-an-invalid-package-name, 11.28.13",
      "trusted-lock-with-an-invalid-package-name, 11.29.0", "trusted-lock-with-an-invalid-alias, 11.28.13",
      "trusted-lock-with-an-invalid-alias, 11.29.0", "lock-with-an-invalid-package-name, 11.28.13",
      "lock-with-an-invalid-package-name, 11.29.0"})
    void theNamesOfALockAreCheckedFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * A version no registry has fails by the override that asks for it from 11.29.0 (pnpm/pnpm#13493).
     */
    @ParameterizedTest
    @CsvSource({"missing-version-of-an-override, foo@^1, 1.9.9",
      "missing-version-of-a-nested-override, par>foo, 9.9.9"})
    void aMissingVersionIsTheOverridesFrom11290(String recording, String selector, String range) {
        // given
        String message = "Override \"" + selector + "\": \"" + range +
                         "\" targets a version of foo that does not exist on the registry.";

        for (String version : new String[]{"11.28.13", "11.29.0"}) {
            // when
            Result result = PnpmRecording.of("pnpm11/" + recording).regenerate(version);

            // then
            PnpmRecording.assertRecorded("pnpm11/" + recording, version);
            assertThat(result.getFailure().getDetail()).contains("11.29.0".equals(version) ? message :
              "No matching version found for foo@" + range);
        }
    }

    /**
     * {@code disallowWorkspaceCycles} follows the overrides from 11.29.0 (pnpm/pnpm#14673), which then fail before it.
     */
    @ParameterizedTest
    @CsvSource({"cycle-through-an-override, 11.28.13", "cycle-through-an-override, 11.29.0",
      "cycle-broken-by-an-override, 11.28.13", "cycle-broken-by-an-override, 11.29.0",
      "unreadable-override-in-a-cyclic-workspace, 11.28.13", "unreadable-override-in-a-cyclic-workspace, 11.29.0"})
    void theProjectsGraphFollowsTheOverridesFrom11290(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * An install that resolves drops from pnpm-workspace.yaml what its lock no longer holds: under
     * {@code minimumReleaseAgeExcludePrune} from 11.22.0 (pnpm/pnpm#13653), an undecided {@code allowBuilds} entry from
     * 11.23.0 (pnpm/pnpm#13917), under {@code trustPolicyExcludePrune} from 11.27.0 (pnpm/pnpm#14068).
     */
    @ParameterizedTest
    @CsvSource({"pruned-exclude-lists, 11.21.0", "pruned-exclude-lists, 11.22.0", "pruned-exclude-lists, 11.23.0",
      "pruned-exclude-lists, 11.26.0", "pruned-exclude-lists, 11.27.0", "pruned-exclude-lists, 11.29.1",
      "pruned-exclude-lists-without-packages, 11.22.0", "pruned-exclude-lists-without-packages, 11.29.1",
      "undecided-builds-without-the-prune-settings, 11.22.0", "undecided-builds-without-the-prune-settings, 11.23.0",
      "undecided-builds-without-the-prune-settings, 11.29.1", "pruned-exclude-lists-by-a-fast-update, 11.29.1",
      "pruned-exclude-lists-without-save, 11.29.1", "exclude-list-in-flow-style, 11.29.1",
      "exclude-list-of-one-string, 11.29.1", "prune-settings-from-the-environment, 11.29.1"})
    void theListsOfTheWorkspaceManifestArePrunedFrom11220(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The projects' own locks prune them together, resolved or not, from 11.28.0 (pnpm/pnpm#15557).
     */
    @ParameterizedTest
    @CsvSource({"pruned-exclude-lists-by-every-projects-lock, 11.27.1",
      "pruned-exclude-lists-by-every-projects-lock, 11.28.0", "pruned-exclude-lists-by-every-projects-lock, 11.29.1"})
    void unsharedLocksPruneTheListsOfTheWorkspaceManifestFrom11280(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }

    /**
     * The config dependencies of the env document count as resolved there from 11.28.7 (pnpm/pnpm#17144).
     */
    @ParameterizedTest
    @CsvSource({"exclude-lists-naming-a-config-dependency, 11.28.6",
      "exclude-lists-naming-a-config-dependency, 11.28.7",
      "exclude-lists-naming-a-config-dependency, 11.29.1",
      "exclude-lists-naming-a-config-dependency-of-unshared-locks, 11.28.6",
      "exclude-lists-naming-a-config-dependency-of-unshared-locks, 11.28.7"})
    void theConfigDependenciesCountWhereTheListsArePrunedFrom11287(String recording, String version) {
        PnpmRecording.assertRecorded("pnpm11/" + recording, version);
    }
}
