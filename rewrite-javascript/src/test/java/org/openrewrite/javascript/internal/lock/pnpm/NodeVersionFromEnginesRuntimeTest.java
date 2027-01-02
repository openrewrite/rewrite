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
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;

/**
 * pkg-manifest/utils/test/nodeVersionFromEnginesRuntime.test.ts and config/reader/test/index.ts of pnpm 11.28.13.
 */
class NodeVersionFromEnginesRuntimeTest {

    private static final PnpmRelease RELEASE = PnpmRelease.of("11.28.13");

    private static @Nullable String downloaded(String manifest, @Nullable String runtimeOnFail) {
        NodeVersionFromEnginesRuntime.DownloadedNodeRuntime runtime =
          NodeVersionFromEnginesRuntime.findDownloadedNodeRuntime(obj(manifest), runtimeOnFail, RELEASE);
        return runtime == null ? null : runtime.getVersion();
    }

    private static @Nullable String included(String manifest) {
        return NodeVersionFromEnginesRuntime.getIncludedNodeVersionFromEnginesRuntime(obj(manifest), null, RELEASE);
    }

    @Test
    void ignoresARuntimePnpmDoesNotDownload() {
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'24.6.0'}}}", null)).isNull();
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'24.6.0','onFail':'warn'}}}", null))
          .isNull();
    }

    @Test
    void followsTheRuntimeOnFailOverride() {
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'^24.2.0','onFail':'warn'}}}",
          "download")).isEqualTo("24.2.0");
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'24.2.0','onFail':'download'}}}",
          "error")).isNull();
    }

    @Test
    void ignoresAReifiedRuntimeDependencyWhenRuntimeOnFailDisablesIt() {
        assertThat(downloaded("{'engines':{'node':'>=99','runtime':{'name':'node','version':'^99.0.0'," +
                              "'onFail':'download'}},'dependencies':{'node':'runtime:^99.0.0'}}", "ignore")).isNull();
    }

    @Test
    void keepsADifferentDirectRuntimeDependencyWhenRuntimeOnFailDisablesTheEngineRuntime() {
        assertThat(downloaded("{'engines':{'node':'>=22','runtime':{'name':'node','version':'^99.0.0'," +
                              "'onFail':'download'}},'dependencies':{'node':'runtime:^22.0.0'}}", "ignore"))
          .isEqualTo("22.0.0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"latest", "lts", "rc/22"})
    void defersRuntimeAliasesToResolution(String version) {
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'" + version +
                              "','onFail':'download'}},'devDependencies':{'node':'runtime:" + version + "'}}", null))
          .isNull();
    }

    @Test
    void fallsBackToEnginesRuntimeWhenDevEnginesRuntimeHasNoVersion() {
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','onFail':'download'}}," +
                              "'engines':{'runtime':{'name':'node','version':'24.3.0','onFail':'download'}}}", null))
          .isEqualTo("24.3.0");
    }

    @Test
    void followsTheRuntimeLinkedFromDependencies() {
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'22.0.0','onFail':'download'}}," +
                              "'engines':{'runtime':{'name':'node','version':'24.0.0','onFail':'download'}}}", null))
          .isEqualTo("24.0.0");
    }

    @Test
    void readsATool() {
        assertThat(downloaded("{'dependencies':{'node':'tool:24.1.0'}}", null)).isEqualTo("24.1.0");
    }

    @Test
    void skipsARuntimeThatIsNotDownloaded() {
        assertThat(downloaded("{'devEngines':{'runtime':{'name':'node','version':'22.0.0','onFail':'error'}}," +
                              "'engines':{'runtime':{'name':'node','version':'24.0.0','onFail':'download'}}}", null))
          .isEqualTo("24.0.0");
        assertThat(downloaded("{'engines':{'runtime':{'name':'node','version':'24.0.0','onFail':'error'}}," +
                              "'devEngines':{'runtime':{'name':'node','version':'22.0.0','onFail':'download'}}}", null))
          .isEqualTo("22.0.0");
    }

    @Test
    void nodeVersionFollowsTheRuntimeOfTheFirstIncludedDependencyGroup() {
        assertThat(included("{'devEngines':{'runtime':{'name':'node','version':'22.0.0','onFail':'download'}}," +
                            "'engines':{'runtime':{'name':'node','version':'24.0.0','onFail':'download'}}}"))
          .isEqualTo("24.0.0");
    }

    @Test
    void nodeVersionPrefersADownloadedRuntimeOverAnExactRuntimePinOfAnEarlierGroup() {
        assertThat(included("{'devEngines':{'runtime':{'name':'node','version':'24.0.0','onFail':'download'}}," +
                            "'engines':{'runtime':{'name':'node','version':'20.0.0','onFail':'warn'}}}"))
          .isEqualTo("24.0.0");
    }

    @Test
    void nodeVersionIgnoresARuntimeDependencyWithoutAnEnginesRuntimeField() {
        assertThat(included("{'dependencies':{'node':'runtime:^24.0.0'}}")).isNull();
    }
}
