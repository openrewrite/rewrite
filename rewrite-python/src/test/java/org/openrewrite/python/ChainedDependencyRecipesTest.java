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

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DataTable;
import org.openrewrite.DataTableExecutionContextView;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryDataTableStore;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.Result;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.config.Environment;
import org.openrewrite.config.YamlResourceLoader;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.json.JsonParser;
import org.openrewrite.python.internal.pipfilelock.PipfileLockHash;
import org.openrewrite.python.internal.poetrylock.PoetryContentHash;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.python.tree.Py;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.toml.ChangeValue;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.json.Assertions.json;
import static org.openrewrite.python.Assertions.*;

/**
 * Two dependency recipes chained on one project, each of which succeeds alone. The second starts from the manifest
 * and the lock as the first leaves them, whichever of the two files is visited first. A manifest visited before its
 * lock is edited in the second cycle, once the lock's visit has shown that the edit can be locked.
 */
class ChainedDependencyRecipesTest implements RewriteTest {

    MockWebServer server;
    ExecutionContext ctx;
    final Map<String, MockResponse> routes = new HashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                MockResponse response = routes.get(request.getPath());
                return response != null ? response : new MockResponse().setResponseCode(404);
            }
        });
        server.start();
        ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        PythonExecutionContextView.view(ctx).setPackageIndexes(List.of(
          new PythonPackageIndex("pypi", server.url("/simple").toString(), true, null, null, false)));
        serve("click", "8.1.7", "8.1.8");
        serve("six", "1.16.0", "1.17.0");
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
        routes.clear();
    }

    private void serve(String name, String... versions) {
        StringJoiner files = new StringJoiner(", ");
        for (String version : versions) {
            String wheel = name + "-" + version + "-py3-none-any.whl";
            files.add(("{\"filename\": \"%s\", \"url\": \"/packages/%s\", \"hashes\": {\"sha256\": \"%s\"}, " +
                       "\"core-metadata\": true}").formatted(wheel, wheel, "a".repeat(64)));
            routes.put("/packages/" + wheel + ".metadata", new MockResponse().setBody("""
              Metadata-Version: 2.1
              Name: %s
              Version: %s
              """.formatted(name, version)));
        }
        routes.put("/simple/" + name + "/", new MockResponse()
          .setHeader("Content-Type", "application/vnd.pypi.simple.v1+json")
          .setBody("{\"files\": [" + files + "]}"));
    }

    /**
     * The files' text after the recipes, which visit them in this order. The order of a {@code rewriteRun} isn't fixed.
     */
    Map<String, String> chained(List<SourceFile> inOrder, Recipe first, Recipe second) {
        InMemoryDataTableStore rows = new InMemoryDataTableStore();
        DataTableExecutionContextView.view(ctx).setDataTableStore(rows);
        List<Result> results = new CompositeRecipe(List.of(first, second))
          .run(new InMemoryLargeSourceSet(inOrder), ctx).getChangeset().getAllResults();
        assertThat(rows.getDataTables()).extracting(DataTable::getName)
          .doesNotContain(PythonLockRegenerationFailures.class.getName());
        Map<String, String> after = new HashMap<>();
        for (Result result : results) {
            after.put(result.getAfter().getSourcePath().toString(), result.getAfter().printAll());
        }
        assertThat(after).as("the manifest and its lock").hasSize(2);
        return after;
    }

    static SourceFile parsed(Parser.Builder parser, String path, String text) {
        return parser.build().parseInputs(List.of(Parser.Input.fromString(Path.of(path), text)), null,
          new InMemoryExecutionContext()).findFirst().orElseThrow();
    }

    static List<SourceFile> reversed(List<SourceFile> files) {
        return List.of(files.get(1), files.get(0));
    }

    private void needingASecondCycle(RecipeSpec spec) {
        spec.recipeQualityValidation(RecipeQualityValidation.builder().executionContextUnchanged(false).build());
    }

    private static Toml.Document toml(String text) {
        return (Toml.Document) new TomlParser().parse(new InMemoryExecutionContext(), text)
          .findFirst().orElseThrow();
    }

    // Pipenv: each removal alone edits the Pipfile and its lock.

    private static final String PIPFILE = """
      [packages]
      click = ">=8.0"
      six = ">=1.16"
      """;

    @Test
    @Timeout(120)
    void pipenvEachRemovalAloneSucceeds() {
        rewriteRun(
          spec -> needingASecondCycle(spec.recipe(new RemoveDependency("click", null, null)).executionContext(ctx)),
          pipfile(PIPFILE, s -> s.after(actual -> {
              assertThat(actual).doesNotContain("click").contains("six");
              return actual;
          })),
          json(pipfileLockText(), s -> s.path("Pipfile.lock").noTrim().after(actual -> {
              assertThat(actual).doesNotContain("\"click\"").contains("\"six\"");
              return actual;
          }))
        );
    }

    private static String pipfileLockText() {
        Map<String, Object> pypi = new LinkedHashMap<>();
        pypi.put("name", "pypi");
        pypi.put("url", "https://pypi.org/simple");
        pypi.put("verify_ssl", true);
        String hash = PipfileLockHash.hash(toml(PIPFILE), List.of(pypi), PipfileLockHash.HashVariant.LEGACY);
        return """
          {
              "_meta": {
                  "hash": {
                      "sha256": "%s"
                  },
                  "pipfile-spec": 6,
                  "requires": {},
                  "sources": [
                      {
                          "name": "pypi",
                          "url": "https://pypi.org/simple",
                          "verify_ssl": true
                      }
                  ]
              },
              "default": {
                  "click": {
                      "hashes": [
                          "sha256:%s"
                      ],
                      "index": "pypi",
                      "version": "==8.1.7"
                  },
                  "six": {
                      "hashes": [
                          "sha256:%s"
                      ],
                      "index": "pypi",
                      "version": "==1.16.0"
                  }
              },
              "develop": {}
          }
          """.formatted(hash, "a".repeat(64), "a".repeat(64));
    }

    // uv: removal needs no index; the engine diffs the edited manifest against the lock's requires-dist.

    private static final String UV_PYPROJECT = """
      [project]
      name = "chained"
      version = "0.1.0"
      requires-python = ">=3.12"
      dependencies = [
          "click>=8.0",
          "six>=1.16",
      ]

      [tool.uv]
      """;

    private static final String UV_LOCK = """
      version = 1
      revision = 3
      requires-python = ">=3.12"

      [[package]]
      name = "chained"
      version = "0.1.0"
      source = { virtual = "." }
      dependencies = [
          { name = "click" },
          { name = "six" },
      ]

      [package.metadata]
      requires-dist = [
          { name = "click", specifier = ">=8.0" },
          { name = "six", specifier = ">=1.16" },
      ]

      [[package]]
      name = "click"
      version = "8.1.7"
      source = { registry = "https://pypi.org/simple" }
      wheels = [
          { url = "https://files.pythonhosted.org/packages/click-8.1.7-py3-none-any.whl", hash = "sha256:%1$s" },
      ]

      [[package]]
      name = "six"
      version = "1.16.0"
      source = { registry = "https://pypi.org/simple" }
      wheels = [
          { url = "https://files.pythonhosted.org/packages/six-1.16.0-py3-none-any.whl", hash = "sha256:%1$s" },
      ]
      """.formatted("a".repeat(64));

    @Test
    @Timeout(120)
    void uvEachRemovalAloneSucceeds() {
        rewriteRun(
          spec -> needingASecondCycle(spec.recipe(new RemoveDependency("click", null, null)).executionContext(ctx)),
          pyproject(UV_PYPROJECT, s -> s.after(actual -> {
              assertThat(actual).doesNotContain("click").contains("six");
              return actual;
          })),
          uvLock(UV_LOCK, s -> s.noTrim().after(actual -> {
              assertThat(actual).doesNotContain("\"click\"").contains("\"six\"");
              return actual;
          }))
        );
    }

    // Poetry: removal is not supported, so the chain bumps two leaves.

    private static final String POETRY_PYPROJECT = """
      [project]
      name = "chained"
      version = "0.1.0"
      requires-python = ">=3.10"
      dependencies = ["click==8.1.7", "six==1.16.0"]

      [tool.poetry]
      package-mode = false
      """;

    @Test
    @Timeout(120)
    void poetryEachUpgradeAloneSucceeds() {
        rewriteRun(
          spec -> needingASecondCycle(spec.recipe(new UpgradeDependencyVersion("click", "==8.1.8", null, null)).executionContext(ctx)),
          pyproject(POETRY_PYPROJECT, s -> s.after(actual -> {
              assertThat(actual).contains("click==8.1.8").contains("six==1.16.0");
              return actual;
          })),
          poetryLock(poetryLockText(), s -> s.noTrim().after(actual -> {
              assertThat(actual).contains("version = \"8.1.8\"").contains("version = \"1.16.0\"");
              return actual;
          }))
        );
    }

    private static String poetryLockText() {
        return """
          # This file is automatically @generated by Poetry 2.4.1 and should not be changed by hand.

          [[package]]
          name = "click"
          version = "8.1.7"
          description = ""
          optional = false
          python-versions = "*"
          groups = ["main"]
          files = [
              {file = "click-8.1.7-py3-none-any.whl", hash = "sha256:%1$s"},
          ]

          [[package]]
          name = "six"
          version = "1.16.0"
          description = ""
          optional = false
          python-versions = "*"
          groups = ["main"]
          files = [
              {file = "six-1.16.0-py3-none-any.whl", hash = "sha256:%1$s"},
          ]

          [metadata]
          lock-version = "2.1"
          python-versions = ">=3.10"
          content-hash = "%2$s"
          """.formatted("a".repeat(64), PoetryContentHash.hash(toml(POETRY_PYPROJECT)));
    }

    private void pipenvChain(List<SourceFile> inOrder) {
        Map<String, String> after = chained(inOrder, new RemoveDependency("click", null, null), new RemoveDependency("six", null, null));
        assertThat(after.get("Pipfile")).doesNotContain("click", "six");
        assertThat(after.get("Pipfile.lock")).doesNotContain("\"click\"", "\"six\"");
    }

    static List<SourceFile> pipenvProject() {
        return List.of(
          parsed(PipfileParser.builder(), "Pipfile", PIPFILE),
          parsed(JsonParser.builder(), "Pipfile.lock", pipfileLockText()));
    }

    @Test
    @Timeout(120)
    void pipenvManifestVisitedBeforeLock() {
        pipenvChain(pipenvProject());
    }

    @Test
    @Timeout(120)
    void pipenvLockVisitedBeforeManifest() {
        pipenvChain(reversed(pipenvProject()));
    }

    /**
     * A migration rewrites the import that {@code onlyIfUsing} asks about in the cycle that defers the dependency edit.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @Timeout(120)
    void dependencyIsAddedWhenTheImportThatAskedForItIsGoneByTheNextCycle(boolean manifestFirst) {
        serve("tomli", "2.0.1");
        List<SourceFile> project = manifestFirst ? pipenvProject() : reversed(pipenvProject());
        List<SourceFile> files = new ArrayList<>(project);
        files.add(parsed(PythonParser.builder(), "app.py", "import six\n"));
        InMemoryDataTableStore rows = new InMemoryDataTableStore();
        DataTableExecutionContextView.view(ctx).setDataTableStore(rows);

        List<Result> results = new CompositeRecipe(List.of(
          RewriteTest.toRecipe(() -> new PythonIsoVisitor<>() {
              @Override
              public Py.CompilationUnit visitCompilationUnit(Py.CompilationUnit cu, ExecutionContext ctx) {
                  return cu.getStatements().isEmpty() ? cu : cu.withStatements(List.of());
              }
          }),
          new AddDependency("tomli", ">=2.0", null, null, "six"),
          new RemoveDependency("six", null, null)))
          .run(new InMemoryLargeSourceSet(files), ctx).getChangeset().getAllResults();

        Map<String, String> after = new HashMap<>();
        for (Result result : results) {
            after.put(result.getAfter().getSourcePath().toString(), result.getAfter().printAll());
        }
        assertThat(after.get("Pipfile")).contains("tomli").doesNotContain("six");
        assertThat(after.get("Pipfile.lock")).contains("\"tomli\"").doesNotContain("\"six\"");
    }

    private void uvChain(List<SourceFile> inOrder) {
        Map<String, String> after = chained(inOrder, new RemoveDependency("click", null, null), new RemoveDependency("six", null, null));
        assertThat(after.get("pyproject.toml")).doesNotContain("click", "six");
        assertThat(after.get("uv.lock")).doesNotContain("\"click\"", "\"six\"");
    }

    static List<SourceFile> uvProject() {
        return List.of(
          parsed(PyProjectTomlParser.builder(), "pyproject.toml", UV_PYPROJECT),
          parsed(TomlParser.builder(), "uv.lock", UV_LOCK));
    }

    @Test
    @Timeout(120)
    void uvManifestVisitedBeforeLock() {
        uvChain(uvProject());
    }

    @Test
    @Timeout(120)
    void uvLockVisitedBeforeManifest() {
        uvChain(reversed(uvProject()));
    }

    /**
     * Nothing in this manifest names uv: the parser knows it from the uv.lock beside it.
     */
    private static List<SourceFile> uvProjectWithoutToolTable() {
        SourceFile manifest = parsed(PyProjectTomlParser.builder(), "pyproject.toml", UV_PYPROJECT.replace("[tool.uv]\n", ""));
        PythonResolutionResult marker = manifest.getMarkers().findFirst(PythonResolutionResult.class).orElseThrow();
        return List.of(
          manifest.withMarkers(manifest.getMarkers().setByType(marker.withPackageManager(PackageManager.Uv))),
          parsed(TomlParser.builder(), "uv.lock", UV_LOCK));
    }

    @Test
    @Timeout(120)
    void uvWithoutToolTableManifestVisitedBeforeLock() {
        uvChain(uvProjectWithoutToolTable());
    }

    @Test
    @Timeout(120)
    void uvWithoutToolTableLockVisitedBeforeManifest() {
        uvChain(reversed(uvProjectWithoutToolTable()));
    }

    private void poetryChain(List<SourceFile> inOrder) {
        Map<String, String> after = chained(inOrder, new UpgradeDependencyVersion("click", "==8.1.8", null, null), new UpgradeDependencyVersion("six", "==1.17.0", null, null));
        assertThat(after.get("pyproject.toml")).contains("click==8.1.8", "six==1.17.0");
        assertThat(after.get("poetry.lock")).contains("version = \"8.1.8\"", "version = \"1.17.0\"");
    }

    static List<SourceFile> poetryProject() {
        return List.of(
          parsed(PyProjectTomlParser.builder(), "pyproject.toml", POETRY_PYPROJECT),
          parsed(TomlParser.builder(), "poetry.lock", poetryLockText()));
    }

    @Test
    @Timeout(120)
    void poetryManifestVisitedBeforeLock() {
        poetryChain(poetryProject());
    }

    @Test
    @Timeout(120)
    void poetryLockVisitedBeforeManifest() {
        poetryChain(reversed(poetryProject()));
    }

    @Test
    @Timeout(120)
    void failedEditIsReportedOnceWhenALaterRecipeSucceeds() {
        for (List<SourceFile> inOrder : List.of(poetryProject(), reversed(poetryProject()))) {
            InMemoryDataTableStore rows = new InMemoryDataTableStore();
            DataTableExecutionContextView.view(ctx).setDataTableStore(rows);
            new CompositeRecipe(List.of(new ChangeDependency("click", "no-such-package", ">=1"), new UpgradeDependencyVersion("six", "==1.17.0", null, null)))
              .run(new InMemoryLargeSourceSet(inOrder), ctx, 3);
            assertThat(rows.getRows(PythonLockRegenerationFailures.class.getName(), null)
              .map(PythonLockRegenerationFailures.Row.class::cast))
              .singleElement().satisfies(row -> {
                  assertThat(row.getPackageName()).isEqualTo("no-such-package");
                  assertThat(row.getKind()).isEqualTo("PM_REJECTS");
              });
        }
    }

    /**
     * The lock is written for the manifest as the dependency recipe leaves it, before the later recipe changes that.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockFollowsARecipeThatChangesTheManifestAfterADependencyRecipe(boolean manifestFirst) {
        for (boolean uv : new boolean[]{true, false}) {
            List<SourceFile> files = uv ? uvProject() : poetryProject();
            files = manifestFirst ? files : reversed(files);
            String six = uv ? "six>=1.16" : "six==1.16.0";
            String click = uv ? "click>=8.0" : "click==8.1.7";
            String upgraded = uv ? ">=1.17" : "==1.17.0";
            Recipe upgrade = new UpgradeDependencyVersion("six", upgraded, null, null);
            Map<String, String> after = afterRunOf(files, upgrade, new ChangeValue("project.dependencies", "[\"" + click + "\", \"" + six + "\"]"));
            assertThat(after.getOrDefault("pyproject.toml", six)).contains(six);
            assertInStep(files, after, six);

            after = afterRunOf(files, upgrade, new ChangeValue("project.dependencies", "[\"six" + upgraded + "\"]"));
            assertInStep(files, after, "six" + upgraded);
            assertThat(after.get(files.get(manifestFirst ? 1 : 0).getSourcePath().toString()))
              .contains("version = \"1.17.0\"").doesNotContain("\"click\"");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void editThatTheLockDoesNotRecordIsMadeOnce(boolean manifestFirst) {
        List<SourceFile> files = List.of(parsed(PyProjectTomlParser.builder(), "pyproject.toml",
          UV_PYPROJECT + "\n[build-system]\nrequires = [\"wheel>=0.40\"]\n"), uvProject().get(1));
        Map<String, String> after = afterRunOf(manifestFirst ? files : reversed(files),
          new UpgradeDependencyVersion("six", ">=1.17", null, null), new UpgradeDependencyVersion("wheel", ">=0.43", null, null));
        assertThat(after.get("pyproject.toml")).contains("wheel>=0.43", "six>=1.17");
        assertInStep(files, after, "six>=1.17");
    }

    /**
     * The earlier recipe undoes the edit in every cycle, and the dependency recipe makes it again.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void runSettlesWhenAnEarlierRecipeSetsTheManifestEveryCycle(boolean manifestFirst) {
        for (boolean uv : new boolean[]{true, false}) {
            List<SourceFile> files = uv ? uvProject() : poetryProject();
            files = manifestFirst ? files : reversed(files);
            Recipe original = new ChangeValue("project.dependencies", uv ? "[\"click>=8.0\", \"six>=1.16\"]" : "[\"click==8.1.7\", \"six==1.16.0\"]");
            Recipe upgrade = new UpgradeDependencyVersion("six", uv ? ">=1.17" : "==1.17.0", null, null);
            Recipe remove = new RemoveDependency("click", null, null);
            for (List<Recipe> recipes : List.of(List.of(original, upgrade), List.of(original, remove), List.of(original, upgrade, remove))) {
                CycleCounter counter = new CycleCounter();
                List<Recipe> counted = new ArrayList<>(recipes);
                counted.add(counter);
                Map<String, String> after = afterRunOf(files, 10, counted.toArray(new Recipe[0]));
                assertThat(failures()).isEmpty();
                assertThat(counter.cycles).isLessThanOrEqualTo(3);
                assertInStep(files, after, !recipes.contains(upgrade) ? "six>=1.16" : "six>=1.17");
            }
        }
    }

    /**
     * {@link ChangeValue} leaves the marker without the added dependency. Another recipe's change brings the third cycle.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void dependencyIsAddedOnceWhenALaterRecipeKeepsIt(boolean manifestFirst) {
        serve("tomli", "2.0.1");
        List<SourceFile> files = new ArrayList<>(manifestFirst ? uvProject() : reversed(uvProject()));
        files.add(0, parsed(PythonParser.builder(), "app.py", "import six\n"));
        Map<String, String> after = afterRunOf(files,
          new AddDependency("tomli", ">=2.0", null, null, null),
          new ChangeValue("project.dependencies", "[\"six>=1.16\", \"tomli>=2.0\"]"),
          RewriteTest.toRecipe(() -> new PythonIsoVisitor<>() {
              @Override
              public Py.CompilationUnit visitCompilationUnit(Py.CompilationUnit cu, ExecutionContext ctx) {
                  return ctx.getCycle() == 2 ? cu.withStatements(List.of()) : cu;
              }
          }));
        assertThat(after.get("pyproject.toml")).containsOnlyOnce("tomli").doesNotContain("click");
        assertThat(after.get("uv.lock")).contains("{ name = \"tomli\", specifier = \">=2.0\" }").doesNotContain("\"click\"");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void noCycleIsSpentToCheckAManifestThatNoOtherRecipeChanged(boolean manifestFirst) {
        List<SourceFile> files = new ArrayList<>(manifestFirst ? uvProject() : reversed(uvProject()));
        files.add(parsed(PythonParser.builder(), "app.py", "import six\n"));
        Recipe upgrade = new UpgradeDependencyVersion("six", ">=1.17", null, null);
        Recipe emptyModules = RewriteTest.toRecipe(() -> new PythonIsoVisitor<>() {
            @Override
            public Py.CompilationUnit visitCompilationUnit(Py.CompilationUnit cu, ExecutionContext ctx) {
                return cu.withStatements(List.of());
            }
        });
        CycleCounter counter = new CycleCounter();
        assertInStep(files, afterRunOf(files, upgrade, emptyModules, counter), "six>=1.17");
        assertThat(counter.cycles).isEqualTo(manifestFirst ? 2 : 1);

        // and one that a later recipe did change is still followed, whatever is visited next
        assertInStep(files, afterRunOf(files, upgrade, new ChangeValue("project.dependencies", "[\"click>=8.0\", \"six>=1.16\"]")), "six>=1.16");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockLeftBehindWhenCyclesRunOutIsReported(boolean manifestFirst) {
        for (boolean uv : new boolean[]{true, false}) {
            List<SourceFile> files = uv ? uvProject() : poetryProject();
            files = manifestFirst ? files : reversed(files);
            Recipe upgrade = new UpgradeDependencyVersion("six", uv ? ">=1.17" : "==1.17.0", null, null);
            Recipe undo = new ChangeValue("project.dependencies", uv ? "[\"click>=8.0\", \"six>=1.16\"]" : "[\"click==8.1.7\", \"six==1.16.0\"]");
            int tooFew = manifestFirst ? 2 : 1;

            afterRunOf(files, tooFew, upgrade, undo);
            assertThat(failures()).singleElement().satisfies(row -> {
                assertThat(row.getSourcePath()).isEqualTo("pyproject.toml");
                assertThat(row.getDetail()).contains("needs another recipe cycle");
            });

            afterRunOf(files, tooFew, upgrade);
            assertThat(failures()).isEmpty();
        }
    }

    /**
     * The recipe runs {@link UpgradeDependencyVersion}, and then undoes its edit in the same visit of the manifest.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockFollowsARecipeThatRunsADependencyRecipeAndThenEditsTheManifest(boolean manifestFirst) {
        List<SourceFile> files = manifestFirst ? uvProject() : reversed(uvProject());
        Map<String, String> after = afterRunOf(files, new UpgradeSixAndSetItBack());
        assertInStep(files, after, "six>=1.16");
    }

    /**
     * A recipe in a precondition is still the only one that changes files, so no lock is behind when cycles run out.
     */
    @Test
    void preconditionedDependencyRecipeIsNotAnotherRecipe() {
        Recipe preconditioned = Environment.builder().scanRuntimeClasspath("org.openrewrite.python")
          .load(new YamlResourceLoader(new ByteArrayInputStream("""
            type: specs.openrewrite.org/v1beta/recipe
            name: test.UpgradeSix
            displayName: Upgrade six
            description: Upgrade six.
            preconditions:
              - org.openrewrite.FindSourceFiles:
                  filePattern: "**/{pyproject.toml,uv.lock}"
            recipeList:
              - org.openrewrite.python.UpgradeDependencyVersion:
                  packageName: six
                  newVersion: ">=1.17"
            """.getBytes(StandardCharsets.UTF_8)), URI.create("rewrite.yml"), new Properties()))
          .build().activateRecipes("test.UpgradeSix");
        for (int maxCycles : new int[]{2, 3}) {
            Map<String, String> after = afterRunOf(uvProject(), maxCycles, preconditioned);
            assertThat(failures()).isEmpty();
            assertInStep(uvProject(), after, "six>=1.17");
        }
    }

    static final class UpgradeSixAndSetItBack extends ScanningRecipe<Object> {
        // a run asks for the scanner and the visitor of one instance
        private final transient ScanningRecipe<Object> upgrade = upgradeSix();

        @SuppressWarnings("unchecked")
        private static ScanningRecipe<Object> upgradeSix() {
            return (ScanningRecipe<Object>) (ScanningRecipe<?>) new UpgradeDependencyVersion("six", ">=1.17", null, null);
        }

        @Override
        public String getDisplayName() {
            return "Upgrade six and set it back";
        }

        @Override
        public String getDescription() {
            return "Upgrades six and sets it back.";
        }

        @Override
        public boolean causesAnotherCycle() {
            return upgrade.causesAnotherCycle();
        }

        @Override
        public void onComplete(ExecutionContext ctx) {
            upgrade.onComplete(ctx);
        }

        @Override
        public Object getInitialValue(ExecutionContext ctx) {
            return upgrade.getInitialValue(ctx);
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(Object acc) {
            return upgrade.getScanner(acc);
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(Object acc) {
            TreeVisitor<?, ExecutionContext> upgraded = upgrade.getVisitor(acc);
            TreeVisitor<?, ExecutionContext> setBack = new ChangeValue("project.dependencies", "[\"click>=8.0\", \"six>=1.16\"]").getVisitor();
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    return setBack.visit(upgraded.visit(tree, ctx), ctx);
                }
            };
        }
    }

    static final class CycleCounter extends Recipe {
        transient int cycles;

        @Override
        public String getDisplayName() {
            return "Count cycles";
        }

        @Override
        public String getDescription() {
            return "Counts the cycles of a run.";
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<>() {
                @Override
                public Tree preVisit(Tree tree, ExecutionContext ctx) {
                    stopAfterPreVisit();
                    cycles = Math.max(cycles, ctx.getCycle());
                    return tree;
                }
            };
        }
    }

    private Map<String, String> afterRunOf(List<SourceFile> inOrder, Recipe... recipes) {
        Map<String, String> after = afterRunOf(inOrder, 3, recipes);
        assertThat(failures()).isEmpty();
        return after;
    }

    private List<PythonLockRegenerationFailures.Row> failures() {
        return DataTableExecutionContextView.view(ctx).getDataTableStore().getRows(PythonLockRegenerationFailures.class.getName(), null)
          .map(PythonLockRegenerationFailures.Row.class::cast).toList();
    }

    private Map<String, String> afterRunOf(List<SourceFile> inOrder, int maxCycles, Recipe... recipes) {
        InMemoryDataTableStore rows = new InMemoryDataTableStore();
        DataTableExecutionContextView.view(ctx).setDataTableStore(rows);
        Map<String, String> after = new HashMap<>();
        for (Result result : new CompositeRecipe(List.of(recipes)).run(new InMemoryLargeSourceSet(inOrder), ctx, maxCycles).getChangeset().getAllResults()) {
            after.put(result.getAfter().getSourcePath().toString(), result.getAfter().printAll());
        }
        return after;
    }

    /**
     * What the lock records of the manifest: the requirement for uv, and a hash of all of them for Poetry.
     */
    private static void assertInStep(List<SourceFile> files, Map<String, String> after, String requirement) {
        for (SourceFile file : files) {
            String path = file.getSourcePath().toString();
            String text = after.getOrDefault(path, file.printAll());
            if (path.equals("uv.lock")) {
                assertThat(text).contains("{ name = \"six\", specifier = \"" + requirement.substring(3) + "\" }");
            } else if (path.equals("poetry.lock")) {
                String manifest = after.getOrDefault("pyproject.toml", POETRY_PYPROJECT);
                assertThat(text).contains("content-hash = \"" + PoetryContentHash.hash(toml(manifest)) + "\"");
            }
        }
    }
}
