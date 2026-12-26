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
import org.openrewrite.Recipe;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.Assertions.*;

/**
 * A change to a package that the file already declares.
 */
class ChangeToDeclaredDependencyTest implements RewriteTest {

    private static Recipe toHttpx(String version) {
        return new ChangeDependency("requests", "httpx", version);
    }

    /**
     * From Skogix/skogai2, which declares httpx before requests.
     */
    @Test
    void pipfileKeyDeclaredBeforeIsRaised() {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.28.1")),
          pipfile(
            """
              [packages]
              httpcore = "==1.0.6"
              httpx = "==0.27.2"
              regex = "==2024.9.11"
              requests = "==2.32.3"
              rich = "==13.9.3"

              [dev-packages]
              """,
            """
              [packages]
              httpcore = "==1.0.6"
              httpx = ">=0.28.1"
              regex = "==2024.9.11"
              rich = "==13.9.3"

              [dev-packages]
              """
          )
        );
    }

    /**
     * From py-smart-gardena/py-smart-gardena, which declares httpx after requests.
     */
    @Test
    void pipfileKeyDeclaredAfterIsRaised() {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.28.1")),
          pipfile(
            """
              [packages]
              requests = "*"
              websockets = "*"
              httpx = "*"

              [dev-packages]
              requests-mock = "*"
              """,
            """
              [packages]
              websockets = "*"
              httpx = ">=0.28.1"

              [dev-packages]
              requests-mock = "*"
              """
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', nullValues = "null", value = {
      "\"*\"                                ; null",
      "\">=0.30\"                           ; >=0.28.1",
      "\"==0.27.2\"                         ; *",
      "{git = \"https://example.com/httpx\"} ; >=0.28.1"
    })
    void pipfileKeyThatIsNotLowerStays(String existing, String version) {
        rewriteRun(
          spec -> spec.recipe(toHttpx(version)),
          pipfile(
            "[packages]\nHTTPX = " + existing + "\nrequests = \">=2\"\n",
            "[packages]\nHTTPX = " + existing + "\n"
          )
        );
    }

    @Test
    void eachPipfileTableIsMergedOnItsOwn() {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.28.1")),
          pipfile(
            """
              [packages]
              requests = "*"

              [dev-packages]
              httpx = "*"
              requests = "*"
              """,
            """
              [packages]
              httpx = ">=0.28.1"

              [dev-packages]
              httpx = ">=0.28.1"
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "[packages]\nrequests = \"*\"\nhttpx = {version = \"*\", sys_platform = \"== 'win32'\"}\n",
      "[packages]\nrequests = \"*\"\nhttpx = {version = \"*\", markers = \"python_version < '3.9'\"}\n",
      "[packages]\nrequests = {version = \"*\", extras = [\"socks\"]}\nhttpx = \"*\"\n",
      "[packages]\nrequests = \"*\"\nhttpx.version = \"*\"\n",
      "[packages]\nrequests = \"*\"\n\n[packages.httpx]\nversion = \"*\"\n"
    })
    void pipfileKeyThatCannotStandForBothIsDeclined(String pipfile) {
        for (String version : new String[]{">=0.28.1", null}) {
            rewriteRun(
              spec -> spec.recipe(toHttpx(version)).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
                assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).contains("declares httpx"))),
              pipfile(pipfile)
            );
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "[packages]\nrequests = \"*\"\nhttpx.version = \"*\"\n",
      "[packages]\nrequests = \"*\"\n\n[packages.httpx]\nversion = \"*\"\n"
    })
    void additionToPipfileThatDeclaresItWithSubkeysIsDeclined(String pipfile) {
        for (Recipe recipe : new Recipe[]{
          new AddDependency("httpx", ">=0.28.1", null, null, null),
          new UpgradeTransitiveDependencyVersion("httpx", ">=0.28.1")}) {
            rewriteRun(
              spec -> spec.recipe(recipe).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
                assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).startsWith("it declares httpx with dotted keys"))),
              pipfile(pipfile)
            );
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      "httpx==0.27.2                    ; httpx>=0.28.1",
      "httpx                            ; httpx>=0.28.1",
      "httpx (>=0.28.1,<1)              ; httpx (>=0.28.1,<1)",
      "httpx[http2]>=0.27               ; httpx[http2]>=0.28.1",
      "httpx @ https://files.pythonhosted.org/packages/2a/39/e50c7c3a983047577ee07d2a9e53faf5a69493943ec3f6a384bdc792deb2/httpx-0.28.1-py3-none-any.whl                       ; httpx @ https://files.pythonhosted.org/packages/2a/39/e50c7c3a983047577ee07d2a9e53faf5a69493943ec3f6a384bdc792deb2/httpx-0.28.1-py3-none-any.whl"
    })
    void requirementIsMerged(String existing, String merged) {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.28.1")),
          pyproject(
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = [
                  "requests>=2.28; python_version < '3.9'",
                  "%s",
                  "click",
              ]

              [dependency-groups]
              dev = ["requests>=2"]
              """.formatted(existing),
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = [
                  "%s",
                  "click",
              ]

              [dependency-groups]
              dev = ["httpx>=0.28.1"]
              """.formatted(merged)
          ),
          requirementsTxt(
            "click\n%s  # httpx client\nrequests>=2.28\nflask\n".formatted(existing),
            "click\n%s  # httpx client\nflask\n".formatted(merged)
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "httpx [http2]>=0.28|httpx [http2]>=0.29",
      "httpx [http2] (>=0.28,<1)|httpx [http2] >=0.29"
    })
    void extrasAfterASpaceAreKept(String existing, String raised) {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.29")),
          pyproject(
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["requests>=2.28", "%s"]
              """.formatted(existing),
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["%s"]
              """.formatted(raised)
          )
        );
    }

    /**
     * As in dreipol/pyattest. Pipenv reads a version without an operator as an exact one.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
      "\"0.28.0\"|>=0.27|\"0.28.0\"",
      "\"0.28.0\"|>=0.29|\">=0.29\"",
      "\"0.28.*\"|>=0.27|\"0.28.*\"",
      "{version = \"0.28.0\", extras = [\"http2\"]}|>=0.27|{version = \"0.28.0\", extras = [\"http2\"]}"
    })
    void bareVersionInAPipfileIsNotLowered(String existing, String version, String merged) {
        rewriteRun(
          spec -> spec.recipe(toHttpx(version)),
          pipfile(
            "[packages]\nrequests = \"*\"\nhttpx = " + existing + "\n",
            "[packages]\nhttpx = " + merged + "\n"
          )
        );
    }

    /**
     * As in delta575/trading-api-wrappers, where hashes follow each requirement.
     */
    @ParameterizedTest
    @ValueSource(strings = {
      "httpx==0.27.0 \\\n    --hash=sha256:71d5465162c13681bff01ad59b2cc68dd838ea1f10e51574bac27103f00c91a5\nrequests==2.31.0 \\\n    --hash=sha256:58cd2187c01e70e6e26505bca751777aa9f2ee0b7f4300988b709f44e013003f\n",
      "httpx==0.27.0 --hash=sha256:71d5465162c13681bff01ad59b2cc68dd838ea1f10e51574bac27103f00c91a5\nrequests==2.31.0 --hash=sha256:58cd2187c01e70e6e26505bca751777aa9f2ee0b7f4300988b709f44e013003f\n"
    })
    void requirementsWithHashesAreDeclined(String requirements) {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.28.1")).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
            assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).startsWith("it already declares httpx, and hashes"))),
          requirementsTxt(requirements)
        );
    }

    /**
     * An array or a requirements file can hold a package once for each marker.
     */
    @Test
    void requirementForOtherConditionsStaysBeside() {
        rewriteRun(
          spec -> spec.recipe(toHttpx(">=0.28.1")),
          pyproject(
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["requests>=2.28", "httpx<0.28; python_version < '3.8'"]
              """,
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["httpx>=0.28.1", "httpx<0.28; python_version < '3.8'"]
              """
          ),
          requirementsTxt(
            "requests>=2.28\nhttpx<0.28; python_version < '3.8'",
            "httpx>=0.28.1\nhttpx<0.28; python_version < '3.8'"
          )
        );
    }
}
