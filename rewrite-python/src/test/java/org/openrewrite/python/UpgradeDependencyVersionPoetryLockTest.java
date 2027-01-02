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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DataTableExecutionContextView;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryDataTableStore;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Result;
import org.openrewrite.SourceFile;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.python.internal.poetrylock.PoetryContentHash;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.toml.ChangeValue;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.Assertions.poetryLock;
import static org.openrewrite.python.Assertions.pyproject;
import static org.openrewrite.python.ChainedDependencyRecipesTest.parsed;
import static org.openrewrite.python.ChainedDependencyRecipesTest.reversed;

/**
 * End-to-end recipe test of native poetry.lock regeneration against recorded pypi.org responses
 * (fixtures under {@code /lock/poetry/}); the expected lock is byte-identical to what Poetry 2.4.1
 * wrote for the same edit.
 */
class UpgradeDependencyVersionPoetryLockTest implements RewriteTest {

    ExecutionContext ctx;
    final Map<String, String> routes = new HashMap<>();

    @BeforeEach
    void setUp() {
        routes.clear();
        routes.put("https://pypi.org/simple/six/", resource("http/six-simple-json"));
        routes.put("https://files.pythonhosted.org/packages/b7/ce/149a00dd41f10bc29e5921b496af8b574d8413afcd5e30dfa0ed46c2cc5e/six-1.17.0-py2.py3-none-any.whl.metadata",
          resource("http/six-1.17.0-py2.py3-none-any.whl.metadata"));
        HttpSender http = request -> {
            String body = routes.get(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
              new ByteArrayInputStream((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)), () -> {
            });
        };
        ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        PythonExecutionContextView.view(ctx).setPackageIndexes(List.of(
          new PythonPackageIndex("pypi", "https://pypi.org/simple", true, null, null, false)));
    }

