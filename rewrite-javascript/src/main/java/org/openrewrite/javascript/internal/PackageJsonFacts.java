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
import org.jspecify.annotations.Nullable;
import org.openrewrite.SourceFile;
import org.openrewrite.json.tree.Json;
import org.openrewrite.json.tree.JsonRightPadded;
import org.openrewrite.javascript.internal.lock.EcmaScript;

import java.util.*;

/**
 * What the lock ports and the recipes' decisions read of a package.json: the members they read, as {@code JSON.parse}
 * gives them, and the layout npm writes the lock with. No text of the file is kept; {@link #toJson()} writes these
 * values out again for a port to parse.
 */
// compared for every regeneration's inputs, so the hash is kept
@EqualsAndHashCode(cacheStrategy = EqualsAndHashCode.CacheStrategy.LAZY)
final class PackageJsonFacts {

    private static final Set<String> READ = new HashSet<>(Arrays.asList("name", "version", "private", "flat",
            "workspaces", "dependencies", "devDependencies", "optionalDependencies", "peerDependencies",
            "dependenciesMeta", "peerDependenciesMeta", "acceptDependencies", "bundleDependencies",
            "bundledDependencies", "overrides", "resolutions", "pnpm", "packageExtensions", "patchedDependencies",
            "trustedDependencies", "catalog", "catalogs", "engines", "devEngines", "os", "cpu", "libc", "bin", "license",
            "licence", "licenses", "funding", "deprecated", "packageManager", "languageName", "prebuiltVariants",
            "hasInstallScript"));

    // of these members, only the named ones are read
    private static final Map<String, Set<String>> READ_WITHIN = new HashMap<>();

    static {
        READ_WITHIN.put("scripts", new HashSet<>(Arrays.asList("preinstall", "install", "postinstall", "preprepare",
                "prepare", "postprepare")));
        READ_WITHIN.put("directories", Collections.singleton("bin"));
        READ_WITHIN.put("publishConfig", new HashSet<>(Arrays.asList("directory", "linkDirectory")));
    }

    /**
     * The read members of an object, else the whole value {@code JSON.parse} gives; null when it does not parse.
     */
    private final @Nullable Object value;

    /**
     * Why {@code JSON.parse} rejects the file; null when it parses.
     */
    private final @Nullable String rejected;

    // the newlines and indent after the opening brace, which npm detects the lock's layout from, and what ends the file
    private final String newline;
    private final String indent;
    private final String end;
    private final boolean bom;

    // asked for by every regeneration that reads the manifest
    @EqualsAndHashCode.Exclude
    private transient @Nullable String digest;

    private PackageJsonFacts(@Nullable Object value, @Nullable String rejected, String newline, String indent,
                             String end, boolean bom) {
        this.value = value;
        this.rejected = rejected;
        this.newline = newline;
        this.indent = indent;
        this.end = end;
        this.bom = bom;
    }

    static PackageJsonFacts of(SourceFile packageJson) {
        String printed = PackageJsonHelper.printed(packageJson);
        boolean bom = !printed.isEmpty() && printed.charAt(0) == '\uFEFF';
        String newline = "";
        String indent = "";
        String end = "";
        if (packageJson instanceof Json.Document) {
            Json.Document doc = (Json.Document) packageJson;
            end = doc.getEof().getWhitespace();
            if (doc.getValue() instanceof Json.JsonObject) {
                String opening = opening((Json.JsonObject) doc.getValue());
                int i = 0;
                while (i < opening.length() && (opening.charAt(i) == '\n' || opening.charAt(i) == '\r' &&
                                                                              i + 1 < opening.length() &&
                                                                              opening.charAt(i + 1) == '\n')) {
                    i += opening.charAt(i) == '\r' ? 2 : 1;
                }
                newline = opening.substring(0, i);
                int j = i;
                while (j < opening.length() && (opening.charAt(j) == ' ' || opening.charAt(j) == '\t')) {
                    j++;
                }
                indent = opening.substring(i, j);
            }
        }
        try {
            Object parsed = EcmaScript.jsonParse(bom ? printed.substring(1) : printed);
            return new PackageJsonFacts(read(parsed), null, newline, indent, end, bom);
        } catch (EcmaScript.JsonSyntaxError e) {
            return new PackageJsonFacts(null, String.valueOf(e.getMessage()), newline, indent, end, bom);
        }
    }

