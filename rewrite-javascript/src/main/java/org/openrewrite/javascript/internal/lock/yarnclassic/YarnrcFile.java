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
package org.openrewrite.javascript.internal.lock.yarnclassic;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.ConfigFile;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;

/**
 * A .yarnrc's settings, which Yarn classic reads as it reads its lock.
 */
public final class YarnrcFile implements ConfigFile {

    private static final String REJECTED = "\"";

    // null for a file yarn rejects
    private final @Nullable Map<String, @Nullable Object> settings;

    private YarnrcFile(@Nullable Map<String, @Nullable Object> settings) {
        this.settings = settings;
    }

    public static YarnrcFile parse(String text) {
        YarnrcFile file = new YarnrcFile(read(text));
        return file.settings != null && same(file.settings, read(file.print())) ? file : new YarnrcFile(null);
    }

    private static boolean same(Map<String, @Nullable Object> settings, @Nullable Map<String, @Nullable Object> printed) {
        return settings.equals(printed) &&
               new ArrayList<>(settings.keySet()).equals(new ArrayList<>(printed.keySet()));
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, @Nullable Object> read(String text) {
        try {
            return (Map<String, @Nullable Object>) LockfileParser.parseLockfile(text.replace("\r\n", "\n"), ".yarnrc")
                    .getObject();
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public String print() {
        if (settings == null) {
            return REJECTED;
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, @Nullable Object> setting : settings.entrySet()) {
            // one at a time, as the stringifier sorts them and yarn takes some of them as arguments in their order
            out.append(LockfileStringifier.stringify(Collections.singletonMap(setting.getKey(), setting.getValue()),
                    true, false, null)).append('\n');
        }
        return out.toString();
    }
}
