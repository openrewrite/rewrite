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
import java.nio.charset.StandardCharsets;

/**
 * What a bundled Gradle method that never ran in the bundle's checks and tests does instead: it throws. With the system
 * property {@code rewrite.gradle.resolver.stubLog} set, it also adds its name to that file, so the next recording keeps it.
 */
public final class StubbedMethod {

    private StubbedMethod() {
    }

    /**
     * @param method the class's internal name, then its method's name and descriptor.
     */
    public static RuntimeException called(String method) {
        String log = System.getProperty("rewrite.gradle.resolver.stubLog");
        if (log != null) {
            synchronized (StubbedMethod.class) {
                try (FileOutputStream out = new FileOutputStream(log, true)) {
                    out.write((method + "\n").getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The call still fails
                }
            }
        }
        return new IllegalStateException(method.substring(0, method.indexOf(' ')).replace('/', '.') + "." +
                                         method.substring(method.indexOf(' ') + 1, method.indexOf('(')) +
                                         " is not in rewrite's bundle of Gradle's resolver");
    }
}
