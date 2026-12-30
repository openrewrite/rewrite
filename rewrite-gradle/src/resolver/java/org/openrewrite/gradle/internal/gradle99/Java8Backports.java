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
package org.openrewrite.gradle.internal.gradle99;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Java 8 versions of the newer JDK methods that the bundled Gradle classes call. The build's downgrader points the
 * calls here.
 */
public final class Java8Backports {

    private Java8Backports() {
    }

    /**
     * {@code Stream.toList()}, which returns a list that can't be changed and may hold nulls.
     */
    public static <T> List<T> toList(Stream<T> stream) {
        return Collections.unmodifiableList(new ArrayList<>(stream.collect(Collectors.toList())));
    }

    public static String recordToString(Object record, String components) {
        StringBuilder s = new StringBuilder(record.getClass().getSimpleName()).append('[');
        String[] names = names(components);
        for (int i = 0; i < names.length; i++) {
            s.append(i == 0 ? "" : ", ").append(names[i]).append('=').append(component(record, names[i]));
        }
        return s.append(']').toString();
    }

    public static int recordHashCode(Object record, String components) {
        int hash = 0;
        for (String name : names(components)) {
            hash = 31 * hash + Objects.hashCode(component(record, name));
        }
        return hash;
    }

    public static boolean recordEquals(Object record, Object other, String components) {
        if (record == other) {
            return true;
        }
        if (other == null || other.getClass() != record.getClass()) {
            return false;
        }
        for (String name : names(components)) {
            if (!Objects.deepEquals(component(record, name), component(other, name))) {
                return false;
            }
        }
        return true;
    }

    private static String[] names(String components) {
        return components.isEmpty() ? new String[0] : components.split(";");
    }

    private static Object component(Object record, String name) {
        try {
            Field field = record.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(record);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Record " + record.getClass().getName() + " has no component " + name +
                                            " among " + Arrays.toString(record.getClass().getDeclaredFields()), e);
        }
    }
}
