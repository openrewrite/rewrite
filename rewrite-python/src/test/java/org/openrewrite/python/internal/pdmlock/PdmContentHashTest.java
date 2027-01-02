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
package org.openrewrite.python.internal.pdmlock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.openrewrite.python.internal.pdmlock.PdmLockFixtures.resource;

class PdmContentHashTest {

    @ParameterizedTest
    @ValueSource(strings = {"a-minimal", "b-graph", "c-extras", "d-groups", "e-markers", "f-git"})
    void reproducesPdmContentHash(String scenario) {
        assertHashMatches(scenario + "/pyproject.toml", scenario + "/pdm.lock");
    }

    @Test
    void upgradePairHashes() {
        assertHashMatches("g-upgrade/pyproject.toml.before", "g-upgrade/pdm.lock.before");
        assertHashMatches("g-upgrade/pyproject.toml.after", "g-upgrade/pdm.lock.after");
    }

    @Test
    void refusesASectionPdmCannotRead() {
        assertThatIllegalArgumentException()
          .isThrownBy(() -> PdmProjection.of(parseToml("""
            [project]
            name = "app"

            [tool.pdm.dev-dependencies]
            test = "pytest"
            """)))
          .withMessageContaining("tool.pdm.dev-dependencies.test");
    }

    private void assertHashMatches(String pyprojectResource, String lockResource) {
        Toml.Document pyproject = parseToml(resource(pyprojectResource));
        String expected = PdmLockReader.parse(resource(lockResource)).getContentHash();
        assertThat(PdmContentHash.hash(pyproject)).as(pyprojectResource).isEqualTo(expected);
    }

    private static Toml.Document parseToml(String content) {
        SourceFile parsed = new TomlParser().parse(new InMemoryExecutionContext(), content)
                .findFirst().orElseThrow(() -> new IllegalStateException("not TOML"));
        return (Toml.Document) parsed;
    }
}
