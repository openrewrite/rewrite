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

import lombok.AccessLevel;
import lombok.NoArgsConstructor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;

import static java.util.Collections.emptyList;

/**
 * {@link ResolverSettings} without Maven settings, for tests that build sessions and collects directly.
 */
@NoArgsConstructor(access = AccessLevel.PRIVATE)
final class TestResolverSettings {

    static ResolverSettings of(ExecutionContext ctx) {
        return new ResolverSettings(MavenExecutionContextView.view(ctx), null, emptyList());
    }

    static ResolverSettings of(HttpSender sender) {
        ExecutionContext ctx = new InMemoryExecutionContext();
        HttpSenderExecutionContextView.view(ctx).setHttpSender(sender);
        return of(ctx);
    }
}
