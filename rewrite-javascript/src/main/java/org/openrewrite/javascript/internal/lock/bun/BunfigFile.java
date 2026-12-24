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
import java.util.Map;
import java.util.Objects;

/**
 * A bunfig.toml's values.
 */
public final class BunfigFile implements ConfigFile {

    private static final String REJECTED = "=";
    private static final BunRelease[] GRAMMARS = {BunRelease.PORTED, BunRelease.of("1.4.0")};

    // null for a file every release rejects, or whose values depend on the release that reads it
    private final @Nullable Map<String, @Nullable Object> values;
    private final boolean dependsOnRelease;

    private BunfigFile(@Nullable Map<String, @Nullable Object> values, boolean dependsOnRelease) {
        this.values = values;
        this.dependsOnRelease = dependsOnRelease;
    }

    public static BunfigFile parse(String text) {
        BunfigFile file = new BunfigFile(read(text, GRAMMARS[0]), false);
        for (BunRelease release : GRAMMARS) {
            if (!Objects.equals(read(text, release), file.values) ||
                !Objects.equals(read(file.print(), release), file.values)) {
                return new BunfigFile(null, true);
            }
        }
        return file;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, @Nullable Object> read(String text, BunRelease release) {
        try {
            return (Map<String, @Nullable Object>) BunLockPrinter.value(Toml.parse(text, release));
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public @Nullable String print() {
        if (values == null) {
            return dependsOnRelease ? null : REJECTED;
        }
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, @Nullable Object> member : values.entrySet()) {
            member(out, member);
            out.append('\n');
        }
        return out.toString();
    }

    private static void member(StringBuilder out, Map.Entry<?, ?> member) {
        Strings.appendJsonString(out, (String) member.getKey(), true);
        out.append(" = ");
        value(out, member.getValue());
    }

    private static void value(StringBuilder out, @Nullable Object value) {
        String before = "";
        if (value instanceof Map) {
            out.append('{');
            for (Map.Entry<?, ?> member : ((Map<?, ?>) value).entrySet()) {
                out.append(before);
                member(out, member);
                before = ", ";
            }
            out.append('}');
        } else if (value instanceof List) {
            out.append('[');
            for (Object item : (List<?>) value) {
                out.append(before);
                value(out, item);
                before = ", ";
            }
            out.append(']');
        } else if (value instanceof String) {
            Strings.appendJsonString(out, (String) value, true);
        } else if (value instanceof Double && (Double) value == Math.rint((Double) value)) {
            out.append(((Double) value).longValue());
        } else {
            out.append(value);
        }
    }
}
