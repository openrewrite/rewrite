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
package org.openrewrite.javascript.internal.lock;

import org.jspecify.annotations.Nullable;

import java.util.Map;

/**
 * A lock as the values its package manager prints it from, and those values printed as one release prints them, so that
 * what a regeneration changed can be kept and made again without the lock's text.
 */
public interface LockPrinter {

    Map<String, @Nullable Object> read(String lock);

    String print(Map<String, @Nullable Object> lock);
}