    // the whitespace between the opening brace and what follows it
    private static String opening(Json.JsonObject root) {
        List<JsonRightPadded<Json>> members = root.getPadding().getMembers();
        if (members.isEmpty()) {
            return "";
        }
        Json first = members.get(0).getElement();
        return first instanceof Json.Empty ? members.get(0).getAfter().getWhitespace() :
                first.getPrefix().getWhitespace();
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object read(@Nullable Object parsed) {
        if (!(parsed instanceof Map)) {
            return parsed;
        }
        Map<String, Object> read = new LinkedHashMap<>();
        for (Map.Entry<String, Object> member : ((Map<String, Object>) parsed).entrySet()) {
            String key = member.getKey();
            Set<String> within = READ_WITHIN.get(key);
            if (READ.contains(key) || key.startsWith("_")) {
                read.put(key, member.getValue());
            } else if (within != null && member.getValue() instanceof Map) {
                Map<String, Object> kept = new LinkedHashMap<>();
                for (Map.Entry<String, Object> inner : ((Map<String, Object>) member.getValue()).entrySet()) {
                    if (within.contains(inner.getKey())) {
                        kept.put(inner.getKey(), inner.getValue());
                    }
                }
                if (!kept.isEmpty()) {
                    read.put(key, kept);
                }
            }
        }
        return read;
    }

    /**
     * The facts of {@code edited}, a document an edit made of {@link #toJson()}, in this file's layout.
     */
    PackageJsonFacts with(SourceFile edited) {
        PackageJsonFacts read = of(edited);
        return new PackageJsonFacts(read.value, read.rejected, newline, indent, end, bom);
    }

    /**
     * Why {@code JSON.parse} rejects the file; null when it parses.
     */
    @Nullable String getRejected() {
        return rejected;
    }

    /**
     * A digest of {@link #toJson()}.
     */
    String digest() {
        String d = digest;
        if (d == null) {
            digest = d = NodeDependencyScan.digest(toJson());
        }
        return d;
    }

    /**
     * The facts as JSON a port parses to the same values, laid out as npm detects the file's layout. A file
     * {@code JSON.parse} rejects is written as JSON it rejects too.
     */
    String toJson() {
        StringBuilder json = new StringBuilder();
        if (bom) {
            json.append('\uFEFF');
        }
        if (rejected != null) {
            return json.append('{').append(end).toString();
        }
        write(value, 0, json);
        return json.append(end).toString();
    }

    @SuppressWarnings("unchecked")
    private void write(@Nullable Object v, int depth, StringBuilder json) {
        if (v == null) {
            json.append("null");
        } else if (v instanceof String) {
            EcmaScript.quote((String) v, json);
        } else if (v instanceof Boolean) {
            json.append(v);
        } else if (v instanceof Number) {
            json.append(EcmaScript.numberToString(((Number) v).doubleValue()));
        } else if (v instanceof Map) {
            Map<String, Object> map = (Map<String, Object>) v;
            if (map.isEmpty()) {
                json.append('{');
                if (depth == 0) {
                    json.append(newline).append(indent);
                }
                json.append('}');
                return;
            }
            json.append('{');
            boolean first = true;
            for (Map.Entry<String, Object> member : map.entrySet()) {
                json.append(first ? "" : ",");
                separate(depth + 1, depth == 0 && first, json);
                EcmaScript.quote(member.getKey(), json);
                json.append(newline.isEmpty() ? ":" : ": ");
                write(member.getValue(), depth + 1, json);
                first = false;
            }
            separate(depth, false, json);
            json.append('}');
        } else if (v instanceof List) {
            List<Object> list = (List<Object>) v;
            if (list.isEmpty()) {
                json.append("[]");
                return;
            }
            json.append('[');
            boolean first = true;
            for (Object element : list) {
                json.append(first ? "" : ",");
                separate(depth + 1, false, json);
                write(element, depth + 1, json);
                first = false;
            }
            separate(depth, false, json);
            json.append(']');
        } else {
            EcmaScript.quote(String.valueOf(v), json);
        }
    }

    // a line break and the indent of depth: the file's own run of newlines after its opening brace, one elsewhere
    private void separate(int depth, boolean opening, StringBuilder json) {
        if (newline.isEmpty()) {
            return;
        }
        json.append(opening ? newline : newline.startsWith("\r\n") ? "\r\n" : "\n");
        for (int i = 0; i < depth; i++) {
            json.append(indent);
        }
    }
}
