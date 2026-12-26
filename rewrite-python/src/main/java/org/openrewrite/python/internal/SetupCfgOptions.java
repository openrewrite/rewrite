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

import lombok.Value;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The options of a setup.cfg, read line by line the way setuptools' {@code configparser} reads them, with
 * where each option's value sits so that it can be edited in place.
 * <p>
 * A value starts after its key's {@code =} or {@code :} and continues over the lines below it that are
 * indented deeper than the key. Blank lines and comment lines neither end a value nor belong to it.
 * An option line may itself be indented. Keys of {@code [options]} are read with dashes as underscores,
 * as setuptools reads them.
 */
public final class SetupCfgOptions {

    private static final Pattern SECTION = Pattern.compile("^\\[(.+)]$");
    private static final Pattern OPTION = Pattern.compile("^(.*?)\\s*[=:](.*)$");

    private SetupCfgOptions() {
    }

    @Value
    public static class Option {
        String section;

        /**
         * The key as setuptools reads it: in {@code [options]}, with dashes as underscores.
         */
        String key;

        /**
         * The line of the key, an index into the file's lines split on {@code \n}.
         */
        int line;

        /**
         * Where the value starts on the key's line, just after the {@code =} or {@code :}.
         */
        int valueStart;

        /**
         * The lines the value continues on, without blank and comment lines.
         */
        List<Integer> continuationLines;

        public boolean isMultiLine() {
            return !continuationLines.isEmpty();
        }
    }

    /**
     * The lines of {@code text}, split on {@code \n}, each without a trailing {@code \r}.
     */
    public static String[] lines(String text) {
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].endsWith("\r")) {
                lines[i] = lines[i].substring(0, lines[i].length() - 1);
            }
        }
        return lines;
    }

    public static List<Option> read(String text) {
        String[] lines = lines(text);
        List<Option> options = new ArrayList<>();
        String section = null;
        String key = null;
        int keyLine = -1;
        int keyIndent = -1;
        int valueStart = -1;
        List<Integer> continuation = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(";")) {
                continue;
            }
            int indent = indent(line);
            if (key != null && indent > keyIndent) {
                continuation.add(i);
                continue;
            }
            if (key != null) {
                options.add(new Option(section, key, keyLine, valueStart, continuation));
                key = null;
                continuation = new ArrayList<>();
            }
            Matcher sectionHeader = SECTION.matcher(trimmed);
            if (sectionHeader.matches()) {
                section = sectionHeader.group(1).trim();
                continue;
            }
            Matcher option = OPTION.matcher(trimmed);
            if (section == null || !option.matches() || option.group(1).isEmpty()) {
                continue;
            }
            key = option.group(1);
            if ("options".equals(section)) {
                key = key.replace('-', '_');
            }
            keyLine = i;
            keyIndent = indent;
            valueStart = indent + option.start(2);
        }
        if (key != null) {
            options.add(new Option(section, key, keyLine, valueStart, continuation));
        }
        return options;
    }

    /**
     * The value of {@code option} as configparser gives it: its trimmed lines joined by {@code \n}, the
     * first of them empty when the value starts on the line below its key.
     */
    public static String value(String[] lines, Option option) {
        StringBuilder value = new StringBuilder(lines[option.getLine()].substring(option.getValueStart()).trim());
        for (int line : option.getContinuationLines()) {
            value.append('\n').append(lines[line].trim());
        }
        return value.toString();
    }

    private static int indent(String line) {
        int indent = 0;
        while (indent < line.length() && Character.isWhitespace(line.charAt(indent))) {
            indent++;
        }
        return indent;
    }
}
