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
package org.openrewrite.python.internal.index;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlValue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The index settings of one uv configuration scope: {@code [tool.uv]} of a pyproject.toml, or the top level of a
 * uv.toml. Relative locations stay as written; discovery resolves them against the file's directory.
 */
@Value
public class UvIndexSettings {

    public static final UvIndexSettings NONE = new UvIndexSettings(
            Collections.emptyList(), null, Collections.emptyList(), Collections.emptyList());

    /**
     * Each {@code [[index]]}, in the order written.
     */
    List<Index> indexes;

    @Nullable
    String indexUrl;

    List<String> extraIndexUrls;

    List<String> findLinks;

    @Value
    public static class Index {
        @Nullable
        String name;

        String url;

        boolean defaultIndex;
        boolean explicit;
        boolean flat;
    }

    /**
     * @param scope {@code tool.uv} for a pyproject.toml, empty for a uv.toml
     */
    public static UvIndexSettings of(Toml.Document doc, String scope) {
        String indexTable = scope.isEmpty() ? "index" : scope + ".index";
        Reader reader = new Reader();
        for (TomlValue value : doc.getValues()) {
            if (value instanceof Toml.Table) {
                Toml.Table table = (Toml.Table) value;
                String name = table.getName() != null ? table.getName().getName() : null;
                if (indexTable.equals(name)) {
                    reader.index(table);
                } else if (scope.equals(name)) {
                    reader.scopedKeys(table.getValues());
                }
            } else if (scope.isEmpty() && value instanceof Toml.KeyValue) {
                reader.scopedKeys(Collections.singletonList(value));
            }
        }
        return new UvIndexSettings(Collections.unmodifiableList(reader.indexes), reader.indexUrl,
                Collections.unmodifiableList(reader.extras), Collections.unmodifiableList(reader.findLinks));
    }

    private static class Reader {
        final List<Index> indexes = new ArrayList<>();
        final List<String> extras = new ArrayList<>();
        final List<String> findLinks = new ArrayList<>();
        @Nullable
        String indexUrl;

        void scopedKeys(List<? extends Toml> values) {
            for (Toml value : values) {
                if (!(value instanceof Toml.KeyValue)) {
                    continue;
                }
                Toml.KeyValue kv = (Toml.KeyValue) value;
                String key = keyName(kv);
                if ("index".equals(key) && kv.getValue() instanceof Toml.Array) {
                    for (Toml element : ((Toml.Array) kv.getValue()).getValues()) {
                        if (element instanceof Toml.Table) {
                            index((Toml.Table) element);
                        }
                    }
                } else if ("index-url".equals(key)) {
                    String url = literalString(kv.getValue());
                    if (url != null && indexUrl == null) {
                        indexUrl = url;
                    }
                } else if ("extra-index-url".equals(key) && kv.getValue() instanceof Toml.Array) {
                    extras.addAll(stringList((Toml.Array) kv.getValue()));
                } else if ("find-links".equals(key) && kv.getValue() instanceof Toml.Array) {
                    findLinks.addAll(stringList((Toml.Array) kv.getValue()));
                }
            }
        }

        void index(Toml.Table table) {
            String url = literalString(table, "url");
            if (url != null) {
                indexes.add(new Index(literalString(table, "name"), url,
                        Boolean.TRUE.equals(literalBoolean(table, "default")),
                        Boolean.TRUE.equals(literalBoolean(table, "explicit")),
                        "flat".equalsIgnoreCase(literalString(table, "format"))));
            }
        }
    }

    private static @Nullable String keyName(Toml.KeyValue kv) {
        if (kv.getKey() instanceof Toml.Identifier) {
            String s = ((Toml.Identifier) kv.getKey()).getName();
            if (s.length() >= 2 && (s.charAt(0) == '"' || s.charAt(0) == '\'') && s.charAt(s.length() - 1) == s.charAt(0)) {
                return s.substring(1, s.length() - 1);
            }
            return s;
        }
        return null;
    }

    private static @Nullable String literalString(Toml.Table table, String key) {
        for (Toml value : table.getValues()) {
            if (value instanceof Toml.KeyValue && key.equals(keyName((Toml.KeyValue) value))) {
                return literalString(((Toml.KeyValue) value).getValue());
            }
        }
        return null;
    }

    private static @Nullable String literalString(Toml value) {
        if (value instanceof Toml.Literal && ((Toml.Literal) value).getValue() instanceof String) {
            return (String) ((Toml.Literal) value).getValue();
        }
        return null;
    }

    private static @Nullable Boolean literalBoolean(Toml.Table table, String key) {
        for (Toml value : table.getValues()) {
            if (value instanceof Toml.KeyValue) {
                Toml.KeyValue kv = (Toml.KeyValue) value;
                if (key.equals(keyName(kv)) && kv.getValue() instanceof Toml.Literal &&
                    ((Toml.Literal) kv.getValue()).getValue() instanceof Boolean) {
                    return (Boolean) ((Toml.Literal) kv.getValue()).getValue();
                }
            }
        }
        return null;
    }

    private static List<String> stringList(Toml.Array array) {
        List<String> strings = new ArrayList<>();
        for (Toml element : array.getValues()) {
            String s = literalString(element);
            if (s != null) {
                strings.add(s);
            }
        }
        return strings;
    }
}
