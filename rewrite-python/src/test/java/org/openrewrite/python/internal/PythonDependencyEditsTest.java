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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.marker.Markup;
import org.openrewrite.python.PipfileParser;
import org.openrewrite.python.PyProjectTomlParser;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.text.PlainText;
import org.openrewrite.text.PlainTextParser;
import org.openrewrite.toml.ChangeValue;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.singleton;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Removing a dependency from a uv project needs no package index, so these tests make that edit.
 */
class PythonDependencyEditsTest {

    private static final String PYPROJECT = """
      [project]
      name = "app"
      version = "0.1.0"
      requires-python = ">=3.12"
      dependencies = [
          "click>=8.0",
          "six>=1.16",
      ]

      [tool.uv]
      """;

    private static final String LOCK = """
      version = 1
      revision = 3
      requires-python = ">=3.12"

      [[package]]
      name = "app"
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

    private InMemoryDataTableStore rows = new InMemoryDataTableStore();
    private final ExecutionContext ctx = new InMemoryExecutionContext(t -> {
        throw new AssertionError(t);
    });

    @Test
    void manifestVisitedFirstIsWrittenWithItsLockInTheNextCycle() {
        assertThat(run(1, pyproject(PYPROJECT), lock(LOCK), new Remove("six"))).isEmpty();
        assertThat(failures()).singleElement().satisfies(row -> {
            assertThat(row.getKind()).isEqualTo("CANNOT_KNOW");
            assertThat(row.getDetail()).contains("another recipe cycle");
        });

        Map<String, SourceFile> after = run(3, pyproject(PYPROJECT), lock(LOCK), new Remove("six"));
        assertThat(after.get("pyproject.toml").printAll()).contains("click").doesNotContain("six");
        assertThat(after.get("uv.lock").printAll()).contains("\"click\"").doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @Test
    void lockVisitedFirstIsWrittenInOneCycle() {
        Map<String, SourceFile> after = run(1, lock(LOCK), pyproject(PYPROJECT), new Remove("six"));
        assertThat(after.get("pyproject.toml").printAll()).doesNotContain("six");
        assertThat(after.get("uv.lock").printAll()).doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @Test
    void runDoesNotSeeWhatAnEarlierRunWithTheSameContextDid() {
        run(1, lock(LOCK), pyproject(PYPROJECT), new Remove("six"));
        // another project, whose files have the same paths
        Map<String, SourceFile> after = run(1, lock(LOCK), pyproject(PYPROJECT), new Remove("six"));
        assertThat(after).containsOnlyKeys("pyproject.toml", "uv.lock");
        assertThat(after.get("uv.lock").printAll()).doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedRegenerationLeavesBothFilesAndIsReportedOnce(boolean lockFirst) {
        SourceFile manifest = pyproject(PYPROJECT);
        SourceFile lock = lock(LOCK.replace("revision = 3", "revision = 3\nunknown-key = true"));
        Map<String, SourceFile> after = lockFirst ?
          run(3, lock, manifest, new Remove("six"), new AnotherCycle()) :
          run(3, manifest, lock, new Remove("six"), new AnotherCycle());
        for (SourceFile before : List.of(manifest, lock)) {
            SourceFile warned = after.get(before.getSourcePath().toString());
            assertThat(warned.getMarkers().findAll(Markup.Warn.class)).hasSize(1);
            assertThat(((SourceFile) warned.withMarkers(before.getMarkers())).printAll()).isEqualTo(before.printAll());
        }
        assertThat(failures()).singleElement()
          .satisfies(row -> assertThat(row.getKind()).isEqualTo("CANNOT_KNOW"));
    }

    @Test
    void lockWrittenBeforeAnEarlierRecipesEditFollowsInTheNextCycle() {
        Recipe[] recipes = {new ChangeValue("project.requires-python", "\">=3.13\""), new Remove("six")};
        run(1, lock(LOCK), pyproject(PYPROJECT), recipes);
        assertThat(failures()).singleElement()
          .satisfies(row -> assertThat(row.getDetail()).contains("another recipe cycle", "an earlier recipe changed"));

        Map<String, SourceFile> after = run(3, lock(LOCK), pyproject(PYPROJECT), recipes);
        assertThat(after.get("pyproject.toml").printAll()).contains(">=3.13").doesNotContain("six");
        assertThat(after.get("uv.lock").printAll()).contains("requires-python = \">=3.13\"").doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    /**
     * ChangeValue sets its value again in every cycle, which undoes the edit made after it in the cycle before.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void editOfAnArrayAnEarlierRecipeSetsEveryCycleStaysInStepWithTheLock(boolean lockFirst) {
        for (String array : List.of("[\"click>=8.0\", \"six>=1.16\"]", "[\"click>=8\", \"six>=1.16\"]")) {
            Recipe[] recipes = {new ChangeValue("project.dependencies", array), new Remove("six")};
            Map<String, SourceFile> after = lockFirst ?
              run(3, lock(LOCK), pyproject(PYPROJECT), recipes) : run(3, pyproject(PYPROJECT), lock(LOCK), recipes);
            assertThat(after.get("pyproject.toml").printAll()).contains("click").doesNotContain("six");
            assertThat(after.get("uv.lock").printAll()).contains("\"click\"").doesNotContain("\"six\"");
            assertThat(failures()).isEmpty();

            recipes = new Recipe[]{recipes[0], new Remove("six"), new Remove("click"), new AnotherCycle()};
            after = lockFirst ?
              run(3, lock(LOCK), pyproject(PYPROJECT), recipes) : run(3, pyproject(PYPROJECT), lock(LOCK), recipes);
            assertThat(after.get("pyproject.toml").printAll()).doesNotContain("click", "six");
            assertThat(after.get("uv.lock").printAll()).doesNotContain("\"click\"", "\"six\"");
            assertThat(failures()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sameEditTwiceIsMadeOnce(boolean lockFirst) {
        Recipe[] recipes = {new Remove("six"), new Remove("six")};
        Map<String, SourceFile> after = lockFirst ?
          run(3, lock(LOCK), pyproject(PYPROJECT), recipes) : run(3, pyproject(PYPROJECT), lock(LOCK), recipes);
        assertThat(after.get("pyproject.toml").printAll()).contains("click").doesNotContain("six");
        assertThat(after.get("uv.lock").printAll()).contains("\"click\"").doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lockStaleBeforeTheRunIsRefused(boolean lockFirst) {
        SourceFile manifest = pyproject(PYPROJECT.replace("version = \"0.1.0\"", "version = \"0.2.0\""));
        Map<String, SourceFile> after = lockFirst ?
          run(3, lock(LOCK), manifest, new Remove("six")) : run(3, manifest, lock(LOCK), new Remove("six"));
        assertThat(after.get("pyproject.toml").getMarkers().findFirst(Markup.Warn.class)).isPresent();
        assertThat(failures()).singleElement().satisfies(row -> assertThat(row.getKind()).isEqualTo("PM_REJECTS"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[tool.pdm.build]\nincludes = []\n"})
    void lockBesideTheManifestSaysWhichPackageManagerItHas(String tool) {
        SourceFile manifest = pyproject(PYPROJECT.replace("[tool.uv]\n", tool));
        for (boolean lockFirst : new boolean[]{true, false}) {
            Map<String, SourceFile> after = lockFirst ?
              run(3, lock(LOCK), manifest, new Remove("six")) : run(3, manifest, lock(LOCK), new Remove("six"));
            assertThat(after).containsOnlyKeys("pyproject.toml", "uv.lock");
            assertThat(after.get("pyproject.toml").printAll()).contains("click").doesNotContain("six");
            assertThat(after.get("uv.lock").printAll()).contains("\"click\"").doesNotContain("\"six\"");
            assertThat(failures()).isEmpty();
        }
    }

    @Test
    void manifestWithSeveralLocksAndNoPackageManagerIsLeftAloneAndReported() {
        SourceFile poetryLock = parse(TomlParser.builder(), "poetry.lock", "[metadata]\nlock-version = \"2.1\"\n");
        assertThat(run(3, List.of(pyproject(PYPROJECT.replace("[tool.uv]\n", "")), poetryLock, lock(LOCK)), new Remove("six")))
          .isEmpty();
        assertThat(rows.getRows(PythonDependencyEditsDeclined.class.getName(), null)).singleElement().satisfies(row ->
          assertThat(((PythonDependencyEditsDeclined.Row) row).getReason()).startsWith("it has poetry.lock and uv.lock"));
    }

    @Test
    void manifestWithoutALockIsEditedDirectly() {
        assertThat(run(1, pyproject(PYPROJECT), null, new Remove("six")).get("pyproject.toml").printAll())
          .doesNotContain("six");
    }

    @Test
    void lockOfAnotherPackageManagerIsLeftAloneAndReported() {
        SourceFile poetryLock = parse(TomlParser.builder(), "poetry.lock", "[metadata]\nlock-version = \"2.1\"\n");
        assertThat(run(1, List.of(poetryLock, lock(LOCK), pyproject(PYPROJECT)), new Remove("six")))
          .containsOnlyKeys("pyproject.toml", "uv.lock");
        assertThat(rows.getRows(PythonDependencyEditsDeclined.class.getName(), null)).singleElement().satisfies(row ->
          assertThat(((PythonDependencyEditsDeclined.Row) row).getReason()).startsWith("poetry.lock was not updated"));
    }

    @Test
    void declinedEditIsReported() {
        assertThat(run(3, pyproject(PYPROJECT), lock(LOCK), new Remove("absent"))).isEmpty();
        assertThat(rows.getRows(PythonDependencyEditsDeclined.class.getName(), null))
          .singleElement().satisfies(row ->
            assertThat(((PythonDependencyEditsDeclined.Row) row).getReason()).isEqualTo("not declared"));
    }

    @Test
    void factsOfAPyprojectSurviveBeingWrittenAsADocument() {
        assertRoundTrip(PyProjectTomlParser.builder(), "pyproject.toml", """
          [project]
          name = "app"
          version = "0.1.0"
          description = "not kept"
          dependencies = ['six>=1.16; python_version < "3.13"', "click"]

