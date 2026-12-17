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
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.python.Assertions.python;
import static org.openrewrite.python.Assertions.setupCfg;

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
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              setupCfg(
                """
                  [metadata]
                  name = myapp
                  description = Helpers for pyspark==3.3.2 jobs

                  [options]
                  packages = find:
                  install_requires =
                      requests>=2.28
                      pyspark==3.3.2  # the cluster's version
                      pandas[pyarrow]>=1.5 ; python_version >= "3.8"
                  """,
                """
                  [metadata]
                  name = myapp
                  description = Helpers for pyspark==3.3.2 jobs

                  [options]
                  packages = find:
                  install_requires =
                      requests>=2.28
                      pyspark>=3.5.0  # the cluster's version
                      pandas[pyarrow]>=1.5 ; python_version >= "3.8"
                  """
              )
            );
        }

        @Test
        void keepsExtrasAndEnvironmentMarker() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      PySpark[sql] >= 3.1 ; python_version >= "3.8"
                  """,
                """
                  [options]
                  install_requires =
                      PySpark[sql] >= 3.5.0; python_version >= "3.8"
                  """
              )
            );
        }

        @Test
        void raisesValueOnTheKeyLine() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = pyspark>=3.0,<4
                  tests_require = pyspark==3.2.1
                  setup_requires = setuptools_scm
                  """,
                """
                  [options]
                  install_requires = pyspark>=3.5.0
                  tests_require = pyspark>=3.5.0
                  setup_requires = setuptools_scm
                  """
              )
            );
        }

        @Test
        void raisesEveryExtrasGroupByDefault() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      requests

                  [options.extras_require]
                  test =
                      pytest
                      pyspark>=3.0
                  spark = pyspark>=3.1

                  [options.entry_points]
                  console_scripts =
                      pyspark = myapp.cli:main
                  """,
                """
                  [options]
                  install_requires =
                      requests

                  [options.extras_require]
                  test =
                      pytest
                      pyspark>=3.5.0
                  spark = pyspark>=3.5.0

                  [options.entry_points]
                  console_scripts =
                      pyspark = myapp.cli:main
                  """
              )
            );
        }

        @Test
        void scopeAndGroupNarrowToOneExtra() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "pyspark", ">=3.5.0", "project.optional-dependencies", "test")),
              setupCfg(
                """
                  [options]
                  install_requires =
                      pyspark>=3.0

                  [options.extras_require]
                  test =
                      pyspark>=3.0
                  spark =
                      pyspark>=3.0
                  """,
                """
                  [options]
                  install_requires =
                      pyspark>=3.0

                  [options.extras_require]
                  test =
                      pyspark>=3.5.0
                  spark =
                      pyspark>=3.0
                  """
              )
            );
        }

        @Test
        void projectDependenciesScopeIsInstallRequires() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "pyspark", ">=3.5.0", "project.dependencies", null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      pyspark>=3.0
                  tests_require =
                      pyspark>=3.0

                  [options.extras_require]
                  test = pyspark>=3.0
                  """,
                """
                  [options]
                  install_requires =
                      pyspark>=3.5.0
                  tests_require =
                      pyspark>=3.0

                  [options.extras_require]
                  test = pyspark>=3.0
                  """
              )
            );
        }

        @Test
        void leavesFileReferencesAndOtherSectionsAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires = file: requirements.txt

                  [tool:pytest]
                  install_requires = pyspark==3.0.0
                  """
              )
            );
        }

        @Test
        void leavesConstraintAlreadyAtOrAboveTarget() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              setupCfg(
                """
                  [options]
                  install_requires =
                      pyspark>=3.5.1
                      pyspark-test==0.2.0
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
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup, find_packages

                  setup(
                      name="myapp",
                      description="pyspark==3.3.2 helpers",
                      packages=find_packages(),
                      install_requires=["requests>=2.28", "pyspark==3.3.2"],
                      tests_require=['pyspark>=3.0; python_version >= "3.8"'],
                      setup_requires=["setuptools_scm"],
                      extras_require={
                          "test": ["pytest", "pyspark[sql]>=3.1"],
                          "docs": ["sphinx"],
                      },
                  )
                  """,
                """
                  from setuptools import setup, find_packages

                  setup(
                      name="myapp",
                      description="pyspark==3.3.2 helpers",
                      packages=find_packages(),
                      install_requires=["requests>=2.28", "pyspark>=3.5.0"],
                      tests_require=['pyspark>=3.5.0; python_version >= "3.8"'],
                      setup_requires=["setuptools_scm"],
                      extras_require={
                          "test": ["pytest", "pyspark[sql]>=3.5.0"],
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
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  import setuptools

                  REQUIRED = [
                      "requests",
                      "pyspark>=3.0.0,<3.4",
                  ]
                  TEST_REQUIRED = ["pytest", "pyspark==3.2.0"]
                  EXTRAS = {
                      "spark": ["pyspark>=3.1"],
                  }
                  OTHER = ["pyspark==3.0.0"]

                  setuptools.setup(
                      name="myapp",
                      install_requires=REQUIRED + ["six"],
                      extras_require=dict(test=TEST_REQUIRED, **EXTRAS),
                  )
                  """,
                """
                  import setuptools

                  REQUIRED = [
                      "requests",
                      "pyspark>=3.5.0",
                  ]
                  TEST_REQUIRED = ["pytest", "pyspark>=3.5.0"]
                  EXTRAS = {
                      "spark": ["pyspark>=3.5.0"],
                  }
                  OTHER = ["pyspark==3.0.0"]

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
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup

                  TESTS_REQUIRE = [
                      "pytest",
                      "pyspark>=3.4",  # fixed in 3.4.0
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
                      "pyspark>=3.5.0",  # fixed in 3.4.0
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
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup


                  def run_setup(test_spark):
                      tests_require = ["pytest"]
                      if test_spark:
                          tests_require += ["pyspark==3.0.0"]
                      extras_require = {"plots": ["matplotlib"]}
                      extras_require["test"] = tests_require
                      setup(name="myapp", extras_require=extras_require)
                  """,
                """
                  from setuptools import setup


                  def run_setup(test_spark):
                      tests_require = ["pytest"]
                      if test_spark:
                          tests_require += ["pyspark>=3.5.0"]
                      extras_require = {"plots": ["matplotlib"]}
                      extras_require["test"] = tests_require
                      setup(name="myapp", extras_require=extras_require)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void followsKeywordArgumentsUnpackedIntoSetup() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup_args = dict(
                      name="myapp",
                      install_requires=["pyspark==3.3.0"],
                      extras_require={"test": ["pyspark==3.3.0"]},
                  )
                  more_args = {"tests_require": ["pyspark==3.3.0"], "keywords": ["pyspark==3.3.0"]}

                  if __name__ == "__main__":
                      setup(**setup_args, **more_args)
                  """,
                """
                  from setuptools import setup

                  setup_args = dict(
                      name="myapp",
                      install_requires=["pyspark>=3.5.0"],
                      extras_require={"test": ["pyspark>=3.5.0"]},
                  )
                  more_args = {"tests_require": ["pyspark>=3.5.0"], "keywords": ["pyspark==3.3.0"]}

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
                "pyspark", ">=3.5.0", "project.optional-dependencies", "spark")),
              python(
                """
                  from setuptools import setup

                  SPARK = ["pyspark>=3.0"]
                  TEST = ["pyspark>=3.0"]
                  EXTRAS = {"spark": SPARK, "test": TEST}

                  setup(install_requires=["pyspark>=3.0"], extras_require=EXTRAS)
                  """,
                """
                  from setuptools import setup

                  SPARK = ["pyspark>=3.5.0"]
                  TEST = ["pyspark>=3.0"]
                  EXTRAS = {"spark": SPARK, "test": TEST}

                  setup(install_requires=["pyspark>=3.0"], extras_require=EXTRAS)
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void scopeAndGroupNarrowToOneExtra() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion(
                "pyspark", ">=3.5.0", "project.optional-dependencies", "test")),
              python(
                """
                  from setuptools import setup

                  setup(
                      install_requires=["pyspark>=3.0"],
                      extras_require=dict(test=["pyspark>=3.0"], spark=["pyspark>=3.0"]),
                  )
                  """,
                """
                  from setuptools import setup

                  setup(
                      install_requires=["pyspark>=3.0"],
                      extras_require=dict(test=["pyspark>=3.5.0"], spark=["pyspark>=3.0"]),
                  )
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void raisesTuplesAndLeavesOtherCallsAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup

                  print(["pyspark==3.0.0"])
                  setup(install_requires=("pyspark~=3.3",), python_requires=">=3.8")
                  """,
                """
                  from setuptools import setup

                  print(["pyspark==3.0.0"])
                  setup(install_requires=("pyspark>=3.5.0",), python_requires=">=3.8")
                  """,
                s -> s.path("setup.py")
              )
            );
        }

        @Test
        void leavesRequirementsBuiltAtRuntimeAlone() {
            rewriteRun(
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup

                  VERSION = "3.3.0"

                  setup(
                      install_requires=[
                          "pyspark>=" + VERSION,
                          "pyspark==%s" % VERSION,
                          f"pyspark=={VERSION}",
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
              spec -> spec.recipe(new UpgradeDependencyVersion("pyspark", ">=3.5.0", null, null)),
              python(
                """
                  from setuptools import setup

                  setup(install_requires=["pyspark==3.3.2"])
                  """,
                s -> s.path("tools/make_dist.py")
              )
            );
        }
    }
}
