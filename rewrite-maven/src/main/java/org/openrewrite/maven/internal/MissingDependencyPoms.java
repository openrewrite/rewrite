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
package org.openrewrite.maven.internal;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks direct dependencies whose pom no repository had, from the latest resolution of each pom in a recipe run. Like
 * Maven, resolution keeps such a dependency without its transitive dependencies. A recipe that re-resolves the pom
 * marks it with a warning instead of failing.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
public class MissingDependencyPoms {
    private static final String KEY = "org.openrewrite.maven.internal.resolution.missingDependencyPoms";

    public static void record(ExecutionContext ctx, @Nullable Path pom, List<MavenDownloadingException> missing) {
        if (pom == null || ctx.getMessage(ExecutionContext.CURRENT_CYCLE) == null) {
            return;
        }
        Map<Path, List<MavenDownloadingException>> byPom = ctx.computeMessageIfAbsent(KEY, k -> new ConcurrentHashMap<>());
        if (missing.isEmpty()) {
            byPom.remove(pom);
        } else {
            byPom.put(pom, missing);
        }
    }

    /**
     * Adds a warning to each dependency in the document whose pom its latest resolution could not find.
     */
    public static Xml.Document warn(ExecutionContext ctx, Xml.Document document) {
        Map<Path, List<MavenDownloadingException>> byPom = ctx.getMessage(KEY);
        List<MavenDownloadingException> missing = byPom == null ? null : byPom.remove(document.getSourcePath());
        if (missing == null) {
            return document;
        }
        MavenDownloadingExceptions exceptions = null;
        for (MavenDownloadingException e : missing) {
            exceptions = MavenDownloadingExceptions.append(exceptions, e);
        }
        return exceptions == null ? document : exceptions.warn(document);
    }
}
