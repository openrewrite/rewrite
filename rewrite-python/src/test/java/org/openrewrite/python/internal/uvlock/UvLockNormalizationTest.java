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
package org.openrewrite.python.internal.uvlock;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.openrewrite.python.internal.uvlock.UvLockNormalization.normalizeRequiresDistSpecifier;

class UvLockNormalizationTest {

    @Test
    void whitespaceRemovedAndJoinedWithBareComma() {
        // Unlike requires-python, which keeps its ", " separator
        assertThat(normalizeRequiresDistSpecifier(" >=3.0 ,  <4")).isEqualTo(">=3.0,<4");
        assertThat(normalizeRequiresDistSpecifier(">= 3.10, <3.15")).isEqualTo(">=3.10,<3.15");
    }

    @Test
    void releaseSegmentsLoseTheirLeadingZeros() {
        // PEP 440 normalization, which uv applies: pypa/abi3audit declares >= 2024.06.19
        assertThat(normalizeRequiresDistSpecifier(">= 2024.06.19")).isEqualTo(">=2024.6.19");
        assertThat(normalizeRequiresDistSpecifier(">=01.002.0003")).isEqualTo(">=1.2.3");

        // a zero segment is still a zero, and a non-release part is left alone
        assertThat(normalizeRequiresDistSpecifier(">=1.0.0")).isEqualTo(">=1.0.0");
        assertThat(normalizeRequiresDistSpecifier("==1.0.0rc01")).isEqualTo("==1.0.0rc1");
        // uv 0.14.0
        assertThat(normalizeRequiresDistSpecifier("~=0.53b")).isEqualTo("~=0.53b0");
        assertThat(normalizeRequiresDistSpecifier(">=8.0.0rc0,<9.0.0-rc1")).isEqualTo(">=8.0.0rc0,<9.0.0rc1");
        assertThat(normalizeRequiresDistSpecifier("~=1.16.0.alpha.0")).isEqualTo("~=1.16.0a0");
        assertThat(normalizeRequiresDistSpecifier(">=24.0.0.post00")).isEqualTo(">=24.0.0.post0");
        assertThat(normalizeRequiresDistSpecifier(">=3.0.dev0")).isEqualTo(">=3.0.dev0");
        assertThat(normalizeRequiresDistSpecifier("==2024.06.*")).isEqualTo("==2024.6.*");
    }

    @Test
    void clausesSortedByVersion() {
        // The n2-inline-width fixture's declared vs recorded specifier
        assertThat(normalizeRequiresDistSpecifier(">=3.0,<4,!=3.1.0,!=3.2.0,!=3.3.0,!=3.3.1"))
          .isEqualTo(">=3.0,!=3.1.0,!=3.2.0,!=3.3.0,!=3.3.1,<4");
    }

    @Test
    void singleClauseUnchanged() {
        assertThat(normalizeRequiresDistSpecifier("==1.16.0")).isEqualTo("==1.16.0");
    }

    @Test
    void wildcardClausesSortByBaseVersion() {
        assertThat(normalizeRequiresDistSpecifier("<4,==3.1.*")).isEqualTo("==3.1.*,<4");
    }

    /** Clauses on equal versions follow uv's operator order: {@code <=} before {@code >=}. */
    @Test
    void equalVersionsOrderedByOperator() {
        assertThat(normalizeRequiresDistSpecifier(">=2.4, <=2.4.0")).isEqualTo("<=2.4.0,>=2.4");
    }

    /**
     * uv records requires-python as a canonical range: compatible releases expand, and a range
     * covering exactly one minor collapses to a wildcard (each form recorded from real uv 0.10.11).
     */
    @Test
    void requiresPythonRecordedAsCanonicalRange() {
        assertThat(UvLockNormalization.normalizeRequiresPython("~=3.10")).isEqualTo(">=3.10, <4");
        assertThat(UvLockNormalization.normalizeRequiresPython("~=3.10.2")).isEqualTo(">=3.10.2, <3.11");
        assertThat(UvLockNormalization.normalizeRequiresPython("~=3.13.0")).isEqualTo("==3.13.*");
        assertThat(UvLockNormalization.normalizeRequiresPython(">=3.12,<3.13")).isEqualTo("==3.12.*");
        assertThat(UvLockNormalization.normalizeRequiresPython("<3.15,>=3.10")).isEqualTo(">=3.10, <3.15");
    }

    @Test
    void unparsableClauseThrows() {
        assertThatThrownBy(() -> normalizeRequiresDistSpecifier(">=not-a-version"))
          .isInstanceOf(IllegalArgumentException.class);
    }
}
