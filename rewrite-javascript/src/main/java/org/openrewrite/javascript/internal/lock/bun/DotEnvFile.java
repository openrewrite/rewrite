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
package org.openrewrite.javascript.internal.lock.bun;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.ConfigFile;

import java.util.List;

/**
 * A .env file's variables, each value as the file gives it, since a release expands and unescapes it its own way.
 */
public final class DotEnvFile implements ConfigFile {

    private static final BunRelease[] GRAMMARS = {BunRelease.PORTED, BunRelease.of("1.4.0")};

    // null where the releases of bun do not read the same variables of the file
    private final @Nullable List<String[]> variables;

    private DotEnvFile(@Nullable List<String[]> variables) {
        this.variables = variables;
    }

    public static DotEnvFile parse(String text) {
        DotEnvFile file = new DotEnvFile(DotEnv.variables(text, GRAMMARS[0]));
        String printed = file.print();
        for (BunRelease release : GRAMMARS) {
            if (printed == null || !DotEnv.unexpanded(printed, release).equals(DotEnv.unexpanded(text, release))) {
                return new DotEnvFile(null);
            }
        }
        return file;
    }

    @Override
    public @Nullable String print() {
        if (variables == null) {
            return null;
        }
        StringBuilder out = new StringBuilder();
        for (String[] variable : variables) {
            out.append(variable[0]).append('=').append(variable[1]).append('\n');
        }
        return out.toString();
    }
}
