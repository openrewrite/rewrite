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
package org.openrewrite.python.internal.pdmlock;

import org.openrewrite.python.internal.CanonicalJson;
import org.openrewrite.python.internal.Hashing;
import org.openrewrite.toml.tree.Toml;

import java.nio.charset.StandardCharsets;

/**
 * Computes {@code [metadata].content_hash} with pdm's exact algorithm
 * ({@code PyProject.content_hash}, {@code pdm/project/project_file.py}): the {@code sha256:} prefix
 * followed by the SHA-256 of {@code json.dumps(dump_data, sort_keys=True).encode("utf-8")} over a
 * relevant slice of the pyproject file.
 */
public final class PdmContentHash {

    private PdmContentHash() {
    }

    /**
     * @throws IllegalArgumentException when a section PDM hashes has the wrong shape
     */
    public static String hash(Toml.Document pyproject) {
        return hash(PdmProjection.of(pyproject));
    }

    public static String hash(PdmProjection pyproject) {
        String digest = Hashing.sha256Hex(CanonicalJson.emit(pyproject.hashInput(), true).getBytes(StandardCharsets.UTF_8));
        return "sha256:" + digest;
    }
}
