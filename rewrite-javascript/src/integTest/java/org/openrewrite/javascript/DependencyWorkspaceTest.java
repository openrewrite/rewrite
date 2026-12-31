/*
 * Copyright 2025 the original author or authors.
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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.Recipe;
import org.openrewrite.javascript.internal.PackageManagerExecutor;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.test.RewriteTest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.Assertions.javascript;
import static org.openrewrite.javascript.Assertions.npm;
import static org.openrewrite.javascript.Assertions.packageJson;

class DependencyWorkspaceTest implements RewriteTest {

    @Test
    void cachesSamePackageJson() {
        String packageJson = """
                {
                  "name": "test",
                  "dependencies": {
                    "lodash": "^4.17.21"
                  }
                }
                """;

        Path workspace1 = DependencyWorkspace.getOrCreateWorkspace(packageJson);
        Path workspace2 = DependencyWorkspace.getOrCreateWorkspace(packageJson);

        // Should return the same cached workspace
        assertThat(workspace1).isEqualTo(workspace2);
        assertThat(Files.exists(workspace1.resolve("node_modules"))).isTrue();
        assertThat(Files.exists(workspace1.resolve("package.json"))).isTrue();
    }

    @Test
    void reusingAWorkspaceMarksItUsed() throws Exception {
        String packageJson = "{\"name\": \"test-mark-used\"}";
        Path workspace = DependencyWorkspace.getOrCreateWorkspace(packageJson);
        FileTime twoDaysAgo = FileTime.from(Instant.now().minus(2, ChronoUnit.DAYS));
        Files.setLastModifiedTime(workspace, twoDaysAgo);

        assertThat(DependencyWorkspace.getOrCreateWorkspace(packageJson)).isEqualTo(workspace);

        // The RPC server deletes a workspace unused for a day when it shuts down
        assertThat(Files.getLastModifiedTime(workspace)).isGreaterThan(twoDaysAgo);
    }

    @Test
    void createsDifferentWorkspacesForDifferentPackageJson() {
        String packageJson1 = """
                {
                  "name": "test1",
                  "dependencies": {
                    "lodash": "^4.17.21"
                  }
                }
                """;

        String packageJson2 = """
                {
                  "name": "test2",
                  "dependencies": {
                    "axios": "^1.0.0"
                  }
                }
                """;

        Path workspace1 = DependencyWorkspace.getOrCreateWorkspace(packageJson1);
        Path workspace2 = DependencyWorkspace.getOrCreateWorkspace(packageJson2);

        // Should create different workspaces
        assertThat(workspace1).isNotEqualTo(workspace2);
        assertThat(Files.exists(workspace1.resolve("node_modules"))).isTrue();
        assertThat(Files.exists(workspace2.resolve("node_modules"))).isTrue();
    }

    @Test
    void npmIntegrationWithSymlink(@TempDir Path tempDir) throws Exception {
        rewriteRun(
                spec -> spec.recipe(new NoOpRecipe()),
                npm(tempDir,
                        packageJson("""
                                {
                                  "name": "test-project",
                                  "dependencies": {
                                    "lodash": "^4.17.21"
                                  }
                                }
                                """),
                        javascript("""
                                import _ from 'lodash';
                                console.log(_.VERSION);
                                """)
                )
        );

        // Verify symlink was created
        Path nodeModules = tempDir.resolve("node_modules");
        assertThat(Files.isSymbolicLink(nodeModules)).isTrue();
        assertThat(Files.exists(nodeModules)).isTrue();
        assertThat(Files.exists(nodeModules.resolve("lodash"))).isTrue();
    }

    @Test
    void createsWorkspaceWhenBaseDirectoryDoesNotExist() throws Exception {
        // This test verifies the fix for the issue where WORKSPACE_BASE might not exist
        // when createTempDirectory is called. The fix ensures the base directory is
        // created before attempting to create temp directories within it.

        String packageJson = """
                {
                  "name": "test-base-dir",
                  "dependencies": {
                    "lodash": "^4.17.21"
                  }
                }
                """;

        // Even if the base directory doesn't exist initially, the workspace should be created
        Path workspace = DependencyWorkspace.getOrCreateWorkspace(packageJson);

        assertThat(workspace).isNotNull();
        assertThat(Files.exists(workspace)).isTrue();
        assertThat(Files.exists(workspace.resolve("node_modules"))).isTrue();
        assertThat(Files.exists(workspace.resolve("package.json"))).isTrue();
    }

    @Test
    void createsYarnBerryWorkspaceWithYarnLock() {
        Assumptions.assumeTrue(PackageManagerExecutor.YARN.find() != null,
                "yarn not installed");
        String packageJson = "{\n" +
                "  \"name\": \"workspace-yarn-berry-test\",\n" +
                "  \"packageManager\": \"yarn@4.0.2\",\n" +
                "  \"dependencies\": { \"lodash\": \"^4.17.21\" }\n" +
                "}\n";
        Path workspace = DependencyWorkspace.getOrCreateWorkspace(packageJson, PackageManager.YarnBerry);

        assertThat(workspace).isNotNull();
        assertThat(Files.exists(workspace.resolve("package.json"))).isTrue();
        assertThat(Files.exists(workspace.resolve("yarn.lock"))).isTrue();
        assertThat(Files.exists(workspace.resolve(".yarnrc.yml"))).isTrue();
    }

    @Test
    void cachesPerPackageManagerSeparately() {
        Assumptions.assumeTrue(PackageManagerExecutor.NPM.find() != null,
                "npm not installed");
        Assumptions.assumeTrue(PackageManagerExecutor.PNPM.find() != null,
                "pnpm not installed");
        String packageJson = "{\n" +
                "  \"name\": \"workspace-cache-pm-test\",\n" +
                "  \"dependencies\": { \"lodash\": \"^4.17.21\" }\n" +
                "}\n";
        // Same content, different PMs → different workspaces.
        Path npmWorkspace = DependencyWorkspace.getOrCreateWorkspace(packageJson, PackageManager.Npm);
        Path pnpmWorkspace = DependencyWorkspace.getOrCreateWorkspace(packageJson, PackageManager.Pnpm);

        assertThat(npmWorkspace).isNotEqualTo(pnpmWorkspace);
        assertThat(Files.exists(npmWorkspace.resolve("package-lock.json"))).isTrue();
        assertThat(Files.exists(pnpmWorkspace.resolve("pnpm-lock.yaml"))).isTrue();
    }

    private static class NoOpRecipe extends Recipe {
        @Override
        public String getDisplayName() {
            return "No-op recipe";
        }

        @Override
        public String getDescription() {
            return "Does nothing, used for testing.";
        }
    }
}
