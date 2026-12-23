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
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.poetrylock.PoetryContentHash;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.Assertions.*;

/**
 * A constraint in Poetry's syntax, asked for where only PEP 508 is read.
 */
class PoetryStyleConstraintTest implements RewriteTest {

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
      "^2.0       ; >=2.0,<3.0",
      "~2.0       ; >=2.0,<2.1",
      "^0.52b1    ; >=0.52b1,<0.53",
      "2.*        ; ==2.*",
      ">=2.0 <3   ; >=2.0,<3",
      "*          ; ''"
    })
    void isTranslated(String asked, String written) {
        rewriteRun(
          spec -> spec.recipes(
            new AddDependency("httpx", asked, null, null, null),
            new ChangeDependency("requests", "niquests", asked)),
          pyproject(
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["requests>=1.0; python_version > '3.8'"]
              """,
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["niquests%1$s; python_version > '3.8'", "httpx%1$s"]
              """.formatted(written)
          ),
          requirementsTxt("requests>=1.0", "niquests%1$s\nhttpx%1$s".formatted(written))
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
      "^2.0       ; >=2.0,<3.0",
      "2.*        ; ==2.*",
      "*          ; *"
    })
    void isTranslatedInAPipfile(String asked, String written) {
        rewriteRun(
          spec -> spec.recipes(
            new AddDependency("httpx", asked, null, null, null),
            new ChangeDependency("requests", "niquests", asked)),
          pipfile(
            """
              [packages]
              requests = ">=1.0"
              """,
            """
              [packages]
              niquests = "%1$s"
              httpx = "%1$s"
              """.formatted(written)
          )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
      "^2.0       ; >=2.0,<3.0",
      "2.*        ; ==2.*"
    })
    void isTranslatedForAnUpgradeAndAPin(String asked, String written) {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("requests", asked, null, null),
            new UpgradeTransitiveDependencyVersion("certifi", asked)),
          pyproject(
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["requests>=1.0"]
              """,
            """
              [project]
              name = "myapp"
              version = "1.0.0"
              dependencies = ["requests%1$s", "certifi%1$s"]
              """.formatted(written)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"^1.0 || ^2.0", ">=2.*", "^two"})
    void isDeclinedWithARowWhenItHasNoTranslation(String asked) {
        for (Recipe recipe : new Recipe[]{
          new AddDependency("httpx", asked, null, null, null),
          new ChangeDependency("requests", "httpx", asked),
          new UpgradeTransitiveDependencyVersion("certifi", asked)}) {
            rewriteRun(
              spec -> spec.recipe(recipe).dataTable(PythonDependencyEditsDeclined.Row.class, rows ->
                assertThat(rows).hasSize(3).allSatisfy(row -> assertThat(row.getReason()).contains(asked))),
              pyproject(
                """
                  [project]
                  name = "myapp"
                  version = "1.0.0"
                  dependencies = ["requests>=1.0"]
                  """
              ),
              pipfile(
                """
                  [packages]
                  requests = ">=1.0"
                  """
              ),
              requirementsTxt("requests>=1.0")
            );
        }
        assertThat(new UpgradeDependencyVersion("requests", asked, null, null).validate().isInvalid()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"2.31", ">=2.31,<3", "==2.*", "~=2.31", "2.31,<3", ">= 2.31", "===2.31", "!=2.0", ""})
    void pep440IsWrittenAsBefore(String asked) {
        String constraint = PyProjectHelper.normalizeVersionConstraint(asked);
        assertThat(constraint).isEqualTo(asked.startsWith("2") ? ">=" + asked : asked);
    }

    @Test
    void markerAfterTheVersionIsKept() {
        assertThat(PyProjectHelper.normalizeVersionConstraint("2.31; python_version < \"3.9\""))
          .isEqualTo(">=2.31; python_version < \"3.9\"");
    }

    /**
     * The lock used to get the hash of a requirement that Poetry can't read, and not the package.
     */
    @ParameterizedTest
    @CsvSource(delimiter = ';', value = {
      "^2.0         ; >=2.0,<3.0",
      "2.*          ; ==2.*",
      "^1.0 || ^2.0 ;"
    })
    void poetryLockGetsThePackageOrStaysAsItIs(String asked, @Nullable String written) {
        String pyproject = """
          [project]
          name = "myapp"
          version = "1.0.0"
          requires-python = ">=3.9"
          dependencies = ["six==1.16.0"]

          [build-system]
          requires = ["poetry-core>=2.0"]
          build-backend = "poetry.core.masonry.api"
          """;
        String lock = """
          # This file is automatically @generated by Poetry 2.1.3 and should not be changed by hand.

          [[package]]
          name = "six"
          version = "1.16.0"
          description = "Python 2 and 3 compatibility utilities"
          optional = false
          python-versions = ">=3.7"
          groups = ["main"]
          files = [
              {file = "six-1.16.0-py3-none-any.whl", hash = "sha256:8abb2f1d86890a2dfb989f9a77cfcfd3e47c2a354b01111771326f8aa26e0254"},
          ]

          [metadata]
          lock-version = "2.1"
          python-versions = ">=3.9"
          content-hash = "%s"
          """.formatted(contentHash(pyproject));
        Map<String, String> responses = new HashMap<>();
        List<String> files = new ArrayList<>();
        for (String version : List.of("1.1.1", "2.0.0", "3.0.0")) {
            String wheel = "iniconfig-" + version + "-py3-none-any.whl";
            files.add("""
              {"filename": "%1$s", "url": "https://files.example/%1$s", "hashes": {"sha256": "%2$064d"}, "requires-python": ">=3.7", "core-metadata": true, "yanked": false}
              """.formatted(wheel, 1));
            responses.put("https://files.example/" + wheel + ".metadata",
              "Metadata-Version: 2.1\nName: iniconfig\nVersion: " + version + "\nSummary: A package\n");
        }
        responses.put("https://pypi.org/simple/iniconfig/",
          "{\"meta\": {\"api-version\": \"1.0\"}, \"name\": \"iniconfig\", \"files\": [" + String.join(",", files) + "]}");
        ExecutionContext ctx = new InMemoryExecutionContext();
        HttpSenderExecutionContextView.view(ctx).setHttpSender(request -> {
            String body = responses.get(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
              new ByteArrayInputStream((body == null ? "" : body).getBytes(UTF_8)), () -> {
            });
        });
        PythonExecutionContextView.view(ctx).setPackageIndexes(List.of(
          new PythonPackageIndex("pypi", "https://pypi.org/simple", true, null, null, false)));
        rewriteRun(
          spec -> {
              spec.executionContext(ctx).recipe(new AddDependency("iniconfig", asked, null, null, null))
                .recipeQualityValidation(RecipeQualityValidation.builder().executionContextUnchanged(false).build());
              if (written == null) {
                  spec.dataTable(PythonDependencyEditsDeclined.Row.class, rows -> assertThat(rows).hasSize(1));
              }
          },
          written == null ? pyproject(pyproject) :
            pyproject(pyproject, pyproject.replace("six==1.16.0\"]", "six==1.16.0\", \"iniconfig" + written + "\"]")),
          written == null ? poetryLock(lock) :
            poetryLock(lock, s -> s.noTrim().after(actual -> {
                assertThat(actual).contains("name = \"iniconfig\"\nversion = \"2.0.0\"").doesNotContain(contentHash(pyproject));
                return actual;
            }))
        );
    }

    private static String contentHash(String pyproject) {
        return PoetryContentHash.hash((Toml.Document) new TomlParser().parse(pyproject).findFirst().orElseThrow());
    }
}
