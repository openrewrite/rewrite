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
package org.openrewrite.maven.internal.resolution;

import org.apache.maven.model.building.ModelCache;
import org.eclipse.aether.RepositoryCache;
import org.eclipse.aether.RepositorySystemSession;

/**
 * Caches the models Maven's model builder reads, in a {@link RepositoryCache} that sessions share. Poms in the
 * reactor are left out, because {@link ReactorWorkspace} serves them and clears its cache when they change. A cached
 * reactor parent would also fail Maven's {@code relativePath} check and be fetched from a repository instead.
 */
public class RepositoryCacheModelCache implements ModelCache {

    private final RepositoryCache cache;
    private final RepositorySystemSession session;
    private final ReactorWorkspace reactor;

    public RepositoryCacheModelCache(RepositoryCache cache, RepositorySystemSession session, ReactorWorkspace reactor) {
        this.cache = cache;
        this.session = session;
        this.reactor = reactor;
    }

    @Override
    public void put(String groupId, String artifactId, String version, String tag, Object data) {
        if (!reactor.isReactorMember(groupId, artifactId, version)) {
            cache.put(session, key(groupId, artifactId, version, tag), data);
        }
    }

    @Override
    public Object get(String groupId, String artifactId, String version, String tag) {
        if (reactor.isReactorMember(groupId, artifactId, version)) {
            return null;
        }
        return cache.get(session, key(groupId, artifactId, version, tag));
    }

    private static String key(String groupId, String artifactId, String version, String tag) {
        return "modelcache:" + groupId + ':' + artifactId + ':' + version + ':' + tag;
    }
}
