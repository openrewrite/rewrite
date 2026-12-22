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
package org.openrewrite.python;

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junitpioneer.jupiter.ExpectedToFail;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.python.internal.pipfilelock.PipfileLockHash;
import org.openrewrite.python.internal.poetrylock.PoetryContentHash;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.io.IOException;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.json.Assertions.json;
import static org.openrewrite.python.Assertions.*;

/**
 * Two dependency recipes chained on one project, each of which succeeds alone. The recipes regenerate a lock from
 * the text they captured while scanning, so the second recipe cannot see what the first did to the lock. Pipenv and
 * Poetry then refuse the second edit as a stale content hash. uv has no hash and redoes the first recipe's edits, so
 * its chains pass and pin that behaviour.
 */
class ChainedDependencyRecipesTest implements RewriteTest {

    private static final String STALE_LOCK = "regenerates from the lock text captured at scan time";

    MockWebServer server;
    ExecutionContext ctx;
    final Map<String, MockResponse> routes = new HashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                MockResponse response = routes.get(request.getPath());
                return response != null ? response : new MockResponse().setResponseCode(404);
            }
        });
        server.start();
        ctx = new InMemoryExecutionContext(t -> {
            throw new RuntimeException(t);
        });
        PythonExecutionContextView.view(ctx).setPackageIndexes(List.of(
          new PythonPackageIndex("pypi", server.url("/simple").toString(), true, null, null, false)));
        serve("click", "8.1.7", "8.1.8");
        serve("six", "1.16.0", "1.17.0");
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
        routes.clear();
    }

    private void serve(String name, String... versions) {
        StringJoiner files = new StringJoiner(", ");
        for (String version : versions) {
            String wheel = name + "-" + version + "-py3-none-any.whl";
            files.add(("{\"filename\": \"%s\", \"url\": \"/packages/%s\", \"hashes\": {\"sha256\": \"%s\"}, " +
                       "\"core-metadata\": true}").formatted(wheel, wheel, "a".repeat(64)));
            routes.put("/packages/" + wheel + ".metadata", new MockResponse().setBody("""
              Metadata-Version: 2.1
              Name: %s
              Version: %s
              """.formatted(name, version)));
        }
        routes.put("/simple/" + name + "/", new MockResponse()
          .setHeader("Content-Type", "application/vnd.pypi.simple.v1+json")
          .setBody("{\"files\": [" + files + "]}"));
    }

    private void chained(RecipeSpec spec, Recipe first, Recipe second) {
        spec.recipes(first, second)
          .executionContext(ctx)
          .afterRecipe(run -> assertThat(run.getDataTableRows(PythonLockRegenerationFailures.class))
            .as("lock regeneration failures").isEmpty());
    }

    private static Toml.Document toml(String text) {
        return (Toml.Document) new TomlParser().parse(new InMemoryExecutionContext(), text)
          .findFirst().orElseThrow();
    }

    // Pipenv: each removal alone edits the Pipfile and its lock.

    private static final String PIPFILE = """
      [packages]
      click = ">=8.0"
      six = ">=1.16"
      """;

    @Test
    @Timeout(120)
    void pipenvEachRemovalAloneSucceeds() {
        rewriteRun(
          spec -> spec.recipe(new RemoveDependency("click", null, null)).executionContext(ctx),
          pipfile(PIPFILE, s -> s.after(actual -> {
              assertThat(actual).doesNotContain("click").contains("six");
              return actual;
          })),
          json(pipfileLockText(), s -> s.path("Pipfile.lock").noTrim().after(actual -> {
              assertThat(actual).doesNotContain("\"click\"").contains("\"six\"");
              return actual;
          }))
        );
    }

    @ExpectedToFail(STALE_LOCK)
    @Test
    @Timeout(120)
    void pipenvManifestVisitedBeforeLock() {
        rewriteRun(
          spec -> chained(spec, new RemoveDependency("click", null, null), new RemoveDependency("six", null, null)),
          pipfileWithoutBoth(),
          pipfileLockWithoutBoth()
        );
    }

    @ExpectedToFail(STALE_LOCK)
    @Test
    @Timeout(120)
    void pipenvLockVisitedBeforeManifest() {
        rewriteRun(
          spec -> chained(spec, new RemoveDependency("click", null, null), new RemoveDependency("six", null, null)),
          pipfileLockWithoutBoth(),
          pipfileWithoutBoth()
        );
    }

    private static SourceSpecs pipfileWithoutBoth() {
        return pipfile(PIPFILE, s -> s.after(actual -> {
            assertThat(actual).doesNotContain("click").doesNotContain("six");
            return actual;
        }));
    }

    private static SourceSpecs pipfileLockWithoutBoth() {
        return json(pipfileLockText(), s -> s.path("Pipfile.lock").noTrim().after(actual -> {
            assertThat(actual).as("the lock after both removals")
              .doesNotContain("\"click\"").doesNotContain("\"six\"");
            return actual;
        }));
    }

    private static String pipfileLockText() {
        Map<String, Object> pypi = new LinkedHashMap<>();
        pypi.put("name", "pypi");
        pypi.put("url", "https://pypi.org/simple");
        pypi.put("verify_ssl", true);
        String hash = PipfileLockHash.hash(toml(PIPFILE), List.of(pypi), PipfileLockHash.HashVariant.LEGACY);
        return """
          {
              "_meta": {
                  "hash": {
                      "sha256": "%s"
                  },
                  "pipfile-spec": 6,
                  "requires": {},
                  "sources": [
                      {
                          "name": "pypi",
                          "url": "https://pypi.org/simple",
                          "verify_ssl": true
                      }
                  ]
              },
              "default": {
                  "click": {
                      "hashes": [
                          "sha256:%s"
                      ],
                      "index": "pypi",
                      "version": "==8.1.7"
                  },
                  "six": {
                      "hashes": [
                          "sha256:%s"
                      ],
                      "index": "pypi",
                      "version": "==1.16.0"
                  }
              },
              "develop": {}
          }
          """.formatted(hash, "a".repeat(64), "a".repeat(64));
    }

    // uv: removal needs no index; the engine diffs the edited manifest against the lock's requires-dist.

    private static final String UV_PYPROJECT = """
      [project]
      name = "chained"
      version = "0.1.0"
      requires-python = ">=3.12"
      dependencies = [
          "click>=8.0",
          "six>=1.16",
      ]

      [tool.uv]
      """;

    private static final String UV_LOCK = """
      version = 1
      revision = 3
      requires-python = ">=3.12"

      [[package]]
      name = "chained"
      version = "0.1.0"
      source = { virtual = "." }
      dependencies = [
          { name = "click" },
          { name = "six" },
      ]

      [package.metadata]
      requires-dist = [
          { name = "click", specifier = ">=8.0" },
          { name = "six", specifier = ">=1.16" },
      ]

      [[package]]
      name = "click"
      version = "8.1.7"
      source = { registry = "https://pypi.org/simple" }
      wheels = [
          { url = "https://files.pythonhosted.org/packages/click-8.1.7-py3-none-any.whl", hash = "sha256:%1$s" },
      ]

      [[package]]
      name = "six"
      version = "1.16.0"
      source = { registry = "https://pypi.org/simple" }
      wheels = [
          { url = "https://files.pythonhosted.org/packages/six-1.16.0-py3-none-any.whl", hash = "sha256:%1$s" },
      ]
      """.formatted("a".repeat(64));

    @Test
    @Timeout(120)
    void uvEachRemovalAloneSucceeds() {
        rewriteRun(
          spec -> spec.recipe(new RemoveDependency("click", null, null)).executionContext(ctx),
          pyproject(UV_PYPROJECT, s -> s.after(actual -> {
              assertThat(actual).doesNotContain("click").contains("six");
              return actual;
          })),
          uvLock(UV_LOCK, s -> s.noTrim().after(actual -> {
              assertThat(actual).doesNotContain("\"click\"").contains("\"six\"");
              return actual;
          }))
        );
    }

    @Test
    @Timeout(120)
    void uvManifestVisitedBeforeLock() {
        rewriteRun(
          spec -> chained(spec, new RemoveDependency("click", null, null), new RemoveDependency("six", null, null)),
          uvPyprojectWithoutBoth(),
          uvLockWithoutBoth()
        );
    }

    @Test
    @Timeout(120)
    void uvLockVisitedBeforeManifest() {
        rewriteRun(
          spec -> chained(spec, new RemoveDependency("click", null, null), new RemoveDependency("six", null, null)),
          uvLockWithoutBoth(),
          uvPyprojectWithoutBoth()
        );
    }

    private static SourceSpecs uvPyprojectWithoutBoth() {
        return pyproject(UV_PYPROJECT, s -> s.after(actual -> {
            assertThat(actual).doesNotContain("click").doesNotContain("six");
            return actual;
        }));
    }

    private static SourceSpecs uvLockWithoutBoth() {
        return uvLock(UV_LOCK, s -> s.noTrim().after(actual -> {
            assertThat(actual).as("the lock after both removals")
              .doesNotContain("\"click\"").doesNotContain("\"six\"");
            return actual;
        }));
    }

    // Poetry: removal is not supported, so the chain bumps two leaves.

    private static final String POETRY_PYPROJECT = """
      [project]
      name = "chained"
      version = "0.1.0"
      requires-python = ">=3.10"
      dependencies = ["click==8.1.7", "six==1.16.0"]

      [tool.poetry]
      package-mode = false
      """;

    @Test
    @Timeout(120)
    void poetryEachUpgradeAloneSucceeds() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("click", "==8.1.8", null, null)).executionContext(ctx),
          pyproject(POETRY_PYPROJECT, s -> s.after(actual -> {
              assertThat(actual).contains("click==8.1.8").contains("six==1.16.0");
              return actual;
          })),
          poetryLock(poetryLockText(), s -> s.noTrim().after(actual -> {
              assertThat(actual).contains("version = \"8.1.8\"").contains("version = \"1.16.0\"");
              return actual;
          }))
        );
    }

    @ExpectedToFail(STALE_LOCK)
    @Test
    @Timeout(120)
    void poetryLockVisitedBeforeManifest() {
        rewriteRun(
          spec -> chained(spec, new UpgradeDependencyVersion("click", "==8.1.8", null, null),
            new UpgradeDependencyVersion("six", "==1.17.0", null, null)),
          poetryLockWithBoth(),
          poetryPyprojectWithBoth()
        );
    }

    @ExpectedToFail(STALE_LOCK)
    @Test
    @Timeout(120)
    void poetryManifestVisitedBeforeLock() {
        rewriteRun(
          spec -> chained(spec, new UpgradeDependencyVersion("click", "==8.1.8", null, null),
            new UpgradeDependencyVersion("six", "==1.17.0", null, null)),
          poetryPyprojectWithBoth(),
          poetryLockWithBoth()
        );
    }

    private static SourceSpecs poetryPyprojectWithBoth() {
        return pyproject(POETRY_PYPROJECT, s -> s.after(actual -> {
            assertThat(actual).contains("click==8.1.8").contains("six==1.17.0");
            return actual;
        }));
    }

    private static SourceSpecs poetryLockWithBoth() {
        return poetryLock(poetryLockText(), s -> s.noTrim().after(actual -> {
            assertThat(actual).as("the lock after both upgrades")
              .contains("version = \"8.1.8\"").contains("version = \"1.17.0\"");
            return actual;
        }));
    }

    private static String poetryLockText() {
        return """
          # This file is automatically @generated by Poetry 2.4.1 and should not be changed by hand.

          [[package]]
          name = "click"
          version = "8.1.7"
          description = ""
          optional = false
          python-versions = "*"
          groups = ["main"]
          files = [
              {file = "click-8.1.7-py3-none-any.whl", hash = "sha256:%1$s"},
          ]

          [[package]]
          name = "six"
          version = "1.16.0"
          description = ""
          optional = false
          python-versions = "*"
          groups = ["main"]
          files = [
              {file = "six-1.16.0-py3-none-any.whl", hash = "sha256:%1$s"},
          ]

          [metadata]
          lock-version = "2.1"
          python-versions = ">=3.10"
          content-hash = "%2$s"
          """.formatted("a".repeat(64), PoetryContentHash.hash(toml(POETRY_PYPROJECT)));
    }
}
