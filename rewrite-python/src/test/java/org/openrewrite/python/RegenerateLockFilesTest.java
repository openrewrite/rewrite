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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.json.tree.Json;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.poetrylock.PoetryContentHash;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.toml.ChangeValue;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * Each project in both visit orders, since a manifest changed after its lock's visit is handled a cycle later.
 */
@Timeout(120)
class RegenerateLockFilesTest {

    enum Project {
        UV("pyproject.toml", "uv.lock", new RemoveDependency("click", null, null), s -> s.replaceFirst("(?m)^ *\"?click.*\n", "")),
        PIPENV("Pipfile", "Pipfile.lock", new RemoveDependency("click", null, null), s -> s.replaceFirst("(?m)^ *\"?click.*\n", "")),
        POETRY("pyproject.toml", "poetry.lock", new UpgradeDependencyVersion("six", "==1.17.0", null, null), s -> s.replace("six==1.16.0", "six==1.17.0"));

        final String manifest;
        final String lock;
        final Recipe dependencyRecipe;
        final UnaryOperator<String> sameEdit;

        Project(String manifest, String lock, Recipe dependencyRecipe, UnaryOperator<String> sameEdit) {
            this.manifest = manifest;
            this.lock = lock;
            this.dependencyRecipe = dependencyRecipe;
            this.sameEdit = sameEdit;
        }

        List<SourceFile> files(boolean lockFirst) {
            List<SourceFile> files = this == UV ? ChainedDependencyRecipesTest.uvProject() :
              this == PIPENV ? ChainedDependencyRecipesTest.pipenvProject() : ChainedDependencyRecipesTest.poetryProject();
            assertThat(files.get(0).getSourcePath()).hasToString(manifest);
            return lockFirst ? ChainedDependencyRecipesTest.reversed(files) : files;
        }
    }

    static Stream<Arguments> projects() {
        return Arrays.stream(Project.values()).flatMap(project -> Stream.of(arguments(project, true), arguments(project, false)));
    }

    final ChainedDependencyRecipesTest index = new ChainedDependencyRecipesTest();

    @BeforeEach
    void setUp() throws IOException {
        index.setUp();
    }

    @AfterEach
    void tearDown() throws IOException {
        index.tearDown();
    }

    /**
     * Rewrites one file as text, as a recipe that knows nothing of locks does.
     */
    private static Recipe rewriting(String path, UnaryOperator<String> edit) {
        return new Recipe() {
            @Override
            public String getDisplayName() {
                return "Rewrite a file";
            }

            @Override
            public String getDescription() {
                return "Rewrites a file.";
            }

            @Override
            public TreeVisitor<?, ExecutionContext> getVisitor() {
                return new TreeVisitor<>() {
                    @Override
                    public @Nullable Tree preVisit(Tree tree, ExecutionContext ctx) {
                        stopAfterPreVisit();
                        SourceFile file = (SourceFile) tree;
                        String before = file.printAll();
                        String after = file.getSourcePath().endsWith(path) ? edit.apply(before) : before;
                        return after.equals(before) ? file : file instanceof Json.Document ?
                          PyProjectHelper.reparseJson((Json.Document) file, after) : PyProjectHelper.reparseToml((Toml.Document) file, after);
                    }
                };
            }
        };
    }

    private final InMemoryDataTableStore rows = new InMemoryDataTableStore();

    private Map<String, String> run(List<SourceFile> files, Recipe... recipes) {
        DataTableExecutionContextView.view(index.ctx).setDataTableStore(rows);
        Map<String, String> after = new HashMap<>();
        for (Result result : new CompositeRecipe(List.of(recipes)).run(new InMemoryLargeSourceSet(files), index.ctx).getChangeset().getAllResults()) {
            after.put(result.getAfter().getSourcePath().toString(), result.getAfter().printAll());
        }
        return after;
    }

    private List<PythonLockRegenerationFailures.Row> failures() {
        return rows.getRows(PythonLockRegenerationFailures.class.getName(), null).map(PythonLockRegenerationFailures.Row.class::cast).toList();
    }

