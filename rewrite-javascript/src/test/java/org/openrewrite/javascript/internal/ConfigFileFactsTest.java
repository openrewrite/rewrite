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
import org.openrewrite.javascript.internal.lock.PatchDigest;

import java.nio.file.Path;
import java.nio.file.Paths;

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
                """);

        assertThat(facts.getEntries()).isEqualTo("""
                packages:
                  - 'packages/*' # all of them
                  - docs
                """);
        assertThat(facts).isEqualTo(ConfigFileFacts.of(WORKSPACE, facts.getEntries()));
        assertThat(ConfigFileFacts.of(NPMRC, "; a\n# b\n\nregistry=https://npm.example.com/\n").getEntries())
                .isEqualTo("registry=https://npm.example.com/\n");
    }

    @Test
    void aLineOfABlockScalarIsKept() {
        String text = "note: |\n  # not a comment\n\n  text\n";
        assertThat(ConfigFileFacts.of(WORKSPACE, text).getEntries()).isEqualTo(text);
    }

    @Test
    void anEntryChangesTheDigest() {
        assertThat(ConfigFileFacts.of(NPMRC, "a=1\n")).isNotEqualTo(ConfigFileFacts.of(NPMRC, "a=2\n"));
    }

    @Test
    void aPatchKeepsWhatPnpmRecordsOfIt() {
        String patch = "diff --git a/index.js b/index.js\r\n+added\r\n";
        String kept = ConfigFileFacts.of(Paths.get("patches/a.patch"), patch).withoutPatchText().getEntries();

        assertThat(kept).doesNotContain("added");
        assertThat(PatchDigest.hex(kept)).isEqualTo(PatchDigest.hex(patch)).isEqualTo(PatchDigest.hex(
                patch.replace("\r\n", "\n")));
        assertThat(PatchDigest.of(kept)).isEqualTo(kept);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "\"a\nb\nc\n\" | \"a\nB\nc\n\"",
            "\"a\nb\nc\n\" | \"b\nc\nd\"",
            "\"a\nb\"      | \"a\nb\n\"",
            "\"a\"         | \"\"",
            "\"\"          | \"a\n\"",
            "\"a\n\"       | \"a\n\"",
            "\"é\r\nb\r\n\" | \"é\r\nc\r\nb\r\n\""
    })
    void aDeltaAppliesToTheLockItWasMadeFrom(String before, String after) {
        assertThat(LockDelta.between(before, after).applyTo(before)).isEqualTo(after);
    }
}
