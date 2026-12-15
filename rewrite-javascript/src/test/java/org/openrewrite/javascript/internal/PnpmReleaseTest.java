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
package org.openrewrite.javascript.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static java.util.Collections.singletonMap;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Which pnpm releases the recipes write for: each range's first and last release recorded with the same writes
 * (pnpm-writes, the pnpm-releases probes), the release below each range recorded writing otherwise.
 */
class PnpmReleaseTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      9.5.0                | 9  | true  | false
      9.15.9               | 9  | true  | false
      10.0.0               | 10 | true  | false
      10.4.1               | 10 | true  | false
      10.5.1               | 10 | true  | true
      10.6.5               | 10 | true  | true
      10.7.0               | 10 | true  | true
      10.7.1               | 10 | true  | true
      10.8.0               | 10 | true  | true
      10.9.0               | 10 | true  | true
      10.10.0              | 10 | true  | true
      10.11.1              | 10 | true  | true
      10.12.0              | 10 | true  | true
      10.12.4              | 10 | true  | true
      10.13.0              | 10 | true  | true
      10.14.0              | 10 | true  | true
      10.15.0              | 10 | true  | true
      10.15.1              | 10 | true  | true
      10.17.1              | 10 | true  | true
      10.18.0              | 10 | true  | true
      10.30.3              | 10 | true  | true
      10.32.0              | 10 | true  | true
      10.32.1              | 10 | true  | true
      10.34.6              | 10 | true  | true
      10.34.7              | 10 | true  | true
      10.34.9              | 10 | true  | true
      11.0.6               | 11 | true  | true
      11.2.2               | 11 | true  | true
      11.3.0               | 11 | true  | true
      11.0.5               | 11 | true  | true
      11.16.0              | 11 | true  | true
      11.17.0              | 11 | true  | true
      11.18.0              | 11 | true  | true
      11.19.0              | 11 | true  | true
      11.20.0              | 11 | true  | true
      11.21.0              | 11 | true  | true
      11.22.0              | 11 | true  | true
      11.23.0              | 11 | true  | true
      11.24.0              | 11 | true  | true
      11.25.0              | 11 | true  | true
      11.26.0              | 11 | true  | true
      11.27.0              | 11 | true  | true
      11.27.1              | 11 | true  | true
      11.28.0              | 11 | true  | true
      11.28.1              | 11 | true  | true
      11.28.6              | 11 | true  | true
      11.28.7              | 11 | true  | true
      11.28.13             | 11 | true  | true
      11.29.1              | 11 | true  | true
      >=10.32.1 <=10.34.6  | 10 | true  | true
      10.13.0 - 10.14.0    | 10 | true  | true
      11.0.6 - 11.2.2      | 11 | true  | true
      ^11.0.6              | -1 | false | false
      ~9.15.0              | -1 | false | false
      ^10.32.1             | -1 | false | false
      ^10.13.0             | -1 | false | false
      >=9                  | -1 | false | false
      9.4.0                | 9  | false | false
      10.5.0               | 10 | false | false
      10.31.0              | 10 | false | false
      11.0.2               | 11 | false | false
      11.29.2              | 11 | false | false
      12.0.0               | 12 | false | false
      """)
    void aReleaseIsWrittenForWhenEveryOneItCanBeIsRecorded(String version, int major, boolean recorded,
                                                         boolean writesTheWorkspaceManifest) {
        PnpmRelease release = PnpmRelease.named(version);
        assertThat(release.getMajor()).isEqualTo(major);
        assertThat(release.declined() == null).as(version).isEqualTo(recorded);
        assertThat(release.writer() != null).as(version).isEqualTo(writesTheWorkspaceManifest);
    }

    @Test
    void theRootNamesTheReleaseWhenPnpmSwitchesToIt() {
        assertThat(PnpmRelease.of("{}", null)).hasToString("pnpm 11.2.2");
        assertThat(PnpmRelease.of("{\"packageManager\":\"pnpm@10.34.6\"}", null)).hasToString("pnpm 10.34.6");
        assertThat(PnpmRelease.of("{\"packageManager\":\"pnpm@10.0.0\"}", singletonMap("pmOnFail", "ignore"))
          .declined()).contains("corepack starts pnpm 10.0.0 and pnpm run directly installs with 11.2.2");
        assertThat(PnpmRelease.of("{\"packageManager\":5}", null).declined())
          .startsWith("pnpm cannot read the release the project names");
    }

    @Test
    void eachMajorWritesAsItsRecordingsShow() {
        PnpmRelease pnpm9 = PnpmRelease.named("9.15.9");
        PnpmRelease pnpm10 = PnpmRelease.named("10.34.6");
        PnpmRelease pnpm11 = PnpmRelease.named("11.2.2");
        assertThat(pnpm9.cleansUpUnusedCatalogs()).isFalse();
        assertThat(pnpm10.cleansUpUnusedCatalogs()).isTrue();
        assertThat(pnpm10.cleanupKeepsOverrideReferences()).isFalse();
        assertThat(pnpm11.cleanupKeepsOverrideReferences()).isTrue();
    }

    // pnpm 10 reads overrides from pnpm-workspace.yaml from 10.5.0, writes catalog entries from 10.12.0 (addCatalogs)
    // and cleans up unused catalogs from 10.15.0
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      9.15.9  | 9  | false | false
      10.4.1  | 9  | false | false
      10.8.0  | 10 | false | false
      10.11.1 | 10 | false | false
      10.12.0 | 10 | true  | false
      10.14.0 | 10 | true  | false
      10.15.0 | 10 | true  | true
      10.15.1 | 10 | true  | true
      10.34.6 | 10 | true  | true
      11.2.2  | 11 | true  | true
      """)
    void eachReleaseWritesWhatItsRecordingsShow(String version, int overrideRules, boolean writesCatalogEntries,
                                                boolean cleansUpUnusedCatalogs) {
        PnpmRelease release = PnpmRelease.named(version);
        assertThat(release.overrideRules()).isEqualTo(overrideRules);
        assertThat(release.writesCatalogEntries()).isEqualTo(writesCatalogEntries);
        assertThat(release.cleansUpUnusedCatalogs()).isEqualTo(cleansUpUnusedCatalogs);
    }
}
