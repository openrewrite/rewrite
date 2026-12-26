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
package org.openrewrite.python.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifierSet;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SupportedPythonsTest {

    // poetry 2.5.3's allows_all and pdm 2.30.0's is_superset give these answers
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
      "'>=3.10, <3.14'; >=3.11; false; false",
      "'>=3.10, <3.14'; >=3.10; true; true",
      "'>=3.10, <3.14'; '>=3.8,<3.14'; true; true",
      ">=3.10; '>=3.8,<3.15'; false; false",
      ">=3.10; '>=3.8,<4.0'; false; true",
      ">=3.10; '>=3.8,<4'; false; true",
      "'>=3.8,<4.0'; >=3.8.1; false; false",
      "'>=3.8.1,<4.0'; >=3.8.1; true; true",
      "'>=3.8,<3.13'; '>=3.8,<=3.12'; false; false",
      ">=3.6; '>=2.7,!=3.0.*,!=3.1.*'; true; true",
      ">=3.6; '>=2.7,!=3.7.*'; false; false",
      "==3.11.*; >=3.11; true; true",
      "''; >=3.8; false; false",
    })
    void releaseMustSupportEveryPythonOfTheProject(String project, String release, boolean poetry, boolean pdm) {
        List<PythonVersionSpecifierSet> ranges = List.of(PythonVersionSpecifierSet.parse(project));
        assertThat(SupportedPythons.of(ranges, false).allIn(release)).isEqualTo(poetry);
        assertThat(SupportedPythons.of(ranges, true).allIn(release)).isEqualTo(pdm);
    }

    @Test
    void releaseThatDeclaresNothingSupportsEveryPython() {
        assertThat(SupportedPythons.of(List.of(PythonVersionSpecifierSet.parse(">=3.10")), false).allIn(null)).isTrue();
        assertThat(SupportedPythons.ANY.allIn(">=3.13")).isTrue();
    }
}
