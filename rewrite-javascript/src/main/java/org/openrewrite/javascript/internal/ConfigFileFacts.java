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

import lombok.EqualsAndHashCode;
import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.JsYaml;
import org.openrewrite.javascript.internal.lock.PatchDigest;
import org.openrewrite.javascript.internal.lock.YamlDocument;
import org.openrewrite.yaml.tree.Yaml;

import java.nio.file.Path;
import java.util.Objects;

/**
 * The entries of a file a package manager reads besides manifests and locks (.npmrc, .yarnrc.yml,
 * pnpm-workspace.yaml), kept in place of its text: without the comments and blank lines its parser skips, and of a
 * patch only the digest pnpm records of it.
 */
@Getter
@EqualsAndHashCode(of = "digest")
final class ConfigFileFacts {

    /**
     * The entries as the package manager's parser reads them.
     */
    private final String entries;

    /**
     * A digest of the entries, so a change of a comment alone is none.
     */
    private final String digest;

    private ConfigFileFacts(String entries) {
        this.entries = entries;
        this.digest = NodeDependencyScan.digest(entries);
    }

    static ConfigFileFacts of(Path path, String text) {
        String name = String.valueOf(path.getFileName());
        if (name.endsWith(".patch")) {
            return new ConfigFileFacts(text);
        }
        if (name.endsWith(".yml") || name.endsWith(".yaml")) {
            return new ConfigFileFacts(yamlEntries(path, text));
        }
        // an ini parser reads each line on its own; the others' strings may span lines, so theirs keep every line
        return new ConfigFileFacts(".npmrc".equals(name) ? withoutSkippedLines(text, ";#", "") : text);
    }

    /**
     * These facts, of a patch, with only what pnpm and Bun read of it; Yarn Berry applies the patch itself.
     */
    ConfigFileFacts withoutPatchText() {
        return new ConfigFileFacts(PatchDigest.of(entries));
    }

    // only where the parser reads the same without the lines, and the edits of the document do not depend on them
    private static String yamlEntries(Path path, String text) {
        String entries = withoutSkippedLines(text, "#", " \t");
        if (entries.length() == text.length()) {
            return text;
        }
        try {
            if (!Objects.equals(JsYaml.load(text), JsYaml.load(entries))) {
                return text;
            }
            for (String layout : new String[]{text, entries}) {
                Object parsed = PackageJsonHelper.parseYaml(path, layout);
                if (!(parsed instanceof Yaml.Documents)) {
                    return text;
                }
                YamlDocument.parse((Yaml.Documents) parsed);
            }
            return entries;
        } catch (RuntimeException e) {
            return text;
        }
    }

    private static String withoutSkippedLines(String text, String comments, String indent) {
        // a lone carriage return ends a line too for some of the parsers
        if (text.replace("\r\n", "\n").indexOf('\r') >= 0) {
            return text;
        }
        StringBuilder entries = new StringBuilder(text.length());
        for (int at = 0; at < text.length(); ) {
            int newline = text.indexOf('\n', at);
            int end = newline < 0 ? text.length() : newline + 1;
            int first = at;
            while (first < end && indent.indexOf(text.charAt(first)) >= 0) {
                first++;
            }
            if (first < end && "\r\n".indexOf(text.charAt(first)) < 0 && comments.indexOf(text.charAt(first)) < 0) {
                entries.append(text, at, end);
            }
            at = end;
        }
        return entries.toString();
    }

    static @Nullable String entries(@Nullable ConfigFileFacts facts) {
        return facts == null ? null : facts.entries;
    }
}
