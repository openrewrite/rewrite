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
package org.openrewrite.javascript.internal.lock.berry;

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.LockPrinter;

import java.util.Map;

/**
 * A Yarn Berry lock in the line endings Yarn keeps of it.
 */
@RequiredArgsConstructor
public final class YarnBerryLockPrinter implements LockPrinter {
    private final String eol;

    @Override
    public Map<String, @Nullable Object> read(String lock) {
        return Syml.parseSyml(lock);
    }

    @Override
    public String print(Map<String, @Nullable Object> lock) {
        String text = Project.LOCK_HEADER + Syml.stringifySyml(lock);
        return "\n".equals(eol) ? text : text.replace("\n", eol);
    }
}
