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

import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The run's POM cache, which outlasts Gradle's own caches when it is kept on disk and which Maven resolution also fills.
 * Only released POMs and {@code .module} files go through it, since they never change.
 */
final class CachedMetadata {
    private final MavenPomCache cache;
    private final List<MavenRepository> repositories;

    CachedMetadata(MavenPomCache cache, List<MavenRepository> repositories) {
        this.cache = cache;
        this.repositories = repositories;
    }

    boolean keeps(String uri) {
        return released(uri) != null;
    }

    /**
     * @return the content at a URI, or null when the repository doesn't have it.
     */
    @SuppressWarnings("OptionalAssignedToNull")
    byte @Nullable [] get(URI uri, Supplier<byte @Nullable []> download) {
        ResolvedGroupArtifactVersion gav = released(uri.toString());
        if (gav == null) {
            return download.get();
        }
        boolean pom = uri.toString().endsWith(".pom");
        try {
            Optional<byte[]> cached = pom ? cache.getPomBytes(gav) : cache.getGradleModuleBytes(gav);
            if (cached != null) {
                return cached.orElse(null);
            }
        } catch (MavenDownloadingException ignored) {
            // A failed cache read counts as a miss
        }
        byte[] content = download.get();
        if (pom) {
            cache.putPomBytes(gav, content);
        } else {
            cache.putGradleModuleBytes(gav, content);
        }
        return content;
    }

    private @Nullable ResolvedGroupArtifactVersion released(String uri) {
        String extension = uri.endsWith(".pom") ? ".pom" : ".module";
        if (!uri.endsWith(extension) || uri.contains("-SNAPSHOT")) {
            return null;
        }
        for (MavenRepository repository : repositories) {
            String base = repository.getUri().endsWith("/") ? repository.getUri() : repository.getUri() + "/";
            if (uri.startsWith(base)) {
                String[] path = uri.substring(base.length()).split("/");
                int file = path.length - 1;
                if (file >= 3 && path[file].equals(path[file - 2] + "-" + path[file - 1] + extension)) {
                    StringBuilder group = new StringBuilder(path[0]);
                    for (int i = 1; i < file - 2; i++) {
                        group.append('.').append(path[i]);
                    }
                    return new ResolvedGroupArtifactVersion(repository.getUri(), group.toString(), path[file - 2], path[file - 1], null);
                }
            }
        }
        return null;
    }
}
