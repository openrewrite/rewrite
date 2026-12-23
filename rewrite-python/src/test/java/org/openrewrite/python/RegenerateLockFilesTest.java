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
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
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
}
