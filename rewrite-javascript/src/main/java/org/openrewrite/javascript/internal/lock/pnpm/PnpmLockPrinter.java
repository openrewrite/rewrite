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
import org.openrewrite.javascript.internal.lock.JsYaml;
import org.openrewrite.javascript.internal.lock.JsYamlDumper;
import org.openrewrite.javascript.internal.lock.LockPrinter;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * A pnpm-lock.yaml as one of pnpm's dumpers writes it, behind the env document it starts with.
 */
public final class PnpmLockPrinter implements LockPrinter {

    private static final String ENV_DOCUMENT = "---";

    private static final List<LockPrinter> V9 = Arrays.asList(
            new PnpmLockPrinter(lock -> JsYamlDumper.lockfileYamlDump(lock, () -> false)),
            new PnpmLockPrinter(lock -> JsYamlDumper.lockfileYamlDump(lock, () -> true)));

    private static final List<LockPrinter> V6 = Arrays.asList(
            v6(JsYamlDumper.Release.V0_0_6, 1000), v6(JsYamlDumper.Release.V0_0_7, 1000),
            v6(JsYamlDumper.Release.V0_0_6, -1), v6(JsYamlDumper.Release.V0_0_7, -1));

    private final Function<Object, String> dump;

    private PnpmLockPrinter(Function<Object, String> dump) {
        this.dump = dump;
    }

    /**
     * The printers of the releases that write locks of {@code written}'s version.
     */
    public static List<LockPrinter> of(String written) {
        return LockfileReader.extractMainDocument(written).startsWith("lockfileVersion: '9") ? V9 : V6;
    }

    private static LockPrinter v6(JsYamlDumper.Release release, int lineWidth) {
        return new PnpmLockPrinter(lock -> JsYamlDumper.dump(lock, true, release, lineWidth));
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, @Nullable Object> read(String lock) {
        Map<String, @Nullable Object> documents = new LinkedHashMap<>((Map<String, @Nullable Object>)
                Objects.requireNonNull(JsYaml.load(LockfileReader.extractMainDocument(lock))));
        String env = LockfileReader.readFirstYamlDocument(lock);
        if (env != null) {
            documents.put(ENV_DOCUMENT, env);
        }
        return documents;
    }

    @Override
    public String print(Map<String, @Nullable Object> lock) {
        Map<String, @Nullable Object> main = new LinkedHashMap<>(lock);
        Object env = main.remove(ENV_DOCUMENT);
        return (env == null ? "" : LockfileReader.YAML_DOCUMENT_START + env + LockfileReader.YAML_DOCUMENT_SEPARATOR) +
               dump.apply(main);
    }
}
