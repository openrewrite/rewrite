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
package org.openrewrite.python.internal.poetrylock;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.python.PythonExecutionContextView;
import org.openrewrite.python.PythonPackageIndex;
import org.openrewrite.python.internal.LockFileRegeneration.Kind;
import org.openrewrite.python.internal.LockFileRegeneration.Reason;
import org.openrewrite.python.internal.LockFileRegeneration.Result;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.python.internal.poetrylock.PoetryLockFixtures.lockEdit;
import static org.openrewrite.python.internal.poetrylock.PoetryLockFixtures.resource;

/**
 * Golden scenarios replay Poetry 2.4.1 runs against pypi.org (see the fixture README); the
 * recorded index/metadata responses under {@code /lock/poetry/http/} keep the tests offline.
 */
class PoetryLockEngineTest {

    RoutedHttp http;
    ExecutionContext ctx;

    @BeforeEach
    void setUp() {
        http = new RoutedHttp();
        ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        HttpSenderExecutionContextView.view(ctx).setHttpSender(http);
        PythonExecutionContextView.view(ctx).setPackageIndexes(List.of(
                new PythonPackageIndex("pypi", "https://pypi.org/simple", true, null, null, false)));
    }

    private void stubPypiSix() {
        http.route("https://pypi.org/simple/six/", resource("http/six-simple-json"));
        http.route("https://files.pythonhosted.org/packages/b7/ce/149a00dd41f10bc29e5921b496af8b574d8413afcd5e30dfa0ed46c2cc5e/six-1.17.0-py2.py3-none-any.whl.metadata",
                resource("http/six-1.17.0-py2.py3-none-any.whl.metadata"));
    }

