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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeDependencyEditsDeclined;
import org.openrewrite.javascript.table.NodeDependencyProtocolsSkipped;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.packageLock;
import static org.openrewrite.javascript.Assertions.pnpmLock;
import static org.openrewrite.yaml.Assertions.yaml;

/**
 * The expected locks are those npm 10.9.2 and pnpm 11.2.2 write for the same edits against the same registry.
 */
class UpgradeDependencyVersionsOnlyIfDeclaringTest implements RewriteTest {

    private static final String REGISTRY = "https://registry.npmjs.org/";
    private static final Map<String, List<String>> PUBLISHED = Map.of(
      "@angular/core", List.of("15.2.0", "16.2.0"),
      "typescript", List.of("4.9.5", "5.0.4"));
    private static final Map<String, String> VERSIONS = Map.of("@angular/*", "16.2.0", "typescript", "5.0.4");

    @Override
    public void defaults(RecipeSpec spec) {
        HttpSender http = request -> {
            String body = packument(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
              new ByteArrayInputStream((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)), () -> {
            });
        };
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        NodeExecutionContextView.view(ctx).setRegistries(singletonList(
          new NodeRegistry(null, REGISTRY, null, null, null, null, false, null, true, false)));
        spec.executionContext(ctx)
          .recipe(new UpgradeDependencyVersions(VERSIONS, null, List.of("@angular/core")))
          // the npm recipes cache parsed catalogs behind soft references, and parse them again once collected; and they
          // keep a lock's verdict for the next cycle when the edits it installs are visited first
          .recipeQualityValidation(RecipeQualityValidation.builder().lightweightAccumulators(false)
            .executionContextUnchanged(false).build());
    }

