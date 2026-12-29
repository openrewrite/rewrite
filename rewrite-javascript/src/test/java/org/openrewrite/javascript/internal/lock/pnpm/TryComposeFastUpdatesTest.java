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

import java.util.Arrays;
import java.util.LinkedHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.lockfile;
import static org.openrewrite.javascript.internal.lock.pnpm.PnpmTestSupport.obj;

/**
 * installing/deps-installer/test/install/fastUpdatePeerContexts.test.ts of pnpm 11.28.12.
 */
class TryComposeFastUpdatesTest {
    private static final String RESOLUTION = "'resolution':{'integrity':'sha512-AAAA'}";
    private static final String OPTIONAL_PROVIDER = "'peerDependenciesMeta':{'provider':{'optional':true}},";

    private static boolean accepts(String release, String lockfile, String rootManifest, String appManifest) {
        PnpmRelease pnpm = PnpmRelease.of(release);
        return TryComposeFastUpdates.tryComposeFastUpdates(lockfile(lockfile), TryComposeFastUpdates.Options.builder()
          .drift(TryComposeFastUpdates.Drift.builder().importers(true).build())
          .importers(new TryFastUpdateImporters.FastImportersUpdateOptions(Arrays.asList(
            new Verification.Project(".", ".", obj(rootManifest)),
            new Verification.Project("app", "app", obj(appManifest))), false, new LinkedHashMap<>(), false, pnpm))
          .patchedDependencies(new TryFastUpdatePatchedDependencies.Options(null, false))
          .catalogs(new LinkedHashMap<>())
          .release(pnpm)
          .build());
    }

    @Test
    void removingADeduplicatedPeerDependentResolvesItsOtherConsumersFrom112812() {
        // given
        String lockfile = "{'lockfileVersion':'9.0','importers':{" +
                          "'.':{'specifiers':{'consumer':'1.0.0','provider':'2.0.0'}," +
                          "'dependencies':{'consumer':'1.0.0(provider@2.0.0)','provider':'2.0.0'}}," +
                          "'app':{'specifiers':{'consumer':'1.0.0'}," +
                          "'dependencies':{'consumer':'1.0.0(provider@2.0.0)'}}},'packages':{" +
                          "'consumer@1.0.0(provider@2.0.0)':{" + RESOLUTION + "," +
                          "'peerDependencies':{'provider':'^2.0.0'}," + OPTIONAL_PROVIDER +
                          "'optionalDependencies':{'provider':'2.0.0'}},'provider@2.0.0':{" + RESOLUTION + "}}}";
        String root = "{'dependencies':{'provider':'2.0.0'}}";
        String app = "{'dependencies':{'consumer':'1.0.0'}}";

        // when
        boolean before = accepts("11.28.11", lockfile, root, app);
        boolean after = accepts("11.28.12", lockfile, root, app);

        // then
        assertThat(before).isTrue();
        assertThat(after).isFalse();
    }

    @ParameterizedTest
    @CsvSource({"consumer, true", "wrapper, true", "consumer, false", "wrapper, false", "both, true", "both, false"})
    void addingADependencyReusesOnlyAPeerFreeSubtreeFrom112812(String dependency, boolean hasPeers) {
        // given
        boolean both = "both".equals(dependency);
        String lockfile = "{'lockfileVersion':'9.0','importers':{" +
                          "'.':{'specifiers':{'provider':'2.0.0'},'dependencies':{'provider':'2.0.0'}}," +
                          "'app':{'specifiers':{'wrapper':'1.0.0'},'dependencies':{'wrapper':'1.0.0'}}},'packages':{" +
                          "'wrapper@1.0.0':{" + RESOLUTION + ",'dependencies':{'consumer':'1.0.0'}}," +
                          "'consumer@1.0.0':{" + RESOLUTION + "," +
                          (hasPeers ? "'peerDependencies':{'provider':'^2.0.0'}," + OPTIONAL_PROVIDER : "") +
                          "'dependencies':{'provider':'2.0.0'" + (both ? ",'wrapper':'1.0.0'" : "") + "}}," +
                          "'provider@2.0.0':{" + RESOLUTION + "}}}";
        String root = "{'dependencies':{'provider':'2.0.0'," +
                      (both ? "'consumer':'1.0.0','wrapper':'1.0.0'" : "'" + dependency + "':'1.0.0'") + "}}";
        String app = "{'dependencies':{'wrapper':'1.0.0'}}";

        // when
        boolean before = accepts("11.28.11", lockfile, root, app);
        boolean after = accepts("11.28.12", lockfile, root, app);

        // then
        assertThat(before).isTrue();
        assertThat(after).isEqualTo(!hasPeers);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removingAProviderSourceResolvesItsOptionalConsumersFrom112812(boolean hasPeers) {
        // given
        String reference = hasPeers ? "1.0.0(provider@1.0.0)" : "1.0.0";
        String lockfile = "{'lockfileVersion':'9.0','importers':{" +
                          "'.':{'specifiers':{'optional':'1.0.0'}," +
                          "'dependencies':{'optional':'1.0.0(provider@1.0.0)'}}," +
                          "'app':{'specifiers':{'required':'1.0.0'}," +
                          "'dependencies':{'required':'" + reference + "'}}},'packages':{" +
                          "'optional@1.0.0(provider@1.0.0)':{" + RESOLUTION + "," +
                          "'peerDependencies':{'provider':'^1.0.0'}," + OPTIONAL_PROVIDER +
                          "'optionalDependencies':{'provider':'1.0.0'}}," +
                          "'required@" + reference + "':{" + RESOLUTION + "," +
                          (hasPeers ? "'peerDependencies':{'provider':'^1.0.0'}," : "") +
                          "'dependencies':{'provider':'1.0.0'}},'provider@1.0.0':{" + RESOLUTION + "}}}";
        String root = "{'dependencies':{'optional':'1.0.0'}}";

        // when
        boolean before = accepts("11.28.11", lockfile, root, "{}");
        boolean after = accepts("11.28.12", lockfile, root, "{}");

        // then
        assertThat(before).isTrue();
        assertThat(after).isFalse();
    }
}
