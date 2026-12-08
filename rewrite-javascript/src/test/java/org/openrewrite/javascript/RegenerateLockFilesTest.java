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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.*;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.javascript.internal.LockFileRegeneration;
import org.openrewrite.javascript.internal.PackageJsonHelper;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.marker.NodeResolutionResult.Dependency;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.ChangeValue;
import org.openrewrite.json.DeleteKey;
import org.openrewrite.json.JsonParser;
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Markup;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.text.PlainText;
import org.openrewrite.yaml.YamlParser;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;

import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.javascript.Assertions.dependency;
import static org.openrewrite.javascript.Assertions.nodeResolutionResult;
import static org.openrewrite.javascript.Assertions.packageJson;
import static org.openrewrite.javascript.Assertions.packageLock;

class RegenerateLockFilesTest implements RewriteTest {

    private final Map<String, String> routes = new HashMap<>();
    private ExecutionContext ctx;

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

    @Override
    public void defaults(RecipeSpec spec) {
        spec.executionContext(ctx);
    }

    @Test
    void regeneratesLockAfterEarlierRecipeRemovedDependency() {
        rewriteRun(
                spec -> spec.recipes(new DeleteKey("$.dependencies.left-pad"), new RegenerateLockFiles()),
                packageJson(
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "dependencies": {
                            "left-pad": "^1.3.0",
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        nodeResolutionResult(PackageManager.Npm,
                                dependency("left-pad", "^1.3.0"), dependency("is-number", "^7.0.0"))
                ),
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
                )
        );
    }

