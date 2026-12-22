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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseWarning;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.Dependency;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

class PyProjectTomlParserTest {

    @Test
    void acceptsPyprojectToml() {
        PyProjectTomlParser parser = new PyProjectTomlParser();
        assertThat(parser.accept(Paths.get("pyproject.toml"))).isTrue();
        assertThat(parser.accept(Paths.get("src/pyproject.toml"))).isTrue();
        assertThat(parser.accept(Paths.get("Cargo.toml"))).isFalse();
        assertThat(parser.accept(Paths.get("file.toml"))).isFalse();
    }

    @Test
    void parsesPyprojectTomlWithMarker() {
        String pyprojectToml = """
          [project]
          name = "my-project"
          version = "1.0.0"
          description = "A test project"
          requires-python = ">=3.10"
          dependencies = [
              "requests>=2.28.0",
              "click>=8.0",
          ]
          
          [build-system]
          requires = ["hatchling"]
          build-backend = "hatchling.build"
          """;

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromString(
          Paths.get("pyproject.toml"),
          pyprojectToml
        );
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          null,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        assertThat(parsed.get(0)).isInstanceOf(Toml.Document.class);

        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getName()).isEqualTo("my-project");
        assertThat(marker.getVersion()).isEqualTo("1.0.0");
        assertThat(marker.getDescription()).isEqualTo("A test project");
        assertThat(marker.getRequiresPython()).isEqualTo(">=3.10");
        assertThat(marker.getBuildBackend()).isEqualTo("hatchling.build");

        assertThat(marker.getDependencies()).hasSize(2);
        assertThat(marker.getDependencies().get(0).getName()).isEqualTo("requests");
        assertThat(marker.getDependencies().get(0).getVersionConstraint()).isEqualTo(">=2.28.0");
        assertThat(marker.getDependencies().get(1).getName()).isEqualTo("click");

