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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.ManifestValue;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlValue;

import java.util.*;

/**
 * The tables of a Pipfile that pipenv hashes into {@code _meta.hash}, which are also all the lock engine reads.
 * Package keys are kept as written, not split on dots, since a name such as {@code "zope.interface"} is one key.
 */
@Value
public class PipfileProjection {

    private static final Set<String> UNHASHED_TABLES = new HashSet<>(Arrays.asList("scripts", "pipfile", "pipenv"));

    /**
     * Each {@code [[source]]}, as written.
     */
    List<ManifestValue.Table> sources;

    /**
     * {@code [requires]}, or null when the Pipfile has none.
     */
    @Nullable
    Map<String, ManifestValue> requires;

    /**
     * Each package category by its table name ({@code packages}, {@code dev-packages} or a custom one), in the order
     * written, each package by its key as written.
     */
    Map<String, Map<String, ManifestValue>> categories;

    public static PipfileProjection of(Toml.Document pipfile) {
        List<ManifestValue.Table> sources = new ArrayList<>();
        Map<String, ManifestValue> requires = null;
        Map<String, Map<String, ManifestValue>> categories = new LinkedHashMap<>();
        for (TomlValue value : pipfile.getValues()) {
            if (!(value instanceof Toml.Table)) {
                continue;
            }
            Toml.Table table = (Toml.Table) value;
            Toml.Identifier name = table.getName();
            if (name == null || UNHASHED_TABLES.contains(name.getName())) {
                continue;
            }
            ManifestValue.Table body = (ManifestValue.Table) ManifestValue.of(tableToJava(table));
            switch (name.getName()) {
                case "source":
                    sources.add(body);
                    break;
                case "requires":
                    requires = body.getEntries();
                    break;
                default:
                    categories.put(name.getName(), body.getEntries());
            }
        }
        return new PipfileProjection(Collections.unmodifiableList(sources), requires,
                Collections.unmodifiableMap(categories));
    }

    private static Map<String, Object> tableToJava(Toml.Table table) {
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
            return tableToJava((Toml.Table) value);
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
