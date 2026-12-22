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
package org.openrewrite.python.internal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * What Poetry 2.5.3 and PDM 2.30.0 change in the lock of {@code /lockedits/<tool>/before.toml} for an edit, relocking
 * with locked versions kept. The locks' file hashes are left out, as no edit here depends on them.
 */
class LockEditsMatchPackageManagerTest {

    enum Tool {
        POETRY(LockFileRegeneration.POETRY, "main"), PDM(LockFileRegeneration.PDM, "default");

        final LockFileRegeneration engine;
        final String main;

        Tool(LockFileRegeneration engine, String main) {
            this.engine = engine;
            this.main = main;
        }

        String before(String file) {
            String name = "/lockedits/" + name().toLowerCase(Locale.ROOT) + "/before." + file;
            try (InputStream is = LockEditsMatchPackageManagerTest.class.getResourceAsStream(name)) {
                return new String(is.readAllBytes(), UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    final Map<String, String> responses = new HashMap<>();
    ExecutionContext ctx;

    @BeforeEach
    void setUp() {
        ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        HttpSenderExecutionContextView.view(ctx).setHttpSender(request -> {
            String body = responses.get(request.getUrl().toString());
            return new HttpSender.Response(body == null ? 404 : 200,
              new ByteArrayInputStream((body == null ? "" : body).getBytes(UTF_8)), () -> {
            });
        });
        PythonExecutionContextView.view(ctx).setPackageIndexes(List.of(
          new PythonPackageIndex("pypi", "https://pypi.org/simple", true, null, null, false)));
    }

    private Result edit(Tool tool, String from, String to) {
        String before = tool.before("toml");
        assertThat(before).contains(from);
        return tool.engine.regenerate(before.replace(from, to), before, tool.before("lock"), ctx);
    }

    /**
     * The entries an edit dropped, added or changed, each with the lines it now has that it did not have before.
     */
    private static List<String> changes(Tool tool, Result result) {
        assertThat(result.getErrorMessage()).isNull();
        Map<String, List<String>> before = entries(tool.before("lock"));
        Map<String, List<String>> after = entries(result.getLockFileContent());
        List<String> changes = new ArrayList<>();
        Set<String> names = new TreeSet<>(before.keySet());
        names.addAll(after.keySet());
        for (String name : names) {
            if (!after.containsKey(name)) {
                changes.add("- " + name);
            } else if (!before.containsKey(name)) {
                changes.add("+ " + name);
            } else if (!before.get(name).equals(after.get(name))) {
                List<String> lines = new ArrayList<>(after.get(name));
                lines.removeAll(before.get(name));
                boolean unmarked = before.get(name).stream().anyMatch(line -> line.startsWith("marker")) &&
                                   after.get(name).stream().noneMatch(line -> line.startsWith("marker"));
                changes.add(name + ": " + String.join("; ", lines) + (unmarked ? "no marker" : ""));
            }
        }
        return changes;
    }

    private static Map<String, List<String>> entries(String lock) {
        Map<String, List<String>> entries = new LinkedHashMap<>();
        for (String entry : lock.split("\\[\\[package]]\n")) {
            if (entry.startsWith("name = ")) {
                entries.put(entry.substring(8, entry.indexOf('"', 8)), entry.split("\n\\[metadata]")[0].lines().toList());
            }
        }
        return entries;
    }

    @ParameterizedTest
    @EnumSource
    void removalDropsWhatNothingElseNeeds(Tool tool) {
        assertThat(changes(tool, edit(tool, "    \"black==24.10.0\",\n", ""))).contains(
          "- black", "- mypy-extensions", "- pathspec", "- platformdirs",
          "click: groups = [\"" + tool.main + "\"]",
          "packaging: groups = [\"dev\"]",
          "tomli: groups = [\"dev\"]",
          "typing-extensions: groups = [\"dev\"]");
    }

    @ParameterizedTest
    @EnumSource
    void removalRewritesTheMarkersOfEachGroupLeft(Tool tool) {
        assertThat(changes(tool, edit(tool, "    \"click==8.1.7\",\n", ""))).containsExactly(
          "click: groups = [\"lint\"]",
          tool == Tool.POETRY ?
            "colorama: groups = [\"dev\", \"lint\"]; markers = {dev = \"sys_platform == \\\"win32\\\"\", lint = \"platform_system == \\\"Windows\\\"\"}" :
            // pdm also swaps the marker's two alternatives, which means the same
            "colorama: groups = [\"dev\", \"lint\"]");
    }

    @ParameterizedTest
    @EnumSource
    void declaringAPackageLockedUnderAMarkerLiftsTheMarker(Tool tool) {
        assertThat(changes(tool, edit(tool, "    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"colorama>=0.4\",\n")))
          .containsExactly(tool == Tool.POETRY ?
            "colorama: markers = {dev = \"sys_platform == \\\"win32\\\"\", lint = \"platform_system == \\\"Windows\\\"\"}" :
            "colorama: no marker");
    }

    @ParameterizedTest
    @EnumSource
    void movingADeclarationMovesItsGroup(Tool tool) {
        String before = tool.before("toml");
        String after = before.replace("    \"toml==0.10.2\",\n", "")
          .replace("    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"toml==0.10.2\",\n");
        assertThat(changes(tool, tool.engine.regenerate(after, before, tool.before("lock"), ctx)))
          .containsExactly("toml: groups = [\"" + tool.main + "\"]");
    }

    @Test
    void removalThatMayMergeVersionsPoetryLockedApartIsRefused() {
        String before = Tool.POETRY.before("toml");
        String after = before.replace("    \"black==24.10.0\",\n", "");
        String lock = Tool.POETRY.before("lock");
        String toml = lock.substring(lock.indexOf("[[package]]\nname = \"toml\""), lock.indexOf("[[package]]\nname = \"tomli\""));
        String forked = lock.replace(toml, toml + toml.replace("0.10.2", "0.10.1"));
        String split = forked.replace("pathspec = \">=0.9.0\"", """
          pathspec = [
              {version = ">=0.9.0", markers = "python_version < \\"3.11\\""},
              {version = ">=0.10.0", markers = "python_version >= \\"3.11\\""},
          ]""");
        assertThat(Tool.POETRY.engine.regenerate(after, before, forked, ctx).getErrorMessage()).isNull();
        assertRefused(Tool.POETRY.engine.regenerate(after, before, split, ctx), "black", "lock toml at one version");
    }

    @Test
    void deletedGroupIsNoLongerLockedByPdm() {
        String lint = "lint = [\n    \"black==24.10.0\",\n]\n";
        assertThat(edit(Tool.PDM, lint, "").getLockFileContent()).contains("\ngroups = [\"default\", \"dev\"]\nstrategy");
        assertThat(edit(Tool.PDM, lint, "lint = []\n").getLockFileContent())
          .contains("\ngroups = [\"default\", \"dev\", \"lint\"]\nstrategy");
    }

    @Test
    void packageIsNotAddedToAGroupPdmDoesNotLock() {
        index("six", "1.16.0", "");
        assertRefused(edit(Tool.PDM, "lint = [\n", "docs = [\n    \"six==1.16.0\",\n]\nlint = [\n"),
          "six", "a group pdm.lock does not lock");
    }

    @ParameterizedTest
    @EnumSource
    void leafPackageIsAdded(Tool tool) {
        index("six", "1.16.0", "");
        Result result = edit(tool, "    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"six==1.16.0\",\n");
        assertThat(changes(tool, result)).containsExactly("+ six");
        String lock = result.getLockFileContent();
        assertThat(entries(lock).get("six")).contains("version = \"1.16.0\"", "groups = [\"" + tool.main + "\"]");
        assertThat(lock.indexOf("name = \"six\""))
          .isBetween(lock.indexOf("name = \"requests\""), lock.indexOf("name = \"toml\""));
    }

    @ParameterizedTest
    @EnumSource
    void packageWithDependenciesOfItsOwnIsNotAdded(Tool tool) {
        index("rich", "13.0.0", "Requires-Dist: pygments>=2.13\n");
        assertRefused(edit(tool, "    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"rich==13.0.0\",\n"),
          "rich", "dependencies of its own");
    }

    @ParameterizedTest
    @EnumSource
    void packageWithDependenciesOnlyInExtrasIsAdded(Tool tool) {
        index("tenacity", "9.0.0", """
          Requires-Dist: reno; extra == "doc"
          Requires-Dist: Sphinx; extra == "doc"
          Requires-Dist: typeguard; (python_version < '3.11') and extra == 'test'
          Requires-Dist: tornado <7,>=4.5; extra == "test"
          Requires-Dist: coverage[toml]!=7.0; extra == "test"
          Provides-Extra: doc
          Provides-Extra: test
          Provides-Extra: unused""");
        Result result = edit(tool, "    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"tenacity==9.0.0\",\n");
        assertThat(changes(tool, result)).containsExactly("+ tenacity");
        List<String> entry = entries(result.getLockFileContent()).get("tenacity");
        if (tool == Tool.POETRY) {
            assertThat(entry).containsSubsequence("[package.extras]",
              "doc = [\"Sphinx\", \"reno\"]",
              "test = [\"coverage[toml] (!=7.0)\", \"tornado (>=4.5,<7)\", \"typeguard ; python_version < \\\"3.11\\\"\"]");
        } else {
            assertThat(entry).noneMatch(line -> line.contains("extra") || line.startsWith("dependencies"));
        }
    }

    @ParameterizedTest
    @EnumSource
    void packageAskedForWithAnExtraIsNotAdded(Tool tool) {
        index("tenacity", "9.0.0", "Requires-Dist: reno; extra == \"doc\"\nProvides-Extra: doc\n");
        assertRefused(edit(tool, "    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"tenacity[doc]==9.0.0\",\n"),
          "tenacity[doc]", "not in the existing lock");
    }

    @ParameterizedTest
    @ValueSource(strings = {"reno~=4.1", "reno>=4,!=4.1.*", "reno==4.*", "reno @ https://files.example/reno.whl", "reno>=4.0rc1"})
    void extraThatPoetryMayRewordIsRefused(String requirement) {
        index("tenacity", "9.0.0", "Requires-Dist: " + requirement + " ; extra == \"doc\"\n");
        assertRefused(edit(Tool.POETRY, "    \"click==8.1.7\",\n", "    \"click==8.1.7\",\n    \"tenacity==9.0.0\",\n"),
          "tenacity", "in other words");
    }

    @ParameterizedTest
    @EnumSource
    void versionWithTheSameRequirementsIsUpgraded(Tool tool) {
        index("requests",
          "2.31.0", "Requires-Dist: idna (<4,>=2.5)\nRequires-Dist: PySocks (!=1.5.7,>=1.5.6) ; extra == 'socks'\nProvides-Extra: socks\n",
          "2.32.3", "Requires-Dist: idna<4,>=2.5\nRequires-Dist: PySocks!=1.5.7,>=1.5.6; extra == \"socks\"\nProvides-Extra: socks\n");
        Result result = edit(tool, "requests==2.31.0", "requests==2.32.3");
        assertThat(changes(tool, result)).singleElement().asString().contains("version = \"2.32.3\"");
        assertThat(entries(result.getLockFileContent()).get("requests")).anyMatch(line -> line.contains("charset-normalizer"));
    }

    @ParameterizedTest
    @EnumSource
    void versionWithOtherRequirementsIsRefused(Tool tool) {
        index("requests", "2.31.0", "Requires-Dist: idna<4,>=2.5\n", "2.32.3", "Requires-Dist: idna<5,>=2.5\n");
        assertRefused(edit(tool, "requests==2.31.0", "requests==2.32.3"), "requests", "declares other dependencies");
    }

    @ParameterizedTest
    @EnumSource
    void versionThatALockedPackageRejectsIsRefused(Tool tool) {
        // black requires click>=8.0.0
        index("click", "8.1.7", "", "7.1.2", "");
        assertRefused(edit(tool, "click==8.1.7", "click==7.1.2"), "click", "The locked black requires click");
    }

    private static void assertRefused(Result result, String packageName, String detail) {
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getFailure().getKind()).isEqualTo(Kind.CANNOT_KNOW);
        assertThat(result.getFailure().getReason()).isEqualTo(Reason.RESOLUTION_REQUIRED);
        assertThat(result.getFailure().getPackageName()).isEqualTo(packageName);
        assertThat(result.getFailure().getDetail()).contains(detail);
    }

    /**
     * @param releases each version with the dependency headers of its metadata
     */
    private void index(String name, String... releases) {
        List<String> files = new ArrayList<>();
        for (int i = 0; i < releases.length; i += 2) {
            String wheel = name + "-" + releases[i] + "-py3-none-any.whl";
            files.add("""
              {"filename": "%s", "url": "https://files.example/%s", "hashes": {"sha256": "%064d"}, "requires-python": ">=3.7", "core-metadata": true, "yanked": false}
              """.formatted(wheel, wheel, i));
            responses.put("https://files.example/" + wheel + ".metadata",
              "Metadata-Version: 2.1\nName: " + name + "\nVersion: " + releases[i] + "\nSummary: A package\n" + releases[i + 1] + "\n");
        }
        responses.put("https://pypi.org/simple/" + name + "/",
          "{\"meta\": {\"api-version\": \"1.0\"}, \"name\": \"" + name + "\", \"files\": [" + String.join(",", files) + "]}");
    }
}
