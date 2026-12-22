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
package org.openrewrite.python.internal.uvlock;

import org.jspecify.annotations.Nullable;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlValue;

import java.util.*;

/**
 * The parts of a pyproject.toml the uv engine reads, as written: {@code [project]}'s name, version, requires-python and
 * dependency declarations, {@code [dependency-groups]}, all of {@code [tool.uv]}, and {@code [build-system]}, whose
 * presence decides whether the root is a package. uv rewrites the root's metadata from every declaration whenever the
 * lock changes, so the declarations are kept whole rather than as a delta against the lock.
 */
public final class UvLockInputs {

    private static final Set<String> PROJECT_KEYS = new HashSet<>(Arrays.asList(
            "name", "version", "requires-python", "dependencies", "optional-dependencies"));

    private UvLockInputs() {
    }

    public static Toml.Document projection(Toml.Document pyproject) {
        List<TomlValue> kept = new ArrayList<>();
        for (TomlValue value : pyproject.getValues()) {
            if (value instanceof Toml.Table) {
                Toml.Table table = projection((Toml.Table) value);
                if (table != null) {
                    kept.add(table);
                }
            } else if (value instanceof Toml.KeyValue && read(Collections.emptyList(), (Toml.KeyValue) value)) {
                kept.add(value);
            }
        }
        return pyproject.withValues(kept);
    }

    private static Toml.@Nullable Table projection(Toml.Table table) {
        String name = UvLockToml.tableName(table);
        if (name == null) {
            return null;
        }
        List<String> path = UvLockToml.keyPath(name);
        if (read(path)) {
            return table;
        }
        if (!isPrefixOfRead(path)) {
            return null;
        }
        List<Toml> kept = new ArrayList<>();
        for (Toml value : table.getValues()) {
            if (value instanceof Toml.KeyValue && read(path, (Toml.KeyValue) value)) {
                kept.add(value);
            }
        }
        // the engine tells a [project] without a name apart from no [project] at all
        return kept.isEmpty() && !"project".equals(path.get(0)) ? null : table.withValues(kept);
    }

    private static boolean read(List<String> tablePath, Toml.KeyValue kv) {
        if (!(kv.getKey() instanceof Toml.Identifier)) {
            return false;
        }
        List<String> path = new ArrayList<>(tablePath);
        path.addAll(UvLockToml.keyPath(((Toml.Identifier) kv.getKey()).getName()));
        return read(path) || isPrefixOfRead(path);
    }

    /**
     * Whether everything at this path is read.
     */
    private static boolean read(List<String> path) {
        if (path.isEmpty()) {
            return false;
        }
        switch (path.get(0)) {
            case "dependency-groups":
            case "build-system":
                return true;
            case "project":
                return path.size() >= 2 && PROJECT_KEYS.contains(path.get(1));
            case "tool":
                return path.size() >= 2 && "uv".equals(path.get(1));
            default:
                return false;
        }
    }

    /**
     * Whether this path holds something read, as {@code [project]} holds its name and {@code [tool]} holds uv's table.
     */
    private static boolean isPrefixOfRead(List<String> path) {
        return path.size() == 1 && ("project".equals(path.get(0)) || "tool".equals(path.get(0)));
    }
}
