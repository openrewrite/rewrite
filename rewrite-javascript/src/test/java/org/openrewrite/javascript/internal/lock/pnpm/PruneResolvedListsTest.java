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
import org.openrewrite.javascript.internal.lock.JsError;

import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PruneResolvedListsTest {

    private static final String PRUNE = "minimumReleaseAgeExcludePrune: true\n";
    private static final String LOCK = """
      lockfileVersion: '9.0'

      packages:

        ms@2.1.2:
          resolution: {integrity: sha512-AAAA}

        ms@2.1.3:
          resolution: {integrity: sha512-AAAA}

        tar@https://example.com/tar.tgz:
          resolution: {tarball: https://example.com/tar.tgz}
          version: 1.0.0

      snapshots:

        ms@2.1.2: {}

        ms@2.1.3: {}

        tar@https://example.com/tar.tgz: {}
      """;

    private static final String ENV_DOCUMENT = """
      ---
      lockfileVersion: '9.0'

      importers:

        .:
          configDependencies:
            cfg:
              specifier: 1.0.0
              version: 1.0.0

      packages:

        cfg@1.0.0:
          resolution: {integrity: sha512-AAAA}

      snapshots:

        cfg@1.0.0: {}

      ---
      """;

    private static @Nullable String pruned(String workspaceManifest, PnpmRelease release, String lock) {
        PnpmOptions opts = PnpmOptions.load(workspaceManifest, null, null, null, Collections.emptyMap(), release);
        return PruneResolvedLists.updateWorkspaceManifest(workspaceManifest, opts, Collections.singletonList(LOCK),
          false, () -> new EnvLockfile.OnDisk(lock, release).readEnvLockfile());
    }

    private static @Nullable String pruned(String workspaceManifest, PnpmRelease release) {
        return pruned(workspaceManifest, release, LOCK);
    }

    private static @Nullable String pruned(String workspaceManifest) {
        return pruned(workspaceManifest, PnpmRelease.of("11.29.1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ms", "ms@2.1.2", "ms@2.1.3 || 2.1.2", "gone*", "ms@^2", "gone@latest", "tar", "1"})
    void anEntryTheLockDoesNotDisprove(String entry) {
        // given
        String workspaceManifest = PRUNE + "minimumReleaseAgeExclude:\n  - " + entry + "\n";

        // when
        String pruned = pruned(workspaceManifest);

        // then
        assertThat(pruned).isNull();
    }

    @ParameterizedTest
    @CsvSource({"gone,", "ms@3.0.0,", "tar@1.0.0,", "@scope/ms,",
      "ms@3.0.0 || 2.1.3 || 2.1.2 || 2.1.3, ms@2.1.2 || 2.1.3"})
    void whatTheLockLeavesOfAnEntry(String entry, @Nullable String left) {
        // given
        String workspaceManifest = PRUNE + "minimumReleaseAgeExclude:\n  - '" + entry + "'\n  - ms\n";

        // when
        String pruned = pruned(workspaceManifest);

        // then
        assertThat(pruned).isEqualTo(PRUNE + "minimumReleaseAgeExclude:\n" +
                                     (left == null ? "" : "  - " + left + "\n") + "  - ms\n");
    }

    @ParameterizedTest
    @CsvSource({"gone, true", "gone@1.0.0, true", "ms, false", "ms@1.0.0, false",
      "git+https://example.com/r.git, false", "gone@git+https://example.com/r.git, false",
      "gone@git+https://example.com/r.git#abc, true",
      "https://example.com/gone.tgz, false", "file:gone.tgz, false"})
    void anUndecidedBuildOfAPackageTheLockDoesNotHold(String key, boolean dropped) {
        // given
        String workspaceManifest = "allowBuilds:\n  '" + key + "': set this to true or false\n  other: false\n";

        // when
        String pruned = pruned(workspaceManifest);

        // then
        assertThat(pruned).isEqualTo(dropped ? "allowBuilds:\n  other: false\n" : null);
    }

    @ParameterizedTest
    @CsvSource({"cfg, false", "other, true"})
    void anEntryOfAConfigDependencyTheEnvDocumentHolds(String declared, boolean dropped) {
        // given
        String settings = "configDependencies:\n  " + declared + ": 1.0.0\n" + PRUNE;
        String workspaceManifest = settings + "minimumReleaseAgeExclude:\n  - cfg\n";

        // when
        String pruned = pruned(workspaceManifest, PnpmRelease.of("11.29.1"), ENV_DOCUMENT + LOCK);

        // then
        assertThat(pruned).isEqualTo(dropped ? settings : null);
    }

    @ParameterizedTest
    @CsvSource({"'', true", "'minimumReleaseAgeExcludePrune: true\n', false"})
    void anUndecidedBuildOfAConfigDependencyOnlyStaysUnderAPruneSetting(String setting, boolean dropped) {
        // given
        String settings = "configDependencies:\n  cfg: 1.0.0\n" + setting;
        String workspaceManifest = settings + "allowBuilds:\n  cfg: set this to true or false\n";

        // when
        String pruned = pruned(workspaceManifest, PnpmRelease.of("11.29.1"), ENV_DOCUMENT + LOCK);

        // then
        assertThat(pruned).isEqualTo(dropped ? settings : null);
    }

    @Test
    void aFilePnpmWouldDelete() {
        // given
        String workspaceManifest = "allowBuilds:\n  gone: set this to true or false\n";

        // when, then
        assertThatThrownBy(() -> pruned(workspaceManifest)).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("pnpm would delete pnpm-workspace.yaml");
    }

    @Test
    void aLayoutTheWriterDoesNotReadOnlyMattersWhereAnEntryIsDropped() {
        // given
        String kept = PRUNE + "minimumReleaseAgeExclude: &excludes\n  - ms\ntrustPolicyExclude: *excludes\n";
        String dropped = kept.replace("- ms", "- gone");

        // when, then
        assertThat(pruned(kept)).isNull();
        assertThat(pruned(dropped, PnpmRelease.of("11.21.0"))).isNull();
        assertThatThrownBy(() -> pruned(dropped)).isInstanceOf(CannotKnow.class);
    }

    @Test
    void aListThatIsNoList() {
        // given
        String workspaceManifest = PRUNE + "minimumReleaseAgeExclude:\n  ms: 1\n";
        PnpmOptions opts = PnpmOptions.load(PRUNE, null, null, null, Collections.emptyMap(), PnpmRelease.of("11.29.1"));

        // when, then
        assertThatThrownBy(() -> PruneResolvedLists.updateWorkspaceManifest(workspaceManifest, opts,
          Collections.singletonList(LOCK), false, () -> null)).isInstanceOf(JsError.class)
          .hasMessageContaining("is not iterable");
    }

    @ParameterizedTest
    @ValueSource(strings = {"save: false", "lockfile: false", "dryRun: true"})
    void anInstallThatWritesNoManifestOrNoLock(String setting) {
        // given
        String workspaceManifest = PRUNE + "minimumReleaseAgeExclude:\n  - gone\n";

        // when
        String pruned = pruned(workspaceManifest + setting + "\n");

        // then
        assertThat(pruned).isNull();
    }
}
