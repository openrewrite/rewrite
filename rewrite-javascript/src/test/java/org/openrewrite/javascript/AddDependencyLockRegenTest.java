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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.Result;
import org.openrewrite.SourceFile;
import org.openrewrite.json.JsonParser;
import org.openrewrite.json.tree.Json;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.RecipeRun;
import org.openrewrite.text.PlainText;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.internal.lock.npm.NpmRelease;
import org.openrewrite.javascript.internal.lock.npm.NpmReleases;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.marker.NodeRuntime;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.marker.Markup;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.joining;
import static java.util.Objects.requireNonNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.openrewrite.javascript.Assertions.dependency;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.packageLock;
import static org.openrewrite.javascript.Assertions.pnpmLock;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * {@link AddDependency} lock regeneration without a package manager: a leaf add is written into the lock byte for
 * byte; a closure-changing add fails loud, both files warned and a {@link NodeLockRegenerationFailures} row written.
 */
class AddDependencyLockRegenTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        // the dependency recipes keep a lock's verdict for the next cycle when the edits it installs are visited first
        spec.recipeQualityValidation(RecipeQualityValidation.builder().executionContextUnchanged(false).build());
    }

    private ExecutionContext ctx;
    private final Map<String, String> routes = new HashMap<>();

    @BeforeEach
    void setUp() {
        routes.clear();
        HttpSender http = request -> {
            String body = routes.get(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
                    new ByteArrayInputStream((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)), () -> {
            });
        };
        ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        NodeExecutionContextView.view(ctx).setRegistries(singletonList(
                new NodeRegistry(null, "https://registry.npmjs.org/", null, null, null, null, false, null, true,
                        false)));
    }

    @Test
    void leafAddRegeneratesLockByteExact() {
        routes.put("https://registry.npmjs.org/left-pad", resource("lock/npm/add-leaf/http/left-pad"));
        routes.put("https://registry.npmjs.org/left-pad/1.3.0", resource("lock/npm/add-leaf/http/left-pad-1.3.0"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("left-pad", "^1.3.0", "dependencies"))
                        .executionContext(ctx),
                packageJson(resource("lock/npm/add-leaf/pkg-before"), null,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-number", "6.0.0")),
                        s -> s.after(actual -> {
                            assertThat(actual).contains("\"left-pad\": \"^1.3.0\"");
                            return actual;
                        })),
                packageLock(resource("lock/npm/add-leaf/before"), resource("lock/npm/add-leaf/after"),
                        s -> s.noTrim())
        );
    }

    /**
     * npm before 10.8.0 writes the new entry without its license (lock/npm/add-leaf): the lock is the one the npm that
     * built the LST writes, as its {@link NodeRuntime} names it. A release the engine does not reproduce yet is
     * cannot-know, so each case runs once {@code PROVEN} holds it.
     */
    @ParameterizedTest
    @ValueSource(strings = {"10.7.0", "10.8.0"})
    void theNpmReleaseThatBuiltTheLstWritesTheLock(String release) {
        assumeTrue(NpmReleases.isProven(NpmRelease.of(release)), "npm " + release + " is not reproduced yet");
        String lock = editOverOwnBefore("add-leaf", NpmRelease.of(release));
        routes.put("https://registry.npmjs.org/left-pad", resource("lock/npm/add-leaf/http/left-pad"));
        routes.put("https://registry.npmjs.org/left-pad/1.3.0", resource("lock/npm/add-leaf/http/left-pad-1.3.0"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("left-pad", "^1.3.0", "dependencies")).executionContext(ctx),
                packageJson(resource("lock/npm/add-leaf/pkg-before"), null,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-number", "6.0.0")),
                        s -> s.markers(new NodeRuntime(Tree.randomId(), "v24.21.0", "darwin", "arm64", null,
                                PackageManager.Npm, release)).after(actual -> {
                            assertThat(actual).contains("\"left-pad\": \"^1.3.0\"");
                            return actual;
                        })),
                packageLock(resource("lock/npm/add-leaf/before"), resource(lock), s -> s.noTrim())
        );
    }

    // the lock npm `release` wrote for an npm scenario's edit over the scenario's own before lock, by the scenario's
    // releases files: its after for the releases of its recorded outcome, else a release/<first>/ outcome's cross
    private static String editOverOwnBefore(String scenario, NpmRelease release) {
        String root = "lock/npm/" + scenario + "/";
        if (inRanges(resource(root + "releases"), release)) {
            return root + "after";
        }
        try {
            URL outcomes = requireNonNull(AddDependencyLockRegenTest.class.getClassLoader().getResource(root + "release"));
            for (File outcome : requireNonNull(new File(outcomes.toURI()).listFiles(File::isDirectory))) {
                String dir = root + "release/" + outcome.getName() + "/";
                if (inRanges(resource(dir + "releases"), release)) {
                    return dir + "cross";
                }
            }
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException(scenario + " records no outcome of npm " + release);
    }

    // "10.0.0 - 10.9.9" or "12.0.0", one a line
    private static boolean inRanges(String releases, NpmRelease release) {
        for (String line : releases.split("\n")) {
            String[] range = line.trim().split("\\s+-\\s+");
            if (!range[0].isEmpty() && release.compareTo(NpmRelease.of(range[0])) >= 0 &&
                release.compareTo(NpmRelease.of(range[range.length - 1])) <= 0) {
                return true;
            }
        }
        return false;
    }

    // recorded with bun 1.3.10 (lock/bun/open-env-registry): the scan keeps the .env beside bun.lock, and bun's
    // install takes NPM_CONFIG_REGISTRY from it
    @Test
    void aBunProjectsEnvFileNamesTheRegistryItsLockIsWrittenFrom() {
        String scenario = "lock/bun/open-env-registry/";
        routes.put("https://registry.npmmirror.com/is-number", resource(scenario + "http/is-number"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("is-number", "7.0.0", "dependencies")).executionContext(ctx),
                packageJson(resource(scenario + "pkg-before"), null,
                        nodeResolutionResult(PackageManager.Bun, dependency("ms", "2.1.3")), s -> s.after(actual -> {
                            assertThat(actual).contains("\"is-number\": \"7.0.0\"");
                            return actual;
                        })),
                text(resource(scenario + "tree/.env"), s -> s.path(".env").noTrim()),
                text(resource(scenario + "before"), resource(scenario + "after"), s -> s.path("bun.lock").noTrim())
        );
    }

    // recorded with npm 11.17.0 (lock/npm/open-yarn-lock-incremental), which rewrites the yarn.lock beside its lock
    @Test
    void anNpmProjectsYarnLockIsRewrittenAsNpmRewritesIt() {
        String scenario = "lock/npm/open-yarn-lock-incremental/";
        routes.put("https://registry.npmjs.org/kind-of", resource(scenario + "http/kind-of"));
        routes.put("https://registry.npmjs.org/kind-of/6.0.3", resource(scenario + "http/kind-of-6.0.3"));

        rewriteRun(
                // package.json and package-lock.json visited before yarn.lock: the first cycle keeps what npm reads
                // of yarn.lock, the second tries the lock with it, the third writes all three
                spec -> spec.recipe(new AddDependency("kind-of", "^6.0.0", "dependencies")).executionContext(ctx)
                        .cycles(3).expectedCyclesThatMakeChanges(1),
                packageJson(resource(scenario + "pkg-before"), null,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.1")),
                                s -> s.after(actual -> {
                            assertThat(actual).contains("kind-of").doesNotContain("lock regeneration failed");
                            return actual;
                        })),
                packageLock(resource(scenario + "before"), resource(scenario + "after"), s -> s.noTrim()),
                text(resource(scenario + "before-yarn"), resource(scenario + "after-yarn"),
                        s -> s.path("yarn.lock").noTrim())
        );
    }

    // npm's parse of yarn.lock is kept at its visit, so every visit order writes both locks and the manifest together
    @Test
    void anNpmProjectsYarnLockIsRewrittenInEveryVisitOrder() {
        String scenario = "lock/npm/open-yarn-lock-incremental/";
        routes.put("https://registry.npmjs.org/kind-of", resource(scenario + "http/kind-of"));
        routes.put("https://registry.npmjs.org/kind-of/6.0.3", resource(scenario + "http/kind-of-6.0.3"));
        Json.Document manifest = (Json.Document) JsonParser.builder().build()
                .parse(ctx, resource(scenario + "pkg-before")).findFirst().orElseThrow();
        SourceFile pkg = manifest.withSourcePath(Paths.get("package.json")).withMarkers(manifest.getMarkers()
                .add(nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.1"))));
        SourceFile lock = JsonParser.builder().build().parse(ctx, resource(scenario + "before")).findFirst()
                .orElseThrow().withSourcePath(Paths.get("package-lock.json"));
        SourceFile yarn = PlainText.builder().sourcePath(Paths.get("yarn.lock")).text(resource(scenario + "before-yarn"))
                .build();
        for (List<SourceFile> order : orders(Arrays.asList(pkg, lock, yarn))) {
            String visited = order.stream().map(file -> file.getSourcePath().toString()).collect(joining(", "));
            RecipeRun run = new AddDependency("kind-of", "^6.0.0", "dependencies")
                    .run(new InMemoryLargeSourceSet(order), ctx);
            Map<String, String> written = new HashMap<>();
            for (Result result : run.getChangeset().getAllResults()) {
                SourceFile after = requireNonNull(result.getAfter());
                written.put(after.getSourcePath().toString(), after.printAll());
            }
            assertThat(written.get("package.json")).as(visited).contains("kind-of")
                    .doesNotContain("lock regeneration failed");
            assertThat(written.get("package-lock.json")).as(visited).isEqualTo(resource(scenario + "after"));
            assertThat(written.get("yarn.lock")).as(visited).isEqualTo(resource(scenario + "after-yarn"));
            assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).as(visited).isEmpty();
        }
    }

    private static List<List<SourceFile>> orders(List<SourceFile> files) {
        if (files.size() <= 1) {
            return singletonList(files);
        }
        List<List<SourceFile>> orders = new ArrayList<>();
        for (SourceFile first : files) {
            List<SourceFile> rest = new ArrayList<>(files);
            rest.remove(first);
            for (List<SourceFile> order : orders(rest)) {
                List<SourceFile> withFirst = new ArrayList<>(singletonList(first));
                withFirst.addAll(order);
                orders.add(withFirst);
            }
        }
        return orders;
    }

    @Test
    void metadataLeafAddRegeneratesLockByteExact() {
        // A leaf carrying object metadata (engines) is written byte-exact end-to-end.
        routes.put("https://registry.npmjs.org/is-number", resource("lock/npm/add-meta-engines/http/is-number"));
        routes.put("https://registry.npmjs.org/is-number/7.0.0",
                resource("lock/npm/add-meta-engines/http/is-number-7.0.0"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("is-number", "^7.0.0", "dependencies"))
                        .executionContext(ctx),
                packageJson(resource("lock/npm/add-meta-engines/pkg-before"), null,
                        nodeResolutionResult(PackageManager.Npm, dependency("left-pad", "1.3.0")),
                        s -> s.after(actual -> {
                            assertThat(actual).contains("\"is-number\": \"^7.0.0\"");
                            return actual;
                        })),
                packageLock(resource("lock/npm/add-meta-engines/before"), resource("lock/npm/add-meta-engines/after"),
                        s -> s.noTrim())
        );
    }

    @Test
    void closureAddRegeneratesLockByteExact() {
        // supports-color pulls has-flag: both hoist top-level, no conflict — the whole closure is written
        // byte-exact end-to-end.
        routes.put("https://registry.npmjs.org/supports-color", resource("lock/npm/closure-basic/http/supports-color"));
        routes.put("https://registry.npmjs.org/supports-color/7.2.0",
                resource("lock/npm/closure-basic/http/supports-color-7.2.0"));
        routes.put("https://registry.npmjs.org/has-flag", resource("lock/npm/closure-basic/http/has-flag"));
        routes.put("https://registry.npmjs.org/has-flag/4.0.0", resource("lock/npm/closure-basic/http/has-flag-4.0.0"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("supports-color", "^7.2.0", "dependencies"))
                        .executionContext(ctx),
                packageJson(resource("lock/npm/closure-basic/pkg-before"), null,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-number", "6.0.0")),
                        s -> s.after(actual -> {
                            assertThat(actual).contains("\"supports-color\": \"^7.2.0\"");
                            return actual;
                        })),
                packageLock(resource("lock/npm/closure-basic/before"), resource("lock/npm/closure-basic/after"),
                        s -> s.noTrim())
        );
    }

    @Test
    void pnpmLeafAddRegeneratesLockByteExact() {
        String scenario = "lock/pnpm/fixture-add-leaf/";
        routes.put("https://registry.npmjs.org/is-number", resource(scenario + "http/is-number"));
        routes.put("https://registry.npmjs.org/ms", resource(scenario + "http/ms"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("is-number", "^7.0.0", "dependencies"))
                        .executionContext(ctx),
                packageJson(resource(scenario + "pkg-before"), null,
                        nodeResolutionResult(PackageManager.Pnpm, dependency("ms", "2.1.3")),
                        s -> s.after(actual -> {
                            assertThat(actual).contains("\"is-number\": \"^7.0.0\"");
                            return actual;
                        })),
                pnpmLock(resource(scenario + "before"), resource(scenario + "after"),
                        s -> s.noTrim())
        );
    }

    @Test
    void pnpmCleanClosureAddRegeneratesLockByteExact() {
        // is-odd@3.0.1 -> is-number@6.0.0: one packages and one snapshots entry per member
        String scenario = "lock/pnpm/fixture-add-closure/";
        routes.put("https://registry.npmjs.org/is-odd", resource(scenario + "http/is-odd"));
        routes.put("https://registry.npmjs.org/is-number", resource(scenario + "http/is-number"));
        routes.put("https://registry.npmjs.org/ms", resource(scenario + "http/ms"));

        rewriteRun(
                spec -> spec.recipe(new AddDependency("is-odd", "^3.0.1", "dependencies"))
                        .executionContext(ctx),
                packageJson(resource(scenario + "pkg-before"), null,
                        nodeResolutionResult(PackageManager.Pnpm, dependency("ms", "2.1.3")),
                        s -> s.after(actual -> {
                            assertThat(actual).contains("\"is-odd\": \"^3.0.1\"");
                            return actual;
                        })),
                pnpmLock(resource(scenario + "before"), resource(scenario + "after"),
                        s -> s.noTrim())
        );
    }

    @Test
    void closureAddFailsLoudWarnsAndRecordsDataTableRow() {
        // The added package's peer is auto-installed, and the registry has no such package: npm's E404.
        routes.put("https://registry.npmjs.org/needs-transitive", "{\"versions\":{\"1.0.0\":{}}}");
        routes.put("https://registry.npmjs.org/needs-transitive/1.0.0",
                "{\"name\":\"needs-transitive\",\"version\":\"1.0.0\",\"peerDependencies\":{\"react\":\">=17\"}}");

        String pkgBefore = "{\n" +
                "  \"name\": \"npm-lock-v3\",\n" +
                "  \"version\": \"1.0.0\",\n" +
                "  \"dependencies\": {\n" +
                "    \"is-odd\": \"3.0.0\"\n" +
                "  }\n" +
                "}\n";
        String lock = resource("lock/npm/v3/before");

        rewriteRun(
                spec -> spec.recipe(new AddDependency("needs-transitive", "^1.0.0", "dependencies"))
                        .executionContext(ctx)
                        .dataTable(NodeLockRegenerationFailures.Row.class, rows -> {
                            assertThat(rows).hasSize(1);
                            assertThat(rows.get(0).getSourcePath()).isEqualTo("package.json");
                            assertThat(rows.get(0).getPackageName()).isEqualTo("react");
                            assertThat(rows.get(0).getReason()).isEqualTo("PACKAGE_NOT_FOUND");
                        }),
                packageJson(pkgBefore, null,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0")),
                        s -> s.after(actual -> {
                            assertThat(actual).endsWith(pkgBefore.trim()).doesNotContain("\"needs-transitive\":");
                            return actual;
                        }).afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class))
                                .as("manifest carries the lock-regen-failure warning").isPresent())),
                packageLock(lock, null,
                        s -> s.after(actual -> {
                            assertThat(actual)
                                    .as("the add was not written into the lock — it is left untouched")
                                    .doesNotContain("node_modules/needs-transitive")
                                    .contains("\"is-odd\": \"3.0.0\"");
                            return actual;
                        }).afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class))
                                .as("lock carries the lock-regen-failure warning").isPresent()))
        );
    }

    private static String resource(String path) {
        try (InputStream in = AddDependencyLockRegenTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("missing test resource " + path);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