    @Test
    void upgradesTheDeclaringProjectAndLeavesItsSiblingAndThatLockAlone() {
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          packageJson(angularProject("15.2.0", "4.9.5"), angularProject("16.2.0", "5.0.4"),
            nodeResolutionResult(PackageManager.Npm),
            s -> s.path("angular/package.json")),
          packageLock(angularProjectLock("15.2.0", "4.9.5"), angularProjectLock("16.2.0", "5.0.4"),
            s -> s.path("angular/package-lock.json").noTrim()),
          packageJson(typescriptOnlyProject("4.9.5"), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.path("typescript-only/package.json")),
          packageLock(typescriptOnlyProjectLock("4.9.5"), null,
            s -> s.path("typescript-only/package-lock.json").noTrim())
        );
    }

    @Test
    void unsetUpgradesEveryProject() {
        rewriteRun(
          spec -> reportsNothing(spec.recipe(new UpgradeDependencyVersions(VERSIONS, null))),
          packageJson(angularProject("15.2.0", "4.9.5"), angularProject("16.2.0", "5.0.4"),
            nodeResolutionResult(PackageManager.Npm),
            s -> s.path("angular/package.json")),
          packageLock(angularProjectLock("15.2.0", "4.9.5"), angularProjectLock("16.2.0", "5.0.4"),
            s -> s.path("angular/package-lock.json").noTrim()),
          packageJson(typescriptOnlyProject("4.9.5"), typescriptOnlyProject("5.0.4"),
            nodeResolutionResult(PackageManager.Npm),
            s -> s.path("typescript-only/package.json")),
          packageLock(typescriptOnlyProjectLock("4.9.5"), typescriptOnlyProjectLock("5.0.4"),
            s -> s.path("typescript-only/package-lock.json").noTrim())
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"dependencies", "devDependencies", "peerDependencies", "optionalDependencies"})
    void aGlobMatchesADeclarationInAnySection(String section) {
        String library = """
          {
            "name": "library",
            "%s": {
              "@angular/common": ">=15",
              "typescript": "%s"
            }
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersions(Map.of("typescript", "5.0.4"), null,
            List.of("no-such-package", "@angular/*"))),
          packageJson(library.formatted(section, "4.9.5"), library.formatted(section, "5.0.4"),
            nodeResolutionResult(PackageManager.Npm), s -> s.path("library/package.json")),
          packageJson(
            """
              {
                "name": "@angular/not-a-declaration",
                "devDependencies": {
                  "angular": "1.8.3",
                  "typescript": "4.9.5"
                }
              }
              """,
            null, nodeResolutionResult(PackageManager.Npm), s -> s.path("other/package.json"))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMemberIsUpgradedInTheLockItSharesWithARootThatIsNot(boolean lockFirst) {
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          inOrder(lockFirst,
            packageJson(
              """
                {
                  "name": "root",
                  "version": "1.0.0",
                  "workspaces": [
                    "packages/*"
                  ],
                  "devDependencies": {
                    "typescript": "4.9.5"
                  }
                }
                """,
              null, nodeResolutionResult(PackageManager.Npm, singletonList("packages/angular/package.json"))),
            packageJson(angularProject("15.2.0", "4.9.5"), angularProject("16.2.0", "5.0.4"),
              nodeResolutionResult(PackageManager.Npm),
              s -> s.path("packages/angular/package.json")),
            packageLock(workspaceLock("15.2.0", "4.9.5", ""), workspaceLock("16.2.0", "5.0.4",
              """
                ,
                    "packages/angular/node_modules/typescript": {
                      "version": "5.0.4",
                      "resolved": "https://registry.npmjs.org/typescript/-/typescript-5.0.4.tgz",
                      "integrity": "sha512-typescript504==",
                      "dev": true
                    }"""), s -> s.noTrim()))
        );
    }

    @Test
    void aMemberDoesNotInheritTheRootsDeclarations() {
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          packageJson(angularProject("15.2.0", "4.9.5"), angularProject("16.2.0", "5.0.4"),
            nodeResolutionResult(PackageManager.Npm, singletonList("packages/typescript-only/package.json"))),
          packageJson(typescriptOnlyProject("4.9.5"), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.path("packages/typescript-only/package.json"))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPnpmCatalogEntryADeclaringMemberReferencesIsUpgradedForEveryMemberReferencingIt(boolean lockFirst) {
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          inOrder(lockFirst,
            packageJson(
              """
                {
                  "name": "root",
                  "version": "1.0.0",
                  "private": true
                }
                """,
              null, nodeResolutionResult(PackageManager.Pnpm, List.of("packages/angular/package.json",
                "packages/typescript-only/package.json", "packages/typescript-only-named-catalog/package.json"))),
            packageJson(angularProject("15.2.0", "catalog:"), angularProject("16.2.0", "catalog:"),
              nodeResolutionResult(PackageManager.Pnpm), s -> s.path("packages/angular/package.json")),
            packageJson(typescriptOnlyProject("catalog:"), null, nodeResolutionResult(PackageManager.Pnpm),
              s -> s.path("packages/typescript-only/package.json")),
            packageJson(typescriptOnlyProject("catalog:named")
                .replace("typescript-only", "typescript-only-named-catalog"),
              null, nodeResolutionResult(PackageManager.Pnpm),
              s -> s.path("packages/typescript-only-named-catalog/package.json")),
            yaml(catalogs("4.9.5"), catalogs("5.0.4"), s -> s.path("pnpm-workspace.yaml").noTrim()),
            pnpmLock(catalogLock("15.2.0", "4.9.5", "", ""), catalogLock("16.2.0", "5.0.4",
              """

                  typescript@5.0.4:
                    resolution: {integrity: sha512-typescript504==}
                """,
              """

                  typescript@5.0.4: {}
                """), s -> s.noTrim()))
        );
    }

    @Test
    void aPnpmCatalogEntryNoDeclaringMemberReferencesIsLeftAlone() {
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          packageJson(angularProject("15.2.0", "4.9.5"), angularProject("16.2.0", "5.0.4"),
            nodeResolutionResult(PackageManager.Pnpm),
            s -> s.path("packages/angular/package.json")),
          packageJson(typescriptOnlyProject("catalog:"), null, nodeResolutionResult(PackageManager.Pnpm),
            s -> s.path("packages/typescript-only/package.json")),
          yaml(catalogs("4.9.5"), s -> s.path("pnpm-workspace.yaml").noTrim())
        );
    }

    @Test
    void aBunCatalogIsUpgradedInARootManifestWhoseOwnDependenciesAreNot() {
        String root = """
          {
            "name": "root",
            "workspaces": {
              "packages": ["packages/*"],
              "catalog": {
                "typescript": "%s"
              }
            },
            "devDependencies": {
              "typescript": "4.9.5"
            }
          }
          """;
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          packageJson(root.formatted("4.9.5"), root.formatted("5.0.4"),
            nodeResolutionResult(PackageManager.Bun, singletonList("packages/angular/package.json"))),
          packageJson(angularProject("15.2.0", "catalog:"), angularProject("16.2.0", "catalog:"),
            nodeResolutionResult(PackageManager.Bun),
            s -> s.path("packages/angular/package.json"))
        );
    }

    @Test
    void aProjectDeclaringNoMatchIsSkippedWithoutWarningsOrReports() {
        rewriteRun(
          UpgradeDependencyVersionsOnlyIfDeclaringTest::reportsNothing,
          packageJson(typescriptOnlyProject("file:../typescript"), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.path("typescript-only/package.json")),
          packageJson(typescriptOnlyProject("4.9.5"), null, nodeResolutionResult(PackageManager.Npm),
            s -> s.path("invalid-lock/package.json")),
          packageLock("{\"lockfileVersion\": 99}", null, s -> s.path("invalid-lock/package-lock.json").noTrim())
        );
    }

    @Test
    void readsDeclarationsBeforeEarlierRecipesEditThem() {
        rewriteRun(
          spec -> spec.recipes(new RemoveDependency("@angular/core", null),
            new UpgradeDependencyVersions(VERSIONS, null, List.of("@angular/core"))),
          packageJson(angularProject("15.2.0", "4.9.5"),
            typescriptOnlyProject("5.0.4").replace("typescript-only", "angular"),
            nodeResolutionResult(PackageManager.Npm))
        );
    }

    private static void reportsNothing(RecipeSpec spec) {
        spec.afterRecipe(run -> {
            assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
            assertThat(run.getDataTableRows(NodeDependencyEditsDeclined.class)).isEmpty();
            assertThat(run.getDataTableRows(NodeDependencyProtocolsSkipped.class)).isEmpty();
        });
    }

    private static SourceSpecs[] inOrder(boolean reversed, SourceSpecs... sources) {
        if (reversed) {
            Collections.reverse(Arrays.asList(sources));
        }
        return sources;
    }

    private static @Nullable String packument(String url) {
        String route = url.substring(REGISTRY.length()).replace("%2f", "/").replace("%2F", "/");
        for (Map.Entry<String, List<String>> published : PUBLISHED.entrySet()) {
            String name = published.getKey();
            Map<String, Object> versions = new LinkedHashMap<>();
            Map<String, Object> time = new LinkedHashMap<>();
            for (String version : published.getValue()) {
                String base = name.substring(name.lastIndexOf('/') + 1);
                versions.put(version, Map.of("name", name, "version", version, "dist", Map.of(
                  "tarball", REGISTRY + name + "/-/" + base + "-" + version + ".tgz",
                  "integrity", "sha512-" + base + version.replace(".", "") + "==")));
                time.put(version, "2023-01-01T00:00:00.000Z");
            }
            Object body = route.equals(name) ? Map.of("name", name, "versions", versions, "time", time,
              "dist-tags", Map.of("latest", published.getValue().get(1))) :
              route.startsWith(name + "/") ? versions.get(route.substring(name.length() + 1)) : null;
            if (body != null) {
                try {
                    return new ObjectMapper().writeValueAsString(body);
                } catch (JsonProcessingException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return null;
    }

    private static String angularProject(String core, String typescript) {
        return """
          {
            "name": "angular",
            "version": "1.0.0",
            "dependencies": {
              "@angular/core": "%s"
            },
            "devDependencies": {
              "typescript": "%s"
            }
          }
          """.formatted(core, typescript);
    }

    private static String typescriptOnlyProject(String typescript) {
        return """
          {
            "name": "typescript-only",
            "version": "1.0.0",
            "devDependencies": {
              "typescript": "%s"
            }
          }
          """.formatted(typescript);
    }

    private static String angularProjectLock(String core, String typescript) {
        return """
          {
            "name": "angular",
            "version": "1.0.0",
            "lockfileVersion": 3,
            "requires": true,
            "packages": {
              "": {
                "name": "angular",
                "version": "1.0.0",
                "dependencies": {
                  "@angular/core": "<core>"
                },
                "devDependencies": {
                  "typescript": "<typescript>"
                }
              },
              "node_modules/@angular/core": {
                "version": "<core>",
                "resolved": "https://registry.npmjs.org/@angular/core/-/core-<core>.tgz",
                "integrity": "sha512-core<coreDigits>=="
              },
              "node_modules/typescript": {
                "version": "<typescript>",
                "resolved": "https://registry.npmjs.org/typescript/-/typescript-<typescript>.tgz",
                "integrity": "sha512-typescript<typescriptDigits>==",
                "dev": true
              }
            }
          }
          """
          .replace("<core>", core)
          .replace("<coreDigits>", core.replace(".", ""))
          .replace("<typescript>", typescript)
          .replace("<typescriptDigits>", typescript.replace(".", ""));
    }

    private static String typescriptOnlyProjectLock(String typescript) {
        return """
          {
            "name": "typescript-only",
            "version": "1.0.0",
            "lockfileVersion": 3,
            "requires": true,
            "packages": {
              "": {
                "name": "typescript-only",
                "version": "1.0.0",
                "devDependencies": {
                  "typescript": "<typescript>"
                }
              },
              "node_modules/typescript": {
                "version": "<typescript>",
                "resolved": "https://registry.npmjs.org/typescript/-/typescript-<typescript>.tgz",
                "integrity": "sha512-typescript<typescriptDigits>==",
                "dev": true
              }
            }
          }
          """
          .replace("<typescript>", typescript)
          .replace("<typescriptDigits>", typescript.replace(".", ""));
    }

    private static String workspaceLock(String core, String typescript, String nested) {
        return """
          {
            "name": "root",
            "version": "1.0.0",
            "lockfileVersion": 3,
            "requires": true,
            "packages": {
              "": {
                "name": "root",
                "version": "1.0.0",
                "workspaces": [
                  "packages/*"
                ],
                "devDependencies": {
                  "typescript": "4.9.5"
                }
              },
              "node_modules/@angular/core": {
                "version": "<core>",
                "resolved": "https://registry.npmjs.org/@angular/core/-/core-<core>.tgz",
                "integrity": "sha512-core<coreDigits>=="
              },
              "node_modules/angular": {
                "resolved": "packages/angular",
                "link": true
              },
              "node_modules/typescript": {
                "version": "4.9.5",
                "resolved": "https://registry.npmjs.org/typescript/-/typescript-4.9.5.tgz",
                "integrity": "sha512-typescript495==",
                "dev": true
              },
              "packages/angular": {
                "version": "1.0.0",
                "dependencies": {
                  "@angular/core": "<core>"
                },
                "devDependencies": {
                  "typescript": "<typescript>"
                }
              }<nested>
            }
          }
          """
          .replace("<core>", core)
          .replace("<coreDigits>", core.replace(".", ""))
          .replace("<typescript>", typescript)
          .replace("<nested>", nested);
    }

    private static String catalogs(String typescript) {
        return """
          packages:
            - packages/*
          catalog:
            typescript: %s
          catalogs:
            named:
              typescript: 4.9.5
          """.formatted(typescript);
    }

    private static String catalogLock(String core, String typescript, String addedPackage, String addedSnapshot) {
        return """
          lockfileVersion: '9.0'

          settings:
            autoInstallPeers: true
            excludeLinksFromLockfile: false

          catalogs:
            default:
              typescript:
                specifier: <typescript>
                version: <typescript>
            named:
              typescript:
                specifier: 4.9.5
                version: 4.9.5

          importers:

            .: {}

            packages/angular:
              dependencies:
                '@angular/core':
                  specifier: <core>
                  version: <core>
              devDependencies:
                typescript:
                  specifier: 'catalog:'
                  version: <typescript>

            packages/typescript-only:
              devDependencies:
                typescript:
                  specifier: 'catalog:'
                  version: <typescript>

            packages/typescript-only-named-catalog:
              devDependencies:
                typescript:
                  specifier: catalog:named
                  version: 4.9.5

          packages:

            '@angular/core@<core>':
              resolution: {integrity: sha512-core<coreDigits>==}

            typescript@4.9.5:
              resolution: {integrity: sha512-typescript495==}
          <package>
          snapshots:

            '@angular/core@<core>': {}

            typescript@4.9.5: {}
          <snapshot>"""
          .replace("<core>", core)
          .replace("<coreDigits>", core.replace(".", ""))
          .replace("<typescript>", typescript)
          .replace("<package>", addedPackage)
          .replace("<snapshot>", addedSnapshot);
    }
}