    @Test
    void pinBumpMatchesRealPoetryByteForByte() {
        stubPypiSix();
        Result result = PoetryLockEngine.regenerate(
                resource("i-upgrade/pyproject.toml.after"),
                resource("i-upgrade/poetry.lock.before"),
                ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent()).isEqualTo(resource("i-upgrade/poetry.lock.after"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"poetry-1.8", "poetry-1.4"})
    void poetry1LockMatchesItsOwnRelock(String fixture) {
        stubPypiSix();
        Result result = PoetryLockEngine.regenerate(
                lockEdit(fixture + "/after.toml"),
                lockEdit(fixture + "/before.toml"),
                lockEdit(fixture + "/before.lock"),
                ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent()).isEqualTo(lockEdit(fixture + "/after.lock"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"poetry-1.8", "poetry-1.4"})
    void poetry1LockDropsARemovedPackageAndItsExtra(String fixture) {
        String original = lockEdit(fixture + "/after.toml");
        Result result = PoetryLockEngine.regenerate(
                original.replaceAll("colorama = .*\n", "").replace("[\"colorama\"]", "[]"),
                original, lockEdit(fixture + "/after.lock"), ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent())
          .doesNotContain("name = \"colorama\"").contains("[extras]\ncolor = []\n", "name = \"six\"", "name = \"iniconfig\"");
        assertThat(http.requests).isEmpty();
    }

    @Test
    void poetry1DoesNotReadTheProjectTable() {
        String original = "[project]\nname = \"app\"\ndependencies = [\"six==1.16.0\"]\n\n" + lockEdit("poetry-1.8/before.toml");
        Result result = PoetryLockEngine.regenerate(original.replace("six==1.16.0", "six==1.17.0"), original,
                lockEdit("poetry-1.8/before.lock"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(http.requests).isEmpty();
    }

    @Test
    void releaseMustSupportTheOldestPythonOfARangeWithAnUpperBound() {
        http.route("https://pypi.org/simple/six/", """
          {"name": "six", "files": [
            {"filename": "six-1.17.0-py3-none-any.whl", "url": "https://files.example/six-1.17.0.whl", "hashes": {"sha256": "a"}, "requires-python": ">=3.10", "core-metadata": true},
            {"filename": "six-1.18.0-py3-none-any.whl", "url": "https://files.example/six-1.18.0.whl", "hashes": {"sha256": "b"}, "requires-python": ">=3.11", "core-metadata": true}]}
          """);
        http.route("https://files.example/six-1.17.0.whl.metadata", "Metadata-Version: 2.1\nName: six\nVersion: 1.17.0\n");
        String pyproject = resource("i-upgrade/pyproject.toml.after").replace("six = \"1.17.0\"", "six = \">=1.17.0\"")
          .replace("python = \"^3.10\"", "python = \">=3.10,<3.14\"");
        String lock = resource("i-upgrade/poetry.lock.before")
          .replace("python-versions = \"^3.10\"", "python-versions = \">=3.10,<3.14\"");
        assertThat(pyproject).contains(">=1.17.0", "<3.14");
        assertThat(lock).contains("<3.14");
        assertThat(PoetryLockEngine.regenerate(pyproject, lock, ctx).getLockFileContent())
          .contains("version = \"1.17.0\"").doesNotContain("1.18.0");

        // under this marker the release may drop the project's oldest Python
        String marked = lock.replace("groups = [\"main\"]", "groups = [\"main\"]\nmarkers = \"python_version >= \\\"3.11\\\"\"");
        assertThat(marked).isNotEqualTo(lock);
        Result result = PoetryLockEngine.regenerate(pyproject, marked, ctx);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("needed only under a marker");
    }

    @Test
    void noOpRelockIsByteIdenticalWithoutNetwork() {
        Result result = PoetryLockEngine.regenerate(
                resource("i-upgrade/pyproject.toml.after"),
                resource("i-upgrade/poetry.lock.after"),
                ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent()).isEqualTo(resource("i-upgrade/poetry.lock.after"));
        assertThat(http.requests).isEmpty();
    }

    // written by Poetry 2.2.1, whose content-hash leaves [dependency-groups] out
    private static final String GROUPS_PYPROJECT = """
      [project]
      name = "app"
      version = "0.1.0"
      requires-python = ">=3.10"
      dependencies = ["six==1.16.0"]

      [dependency-groups]
      dev = ["iniconfig==2.0.0"]

      [tool.poetry]
      package-mode = false
      """;

    private static final String GROUPS_LOCK = """
      # This file is automatically @generated by Poetry 2.2.1 and should not be changed by hand.

      [[package]]
      name = "iniconfig"
      version = "2.0.0"
      description = "brain-dead simple config-ini parsing"
      optional = false
      python-versions = ">=3.7"
      groups = ["dev"]
      files = [
          {file = "iniconfig-2.0.0-py3-none-any.whl", hash = "sha256:b6a85871a79d2e3b22d2d1b94ac2824226a63c6b741c88f7ae975f18b6778374"},
          {file = "iniconfig-2.0.0.tar.gz", hash = "sha256:2d91e135bf72d31a410b17c16da610a82cb55f6b0477d1a902134b24a455b8b3"},
      ]

      [[package]]
      name = "six"
      version = "1.16.0"
      description = "Python 2 and 3 compatibility utilities"
      optional = false
      python-versions = ">=2.7, !=3.0.*, !=3.1.*, !=3.2.*"
      groups = ["main"]
      files = [
          {file = "six-1.16.0-py2.py3-none-any.whl", hash = "sha256:8abb2f1d86890a2dfb989f9a77cfcfd3e47c2a354b01111771326f8aa26e0254"},
          {file = "six-1.16.0.tar.gz", hash = "sha256:1e61c37477a1626458e36f7b1d82aa5c9b094fa4802892072e49de9c60c4c926"},
      ]

      [metadata]
      lock-version = "2.1"
      python-versions = ">=3.10"
      content-hash = "ca88747b8f39844f7d69d8841a83e7bac559f7b7e421744afc750803934efca8"
      """;

    @Test
    void lockWrittenBeforePoetry23KeepsAHashWithoutDependencyGroups() {
        stubPypiSix();
        String edited = GROUPS_PYPROJECT.replace("six==1.16.0", "six==1.17.0");
        Result result = PoetryLockEngine.regenerate(edited, GROUPS_PYPROJECT, GROUPS_LOCK, ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent())
          .contains("version = \"1.17.0\"")
          // what `poetry lock` 2.2.1 records for the edited manifest
          .contains("content-hash = \"22e8804619717a0c6c87cd767ebde43ad60d170df1f16389a19ce264521453e2\"");

        // Poetry accepts that hash only from a lock an older version wrote
        result = PoetryLockEngine.regenerate(edited, GROUPS_PYPROJECT, GROUPS_LOCK.replace("Poetry 2.2.1", "Poetry 2.3.0"), ctx);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.PM_REJECTS);
        assertThat(result.getFailure().getDetail()).contains("out of date");
    }

    @Test
    void dependencyGroupsAreNotAddedToALockWhosePoetryIgnoresThem() {
        // Poetry 2.1.4 locks this manifest with the same hash and without iniconfig
        int iniconfig = GROUPS_LOCK.indexOf("[[package]]");
        String lock = GROUPS_LOCK.substring(0, iniconfig).replace("2.2.1", "2.1.4") +
                      GROUPS_LOCK.substring(GROUPS_LOCK.indexOf("[[package]]", iniconfig + 1));
        assertThat(lock).contains("six").doesNotContain("iniconfig");
        Result result = PoetryLockEngine.regenerate(GROUPS_PYPROJECT.replace("iniconfig==2.0.0", "iniconfig==2.1.0"),
          GROUPS_PYPROJECT, lock, ctx);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("does not read");
    }

    @Test
    void addingDependencyDefersToResolution() {
        String pyproject = resource("a-minimal/pyproject.toml")
                .replace("six = \"1.16.0\"", "six = \"1.16.0\"\nattrs = \"25.1.0\"");
        Result result = PoetryLockEngine.regenerate(pyproject, resource("a-minimal/poetry.lock"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(http.requests).isEmpty();
    }

    @Test
    void removingDependencyDefersToResolution() {
        String pyproject = resource("e-groups/pyproject.toml")
                .replace("\niniconfig = \"2.0.0\"", "");
        Result result = PoetryLockEngine.regenerate(pyproject, resource("e-groups/poetry.lock"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
    }

    @Test
    void lockWrittenBeforePoetry13IsNamedByItsLockVersion() {
        String lock = """
          [[package]]
          name = "six"
          version = "1.16.0"
          description = "Python 2 and 3 compatibility utilities"
          optional = false
          python-versions = ">=2.7, !=3.0.*, !=3.1.*, !=3.2.*"
          files = []

          [metadata]
          lock-version = "1.1"
          python-versions = "^3.10"
          content-hash = "0000"
          """;
        Result result = PoetryLockEngine.regenerate(resource("e-groups/pyproject.toml"), lock, ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.MALFORMED_LOCK);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail())
          .contains("Unsupported poetry.lock lock-version: 1.1; the native engine reads lock-versions 2.0 and 2.1");
    }

    @Test
    void changingADeclarationsMarkerDefersToResolution() {
        String original = resource("e-groups/pyproject.toml");
        String edited = original.replace("six = \"1.16.0\"",
                "six = { version = \"1.16.0\", markers = \"python_version < '3.12'\" }");
        Result result = PoetryLockEngine.regenerate(edited, original, resource("e-groups/poetry.lock"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
        assertThat(result.getFailure().getDetail()).contains("more than the version of six");
        assertThat(http.requests).isEmpty();
    }

    @Test
    void raisingPythonIsRefusedRatherThanLeavingPythonVersionsBehind() {
        String original = resource("i-upgrade/pyproject.toml.before");
        String edited = original.replace("python = \"^3.10\"", "python = \"^3.11\"");
        Result result = PoetryLockEngine.regenerate(edited, original, resource("i-upgrade/poetry.lock.before"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
        assertThat(result.getFailure().getDetail()).contains("Python constraint");
        assertThat(http.requests).isEmpty();
    }

    @Test
    void raisingRequiresPythonWithoutTheOriginalIsRefused() {
        String edited = resource("j-modern-upgrade/pyproject.toml.before")
                .replace("requires-python = \">=3.10\"", "requires-python = \">=3.11\"");
        Result result = PoetryLockEngine.regenerate(edited, resource("j-modern-upgrade/poetry.lock.before"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
        assertThat(result.getFailure().getDetail()).contains("Python constraint");
        assertThat(http.requests).isEmpty();
    }

    @Test
    void lockFollowsTheLegacyDevDependencies() {
        stubPypiSix();
        String original = resource("i-upgrade/pyproject.toml.before")
                .replace("six = \"1.16.0\"", "\n[tool.poetry.dev-dependencies]\nsix = \"1.16.0\"");
        String lock = resource("i-upgrade/poetry.lock.before")
                .replace("groups = [\"main\"]", "groups = [\"dev\"]")
                .replaceFirst("content-hash = \"[^\"]+\"", "content-hash = \"" +
                                                           PoetryContentHash.hash((Toml.Document) new TomlParser().parse(original).findFirst().orElseThrow()) + "\"");
        Result result = PoetryLockEngine.regenerate(original.replace("1.16.0", "1.17.0"), original, lock, ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent()).contains("version = \"1.17.0\"", "groups = [\"dev\"]");
    }

    @Test
    void lockOutOfDateBeforeTheEditIsRefused() {
        stubPypiSix();
        // attrs is declared but absent from the lock, whose hash records the manifest without it. poetry relocks that
        // drift too, and refreshing the hash over it would make the stale lock pass `poetry check --lock`.
        String original = resource("i-upgrade/pyproject.toml.before")
                .replace("six = \"1.16.0\"", "six = \"1.16.0\"\nattrs = \"25.1.0\"");
        String edited = resource("i-upgrade/pyproject.toml.after")
                .replace("six = \"1.17.0\"", "six = \"1.17.0\"\nattrs = \"25.1.0\"");
        Result result = PoetryLockEngine.regenerate(edited, original, resource("i-upgrade/poetry.lock.before"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.PM_REJECTS);
        assertThat(result.getFailure().getDetail()).contains("out of date");
        assertThat(http.requests).isEmpty();
    }

    @Test
    void newlyAddedDependencyTheIndexLacksIsRejected() {
        // With the original supplied, adding attrs is the change, so the index is asked for it. This one lacks it.
        String original = resource("a-minimal/pyproject.toml");
        String edited = original.replace("six = \"1.16.0\"", "six = \"1.16.0\"\nattrs = \"25.1.0\"");
        Result result = PoetryLockEngine.regenerate(edited, original, resource("a-minimal/poetry.lock"), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.PACKAGE_NOT_FOUND);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.PM_REJECTS);
    }

    private static final String PRERELEASE_LOCK = """
      # This file is automatically @generated by Poetry 2.4.1 and should not be changed by hand.

      [[package]]
      name = "conventions"
      version = "0.52b1"
      description = "Conventions"
      optional = false
      python-versions = ">=3.8"
      groups = ["main"]
      files = [
          {file = "conventions-0.52b1-py3-none-any.whl", hash = "sha256:a"},
      ]

      [metadata]
      lock-version = "2.1"
      python-versions = "^3.10"
      content-hash = "0"
      """;

    private static String prereleases(String constraint) {
        return "[tool.poetry]\nname = \"app\"\nversion = \"1.0\"\n\n[tool.poetry.dependencies]\npython = \"^3.10\"\nconventions = \"" + constraint + "\"\n";
    }

    private static String lockOf(String pyproject, String lock) {
        return lock.replaceFirst("content-hash = \"[^\"]+\"", "content-hash = \"" +
                PoetryContentHash.hash((Toml.Document) new TomlParser().parse(pyproject).findFirst().orElseThrow()) + "\"");
    }

    private void stubConventions(String requiresOfTheNewest) {
        StringBuilder files = new StringBuilder();
        for (String version : new String[]{"0.52b1", "0.55b0", "0.55b1", "0.56b0"}) {
            String url = "https://files.example/conventions-" + version + "-py3-none-any.whl";
            files.append(files.length() == 0 ? "" : ",").append("""
              {"filename": "conventions-%s-py3-none-any.whl", "url": "%s", "hashes": {"sha256": "a"}, "requires-python": ">=3.8", "core-metadata": true}
              """.formatted(version, url));
            http.route(url + ".metadata", "Metadata-Version: 2.1\nName: conventions\nVersion: " + version + "\nSummary: Conventions\n" +
                                          ("0.55b1".equals(version) ? requiresOfTheNewest : ""));
        }
        http.route("https://pypi.org/simple/conventions/", "{\"name\": \"conventions\", \"files\": [" + files + "]}");
    }

    @ParameterizedTest
    @ValueSource(strings = {"^", "~"})
    void lockFollowsARangeOfPrereleases(String operator) {
        stubConventions("");
        String original = prereleases(operator + "0.52b1");
        String edited = prereleases(operator + "0.55b0");
        Result result = PoetryLockEngine.regenerate(edited, original, lockOf(original, PRERELEASE_LOCK), ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent()).isEqualTo(lockOf(edited, PRERELEASE_LOCK.replace("0.52b1", "0.55b1")));
    }

    @Test
    void prereleaseWithOtherRequirementsIsRefused() {
        stubConventions("Requires-Dist: api==1.34\n");
        String original = prereleases("^0.52b1");
        Result result = PoetryLockEngine.regenerate(prereleases("^0.55b0"), original, lockOf(original, PRERELEASE_LOCK), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("declares other dependencies");
    }

    @Test
    void editOfAConstraintThatIsNotReadIsRefused() {
        String original = prereleases("^0.52b1+local");
        Result result = PoetryLockEngine.regenerate(prereleases("^0.55b0+local"), original, lockOf(original, PRERELEASE_LOCK), ctx);
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("in a form the native engine does not read");
        assertThat(http.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"python = \"<3.10\"", "markers = \"python_version < '3.10' and sys_platform == 'linux'\""})
    void entryForNoneOfTheProjectsPythonsLocksNothing(String condition) {
        String original = resource("i-upgrade/pyproject.toml.before")
          .replace("six = \"1.16.0\"", "six = \"1.16.0\"\n\n[tool.poetry.group.dev.dependencies]\nsix = { version = \"1.15.0\", " + condition + " }");
        String edited = original.replace("1.15.0", "1.17.0");
        String lock = resource("i-upgrade/poetry.lock.before");
        Result result = PoetryLockEngine.regenerate(edited, original, lockOf(original, lock), ctx);
        assertThat(result.getErrorMessage()).isNull();
        assertThat(result.getLockFileContent()).isEqualTo(lockOf(edited, lock));
        assertThat(http.requests).isEmpty();

        // Poetry would now record the dev group too, as `markers = {dev = "<empty>"}`
        result = PoetryLockEngine.regenerate(original.replace("1.15.0", "1.16.0"), original, lockOf(original, lock), ctx);
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getDetail()).contains("none of the project's Pythons");

        String applies = original.replace("<3.10", "<3.11").replace("< '3.10'", "< '3.11'");
        assertThat(PoetryLockEngine.regenerate(applies.replace("1.15.0", "1.17.0"), applies, lockOf(applies, lock), ctx).isSuccess()).isFalse();
    }

    static final class RoutedHttp implements HttpSender {
        final Map<String, byte[]> routes = new LinkedHashMap<>();
        final List<String> requests = new ArrayList<>();

        void route(String url, String body) {
            routes.put(url, body.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public Response send(Request request) {
            String url = request.getUrl().toString();
            requests.add(url);
            byte[] body = routes.get(url);
            if (body == null) {
                return new Response(404, new ByteArrayInputStream(new byte[0]), () -> {
                });
            }
            return new Response(200, new ByteArrayInputStream(body), () -> {
            });
        }
    }
}
