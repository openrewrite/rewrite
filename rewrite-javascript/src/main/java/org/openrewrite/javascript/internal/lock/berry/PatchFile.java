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
package org.openrewrite.javascript.internal.lock.berry;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.ConfigFile;
import org.openrewrite.javascript.internal.lock.PatchDigest;

import java.util.List;
import java.util.Map;

/**
 * A patch as the effects Yarn Berry hashes and applies, below the digest pnpm and Bun read of it.
 */
public final class PatchFile implements ConfigFile {
    private final String digest;
    // null for a patch yarn rejects
    private final @Nullable List<Map<String, Object>> effects;

    private PatchFile(String digest, @Nullable List<Map<String, Object>> effects) {
        this.digest = digest;
        this.effects = effects;
    }

    public static PatchFile parse(String text) {
        PatchFile file = new PatchFile(PatchDigest.of(text), read(text));
        return file.effects != null && file.effects.equals(read(file.print())) ? file :
                new PatchFile(file.digest, null);
    }

    private static @Nullable List<Map<String, Object>> read(String text) {
        try {
            return PatchParse.parsePatchFile(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public String print() {
        if (effects == null) {
            return digest;
        }
        StringBuilder out = new StringBuilder(digest).append('\n');
        for (Map<String, Object> effect : effects) {
            effect(out, effect);
        }
        return out.toString();
    }

    @SuppressWarnings("unchecked")
    private static void effect(StringBuilder out, Map<String, Object> effect) {
        String type = (String) effect.get("type");
        boolean rename = "rename".equals(type);
        Object from = effect.get(rename ? "fromPath" : "path");
        Object to = effect.get(rename ? "toPath" : "path");
        out.append("diff --git a/").append(from).append(" b/").append(to).append('\n');
        line(out, "semver exclusivity ", effect.get("semverExclusivity"));
        switch (type) {
            case "rename":
                line(out, "rename from ", from);
                line(out, "rename to ", to);
                break;
            case "mode change":
                line(out, "old mode ", mode(effect.get("oldMode")));
                line(out, "new mode ", mode(effect.get("newMode")));
                break;
            case "patch":
                if (effect.get("beforeHash") != null) {
                    line(out, "index ", effect.get("beforeHash") + ".." + effect.get("afterHash"));
                }
                line(out, "--- a/", from);
                line(out, "+++ b/", to);
                for (Map<String, Object> hunk : (List<Map<String, Object>>) effect.get("hunks")) {
                    hunk(out, hunk);
                }
                break;
            default:
                line(out, "file deletion".equals(type) ? "deleted file mode " : "new file mode ",
                        mode(effect.get("mode")));
                if (effect.get("hash") != null) {
                    line(out, "index ", effect.get("hash") + ".." + effect.get("hash"));
                }
                if (effect.get("hunk") != null) {
                    hunk(out, (Map<String, Object>) effect.get("hunk"));
                }
        }
    }

    private static void line(StringBuilder out, String name, @Nullable Object value) {
        if (value != null) {
            out.append(name).append(value).append('\n');
        }
    }

    private static String mode(Object mode) {
        return "100" + Integer.toOctalString((Integer) mode);
    }

    @SuppressWarnings("unchecked")
    private static void hunk(StringBuilder out, Map<String, Object> hunk) {
        Map<String, Map<String, Double>> header = (Map<String, Map<String, Double>>) hunk.get("header");
        out.append("@@ -");
        range(out, header.get("original"));
        out.append(" +");
        range(out, header.get("patched"));
        out.append(" @@\n");
        for (Map<String, Object> part : (List<Map<String, Object>>) hunk.get("parts")) {
            char type = PatchParse.CONTEXT.equals(part.get("type")) ? ' ' :
                    PatchParse.INSERTION.equals(part.get("type")) ? '+' : '-';
            for (String text : (List<String>) part.get("lines")) {
                out.append(type).append(text).append('\n');
            }
            if ((Boolean) part.get("noNewlineAtEndOfFile")) {
                out.append("\\ No newline at end of file\n");
            }
        }
    }

    private static void range(StringBuilder out, Map<String, Double> range) {
        out.append(range.get("start").longValue()).append(',').append(range.get("length").longValue());
    }
}
