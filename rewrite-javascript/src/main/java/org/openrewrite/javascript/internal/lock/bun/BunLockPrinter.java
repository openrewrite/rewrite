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
import org.openrewrite.javascript.internal.lock.LockPrinter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A bun.lock as bun lays it out: a member a line, but each entry of {@code packages} and {@code packageExtensions} on
 * one line.
 */
public final class BunLockPrinter implements LockPrinter {

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, @Nullable Object> read(String lock) {
        return (Map<String, @Nullable Object>) value(Json.parse(lock));
    }

    static @Nullable Object value(Json.Expr expr) {
        switch (expr.kind) {
            case OBJECT: {
                Map<String, @Nullable Object> members = new LinkedHashMap<>();
                for (Json.Property property : expr.properties()) {
                    members.put(property.key.asString(), value(property.value));
                }
                return members;
            }
            case ARRAY: {
                List<@Nullable Object> items = new ArrayList<>();
                for (Json.Expr item : expr.items()) {
                    items.add(value(item));
                }
                return items;
            }
            case STRING:
                return expr.asString();
            case NUMBER:
                return expr.asNumber();
            case BOOLEAN:
                return expr.asBool();
            default:
                return null;
        }
    }

    @Override
    @SuppressWarnings("unchecked")
    public String print(Map<String, @Nullable Object> lock) {
        StringBuilder out = new StringBuilder("{\n");
        for (Map.Entry<String, @Nullable Object> member : lock.entrySet()) {
            indent(out, 1);
            key(out, member.getKey());
            boolean packages = "packages".equals(member.getKey());
            if (member.getValue() instanceof Map && (packages || "packageExtensions".equals(member.getKey()))) {
                entries(out, (Map<String, @Nullable Object>) member.getValue(), packages ? ",\n\n" : ",\n");
            } else {
                lines(out, member.getValue(), 1);
            }
            out.append(packages ? "\n" : ",\n");
        }
        return out.append("}\n").toString();
    }

    private static void entries(StringBuilder out, Map<String, @Nullable Object> entries, String between) {
        out.append('{');
        String before = "\n";
        for (Map.Entry<String, @Nullable Object> entry : entries.entrySet()) {
            out.append(before);
            indent(out, 2);
            key(out, entry.getKey());
            line(out, entry.getValue());
            before = between;
        }
        if (!entries.isEmpty()) {
            out.append(",\n");
            indent(out, 1);
        }
        out.append('}');
    }

    private static void lines(StringBuilder out, @Nullable Object value, int depth) {
        boolean object = value instanceof Map;
        if (!object && !(value instanceof List) || (object ? ((Map<?, ?>) value).isEmpty() : ((List<?>) value).isEmpty())) {
            line(out, value);
            return;
        }
        out.append(object ? "{\n" : "[\n");
        for (Object member : object ? ((Map<?, ?>) value).entrySet() : (List<?>) value) {
            indent(out, depth + 1);
            if (object) {
                key(out, (String) ((Map.Entry<?, ?>) member).getKey());
                lines(out, ((Map.Entry<?, ?>) member).getValue(), depth + 1);
            } else {
                line(out, member);
            }
            out.append(",\n");
        }
        indent(out, depth);
        out.append(object ? '}' : ']');
    }

    private static void line(StringBuilder out, @Nullable Object value) {
        if (value instanceof String) {
            Strings.appendJsonString(out, (String) value, true);
        } else if (value instanceof Number) {
            out.append(((Number) value).longValue());
        } else if (value instanceof Map) {
            String before = "{ ";
            for (Map.Entry<?, ?> member : ((Map<?, ?>) value).entrySet()) {
                out.append(before);
                key(out, (String) member.getKey());
                if (member.getValue() instanceof List && ("os".equals(member.getKey()) || "cpu".equals(member.getKey()))) {
                    out.append("[ ");
                    for (Object item : (List<?>) member.getValue()) {
                        line(out, item);
                        out.append(", ");
                    }
                    out.append(']');
                } else {
                    line(out, member.getValue());
                }
                before = ", ";
            }
            out.append(((Map<?, ?>) value).isEmpty() ? "{}" : " }");
        } else if (value instanceof List) {
            String before = "[";
            for (Object item : (List<?>) value) {
                out.append(before);
                line(out, item);
                before = ", ";
            }
            out.append(((List<?>) value).isEmpty() ? "[]" : "]");
        } else {
            out.append(value);
        }
    }

    private static void key(StringBuilder out, String key) {
        Strings.appendJsonString(out, key, true);
        out.append(": ");
    }

    private static void indent(StringBuilder out, int depth) {
        for (int i = 0; i < depth; i++) {
            out.append("  ");
        }
    }
}
