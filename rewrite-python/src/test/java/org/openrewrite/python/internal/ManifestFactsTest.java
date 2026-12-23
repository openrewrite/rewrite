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

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.util.Map;

import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

class ManifestFactsTest {

    private static final String PYPROJECT = """
      [project]
      name = "app"
      version = "0.1.0"
      requires-python = ">=3.12"
      dependencies = ["six>=1.16"]

      [dependency-groups]
      dev = ["click>=8"]

      [build-system]
      requires = ["hatchling"]

      [tool.pdm]
      dev-dependencies = { lint = ["ruff"] }
      scripts = { test = "pytest" }

      [tool.poetry]
      package-mode = false
      extras = { fast = ["six"] }

      [tool.uv]
      default-groups = ["dev"]
      override-dependencies = ["six>=1"]
      dependency-groups = { dev = { requires-python = ">=3.14" } }
      """;

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
      # an edit                                | package managers whose lock follows it
      six>=1.16           | six>=1.17          | Uv Poetry Pdm
      click>=8            | click>=9           | Uv Poetry Pdm
      >=3.12              | >=3.13             | Uv Poetry Pdm
      0.1.0               | 0.1.1              | Uv
      "app"               | "application"      | Uv
      hatchling           | setuptools         | none
      ruff                | black              | Pdm
      pytest              | tox                | none
      package-mode = false| package-mode = true| none
      fast =              | quick =            | Poetry
      default-groups      | managed-groups     | none
      ["six>=1"]          | ["six>=2"]         | Uv
      >=3.14              | >=3.15             | Uv
      """)
    void lockedValuesAreThoseTheLockFollows(String from, String to, String following) {
        for (PackageManager packageManager : new PackageManager[]{PackageManager.Uv, PackageManager.Poetry, PackageManager.Pdm}) {
            assertThat(!lockedValues(PYPROJECT, packageManager).equals(lockedValues(PYPROJECT.replace(from, to), packageManager)))
              .as("%s follows %s", packageManager, from)
              .isEqualTo(following.contains(packageManager.name()));
        }
    }

    private static Map<String, ManifestValue> lockedValues(String pyproject, PackageManager packageManager) {
        Toml.Document document = (Toml.Document) new TomlParser().parse(new InMemoryExecutionContext(), pyproject).findFirst().orElseThrow();
        return ManifestFacts.of(document, packageManager, requireNonNull(LockFileRegeneration.forPackageManager(packageManager))).lockedValues();
    }
}
