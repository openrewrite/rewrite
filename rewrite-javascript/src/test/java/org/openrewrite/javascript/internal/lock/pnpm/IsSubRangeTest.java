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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * hooks/read-package-hook/test/isSubRange.test.ts of pnpm 11.28.13.
 */
class IsSubRangeTest {

    private static void covers(@Nullable String superRange, @Nullable String subRange) {
        assertThat(IsSubRange.isSubRange(superRange, subRange, PnpmRelease.of("11.28.13")))
          .as("%s in %s", subRange, superRange).isTrue();
    }

    private static void doesNotCover(@Nullable String superRange, @Nullable String subRange) {
        assertThat(IsSubRange.isSubRange(superRange, subRange, PnpmRelease.of("11.28.13")))
          .as("%s in %s", subRange, superRange).isFalse();
    }

    @Test
    void absentOrEmptyBroaderRangeCoversEveryNarrowerRange() {
        covers(null, "^1.0.0");
        covers("", "^1.0.0");
        doesNotCover("^1.0.0", null);
        doesNotCover("^1.0.0", "");
        covers(null, null);
    }

    @Test
    void exactAndTildeRangesAreSubsetsOfEnclosingCaretRange() {
        covers("^1.0.0", "1.0.0");
        doesNotCover("1.0.0", "^1.0.0");
        covers("^1.0.0", "~1.2.0");
        doesNotCover("~1.2.0", "^1.0.0");
    }

    @Test
    void adjacentUnionBranchesCombineCoverage() {
        covers("^1.0.0 || ^2.0.0", ">=1.5.0 <2.5.0");
        doesNotCover(">=1.5.0 <2.5.0", "^1.0.0 || ^2.0.0");
        covers(">=1.0.0 <2.0.0 || >=2.0.0 <3.0.0", ">=1.5.0 <2.5.0");
        covers("1.0.0 || 1.0.1", ">=1.0.0 <=1.0.1");
        covers(">=1.0.0 <=1.0.1", "1.0.0 || 1.0.1");
        covers(">=1.0.0-alpha.0 <1.0.0-alpha.5 || >=1.0.0-alpha.5 <1.0.0", ">=1.0.0-alpha.2 <1.0.0");
        doesNotCover("^1.0.0 || ^3.0.0", ">=1.5.0 <2.5.0");
    }

    @Test
    void upperOnlyWildcardPrereleaseAndEmptyIntersectionRangesMatchNpmSemverRules() {
        covers("*", "<1.0.0");
        doesNotCover("*", "<0.0.0-alpha.5");
        doesNotCover("*", "1.0.0-alpha.1");
        covers("*", "* || 1.0.0-alpha.1");
        covers("* || 1.0.0-alpha.1", "*");
        covers("^1.0.0-alpha.0", "1.0.0-alpha.1 || 1.0.0");
        covers(">=1.0.0-alpha.1 <=2.0.0-beta.1", "1.0.0-alpha.2 || 2.0.0-beta.0");
        doesNotCover(">=1.0.0-alpha.1 <=2.0.0-beta.1", "1.5.0-alpha.1");
        covers(">=1.0.0", ">=1.0.0-alpha.1 >=1.0.0");
        covers("^1.0.0", ">=1.0.0-alpha.1 >=1.0.0 <2.0.0-0");
        covers("^1.0.0 || ^2.0.0 || ^3.0.0", "1.0.0 || 2.0.0 || 3.0.0");
        doesNotCover("^1.0.0 || ^3.0.0", "1.0.0 || 2.0.0 || 3.0.0");
        covers("^1.0.0", ">2.0.0 <1.0.0");
        covers("^1.0.0", "<0.0.0");
        doesNotCover(">2.0.0 <1.0.0", "^1.0.0");
    }

    @Test
    void largeNumericPrereleaseIdentifiersCompareNumericallyLikeNodeSemver() {
        covers(">=1.0.0-9007199254740992", "1.0.0-10000000000000000");
        doesNotCover("1.0.0-10000000000000000", ">=1.0.0-9007199254740992");
        covers(">=1.0.0-9007199254740992", ">=1.0.0-9007199254740992 <1.0.0-10000000000000000");
        doesNotCover(">=1.0.0-9007199254740992 <1.0.0-10000000000000000", ">=1.0.0-9007199254740992");
    }

    @Test
    void nonSemverSpecifiersOnlyCoverIdenticalNonSemverSpecifiers() {
        doesNotCover("*", "latest");
        doesNotCover("latest", "*");
        covers("workspace:*", "workspace:*");
        doesNotCover("workspace:*", "workspace:^");
    }
}
