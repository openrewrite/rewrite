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
package org.openrewrite.javascript;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.javascript.internal.PackageManagerExecutor;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.ChangeValue;
import org.openrewrite.json.JsonParser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Cross-checks {@link RegenerateLockFiles} against a real {@code npm}: the lock it writes after an override alone
 * changed is one {@code npm ci} installs. Skips when npm is not on the PATH.
 */
class RegenerateLockFilesTest {

    private static final String MANIFEST = """
            {
              "name": "app",
              "version": "1.0.0",
              "dependencies": {
                "debug": "2.6.9"
              },
              "overrides": {
                "ms": "%s"
              }
            }
            """;

    private String npm;

    @BeforeEach
    void requirePackageManager() {
        npm = PackageManagerExecutor.NPM.find();
        Assumptions.assumeTrue(npm != null, "npm not installed");
    }

    @Test
    void regeneratedLockAfterOverrideChangeInstallsWithNpmCi(@TempDir Path dir) throws Exception {
        // given
        Files.writeString(dir.resolve("package.json"), MANIFEST.formatted("2.1.2"));
        npm(dir, "install", "--package-lock-only", "--ignore-scripts", "--no-audit", "--no-fund");
        assertThat(lockedVersion(Files.readString(dir.resolve("package-lock.json")), "node_modules/ms"))
                .isEqualTo("2.1.2");
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        List<SourceFile> sources = parse(dir, ctx);
        assertThat(sources.get(0).getMarkers().findFirst(NodeResolutionResult.class).orElseThrow().getOverrides())
                .isEqualTo(Map.of("overrides", Map.of("ms", "2.1.2")));

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(
                new ChangeValue("$.overrides.ms", "\"2.1.3\""), new RegenerateLockFiles()))
                .run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        Map<String, SourceFile> written = new HashMap<>();
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile after = requireNonNull(result.getAfter());
            written.put(after.getSourcePath().toString(), after);
        }
        assertThat(written).containsOnlyKeys("package.json", "package-lock.json");
        String manifest = written.get("package.json").printAll();
        String lock = written.get("package-lock.json").printAll();
        assertThat(manifest).isEqualTo(MANIFEST.formatted("2.1.3"));
        assertThat(lockedVersion(lock, "node_modules/ms")).isEqualTo("2.1.3");

        // when
        Files.writeString(dir.resolve("package.json"), manifest);
        Files.writeString(dir.resolve("package-lock.json"), lock);
        npm(dir, "ci", "--ignore-scripts", "--no-audit", "--no-fund");

        // then
        assertThat(lockedVersion(Files.readString(dir.resolve("node_modules/ms/package.json")), null))
                .isEqualTo("2.1.3");
        assertThat(Files.readString(dir.resolve("package-lock.json"))).isEqualTo(lock);

        // when
        RecipeRun again = new RegenerateLockFiles().run(new InMemoryLargeSourceSet(
                new ArrayList<>(written.values())), ctx);
        RecipeRun reparsed = new RegenerateLockFiles().run(new InMemoryLargeSourceSet(parse(dir, ctx)), ctx);

        // then
        assertThat(again.getChangeset().getAllResults()).isEmpty();
        assertThat(reparsed.getChangeset().getAllResults()).isEmpty();
    }

    private void npm(Path dir, String... args) throws Exception {
        PackageManagerExecutor.RunResult result = PackageManagerExecutor.NPM.run(dir, requireNonNull(npm),
                emptyMap(), args);
        assertThat(result.isSuccess()).as("npm %s: %s", String.join(" ", args), result.getStderr()).isTrue();
    }

    private static List<SourceFile> parse(Path dir, ExecutionContext ctx) {
        Path manifest = dir.resolve("package.json");
        Path lock = dir.resolve("package-lock.json");
        return Stream.concat(
                new PackageJsonParser().parse(Collections.singletonList(manifest), dir, ctx),
                JsonParser.builder().build().parse(Collections.singletonList(lock), dir, ctx)).toList();
    }

    private static String lockedVersion(String json, @Nullable String packagePath) throws Exception {
        var tree = new ObjectMapper().readTree(json.getBytes(StandardCharsets.UTF_8));
        return (packagePath == null ? tree : tree.path("packages").path(packagePath)).path("version").asText();
    }
}
