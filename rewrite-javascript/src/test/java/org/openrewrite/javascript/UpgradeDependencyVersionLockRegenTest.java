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
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.marker.Markup;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.Assertions.dependency;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.packageLock;
import static org.openrewrite.javascript.Assertions.pnpmLock;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * Native lock regeneration for a version bump over a stubbed {@link HttpSender}, each lock byte-identical to the one
 * npm or pnpm wrote; a bump whose lock cannot be regenerated leaves the manifest untouched and warns.
 */
class UpgradeDependencyVersionLockRegenTest implements RewriteTest {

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
                new NodeRegistry(null, "https://registry.npmjs.org/", null, null, null, null, false, null, true, false)));
    }

    @Test
    void npmClosureUnchangedBumpRegeneratesLockByteExact() {
        routes.put("https://registry.npmjs.org/is-odd", resource("lock/npm/v3/http/is-odd"));
        routes.put("https://registry.npmjs.org/is-odd/3.0.0", resource("lock/npm/v3/http/is-odd-3.0.0"));
        routes.put("https://registry.npmjs.org/is-odd/3.0.1", resource("lock/npm/v3/http/is-odd-3.0.1"));

        String pkgBefore = "{\n" +
                "  \"name\": \"npm-lock-v3\",\n" +
                "  \"version\": \"1.0.0\",\n" +
                "  \"dependencies\": {\n" +
                "    \"is-odd\": \"3.0.0\"\n" +
                "  }\n" +
                "}\n";
        String pkgAfter = pkgBefore.replace("\"is-odd\": \"3.0.0\"", "\"is-odd\": \"3.0.1\"");

        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("is-odd", null, "3.0.1")).executionContext(ctx),
                packageJson(pkgBefore, pkgAfter,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0")),
                        s -> s.afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class))
                                .as("closure-unchanged bump must not warn").isEmpty())),
                packageLock(resource("lock/npm/v3/before"), resource("lock/npm/v3/after"),
                        s -> s.noTrim().afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class))
                                .as("successful regeneration must not warn").isEmpty()))
        );
    }

    @Test
    void aRejectedProjectDoesNotCancelAnIndependentSuccessfulLockUpdate() {
        routes.put("https://registry.npmjs.org/is-odd", resource("lock/npm/v3/http/is-odd"));
        routes.put("https://registry.npmjs.org/is-odd/3.0.0", resource("lock/npm/v3/http/is-odd-3.0.0"));
        routes.put("https://registry.npmjs.org/is-odd/3.0.1", resource("lock/npm/v3/http/is-odd-3.0.1"));
        String before = """
          {
            "name": "npm-lock-v3",
            "version": "1.0.0",
            "dependencies": {
              "is-odd": "3.0.0"
            }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("is-odd", null, "3.0.1")).executionContext(ctx)
            .dataTable(NodeLockRegenerationFailures.Row.class, rows -> assertThat(rows).singleElement()
              .satisfies(row -> assertThat(row.getSourcePath()).isEqualTo("bad/package.json"))),
          packageJson(before, before.replace("3.0.0", "3.0.1"),
            nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0")),
            spec -> spec.path("good/package.json")),
          packageLock(resource("lock/npm/v3/before"), resource("lock/npm/v3/after"),
            spec -> spec.path("good/package-lock.json").noTrim()),
          packageJson(before, null, nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0")),
            spec -> spec.path("bad/package.json").after(actual -> {
                assertThat(actual).contains("lock regeneration failed").endsWith(before.trim());
                return actual;
            })),
          packageLock(resource("lock/npm/v3/before"), null,
            spec -> spec.path("bad/package-lock.json").after(actual -> {
                assertThat(actual).contains("lock regeneration failed");
                return actual;
            })),
          text("registry=https://missing.example/\n", spec -> spec.path("bad/.npmrc"))
        );
    }

    @Test
    void aBumpWhoseLockCannotBeRegeneratedLeavesTheManifestAndWarns() {
        String pkgBefore = "{\n" +
                "  \"name\": \"npm-lock-v3\",\n" +
                "  \"version\": \"1.0.0\",\n" +
                "  \"dependencies\": {\n" +
                "    \"is-odd\": \"3.0.0\"\n" +
                "  }\n" +
                "}\n";
        String lock = resource("lock/npm/v3/before");

        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("is-odd", null, "3.0.1")).executionContext(ctx)
                        .dataTable(NodeLockRegenerationFailures.Row.class, rows -> {
                            assertThat(rows).hasSize(1);
                            assertThat(rows.get(0).getSourcePath()).isEqualTo("package.json");
                            assertThat(rows.get(0).getPackageName()).isEqualTo("is-odd");
                        }),
                packageJson(pkgBefore, null,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0")),
                        s -> s.after(actual -> {
                            assertThat(actual).endsWith(pkgBefore.trim())
                              .contains("npm rejects this edit (E404)");
                            return actual;
                        }).afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class)).isPresent())),
                packageLock(lock, null, s -> s.noTrim().after(actual -> {
                    assertThat(actual).contains("\"node_modules/is-odd\": {\n      \"version\": \"3.0.0\"");
                    return actual;
                }).afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class)).isPresent()))
        );
    }

    @Test
    void npmWorkspaceMemberBumpRegeneratesRootLockByteExact() {
        routes.put("https://registry.npmjs.org/is-odd", resource("lock/npm/v3/http/is-odd"));
        routes.put("https://registry.npmjs.org/is-odd/3.0.0", resource("lock/npm/v3/http/is-odd-3.0.0"));
        routes.put("https://registry.npmjs.org/is-odd/3.0.1", resource("lock/npm/v3/http/is-odd-3.0.1"));

        // A monorepo with one root lock covering member manifests. The recipe edits the member's dep;
        // the root package-lock.json must regenerate with the member's importer re-pinned.
        String rootPkg = "{\n" +
                "  \"name\": \"npm-lock-ws\",\n" +
                "  \"version\": \"1.0.0\",\n" +
                "  \"workspaces\": [\n" +
                "    \"packages/*\"\n" +
                "  ]\n" +
                "}\n";

        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("is-odd", null, "3.0.1")).executionContext(ctx),
                packageJson(rootPkg, null,
                        nodeResolutionResult(PackageManager.Npm, singletonList("packages/foo/package.json"))),
                packageJson(resource("lock/npm/workspace/pkg-before"), resource("lock/npm/workspace/pkg-after"),
                        nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0")),
                        s -> s.path("packages/foo/package.json")),
                packageLock(resource("lock/npm/workspace/before"), resource("lock/npm/workspace/after"),
                        s -> s.noTrim().afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class))
                                .as("successful regeneration must not warn").isEmpty()))
        );
    }

    @Test
    void pnpmClosureUnchangedBumpRegeneratesLockByteExact() {
        routes.put("https://registry.npmjs.org/ms", resource("lock/pnpm/v9/http/ms"));
        routes.put("https://registry.npmjs.org/ms/2.1.2", resource("lock/pnpm/v9/http/ms-2.1.2"));
        routes.put("https://registry.npmjs.org/ms/2.1.3", resource("lock/pnpm/v9/http/ms-2.1.3"));

        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("ms", null, "2.1.3")).executionContext(ctx),
                packageJson(resource("lock/pnpm/v9/pkg-before"), resource("lock/pnpm/v9/pkg-after"),
                        nodeResolutionResult(PackageManager.Pnpm, dependency("ms", "2.1.2"))),
                pnpmLock(resource("lock/pnpm/v9/before"), resource("lock/pnpm/v9/after"),
                        s -> s.noTrim())
        );
    }

    @Test
    void pnpmLockWithAnEnvDocumentRegeneratesWithoutWarning() {
        routes.put("https://registry.npmjs.org/wrappy",
                resource("lock/pnpm/open-pm-dev-engines-kept-beside-edit/http/wrappy"));

        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("wrappy", null, "1.0.2")).executionContext(ctx),
                packageJson(resource("lock/pnpm/open-pm-dev-engines-kept-beside-edit/pkg-before"),
                        resource("lock/pnpm/open-pm-dev-engines-kept-beside-edit/pkg"),
                        nodeResolutionResult(PackageManager.Pnpm, dependency("wrappy", "1.0.1")),
                        s -> s.afterRecipe(doc -> {
                            assertThat(doc.getMarkers().findFirst(Markup.Warn.class)).isEmpty();
                            assertThat(doc.getMarkers().findFirst(NodeResolutionResult.class).orElseThrow()
                                    .getResolvedDependencies())
                                    .extracting(d -> d.getName() + "@" + d.getVersion())
                                    .containsExactly("wrappy@1.0.2");
                        })),
                pnpmLock(resource("lock/pnpm/open-pm-dev-engines-kept-beside-edit/before"),
                        resource("lock/pnpm/open-pm-dev-engines-kept-beside-edit/after"),
                        s -> s.noTrim())
        );
    }

    @Test
    void npmLockOfAnotherProjectIsLeftAsItIs() {
        String pkg = "{\n" +
                "  \"name\": \"npm-lock-v3\",\n" +
                "  \"version\": \"1.0.0\",\n" +
                "  \"dependencies\": {\n" +
                "    \"is-odd\": \"3.0.0\"\n" +
                "  }\n" +
                "}\n";

        // examples/demo is no workspace member and has no lock: the root's install reads its manifest but not
        // its dependencies, so the root lock is regenerated as it was and must not be reported as changed
        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("typescript", null, "^5.9.3")).executionContext(ctx)
                        .afterRecipe(run -> assertThat(run.getChangeset().getAllResults())
                                .extracting(r -> r.getBefore() == null ? null : r.getBefore().getSourcePath().toString())
                                .containsExactly("examples/demo/package.json")),
                packageJson(pkg, null, nodeResolutionResult(PackageManager.Npm, dependency("is-odd", "3.0.0"))),
                packageLock(resource("lock/npm/v3/before"), null, s -> s.noTrim()),
                packageJson(demo("^5.0.0"), demo("^5.9.3"),
                        nodeResolutionResult(PackageManager.Npm, dependency("typescript", "^5.0.0")),
                        s -> s.path("examples/demo/package.json"))
        );
    }

    @Test
    void pnpmLockOfAnotherProjectIsLeftAsItIs() {
        routes.put("https://registry.npmjs.org/ms", resource("lock/pnpm/v9/http/ms"));
        routes.put("https://registry.npmjs.org/ms/2.1.2", resource("lock/pnpm/v9/http/ms-2.1.2"));

        rewriteRun(
                spec -> spec.recipe(new UpgradeDependencyVersion("typescript", null, "^5.9.3")).executionContext(ctx)
                        .afterRecipe(run -> assertThat(run.getChangeset().getAllResults())
                                .extracting(r -> r.getBefore() == null ? null : r.getBefore().getSourcePath().toString())
                                .containsExactly("examples/demo/package.json")),
                packageJson(resource("lock/pnpm/v9/pkg-before"), null,
                        nodeResolutionResult(PackageManager.Pnpm, dependency("ms", "2.1.2"))),
                pnpmLock(resource("lock/pnpm/v9/before"), null, s -> s.noTrim()),
                packageJson(demo("^5.0.0"), demo("^5.9.3"),
                        nodeResolutionResult(PackageManager.Pnpm, dependency("typescript", "^5.0.0")),
                        s -> s.path("examples/demo/package.json"))
        );
    }

    private static String demo(String typescript) {
        return "{\n" +
               "  \"name\": \"demo\",\n" +
               "  \"private\": true,\n" +
               "  \"devDependencies\": {\n" +
               "    \"typescript\": \"" + typescript + "\"\n" +
               "  }\n" +
               "}\n";
    }

    private static String resource(String path) {
        try (InputStream in = UpgradeDependencyVersionLockRegenTest.class.getClassLoader().getResourceAsStream(path)) {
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
