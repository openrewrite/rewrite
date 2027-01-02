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
package org.openrewrite.python.trait;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.openrewrite.python.Assertions.python;
import static org.openrewrite.test.RewriteTest.toRecipe;
import static org.openrewrite.test.SourceSpecs.text;
import static org.openrewrite.toml.Assertions.toml;

/**
 * Edits of every file that lists requirements, whether or not the parser resolved it.
 */
class RequirementEditTest implements RewriteTest {

    private static final UnaryOperator<PythonDependencyFile> REPLACE =
      file -> file.withReplacedDependency("retry", "tenacity", ">=8", null);
    private static final UnaryOperator<PythonDependencyFile> REMOVE =
      file -> file.withReplacedDependency("retry", null, null, null);
    private static final UnaryOperator<PythonDependencyFile> BESIDE =
      file -> file.withDependencyBeside("retry", "tenacity", ">=8", null);
    private static final UnaryOperator<PythonDependencyFile> REPLACE_BELOW =
      file -> file.withReplacedDependency("retry", "tenacity", ">=8", "3.11");
    private static final UnaryOperator<PythonDependencyFile> LIMIT = file -> file.withPythonBelow("retry", "3.11");

    private void edit(UnaryOperator<PythonDependencyFile> edit, SourceSpecs... sources) {
        edit(edit, 1, sources);
    }

    private void unedited(UnaryOperator<PythonDependencyFile> edit, SourceSpecs... sources) {
        edit(edit, 0, sources);
    }

    private void edit(UnaryOperator<PythonDependencyFile> edit, int cyclesThatMakeChanges, SourceSpecs... sources) {
        PythonDependencyFile.Matcher matcher = new PythonDependencyFile.Matcher().everyFile();
        rewriteRun(
          spec -> spec.recipe(toRecipe(() -> new TreeVisitor<>() {
              @Override
              public Tree preVisit(Tree tree, ExecutionContext ctx) {
                  stopAfterPreVisit();
                  return matcher.get(getCursor()).map(file -> (Tree) edit.apply(file).getTree()).orElse(tree);
              }
          })).expectedCyclesThatMakeChanges(cyclesThatMakeChanges).cycles(1),
          sources
        );
    }

    private static SourceSpecs named(String path, String before, String after) {
        return text(before, after, spec -> spec.path(path));
    }

    private static SourceSpecs unchanged(String path, String before) {
        return text(before, spec -> spec.path(path));
    }

    @Test
    void replaceInEveryArrayOfPyproject() {
        edit(REPLACE, toml(
          """
            [build-system]
            requires = ["hatchling", "retry"]

            [project]
            dependencies = ["Retry[x]>=0.9 ; python_version<'3.12'", "click"]
            optional-dependencies.test = ['retry']

            [dependency-groups]
            dev = ["retry", "tenacity>=9"]

            [tool.hatch.envs.test]
            extra-dependencies = [
              "retry",  # flaky
              "pytest",
            ]

            [tool.uv]
            dev-dependencies = ["retry==0.9.2"]
            constraint-dependencies = ["retry<1"]
            """,
          """
            [build-system]
            requires = ["hatchling", "tenacity>=8"]

            [project]
            dependencies = ["tenacity>=8; python_version<'3.12'", "click"]
            optional-dependencies.test = ['tenacity>=8']

            [dependency-groups]
            dev = ["tenacity>=9"]

            [tool.hatch.envs.test]
            extra-dependencies = [
              "tenacity>=8",  # flaky
              "pytest",
            ]

            [tool.uv]
            dev-dependencies = ["tenacity>=8"]
            constraint-dependencies = ["retry<1"]
            """,
          spec -> spec.path("nested/pyproject.toml")
        ));
    }

    @Test
    void replaceInAPyprojectWithoutAProject() {
        edit(REPLACE, toml(
          """
            [build-system]
            requires = ["setuptools", "retry"]
            """,
          """
            [build-system]
            requires = ["setuptools", "tenacity>=8"]
            """,
          spec -> spec.path("pyproject.toml")
        ));
    }

    @Test
    void replaceInAnExportedLock() {
        // as Rye writes, or `uv export -o requirements-dev.lock`
        edit(REPLACE, named("requirements-dev.lock",
          """
            click==8.1.7
            retry
            """,
          """
            click==8.1.7
            tenacity>=8
            """));
    }

    @Test
    void removeKeepsTheCommentsOfOtherRequirements() {
        edit(REMOVE, toml(
          """
            [project]
            dependencies = [
              "click",  # commands
              "retry",  # flaky
              "rich"
            ]

            [dependency-groups]
            dev = [
              "mock",  # patches
              "retry"  # flaky
            ]
            test = ["retry"]
            """,
          """
            [project]
            dependencies = [
              "click",  # commands
              "rich"
            ]

            [dependency-groups]
            dev = [
              "mock"  # patches
            ]
            test = []
            """,
          spec -> spec.path("pyproject.toml")
        ));
    }

