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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.config.OptionDescriptor;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.internal.RecipeLoader;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.ChangeValue;
import org.openrewrite.json.JsonParser;
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Markup;
import org.openrewrite.marketplace.RecipeClassLoader;
import org.openrewrite.text.FindAndReplace;
import org.openrewrite.text.PlainTextParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.Assertions.dependency;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.packageLock;

/**
 * A recipe that visits the lock before its package.json computes the edit from the scanned package.json; a change an
 * earlier recipe in the run made to it must survive.
 */
class DependencyEditAfterEarlierPackageJsonChangeTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        HttpSender http = request -> new HttpSender.Response(404, new ByteArrayInputStream(new byte[0]), () -> {
        });
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        NodeExecutionContextView.view(ctx).setRegistries(singletonList(
                new NodeRegistry(null, "https://registry.npmjs.org/", null, null, null, null, false, null, true,
                        false)));
        spec.executionContext(ctx);
    }

    @Test
    void removalKeepsScriptChangeMadeEarlierInTheRun() {
        rewriteRun(
                spec -> spec.recipes(
                        new ChangeValue("$.scripts.start", "\"node --enable-source-maps index.js\""),
                        new RemoveDependency("left-pad", null)),
                packageLock(
                        """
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
                        """,
                        """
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
                                "is-number": "^7.0.0"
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
                            }
                          }
                        }
                        """,
                        s -> s.noTrim()
                ),
                packageJson(
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "scripts": {
                            "start": "node -r source-map-support/register index.js"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0",
                            "left-pad": "^1.3.0"
                          }
                        }
                        """,
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "scripts": {
                            "start": "node --enable-source-maps index.js"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        nodeResolutionResult(PackageManager.Npm,
                                dependency("is-number", "^7.0.0"), dependency("left-pad", "^1.3.0"))
                )
        );
    }

    /**
     * An earlier recipe sets the range of the dependency that is then renamed, so the lock has to be written from
     * the range as that recipe left it, whether the project's lock is visited before its package.json or after, and
     * whether the project is the repository's only one or a lock root nested in another project.
     */
    @ParameterizedTest(name = "nested: {0}")
    @ValueSource(booleans = {false, true})
    void renameInstallsTheRangeAnEarlierRecipeSet(boolean nested) {
        String dir = nested ? "backend/" : "";
        String manifest = fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"",
                "\"is-number\": \"^6.0.0\",\n    \"pad-left\": \"^0.0.1\"");
        Map<String, String> before = new LinkedHashMap<>();
        Map<String, String> after = new LinkedHashMap<>();
        before.put(dir + "package.json", manifest);
        after.put(dir + "package.json", manifest.replace("\"pad-left\": \"^0.0.1\"", "\"left-pad\": \"^1.3.0\""));
        before.put(dir + "package-lock.json", fixture("before"));
        after.put(dir + "package-lock.json", fixture("after"));
        if (nested) {
            before.put("package.json", fixture("pkg-before"));
            after.put("package.json", fixture("pkg-before"));
            before.put("package-lock.json", fixture("before"));
            after.put("package-lock.json", fixture("before"));
        }
        Recipe recipe = new CompositeRecipe(Arrays.asList(
                new ChangeValue("$.dependencies.pad-left", "\"^1.3.0\""),
                new ChangeDependency("pad-left", "left-pad", null, null)));

        List<String> failures = new ArrayList<>();
        for (List<String> order : orders(new ArrayList<>(before.keySet()))) {
            ExecutionContext ctx = addLeafRegistry();
            List<SourceFile> sources = new ArrayList<>();
            for (String path : order) {
                sources.add(parse(ctx, path, before.get(path)));
            }
            RecipeRun run = recipe.run(new InMemoryLargeSourceSet(sources), ctx);
            Map<String, String> actual = new LinkedHashMap<>(before);
            for (Result result : run.getChangeset().getAllResults()) {
                SourceFile sf = Objects.requireNonNull(result.getAfter());
                actual.put(sf.getSourcePath().toString(),
                        sf.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED)));
                sf.getMarkers().findFirst(Markup.Warn.class).ifPresent(warn ->
                        failures.add(order + ": " + sf.getSourcePath() + " is warned " + warn.getMessage()));
            }
            for (String path : after.keySet()) {
                if (!after.get(path).equals(actual.get(path))) {
                    failures.add(order + ": " + path + " is\n" + actual.get(path));
                }
            }
            for (NodeLockRegenerationFailures.Row row : run.getDataTableRows(NodeLockRegenerationFailures.class)) {
                failures.add(order + ": " + row.getSourcePath() + " failed to regenerate: " + row.getDetail());
            }
        }
        assertThat(failures).isEmpty();
    }

    @Test
    void aRunWithoutAnotherCycleReportsTheDeferredManifest() {
        String manifest = fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"",
                "\"is-number\": \"^6.0.0\",\n    \"pad-left\": \"^0.0.1\"");
        ExecutionContext ctx = addLeafRegistry();
        Recipe recipe = new CompositeRecipe(Arrays.asList(
                new ChangeValue("$.dependencies.pad-left", "\"^1.3.0\""),
                new ChangeDependency("pad-left", "left-pad", null, null)));
        RecipeRun run = recipe.run(new InMemoryLargeSourceSet(Arrays.asList(
                parse(ctx, "package-lock.json", fixture("before")), parse(ctx, "package.json", manifest))), ctx, 1);
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class))
                .singleElement()
                .satisfies(row -> assertThat(row.getDetail()).contains("a recipe before this one changed package.json"));
        assertThat(run.getChangeset().getAllResults())
                .anySatisfy(result -> assertThat(Objects.requireNonNull(result.getAfter()).getMarkers()
                        .findFirst(Markup.Warn.class)).isPresent());
    }

    @ParameterizedTest(name = "nested: {0}")
    @ValueSource(booleans = {false, true})
    void secondRemovalInstallsTheManifestTheFirstLeft(boolean nested) {
        String dir = nested ? "backend/" : "";
        Map<String, String> before = new LinkedHashMap<>();
        before.put(dir + "package.json", fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"",
                "\"is-number\": \"^6.0.0\",\n    \"left-pad\": \"^1.3.0\""));
        before.put(dir + "package-lock.json", fixture("after"));
        if (nested) {
            before.put("package.json", fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"", ""));
            before.put("package-lock.json", fixture("before"));
        }
        Recipe recipe = new CompositeRecipe(Arrays.asList(
                new RemoveDependency("left-pad", null, null),
                new RemoveDependency("is-number", null, null)));

        List<String> failures = new ArrayList<>();
        Map<String, String> first = null;
        for (List<String> order : orders(new ArrayList<>(before.keySet()))) {
            ExecutionContext ctx = addLeafRegistry();
            List<SourceFile> sources = new ArrayList<>();
            for (String path : order) {
                sources.add(parse(ctx, path, before.get(path)));
            }
            RecipeRun run = recipe.run(new InMemoryLargeSourceSet(sources), ctx);
            Map<String, String> actual = new LinkedHashMap<>(before);
            for (Result result : run.getChangeset().getAllResults()) {
                SourceFile sf = Objects.requireNonNull(result.getAfter());
                actual.put(sf.getSourcePath().toString(),
                        sf.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED)));
                sf.getMarkers().findFirst(Markup.Warn.class).ifPresent(warn ->
                        failures.add(order + ": " + sf.getSourcePath() + " is warned " + warn.getMessage()));
            }
            for (String path : actual.keySet()) {
                if (path.startsWith(dir) && (actual.get(path).contains("left-pad") || actual.get(path).contains("is-number"))) {
                    failures.add(order + ": " + path + " is\n" + actual.get(path));
                }
            }
            if (first == null) {
                first = actual;
            } else if (!first.equals(actual)) {
                failures.add(order + ": differs from the first order: " + actual);
            }
            for (NodeLockRegenerationFailures.Row row : run.getDataTableRows(NodeLockRegenerationFailures.class)) {
                failures.add(order + ": " + row.getSourcePath() + " failed to regenerate: " + row.getDetail());
            }
        }
        assertThat(failures).isEmpty();
    }

    /**
     * A removal from the root manifest, which a project beneath it reads, regenerates that project's lock before an
     * earlier recipe's edit of its manifest is seen. The stale lock is reported, at the end of the run, only if no
     * later cycle regenerates it, as the removal from the project's own manifest does once its import moves.
     */
    @ParameterizedTest(name = "imports move: {0}")
    @ValueSource(booleans = {true, false})
    void lockAnEarlierRecipeLeftStaleIsReportedOnlyIfNoLaterCycleRegeneratesIt(boolean importsMove) {
        Map<String, String> before = new LinkedHashMap<>();
        before.put("package.json", "{\n  \"name\": \"root\",\n  \"dependencies\": {\n    \"left-pad\": \"^1.3.0\"\n  }\n}\n");
        before.put("backend/package.json", fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"",
                "\"is-number\": \"^6.0.0\",\n    \"left-pad\": \"^1.3.0\""));
        before.put("backend/package-lock.json", fixture("after"));
        before.put("backend/src/a.ts", "import pad from 'left-pad';\n");
        List<Recipe> steps = new ArrayList<>();
        steps.add(new ChangeValue("$.dependencies.is-number", "\"6.0.0\""));
        if (importsMove) {
            steps.add(new FindAndReplace("'left-pad'", "'./left-pad'", null, null, null, null, "**/*.ts", null));
        }
        steps.add(new RemoveDependency("left-pad", null, singletonList("left-pad")));
        Recipe recipe = new Recipe() {
            @Override
            public String getDisplayName() {
                return "Edit, then remove once unimported";
            }

            @Override
            public String getDescription() {
                return "Edits package.json, then removes a dependency in the cycle after its imports move.";
            }

            @Override
            public List<Recipe> getRecipeList() {
                return steps;
            }

            @Override
            public boolean causesAnotherCycle() {
                return true;
            }
        };

        List<String> failures = new ArrayList<>();
        int stale = 0;
        for (List<String> order : orders(new ArrayList<>(before.keySet()))) {
            ExecutionContext ctx = addLeafRegistry();
            List<SourceFile> sources = new ArrayList<>();
            for (String path : order) {
                sources.add(path.endsWith(".ts") ?
                        PlainTextParser.builder().build().parse(ctx, before.get(path)).findFirst()
                                .map(t -> (SourceFile) t.withSourcePath(Paths.get(path))).orElseThrow() :
                        parse(ctx, path, before.get(path)));
            }
            RecipeRun run = recipe.run(new InMemoryLargeSourceSet(sources), ctx, 3);
            String lock = before.get("backend/package-lock.json");
            List<String> warnings = new ArrayList<>();
            for (Result result : run.getChangeset().getAllResults()) {
                SourceFile sf = Objects.requireNonNull(result.getAfter());
                if (sf.getSourcePath().toString().equals("backend/package-lock.json")) {
                    lock = sf.printAll();
                }
                sf.getMarkers().findFirst(Markup.Warn.class).ifPresent(warn ->
                        warnings.add(sf.getSourcePath() + " is warned " + warn.getMessage()));
            }
            List<String> rows = new ArrayList<>();
            for (NodeLockRegenerationFailures.Row row : run.getDataTableRows(NodeLockRegenerationFailures.class)) {
                rows.add(row.getSourcePath() + " failed to regenerate: " + row.getDetail());
            }
            if (lock.contains("\"is-number\": \"6.0.0\"") && lock.contains("left-pad") != importsMove) {
                if (!rows.isEmpty() || !warnings.isEmpty()) {
                    failures.add(order + ": the lock was regenerated, yet " + rows + warnings);
                }
            } else {
                stale++;
                if (importsMove || rows.size() != 1 || !rows.get(0).contains("wrote the lock from its earlier revision") ||
                    warnings.size() != 1) {
                    failures.add(order + ": the lock is left stale, reported " + rows + warnings + "\n" + lock);
                }
            }
        }
        assertThat(failures).isEmpty();
        if (!importsMove) {
            assertThat(stale).as("orders whose lock no later cycle regenerates").isPositive();
        }
    }

    @Test
    void removalsFromTwoArtifactsBuildOnEachOther() throws Exception {
        Map<String, String> before = new LinkedHashMap<>();
        before.put("package.json", fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"",
                "\"is-number\": \"^6.0.0\",\n    \"left-pad\": \"^1.3.0\""));
        before.put("package-lock.json", fixture("after"));

        assertThat(outcomesFromTwoArtifacts(before, emptyList(),
                new RemoveDependency("left-pad", null, null),
                new RemoveDependency("is-number", null, null)))
                .allSatisfy(outcome -> assertThat(outcome).doesNotContain("left-pad", "is-number", "warned", "failed"));
    }

    @Test
    void lockLeftStaleByOneArtifactIsRegeneratedByAnother() throws Exception {
        Map<String, String> before = new LinkedHashMap<>();
        // removing left-pad here regenerates the lock below, in some file orders before is-number's change is seen
        before.put("package.json", "{\n  \"name\": \"root\",\n  \"dependencies\": {\n    \"left-pad\": \"^1.3.0\"\n  }\n}\n");
        before.put("backend/package.json", fixture("pkg-before").replace("\"is-number\": \"^6.0.0\"",
                "\"is-number\": \"^6.0.0\",\n    \"left-pad\": \"^1.3.0\""));
        before.put("backend/package-lock.json", fixture("after"));

        assertThat(outcomesFromTwoArtifacts(before,
                singletonList(new ChangeValue("$.dependencies.is-number", "\"6.0.0\"")),
                new RemoveDependency("left-pad", null, null),
                new RegenerateLockFiles()))
                .allSatisfy(outcome -> assertThat(outcome).contains("\"is-number\": \"6.0.0\"")
                        .doesNotContain("left-pad", "warned", "failed"));
    }

    /**
     * What a run leaves in each file order, having checked that it is the same when both recipes come from one artifact.
     */
    private static List<String> outcomesFromTwoArtifacts(Map<String, String> before, List<Recipe> steps, Recipe first,
                                                         Recipe second) throws Exception {
        URL[] artifact = {RemoveDependency.class.getProtectionDomain().getCodeSource().getLocation()};
        ClassLoader host = DependencyEditAfterEarlierPackageJsonChangeTest.class.getClassLoader();
        List<String> outcomes = new ArrayList<>();
        try (RecipeClassLoader one = new RecipeClassLoader(artifact, host);
             RecipeClassLoader other = new RecipeClassLoader(artifact, host)) {
            List<Recipe> fromOne = new ArrayList<>(steps);
            fromOne.addAll(Arrays.asList(first, second));
            List<Recipe> fromTwo = new ArrayList<>(steps);
            fromTwo.addAll(Arrays.asList(loadedBy(one, first), loadedBy(other, second)));
            for (List<String> order : orders(new ArrayList<>(before.keySet()))) {
                String outcome = outcome(before, order, new CompositeRecipe(fromTwo));
                assertThat(outcome).as("%s", order).isEqualTo(outcome(before, order, new CompositeRecipe(fromOne)));
                outcomes.add(outcome);
            }
        }
        return outcomes;
    }

    private static Recipe loadedBy(RecipeClassLoader artifact, Recipe recipe) {
        Map<String, Object> options = new HashMap<>();
        for (OptionDescriptor option : recipe.getDescriptor().getOptions()) {
            options.put(option.getName(), option.getValue());
        }
        Recipe loaded = new RecipeLoader(artifact).load(recipe.getName(), options);
        assertThat(loaded.getClass().getClassLoader()).isSameAs(artifact);
        return loaded;
    }

    private static String outcome(Map<String, String> before, List<String> order, Recipe recipe) {
        ExecutionContext ctx = addLeafRegistry();
        List<SourceFile> sources = new ArrayList<>();
        for (String path : order) {
            sources.add(parse(ctx, path, before.get(path)));
        }
        RecipeRun run = recipe.run(new InMemoryLargeSourceSet(sources), ctx, 3);
        Map<String, String> files = new TreeMap<>(before);
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile sf = Objects.requireNonNull(result.getAfter());
            StringBuilder text = new StringBuilder(
                    sf.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED)));
            for (Markup.Warn warn : sf.getMarkers().findAll(Markup.Warn.class)) {
                text.append("\nwarned: ").append(warn.getMessage());
            }
            files.put(sf.getSourcePath().toString(), text.toString());
        }
        run.getDataTableStore().getRows(NodeLockRegenerationFailures.class.getName(), null)
                .forEach(row -> files.merge("failed", row.toString(), String::concat));
        return files.toString();
    }

    private static Json.Document parse(ExecutionContext ctx, String path, String text) {
        Json.Document doc = (Json.Document) JsonParser.builder().build().parse(ctx, text).findFirst().orElseThrow();
        doc = doc.withSourcePath(Paths.get(path));
        if (path.endsWith("package.json")) {
            doc = doc.withMarkers(doc.getMarkers().add(text.contains("pad-left") ?
                    nodeResolutionResult(PackageManager.Npm, dependency("is-number", "^6.0.0"),
                            dependency("pad-left", "^0.0.1")) :
                    nodeResolutionResult(PackageManager.Npm, dependency("is-number", "^6.0.0"))));
        }
        return doc;
    }

    private static ExecutionContext addLeafRegistry() {
        Map<String, String> routes = new HashMap<>();
        routes.put("https://registry.npmjs.org/left-pad", fixture("http/left-pad"));
        routes.put("https://registry.npmjs.org/left-pad/1.3.0", fixture("http/left-pad-1.3.0"));
        routes.put("https://registry.npmjs.org/is-number", fixture("http/is-number"));
        routes.put("https://registry.npmjs.org/is-number/6.0.0", fixture("http/is-number-6.0.0"));
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(request -> {
            String body = routes.get(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
                    new ByteArrayInputStream((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)), () -> {
            });
        });
        NodeExecutionContextView.view(ctx).setRegistries(singletonList(
                new NodeRegistry(null, "https://registry.npmjs.org/", null, null, null, null, false, null, true,
                        false)));
        return ctx;
    }

    private static List<List<String>> orders(List<String> paths) {
        if (paths.size() <= 1) {
            return singletonList(paths);
        }
        List<List<String>> orders = new ArrayList<>();
        for (int i = 0; i < paths.size(); i++) {
            List<String> rest = new ArrayList<>(paths);
            String first = rest.remove(i);
            for (List<String> tail : orders(rest)) {
                List<String> order = new ArrayList<>();
                order.add(first);
                order.addAll(tail);
                orders.add(order);
            }
        }
        return orders;
    }

    private static String fixture(String name) {
        try (InputStream in = DependencyEditAfterEarlierPackageJsonChangeTest.class.getClassLoader()
                .getResourceAsStream("lock/npm/add-leaf/" + name)) {
            return new String(Objects.requireNonNull(in, name).readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