          [project.optional-dependencies]
          "a.b" = ["rich"]

          [dependency-groups]
          lint = ["ruff"]
          dev = [{ include-group = "lint" }, "pytest"]

          [tool.uv]
          package = false
          constraint-dependencies = ["certifi>=2024"]

          [[tool.uv.index]]
          name = "corp"
          url = "https://example.com/C:\\\\simple"

          [tool.uv.sources]
          click = { index = "corp" }
          """, PackageManager.Uv);
        assertRoundTrip(PyProjectTomlParser.builder(), "pyproject.toml", """
          [project]
          name = "app"
          version = "0.1.0"
          dependencies = ["client"]

          [tool.uv.sources]
          client = { path = "client", editable = true }
          """, PackageManager.Uv);
        assertRoundTrip(PyProjectTomlParser.builder(), "pyproject.toml", """
          [tool.poetry]
          name = "app"
          version = "0.1.0"

          [tool.poetry.dependencies]
          python = "^3.10"
          "zope.interface" = "^6"
          requests = { version = "^2.31", extras = ["socks"], optional = true }
          django = [{ version = "^4", python = "<3.12" }, { version = "^5", python = ">=3.12" }]

          [tool.poetry.group.dev]
          optional = true

          [tool.poetry.group.dev.dependencies]
          pytest = "^8"

