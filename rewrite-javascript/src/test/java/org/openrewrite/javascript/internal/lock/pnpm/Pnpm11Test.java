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
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.LockFileRegeneration.Kind;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;

import static org.assertj.core.api.Assertions.assertThat;

class Pnpm11Test {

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
     * specifier is written beside the locked version (pnpm/pnpm#13477); before, resolution moves it to the higher one.
     */
    @ParameterizedTest
    @ValueSource(strings = {"11.17.0", "11.18.0"})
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
}
