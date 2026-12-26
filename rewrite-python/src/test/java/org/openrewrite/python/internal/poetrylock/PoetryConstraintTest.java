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
package org.openrewrite.python.internal.poetrylock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class PoetryConstraintTest {

    @Test
    void wildcardIsNoConstraintForTheLockEngine() {
        assertThat(PoetryConstraint.toPep440("*")).isNull();
    }

    /**
     * The bounds are those of {@code parse_constraint} in poetry-core 2.4.
     */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
      "^0.52b1        ; >=0.52b1,<0.53",
      "~0.52b1        ; >=0.52b1,<0.53",
      "^1.0.0b4       ; >=1.0.0b4,<2.0.0",
      "~1rc1          ; >=1rc1,<2",
      "^1.2.0-beta.2  ; >=1.2.0-beta.2,<2.0.0",
      "^0.3.1.post4   ; >=0.3.1.post4,<0.4.0",
      "~1.4.1.post1   ; >=1.4.1.post1,<1.5.0",
      "^0.0.3.dev7    ; >=0.0.3.dev7,<0.0.4",
      "~2.0.dev1      ; >=2.0.dev1,<2.1",
      "^1!0.4a1       ; >=1!0.4a1,<1!0.5",
      "^0.0.0.5       ; >=0.0.0.5,<0.0.1.0",
      "^0.0           ; >=0.0,<0.1"
    })
    void rangeOfAPreOrPostReleaseEndsWhereItsReleaseDoes(String poetry, String pep440) {
        assertThat(PoetryConstraint.parse(poetry)).isEqualTo(PoetryConstraint.parse(pep440)).isNotNull();
    }
}
