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
package org.openrewrite.javascript.internal.lock.npm;

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.LockPrinter;

import java.util.Map;
import java.util.Objects;

/**
 * A package-lock.json or npm-shrinkwrap.json in the indent and newlines npm keeps of it.
 */
@RequiredArgsConstructor
public final class NpmLockPrinter implements LockPrinter {
    private final String indent;
    private final String newline;

    /**
     * The printer of {@code written}, a lock npm wrote.
     */
    public static NpmLockPrinter of(String written) {
        int start = written.indexOf('{') + 1;
        int indent = start;
        while (indent < written.length() && "\r\n".indexOf(written.charAt(indent)) >= 0) {
            indent++;
        }
        int key = written.indexOf('"', indent);
        return new NpmLockPrinter(written.substring(indent, Math.max(indent, key)), written.substring(start, indent));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, @Nullable Object> read(String lock) {
        return (Map<String, @Nullable Object>) Objects.requireNonNull(JsonParseEvenBetterErrors.parse(lock).getValue());
    }

    @Override
    public String print(Map<String, @Nullable Object> lock) {
        return (Js.jsonStringify(lock, null, indent) + "\n").replace("\n", newline);
    }
}
