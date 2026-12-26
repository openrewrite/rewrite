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
import org.openrewrite.json.AddKeyValue;
import org.openrewrite.json.ChangeValue;
import org.openrewrite.json.DeleteKey;
import org.openrewrite.json.JsonIsoVisitor;
import org.openrewrite.json.JsonParser;
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Markup;
import org.openrewrite.test.RecipeQualityValidation;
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
import static org.openrewrite.test.RewriteTest.toRecipe;

class RegenerateLockFilesTest implements RewriteTest {

    private final Map<String, String> routes = new HashMap<>();
    private final Map<String, byte[]> tarballs = new HashMap<>();
    private ExecutionContext ctx;

    @BeforeEach
    void setUp() {
        routes.clear();
        tarballs.clear();
        HttpSender http = request -> {
            byte[] tarball = tarballs.get(request.getUrl().toString());
            String body = routes.get(request.getUrl().toString());
            byte[] bytes = tarball != null ? tarball : (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
            return new HttpSender.Response(tarball == null && body == null ? 404 : 200,
                    new ByteArrayInputStream(bytes), () -> {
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
        // the dependency recipes keep a lock's verdict for the next cycle when the edits it installs are visited first
        spec.executionContext(ctx)
          .recipeQualityValidation(RecipeQualityValidation.builder().executionContextUnchanged(false).build());
    }

    @Test
    void regeneratesLockAfterEarlierRecipeRemovedDependency() {
        rewriteRun(
                spec -> spec.recipes(new DeleteKey("$.dependencies.left-pad"), new RegenerateLockFiles())
                        .expectedCyclesThatMakeChanges(2),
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
                spec -> spec.recipes(new ChangeValue("$.engines.node", "\">=20\""), new RegenerateLockFiles())
                        .expectedCyclesThatMakeChanges(2),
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
    void regeneratesLockAfterEarlierRecipeChangedOverride() {
        routePackuments();
        rewriteRun(
                spec -> spec.recipes(new ChangeValue("$.overrides.ms", "\"2.1.3\""), new RegenerateLockFiles())
                        .expectedCyclesThatMakeChanges(2),
                packageJson(
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2),
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2.replace("2.1.2", "2.1.3")),
                        nodeResolutionResult(PackageManager.Npm, dependency("debug", "2.6.9"))
                                .withOverrides(Map.of("overrides", Map.of("ms", "2.1.2"))),
                        spec -> spec.afterRecipe(doc -> assertThat(doc.getMarkers()
                                .findFirst(NodeResolutionResult.class).orElseThrow().getOverrides())
                                .isEqualTo(Map.of("overrides", Map.of("ms", "2.1.3"))))
                ),
                packageLock(DEBUG_LOCK.formatted(MS_2_1_2), DEBUG_LOCK.formatted(MS_2_1_3), s -> s.noTrim())
        );
    }

    @Test
    void regeneratesLockAfterEarlierRecipeAddedOverride() {
        routePackuments();
        rewriteRun(
                spec -> spec.recipes(toRecipe(() -> Preconditions.check(new FindSourceFiles("package.json"),
                                new AddKeyValue("$", "overrides", "{\"ms\": \"2.1.3\"}", null).getVisitor())),
                        new RegenerateLockFiles()).expectedCyclesThatMakeChanges(2),
                packageJson(
                        DEBUG_MANIFEST.formatted(""),
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2.replace("2.1.2", "2.1.3")),
                        nodeResolutionResult(PackageManager.Npm, dependency("debug", "2.6.9"))
                                .withOverrides(Map.of())
                ),
                packageLock(DEBUG_LOCK.formatted(MS_2_0_0), DEBUG_LOCK.formatted(MS_2_1_3), s -> s.noTrim())
        );
    }

    @Test
    void regeneratesLockAfterEarlierRecipeRemovedOverride() {
        routePackuments();
        rewriteRun(
                spec -> spec.recipes(new DeleteKey("$.overrides"), new RegenerateLockFiles())
                        .expectedCyclesThatMakeChanges(2),
                packageJson(
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2),
                        """
                        {
                          "name": "app",
                          "version": "1.0.0",
                          "dependencies": {
                            "debug": "2.6.9"
                          }}
                        """,
                        nodeResolutionResult(PackageManager.Npm, dependency("debug", "2.6.9"))
                                .withOverrides(Map.of("overrides", Map.of("ms", "2.1.2")))
                ),
                packageLock(DEBUG_LOCK.formatted(MS_2_1_2), DEBUG_LOCK.formatted(MS_2_0_0)
                        .replace("\"node_modules/ms\"", "\"node_modules/debug/node_modules/ms\""), s -> s.noTrim())
        );
    }

    @Test
    void leavesLockAloneWhenOverridesAreOnlyReformatted() {
        rewriteRun(
                spec -> spec.recipes(toRecipe(() -> new JsonIsoVisitor<>() {
                    @Override
                    public Json.Literal visitLiteral(Json.Literal literal, ExecutionContext ctx) {
                        boolean manifest = "package.json".equals(getCursor().firstEnclosingOrThrow(Json.Document.class)
                                .getSourcePath().toString());
                        return manifest && "2.1.2".equals(literal.getValue()) ?
                                literal.withPrefix(literal.getPrefix().withWhitespace("   ")) : literal;
                    }
                }), new RegenerateLockFiles()),
                packageJson(
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2),
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2.replace(": \"2.1.2\"", ":   \"2.1.2\"")),
                        nodeResolutionResult(PackageManager.Npm, dependency("debug", "2.6.9"))
                                .withOverrides(Map.of("overrides", Map.of("ms", "2.1.2")))
                ),
                packageLock(DEBUG_LOCK.formatted(MS_2_1_2), null)
        );
    }