    @Test
    @Timeout(120)
    void pinBumpRegeneratesPoetryLockByteForByte() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("six", "==1.17.0", null, null))
            .recipeQualityValidation(RecipeQualityValidation.builder().executionContextUnchanged(false).build())
            .executionContext(ctx),
          pyproject(
            resource("j-modern-upgrade/pyproject.toml.before"),
            resource("j-modern-upgrade/pyproject.toml.after"),
            s -> s.afterRecipe(doc -> {
                PythonResolutionResult marker = doc.getMarkers()
                        .findFirst(PythonResolutionResult.class).orElseThrow();
                assertThat(marker.getPackageManager())
                        .isEqualTo(PythonResolutionResult.PackageManager.Poetry);
                assertThat(marker.getResolvedDependencies())
                        .anySatisfy(d -> {
                            assertThat(PythonResolutionResult.normalizeName(d.getName())).isEqualTo("six");
                            assertThat(d.getVersion()).isEqualTo("1.17.0");
                        });
            })
          ),
          poetryLock(
            resource("j-modern-upgrade/poetry.lock.before"),
            s -> s.noTrim().after(actual -> resource("j-modern-upgrade/poetry.lock.after"))
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"poetry-1.8", "poetry-1.4"})
    void poetry1LockFollowsAnUpgradeOfItsTables(String fixture) {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("six", ">=1.17.0", null, null))
            .recipeQualityValidation(RecipeQualityValidation.builder().executionContextUnchanged(false).build())
            .executionContext(ctx),
          pyproject(
            read("/lockedits/" + fixture + "/before.toml"),
            read("/lockedits/" + fixture + "/after.toml").replace("\"^1.17.0\"", "\">=1.17.0\"")
          ),
          poetryLock(
            read("/lockedits/" + fixture + "/before.lock"),
            s -> s.noTrim().after(actual -> read("/lockedits/" + fixture + "/after.lock")
              .replaceAll("content-hash = .*", Matcher.quoteReplacement(actual.lines().filter(l -> l.startsWith("content-hash")).findFirst().orElseThrow())))
          )
        );
    }

    @ParameterizedTest
    @CsvSource({"poetry-1.8, true", "poetry-1.8, false", "poetry-1.4, true", "poetry-1.4, false"})
    void regenerateFollowsADirectEditOfAPoetryTable(String fixture, boolean manifestFirst) {
        List<SourceFile> files = List.of(
          parsed(PyProjectTomlParser.builder(), "pyproject.toml", read("/lockedits/" + fixture + "/before.toml")),
          parsed(TomlParser.builder(), "poetry.lock", read("/lockedits/" + fixture + "/before.lock")));
        List<Result> results = new CompositeRecipe(List.of(
          new ChangeValue("tool.poetry.dependencies.six", "\"^1.17.0\""),
          new RegenerateLockFiles()))
          .run(new InMemoryLargeSourceSet(manifestFirst ? files : reversed(files)), ctx, 3).getChangeset().getAllResults();
        assertThat(results).extracting(result -> result.getAfter().printAll()).containsExactlyInAnyOrder(
          read("/lockedits/" + fixture + "/after.toml"), read("/lockedits/" + fixture + "/after.lock"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
      "[project]\\nname = \"app\"\\nversion = \"1\"\\ndependencies = [\"requests>=2\"]\\n\\n[tool.poetry]\\npackage-mode = false ; true",
      "[project]\\nname = \"app\"\\nversion = \"1\"\\ndependencies = [\"requests>=2\"]\\n\\n[tool.poetry]\\npackage-mode = false ; false",
      "[tool.poetry.dependencies]\\npython = \"^3.10\"\\nrequests = \"^2\" ; true",
      "[tool.poetry.dependencies]\\npython = \"^3.10\"\\nrequests = \"^2\" ; false"
    })
    void transitivePinReportsALockThatIsNotRead(String pyproject, boolean manifestFirst) {
        List<SourceFile> files = List.of(
          parsed(PyProjectTomlParser.builder(), "pyproject.toml", pyproject.replace("\\n", "\n") + "\n"),
          parsed(TomlParser.builder(), "poetry.lock", """
            [[package]]
            name = "certifi"
            version = "2023.7.22"
            description = "Mozilla's CA Bundle."
            category = "main"
            optional = false
            python-versions = ">=3.6"

            [metadata]
            lock-version = "1.1"
            python-versions = "^3.10"
            content-hash = "0"

            [metadata.files]
            certifi = []
            """));
        InMemoryDataTableStore tables = new InMemoryDataTableStore();
        DataTableExecutionContextView.view(ctx).setDataTableStore(tables);
        List<Result> results = new UpgradeTransitiveDependencyVersion("certifi", ">=2024.7.4")
          .run(new InMemoryLargeSourceSet(manifestFirst ? files : reversed(files)), ctx, 3).getChangeset().getAllResults();
        assertThat(results).allSatisfy(result -> assertThat(result.getAfter().printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED)))
          .isEqualTo(result.getBefore().printAll()));
        assertThat(tables.getRows(PythonLockRegenerationFailures.class.getName(), null)).singleElement()
          .satisfies(row -> assertThat(((PythonLockRegenerationFailures.Row) row).getDetail()).contains("lock-version: 1.1"));
    }

    /**
     * An LST can hold nothing of a lock that its parser did not read yet, so the lock itself decides.
     */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void transitivePinOfAPackageThatTheMarkerDoesNotResolve(boolean held, boolean manifestFirst) {
        String pyproject = "[tool.poetry.dependencies]\npython = \"^3.10\"\npython-dateutil = \"^2.9\"\n";
        String lock = """
          # This file is automatically @generated by Poetry 2.4.1 and should not be changed by hand.

          [[package]]
          name = "python-dateutil"
          version = "2.9.0"
          description = "Extensions to the standard Python datetime module"
          optional = false
          python-versions = ">=3.3"
          groups = ["main"]
          files = []
          """ + (held ? """

          [package.dependencies]
          six = ">=1.5"

          [[package]]
          name = "six"
          version = "1.16.0"
          description = "Python 2 and 3 compatibility utilities"
          optional = false
          python-versions = ">=2.7, !=3.0.*, !=3.1.*, !=3.2.*"
          groups = ["main"]
          files = []
          """ : "");
        Run run = pinSix(pyproject, lock, manifestFirst);
        assertThat(run.rows).isEmpty();
        if (held) {
            assertThat(run.after).hasSize(2)
              .anySatisfy(text -> assertThat(text).contains("six = \">=1.17.0\""))
              .anySatisfy(text -> assertThat(text).contains("version = \"1.17.0\""));
        } else {
            assertThat(run.after).isEmpty();
        }
    }

    private record Run(List<String> after, List<?> rows) {
    }

    private Run pinSix(String pyproject, String packages, boolean manifestFirst) {
        SourceFile manifest = parsed(PyProjectTomlParser.builder(), "pyproject.toml", pyproject);
        List<SourceFile> files = List.of(manifest, parsed(TomlParser.builder(), "poetry.lock", packages + """

          [metadata]
          lock-version = "2.1"
          python-versions = "^3.10"
          content-hash = "%s"
          """.formatted(PoetryContentHash.hash((Toml.Document) manifest))));
        InMemoryDataTableStore tables = new InMemoryDataTableStore();
        DataTableExecutionContextView.view(ctx).setDataTableStore(tables);
        List<Result> results = new UpgradeTransitiveDependencyVersion("six", ">=1.17.0")
          .run(new InMemoryLargeSourceSet(manifestFirst ? files : reversed(files)), ctx, 3).getChangeset().getAllResults();
        return new Run(results.stream().map(result -> result.getAfter().printAll()).toList(),
          tables.getRows(PythonLockRegenerationFailures.class.getName(), null).toList());
    }

    @Test
    void transitivePinInAProjectTableNeedsNoLock() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeTransitiveDependencyVersion("certifi", ">=2024.7.4")),
          pyproject(
            "[project]\nname = \"app\"\nversion = \"1\"\ndependencies = [\"requests>=2\"]\n\n[tool.poetry]\npackage-mode = false\n",
            "[project]\nname = \"app\"\nversion = \"1\"\ndependencies = [\"requests>=2\", \"certifi>=2024.7.4\"]\n\n[tool.poetry]\npackage-mode = false\n"
          )
        );
    }

    private static String resource(String name) {
        return read("/lock/poetry/" + name);
    }

    private static String read(String name) {
        try (InputStream is = UpgradeDependencyVersionPoetryLockTest.class.getResourceAsStream(name)) {
            assertThat(is).as(name).isNotNull();
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
