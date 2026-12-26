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
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.marker.Markup;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RewriteTest;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.Assertions.dependency;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.pnpmLock;
import static org.openrewrite.yaml.Assertions.yaml;

/**
 * A package-manager file a recipe edits travels as the lock does: the regeneration reads the edited version and the
 * recipe emits it in the same cycle, byte for byte as pnpm 11.2.2 wrote {@code lock/pnpm/small-overrides-ws-direct}.
 */
class EditedPackageManagerFileLockRegenTest implements RewriteTest {

    private static final String SCENARIO = "lock/pnpm/small-overrides-ws-direct/";
    private static final Path WORKSPACE_MANIFEST = Paths.get("pnpm-workspace.yaml");

    private ExecutionContext ctx;
    private final List<String> requested = new ArrayList<>();

    @BeforeEach
    void setUp() {
        requested.clear();
        HttpSender http = request -> {
            String url = request.getUrl().toString();
            requested.add(url);
            String body = "https://registry.npmjs.org/wrappy".equals(url) ? resource(SCENARIO + "http/wrappy") : null;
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
    void anEditedWorkspaceManifestReachesThePnpmPortAndIsEmitted() {
        rewriteRun(
                spec -> spec.recipe(new UpgradeTransitiveDependencyVersion("wrappy", "1.0.1", null))
                        .recipeQualityValidation(RecipeQualityValidation.builder()
                                .lightweightAccumulators(false).executionContextUnchanged(false).build())
                        .executionContext(ctx),
                packageJson(resource(SCENARIO + "pkg"), null,
                        nodeResolutionResult(PackageManager.Pnpm, dependency("wrappy", "^1.0.2"))),
                yaml(resource(SCENARIO + "workspace-before"),
                        resource(SCENARIO + "workspace-before") + resource(SCENARIO + "workspace"),
                        s -> s.path(WORKSPACE_MANIFEST).noTrim()),
                pnpmLock(resource(SCENARIO + "before"), resource(SCENARIO + "after"),
                        s -> s.noTrim().afterRecipe(doc -> assertThat(doc.getMarkers().findFirst(Markup.Warn.class))
                                .as("regeneration must not warn; requested " + requested).isEmpty()))
        );
    }

    private static String resource(String path) {
        try (InputStream in = EditedPackageManagerFileLockRegenTest.class.getClassLoader().getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalArgumentException(path);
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
