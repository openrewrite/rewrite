/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.java.marker;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.openrewrite.internal.ObjectMappers;
import org.openrewrite.marker.Marker;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;

class ImportTypeConflictsTest {
    @Test
    void namespaceAnswersSurviveSerialization() throws Exception {
        ImportTypeConflicts original = new ImportTypeConflicts(randomId(), "q", Set.of("p.A", "p.B"), Set.of("p.A"),
          Map.of("q.Q", Set.of("p.A", "p.B")), Map.of("q.Q", Set.of("p.B")));
        ObjectMapper mapper = ObjectMappers.propertyBasedMapper(null);
        Marker read = mapper.readValue(mapper.writeValueAsString(original), Marker.class);
        assertThat(read).isInstanceOf(ImportTypeConflicts.class);
        ImportTypeConflicts held = (ImportTypeConflicts) read;
        assertThat(held.getId()).isEqualTo(original.getId());
        assertThat(held.getPackageName()).isEqualTo("q");
        assertThat(held.getCheckedImports()).containsExactlyInAnyOrder("p.A", "p.B");
        assertThat(held.getPackageConflicts()).containsExactly("p.A");
        assertThat(held.getCheckedStaticImports()).isEqualTo(original.getCheckedStaticImports());
        assertThat(held.getStaticConflicts()).isEqualTo(original.getStaticConflicts());
    }
}
