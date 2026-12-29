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
import org.openrewrite.javascript.internal.lock.CannotKnow;

import static java.util.Collections.emptyList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;

/**
 * The shape cases of installing/deps-installer/test/install/verifyLockfileLocalPolicy.test.ts and
 * rejectNonLocalFilesystemSubdeps.ts of pnpm 11.29.0. A {@code file://} path is compared with a relative one only over
 * the lock's own absolute path, which the port is not given.
 */
class VerifyLockfileShapeTest {

    private static String outcome(String depPath, String fields, String release) {
        try {
            VerifyLockfileResolutions.verifyLockfileResolutions(lockfile("{'lockfileVersion':'9.0','importers':{}," +
              "'packages':{'" + depPath + "':{" + fields + "}}}"), emptyList(), PnpmRelease.of(release), null);
            return "passes";
        } catch (PnpmError e) {
            assertThat(e.getCode()).isEqualTo("ERR_PNPM_RESOLUTION_SHAPE_MISMATCH");
            return e.getMessage().substring(e.getMessage().indexOf('\n') + 1).trim();
        }
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '"', value = {
      "a@1.0.0, \"{'type':'directory','directory':'../etc'}\", " +
      "a@1.0.0 a registry-style dependency path is backed by a non-registry resolution",
      "a@1.0.0, \"{'integrity':'sha512-a','tarball':'file:../etc/a.tgz'}\", " +
      "a@1.0.0 a registry-style dependency path is backed by a non-registry resolution",
      "a@https://example.com/a.tgz, \"{'type':'directory','directory':'../etc'}\", " +
      "a@https://example.com/a.tgz a non-file dependency path is backed by a local filesystem resolution",
      "a@https://example.com/a.tgz, \"{'integrity':'sha512-a','tarball':'file:../etc/a.tgz'}\", " +
      "a@https://example.com/a.tgz a non-file dependency path is backed by a local filesystem resolution",
      "a@file:a, \"{'tarball':'https://example.com/a.tgz'}\", " +
      "a@file:a a file dependency path does not match its local resolution target",
      "a@file:a, \"{'type':'git','repo':'https://example.com/a.git','commit':'0123'}\", " +
      "a@file:a a file dependency path does not match its local resolution target",
      "a@file:../vendor/a, \"{'type':'directory','directory':'/etc'}\", " +
      "a@file:../vendor/a a file dependency path does not match its local resolution target",
      "a@file:a, \"{'type':'directory','directory':'a'}\", passes",
      "a@file:a, \"{'type':'directory','directory':'./a/'}\", passes",
      "a@file:a.tgz, \"{'integrity':'sha512-a','tarball':'file:a.tgz'}\", passes",
      "a@https://example.com/a.git#0123, \"{'type':'git','repo':'file:../a','commit':'0123'}\", " +
      "a@https://example.com/a.git#0123 a non-local-git dependency path is backed by a local git resolution",
      "a@git+file:../a#0123, \"{'type':'git','repo':'file:../b','commit':'0123'}\", " +
      "a@git+file:../a#0123 a local git dependency path does not match its git repository target",
      "a@git+file:../a#0123, \"{'tarball':'https://example.com/a.tgz'}\", " +
      "a@git+file:../a#0123 a local git dependency path does not match its git repository target",
      "a@git+file:../a#0123, \"{'type':'git','repo':'file:../a','commit':'0123'}\", passes",
      "a@git+file:///tmp/a#0123, \"{'type':'git','repo':'git+file:///tmp/a','commit':'0123'}\", passes",
      "a@git+file://localhost/tmp/a#0123, \"{'type':'git','repo':'git+file://localhost/tmp/a','commit':'0123'}\", " +
      "passes"})
    void aResolutionMatchesTheDependencyPath(String depPath, String resolution, String expected) {
        // given
        String fields = "'resolution':" + resolution;

        // when
        String outcome = outcome(depPath, fields, "11.29.0");

        // then
        assertThat(outcome).isEqualTo(expected);
    }

    @Test
    void anEmptyVersionDoesNotSkipTheCheck() {
        // given
        String fields = "'version':'','resolution':{'type':'directory','directory':'../outside'}";

        // when
        String outcome = outcome("a@1.0.0", fields, "11.29.0");

        // then
        assertThat(outcome).startsWith("a@1.0.0 a registry-style dependency path");
    }

    @Test
    void beforeTheReleaseOnlyARegistryDependencyPathIsChecked() {
        // given
        String directory = "'resolution':{'type':'directory','directory':'../etc'}";

        // when
        String ofAFile = outcome("a@file:a", directory, "11.28.13");
        String ofTheRegistry = outcome("a@1.0.0", directory, "11.28.13");

        // then
        assertThat(ofAFile).isEqualTo("passes");
        assertThat(ofTheRegistry).startsWith("a@1.0.0 a registry-style dependency path");
    }

    @Test
    void anAbsolutePathCannotBeComparedWithARelativeOne() {
        // given
        String fields = "'resolution':{'type':'directory','directory':'../a'}";

        // when
        String before = outcome("a@file:///work/a", fields, "11.28.13");

        // then
        assertThat(before).isEqualTo("passes");
        assertThatThrownBy(() -> outcome("a@file:///work/a", fields, "11.29.0")).isInstanceOf(CannotKnow.class)
          .hasMessageContaining("whether file:///work/a is ../a");
    }

    @ParameterizedTest
    @CsvSource({"c:/allowed/helper, C:/allowed/helper", "C:allowed/helper, C:allowed/helper",
      "C:../helper, C:../helper", "C:/, C:/", "a\\b/../c, a/c", "//srv/share/../x, //srv/x", "./a/, a"})
    void aPathOfADriveStaysApartFromOneOfItsDirectory(String path, String expected) {
        // given
        String raw = path;

        // when
        String canonical = VerifyLockfileShape.canonicalSlashPath(raw);

        // then
        assertThat(canonical).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"file:../a, true", "git+file:///a, true", "../a, true", "c:/a, true", "x/y:z, true", "a, true",
      "https://example.com/a.git, false", "git+ssh://git@example.com/a.git, false", "git@example.com:a.git, false",
      "custom://a, true", "'', false"})
    void aRepositoryIsLocalWhereItNamesNoHost(String repo, boolean expected) {
        // given
        String raw = repo;

        // when
        boolean local = VerifyLockfileShape.isLocalGitRepo(raw);

        // then
        assertThat(local).isEqualTo(expected);
    }

    @Test
    void everyVariantOfAPurelyLocalPackageIsLocal() {
        // given
        Object mixed = obj("{'type':'variations','variants':[{'resolution':{'type':'directory','directory':'a'}}," +
          "{'resolution':{'tarball':'https://example.com/a.tgz'}}]}");
        Object local = obj("{'type':'variations','variants':[{'resolution':{'tarball':'FILE:a.tgz'}}]}");
        Object none = obj("{'type':'variations','variants':[]}");

        // when, then
        assertThat(VerifyLockfileShape.hasLocalFilesystemResolution(mixed)).isTrue();
        assertThat(VerifyLockfileShape.isPurelyLocalFilesystemResolution(mixed)).isFalse();
        assertThat(VerifyLockfileShape.isPurelyLocalFilesystemResolution(local)).isTrue();
        assertThat(VerifyLockfileShape.isPurelyLocalFilesystemResolution(none)).isFalse();
    }
}
