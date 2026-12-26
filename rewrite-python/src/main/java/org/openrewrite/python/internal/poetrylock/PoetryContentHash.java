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
package org.openrewrite.python.internal.poetrylock;

import org.openrewrite.python.internal.CanonicalJson;
import org.openrewrite.python.internal.Hashing;
import org.openrewrite.toml.tree.Toml;

import java.nio.charset.StandardCharsets;

/**
 * Computes {@code [metadata].content-hash} with poetry's exact algorithm
 * ({@code Locker._get_content_hash}, {@code poetry/packages/locker.py}): the SHA-256 of
 * {@code json.dumps(relevant_content, sort_keys=True).encode()} over a relevant slice of the
 * pyproject file, covering both the legacy {@code [tool.poetry]} and the modern PEP 621
 * {@code [project]} + {@code [dependency-groups]} layouts.
 */
public final class PoetryContentHash {

    private PoetryContentHash() {
    }

    /**
     * @throws IllegalArgumentException when a section Poetry hashes has the wrong shape
     */
    public static String hash(Toml.Document pyproject) {
        return hash(PoetryProjection.of(pyproject));
    }

    public static String hash(PoetryProjection pyproject) {
        return hash(pyproject, true);
    }

    static String hash(PoetryProjection pyproject, boolean withDependencyGroups) {
        return Hashing.sha256Hex(CanonicalJson.emit(pyproject.hashInput(withDependencyGroups), true).getBytes(StandardCharsets.UTF_8));
    }
}
