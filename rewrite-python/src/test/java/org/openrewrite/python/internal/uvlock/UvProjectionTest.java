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

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;
import org.openrewrite.python.internal.index.UvIndexSettings;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UvProjectionTest {

    @Test
    void keepsWhatUvReads() {
        UvProjection projection = UvProjection.of(toml("""
          [project]
          name = "app"
          version = "0.1.0"
          description = "An application"
          requires-python = ">=3.12"
          dependencies = ["requests>=2.31", "six"]

          [project.optional-dependencies]
          socks = ["pysocks"]

          [dependency-groups]
          dev = ["pytest>=8"]
          ci = [{ include-group = "dev" }, "coverage"]

          [tool.uv]
          package = false
          default-groups = "all"
          constraint-dependencies = ["urllib3<3"]

          [tool.uv.sources]
          six = { index = "internal" }
          mylib = { path = "../mylib" }

          [[tool.uv.index]]
          name = "internal"
          url = "https://pypi.example.com/simple"
          explicit = true

          [tool.ruff]
          line-length = 120
          """));

        UvProjection.Project project = projection.getProject();
        assertThat(project).isNotNull();
        assertThat(project.getName()).isEqualTo("app");
        assertThat(project.getRequiresPython()).isEqualTo(">=3.12");
        assertThat(project.getDependencies()).containsExactly("requests>=2.31", "six");
        assertThat(project.getOptionalDependencies()).isEqualTo(Map.of("socks", List.of("pysocks")));
        assertThat(projection.getDependencyGroups())
          .containsEntry("dev", List.of("pytest>=8"))
          .containsEntry("ci", List.of("pytest>=8", "coverage"));
        assertThat(projection.isBuildSystem()).isFalse();

        UvProjection.Uv uv = projection.getUv();
        assertThat(uv).isNotNull();
        assertThat(uv.getPackaged()).isFalse();
        assertThat(uv.isAllDefaultGroups()).isTrue();
        assertThat(uv.getConstraintDependencies()).containsExactly("urllib3<3");

        assertThat(projection.getIndexSettings().getIndexes()).containsExactly(
          new UvIndexSettings.Index("internal", "https://pypi.example.com/simple", false, true, false));
        assertThat(projection.getSourceIndexPins()).isEqualTo(Map.of("six", List.of("internal")));
        assertThat(projection.getNonRegistrySources()).isEqualTo(Set.of("mylib"));
    }

    @Test
    void refusesDependenciesThatAreNotAnArray() {
        assertThatThrownBy(() -> UvProjection.of(toml("""
          [project]
          name = "app"
          dependencies = "requests"
          """)))
          .isInstanceOf(EngineFailure.class)
          .hasMessageContaining("Expected an array for dependencies");
    }

    private static Toml.Document toml(@Language("toml") String content) {
        return (Toml.Document) new TomlParser().parse(content).findFirst().orElseThrow();
    }
}