          [[tool.poetry.source]]
          name = "corp"
          url = "https://example.com/simple"
          """, PackageManager.Poetry);
        assertRoundTrip(PipfileParser.builder(), "Pipfile", """
          [[source]]
          name = "pypi"
          url = "https://pypi.org/simple"
          verify_ssl = true

          [packages]
          "zope.interface" = "*"
          requests = {version = ">=2.31", extras = ["socks"]}

          [requires]
          python_version = "3.12"
          """, PackageManager.Pipenv);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void migrationDecidesOnceEverythingIsScanned(boolean lockFirst) {
        SourceFile importing = parse(PlainTextParser.builder(), "app.py", "import six");
        List<SourceFile> project = lockFirst ? List.of(lock(LOCK), pyproject(PYPROJECT)) : List.of(pyproject(PYPROJECT), lock(LOCK));
        assertThat(run(3, Stream.concat(project.stream(), Stream.of(importing)).toList(), new RemoveUnlessImported("six"))).isEmpty();

        Map<String, SourceFile> after = run(3, project, new RemoveUnlessImported("six"));
        assertThat(after.get("pyproject.toml").printAll()).doesNotContain("six");
        assertThat(after.get("uv.lock").printAll()).doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void migrationEditsAManifestTheParserDidNotResolve(boolean lockFirst) {
        SourceFile manifest = parse(TomlParser.builder(), "nested/pyproject.toml", PYPROJECT.replace("[tool.uv]\n", ""));
        SourceFile lock = parse(TomlParser.builder(), "nested/uv.lock", LOCK);
        Map<String, SourceFile> after = run(3, lockFirst ? List.of(lock, manifest) : List.of(manifest, lock), new RemoveUnlessImported("six"));
        assertThat(after.get("nested/pyproject.toml").printAll()).doesNotContain("six");
        assertThat(after.get("nested/pyproject.toml").getMarkers().findFirst(PythonResolutionResult.class)).isEmpty();
        assertThat(after.get("nested/uv.lock").printAll()).doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void migrationEditsTheManifestEvenIfItsLockCannotFollow(boolean lockFirst) {
        SourceFile manifest = pyproject(PYPROJECT);
        SourceFile lock = lock(LOCK.replace("revision = 3", "revision = 3\nunknown-key = true"));
        Map<String, SourceFile> after = run(3, lockFirst ? List.of(lock, manifest) : List.of(manifest, lock), new RemoveUnlessImported("six"));
        assertThat(after.get("pyproject.toml").printAll()).doesNotContain("\"six");
        for (SourceFile file : after.values()) {
            assertThat(file.getMarkers().findAll(Markup.Warn.class)).singleElement()
              .satisfies(warn -> assertThat(warn.getMessage()).startsWith("Could not regenerate the lock file ("));
        }
        assertThat(after).containsKey("uv.lock");
        assertThat(failures()).hasSize(1);
    }

    @Test
    void migrationEditsAManifestThatSeveralLocksAreBeside() {
        SourceFile manifest = pyproject(PYPROJECT.replace("[tool.uv]\n", ""));
        SourceFile poetryLock = parse(TomlParser.builder(), "poetry.lock", "package = []\n");
        Map<String, SourceFile> after = run(3, List.of(lock(LOCK), poetryLock, manifest), new RemoveUnlessImported("six"));
        assertThat(after).containsOnlyKeys("pyproject.toml");
        assertThat(after.get("pyproject.toml").printAll()).doesNotContain("\"six");
        assertThat(failures()).singleElement().satisfies(row -> assertThat(row.getDetail()).contains("poetry.lock and uv.lock beside it"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void migrationDecidesAgainOnceItsSourcesHaveChanged(boolean lockFirst) {
        SourceFile manifest = pyproject(PYPROJECT);
        Map<String, SourceFile> after = run(3, lockFirst ? List.of(lock(LOCK), manifest) : List.of(manifest, lock(LOCK)), new RemoveClickThenSix());
        assertThat(after.get("pyproject.toml").printAll()).doesNotContain("\"six");
        assertThat(after.get("uv.lock").printAll()).doesNotContain("\"six\"");
        assertThat(failures()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void requirementThatNoLockFollowsIsEditedWithoutTheLock(boolean lockFirst) {
        SourceFile manifest = pyproject(PYPROJECT + """