    @Test
    void addBesideKeepsCommentsWhereTheyAre() {
        edit(BESIDE, toml(
          """
            [project]
            dependencies = [
              "retry",  # flaky
              "rich",
            ]

            [dependency-groups]
            dev = [
              "retry"  # flaky
            ]
            test = ["retry"]
            both = ["retry", "tenacity"]

            [tool.poetry.dependencies]
            retry = "^0.9"  # flaky
            rich = "*"
            """,
          """
            [project]
            dependencies = [
              "retry",  # flaky
              "tenacity>=8",
              "rich",
            ]

            [dependency-groups]
            dev = [
              "retry",  # flaky
              "tenacity>=8"
            ]
            test = ["retry", "tenacity>=8"]
            both = ["retry", "tenacity"]

            [tool.poetry.dependencies]
            retry = "^0.9"  # flaky
            tenacity = ">=8"
            rich = "*"
            """,
          spec -> spec.path("pyproject.toml")
        ));
    }

    @Test
    void replaceInPoetryTables() {
        edit(REPLACE, toml(
          """
            [tool.poetry.dependencies]
            python = "^3.9"
            retry = { version = "^0.9", python = "<3.12", optional = true, extras = ["x"] }

            [tool.poetry.group.dev.dependencies]
            retry = { git = "https://github.com/invl/retry" }

            [tool.poetry.group.test.dependencies.retry]
            version = "^0.9"

            [tool.poetry.dev-dependencies]
            retry = "*"
            tenacity = "^9"

            [tool.poetry.extras]
            again = ["retry"]
            """,
          """
            [tool.poetry.dependencies]
            python = "^3.9"
            tenacity = { version = ">=8", python = "<3.12", optional = true }

            [tool.poetry.group.dev.dependencies]
            tenacity = ">=8"

            [tool.poetry.group.test.dependencies.tenacity]
            version = "^8"

            [tool.poetry.dev-dependencies]
            tenacity = "^9"

            [tool.poetry.extras]
            again = ["tenacity"]
            """,
          spec -> spec.path("pyproject.toml")
        ));
    }

    @Test
    void onlyBelowAPython() {
        edit(REPLACE_BELOW, toml(
          """
            [project]
            dependencies = ["retry", "click"]
            optional-dependencies.a = ["retry; python_version < '3.9'"]
            optional-dependencies.b = ['retry; os_name == "nt" or os_name == "posix"']

            [tool.poetry.dependencies]
            retry = "*"
            """,
          """
            [project]
            dependencies = ["tenacity>=8; python_version < '3.11'", "click"]
            optional-dependencies.a = ["tenacity>=8; python_version < '3.9'"]
            optional-dependencies.b = ['tenacity>=8; (os_name == "nt" or os_name == "posix") and python_version < "3.11"']

            [tool.poetry.dependencies]
            tenacity = { version = ">=8", python = "<3.11" }
            """,
          spec -> spec.path("pyproject.toml")
        ));
    }

    @Test
    void limitWhatIsDeclared() {
        edit(LIMIT, toml(
            """
              [project]
              dependencies = ["retry>=0.9", "retry @ https://example.com/retry.whl"]
              """,
            """
              [project]
              dependencies = ["retry>=0.9; python_version < '3.11'", "retry @ https://example.com/retry.whl ; python_version < '3.11'"]
              """,
            spec -> spec.path("pyproject.toml")
          ),
          toml(
            """
              [packages]
              retry = "*"

              [dev-packages]
              retry = {version = "*", index = "pypi"}
              """,
            """
              [packages]
              retry = { version = "*", markers = "python_version < '3.11'" }

              [dev-packages]
              retry = {version = "*", index = "pypi", markers = "python_version < '3.11'" }
              """,
            spec -> spec.path("Pipfile")
          ));
    }

    @Test
    void replaceInPipfile() {
        edit(REPLACE, toml(
          """
            [packages]
            retry = {version = "*", sys_platform = "== 'win32'", extras = ["x"]}

            [dev-packages]
            retry = "*"
            tenacity = "*"
            """,
          """
            [packages]
            tenacity = { version = ">=8", sys_platform = "== 'win32'" }

            [dev-packages]
            tenacity = "*"
            """,
          spec -> spec.path("nested/Pipfile")
        ));
    }

    @ParameterizedTest
    @CsvSource({"requirements.txt", "requirements_dev.txt", "dev-requirements.in", "requirements/test.txt"})
    void replaceInRequirementsFile(String path) {
        edit(REPLACE, named(path,
          """
            click
            retry==0.9.2 ; python_version < "3.12"  # flaky
            """,
          """
            click
            tenacity>=8; python_version < "3.12"  # flaky
            """
        ));
    }

    @Test
    void proseBesideRequirementsFiles() {
        unedited(REPLACE, unchanged("requirements/README.txt", "retry"), unchanged("notes.txt", "retry"));
    }

