/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.maven.internal.resolution;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.Value;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Structural diff of two {@link CanonicalResolution}s as an ordered list of
 * {@code (jsonPath, left, right)} entries.
 */
@Value
public class ResolutionDiff {
    private static final String MISSING = "<missing>";

    @Value
    public static class Entry {
        String path;
        String left;
        String right;
    }

    List<Entry> entries;

    public static ResolutionDiff between(CanonicalResolution left, CanonicalResolution right) {
        List<Entry> entries = new ArrayList<>();
        diff("$", left.getJson(), right.getJson(), entries);
        return new ResolutionDiff(entries);
    }

    private static void diff(String path, @Nullable JsonNode left, @Nullable JsonNode right, List<Entry> entries) {
        if (left == null || right == null) {
            if (left != right) {
                entries.add(new Entry(path, render(left), render(right)));
            }
            return;
        }
        if (left.isObject() && right.isObject()) {
            SortedSet<String> names = new TreeSet<>();
            left.fieldNames().forEachRemaining(names::add);
            right.fieldNames().forEachRemaining(names::add);
            for (String name : names) {
                diff(path + "." + name, left.get(name), right.get(name), entries);
            }
        } else if (left.isArray() && right.isArray()) {
            // dependencyManagement is a gact-keyed, gact-sorted collection on both sides; aligning by gact (rather than
            // by index) keeps a set difference from cascading into a positional shift across every later entry. For
            // equal sets this is identical to the index diff (same sorted order); it only differs when the sets differ.
            if (path.endsWith(".dependencyManagement")) {
                Map<String, JsonNode> leftByKey = keyed(left);
                Map<String, JsonNode> rightByKey = keyed(right);
                SortedSet<String> keys = new TreeSet<>();
                keys.addAll(leftByKey.keySet());
                keys.addAll(rightByKey.keySet());
                for (String key : keys) {
                    diff(path + "{" + key + "}", leftByKey.get(key), rightByKey.get(key), entries);
                }
            } else {
                int max = Math.max(left.size(), right.size());
                for (int i = 0; i < max; i++) {
                    diff(path + "[" + i + "]", left.get(i), right.get(i), entries);
                }
            }
        } else if (!left.equals(right)) {
            entries.add(new Entry(path, render(left), render(right)));
        }
    }

    private static String render(@Nullable JsonNode node) {
        return node == null ? MISSING : node.toString();
    }

    // Index dependencyManagement entries by their `gact` field (unique, since the mapper dedups by g:a:c:t).
    private static Map<String, JsonNode> keyed(JsonNode array) {
        Map<String, JsonNode> byKey = new LinkedHashMap<>();
        for (JsonNode element : array) {
            JsonNode gact = element.get("gact");
            byKey.putIfAbsent(gact == null ? "?" + byKey.size() : gact.asText(), element);
        }
        return byKey;
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public String render() {
        if (isEmpty()) {
            return "<no differences>";
        }
        StringBuilder s = new StringBuilder();
        for (Entry entry : entries) {
            s.append(entry.getPath()).append(": ").append(entry.getLeft()).append(" != ").append(entry.getRight()).append('\n');
        }
        return s.toString();
    }
}