          [tool.hatch.envs.test]
          dependencies = ["mock"]
          """);
        Map<String, SourceFile> after = run(3, lockFirst ? List.of(lock(LOCK), manifest) : List.of(manifest, lock(LOCK)), new RemoveUnlessImported("mock"));
        assertThat(after).containsOnlyKeys("pyproject.toml");
        assertThat(after.get("pyproject.toml").printAll()).contains("dependencies = []");
        assertThat(failures()).isEmpty();
    }

    private static void assertRoundTrip(Parser.Builder parser, String path, String text, PackageManager packageManager) {
        LockFileRegeneration regeneration = LockFileRegeneration.forPackageManager(packageManager);
        ManifestFacts facts = ManifestFacts.of((Toml.Document) parse(parser, path, text), packageManager, regeneration);
        assertThat(facts.getInputs().getFailure()).isNull();
        assertThat(ManifestFacts.of(facts.toDocument(), packageManager, regeneration)).isEqualTo(facts);
    }

    private Map<String, SourceFile> run(int cycles, SourceFile first, @Nullable SourceFile second, Recipe... recipes) {
        return run(cycles, second == null ? List.of(first) : List.of(first, second), recipes);
    }

    private Map<String, SourceFile> run(int cycles, List<SourceFile> inOrder, Recipe... recipes) {
        rows = new InMemoryDataTableStore();
        DataTableExecutionContextView.view(ctx).setDataTableStore(rows);
        Map<String, SourceFile> after = new HashMap<>();
        for (Result result : new CompositeRecipe(List.of(recipes))
          .run(new InMemoryLargeSourceSet(inOrder), ctx, cycles).getChangeset().getAllResults()) {
            after.put(result.getAfter().getSourcePath().toString(), result.getAfter());
        }
        return after;
    }

    private List<PythonLockRegenerationFailures.Row> failures() {
        return rows.getRows(PythonLockRegenerationFailures.class.getName(), null)
          .map(PythonLockRegenerationFailures.Row.class::cast).toList();
    }

    private static SourceFile pyproject(String text) {
        return parse(PyProjectTomlParser.builder(), "pyproject.toml", text);
    }

    private static SourceFile lock(String text) {
        return parse(TomlParser.builder(), "uv.lock", text);
    }

    private static SourceFile parse(Parser.Builder parser, String path, String text) {
        return parser.build().parseInputs(List.of(Parser.Input.fromString(Path.of(path), text)), null,
          new InMemoryExecutionContext()).findFirst().orElseThrow();
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    static class Remove extends ScanningRecipe<PythonDependencyEdits> {
        transient PythonLockRegenerationFailures failures = new PythonLockRegenerationFailures(this);
        transient PythonDependencyEditsDeclined declines = new PythonDependencyEditsDeclined(this);

        String packageName;

        String displayName = "Remove a dependency";
        String description = "Remove a dependency.";

        @Override
        public PythonDependencyEdits getInitialValue(ExecutionContext ctx) {
            return new PythonDependencyEdits(this, PythonDependencyEdits.rows(failures, declines, packageName), decision -> {
                if (decision.getManifest().getMarker().findDependencyInAnyScope(packageName) == null) {
                    decision.decline("not declared");
                } else {
                    decision.editManifest(m -> m.withRemovedDependencies(singleton(packageName), null, null));
                }
            });
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(PythonDependencyEdits edits) {
            return edits.scanner();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(PythonDependencyEdits edits) {
            return edits.visitor();
        }

        @Override
        public boolean causesAnotherCycle() {
            return PythonDependencyEdits.needsAnotherCycle();
        }

        @Override
        public void onComplete(ExecutionContext ctx) {
            PythonDependencyEdits.reportUnresolvedDeferrals(ctx);
        }
    }

    /**
     * Knows what the project imports only after its manifests are scanned.
     */
    @Value
    @EqualsAndHashCode(callSuper = false)
    static class RemoveUnlessImported extends ScanningRecipe<RemoveUnlessImported.Accumulator> {
        transient PythonLockRegenerationFailures failures = new PythonLockRegenerationFailures(this);
        transient PythonDependencyEditsDeclined declines = new PythonDependencyEditsDeclined(this);

        String packageName;

        String displayName = "Remove a dependency that is not imported";
        String description = "Remove a dependency that is not imported.";

        static class Accumulator {
            PythonDependencyEdits edits;
            boolean imported;
        }

        @Override
        public Accumulator getInitialValue(ExecutionContext ctx) {
            Accumulator acc = new Accumulator();
            acc.edits = PythonDependencyEdits.ofMigration(this, PythonDependencyEdits.rows(failures, declines, packageName), decision -> {
                if (!acc.imported) {
                    decision.editManifestEvenIfNotLocked(m -> m.withReplacedDependency(packageName, null, null, null));
                }
            });
            return acc;
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree preVisit(Tree tree, ExecutionContext ctx) {
                    stopAfterPreVisit();
                    acc.edits.scan(getCursor(), ctx);
                    acc.imported |= tree instanceof PlainText && ((PlainText) tree).getText().equals("import " + packageName);
                    return tree;
                }
            };
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
            return acc.edits.visitor();
        }

        @Override
        public boolean causesAnotherCycle() {
            return PythonDependencyEdits.needsAnotherCycle();
        }

        @Override
        public void onComplete(ExecutionContext ctx) {
            PythonDependencyEdits.reportUnresolvedDeferrals(ctx);
        }
    }

    /**
     * Decides on another edit in the second cycle, as a migration does once its sources are migrated.
     */
    @Value
    @EqualsAndHashCode(callSuper = false)
    static class RemoveClickThenSix extends ScanningRecipe<PythonDependencyEdits> {
        transient PythonLockRegenerationFailures failures = new PythonLockRegenerationFailures(this);
        transient PythonDependencyEditsDeclined declines = new PythonDependencyEditsDeclined(this);

        String displayName = "Remove one dependency and then another";
        String description = "Remove one dependency and then another.";

        @Override
        public PythonDependencyEdits getInitialValue(ExecutionContext ctx) {
            String packageName = ctx.getCycle() == 1 ? "click" : "six";
            return PythonDependencyEdits.ofMigration(this, PythonDependencyEdits.rows(failures, declines, packageName), decision ->
              decision.editManifestEvenIfNotLocked(m -> m.withReplacedDependency(packageName, null, null, null)));
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(PythonDependencyEdits edits) {
            return edits.scanner();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor(PythonDependencyEdits edits) {
            return edits.visitor();
        }

        @Override
        public boolean causesAnotherCycle() {
            return true;
        }
    }

    /**
     * Asks for every cycle the run allows.
     */
    @Value
    @EqualsAndHashCode(callSuper = false)
    static class AnotherCycle extends Recipe {
        String displayName = "Another cycle";
        String description = "Another cycle.";

        @Override
        public boolean causesAnotherCycle() {
            return true;
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getVisitor() {
            return new TreeVisitor<Tree, ExecutionContext>() {
                @Override
                public Tree preVisit(Tree tree, ExecutionContext ctx) {
                    stopAfterPreVisit();
                    ctx.putMessage("another cycle", UUID.randomUUID());
                    return tree;
                }
            };
        }
    }
}
