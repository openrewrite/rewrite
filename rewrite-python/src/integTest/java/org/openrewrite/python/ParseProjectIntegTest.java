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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.json.tree.Json;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.internal.PackageManagerExecutor;
import org.openrewrite.python.rpc.ParseProjectOptions;
import org.openrewrite.python.rpc.PythonRewriteRpc;
import org.openrewrite.text.PlainText;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.tree.ParseError;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integration test for ParseProject RPC functionality.
 * <p>
 * This test verifies that parseProject can:
 * 1. Find Python files in a directory
 * 2. Parse them correctly via RPC
 * 3. Return valid SourceFile objects
 */
class ParseProjectIntegTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void before() {
        PythonRewriteRpc.setFactory(PythonRewriteRpc.builder()
                .log(tempDir.resolve("python-rpc.log"))
                .traceRpcMessages()
        );
    }

    @AfterEach
    void after() throws IOException {
        PythonRewriteRpc.shutdownCurrent();
        // Reset factory to default so other tests don't inherit a log path
        // pointing at this test's (soon-to-be-deleted) temp directory
        PythonRewriteRpc.setFactory(PythonRewriteRpc.builder());
        if (Files.exists(tempDir.resolve("python-rpc.log"))) {
            System.out.println("=== Python RPC Log ===");
            System.out.println(Files.readString(tempDir.resolve("python-rpc.log")));
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void parsesProjectDirectory() throws Exception {
        // Create a project structure
        Path projectDir = tempDir.resolve("project");
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), """
                def main():
                    print("Hello")
                """);

        Files.writeString(projectDir.resolve("utils.py"), """
                def helper():
                    return 42
                """);

        // Parse the project
        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources).hasSize(2);
        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .containsExactlyInAnyOrder("main.py", "utils.py");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void parsesNestedDirectories() throws Exception {
        // Create nested structure
        Path projectDir = tempDir.resolve("nested");
        Path subDir = projectDir.resolve("subpackage");
        Files.createDirectories(subDir);

        Files.writeString(projectDir.resolve("top.py"), "x = 1");
        Files.writeString(subDir.resolve("nested.py"), "y = 2");

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources).hasSize(2);
        // Source paths must be relative to the project directory
        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().toString())
                .containsExactlyInAnyOrder("top.py", "subpackage/nested.py");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void excludesPycacheByDefault() throws Exception {
        Path projectDir = tempDir.resolve("with_cache");
        Path cacheDir = projectDir.resolve("__pycache__");
        Files.createDirectories(cacheDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(cacheDir.resolve("main.cpython-312.pyc"), "# compiled");

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources).hasSize(1);
        assertThat(sources.get(0).getSourcePath().toString()).doesNotContain("__pycache__");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void parsesEmptyDirectory() throws Exception {
        Path projectDir = tempDir.resolve("empty");
        Files.createDirectories(projectDir);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources).isEmpty();
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void parsesEachFileWhenTheCallerTakesIt() throws Exception {
        Path projectDir = tempDir.resolve("lazy");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("a.py"), "x = 1\n");
        Files.writeString(projectDir.resolve("b.py"), "x = 1\n");

        Iterator<SourceFile> sources = client().parseProject(projectDir, new InMemoryExecutionContext()).iterator();
        String first = sources.next().getSourcePath().toString();
        // Only a parse that waits for the caller reads what the file holds once the first has arrived
        Files.writeString(projectDir.resolve("a.py".equals(first) ? "b.py" : "a.py"), "y = 2\n");

        assertThat(sources.next().printAll()).isEqualTo("y = 2\n");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void receivesAFileThatFailsToParseAsAParseError() throws Exception {
        Path projectDir = tempDir.resolve("broken");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("good.py"), "x = 1\n");
        Files.writeString(projectDir.resolve("bad.py"), "def (:\n");

        // The server lists every file as a compilation unit before it knows whether its parse fails
        assertThat(client().parseProject(projectDir, new InMemoryExecutionContext()))
                .filteredOn(ParseError.class::isInstance)
                .extracting(sf -> sf.getSourcePath().toString(), SourceFile::printAll)
                .containsExactly(tuple("bad.py", "def (:\n"));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void keepsNoTreeTheCallerHasTaken() throws Exception {
        Path projectDir = tempDir.resolve("released");
        Files.createDirectories(projectDir);
        for (int i = 0; i < 3; i++) {
            Files.writeString(projectDir.resolve("mod" + i + ".py"), "x = " + i + "\n");
        }

        Iterator<SourceFile> sources = client().parseProject(projectDir, new InMemoryExecutionContext()).iterator();
        WeakReference<SourceFile> first = new WeakReference<>(sources.next());
        while (sources.hasNext()) {
            sources.next();
        }
        for (int i = 0; i < 20 && first.get() != null; i++) {
            System.gc();
            Thread.sleep(50);
        }

        assertThat(first.get()).isNull();
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void parsesAbsolutePath() throws Exception {
        Path projectDir = tempDir.resolve("absolute");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("test.py"), "pass");

        // Use absolute path explicitly
        Path absolutePath = projectDir.toAbsolutePath();

        List<SourceFile> sources = client()
                .parseProject(absolutePath, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources).hasSize(1);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void manifestsPrecedeSources() throws Exception {
        Path pyprojectDir = tempDir.resolve("pyproject_first");
        Files.createDirectories(pyprojectDir);
        Files.writeString(pyprojectDir.resolve("a.py"), "x = 1");
        Files.writeString(pyprojectDir.resolve("b.py"), "y = 2");
        Files.writeString(pyprojectDir.resolve("pyproject.toml"), """
                [project]
                name = "myapp"
                version = "1.0.0"
                """);

        assertThat(client().parseProject(pyprojectDir, new InMemoryExecutionContext()).findFirst())
                .get()
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .isEqualTo("pyproject.toml");

        Path setupPyDir = tempDir.resolve("setup_py_first");
        Files.createDirectories(setupPyDir);
        Files.writeString(setupPyDir.resolve("a.py"), "x = 1");
        Files.writeString(setupPyDir.resolve("setup.py"), """
                from setuptools import setup
                setup(name="myapp", version="1.0.0")
                """);

        assertThat(client().parseProject(setupPyDir, new InMemoryExecutionContext()).findFirst())
                .get()
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .isEqualTo("setup.py");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void includesPyprojectToml() throws Exception {
        Path projectDir = tempDir.resolve("with_pyproject");
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(projectDir.resolve("pyproject.toml"), """
                [project]
                name = "myapp"
                version = "1.0.0"
                dependencies = ["requests>=2.28.0"]
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .contains("main.py", "pyproject.toml");

        SourceFile pyproject = sources.stream()
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("pyproject.toml"))
                .findFirst()
                .orElseThrow();
        assertThat(pyproject).isInstanceOf(Toml.Document.class);
        assertThat(pyproject.getMarkers().findFirst(PythonResolutionResult.class)).isPresent();
    }

    @ParameterizedTest
    @ValueSource(strings = {"uv.lock", "poetry.lock", "pdm.lock"})
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void includesPyprojectLockFile(String lockFileName) throws Exception {
        Path projectDir = tempDir.resolve("with_" + lockFileName.replace('.', '_'));
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(projectDir.resolve("pyproject.toml"), """
                [project]
                name = "myapp"
                version = "1.0.0"
                dependencies = ["requests>=2.28.0"]
                """);
        Files.writeString(projectDir.resolve(lockFileName), """
                [[package]]
                name = "requests"
                version = "2.31.0"
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources)
                .filteredOn(sf -> sf.getSourcePath().getFileName().toString().equals(lockFileName))
                .singleElement()
                .isInstanceOf(Toml.Document.class);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void includesRequirementsTxt() throws Exception {
        Path projectDir = tempDir.resolve("with_requirements");
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(projectDir.resolve("requirements.txt"), """
                requests>=2.28.0
                click>=8.0
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .contains("main.py", "requirements.txt");

        SourceFile reqsTxt = sources.stream()
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("requirements.txt"))
                .findFirst()
                .orElseThrow();
        assertThat(reqsTxt).isInstanceOf(PlainText.class);
        assertThat(reqsTxt.getMarkers().findFirst(PythonResolutionResult.class)).isPresent();
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void includesPipfile() throws Exception {
        Path projectDir = tempDir.resolve("with_pipfile");
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(projectDir.resolve("Pipfile"), """
                [packages]
                requests = ">=2.28.0"
                """);
        Files.writeString(projectDir.resolve("Pipfile.lock"), """
                {
                    "_meta": {"sources": [{"url": "https://pypi.org/simple"}]},
                    "default": {"requests": {"version": "==2.31.0"}},
                    "develop": {}
                }
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .contains("main.py", "Pipfile", "Pipfile.lock");

        SourceFile pipfile = sources.stream()
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("Pipfile"))
                .findFirst()
                .orElseThrow();
        assertThat(pipfile).isInstanceOf(Toml.Document.class);
        assertThat(pipfile.getMarkers().findFirst(PythonResolutionResult.class)).isPresent();

        SourceFile pipfileLock = sources.stream()
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("Pipfile.lock"))
                .findFirst()
                .orElseThrow();
        assertThat(pipfileLock).isInstanceOf(Json.Document.class);
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void pyprojectTomlTakesPriorityOverRequirementsTxt() throws Exception {
        Path projectDir = tempDir.resolve("both_manifests");
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(projectDir.resolve("pyproject.toml"), """
                [project]
                name = "myapp"
                version = "1.0.0"
                dependencies = ["requests>=2.28.0"]
                """);
        Files.writeString(projectDir.resolve("requirements.txt"), """
                requests>=2.28.0
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        // pyproject.toml should be included but not requirements.txt
        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .contains("pyproject.toml")
                .doesNotContain("requirements.txt");
    }


    @Test
    @Timeout(value = 180, unit = TimeUnit.SECONDS)
    void provisionedEnvBacksBothTypesAndMarkers() throws Exception {
        Path projectDir = tempDir.resolve("provisioned");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("pyproject.toml"), """
                [tool.ruff]
                line-length = 100
                """);
        Files.writeString(projectDir.resolve("requirements.txt"), "sortedcontainers==2.4.0\n");
        Files.writeString(projectDir.resolve("requirements-dev.txt"), "six\n");
        // A package the parser's own interpreter lacks, so that only the provisioned env resolves it
        Files.writeString(projectDir.resolve("ranked.py"), """
                from sortedcontainers import SortedList

                class Ranked(SortedList):
                    pass
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        List<JavaType.FullyQualified> supertypes = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration classDecl, Integer p) {
                if (classDecl.getType() != null && classDecl.getType().getSupertype() != null) {
                    supertypes.add(classDecl.getType().getSupertype());
                }
                return classDecl;
            }
        }.visit(sources.stream().filter(s -> s.getSourcePath().endsWith("ranked.py")).findFirst().orElseThrow(), 0);
        assertThat(supertypes).extracting(JavaType.FullyQualified::getFullyQualifiedName)
                .containsExactly("sortedcontainers.sortedlist.SortedList");

        // Both files resolve against the one env, while each names only its own dependencies
        PythonResolutionResult base = marker(sources, "requirements.txt");
        PythonResolutionResult dev = marker(sources, "requirements-dev.txt");
        assertThat(base.getDependencies()).extracting(PythonResolutionResult.Dependency::getName).containsExactly("sortedcontainers");
        assertThat(dev.getDependencies()).extracting(PythonResolutionResult.Dependency::getName).containsExactly("six");
        assertThat(dev.getResolvedDependency("sortedcontainers")).isNotNull()
                .extracting(PythonResolutionResult.ResolvedDependency::getVersion).isEqualTo("2.4.0");
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void requirementsMarkerCarriesPythonRequiresOfSetupPy() throws Exception {
        // huggingface/peft
        Path projectDir = tempDir.resolve("peft");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("pyproject.toml"), """
                [tool.ruff]
                line-length = 119
                """);
        Files.writeString(projectDir.resolve("requirements.txt"), "six\n");
        Files.writeString(projectDir.resolve("setup.py"), """
                from setuptools import find_packages, setup

                setup(
                    name="peft",
                    version="0.18.2.dev0",
                    python_requires=">=3.11.0",
                    install_requires=["six"],
                )
                """);

        List<SourceFile> sources = parseWithEnvOf(projectDir, "six", "1.16.0");

        assertThat(marker(sources, "requirements.txt").getRequiresPython()).isEqualTo(">=3.11.0");
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void setupCfgMarkerCarriesPythonRequiresOfSetupPy() throws Exception {
        // McGill-NLP/llm2vec
        Path projectDir = tempDir.resolve("llm2vec");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("setup.cfg"), """
                # Inside of setup.cfg
                [metadata]
                description-file = README.md
                """);
        Files.writeString(projectDir.resolve("setup.py"), """
                from setuptools import setup, find_packages

                setup(
                    name="llm2vec",
                    python_requires=">=3.8",
                    install_requires=["six"],
                )
                """);

        List<SourceFile> sources = parseWithEnvOf(projectDir, "six", "1.16.0");

        assertThat(marker(sources, "setup.cfg").getRequiresPython()).isEqualTo(">=3.8");
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void setupPyMarkerCarriesItsPythonRequires() throws Exception {
        // huggingface/diffusers
        Path projectDir = tempDir.resolve("diffusers");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("pyproject.toml"), """
                [tool.ruff]
                line-length = 119
                """);
        Files.writeString(projectDir.resolve("setup.py"), """
                from setuptools import find_packages, setup

                setup(
                    name="diffusers",
                    python_requires=">=3.11.0",
                    install_requires=["six"],
                )
                """);

        List<SourceFile> sources = parseWithEnvOf(projectDir, "six", "1.16.0");

        assertThat(marker(sources, "setup.py").getRequiresPython()).isEqualTo(">=3.11.0");
    }

    /**
     * Parses against a venv holding only the named distribution, so that the markers resolve without an install.
     */
    private List<SourceFile> parseWithEnvOf(Path projectDir, String name, String version) throws Exception {
        assumeTrue(PackageManagerExecutor.UV.find() != null, "uv is not installed");
        Path env = tempDir.resolve("env");
        Process venv = new ProcessBuilder(PackageManagerExecutor.UV.find(), "venv", "--python", "3.12", env.toString())
                .redirectErrorStream(true).start();
        assertThat(venv.waitFor()).isZero();
        try (Stream<Path> libs = Files.list(env.resolve("lib"))) {
            Path sitePackages = libs.findFirst().orElseThrow().resolve("site-packages");
            Path distInfo = Files.createDirectories(sitePackages.resolve(name + "-" + version + ".dist-info"));
            Files.writeString(distInfo.resolve("METADATA"),
                    "Metadata-Version: 2.1\nName: " + name + "\nVersion: " + version + "\n");
        }
        return client()
                .parseProject(projectDir, ParseProjectOptions.builder().dependencyPath(env).build(),
                        new InMemoryExecutionContext())
                .collect(toList());
    }

    private static PythonResolutionResult marker(List<SourceFile> sources, String fileName) {
        return sources.stream()
                .filter(s -> s.getSourcePath().getFileName().toString().equals(fileName))
                .findFirst()
                .flatMap(s -> s.getMarkers().findFirst(PythonResolutionResult.class))
                .orElseThrow(() -> new AssertionError("No PythonResolutionResult on " + fileName));
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void includesAllRequirementsTxtFiles() throws Exception {
        Path projectDir = tempDir.resolve("multi_requirements");
        Files.createDirectories(projectDir);

        Files.writeString(projectDir.resolve("main.py"), "x = 1");
        Files.writeString(projectDir.resolve("requirements.txt"), """
                requests>=2.28.0
                """);
        Files.writeString(projectDir.resolve("requirements-dev.txt"), """
                pytest>=7.0
                """);

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        assertThat(sources)
                .extracting(sf -> sf.getSourcePath().getFileName().toString())
                .contains("main.py", "requirements.txt", "requirements-dev.txt");

        SourceFile reqsTxt = sources.stream()
                .filter(s -> s.getSourcePath().getFileName().toString().equals("requirements.txt"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing requirements.txt"));
        SourceFile reqsDevTxt = sources.stream()
                .filter(s -> s.getSourcePath().getFileName().toString().equals("requirements-dev.txt"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing requirements-dev.txt"));

        assertThat(reqsTxt).isInstanceOf(PlainText.class);
        assertThat(reqsDevTxt).isInstanceOf(PlainText.class);

        PythonResolutionResult baseMarker = reqsTxt.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        PythonResolutionResult devMarker = reqsDevTxt.getMarkers().findFirst(PythonResolutionResult.class).orElse(null);
        assertThat(baseMarker).as("PythonResolutionResult marker on requirements.txt").isNotNull();
        assertThat(devMarker).as("PythonResolutionResult marker on requirements-dev.txt").isNotNull();

        // Each file should have its own distinct marker pointing to its own path
        assertThat(baseMarker.getPath()).isEqualTo("requirements.txt");
        assertThat(devMarker.getPath()).isEqualTo("requirements-dev.txt");
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void complexLiteralKeepsOnlyItsSource() throws Exception {
        Path projectDir = tempDir.resolve("complex_literal");
        Files.createDirectories(projectDir);
        Files.writeString(projectDir.resolve("main.py"), "x = 0j\n");

        List<SourceFile> sources = client()
                .parseProject(projectDir, new InMemoryExecutionContext())
                .collect(toList());

        SourceFile main = sources.stream()
                .filter(sf -> sf.getSourcePath().getFileName().toString().equals("main.py"))
                .findFirst()
                .orElseThrow();

        List<J.Literal> literals = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Literal visitLiteral(J.Literal literal, Integer p) {
                literals.add(literal);
                return literal;
            }
        }.visit(main, 0);

        assertThat(literals).hasSize(1);
        assertThat(literals.get(0).getValueSource()).isEqualTo("0j");
        // no JSON number carries a complex, and no primitive names one
        assertThat(literals.get(0).getValue()).isNull();
        assertThat(literals.get(0).getType()).isEqualTo(JavaType.Primitive.None);
    }

    private PythonRewriteRpc client() {
        return PythonRewriteRpc.getOrStart();
    }
}
