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
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import static org.assertj.core.api.Assertions.assertThat;

class UvLockInputsTest {

    @Test
    void keepsWhatUvReadsAsWritten() {
        assertThat(project("""
          [project]
          name = "app"
          version = "0.1.0"
          description = "An application"
          readme = "README.md"
          requires-python = ">=3.12"
          classifiers = ["Programming Language :: Python"]
          dependencies = ["requests>=2.31", "six"]

          [project.optional-dependencies]
          socks = ["pysocks"]

          [project.urls]
          Homepage = "https://example.com"

          [dependency-groups]
          dev = ["pytest>=8"]

          [tool.uv]
          package = false

          [tool.uv.sources]
          six = { index = "internal" }

          [[tool.uv.index]]
          name = "internal"
          url = "https://pypi.example.com/simple"

          [tool.ruff]
          line-length = 120

          [tool]
          black = { line-length = 120 }
          uv.default-groups = ["dev"]

          [build-system]
          requires = ["hatchling"]
          build-backend = "hatchling.build"
          """)).isEqualTo("""
          [project]
          name = "app"
          version = "0.1.0"
          requires-python = ">=3.12"
          dependencies = ["requests>=2.31", "six"]

          [project.optional-dependencies]
          socks = ["pysocks"]

          [dependency-groups]
          dev = ["pytest>=8"]

          [tool.uv]
          package = false

          [tool.uv.sources]
          six = { index = "internal" }

          [[tool.uv.index]]
          name = "internal"
          url = "https://pypi.example.com/simple"

          [tool]
          uv.default-groups = ["dev"]

          [build-system]
          requires = ["hatchling"]
          build-backend = "hatchling.build"
          """);
    }

    @Test
    void keepsAProjectTableWithNothingRead() {
        assertThat(project("""
          [project]
          description = "No name"
          """)).isEqualTo("""
          [project]
          """);
    }

    private static String project(@Language("toml") String pyproject) {
        Toml.Document doc = (Toml.Document) new TomlParser().parse(pyproject).findFirst().orElseThrow();
        return UvLockInputs.projection(doc).printAll();
    }
}