    @Test
    void leavesLockAloneWhenMarkerWasMadeWithoutReadingOverrides() {
        rewriteRun(
                spec -> spec.recipes(new ChangeValue("$.overrides.ms", "\"2.1.3\""), new RegenerateLockFiles()),
                packageJson(
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2),
                        DEBUG_MANIFEST.formatted(OVERRIDES_MS_2_1_2.replace("2.1.2", "2.1.3")),
                        nodeResolutionResult(PackageManager.Npm, dependency("debug", "2.6.9"))
                ),
                packageLock(DEBUG_LOCK.formatted(MS_2_1_2), null)
        );
    }

    @ParameterizedTest(name = "lock first: {0}")
    @CsvSource({"false", "true"})
    void regeneratesYarnClassicLockAfterEarlierRecipeChangedResolution(boolean lockFirst) {
        // given
        routePackuments();
        Json.Document doc = (Json.Document) JsonParser.builder().build()
                .parse(ctx, DEBUG_MANIFEST.formatted(RESOLUTIONS_MS_2_1_2)).findFirst().orElseThrow();
        doc = doc.withSourcePath(Paths.get("package.json")).withMarkers(doc.getMarkers().add(
                nodeResolutionResult(PackageManager.YarnClassic, dependency("debug", "2.6.9"))
                        .withOverrides(Map.of("resolutions", Map.of("ms", "2.1.2")))));
        SourceFile lock = PlainText.builder().sourcePath(Paths.get("yarn.lock"))
                .text(DEBUG_YARN_LOCK.formatted(YARN_MS_2_1_2)).build();
        List<SourceFile> sources = lockFirst ? Arrays.asList(lock, doc) : Arrays.asList(doc, lock);

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(
                new ChangeValue("$.resolutions.ms", "\"2.1.3\""), new RegenerateLockFiles()))
                .run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        Map<String, SourceFile> written = new HashMap<>();
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile after = Objects.requireNonNull(result.getAfter());
            written.put(after.getSourcePath().toString(), after);
        }
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        assertThat(written.get("package.json").printAll())
                .isEqualTo(DEBUG_MANIFEST.formatted(RESOLUTIONS_MS_2_1_2.replace("2.1.2", "2.1.3")));
        assertThat(written.get("yarn.lock").printAll()).isEqualTo(DEBUG_YARN_LOCK.formatted(YARN_MS_2_1_3));
        assertThat(PackageJsonHelper.lockedOverrides(written.get("package.json").getMarkers()
                .findFirst(NodeResolutionResult.class).orElseThrow()))
                .isEqualTo(Map.of("resolutions", Map.of("ms", "2.1.3")));
    }

    @ParameterizedTest(name = "lock first: {0}")
    @CsvSource({"false", "true"})
    void regeneratesPnpmLockAfterEarlierRecipeChangedPnpmOverride(boolean lockFirst) {
        // given
        routePackuments();
        String manifest = """
                {
                  "name": "app",
                  "version": "1.0.0",
                  "packageManager": "pnpm@9.15.9",
                  "dependencies": {
                    "debug": "2.6.9"
                  },
                  "pnpm": {
                    "overrides": {
                      "ms": "2.1.2"
                    }
                  }
                }
                """;
        Json.Document doc = (Json.Document) JsonParser.builder().build().parse(ctx, manifest).findFirst()
                .orElseThrow();
        doc = doc.withSourcePath(Paths.get("package.json")).withMarkers(doc.getMarkers().add(
                nodeResolutionResult(PackageManager.Pnpm, dependency("debug", "2.6.9"))
                        .withOverrides(Map.of("pnpm", Map.of("overrides", Map.of("ms", "2.1.2"))))));
        SourceFile lock = YamlParser.builder().build().parse(ctx, DEBUG_PNPM_LOCK.replace("2.1.3", "2.1.2")
                        .replace(MS_2_1_3_INTEGRITY, MS_2_1_2_INTEGRITY)).findFirst().orElseThrow()
                .withSourcePath(Paths.get("pnpm-lock.yaml"));
        List<SourceFile> sources = lockFirst ? Arrays.asList(lock, doc) : Arrays.asList(doc, lock);

        // when
        RecipeRun run = new CompositeRecipe(Arrays.asList(
                new ChangeValue("$.pnpm.overrides.ms", "\"2.1.3\""), new RegenerateLockFiles()))
                .run(new InMemoryLargeSourceSet(sources), ctx);

        // then
        Map<String, SourceFile> written = new HashMap<>();
        for (Result result : run.getChangeset().getAllResults()) {
            SourceFile after = Objects.requireNonNull(result.getAfter());
            written.put(after.getSourcePath().toString(), after);
        }
        assertThat(run.getDataTableRows(NodeLockRegenerationFailures.class)).isEmpty();
        assertThat(written.get("package.json").printAll()).isEqualTo(manifest.replace("2.1.2", "2.1.3"));
        assertThat(written.get("pnpm-lock.yaml").printAll()).isEqualTo(DEBUG_PNPM_LOCK);
        assertThat(PackageJsonHelper.lockedOverrides(written.get("package.json").getMarkers()
                .findFirst(NodeResolutionResult.class).orElseThrow()))
                .isEqualTo(Map.of("pnpm", Map.of("overrides", Map.of("ms", "2.1.3"))));
    }

    private static final String MS_2_1_2_INTEGRITY =
            "sha512-sGkPx+VjMtmA6MX27oA4FBFELFCZZ4S4XqeGOXCv68tT+jb3vk/RyaKWP0PTKyWtmLSM0b+adUTEvbs1PEaH2w==";

    private static final String MS_2_1_3_INTEGRITY =
            "sha512-6FlzubTLZG3J2a/NVCAleEhjzq5oxgHyaCU9yYXvcLsvoVaHJq/s5xXI6/XXP6tz7R9xAOtHnSO/tXtF3WRTlA==";

    private static final String DEBUG_PNPM_LOCK = """
            lockfileVersion: '9.0'

            settings:
              autoInstallPeers: true
              excludeLinksFromLockfile: false

            overrides:
              ms: 2.1.3

            importers:

              .:
                dependencies:
                  debug:
                    specifier: 2.6.9
                    version: 2.6.9

            packages:

              debug@2.6.9:
                resolution: {integrity: sha512-bC7ElrdJaJnPbAP+1EotYvqZsb3ecl5wi6Bfi6BJTUcNowp6cvspg0jXznRTKDjm/E7AdgFBVeAPVMNcKGsHMA==}
                peerDependencies:
                  supports-color: '*'
                peerDependenciesMeta:
                  supports-color:
                    optional: true

              ms@2.1.3:
                resolution: {integrity: %s}

            snapshots:

              debug@2.6.9:
                dependencies:
                  ms: 2.1.3

              ms@2.1.3: {}
            """.formatted(MS_2_1_3_INTEGRITY);

    private static final String DEBUG_MANIFEST = """
            {
              "name": "app",
              "version": "1.0.0",
              "dependencies": {
                "debug": "2.6.9"
              }%s
            }
            """;

    private static final String OVERRIDES_MS_2_1_2 = """
            ,
              "overrides": {
                "ms": "2.1.2"
              }""";

    private static final String RESOLUTIONS_MS_2_1_2 = OVERRIDES_MS_2_1_2.replace("overrides", "resolutions");

    private static final String DEBUG_LOCK = """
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
                    "debug": "2.6.9"
                  }
                },
                "node_modules/debug": {
                  "version": "2.6.9",
                  "resolved": "https://registry.npmjs.org/debug/-/debug-2.6.9.tgz",
                  "integrity": "sha512-bC7ElrdJaJnPbAP+1EotYvqZsb3ecl5wi6Bfi6BJTUcNowp6cvspg0jXznRTKDjm/E7AdgFBVeAPVMNcKGsHMA==",
                  "license": "MIT",
                  "dependencies": {
                    "ms": "2.0.0"
                  }
                },
                "node_modules/ms": {
            %s
                  "license": "MIT"
                }
              }
            }
            """;

    private static final String MS_2_0_0 = """
                  "version": "2.0.0",
                  "resolved": "https://registry.npmjs.org/ms/-/ms-2.0.0.tgz",
                  "integrity": "sha512-Tpp60P6IUJDTuOq/5Z8cdskzJujfwqfOTkrwIwj7IRISpnkJnT6SyJ4PCPnGMoFjC9ddhal5KVIYtAt97ix05A==",\
            """;

    private static final String MS_2_1_2 = """
                  "version": "2.1.2",
                  "resolved": "https://registry.npmjs.org/ms/-/ms-2.1.2.tgz",
                  "integrity": "sha512-sGkPx+VjMtmA6MX27oA4FBFELFCZZ4S4XqeGOXCv68tT+jb3vk/RyaKWP0PTKyWtmLSM0b+adUTEvbs1PEaH2w==",\
            """;

    private static final String MS_2_1_3 = """
                  "version": "2.1.3",
                  "resolved": "https://registry.npmjs.org/ms/-/ms-2.1.3.tgz",
                  "integrity": "sha512-6FlzubTLZG3J2a/NVCAleEhjzq5oxgHyaCU9yYXvcLsvoVaHJq/s5xXI6/XXP6tz7R9xAOtHnSO/tXtF3WRTlA==",\
            """;

    private static final String DEBUG_YARN_LOCK = """
            # THIS IS AN AUTOGENERATED FILE. DO NOT EDIT THIS FILE DIRECTLY.
            # yarn lockfile v1


            debug@2.6.9:
              version "2.6.9"
              resolved "https://registry.yarnpkg.com/debug/-/debug-2.6.9.tgz#5d128515df134ff327e90a4c93f4e077a536341f"
              integrity sha512-bC7ElrdJaJnPbAP+1EotYvqZsb3ecl5wi6Bfi6BJTUcNowp6cvspg0jXznRTKDjm/E7AdgFBVeAPVMNcKGsHMA==
              dependencies:
                ms "2.0.0"

            %s
            """;

    private static final String YARN_MS_2_1_2 = """
            ms@2.0.0, ms@2.1.2:
              version "2.1.2"
              resolved "https://registry.yarnpkg.com/ms/-/ms-2.1.2.tgz#d09d1f357b443f493382a8eb3ccd183872ae6009"
              integrity sha512-sGkPx+VjMtmA6MX27oA4FBFELFCZZ4S4XqeGOXCv68tT+jb3vk/RyaKWP0PTKyWtmLSM0b+adUTEvbs1PEaH2w==\
            """;

    private static final String YARN_MS_2_1_3 = """
            ms@2.0.0, ms@2.1.3:
              version "2.1.3"
              resolved "https://registry.yarnpkg.com/ms/-/ms-2.1.3.tgz#574c8138ce1d2b5861f0b44579dbadd60c6615b2"
              integrity sha512-6FlzubTLZG3J2a/NVCAleEhjzq5oxgHyaCU9yYXvcLsvoVaHJq/s5xXI6/XXP6tz7R9xAOtHnSO/tXtF3WRTlA==\
            """;

    private void routePackuments() {
        Map<String, String> shasums = new LinkedHashMap<>();
        shasums.put("2.0.0", "5608aeadfc00be6c2901df5f9861788de0d597c8");
        shasums.put("2.1.2", "d09d1f357b443f493382a8eb3ccd183872ae6009");
        shasums.put("2.1.3", "574c8138ce1d2b5861f0b44579dbadd60c6615b2");
        Map<String, String> integrities = Map.of(
                "2.0.0", "sha512-Tpp60P6IUJDTuOq/5Z8cdskzJujfwqfOTkrwIwj7IRISpnkJnT6SyJ4PCPnGMoFjC9ddhal5KVIYtAt97ix05A==",
                "2.1.2", "sha512-sGkPx+VjMtmA6MX27oA4FBFELFCZZ4S4XqeGOXCv68tT+jb3vk/RyaKWP0PTKyWtmLSM0b+adUTEvbs1PEaH2w==",
                "2.1.3", "sha512-6FlzubTLZG3J2a/NVCAleEhjzq5oxgHyaCU9yYXvcLsvoVaHJq/s5xXI6/XXP6tz7R9xAOtHnSO/tXtF3WRTlA==");
        StringJoiner versions = new StringJoiner(", ");
        for (Map.Entry<String, String> shasum : shasums.entrySet()) {
            String version = """
                    {"name": "ms", "version": "%1$s", "license": "MIT", "dist": {"shasum": "%2$s", \
                    "tarball": "https://registry.npmjs.org/ms/-/ms-%1$s.tgz", "integrity": "%3$s"}}\
                    """.formatted(shasum.getKey(), shasum.getValue(), integrities.get(shasum.getKey()));
            routes.put("https://registry.npmjs.org/ms/" + shasum.getKey(), version);
            versions.add("\"" + shasum.getKey() + "\": " + version);
        }
        routes.put("https://registry.npmjs.org/ms",
                "{\"name\": \"ms\", \"dist-tags\": {\"latest\": \"2.1.3\"}, \"versions\": {" + versions + "}}");
        routes.put("https://registry.npmjs.org/debug", """
                {"name": "debug", "dist-tags": {"latest": "2.6.9"}, "versions": {"2.6.9": {"name": "debug",
                  "version": "2.6.9", "license": "MIT", "dependencies": {"ms": "2.0.0"}, "dist": {
                    "shasum": "5d128515df134ff327e90a4c93f4e077a536341f",
                    "tarball": "https://registry.npmjs.org/debug/-/debug-2.6.9.tgz",
                    "integrity": "sha512-bC7ElrdJaJnPbAP+1EotYvqZsb3ecl5wi6Bfi6BJTUcNowp6cvspg0jXznRTKDjm/E7AdgFBVeAPVMNcKGsHMA=="}}}}
                """);
        try (InputStream in = RegenerateLockFilesTest.class.getResourceAsStream("regenerate-lock-files/ms-2.1.3.tgz")) {
            tarballs.put("https://registry.yarnpkg.com/ms/-/ms-2.1.3.tgz", Objects.requireNonNull(in).readAllBytes());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
