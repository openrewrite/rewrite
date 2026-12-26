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
package org.openrewrite.javascript.internal.lock;

import lombok.Value;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * An .npmrc's sections and settings, in order. The package managers and their releases each read a value their own way,
 * so it is kept as the file gives it.
 */
public final class IniFile implements ConfigFile {
    private final List<Entry> entries = new ArrayList<>();

    private IniFile() {
    }

    public static IniFile parse(String text) {
        IniFile file = new IniFile();
        for (String line : text.split("\r?\n", -1)) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.charAt(0) == ';' || trimmed.charAt(0) == '#') {
                continue;
            }
            int equals = line.indexOf('=');
            file.entries.add(equals < 0 ? new Entry(line, null) :
                    new Entry(line.substring(0, equals), line.substring(equals + 1)));
        }
        return file;
    }

    @Override
    public String print() {
        StringBuilder out = new StringBuilder();
        for (Entry entry : entries) {
            out.append(entry.name);
            if (entry.value != null) {
                out.append('=').append(entry.value);
            }
            out.append('\n');
        }
        return out.toString();
    }

    @Value
    private static class Entry {
        // a section's with its brackets
        String name;
        @Nullable String value;
    }
}
