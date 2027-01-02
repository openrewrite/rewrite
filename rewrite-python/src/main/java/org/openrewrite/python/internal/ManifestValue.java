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
package org.openrewrite.python.internal;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * A manifest value as written: a literal, an array or a table. Lock projections keep declarations in this form
 * because the content hashes cover each value's type and order exactly.
 */
public abstract class ManifestValue {

    private ManifestValue() {
    }

    /**
     * @param value a value as {@link PyprojectData#toNestedMap} reads it
     */
    @SuppressWarnings("unchecked")
    public static ManifestValue of(@Nullable Object value) {
        if (value instanceof List) {
            List<ManifestValue> values = new ArrayList<>();
            for (Object element : (List<Object>) value) {
                values.add(of(element));
            }
            return new Array(Collections.unmodifiableList(values));
        }
        if (value instanceof Map) {
            Map<String, ManifestValue> entries = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) value).entrySet()) {
                entries.put(e.getKey(), of(e.getValue()));
            }
            return new Table(Collections.unmodifiableMap(entries));
        }
        return new Literal(value);
    }

    /**
     * Back to the plain values a content hash serializes.
     */
    public abstract @Nullable Object toJava();

    public @Nullable String asString() {
        return null;
    }

    public static List<ManifestValue> array(@Nullable Object value, String where) {
        ManifestValue v = of(value);
        if (!(v instanceof Array)) {
            throw new IllegalArgumentException(where + " is not an array");
        }
        return ((Array) v).getValues();
    }

    public static Map<String, ManifestValue> table(@Nullable Object value, String where) {
        ManifestValue v = of(value);
        if (!(v instanceof Table)) {
            throw new IllegalArgumentException(where + " is not a table");
        }
        return ((Table) v).getEntries();
    }

    public static Map<String, List<ManifestValue>> tableOfArrays(@Nullable Object value, String where) {
        Map<String, List<ManifestValue>> arrays = new LinkedHashMap<>();
        for (Map.Entry<String, ManifestValue> e : table(value, where).entrySet()) {
            arrays.put(e.getKey(), array(e.getValue().toJava(), where + "." + e.getKey()));
        }
        return Collections.unmodifiableMap(arrays);
    }

    public static String string(@Nullable Object value, String where) {
        if (!(value instanceof String)) {
            throw new IllegalArgumentException(where + " is not a string");
        }
        return (String) value;
    }

    public static @Nullable List<Object> toJava(@Nullable List<ManifestValue> values) {
        if (values == null) {
            return null;
        }
        List<Object> list = new ArrayList<>(values.size());
        for (ManifestValue value : values) {
            list.add(value.toJava());
        }
        return list;
    }

    public static @Nullable Map<String, Object> toJava(@Nullable Map<String, ? extends ManifestValue> entries) {
        if (entries == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (Map.Entry<String, ? extends ManifestValue> e : entries.entrySet()) {
            map.put(e.getKey(), e.getValue().toJava());
        }
        return map;
    }

    public static @Nullable Map<String, Object> arraysToJava(@Nullable Map<String, List<ManifestValue>> arrays) {
        if (arrays == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (Map.Entry<String, List<ManifestValue>> e : arrays.entrySet()) {
            map.put(e.getKey(), toJava(e.getValue()));
        }
        return map;
    }

    /**
     * A string, boolean, integer, float or date, as parsed.
     */
    @Value
    @EqualsAndHashCode(callSuper = false)
    public static class Literal extends ManifestValue {
        @Nullable
        Object value;

        @Override
        public @Nullable Object toJava() {
            return value;
        }

        @Override
        public @Nullable String asString() {
            return value instanceof String ? (String) value : null;
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    public static class Array extends ManifestValue {
        List<ManifestValue> values;

        @Override
        public Object toJava() {
            return toJava(values);
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    public static class Table extends ManifestValue {
        Map<String, ManifestValue> entries;

        @Override
        public Object toJava() {
            return toJava(entries);
        }

        public @Nullable ManifestValue get(String key) {
            return entries.get(key);
        }
    }
}
