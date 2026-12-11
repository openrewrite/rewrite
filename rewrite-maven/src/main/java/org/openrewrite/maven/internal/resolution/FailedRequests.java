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

import org.jspecify.annotations.Nullable;
import org.eclipse.aether.RepositorySystemSession;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The HTTP response each failed request of a session got, by URL. Maven Resolver replaces the exception of a resource
 * that is not found with one that has no cause, even for its transfer listeners, so this is where a "HTTP 404" is
 * still known.
 */
class FailedRequests {

    private static final Object KEY = FailedRequests.class.getName();

    private final Map<String, String> responses = new ConcurrentHashMap<>();

    static FailedRequests of(RepositorySystemSession session) {
        return (FailedRequests) session.getData().computeIfAbsent(KEY, FailedRequests::new);
    }

    void record(String url, String response) {
        responses.put(url, response);
    }

    /**
     * @return The response to the failed request for {@code url}, such as "HTTP 404".
     */
    @Nullable
    String response(String url) {
        return responses.get(url);
    }
}
