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
package org.openrewrite.python.rpc;

import lombok.AllArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.rpc.request.RpcRequest;

import java.util.List;

/**
 * One dependency whose public API to enumerate, named by its pip coordinate. A {@code null}
 * version names a standard-library module instead (e.g. {@code os}), whose version-conditioned
 * API surface is selected by {@code pythonVersion} (e.g. {@code "3.12"}). {@code path} is a
 * directory laid out like {@code site-packages} holding the distribution's files and
 * {@code .dist-info} when the caller has one; otherwise the distribution is found in the
 * dependency environment of the last parse.
 * <p>
 * {@code searchPaths} goes with {@code path}. It lists the directories the distribution's
 * imports resolve in, such as the {@code site-packages} of its own dependencies, so that
 * references to their types are attributed. They are searched ahead of {@code path}, so none
 * of them may hold the distribution itself.
 */
@Value
@AllArgsConstructor
public class Dependency implements RpcRequest {
    String name;

    @Nullable
    String version;

    @Nullable
    String pythonVersion;

    @Nullable
    String path;

    @Nullable
    List<String> searchPaths;

    public Dependency(String name, @Nullable String version, @Nullable String pythonVersion, @Nullable String path) {
        this(name, version, pythonVersion, path, null);
    }
}
