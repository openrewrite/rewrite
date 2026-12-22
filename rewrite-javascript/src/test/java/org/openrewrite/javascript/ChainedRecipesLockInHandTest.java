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

import org.junit.jupiter.api.Test;
import org.junitpioneer.jupiter.ExpectedToFail;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.ChangeValue;
import org.openrewrite.json.JsonParser;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainTextParser;

import java.io.ByteArrayInputStream;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two recipes chained in one run must leave the files as running the first and then the second, in two runs, does.
 * The second regenerates the lock, so it has to start from the lock and the files it reads as the first left them.
 */
class ChainedRecipesLockInHandTest {

    private static final String MIRROR = "https://mirror.example.com/is-number/-/is-number-7.0.0.tgz";

    private static final String LOCK = """
            {
              "name": "app",
              "version": "1.0.0",
              "lockfileVersion": 3,
              "requires": true,
              "packages": {
                "": {
                  "name": "app",
                  "version": "1.0.0",
                  "dependencies": {
                    "is-number": "^7.0.0",
                    "left-pad": "^1.3.0"
                  }
                },
                "node_modules/is-number": {
                  "version": "7.0.0",
                  "resolved": "https://registry.npmjs.org/is-number/-/is-number-7.0.0.tgz",
                  "integrity": "sha512-41Cifkg6e8TylSpdtTpeLVMqvSBEVzTttHvERD741+pnZ8ANv0004MRL43QKPDlK9cGvNp6NZWZUBlbGXYxxng==",
                  "license": "MIT",
                  "engines": {
                    "node": ">=0.12.0"
                  }
                },
                "node_modules/left-pad": {
                  "version": "1.3.0",
                  "resolved": "https://registry.npmjs.org/left-pad/-/left-pad-1.3.0.tgz",
                  "integrity": "sha512-XI5MPzVNApjAyhQzphX8BkmKsKUxD4LdyK24iZeQEU5Q1iQ9Ge4q7QkEvDdQjpGEXVT/cDgiFSjW2NTFKxnIr8oA==",
                  "deprecated": "use String.prototype.padStart()",
                  "license": "WTFPL"
                }
              }
            }
            """;

    private static final String MANIFEST = """
            {
              "name": "app",
              "version": "1.0.0",
              "dependencies": {
                "is-number": "^7.0.0",
                "left-pad": "^1.3.0"
              }
            }
            """;

    @ExpectedToFail("the lock is regenerated from its scan-time text, not the lock in hand")
    @Test
    void lockEditOfAnEarlierRecipeSurvivesRegeneration() {
        Recipe repoint = new ChangeValue("$.packages['node_modules/is-number'].resolved", "\"" + MIRROR + "\"");
        Map<String, String> before = project();

        Map<String, String> chained = chained(before, repoint, new RemoveDependency("left-pad", null, null));
        Map<String, String> sequential = sequential(before, repoint, new RemoveDependency("left-pad", null, null));

        assertThat(sequential.get("package-lock.json")).contains(MIRROR).doesNotContain("left-pad");
        assertThat(chained).isEqualTo(sequential);
    }

    @ExpectedToFail("the regeneration reads .npmrc as scanned, not as an earlier recipe left it")
    @Test
    void npmrcEditOfAnEarlierRecipeReachesTheLock() {
        Recipe downgrade = new FindAndReplace("lockfile-version=3", "lockfile-version=2", null, null, null, null,
                ".npmrc", null);
        Map<String, String> before = new LinkedHashMap<>();
        before.put(".npmrc", "lockfile-version=3\n");
        before.putAll(project());

        Map<String, String> chained = chained(before, downgrade, new RemoveDependency("left-pad", null, null));
        Map<String, String> sequential = sequential(before, downgrade, new RemoveDependency("left-pad", null, null));

        assertThat(sequential.get("package-lock.json")).contains("\"lockfileVersion\": 2");
        assertThat(chained).isEqualTo(sequential);
    }

    private static Map<String, String> project() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("package-lock.json", LOCK);
        files.put("package.json", MANIFEST);
        return files;
    }

    private static Map<String, String> chained(Map<String, String> before, Recipe first, Recipe second) {
        ExecutionContext ctx = ctx();
        return run(new CompositeRecipe(Arrays.asList(first, second)), parse(ctx, before), ctx);
    }

    private static Map<String, String> sequential(Map<String, String> before, Recipe first, Recipe second) {
        ExecutionContext ctx = ctx();
        List<SourceFile> sources = parse(ctx, before);
        RecipeRun run = first.run(new InMemoryLargeSourceSet(sources), ctx);
        Map<Path, SourceFile> after = new LinkedHashMap<>();
        for (SourceFile sf : sources) {
            after.put(sf.getSourcePath(), sf);
        }
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile sf = Objects.requireNonNull(result.getAfter());
            after.put(sf.getSourcePath(), sf);
        }
        return run(second, new ArrayList<>(after.values()), ctx());
    }

    private static Map<String, String> run(Recipe recipe, List<SourceFile> sources, ExecutionContext ctx) {
        RecipeRun run = recipe.run(new InMemoryLargeSourceSet(sources), ctx);
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        Map<String, String> files = new TreeMap<>();
        for (SourceFile sf : sources) {
            files.put(sf.getSourcePath().toString(), print(sf));
        }
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile sf = Objects.requireNonNull(result.getAfter());
            files.put(sf.getSourcePath().toString(), print(sf));
        }
        return files;
    }

    private static String print(SourceFile sf) {
        return sf.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED));
    }

    private static List<SourceFile> parse(ExecutionContext ctx, Map<String, String> files) {
        List<SourceFile> sources = new ArrayList<>();
        for (Map.Entry<String, String> file : files.entrySet()) {
            String path = file.getKey();
            SourceFile sf = path.endsWith(".json") ?
                    JsonParser.builder().build().parse(ctx, file.getValue()).findFirst().orElseThrow() :
                    PlainTextParser.builder().build().parse(ctx, file.getValue()).findFirst().orElseThrow();
            sf = sf.withSourcePath(Paths.get(path));
            if ("package.json".equals(path)) {
                sf = sf.withMarkers(sf.getMarkers().add(marker()));
            }
            sources.add(sf);
        }
        return sources;
    }

    private static NodeResolutionResult marker() {
        return Assertions.nodeResolutionResult(PackageManager.Npm,
                Assertions.dependency("is-number", "^7.0.0"), Assertions.dependency("left-pad", "^1.3.0"));
    }

    private static ExecutionContext ctx() {
        HttpSender http = request -> new HttpSender.Response(404, new ByteArrayInputStream(new byte[0]), () -> {
        });
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        NodeExecutionContextView.view(ctx).setRegistries(singletonList(
                new NodeRegistry(null, "https://registry.npmjs.org/", null, null, null, null, false, null, true,
                        false)));
        return ctx;
    }
}
