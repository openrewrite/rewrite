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

import java.util.Collections;
import java.util.Map;

/**
 * What Gradle's own classes read in place of the host's environment variables and {@code org.gradle.*} or
 * {@code gradle.*} system properties, which belong to the machine running the recipe, not to the build.
 */
public final class HostEnvironment {

    private HostEnvironment() {
    }

    public static String getenv(String name) {
        return null;
    }

    public static Map<String, String> getenv() {
        return Collections.emptyMap();
    }

    public static String getProperty(String key) {
        return gradle(key) ? null : System.getProperty(key);
    }

    public static String getProperty(String key, String def) {
        return gradle(key) ? def : System.getProperty(key, def);
    }

    public static boolean getBoolean(String key) {
        return !gradle(key) && Boolean.getBoolean(key);
    }

    public static Integer getInteger(String key) {
        return gradle(key) ? null : Integer.getInteger(key);
    }

    public static Integer getInteger(String key, int def) {
        return gradle(key) ? Integer.valueOf(def) : Integer.getInteger(key, def);
    }

    public static Integer getInteger(String key, Integer def) {
        return gradle(key) ? def : Integer.getInteger(key, def);
    }

    public static Long getLong(String key) {
        return gradle(key) ? null : Long.getLong(key);
    }

    public static Long getLong(String key, long def) {
        return gradle(key) ? Long.valueOf(def) : Long.getLong(key, def);
    }

    public static Long getLong(String key, Long def) {
        return gradle(key) ? def : Long.getLong(key, def);
    }

    private static boolean gradle(String key) {
        return key.startsWith("org.gradle.") || key.startsWith("gradle.");
    }
}
