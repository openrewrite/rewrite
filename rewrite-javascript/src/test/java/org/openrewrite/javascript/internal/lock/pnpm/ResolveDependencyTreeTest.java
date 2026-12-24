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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.lock.pnpm.PreferredVersions.Selector;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

/**
 * installing/deps-resolver/test/findStalePeerPins.test.ts of pnpm 11.28.7.
 */
class ResolveDependencyTreeTest {

    @ParameterizedTest
    @ValueSource(strings = {"1.0.0", "v1.0.0", "=1.0.0", " =v1.0.0 "})
    void releasingAPinRemovesTheLockfileWeightFromTheVersionASpecifierNames(String spec) {
        PnpmRelease release = PnpmRelease.of("11.28.7");
        Selector lockfileWeighted = Selector.of("version", PreferredVersions.existingVersionSelectorWeight(release));
        Map<String, Selector> foo = new LinkedHashMap<>();
        foo.put("1.0.0", lockfileWeighted);
        foo.put("2.0.0", lockfileWeighted);
        foo.put("3.0.0", lockfileWeighted);
        Map<String, Map<String, Selector>> preferred = new LinkedHashMap<>();
        preferred.put("foo", foo);
        Map<String, @Nullable String> resolvedDependencies = new LinkedHashMap<>();
        resolvedDependencies.put("foo", "2.0.0");
        PreferredVersions.ByName released = ResolveDependencyTree.releaseStalePeerPins(
          Collections.singletonMap("foo", "2.0.0"), Collections.singletonMap("foo", Collections.singleton(spec)),
          PreferredVersions.ByName.of(preferred), resolvedDependencies, release);
        assertThat(released.get("foo")).containsExactly(entry("3.0.0", lockfileWeighted));
        assertThat(resolvedDependencies).isEmpty();
    }
}
