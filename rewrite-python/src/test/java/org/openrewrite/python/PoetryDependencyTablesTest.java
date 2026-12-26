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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Recipe;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.test.RewriteTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.Assertions.pyproject;

/**
 * Edits of the tables that only Poetry reads, in projects with no lock.
 */
class PoetryDependencyTablesTest implements RewriteTest {

    private static final String PROJECT = """
      [tool.poetry]
      name = "app"
      version = "1.0"

      """;

    private void edits(Recipe recipe, String before, String after) {
        rewriteRun(spec -> spec.recipe(recipe), pyproject(PROJECT + before, PROJECT + after));
    }

    private void leaves(Recipe recipe, String pyproject) {
        rewriteRun(spec -> spec.recipe(recipe), pyproject(PROJECT + pyproject));
    }

    private static UpgradeDependencyVersion upgrade(String version) {
        return new UpgradeDependencyVersion("requests", version, null, null);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      "\"^2.28\"                                       ; \"^2.31\"",
      "\"~2.28\"                                       ; \"~2.31\"",
      "\"~=2.28\"                                      ; \">=2.31\"",
      "\"2.28.0\"                                      ; \">=2.31\"",
      "\"*\"                                           ; \">=2.31\"",
      "\">=2.28,<3\"                                   ; \">=2.31\"",
      "\"^1.0 || ^2.0\"                                ; \"^2.31\"",
      "{ version = \"^2.28\", extras = [\"socks\"] }   ; { version = \"^2.31\", extras = [\"socks\"] }",
      "[{version = \"~2.27\", python = \"<3.7\"}, {version = \"^2.31\", python = \">=3.7\"}] ; " +
      "[{version = \"~2.31\", python = \"<3.7\"}, {version = \"^2.31\", python = \">=3.7\"}]"
    })
    void upgradeKeepsTheKindOfRange(String before, String after) {
        edits(upgrade(">=2.31"),
          "[tool.poetry.dependencies]\npython = \"^3.8\"\nrequests = " + before + "\n",
          "[tool.poetry.dependencies]\npython = \"^3.8\"\nrequests = " + after + "\n");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      "\"^2.31\"", "\"2.32.0\"", "\"^2.31 || ^3.0\"", "{ git = \"https://github.com/psf/requests.git\", branch = \"main\" }"
    })
    void upgradeNeverLowers(String declared) {
        leaves(upgrade("2.31"), "[tool.poetry.dependencies]\nrequests = " + declared + "\n");
    }

    @Test
    void exactVersionIsWrittenAsAsked() {
        edits(upgrade("==2.31.0"),
          "[tool.poetry.dependencies]\nrequests = \"^2.28\"\n",
          "[tool.poetry.dependencies]\nrequests = \"==2.31.0\"\n");
    }

    @Test
    void upgradeInEveryTable() {
        edits(upgrade("2.31"),
          """
            [tool.poetry.dependencies]
            python = "^3.8"
            requests = "^2.28"

            [tool.poetry.dev-dependencies]
            Requests = "^2.27"

            [tool.poetry.group."type-checks".dependencies]
            requests = {version = "*", optional = true}

            [tool.poetry.group.docs.dependencies.requests]
            version = "~2.20"
            extras = ["socks"]
            """,
          """
            [tool.poetry.dependencies]
            python = "^3.8"
            requests = "^2.31"

            [tool.poetry.dev-dependencies]
            Requests = "^2.31"

            [tool.poetry.group."type-checks".dependencies]
            requests = {version = ">=2.31", optional = true}

            [tool.poetry.group.docs.dependencies.requests]
            version = "~2.31"
            extras = ["socks"]
            """);
    }

    @Test
    void scopeNarrowsToOneGroup() {
        edits(new UpgradeDependencyVersion("requests", "2.31", "tool.poetry.group", "dev"),
          """
            [tool.poetry.dependencies]
            requests = "^2.28"

            [tool.poetry.group.dev.dependencies]
            requests = "^2.28"
            """,
          """
            [tool.poetry.dependencies]
            requests = "^2.28"

            [tool.poetry.group.dev.dependencies]
            requests = "^2.31"
            """);
    }

    @Test
    void addWritesACaretAsPoetryDoes() {
        edits(new AddDependency("tenacity", ">=8.0.0", null, null, null),
          """
            [tool.poetry.dependencies]
            python = "^3.8"
            # http
            requests = "^2.28"  # pinned by ops

            # tests
            [tool.poetry.group.dev.dependencies]
            pytest = "^8"
            """,
          """
            [tool.poetry.dependencies]
            python = "^3.8"
            # http
            requests = "^2.28"  # pinned by ops
            tenacity = "^8.0.0"

            # tests
            [tool.poetry.group.dev.dependencies]
            pytest = "^8"
            """);
    }

    @Test
    void addFollowsATableWithoutCarets() {
        edits(new AddDependency("tenacity", "8.0.0", null, null, null),
          "[tool.poetry.dependencies]\npython = \"^3.8\"\nrequests = \">=2.28\"\nclick = \">=8,<9\"\n",
          "[tool.poetry.dependencies]\npython = \"^3.8\"\nrequests = \">=2.28\"\nclick = \">=8,<9\"\ntenacity = \">=8.0.0\"\n");
        edits(new AddDependency("ruamel.yaml", null, "tool.poetry.group", "dev", null),
          "[tool.poetry.group.dev.dependencies]\n\n[tool.black]\nline-length = 100\n",
          "[tool.poetry.group.dev.dependencies]\n\"ruamel.yaml\" = \"*\"\n\n[tool.black]\nline-length = 100\n");
    }

    @Test
    void addLeavesWhatAnyTableDeclares() {
        leaves(new AddDependency("tenacity", "8.0.0", null, null, null),
          "[tool.poetry.dependencies]\npython = \"^3.8\"\n\n[tool.poetry.group.dev.dependencies]\nTenacity = \"^7\"\n");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      // [project] declares dependencies, so poetry reads its table only for more about those
      "dependencies = [\"click>=8\"] ; requests = \"^2.28\" ; dependencies = [\"click>=8\", \"tenacity>=8.0.0\"] ; requests = \"^2.28\"",
      "dependencies = []             ; python = \"^3.8\"    ; dependencies = [\"tenacity>=8.0.0\"]                 ; python = \"^3.8\"",
      // it does not, so the first requirement in [project] would make poetry ignore the table
      "dependencies = []             ; requests = \"^2.28\" ; dependencies = []             ; requests = \"^2.28\"\\ntenacity = \"^8.0.0\"",
      "dynamic = [\"dependencies\"]  ; requests = \"^2.28\" ; dynamic = [\"dependencies\"]  ; requests = \"^2.28\"\\ntenacity = \"^8.0.0\""
    })
    void addGoesWherePoetryReadsTheMainDependencies(String project, String table, String projectAfter, String tableAfter) {
        String format = "[project]\nname = \"app\"\n%s\n\n[tool.poetry.dependencies]\n%s\n";
        rewriteRun(
          spec -> spec.recipe(new AddDependency("tenacity", ">=8.0.0", null, null, null)),
          pyproject(format.formatted(project, table), format.formatted(projectAfter, tableAfter.replace("\\n", "\n")))
        );
    }

    @Test
    void removeKeepsCommentsOfOtherEntries() {
        edits(new RemoveDependency("backoff", null, null),
          """
            [tool.poetry.dependencies]
            python = "^3.8"
            requests = "^2.28"  # http
            # retries
            backoff = "^2.0"  # unmaintained
            click = "^8"

            [tool.poetry.group.dev.dependencies]
            backoff = "*"  # again

            # style
            [tool.black]
            line-length = 100
            """,
          """
            [tool.poetry.dependencies]
            python = "^3.8"
            requests = "^2.28"  # http
            # retries
            click = "^8"

            [tool.poetry.group.dev.dependencies]

            # style
            [tool.black]
            line-length = 100
            """);
    }

    @Test
    void removeEveryForm() {
        edits(new RemoveDependency("backoff", null, null),
          """
            [tool.poetry.dependencies]
            python = "^3.8"

            backoff = [{version = "^1", python = "<3.7"}, {version = "^2", python = ">=3.7"}]
            click = "^8"

            [tool.poetry.group.dev.dependencies.backoff]
            version = "^2"

            [tool.poetry.dev-dependencies]
            backoff = {path = "../backoff"}
            pytest = "^8"
            """,
          """
            [tool.poetry.dependencies]
            python = "^3.8"

            click = "^8"

            [tool.poetry.dev-dependencies]
            pytest = "^8"
            """);
    }

    @Test
    void extrasFollowTheMainDependencies() {
        String before = """
          [tool.poetry.dependencies]
          backoff = {version = "^2.0", optional = true}
          click = {version = "^8", optional = true}

          [tool.poetry.group.dev.dependencies]
          backoff = "^2.0"

          [tool.poetry.extras]
          retry = ["backoff"]
          all = ["backoff", "click"]
          """;
        edits(new RemoveDependency("backoff", null, null), before,
          """
            [tool.poetry.dependencies]
            click = {version = "^8", optional = true}

            [tool.poetry.group.dev.dependencies]

            [tool.poetry.extras]
            retry = []
            all = ["click"]
            """);
        edits(new ChangeDependency("backoff", "tenacity", ">=8"), before,
          before.replace("backoff", "tenacity").replace("^2.0", "^8"));
        edits(new RemoveDependency("backoff", "tool.poetry.group", "dev"), before,
          before.replace("backoff = \"^2.0\"\n", ""));
    }

    @Test
    void changeKeepsTheRestOfTheEntry() {
        edits(new ChangeDependency("requests", "ruamel.yaml", null),
          """
            [tool.poetry.dependencies]
            requests = { version = "^2.28", python = ">=3.9", source = "internal" }

            [tool.poetry.group.dev.dependencies.requests]
            version = "~2.20"
            """,
          """
            [tool.poetry.dependencies]
            "ruamel.yaml" = { version = "^2.28", python = ">=3.9", source = "internal" }

            [tool.poetry.group.dev.dependencies."ruamel.yaml"]
            version = "~2.20"
            """);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', nullValues = "null", value = {
      "\"^0.27\"                                          ; >=0.28 ; \"^0.28\"",
      "'~0.27'                                            ; 0.28   ; '~0.28'",
      "\"*\"                                              ; >=0.28 ; \">=0.28\"",
      "\"^0.30\"                                          ; >=0.28 ; \"^0.30\"",
      "\">=0.30,<1\"                                      ; ^0.28  ; \">=0.30,<1\"",
      "\"^0.27\"                                          ; null   ; \"^0.27\"",
      "\"^0.27\"                                          ; *      ; \"^0.27\"",
      "{version = \"^0.27\", extras = [\"http2\"]}        ; >=0.28 ; {version = \"^0.28\", extras = [\"http2\"]}",
      "{git = \"https://github.com/encode/httpx.git\"}    ; >=0.28 ; {git = \"https://github.com/encode/httpx.git\"}"
    })
    void changeToAPackageTheTableHasRaisesThatOne(String existing, @Nullable String version, String raised) {
        for (String table : new String[]{"[tool.poetry.dependencies]\n", "[tool.poetry.group.dev.dependencies]\n"}) {
            edits(new ChangeDependency("requests", "httpx", version),
              table + "requests = \"^2.28\"\nhttpx = " + existing + "\n",
              table + "httpx = " + raised + "\n");
        }
    }

    @Test
    void changeRaisesOnlyInTheTableThatHadTheOldOne() {
        edits(new ChangeDependency("requests", "httpx", ">=0.28"),
          """
            [tool.poetry.dependencies]
            httpx = "^0.26"

            [tool.poetry.group.dev.dependencies]
            requests = "^2.28"

            [tool.poetry.group.dev.dependencies.httpx]
            version = "^0.27"
            """,
          """
            [tool.poetry.dependencies]
            httpx = "^0.26"

            [tool.poetry.group.dev.dependencies]

            [tool.poetry.group.dev.dependencies.httpx]
            version = "^0.28"
            """);
    }

    @Test
    void entriesForEachPythonAreRaisedWhereTheyCoverTheOldOnes() {
        edits(new ChangeDependency("requests", "httpx", ">=0.28"),
          """
            [tool.poetry.dependencies]
            requests = {version = "^2.28", python = ">=3.9"}
            httpx = [{version = "^0.26", python = "<3.9"}, {version = "^0.30", python = ">=3.9"}]
            """,
          """
            [tool.poetry.dependencies]
            httpx = [{version = "^0.28", python = "<3.9"}, {version = "^0.30", python = ">=3.9"}]
            """);
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      "\"^2.28\"                                  ; httpx = {version = \"^0.27\", python = \">=3.9\"} ; for fewer environments",
      "\"^2.28\"                                  ; httpx = {version = \"^0.27\", platform = \"linux\"} ; for fewer environments",
      "\"^2.28\"                                  ; httpx = {version = \"^0.27\", optional = true} ; for fewer environments",
      "\"^2.28\"                                  ; httpx = [{version = \"^0.27\", python = \"<3.9\"}, {version = \"^0.28\", python = \">=3.9\"}] ; for fewer environments",
      "{version = \"^2.28\", extras = [\"socks\"]} ; httpx = \"^0.27\" ; for fewer environments or extras",
      "\"^2.28\"                                  ; httpx.version = \"^0.27\" ; dotted keys"
    })
    void changeToAnEntryThatCannotStandForBothIsDeclined(String old, String existing, String reason) {
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("requests", "httpx", ">=0.28")).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
            assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).contains(reason))),
          pyproject(PROJECT + "[tool.poetry.dependencies]\nrequests = " + old + "\n" + existing + "\n")
        );
    }

    @Test
    void changeLeavesAGitRepository() {
        leaves(new ChangeDependency("requests", "httpx", null),
          "[tool.poetry.dependencies]\nrequests = {git = \"https://github.com/psf/requests.git\"}\n");
    }

    @Test
    void pythonIsNoDependency() {
        String table = "[tool.poetry.dependencies]\npython = \"^3.8\"\n";
        leaves(new UpgradeDependencyVersion("python", "3.12", null, null), table);
        leaves(new RemoveDependency("python", null, null), table);
    }

    @Test
    void transitivePinNeedsTheLockToHoldThePackage() {
        leaves(new UpgradeTransitiveDependencyVersion("certifi", ">=2024.7.4"), "[tool.poetry.dependencies]\nrequests = \"^2.28\"\n");
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      "[tool.poetry.dependencies]\\nrequests.version = \"^2.28\"",
      "[tool.poetry.group.dev]\\ndependencies = {requests = \"^2.28\"}"
    })
    void otherWaysToWriteAnEntryAreDeclined(String table) {
        for (Recipe recipe : new Recipe[]{upgrade("2.31"), new RemoveDependency("requests", null, null), new ChangeDependency("requests", "httpx", null)}) {
            rewriteRun(
              spec -> spec.recipe(recipe).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
                assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).contains("dotted keys or an inline table"))),
              pyproject(PROJECT + table.replace("\\n", "\n") + "\n")
            );
        }
    }

    @ParameterizedTest
    @CsvSource({"^1.0, ^1.0", "~1.0, ~1.0", "1.*, 1.*", "*, *", "^1.0 || ^2.0, ^1.0 || ^2.0"})
    void constraintInPoetrysOwnSyntaxIsWrittenAsAsked(String asked, String written) {
        String before = "[tool.poetry.dependencies]\nrequests = \"^2.28\"\n";
        edits(new AddDependency("httpx", asked, null, null, null), before, before + "httpx = \"" + written + "\"\n");
        edits(new ChangeDependency("requests", "httpx", asked), before, "[tool.poetry.dependencies]\nhttpx = \"" + written + "\"\n");
    }

    @Test
    void constraintThatOnlyOneOfTwoDeclarationsCanSayChangesNeither() {
        String both = """
          [project]
          name = "myapp"
          version = "1.0.0"
          dependencies = ["requests>=2.28"]

          [tool.poetry.dependencies]
          requests = "^2.28"
          """;
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("requests", "httpx", "^1.0 || ^2.0"))
            .dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
              assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).contains("^1.0 || ^2.0"))),
          pyproject(both)
        );
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("requests", "httpx", "^2.0")),
          pyproject(both, both.replace("requests>=2.28", "httpx>=2.0,<3.0").replace("requests = \"^2.28", "httpx = \"^2.0"))
        );
    }

    @Test
    void upgradeReadsPoetrysOwnSyntax() {
        edits(upgrade("^2.31"), "[tool.poetry.dependencies]\nrequests = \"^2.28\"\n", "[tool.poetry.dependencies]\nrequests = \"^2.31\"\n");
        leaves(upgrade("^2.31"), "[tool.poetry.dependencies]\nrequests = \"^2.32\"\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {">=2.31,<3", ">=2.31, <3"})
    void boundedRangeIsWrittenAsAsked(String asked) {
        for (String declared : new String[]{"^2.28", "~2.28"}) {
            edits(upgrade(asked),
              "[tool.poetry.dependencies]\nrequests = \"" + declared + "\"\n",
              "[tool.poetry.dependencies]\nrequests = \"" + asked + "\"\n");
        }
    }

    @ParameterizedTest
    @CsvSource({"^0.52b1, ^0.55b0", "~0.52b1, ~0.55b0", "^0.60b0, ^0.60b0"})
    void upgradeOfAPrerelease(String before, String after) {
        String table = "[tool.poetry.dependencies]\nconventions = \"%s\"\n";
        Recipe recipe = new UpgradeDependencyVersion("conventions", "0.55b0", null, null);
        if (before.equals(after)) {
            leaves(recipe, table.formatted(before));
        } else {
            edits(recipe, table.formatted(before), table.formatted(after));
        }
    }

    @Test
    void singleQuotesAreKept() {
        String before = """
          [tool.poetry.dependencies]
          requests = '^2.28'
          click = { version = '^8', optional = true }

          [tool.poetry.extras]
          cli = ['click']
          """;
        edits(upgrade("2.31"), before, before.replace("2.28", "2.31"));
        edits(new ChangeDependency("click", "typer", "0.12"), before, before.replace("click", "typer").replace("^8", "^0.12"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', nullValues = "null", value = {
      "[tool.poetry.dependencies.requests]\\nversion = \"^2.28\" ; null ; null ; it writes [tool.poetry.dependencies] with a table for each package",
      "[tool.poetry.group.dev.dependencies.requests]\\nversion = \"^2.28\" ; tool.poetry.group ; dev ; it writes [tool.poetry.group.dev.dependencies] with a table for each package",
      "[tool.poetry.dependencies]\\nrequests = \"^2.28\" ; tool.poetry.group ; dev ; it declares no tool.poetry.group.dev to add to"
    })
    void addThatFindsNoTableSaysWhy(String table, String scope, String group, String reason) {
        rewriteRun(
          spec -> spec.recipe(new AddDependency("httpx", "0.28", scope, group, null))
            .dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
              assertThat(rows).singleElement().satisfies(row -> assertThat(row.getReason()).startsWith(reason))),
          pyproject(PROJECT + table.replace("\\n", "\n") + "\n")
        );
    }
}