        assertThat(marker.getBuildRequires()).hasSize(1);
        assertThat(marker.getBuildRequires().get(0).getName()).isEqualTo("hatchling");
    }

    @Test
    void parsesWithResolvedDependencies(@TempDir Path tempDir) throws Exception {
        String pyprojectToml = """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = [
              "requests>=2.28.0",
          ]
          
          [build-system]
          requires = ["hatchling"]
          build-backend = "hatchling.build"
          """;

        String uvLock = """
          version = 1
          requires-python = ">=3.10"
          
          [[package]]
          name = "requests"
          version = "2.31.0"
          source = { registry = "https://pypi.org/simple" }
          dependencies = [
              { name = "certifi", specifier = ">=2017.4.17" },
          ]
          
          [[package]]
          name = "certifi"
          version = "2024.2.2"
          source = { registry = "https://pypi.org/simple" }
          """;

        // Write files to temp directory
        Files.write(tempDir.resolve("pyproject.toml"), pyprojectToml.getBytes());
        Files.write(tempDir.resolve("uv.lock"), uvLock.getBytes());

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromFile(tempDir.resolve("pyproject.toml"));
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          tempDir,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();

        // Check resolved dependencies
        assertThat(marker.getResolvedDependencies()).hasSize(2);
        assertThat(marker.getResolvedDependency("requests")).isNotNull();
        assertThat(marker.getResolvedDependency("requests").getVersion()).isEqualTo("2.31.0");
        assertThat(marker.getResolvedDependency("certifi")).isNotNull();
        assertThat(marker.getResolvedDependency("certifi").getVersion()).isEqualTo("2024.2.2");

        // Check package manager is detected from uv.lock
        assertThat(marker.getPackageManager()).isEqualTo(PythonResolutionResult.PackageManager.Uv);

        // Check declared dependency is linked to resolved
        Dependency requestsDep = marker.getDependencies().get(0);
        assertThat(requestsDep.getName()).isEqualTo("requests");
        assertThat(requestsDep.getResolved()).isNotNull();
        assertThat(requestsDep.getResolved().getVersion()).isEqualTo("2.31.0");
    }

    @Test
    void parsesWithoutLockFile() {
        String pyprojectToml = """
          [project]
          name = "no-lock"
          version = "0.1.0"
          dependencies = ["requests>=2.28.0"]
          """;

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromString(
          Paths.get("pyproject.toml"),
          pyprojectToml
        );
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          null,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getName()).isEqualTo("no-lock");
        assertThat(marker.getPackageManager()).isNull();
        assertThat(marker.getResolvedDependencies()).isEmpty();
    }

    @Test
    void parsesLicenseAndDependencyGroups() {
        String pyprojectToml = """
          [project]
          name = "licensed-project"
          version = "1.0.0"
          license = "Apache-2.0"
          dependencies = ["requests>=2.28.0"]
          
          [dependency-groups]
          dev = ["pytest>=7.0", "mypy>=1.0"]
          test = ["coverage>=7.0"]
          """;

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromString(
          Paths.get("pyproject.toml"),
          pyprojectToml
        );
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          null,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getLicense()).isEqualTo("Apache-2.0");
        assertThat(marker.getDependencyGroups()).hasSize(2);
        assertThat(marker.getDependencyGroups()).containsKeys("dev", "test");
        assertThat(marker.getDependencyGroups().get("dev")).hasSize(2);
    }

    @Test
    void resolvesFromInstalledEnvWithoutLockFile(@TempDir Path tempDir) throws Exception {
        String pyprojectToml = """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = ["click>=8.0"]
          """;
        Files.write(tempDir.resolve("pyproject.toml"), pyprojectToml.getBytes());

        // A provisioned venv whose installed dists are the resolution (no lock file, no uv run).
        Path venv = tempDir.resolve(".venv");
        Path sitePackages = venv.resolve("lib/python3.12/site-packages");
        Files.createDirectories(sitePackages.resolve("click-8.1.7.dist-info"));
        Files.createDirectories(sitePackages.resolve("colorama-0.4.6.dist-info"));

        PyProjectTomlParser parser = new PyProjectTomlParser(venv);
        Parser.Input input = Parser.Input.fromFile(tempDir.resolve("pyproject.toml"));
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          tempDir,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getResolvedDependencies())
          .extracting(r -> r.getName() + "==" + r.getVersion())
          .containsExactly("click==8.1.7", "colorama==0.4.6");

        // The declared dependency links to its resolved entry.
        Dependency click = marker.getDependencies().get(0);
        assertThat(click.getResolved()).isNotNull();
        assertThat(click.getResolved().getVersion()).isEqualTo("8.1.7");
    }

    @Test
    void skipsUvResolutionWhenPoetryLockExists(@TempDir Path tempDir) throws Exception {
        String pyprojectToml = """
          [project]
          name = "poetry-managed"
          version = "1.0.0"
          dependencies = ["requests>=2.28.0"]
          """;

        Files.write(tempDir.resolve("pyproject.toml"), pyprojectToml.getBytes());
        Files.write(tempDir.resolve("poetry.lock"), "".getBytes());

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromFile(tempDir.resolve("pyproject.toml"));
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          tempDir,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getResolvedDependencies()).isEmpty();
    }

    @Test
    void skipsUvResolutionWhenPdmLockExists(@TempDir Path tempDir) throws Exception {
        String pyprojectToml = """
          [project]
          name = "pdm-managed"
          version = "1.0.0"
          dependencies = ["requests>=2.28.0"]
          """;

        Files.write(tempDir.resolve("pyproject.toml"), pyprojectToml.getBytes());
        Files.write(tempDir.resolve("pdm.lock"), "".getBytes());

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromFile(tempDir.resolve("pyproject.toml"));
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          tempDir,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getResolvedDependencies()).isEmpty();
    }

    @Test
    void skipsUvResolutionWhenPoetryToolSectionDetected(@TempDir Path tempDir) throws Exception {
        String pyprojectToml = """
          [project]
          name = "poetry-tool"
          version = "1.0.0"
          dependencies = ["requests>=2.28.0"]

          [tool.poetry]
          name = "poetry-tool"
          """;

        Files.write(tempDir.resolve("pyproject.toml"), pyprojectToml.getBytes());

        PyProjectTomlParser parser = new PyProjectTomlParser();
        Parser.Input input = Parser.Input.fromFile(tempDir.resolve("pyproject.toml"));
        List<SourceFile> parsed = parser.parseInputs(
          singletonList(input),
          tempDir,
          new InMemoryExecutionContext(Throwable::printStackTrace)
        ).collect(toList());

        assertThat(parsed).hasSize(1);
        Toml.Document doc = (Toml.Document) parsed.get(0);
        PythonResolutionResult marker = doc.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(marker).isNotNull();
        assertThat(marker.getResolvedDependencies()).isEmpty();
        assertThat(marker.getPackageManager()).isEqualTo(PythonResolutionResult.PackageManager.Poetry);
    }

    @Test
    void unresolvedDependenciesCarryAParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = ["idna==3.10", "certifi>=2024.8.30"]
          """);

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        PythonResolutionResult marker = parsed.getMarkers().findFirst(PythonResolutionResult.class).orElseThrow();
        assertThat(marker.getDependencies())
          .extracting(d -> d.getName() + d.getVersionConstraint())
          .containsExactly("idna==3.10", "certifi>=2024.8.30");
        assertThat(marker.getResolvedDependencies()).isEmpty();
        assertThat(parsed.getMarkers().findFirst(ParseWarning.class).orElseThrow().getMessage())
          .contains("could not be provisioned", "declared-only");
    }

    @Test
    void parseWarningCarriesTheProvisioningFailure(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = ["idna==3.10"]
          """);

        SourceFile parsed = parse(new PyProjectTomlParser(null, "uv pip install exited with 1: No solution found"), tempDir);

        assertThat(parsed.getMarkers().findFirst(ParseWarning.class).orElseThrow().getMessage())
          .contains("declared-only")
          .endsWith("uv pip install exited with 1: No solution found");
    }

    @Test
    void optionalDependenciesAloneStillWarnWhenUnresolved(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"

          [project.optional-dependencies]
          dev = ["pytest>=8"]
          """);

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        assertThat(parsed.getMarkers().findFirst(ParseWarning.class)).isPresent();
    }

    @Test
    void noDependenciesNoParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"
          """);

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        assertThat(parsed.getMarkers().findFirst(PythonResolutionResult.class)).isPresent();
        assertThat(parsed.getMarkers().findFirst(ParseWarning.class)).isEmpty();
    }

    @Test
    void resolvedFromTheEnvNoParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = ["click>=8.0"]
          """);
        Path venv = tempDir.resolve(".venv");
        Files.createDirectories(venv.resolve("lib/python3.12/site-packages/click-8.1.7.dist-info"));

        SourceFile parsed = parse(new PyProjectTomlParser(venv, "ignored, the env resolved"), tempDir);

        assertThat(parsed.getMarkers().findFirst(PythonResolutionResult.class).orElseThrow().getResolvedDependencies())
          .isNotEmpty();
        assertThat(parsed.getMarkers().findFirst(ParseWarning.class)).isEmpty();
    }

    @Test
    void anEmptyEnvWarnsThatItHoldsNothing(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = ["click>=8.0"]
          """);
        Path venv = tempDir.resolve(".venv");
        Files.createDirectories(venv.resolve("lib/python3.12/site-packages"));

        SourceFile parsed = parse(new PyProjectTomlParser(venv), tempDir);

        assertThat(parsed.getMarkers().findFirst(ParseWarning.class).orElseThrow().getMessage())
          .contains("holds no installed distributions");
    }

    @Test
    void anEmptyLockFileStaysAuthoritativeWithoutAParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [project]
          name = "my-project"
          version = "1.0.0"
          dependencies = ["requests>=2.28.0"]
          """);
        Files.writeString(tempDir.resolve("uv.lock"), "");

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        assertThat(parsed.getMarkers().findFirst(PythonResolutionResult.class)).isPresent();
        assertThat(parsed.getMarkers().findFirst(ParseWarning.class)).isEmpty();
    }

    @Test
    void poetryDependenciesWithoutALockCarryAParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [tool.poetry]
          name = "my-project"
          version = "1.0.0"

          [tool.poetry.dependencies]
          python = "^3.10"
          requests = "^2"
          """);

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        PythonResolutionResult marker = parsed.getMarkers().findFirst(PythonResolutionResult.class).orElseThrow();
        assertThat(marker.getPackageManager()).isEqualTo(PythonResolutionResult.PackageManager.Poetry);
        assertThat(parsed.getMarkers().findFirst(ParseWarning.class).orElseThrow().getMessage())
          .contains("declared-only");
    }

    @Test
    void poetryGroupDependenciesWithoutALockCarryAParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [tool.poetry]
          name = "my-project"
          version = "1.0.0"

          [tool.poetry.dependencies]
          python = "^3.10"

          [tool.poetry.group.dev]
          dependencies = { pytest = "^8" }
          """);

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        assertThat(parsed.getMarkers().findFirst(ParseWarning.class)).isPresent();
    }

    @Test
    void poetryDeclaringOnlyPythonNoParseWarning(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
          [tool.poetry]
          name = "my-project"
          version = "1.0.0"

          [tool.poetry.dependencies]
          python = "^3.10"
          """);

        SourceFile parsed = parse(new PyProjectTomlParser((Path) null), tempDir);

        assertThat(parsed.getMarkers().findFirst(PythonResolutionResult.class)).isPresent();
        assertThat(parsed.getMarkers().findFirst(ParseWarning.class)).isEmpty();
    }

    private static SourceFile parse(PyProjectTomlParser parser, Path dir) {
        return parser.parseInputs(singletonList(Parser.Input.fromFile(dir.resolve("pyproject.toml"))), dir,
          new InMemoryExecutionContext(Throwable::printStackTrace)).findFirst().orElseThrow();
    }

    @Test
    void builderCreatesDslName() {
        PyProjectTomlParser.Builder builder = PyProjectTomlParser.builder();
        assertThat(builder.getDslName()).isEqualTo("pyproject.toml");
        assertThat(builder.build()).isInstanceOf(PyProjectTomlParser.class);
    }
}
