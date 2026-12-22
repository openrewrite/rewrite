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
package org.openrewrite.python.internal.pipfilelock;

import org.jspecify.annotations.Nullable;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlValue;

import java.util.*;

/**
 * The tables of a Pipfile that pipenv hashes, which are also all the lock engine reads: {@code [[source]]} as a list
 * under {@code source}, then {@code [requires]} and each package category by its table name. Keys are kept as written,
 * not split on dots, since a package name such as {@code "zope.interface"} is one key. Literals keep their parsed
 * values, so whoever reads one decides which types it accepts.
 */
public final class PipfileData {

    private static final Set<String> UNHASHED_TABLES = new HashSet<>(Arrays.asList("scripts", "pipfile", "pipenv"));

    private PipfileData() {
    }

    public static Map<String, Object> toMap(Toml.Document pipfile) {
        Map<String, Object> data = new LinkedHashMap<>();
        List<Object> sources = new ArrayList<>();
        for (TomlValue value : pipfile.getValues()) {
            if (!(value instanceof Toml.Table)) {
                continue;
            }
            Toml.Table table = (Toml.Table) value;
            Toml.Identifier name = table.getName();
            if (name == null || UNHASHED_TABLES.contains(name.getName())) {
                continue;
            }
            if ("source".equals(name.getName())) {
                sources.add(tableToMap(table));
            } else {
                data.put(name.getName(), tableToMap(table));
            }
        }
        if (!sources.isEmpty()) {
            data.put("source", sources);
        }
        return data;
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> sources(Map<String, Object> pipfile) {
        Object sources = pipfile.get("source");
        return sources instanceof List ? (List<Map<String, Object>>) sources : Collections.emptyList();
    }

    private static Map<String, Object> tableToMap(Toml.Table table) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Toml value : table.getValues()) {
            if (value instanceof Toml.KeyValue && ((Toml.KeyValue) value).getKey() instanceof Toml.Identifier) {
                Toml.KeyValue kv = (Toml.KeyValue) value;
                map.put(((Toml.Identifier) kv.getKey()).getName(), toJava(kv.getValue()));
            }
        }
        return map;
    }

    private static @Nullable Object toJava(Toml value) {
        if (value instanceof Toml.Literal) {
            return ((Toml.Literal) value).getValue();
        }
        if (value instanceof Toml.Table) {
            return tableToMap((Toml.Table) value);
        }
        if (value instanceof Toml.Array) {
            List<Object> list = new ArrayList<>();
            for (Toml element : ((Toml.Array) value).getValues()) {
                if (!(element instanceof Toml.Empty)) {
                    list.add(toJava(element));
                }
            }
            return list;
        }
        return null;
    }
}
