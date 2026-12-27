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
package org.openrewrite.javascript.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.javascript.internal.lock.JsYaml;
import org.openrewrite.javascript.internal.lock.PatchDigest;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;

import static org.assertj.core.api.Assertions.assertThat;

class ConfigFileFactsTest {

    private static final Path WORKSPACE = Paths.get("pnpm-workspace.yaml");
    private static final Path NPMRC = Paths.get(".npmrc");

    @Test
    void commentsAndBlankLinesAreNoFacts() {
        ConfigFileFacts facts = ConfigFileFacts.of(WORKSPACE, """
                # the packages
                packages:
                  - 'packages/*' # all of them

                  # one more
                  - docs
                catalog: {react: ^18.0.0} # shared
                """);

        assertThat(facts.print()).isEqualTo("""
                packages:
                  - 'packages/*'
                  - docs
                catalog: {react: ^18.0.0}
                """);
        assertThat(facts).isEqualTo(ConfigFileFacts.of(WORKSPACE, facts.print()));
        assertThat(ConfigFileFacts.of(NPMRC, "; a\n# b\n\nregistry=https://npm.example.com/\n").print())
                .isEqualTo("registry=https://npm.example.com/\n");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "note: |\n  # not a comment\n\n  text\nnext: 1\n",
            "note: |+\n  text\n\n",
            "note: >-\n  folded\n  text\n",
            "a: \"x # y\"\nb: 'it''s'\nc: plain # comment\n",
            "a: &a\n  b: 1\nc: *a\nd: !!str 1\n",
            "a: two\n  lines\nb: [1,\n  2, # two\n  3]\n",
            "- a: 1\n  b: 2\n-\n  c: 3\n- - d\n  - e\n",
            "---\na: 1\n",
            "a:\r\n  b: 1\r\n",
            "a:\nb: 1",
            "a: 1 # last",
            "? a\n: b\n"
    })
    void yamlIsReadTheSameOfItsFacts(String text) {
        String printed = ConfigFileFacts.of(WORKSPACE, text).print();
        assertThat(JsYaml.load(printed)).isEqualTo(JsYaml.load(text));
        assertThat(ConfigFileFacts.of(WORKSPACE, printed).print()).isEqualTo(printed);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            ".yarnrc | '# c\nregistry \"https://r.example.com\"\nyarn-offline-mirror false\n\"--install.x\" true\n' | registry",
            "bunfig.toml | '# c\n[install]\nregistry = \"https://r.example.com\"\nproduction = true\n[install.scopes]\n\"@a\" = { url = \"u\", token = \"$T\" }\n' | @a",
            ".env | '# c\nexport A=\"x\ny\" # c\nB=b # c\nC: $A\n' | B=b",
            "package.json5 | '// c\n{name: \"a\", /* c */ version: \"1\",}' | version"
    })
    void eachFormatIsKeptWithoutItsComments(String file, String text, String kept) {
        Path path = Paths.get(file);
        String unescaped = text.replace("\\n", "\n");
        String printed = ConfigFileFacts.of(path, unescaped).print();
        assertThat(printed).contains(kept).doesNotContain("# c").doesNotContain("// c");
        assertThat(ConfigFileFacts.of(path, printed).print()).isEqualTo(printed);
    }

    @ParameterizedTest
    @CsvSource({"pnpm-workspace.yaml,'a: [', {", "bunfig.toml,'a = [', =", ".yarnrc,'a \"b', '\"'", "package.json5,'{a', {"})
    void aFileItsPackageManagerRejectsStaysRejected(String file, String text, String rejected) {
        assertThat(ConfigFileFacts.of(Paths.get(file), text).print()).isEqualTo(rejected);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "nodeLinker: node-modules\nenableTelemetry: false\nnodeLinker: pnp\n",
            "catalog:\n  a: 1.10\n  a: 2 # c\n",
            "a: 010\nb: ~\nc: yes\n",
            "# c\n",
            ""
    })
    void aYarnrcIsReadAsYarnReadsIt(String text) {
        Path yarnrc = Paths.get(".yarnrc.yml");
        String printed = ConfigFileFacts.of(yarnrc, text).print();

        assertThat(printed).doesNotContain("# c");
        for (JsYaml.Release release : new JsYaml.Release[]{JsYaml.Release.V3_14_1, JsYaml.Release.ZKOCHAN_0_0_11}) {
            JsYaml.Options yarn = new JsYaml.Options(release, true, LinkedHashMap::new);
            assertThat(JsYaml.safeLoadFailsafe(printed, yarn)).isEqualTo(JsYaml.safeLoadFailsafe(text, yarn));
        }
        assertThat(ConfigFileFacts.of(yarnrc, "a: [").print()).isEqualTo("{");
    }

    // bun 1.4 rejects both
    @ParameterizedTest
    @ValueSource(strings = {
            "[install.scopes]\n@acme = \"https://r.example.com\"\n",
            "[install]\nexact = true\n[install]\nfrozenLockfile = false\n"
    })
    void aBunfigThatBunReleasesReadDifferentlyIsUnknown(String text) {
        assertThat(ConfigFileFacts.of(Paths.get("bunfig.toml"), text).print()).isNull();
    }

    @Test
    void anEntryChangesTheDigest() {
        assertThat(ConfigFileFacts.of(NPMRC, "a=1\n")).isNotEqualTo(ConfigFileFacts.of(NPMRC, "a=2\n"));
    }

    @Test
    void aPatchKeepsWhatEachPackageManagerReadsOfIt() {
        String patch = "a note\ndiff --git a/index.js b/index.js\nindex 123..456 100644\n--- a/index.js\n+++ b/index.js\n" +
                       "@@ -1,2 +1,2 @@ function\n kept\n-removed\n+added\n\\ No newline at end of file\n";
        ConfigFileFacts facts = ConfigFileFacts.of(Paths.get("patches/a.patch"), patch);
        String digest = facts.withoutPatchEffects().print();

        assertThat(facts.print()).contains("+added").doesNotContain("a note");
        assertThat(digest).doesNotContain("added");
        assertThat(PatchDigest.hex(patch)).isEqualTo(PatchDigest.hex(patch.replace("\n", "\r\n")))
                .isEqualTo(PatchDigest.hex(facts.print())).isEqualTo(PatchDigest.hex(digest));
        assertThat(PatchDigest.of(digest)).isEqualTo(digest);
    }
}