    @ParameterizedTest
    @MethodSource("projects")
    void lockFollowsAnEditOfItsManifest(Project project, boolean lockFirst) {
        Map<String, String> expected = run(project.files(lockFirst), project.dependencyRecipe);
        Map<String, String> after = run(project.files(lockFirst), rewriting(project.manifest, project.sameEdit), new RegenerateLockFiles());
        assertThat(after).containsKeys(project.manifest, project.lock).isEqualTo(expected);
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("projects")
    void nothingChangesWithoutAnEditOfDependencies(Project project, boolean lockFirst) {
        assertThat(run(project.files(lockFirst), new RegenerateLockFiles())).isEmpty();
        assertThat(run(project.files(lockFirst), rewriting(project.manifest, s -> "# a comment\n" + s), new RegenerateLockFiles()))
          .containsOnlyKeys(project.manifest);
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("projects")
    void lockADependencyRecipeRegeneratedIsLeftAlone(Project project, boolean lockFirst) {
        Map<String, String> expected = run(project.files(lockFirst), project.dependencyRecipe);
        assertThat(run(project.files(lockFirst), project.dependencyRecipe, new RegenerateLockFiles())).isEqualTo(expected);
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("projects")
    void lockItsOwnRecipeRewroteIsLeftAlone(Project project, boolean lockFirst) {
        Map<String, String> expected = run(project.files(lockFirst), project.dependencyRecipe);
        assertThat(run(project.files(lockFirst), rewriting(project.manifest, s -> expected.get(project.manifest)),
          rewriting(project.lock, s -> expected.get(project.lock)), new RegenerateLockFiles())).isEqualTo(expected);
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("projects")
    void manifestThatTheParserDidNotResolveIsFollowed(Project project, boolean lockFirst) {
        Map<String, String> expected = run(project.files(lockFirst), project.dependencyRecipe);
        List<SourceFile> files = new ArrayList<>();
        for (SourceFile file : project.files(lockFirst)) {
            files.add(file.withMarkers(file.getMarkers().removeByType(PythonResolutionResult.class)));
        }
        assertThat(run(files, new RegenerateLockFiles())).isEmpty();
        assertThat(run(files, rewriting(project.manifest, project.sameEdit), new RegenerateLockFiles())).isEqualTo(expected);
        assertThat(failures()).isEmpty();
    }

    /**
     * The parser resolves the pyproject.toml of such a project, and leaves its Pipfile without a marker.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void pipfileBesideAPyprojectIsFollowed(boolean lockFirst) {
        Map<String, String> expected = run(Project.PIPENV.files(lockFirst), Project.PIPENV.dependencyRecipe);
        List<SourceFile> files = new ArrayList<>();
        for (SourceFile file : Project.PIPENV.files(lockFirst)) {
            files.add(file.withMarkers(file.getMarkers().removeByType(PythonResolutionResult.class)));
        }
        files.add(PyProjectTomlParser.builder().build().parseInputs(List.of(Parser.Input.fromString(Path.of("pyproject.toml"),
          "[project]\nname = \"app\"\nversion = \"0.1.0\"\ndependencies = [\"click\", \"six\"]\n")), null, index.ctx).findFirst().orElseThrow());
        assertThat(run(files, rewriting("Pipfile", Project.PIPENV.sameEdit), new RegenerateLockFiles())).isEqualTo(expected);
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource("projects")
    void lockThatCannotFollowIsWarnedOnce(Project project, boolean lockFirst) {
        Map<String, String> after = run(project.files(lockFirst), rewriting(project.manifest, s ->
          s.replace("six==1.16.0", "six==9").replace("six>=1.16", "six>=9").replace("six = \">=1.16\"", "six = \">=9\"")), new RegenerateLockFiles());
        assertThat(after.get(project.manifest)).contains("9").doesNotContain("~~");
        assertThat(after.get(project.lock)).containsOnlyOnce("the lock still holds the previous dependencies").contains("1.16.0");
        assertThat(failures()).singleElement().satisfies(row -> {
            assertThat(row.getSourcePath()).isEqualTo(project.manifest);
            assertThat(row.getPackageName()).isEqualTo("six");
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void editOfAManifestThatCannotBeReadIsReported(boolean lockFirst) {
        List<SourceFile> files = List.of(
          ChainedDependencyRecipesTest.parsed(PyProjectTomlParser.builder(), "pyproject.toml", """
            [project]
            name = "app"
            version = "0.1.0"
            requires-python = ">=3.12"
            dependencies = ["six>=1.16"]

            [tool.pdm.dev-dependencies]
            dev = ["click>=8.0"]
            app = { path = "app" }

            [tool.pdm.scripts]
            test = "pytest"
            """),
          ChainedDependencyRecipesTest.parsed(TomlParser.builder(), "pdm.lock", """
            [metadata]
            groups = ["default", "dev"]
            strategy = ["inherit_metadata"]
            lock_version = "4.5.0"
            content_hash = "sha256:00"
            """));
        files = lockFirst ? ChainedDependencyRecipesTest.reversed(files) : files;
        assertThat(run(files, new RegenerateLockFiles())).isEmpty();
        assertThat(failures()).isEmpty();

        // pdm.lock records neither
        assertThat(run(files, rewriting("pyproject.toml", s -> s.replace("0.1.0", "0.1.1").replace("\"pytest\"", "\"pytest -q\"")),
          new RegenerateLockFiles())).containsOnlyKeys("pyproject.toml");
        assertThat(failures()).isEmpty();

        run(files, rewriting("pyproject.toml", s -> s.replace("dev = [\"click>=8.0\"]\n", "")), new RegenerateLockFiles());
        assertThat(failures()).singleElement().satisfies(row -> assertThat(row.getSourcePath()).isEqualTo("pyproject.toml"));
    }

    private static final String GROUPED = """
      [project]
      name = "chained"
      version = "0.1.0"
      requires-python = ">=3.10"
      dependencies = ["six==1.16.0"]

      [tool.poetry]
      package-mode = false
      """;

    private static List<SourceFile> groupedPoetryProject(String poetry, String group, boolean lockFirst) {
        boolean click = group.contains("click");
        String lock = """
          # This file is automatically @generated by Poetry %s and should not be changed by hand.
          %s
          [[package]]
          name = "six"
          version = "1.16.0"
          description = ""
          optional = false
          python-versions = "*"
          groups = ["main"]
          files = [
              {file = "six-1.16.0-py3-none-any.whl", hash = "sha256:%s"},
          ]

          [metadata]
          lock-version = "2.1"
          python-versions = ">=3.10"
          content-hash = "%s"
          """.formatted(poetry, !click ? "" : """

          [[package]]
          name = "click"
          version = "8.1.7"
          description = ""
          optional = false
          python-versions = "*"
          groups = ["dev"]
          files = [
              {file = "click-8.1.7-py3-none-any.whl", hash = "sha256:%s"},
          ]
          """.formatted("a".repeat(64)), "a".repeat(64),
          // Poetry before 2.3 hashes no dependency groups
          PoetryContentHash.hash((Toml.Document) ChainedDependencyRecipesTest.parsed(TomlParser.builder(), "pyproject.toml", GROUPED)));
        List<SourceFile> files = List.of(
          ChainedDependencyRecipesTest.parsed(PyProjectTomlParser.builder(), "pyproject.toml", GROUPED + "\n[dependency-groups]\ndev = " + group + "\n"),
          ChainedDependencyRecipesTest.parsed(TomlParser.builder(), "poetry.lock", lock));
        return lockFirst ? ChainedDependencyRecipesTest.reversed(files) : files;
    }

    /**
     * The content hash is the same before and after such an edit, so the lock itself doesn't look out of date.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockWhoseHashLeavesOutDependencyGroupsFollowsThem(boolean lockFirst) {
        Recipe empty = new ChangeValue("dependency-groups.dev", "[]");
        Map<String, String> after = run(groupedPoetryProject("2.2.1", "[\"click>=8\"]", lockFirst), empty, new RegenerateLockFiles());
        assertThat(after.get("poetry.lock")).contains("\"six\"").doesNotContain("\"click\"");

        after = run(groupedPoetryProject("2.2.1", "[]", lockFirst), new ChangeValue("dependency-groups.dev", "[\"click>=8\"]"), new RegenerateLockFiles());
        assertThat(after.get("poetry.lock")).contains("\"six\"", "\"click\"", "groups = [\"dev\"]");

        after = run(groupedPoetryProject("2.2.1", "[\"click>=8\"]", lockFirst), empty, new UpgradeDependencyVersion("six", "==1.17.0", null, null));
        assertThat(after.get("poetry.lock")).contains("version = \"1.17.0\"").doesNotContain("\"click\"");
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void dependencyGroupsThatPoetryDidNotLockAreRefused(boolean lockFirst) {
        Map<String, String> after = run(groupedPoetryProject("2.1.4", "[]", lockFirst),
          new ChangeValue("dependency-groups.dev", "[\"click>=8\"]"), new RegenerateLockFiles());
        assertThat(after.get("poetry.lock")).contains("~~").doesNotContain("\"click\"");
        assertThat(failures()).singleElement().satisfies(row -> assertThat(row.getDetail()).contains("[dependency-groups]"));
    }
}
