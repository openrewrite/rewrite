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
package org.openrewrite.javascript.internal.lock.pnpm;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.ConfigFile;
import org.openrewrite.javascript.internal.lock.StripBom;

/**
 * A package.json5's values.
 */
public final class Json5Manifest implements ConfigFile {

    private static final String REJECTED = "{";

    private final @Nullable Object values;
    private final boolean rejected;

    private Json5Manifest(@Nullable Object values, boolean rejected) {
        this.values = values;
        this.rejected = rejected;
    }

    public static Json5Manifest parse(String text) {
        try {
            return new Json5Manifest(Json5.parse(StripBom.stripBom(text)), false);
        } catch (Json5.SyntaxError e) {
            return new Json5Manifest(null, true);
        }
    }

    @Override
    public String print() {
        return rejected ? REJECTED : Js.jsonStringify(values);
    }
}