    @Test
    void regeneratesLockAfterEarlierRecipeChangedEngines() {
        rewriteRun(
                spec -> spec.recipes(new ChangeValue("$.engines.node", "\">=20\""), new RegenerateLockFiles()),
                packageJson(
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "engines": {
                            "node": ">=18"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "engines": {
                            "node": ">=20"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-number", "^7.0.0"))
                                .withEngines(Collections.singletonMap("node", ">=18"))
                ),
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
                                "is-number": "^7.0.0"
                              },
                              "engines": {
                                "node": ">=18"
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
                              },
                              "engines": {
                                "node": ">=20"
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
                )
        );
    }

    @Test
    void leavesLockAloneWhenNoDependencyChanged() {
        rewriteRun(
                spec -> spec.recipes(new ChangeValue("$.scripts.start", "\"node index.js\""),
                        new RegenerateLockFiles()),
                packageJson(
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "scripts": {
                            "start": "node main.js"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "scripts": {
                            "start": "node index.js"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-number", "^7.0.0"))
                ),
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
                                "is-number": "^7.0.0"
                              }
                            }
                          }
                        }
                        """,
                        null
                )
        );
    }

    @Test
    void leavesLockAloneWhenEnginesUseLegacyArrayForm() {
        rewriteRun(
                spec -> spec.recipes(new ChangeValue("$.scripts.start", "\"node index.js\""),
                        new RegenerateLockFiles()),
                packageJson(
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "engines": ["node >=0.10"],
                          "scripts": {
                            "start": "node main.js"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "engines": ["node >=0.10"],
                          "scripts": {
                            "start": "node index.js"
                          },
                          "dependencies": {
                            "is-number": "^7.0.0"
                          }
                        }
                        """,
                        nodeResolutionResult(PackageManager.Npm, dependency("is-number", "^7.0.0"))
                                .withEngines(Collections.singletonMap("node", ">=0.10")),
                        spec -> spec.afterRecipe(doc -> assertThat(doc.getMarkers()
                                .findFirst(NodeResolutionResult.class).orElseThrow().getEngines())
                                .isEqualTo(Collections.singletonMap("node", ">=0.10")))
                ),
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
                                "is-number": "^7.0.0"
                              }
                            }
                          }
                        }
                        """,
                        null
                )
        );
    }

    @Test
    void leavesManifestAndLockAsTheyAreWhenRegenerationFails() {
        // given
        String manifest = """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "dependencies": {
                    "is-number": "^7.0.0"
                  }
                }
                """;
        String lock = """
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
                """;
        Json.Document doc = (Json.Document) JsonParser.builder().build().parse(ctx, manifest).findFirst()
                .orElseThrow();
        doc = doc.withSourcePath(Paths.get("package.json"))
                .withMarkers(doc.getMarkers().add(markerOf(PackageManager.Npm, doc)));
        SourceFile parsedLock = JsonParser.builder().build().parse(ctx, lock).findFirst().orElseThrow()
                .withSourcePath(Paths.get("package-lock.json"));

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(
                new ChangeValue("$.dependencies.is-number", "\"^8.0.0\""), new RegenerateLockFiles()))
                .run(new InMemoryLargeSourceSet(Arrays.asList(doc, parsedLock)), ctx);

        // then
        Map<String, SourceFile> written = new HashMap<>();
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile after = Objects.requireNonNull(result.getAfter());
            written.put(after.getSourcePath().toString(), after);
        }
        String detail = "npm rejects this edit (E404): 404 Not Found - GET https://registry.npmjs.org/is-number - " +
                        "Not found";
        String warning = "lock regeneration failed; the lock still holds the previous dependencies: " + detail;
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).containsExactly(
                new NodeLockRegenerationFailures.Row("package.json", "is-number", "PM_REJECTS", "PACKAGE_NOT_FOUND",
                        detail));
        SourceFile manifestAfter = written.get("package.json");
        assertThat(manifestAfter.getMarkers().findAll(Markup.Warn.class)).extracting(Markup::getMessage)
                .containsExactly(warning);
        assertThat(withoutWarnings(manifestAfter).printAll())
                .isEqualTo(manifest.replace("^7.0.0", "^8.0.0"));
        assertThat(PackageJsonHelper.lockedFields(manifestAfter.getMarkers().findFirst(NodeResolutionResult.class)
                .orElseThrow()).get("dependencies")).isEqualTo(Map.of("is-number", "^7.0.0"));
        assertThat(withoutWarnings(written.get("package-lock.json")).printAll()).isEqualTo(lock);

        // when
        RecipeRun rerun = new RegenerateLockFiles().run(new InMemoryLargeSourceSet(Arrays.asList(
                withoutWarnings(manifestAfter), withoutWarnings(written.get("package-lock.json")))), ctx);

        // then
        assertThat(rerun.getChangeset().getAllResults()).extracting(Result::getAfter)
                .filteredOn(after -> after != null && "package.json".equals(after.getSourcePath().toString()))
                .singleElement()
                .satisfies(after -> assertThat(after.getMarkers().findAll(Markup.Warn.class))
                        .extracting(Markup::getMessage)
                        .containsExactly(warning));
    }

    @Test
    void otherDependencyRecipeLeavingLockStaleKeepsMarkerInLineWithPackageJsonWithoutThisRecipe() {
        // given
        String manifest = """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "dependencies": {
                    "left-pad": "^1.3.0",
                    "is-number": "^7.0.0"
                  }
                }
                """;
        String lock = """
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
        Json.Document doc = (Json.Document) JsonParser.builder().build().parse(ctx, manifest).findFirst()
                .orElseThrow();
        doc = doc.withSourcePath(Paths.get("package.json"))
                .withMarkers(doc.getMarkers().add(markerOf(PackageManager.Npm, doc)));
        SourceFile parsedLock = JsonParser.builder().build().parse(ctx, lock).findFirst().orElseThrow()
                .withSourcePath(Paths.get("package-lock.json"));

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(new DeleteKey("$.dependencies.left-pad"),
                new RemoveDependency("is-number", null, null)))
                .run(new InMemoryLargeSourceSet(Arrays.asList(parsedLock, doc)), ctx);

        // then
        SourceFile manifestAfter = run.getChangeset().getAllResults().stream()
                .map(Result::getAfter)
                .filter(after -> after != null && "package.json".equals(after.getSourcePath().toString()))
                .findFirst().orElseThrow();
        assertThat(PackageJsonHelper.declaredDependencies(manifestAfter).getOrDefault("dependencies", Map.of()))
                .isEmpty();
        assertThat(PackageJsonHelper.lockedFields(manifestAfter.getMarkers().findFirst(NodeResolutionResult.class)
                .orElseThrow())).isEqualTo(PackageJsonHelper.lockedFields(manifestAfter));
    }

    @ParameterizedTest(name = "{0} {1}, lock first: {3}")
    @CsvSource(delimiter = '|', textBlock = """
            Npm         | npm/engines-change   | $.dependencies.has-flag=4.0.0 | false | pkg-after
            Npm         | npm/engines-change   | $.dependencies.has-flag=4.0.0 | true  | pkg-after
            Pnpm        | pnpm/fixture-v9-rm   | $.dependencies.ms             | false | pkg
            Pnpm        | pnpm/fixture-v9-rm   | $.dependencies.ms             | true  | pkg
            YarnClassic | yarn-classic/remove  | $.dependencies.left-pad       | false | pkg-after
            YarnClassic | yarn-classic/remove  | $.dependencies.left-pad       | true  | pkg-after
            YarnBerry   | yarn-berry/remove    | $.dependencies.debug          | false | pkg-after
            YarnBerry   | yarn-berry/remove    | $.dependencies.debug          | true  | pkg-after
            Bun         | bun/remove           | $.dependencies.left-pad       | false | pkg-after
            Bun         | bun/remove           | $.dependencies.left-pad       | true  | pkg-after
            """)
    void regeneratesLockOfEachPackageManager(PackageManager pm, String fixture, String edit, boolean lockFirst,
                                             String pkgAfter) {
        // given
        routeRecordedResponses(fixture);
        String manifest = resource(fixture + "/pkg-before");
        String lock = resource(fixture + "/before");
        String lockPath = lockFileOf(pm);
        Json.Document doc = (Json.Document) JsonParser.builder().build().parse(ctx, manifest).findFirst()
                .orElseThrow();
        doc = doc.withSourcePath(Paths.get("package.json"))
                .withMarkers(doc.getMarkers().add(markerOf(pm, doc)));
        SourceFile parsedLock = (lockPath.endsWith(".json") ?
                JsonParser.builder().build().parse(ctx, lock).findFirst().orElseThrow() :
                lockPath.endsWith(".yaml") ? YamlParser.builder().build().parse(ctx, lock).findFirst().orElseThrow() :
                        PlainText.builder().text(lock).build())
                .withSourcePath(Paths.get(lockPath));
        List<SourceFile> sources = lockFirst ? Arrays.asList(parsedLock, doc) : Arrays.asList(doc, parsedLock);
        String[] pathAndValue = edit.split("=", 2);
        Recipe directEdit = pathAndValue.length == 2 ?
                new ChangeValue(pathAndValue[0], "\"" + pathAndValue[1] + "\"") : new DeleteKey(pathAndValue[0]);

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(directEdit, new RegenerateLockFiles()))
                .run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        Map<String, SourceFile> written = new HashMap<>();
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile after = Objects.requireNonNull(result.getAfter());
            written.put(after.getSourcePath().toString(), after);
        }
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        assertThat(written).containsKeys("package.json", lockPath);
        assertThat(PackageJsonHelper.declaredDependencies(written.get("package.json")))
                .isEqualTo(PackageJsonHelper.declaredDependencies(JsonParser.builder().build()
                        .parse(ctx, resource(fixture + "/" + pkgAfter)).findFirst().orElseThrow()));
        SourceFile manifestAfter = written.get("package.json");
        assertThat(PackageJsonHelper.lockedFields(manifestAfter)).isEqualTo(PackageJsonHelper.lockedFields(
                manifestAfter.getMarkers().findFirst(NodeResolutionResult.class).orElseThrow()));
        assertThat(written.get(lockPath).printAll()).isEqualTo(resource(fixture + "/after"));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', textBlock = """
            webview      | webview
            ./webview    | webview
            ./*          | webview
            ./packages/* | packages/a
            """)
    void regeneratesTheYarnClassicWorkspaceRootLockOfAMemberWithoutItsOwn(String workspace, String member) {
        // given
        String fixture = "yarn-classic/remove";
        routeRecordedResponses(fixture);
        List<SourceFile> sources = yarnClassicWorkspace(workspace, member, PackageManager.YarnClassic,
                resource(fixture + "/pkg-before"));
        sources.add(PlainText.builder().sourcePath(Paths.get("yarn.lock")).text(resource(fixture + "/before")).build());

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(new DeleteKey("$.dependencies.left-pad"),
                new RegenerateLockFiles())).run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        Map<String, String> written = written(run);
        assertThat(written).containsOnlyKeys(member + "/package.json", "yarn.lock");
        assertThat(written.get("yarn.lock")).doesNotContain("left-pad@").contains("is-number@");
    }

    @Test
    void reportsTheStaleYarnClassicWorkspaceRootLockOfAMemberWithItsOwn() {
        // given
        String fixture = "yarn-classic/remove";
        routeRecordedResponses(fixture);
        String lock = resource(fixture + "/before");
        List<SourceFile> sources = yarnClassicWorkspace("./webview", "webview", PackageManager.YarnClassic,
                resource(fixture + "/pkg-before"));
        sources.add(PlainText.builder().sourcePath(Paths.get("yarn.lock")).text(lock).build());
        sources.add(PlainText.builder().sourcePath(Paths.get("webview/yarn.lock")).text(lock).build());

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(new DeleteKey("$.dependencies.left-pad"),
                new RegenerateLockFiles())).run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        Map<String, String> written = written(run);
        assertThat(written).containsOnlyKeys("webview/package.json", "webview/yarn.lock", "yarn.lock");
        assertThat(written.get("webview/yarn.lock")).doesNotContain("left-pad@").contains("is-number@");
        SourceFile rootLock = run.getChangeset().getAllResults().stream()
                .map(Result::getAfter)
                .filter(after -> after != null && "yarn.lock".equals(after.getSourcePath().toString()))
                .findFirst().orElseThrow();
        assertThat(withoutWarnings(rootLock).printAll()).isEqualTo(lock);
        assertThat(rootLock.getMarkers().findAll(Markup.Warn.class)).singleElement()
                .extracting(Markup.Warn::getMessage).asString()
                .contains(Paths.get("webview", "package.json").toString());
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).singleElement()
                .extracting(NodeLockRegenerationFailures.Row::getSourcePath)
                .isEqualTo(Paths.get("webview", "package.json").toString());
    }

    @Test
    void regeneratesTheYarnClassicWorkspaceRootLockOfAMemberMarkedAsNpms() {
        // given
        String fixture = "yarn-classic/remove";
        routeRecordedResponses(fixture);
        List<SourceFile> sources = yarnClassicWorkspace("./webview", "webview", PackageManager.Npm,
                resource(fixture + "/pkg-before"));
        sources.add(PlainText.builder().sourcePath(Paths.get("yarn.lock")).text(resource(fixture + "/before")).build());

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(new DeleteKey("$.dependencies.left-pad"),
                new RegenerateLockFiles())).run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        Map<String, String> written = written(run);
        assertThat(written).containsOnlyKeys("webview/package.json", "yarn.lock");
        assertThat(written.get("yarn.lock")).doesNotContain("left-pad@").contains("is-number@");
    }

    private List<SourceFile> yarnClassicWorkspace(String workspace, String member, PackageManager memberPm,
                                                  String memberManifest) {
        JsonParser parser = JsonParser.builder().build();
        Json.Document root = (Json.Document) parser.parse(ctx,
                        "{\"name\":\"root\",\"private\":true,\"workspaces\":[\"" + workspace + "\"]}")
                .findFirst().orElseThrow();
        root = root.withSourcePath(Paths.get("package.json"))
                .withMarkers(root.getMarkers().add(markerOf(PackageManager.YarnClassic, root)));
        Json.Document memberDoc = (Json.Document) parser.parse(ctx, memberManifest).findFirst().orElseThrow();
        memberDoc = memberDoc.withSourcePath(Paths.get(member, "package.json"))
                .withMarkers(memberDoc.getMarkers().add(markerOf(memberPm, memberDoc)));
        return new ArrayList<>(Arrays.asList(root, memberDoc));
    }

    private static Map<String, String> written(RecipeRun run) {
        Map<String, String> written = new HashMap<>();
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile after = Objects.requireNonNull(result.getAfter());
            written.put(after.getSourcePath().toString().replace('\\', '/'), after.printAll());
        }
        return written;
    }

    private static SourceFile withoutWarnings(SourceFile sourceFile) {
        return sourceFile.withMarkers(sourceFile.getMarkers().removeByType(Markup.Warn.class));
    }

    private static String lockFileOf(PackageManager pm) {
        return Objects.requireNonNull(LockFileRegeneration.forPackageManager(pm)).getLockFile();
    }

    private static NodeResolutionResult markerOf(PackageManager pm, Json.Document doc) {
        List<Dependency> dependencies = new ArrayList<>();
        for (Map.Entry<String, String> declared : PackageJsonHelper.declaredDependencies(doc)
                .getOrDefault("dependencies", Collections.emptyMap()).entrySet()) {
            dependencies.add(dependency(declared.getKey(), declared.getValue()));
        }
        return nodeResolutionResult(pm, dependencies.toArray(new Dependency[0]));
    }

    private void routeRecordedResponses(String fixture) {
        URL dir = RegenerateLockFilesTest.class.getResource("/lock/" + fixture + "/http");
        if (dir == null) {
            return;
        }
        try {
            File[] files = Objects.requireNonNull(new File(dir.toURI()).listFiles(File::isFile));
            for (File file : files) {
                if (file.getName().contains("@")) {
                    continue;
                }
                String route = file.getName().replaceFirst("-(\\d+\\.\\d+\\.\\d+[^/]*)$", "/$1");
                routes.put("https://registry.npmjs.org/" + route,
                        new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String resource(String name) {
        String body = optionalResource(name);
        assertThat(body).as(name).isNotNull();
        return body;
    }

    private static @Nullable String optionalResource(String name) {
        try (InputStream in = RegenerateLockFilesTest.class.getResourceAsStream("/lock/" + name)) {
            return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
