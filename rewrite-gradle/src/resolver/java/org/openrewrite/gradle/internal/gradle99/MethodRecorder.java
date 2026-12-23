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

import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which bundled Gradle methods run, for a bundle the build records with. Each method of such a bundle calls
 * {@link #entered} first. With the system property {@code rewrite.gradle.resolver.methodLog} set, the JVM writes them to
 * that path, followed by its process id, when it exits.
 */
public final class MethodRecorder {

    private static final Set<String> ENTERED = ConcurrentHashMap.newKeySet();

    static {
        String log = System.getProperty("rewrite.gradle.resolver.methodLog");
        if (log != null) {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> write(log)));
        }
    }

    private MethodRecorder() {
    }

    /**
     * @param method the class's internal name, then its method's name and descriptor.
     */
    public static void entered(String method) {
        // A lookup doesn't lock, as adding a method already there would
        if (!ENTERED.contains(method)) {
            ENTERED.add(method);
        }
    }

    private static void write(String log) {
        String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
        StringBuilder methods = new StringBuilder();
        for (String method : ENTERED) {
            methods.append(method).append('\n');
        }
        try (FileOutputStream out = new FileOutputStream(log + "-" + pid + ".methods")) {
            out.write(methods.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // Nothing records the methods then
        }
    }
}
