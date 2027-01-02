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
package org.openrewrite.python.rpc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ParseWarning;
import org.openrewrite.SourceFile;
import org.openrewrite.python.internal.DependencyManifest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;

class ParseManifestTest {

    @Test
    void requirementsFileWarningCarriesTheProvisioningFailure(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("requirements.txt"), "idna==3.10\n");

        List<SourceFile> parsed = PythonRewriteRpc.parseManifest(tempDir, tempDir,
                DependencyManifest.RequirementsFiles, null, "uv pip install exited with 1: No solution found",
                new InMemoryExecutionContext()).collect(toList());

        assertThat(parsed).singleElement().satisfies(sf ->
                assertThat(sf.getMarkers().findFirst(ParseWarning.class).orElseThrow().getMessage())
                        .endsWith("uv pip install exited with 1: No solution found"));
    }

    @Test
    void pyprojectWarningCarriesTheProvisioningFailure(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("pyproject.toml"), """
                [project]
                name = "my-project"
                version = "1.0.0"
                dependencies = ["idna==3.10"]
                """);

        List<SourceFile> parsed = PythonRewriteRpc.parseManifest(tempDir, tempDir,
                DependencyManifest.choose(tempDir), null, "uv sync exited with 2: network unreachable",
                new InMemoryExecutionContext()).collect(toList());

        assertThat(parsed).singleElement().satisfies(sf ->
                assertThat(sf.getMarkers().findFirst(ParseWarning.class).orElseThrow().getMessage())
                        .endsWith("uv sync exited with 2: network unreachable"));
    }

    @Test
    void parseProjectOptionsCarryAHostsProvisioningFailure() {
        ParseProjectOptions options = ParseProjectOptions.builder()
                .provisionDependencies(false)
                .dependencyFailure("uv sync exited with 2: network unreachable")
                .build();

        assertThat(options.getDependencyFailure()).isEqualTo("uv sync exited with 2: network unreachable");
        assertThat(options.getDependencyPath()).isNull();
    }
}
