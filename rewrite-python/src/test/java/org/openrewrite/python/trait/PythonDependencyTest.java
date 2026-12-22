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
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.python.ChangeDependency;
import org.openrewrite.python.RemoveDependency;
import org.openrewrite.python.UpgradeDependencyVersion;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.Assertions.pyproject;

class PythonDependencyTest implements RewriteTest {

    private static Toml.Document parse(String path, String text) {
        return (Toml.Document) new TomlParser().parseInputs(List.of(Parser.Input.fromString(Path.of(path), text)), null,
          new InMemoryExecutionContext()).findFirst().orElseThrow();
    }

    private static List<String> declarations(Toml.Document doc, PythonDependency.Matcher matcher) {
        return matcher.lower(doc)
          .map(d -> d.getScope() + (d.getGroupName() == null ? "" : "[" + d.getGroupName() + "]") + " " +
                    d.getDeclaredName() + " " + d.getDeclaredVersion())
          .toList();
    }

    private static PythonDependency requirement(String requirement) {
        return new PythonDependency.Matcher().lower(parse("pyproject.toml",
          "[project]\ndependencies = ['''" + requirement + "''']\n")).findFirst().orElseThrow();
    }

    private static String text(PythonDependency dependency) {
        return (String) ((Toml.Literal) dependency.getTree()).getValue();
    }

    private static final String PYPROJECT = """
      [build-system]
      requires = ["hatchling"]

      [project]
      name = "requests"
      keywords = ["requests"]
      dependencies = ["requests[socks]>=2.28 ; python_version < '3.12'", "click"]

      [project.optional-dependencies]
      http = ["httpx~=0.27"]

      [dependency-groups]
      test = ["pytest>=8", {include-group = "lint"}]
      lint = ["ruff==0.6.0"]

      [tool.uv]
      constraint-dependencies = ["urllib3<3"]

      [tool.hatch.envs.docs]
      dependencies = ["mkdocs>=1.6"]

      [tool.deptry.per_rule_ignores]
      DEP002 = ["requests"]

      [tool.pdm.overrides]
      certifi = ">=2024"
      """;

    @Test
    void matchesEveryDeclarationAndNothingElse() {
        assertThat(declarations(parse("pyproject.toml", PYPROJECT), new PythonDependency.Matcher())).containsExactly(
          "build-system.requires hatchling null",
          "project.dependencies requests >=2.28",
          "project.dependencies click null",
          "project.optional-dependencies[http] httpx ~=0.27",
          "dependency-groups[test] pytest >=8",
          "dependency-groups[lint] ruff ==0.6.0",
          "tool.uv.constraint-dependencies urllib3 <3",
          "tool.hatch.envs.docs.dependencies mkdocs >=1.6");
    }

    @Test
    void narrowsToScopeGroupAndPackage() {
        Toml.Document doc = parse("pyproject.toml", PYPROJECT);
        assertThat(declarations(doc, new PythonDependency.Matcher().scope("dependency-groups").groupName("test")))
          .containsExactly("dependency-groups[test] pytest >=8");
        assertThat(declarations(doc, new PythonDependency.Matcher().scope("tool.pdm.overrides")))
          .containsExactly("tool.pdm.overrides certifi >=2024");
        assertThat(declarations(doc, new PythonDependency.Matcher().packageName("HTTPX")))
          .containsExactly("project.optional-dependencies[http] httpx ~=0.27");
    }

    @Test
    void inlineOptionalDependencies() {
        assertThat(declarations(parse("pyproject.toml", """
          [project]
          optional-dependencies = {http = ["httpx"]}
          """), new PythonDependency.Matcher().scope("project.optional-dependencies").groupName("http")))
          .containsExactly("project.optional-dependencies[http] httpx null");
    }

    @Test
    void pipfileEntries() {
        assertThat(declarations(parse("Pipfile", """
          [[source]]
          name = "pypi"

          [packages]
          requests = {version = ">=2.28", extras = ["socks"]}
          mylib = {git = "https://example.com/mylib.git"}

          [dev-packages]
          pytest = "*"

          [requires]
          python_version = "3.12"
          """), new PythonDependency.Matcher())).containsExactly(
          "packages requests >=2.28", "packages mylib null", "dev-packages pytest *");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "requests                                 | requests>=3",
      "requests>=2.28                           | requests>=3",
      "requests[socks] ~= 2.28                  | requests[socks] >=3",
      "requests>=4                              | requests>=3",
      "requests>=2.28; python_version < '3.12'  | requests>=3; python_version < '3.12'"
    })
    void withDeclaredVersion(String before, String after) {
        assertThat(text(requirement(before).withDeclaredVersion("3"))).isEqualTo(after);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
      "requests                                         | httpx",
      "requests[socks]>=2.28                            | httpx[socks]>=2.28",
      "requests >=2.28 ; python_version < '3.12'        | httpx>=2.28; python_version < '3.12'"
    })
    void withDeclaredName(String before, String after) {
        assertThat(text(requirement(before).withDeclaredName("httpx"))).isEqualTo(after);
    }

    @Test
    void unchangedDeclarationIsTheSameTree() {
        PythonDependency dependency = requirement("requests>=3");
        assertThat(dependency.withDeclaredVersion("3").getTree()).isSameAs(dependency.getTree());
        assertThat(dependency.upgradeDeclaredVersion("2").getTree()).isSameAs(dependency.getTree());
    }

    @Test
    void markerWithDoubleQuotesStaysValidToml() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.31", null, null)),
          pyproject(
            """
              [project]
              name = "app"
              dependencies = ['requests>=2.28; python_version < "3.12"']
              """,
            """
              [project]
              name = "app"
              dependencies = ['requests>=2.31; python_version < "3.12"']
              """
          )
        );
    }

    @Test
    void namesThatDeclareNothingAreLeftAlone() {
        String before = """
          [project]
          name = "app"
          keywords = ["requests"]
          dependencies = ["requests>=2.28", "click"]

          [tool.deptry.per_rule_ignores]
          DEP002 = ["requests"]
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("requests", ">=2.31", null, null)),
          pyproject(before, before.replace("requests>=2.28", "requests>=2.31"))
        );
        rewriteRun(
          spec -> spec.recipe(new ChangeDependency("requests", "httpx", null)),
          pyproject(before, before.replace("requests>=2.28", "httpx>=2.28"))
        );
        rewriteRun(
          spec -> spec.recipe(new RemoveDependency("requests", null, null)),
          pyproject(before, before.replace("\"requests>=2.28\", ", ""))
        );
    }
}
