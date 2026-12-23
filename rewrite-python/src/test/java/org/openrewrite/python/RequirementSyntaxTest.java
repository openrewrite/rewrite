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
package org.openrewrite.python;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DataTableExecutionContextView;
import org.openrewrite.InMemoryDataTableStore;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.Assertions.pipfile;
import static org.openrewrite.python.Assertions.pyproject;
import static org.openrewrite.python.Assertions.requirementsTxt;

/**
 * What can stand around a version: parentheses, a comment, a marker, and hashes on the lines after it.
 */
class RequirementSyntaxTest implements RewriteTest {
    private static final String HTTPX_HASH = "--hash=sha256:71d5465162c13681bff01ad59b2cc68dd838ea1f10e51574bac27103f00c91a5";
    private static final String REQUESTS_HASH = "--hash=sha256:58cd2187c01e70e6e26505bca751777aa9f2ee0b7f4300988b709f44e013003f";

    private static Recipe upgrade(String version) {
        return new UpgradeDependencyVersion("httpx", version, null, null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "httpx (>=0.28,<1)|>=0.27",
      "httpx (>=0.28,<1)|>=0.28",
      "httpx[http2] (>=0.28)|0.27",
      "httpx (>=0.28,<1) ; python_version >= '3.9'|>=0.27",
      "httpx>=0.28|>=0.27; python_version >= '3.9'"
    })
    void neverLowersARequirementInPyproject(String requirement, String version) {
        rewriteRun(
          spec -> spec.recipe(upgrade(version)),
          pyproject(
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["%s"]
              """.formatted(requirement)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "httpx>=0.28  # note",
      "httpx (>=0.28,<1)",
      "httpx (>=0.28,<1)  # note; more"
    })
    void neverLowersARequirementInRequirementsTxt(String requirement) {
        rewriteRun(
          spec -> spec.recipe(upgrade(">=0.27")),
          requirementsTxt(requirement + "\nclick\n")
        );
    }

    @Test
    void neverLowersABareVersionInAPipfile() {
        rewriteRun(
          spec -> spec.recipe(upgrade(">=0.27")),
          pipfile("[packages]\nhttpx = \"0.28.0\"\n")
        );
    }

    @Test
    void upgradeKeepsExtrasAfterASpace() {
        rewriteRun(
          spec -> spec.recipe(upgrade(">=0.29")),
          requirementsTxt("httpx [http2]>=0.28\n", "httpx [http2]>=0.29\n")
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "httpx>=0.26  # note|httpx>=0.27  # note",
      "httpx (>=0.26,<1)  # note|httpx >=0.27  # note",
      "httpx  # see a; b|httpx>=0.27  # see a; b",
      "httpx==0.26.0 ; python_version >= '3.8'  # note|httpx>=0.27; python_version >= '3.8'  # note"
    })
    void upgradeKeepsTheComment(String before, String after) {
        rewriteRun(
          spec -> spec.recipe(upgrade(">=0.27")),
          requirementsTxt(before + "\nclick\n", after + "\nclick\n")
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "httpx==0.27.0 \\\n    " + HTTPX_HASH + "\n",
      "httpx==0.27.0 " + HTTPX_HASH + "\n",
      "httpx==0.27.0 ; python_version >= '3.8' \\\n    " + HTTPX_HASH + "\n    # via -r requirements.in\n"
    })
    void requirementWithHashesIsNotUpgraded(String requirements) {
        rewriteRun(
          spec -> spec.recipe(upgrade(">=0.28")).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
            assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).startsWith("it pins hashes of httpx"))),
          requirementsTxt(requirements)
        );
    }

    @Test
    void requirementWithHashesAtOrAboveTheVersionNeedsNoRow() {
        InMemoryDataTableStore rows = new InMemoryDataTableStore();
        InMemoryExecutionContext ctx = new InMemoryExecutionContext();
        DataTableExecutionContextView.view(ctx).setDataTableStore(rows);
        rewriteRun(
          spec -> spec.recipe(upgrade(">=0.26")).executionContext(ctx),
          requirementsTxt("httpx==0.27.0 \\\n    " + HTTPX_HASH + "\n")
        );
        assertThat(rows.getDataTables()).noneMatch(PythonDependencyEditsDeclined.class::isInstance);
    }

    @ParameterizedTest
    @ValueSource(strings = {">=2024.7.4", ""})
    void requirementWithHashesIsNotChanged(String version) {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("httpx", "niquests", version.isEmpty() ? null : version))
            .dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
              assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).startsWith("it pins hashes of httpx"))),
          requirementsTxt("httpx==0.27.0 \\\n    " + HTTPX_HASH + "\n")
        );
    }

    @Test
    void removalTakesTheHashesAlong() {
        rewriteRun(
          spec -> spec.recipe(new RemoveDependency("httpx", null, null)),
          requirementsTxt(
            "httpx==0.27.0 \\\n    " + HTTPX_HASH + " \\\n    " + HTTPX_HASH + "\nrequests==2.31.0 \\\n    " + REQUESTS_HASH + "\n",
            "requests==2.31.0 \\\n    " + REQUESTS_HASH + "\n"
          )
        );
    }
}
