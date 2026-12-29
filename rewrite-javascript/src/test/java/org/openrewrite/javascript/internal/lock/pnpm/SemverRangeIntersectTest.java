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
import org.openrewrite.javascript.internal.lock.CannotKnow;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What semver-range-intersect 0.3.1's {@code intersect} answers for each row (pnpm/generate/semver-range-intersect.js
 * prints them), through pnpm's {@code safeIntersect}.
 */
class SemverRangeIntersectTest {

    @Test
    void anUnsatisfiableSetBesideASatisfiableOneLeavesTheSatisfiableOne() {
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList("^1.0.0 || >=3.0.0 <2.0.0", "1"), PnpmRelease.PORTED))
          .isEqualTo(">=1.0.0 <2.0.0-0");
    }

    @Test
    void anUnsatisfiableRangeIntersectsNothing() {
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList(">=3.0.0 <2.0.0", "*"), PnpmRelease.PORTED)).isNull();
    }

    @Test
    void overlappingCaretsNarrowToTheHigherLowerBound() {
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList("^1.0.0", "^1.2.0"), PnpmRelease.PORTED)).isEqualTo(">=1.2.0 <2.0.0-0");
    }

    @Test
    void disjointCaretsIntersectNothing() {
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList("^1.0.0", "^2.0.0"), PnpmRelease.PORTED)).isNull();
    }

    @Test
    void rangesBoundingAPrereleaseAreCannotKnowBeforeSemver7() {
        assertThatThrownBy(() -> ResolveDependencies.safeIntersect(Arrays.asList("^2.2.2", "<3.0.0-beta.1"),
          PnpmRelease.of("8.6.3"))).isInstanceOf(CannotKnow.class);
        assertThatThrownBy(() -> ResolveDependencies.safeIntersect(Arrays.asList("^18.0.0 || ^19.0.0-rc"),
          PnpmRelease.of("8.6.3"))).isInstanceOf(CannotKnow.class);
        assertThatThrownBy(() -> ResolveDependencies.safeIntersect(Arrays.asList("<0.0.0", "*"),
          PnpmRelease.of("8.6.3"))).isInstanceOf(CannotKnow.class);
    }

    @Test
    void rangesSemver6IntersectAlikeAreIntersectedBeforeSemver7() {
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList("^1.0.0", "^1.2.0"), PnpmRelease.of("8.6.3")))
          .isEqualTo(">=1.2.0 <2.0.0-0");
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList("^19.0.0-rc.1"), PnpmRelease.of("8.6.3")))
          .isEqualTo(">=19.0.0-rc.1 <20.0.0-0");
        assertThat(ResolveDependencies.safeIntersect(Arrays.asList("^2.2.2", "<3.0.0-beta.1"),
          PnpmRelease.of("8.6.4"))).isEqualTo(">=2.2.2 <3.0.0-0");
    }
}
