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

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static java.util.Collections.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.python.Assertions.python;
import static org.openrewrite.python.Assertions.setupCfg;
import static org.openrewrite.test.RewriteTest.toRecipe;

/**
 * {@link UpgradeDependencyVersion} on the requirement lists of setuptools metadata:
 * setup.cfg's {@code [options]} and {@code [options.extras_require]}, and the literal
 * lists setup.py passes to {@code setup()}.
 */
class UpgradeDependencyVersionSetuptoolsTest implements RewriteTest {

    @Nested
    class SetupCfg {

        @Test
        void raisesInstallRequires() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [metadata]
                  name = myapp
                  description = Helpers for requests==2.25.1 clients

                  [options]
                  packages = find:
                  install_requires =
                      urllib3>=1.26
                      requests==2.25.1  # the server's version
                      pandas[pyarrow]>=1.5 ; python_version >= "3.8"
                  """,
                """
                  [metadata]
                  name = myapp
                  description = Helpers for requests==2.25.1 clients

                  [options]
                  packages = find:
                  install_requires =
                      urllib3>=1.26
                      requests>=2.32.0  # the server's version
                      pandas[pyarrow]>=1.5 ; python_version >= "3.8"
                  """
              )
            );
        }

        @Test
        void keepsExtrasAndEnvironmentMarker() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      Requests[socks] >= 2.21 ; python_version >= "3.8"
                  """,
                """
                  [options]
                  install_requires =
                      Requests[socks] >= 2.32.0; python_version >= "3.8"
                  """
              )
            );
        }

        @Test
        void raisesValueOnTheKeyLine() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = requests>=2.20,<3
                  tests_require = requests==2.22.0
                  setup_requires = setuptools_scm
                  """,
                """
                  [options]
                  install_requires = requests>=2.32.0
                  tests_require = requests>=2.32.0
                  setup_requires = setuptools_scm
                  """
              )
            );
        }

        @Test
        void raisesEachRequirementOfOneLineSemicolonList() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = requests==2.25.1; urllib3>=1.26
                  setup_requires = urllib3>=1.26; requests==2.25.1
                  tests_require = urllib3>=1.26 ; requests==2.25.1 ; pytest  # pinned for CI

                  [options.extras_require]
                  http = pandas; requests==2.25.1
                  """,
                """
                  [options]
                  install_requires = requests>=2.32.0; urllib3>=1.26
                  setup_requires = urllib3>=1.26; requests>=2.32.0
                  tests_require = urllib3>=1.26 ; requests>=2.32.0 ; pytest  # pinned for CI

                  [options.extras_require]
                  http = pandas; requests>=2.32.0
                  """
              )
            );
        }

        @Test
        void semicolonOnKeyLineOfMultiLineValueStartsAMarker() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = requests==2.25.1; python_version >= "3.8"
                      urllib3>=1.26
                  """,
                """
                  [options]
                  install_requires = requests>=2.32.0; python_version >= "3.8"
                      urllib3>=1.26
                  """
              )
            );
        }

        @Test
        void semicolonOnKeyLineOfMultiLineValueDoesNotSplit() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = urllib3>=1.26; python_version >= "3.8"
                      requests==2.25.1
                  """,
                """
                  [options]
                  install_requires = urllib3>=1.26; python_version >= "3.8"
                      requests>=2.32.0
                  """
              )
            );
        }

        @Test
        void raisesEveryExtrasGroupByDefault() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      urllib3

                  [options.extras_require]
                  test =
                      pytest
                      requests>=2.20
                  http = requests>=2.21

                  [options.entry_points]
                  console_scripts =
                      requests = myapp.cli:main
                  """,
                """
                  [options]
                  install_requires =
                      urllib3

                  [options.extras_require]
                  test =
                      pytest
                      requests>=2.32.0
                  http = requests>=2.32.0

                  [options.entry_points]
                  console_scripts =
                      requests = myapp.cli:main
                  """
              )
            );
        }

        @Test
        void scopeAndGroupNarrowToOneExtra() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "requests", ">=2.32.0", "project.optional-dependencies", "test")),
              setupCfg(
                """
                  [options]
                  install_requires =
                      requests>=2.20

                  [options.extras_require]
                  test =
                      requests>=2.20
                  http =
                      requests>=2.20
                  """,
                """
                  [options]
                  install_requires =
                      requests>=2.20

                  [options.extras_require]
                  test =
                      requests>=2.32.0
                  http =
                      requests>=2.20
                  """
              )
            );
        }

        @Test
        void projectDependenciesScopeIsInstallRequires() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "requests", ">=2.32.0", "project.dependencies", null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      requests>=2.20
                  tests_require =
                      requests>=2.20

                  [options.extras_require]
                  test = requests>=2.20
                  """,
                """
                  [options]
                  install_requires =
                      requests>=2.32.0
                  tests_require =
                      requests>=2.20

                  [options.extras_require]
                  test = requests>=2.20
                  """
              )
            );
        }

        @Test
        void leavesFileReferencesAndOtherSectionsAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = file: requirements.txt

                  [tool:pytest]
                  install_requires = requests==2.20.0
                  """
              )
            );
        }

        @Test
        void leavesConstraintAlreadyAtOrAboveTarget() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      requests>=2.32.3
                      requests-mock==1.11.0
                  """
              )
            );
        }

        @Test
        void leavesDirectReferencesAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      requests @ https://example.com/requests-2.25.1.tar.gz
                  """
              )
            );
        }

        @Test
        void raisesOptionLineIndentedUnderItsSection() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                    install_requires = requests==2.25.1
                    zip_safe = False
                  """,
                """
                  [options]
                    install_requires = requests>=2.32.0
                    zip_safe = False
                  """
              )
            );
        }

        @Test
        void raisesDashSeparatedKey() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install-requires =
                      requests==2.25.1
                  """,
                """
                  [options]
                  install-requires =
                      requests>=2.32.0
                  """
              )
            );
        }

        @Test
        void valueContinuesPastBlankAndCommentLines() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      flask
                  # pinned for the server
                      requests==2.25.1

                      urllib3==1.26.0
                  zip_safe = False
                  """,
                """
                  [options]
                  install_requires =
                      flask
                  # pinned for the server
                      requests>=2.32.0

                      urllib3==1.26.0
                  zip_safe = False
                  """
              )
            );
        }

        @Test
        void keepsCrlfLineEndings() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              setupCfg(
                "[options]\r\ninstall_requires =\r\n    requests==2.25.1\r\n    flask\r\n",
                "[options]\r\ninstall_requires =\r\n    requests>=2.32.0\r\n    flask\r\n"
              )
            );
        }

        @Test
        void buildSystemRequiresScopeIsSetupRequires() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "requests", ">=2.32.0", "build-system.requires", null)),
              setupCfg(
                """
                  [options]
                  install_requires = requests==2.25.1
                  setup_requires = requests==2.25.1
                  """,
                """
                  [options]
                  install_requires = requests==2.25.1
                  setup_requires = requests>=2.32.0
                  """
              )
            );
        }
    }

    @Nested
    class SetupPy {

        @Test
        void raisesLiteralListsPassedToSetup() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup, find_packages

                  setup(
                      name="myapp",
                      description="requests==2.25.1 helpers",
                      packages=find_packages(),
                      install_requires=["urllib3>=1.26", "requests==2.25.1"],
                      tests_require=['requests>=2.20; python_version >= "3.8"'],
                      setup_requires=["setuptools_scm"],
                      extras_require={
                          "test": ["pytest", "requests[socks]>=2.21"],
                          "docs": ["sphinx"],
                      },
                  )
                  """,
                """
                  from setuptools import setup, find_packages

                  setup(
                      name="myapp",
                      description="requests==2.25.1 helpers",
                      packages=find_packages(),
                      install_requires=["urllib3>=1.26", "requests>=2.32.0"],
                      tests_require=['requests>=2.32.0; python_version >= "3.8"'],
                      setup_requires=["setuptools_scm"],
                      extras_require={
                          "test": ["pytest", "requests[socks]>=2.32.0"],
                          "docs": ["sphinx"],
                      },
                  )
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesModuleLevelListsReferencedBySetup() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  import setuptools

                  REQUIRED = [
                      "urllib3",
                      "requests>=2.20.0,<2.31",
                  ]
                  TEST_REQUIRED = ["pytest", "requests==2.22.0"]
                  EXTRAS = {
                      "http": ["requests>=2.21"],
                  }
                  OTHER = ["requests==2.20.0"]

                  setuptools.setup(
                      name="myapp",
                      install_requires=REQUIRED + ["six"],
                      extras_require=dict(test=TEST_REQUIRED, **EXTRAS),
                  )
                  """,
                """
                  import setuptools

                  REQUIRED = [
                      "urllib3",
                      "requests>=2.32.0",
                  ]
                  TEST_REQUIRED = ["pytest", "requests>=2.32.0"]
                  EXTRAS = {
                      "http": ["requests>=2.32.0"],
                  }
                  OTHER = ["requests==2.20.0"]

                  setuptools.setup(
                      name="myapp",
                      install_requires=REQUIRED + ["six"],
                      extras_require=dict(test=TEST_REQUIRED, **EXTRAS),
                  )
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsVariablesThroughOtherVariables() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  TESTS_REQUIRE = [
                      "pytest",
                      "requests>=2.31",  # fixed in 2.31.0
                  ]
                  QUALITY_REQUIRE = ["ruff"]
                  EXTRAS_REQUIRE = {
                      "dev": TESTS_REQUIRE + QUALITY_REQUIRE,
                      "tests": TESTS_REQUIRE,
                  }

                  setup(name="myapp", extras_require=EXTRAS_REQUIRE)
                  """,
                """
                  from setuptools import setup

                  TESTS_REQUIRE = [
                      "pytest",
                      "requests>=2.32.0",  # fixed in 2.31.0
                  ]
                  QUALITY_REQUIRE = ["ruff"]
                  EXTRAS_REQUIRE = {
                      "dev": TESTS_REQUIRE + QUALITY_REQUIRE,
                      "tests": TESTS_REQUIRE,
                  }

                  setup(name="myapp", extras_require=EXTRAS_REQUIRE)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsAugmentedAndSubscriptAssignments() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup


                  def run_setup(test_http):
                      tests_require = ["pytest"]
                      if test_http:
                          tests_require += ["requests==2.20.0"]
                      extras_require = {"plots": ["matplotlib"]}
                      extras_require["test"] = tests_require
                      setup(name="myapp", extras_require=extras_require)
                  """,
                """
                  from setuptools import setup


                  def run_setup(test_http):
                      tests_require = ["pytest"]
                      if test_http:
                          tests_require += ["requests>=2.32.0"]
                      extras_require = {"plots": ["matplotlib"]}
                      extras_require["test"] = tests_require
                      setup(name="myapp", extras_require=extras_require)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsAppendExtendAndInsert() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  install_requires = ["urllib3>=1.26"]
                  install_requires.append("requests==2.20.0")
                  tests_require = []
                  tests_require.extend(["pytest", "requests==2.20.0"])
                  extras_require = {"http": []}
                  extras_require["http"].insert(0, "requests==2.20.0")
                  other = []
                  other.append("requests==2.20.0")

                  setup(install_requires=install_requires, tests_require=tests_require,
                        extras_require=extras_require)
                  """,
                """
                  from setuptools import setup

                  install_requires = ["urllib3>=1.26"]
                  install_requires.append("requests>=2.32.0")
                  tests_require = []
                  tests_require.extend(["pytest", "requests>=2.32.0"])
                  extras_require = {"http": []}
                  extras_require["http"].insert(0, "requests>=2.32.0")
                  other = []
                  other.append("requests==2.20.0")

                  setup(install_requires=install_requires, tests_require=tests_require,
                        extras_require=extras_require)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsKeywordArgumentsUnpackedIntoSetup() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup_args = dict(
                      name="myapp",
                      install_requires=["requests==2.28.0"],
                      extras_require={"test": ["requests==2.28.0"]},
                  )
                  more_args = {"tests_require": ["requests==2.28.0"], "keywords": ["requests==2.28.0"]}

                  if __name__ == "__main__":
                      setup(**setup_args, **more_args)
                  """,
                """
                  from setuptools import setup

                  setup_args = dict(
                      name="myapp",
                      install_requires=["requests>=2.32.0"],
                      extras_require={"test": ["requests>=2.32.0"]},
                  )
                  more_args = {"tests_require": ["requests>=2.32.0"], "keywords": ["requests==2.28.0"]}

                  if __name__ == "__main__":
                      setup(**setup_args, **more_args)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void scopeAndGroupFollowVariables() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "requests", ">=2.32.0", "project.optional-dependencies", "http")),
              python(
                """
                  from setuptools import setup

                  HTTP = ["requests>=2.20"]
                  TEST = ["requests>=2.20"]
                  EXTRAS = {"http": HTTP, "test": TEST}

                  setup(install_requires=["requests>=2.20"], extras_require=EXTRAS)
                  """,
                """
                  from setuptools import setup

                  HTTP = ["requests>=2.32.0"]
                  TEST = ["requests>=2.20"]
                  EXTRAS = {"http": HTTP, "test": TEST}

                  setup(install_requires=["requests>=2.20"], extras_require=EXTRAS)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void scopeAndGroupNarrowToOneExtra() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "requests", ">=2.32.0", "project.optional-dependencies", "test")),
              python(
                """
                  from setuptools import setup

                  setup(
                      install_requires=["requests>=2.20"],
                      extras_require=dict(test=["requests>=2.20"], http=["requests>=2.20"]),
                  )
                  """,
                """
                  from setuptools import setup

                  setup(
                      install_requires=["requests>=2.20"],
                      extras_require=dict(test=["requests>=2.32.0"], http=["requests>=2.20"]),
                  )
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesTuplesAndLeavesOtherCallsAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  print(["requests==2.20.0"])
                  setup(install_requires=("requests~=2.28",), python_requires=">=3.8")
                  """,
                """
                  from setuptools import setup

                  print(["requests==2.20.0"])
                  setup(install_requires=("requests>=2.32.0",), python_requires=">=3.8")
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesRequirementsBuiltAtRuntimeAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  VERSION = "2.28.0"

                  setup(
                      install_requires=[
                          "requests>=" + VERSION,
                          "requests==%s" % VERSION,
                          f"requests=={VERSION}",
                      ],
                  )
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesOtherPythonFilesAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(install_requires=["requests==2.25.1"])
                  """,
                s -> s.path("tools/make_dist.py")
              )
            );
        }

        @Test
        void raisesEachLineOfAMultiLineString() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(
                      install_requires=\"\"\"
                          requests==2.25.1
                          flask==2.0
                      \"\"\",
                  )
                  """,
                """
                  from setuptools import setup

                  setup(
                      install_requires=\"\"\"
                          requests>=2.32.0
                          flask==2.0
                      \"\"\",
                  )
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesDirectReferencesAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(install_requires=["requests @ git+https://github.com/psf/requests@v2.25.1"])
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesConstraintAlreadyAtOrAboveTarget() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(install_requires=["requests>=2.32.1"], extras_require={"test": ["requests~=2.33"]})
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesSameNameInAnotherFunctionAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup


                  def docs_requirements(reqs=None):
                      reqs = ["requests==2.25.1"]
                      return reqs


                  def add_test_requirements(reqs):
                      reqs.append("requests==2.25.1")


                  reqs = ["flask"]
                  setup(install_requires=reqs)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesAssignmentsAfterSetupAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  reqs = ["flask"]
                  setup(install_requires=reqs)
                  reqs = ["requests==2.25.1"]
                  reqs.append("requests==2.25.1")
                  print(reqs)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsModuleVariablesReadInAFunction() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup


                  def main():
                      setup(install_requires=REQUIREMENTS)


                  REQUIREMENTS = ["requests==2.25.1"]

                  if __name__ == "__main__":
                      main()
                  """,
                """
                  from setuptools import setup


                  def main():
                      setup(install_requires=REQUIREMENTS)


                  REQUIREMENTS = ["requests>=2.32.0"]

                  if __name__ == "__main__":
                      main()
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesSetupOfOtherObjectsAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  import fixture

                  fixture.setup(install_requires=["requests==2.25.1"])
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesSetupCalledOnTheSetuptoolsModule() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  import setuptools

                  setuptools.setup(install_requires=["requests==2.25.1"])
                  """,
                """
                  import setuptools

                  setuptools.setup(install_requires=["requests>=2.32.0"])
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesUnpackedDictLiteral() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(**{"name": "myapp", "install_requires": ["requests==2.25.1"]})
                  """,
                """
                  from setuptools import setup

                  setup(**{"name": "myapp", "install_requires": ["requests>=2.32.0"]})
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesBothBranchesOfAConditional() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  import sys
                  from setuptools import setup

                  setup(install_requires=["requests==2.25.1" if sys.version_info >= (3, 8) else "requests==2.20.0"])
                  """,
                """
                  import sys
                  from setuptools import setup

                  setup(install_requires=["requests>=2.32.0" if sys.version_info >= (3, 8) else "requests>=2.32.0"])
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void updatesResolvedVersionForPackageNameNotNormalized() {
            PythonResolutionResult marker = new PythonResolutionResult(randomId(), "app", "1.0.0", null, null, "setup.py",
              null, null, emptyList(),
              singletonList(new PythonResolutionResult.Dependency("PyYAML", "==5.4", null, null, null)),
              emptyMap(), emptyMap(), emptyList(), emptyList(),
              singletonList(new PythonResolutionResult.ResolvedDependency("pyyaml", "5.4", null, null)), null, null);
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("PyYAML", ">=6.0.1", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(install_requires=["PyYAML==5.4"])
                  """,
                """
                  from setuptools import setup

                  setup(install_requires=["PyYAML>=6.0.1"])
                  """,
                s -> s.path("setup.py").markers(marker).afterRecipe(cu ->
                  assertThat(cu.getMarkers().findFirst(PythonResolutionResult.class).orElseThrow()
                    .getResolvedDependency("pyyaml").getVersion()).isNotEqualTo("5.4"))
              )
            );
        }
        @Test
        void raisesSetupOfCxFreeze() {
            rewriteRun(
              spec -> spec.recipes(attributeSetupTo("cx_Freeze"),
                new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from cx_Freeze import setup

                  setup(install_requires=["requests==2.25.1"])
                  """,
                """
                  from cx_Freeze import setup

                  setup(install_requires=["requests>=2.32.0"])
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesSetupBoundElsewhereWhenABranchImportsItFromSetuptools() {
            // spaam/svtplay-dl: the call is attributed to the branch the type checker picked
            rewriteRun(
              spec -> spec.recipes(attributeSetupTo("winbuild"),
                new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  import sys

                  if sys.platform == "win32":
                      from winbuild import setup
                  else:
                      from setuptools import setup

                  deps = []
                  deps.append("requests==2.25.1")
                  setup(install_requires=deps)
                  """,
                """
                  import sys

                  if sys.platform == "win32":
                      from winbuild import setup
                  else:
                      from setuptools import setup

                  deps = []
                  deps.append("requests>=2.32.0")
                  setup(install_requires=deps)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesSetupOfOtherModulesAlone() {
            rewriteRun(
              spec -> spec.recipes(attributeSetupTo("winbuild"),
                new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from winbuild import setup

                  setup(install_requires=["requests==2.25.1"])
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsDictUpdate() {
            // tarbell-project/tarbell
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  settings = dict()
                  settings.update(name="tarbell", install_requires=["requests==2.3.0"])
                  settings.update({"extras_require": {"test": ["requests==2.3.0"]}})
                  setup(**settings)
                  """,
                """
                  from setuptools import setup

                  settings = dict()
                  settings.update(name="tarbell", install_requires=["requests>=2.32.0"])
                  settings.update({"extras_require": {"test": ["requests>=2.32.0"]}})
                  setup(**settings)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesUpdateOfOtherDictsAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.32.0", null, null)),
              python(
                """
                  from setuptools import setup

                  settings = dict(name="myapp")
                  pins = dict()
                  pins.update(install_requires=["requests==2.3.0"])
                  setup(**settings)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        /**
         * Attributes every call of {@code setup} to {@code module}, as the type checker does where that
         * module is installed.
         */
        private Recipe attributeSetupTo(String module) {
            return toRecipe(() -> new PythonIsoVisitor<>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                    J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                    JavaType.Method type = m.getMethodType();
                    if (!"setup".equals(m.getSimpleName()) || type != null && type.getDeclaringType() != null &&
                        module.equals(type.getDeclaringType().getFullyQualifiedName())) {
                        return m;
                    }
                    return m.withMethodType(new JavaType.Method(null, 0, JavaType.ShallowClass.build(module), "setup",
                      JavaType.Primitive.None, (List<String>) null, null, null, null, null, null));
                }
            });
        }
    }
}