    @Test
    void exportedRequirementsKeepThePin() {
        String pins = """
          # This file is autogenerated by pip-compile
          decorator==5.1.1
              # via retry
          retry==0.9.2
              # via -r requirements.in
          """;
        edit(REPLACE, named("requirements.txt", pins, pins.replace("retry==0.9.2\n", "retry==0.9.2\ntenacity>=8\n")));
        unedited(REMOVE, unchanged("requirements.txt", pins));
    }

    @Test
    void hashedRequirementsTakeNoRequirementWithoutHashes() {
        String pins = """
          retry==0.9.2 \\
              --hash=sha256:aaaa
          click==8.1.7 \\
              --hash=sha256:bbbb
          """;
        unedited(REPLACE, unchanged("requirements.txt", pins));
        unedited(BESIDE, unchanged("requirements.txt", pins));
        edit(REMOVE, named("requirements.txt", pins, "click==8.1.7 \\\n    --hash=sha256:bbbb\n"));
    }

    @Test
    void setupCfg() {
        String before = """
          [metadata]
          keywords =
              retry

          [options]
          install_requires =
              click
              # flaky
              retry>=0.9; python_version < "3.12"
          tests_require = retry
          setup_requires =
              tenacity
              retry

          [options.extras_require]
          again =
              retry
          """;
        edit(REPLACE, named("setup.cfg", before, """
          [metadata]
          keywords =
              retry

          [options]
          install_requires =
              click
              # flaky
              tenacity>=8; python_version < "3.12"
          tests_require = tenacity>=8
          setup_requires =
              tenacity

          [options.extras_require]
          again =
              tenacity>=8
          """));
        edit(BESIDE, named("setup.cfg", before, """
          [metadata]
          keywords =
              retry

          [options]
          install_requires =
              click
              # flaky
              retry>=0.9; python_version < "3.12"
              tenacity>=8
          tests_require = retry
              tenacity>=8
          setup_requires =
              tenacity
              retry

          [options.extras_require]
          again =
              retry
              tenacity>=8
          """));
    }

    @Test
    void toxIni() {
        edit(REPLACE, named("tox.ini",
          """
            [tox]
            deps = retry

            [testenv]
            deps =
                -rrequirements.txt
                py38,py39: retry>=0.9
                pytest
            commands =
                retry

            [testenv:lint]
            deps = retry
            """,
          """
            [tox]
            deps = retry

            [testenv]
            deps =
                -rrequirements.txt
                py38,py39: tenacity>=8
                pytest
            commands =
                retry

            [testenv:lint]
            deps = tenacity>=8
            """
        ));
    }

    @Test
    void setupPy() {
        edit(REPLACE, python(
          """
            from setuptools import setup

            TESTS = ["pytest", "retry"]
            NAMES = ["retry"]

            setup(
                name="app",
                packages=["retry"],
                py_modules=NAMES,
                install_requires=[
                    "click",
                    'retry>=0.9; python_version < "3.12"',
                ],
                setup_requires=["retry", "tenacity"],
                tests_require=TESTS,
                extras_require={"again": ["retry"]},
            )
            """,
          """
            from setuptools import setup

            TESTS = ["pytest", "tenacity>=8"]
            NAMES = ["retry"]

            setup(
                name="app",
                packages=["retry"],
                py_modules=NAMES,
                install_requires=[
                    "click",
                    'tenacity>=8; python_version < "3.12"',
                ],
                setup_requires=["tenacity"],
                tests_require=TESTS,
                extras_require={"again": ["tenacity>=8"]},
            )
            """,
          spec -> spec.path("setup.py")
        ));
    }

    @Test
    void setupPyComments() {
        String before = """
          from setuptools import setup

          setup(
              install_requires=[
                  "click",  # commands
                  "retry",  # flaky
              ],
              tests_require=["retry"],
          )
          """;
        edit(REMOVE, python(before, """
          from setuptools import setup

          setup(
              install_requires=[
                  "click",  # commands
              ],
              tests_require=[],
          )
          """, spec -> spec.path("setup.py")));
        edit(BESIDE, python(before, """
          from setuptools import setup

          setup(
              install_requires=[
                  "click",  # commands
                  "retry",  # flaky
                  "tenacity>=8",
              ],
              tests_require=["retry", "tenacity>=8"],
          )
          """, spec -> spec.path("setup.py")));
    }

    @Test
    void otherEditsOfListsWithoutALock() {
        String before = """
          [options]
          install_requires =
              click>=7
              retry>=0.9
              mock
          """;
        edit(file -> file.withUpgradedVersions(Map.of("click", "8.0"), "install_requires", null)
            .withChangedDependency("retry", "tenacity", "8.0", null, null)
            .withRemovedDependencies(Set.of("mock"), null, null),
          named("setup.cfg", before, """
            [options]
            install_requires =
                click>=8.0
                tenacity>=8.0
            """));
        unedited(file -> file.withRemovedDependencies(Set.of("mock"), "tests_require", null), unchanged("setup.cfg", before));
    }
}
