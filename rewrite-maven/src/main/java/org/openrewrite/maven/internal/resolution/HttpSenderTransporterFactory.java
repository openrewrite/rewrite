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

import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.repository.AuthenticationContext;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.spi.connector.transport.Transporter;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transfer.NoTransporterException;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;

/**
 * Registers {@link HttpSenderTransporter} as the only http(s) transport. The {@link MavenRepositoryRequests} it sends
 * through come from the session's {@link ResolverSettings} on each {@link #newInstance}, so one
 * {@code RepositorySystem} can serve many sessions. Credentials come from the repository's authentication, as Maven's
 * transport reads them.
 */
public class HttpSenderTransporterFactory implements TransporterFactory {

    @Override
    public Transporter newInstance(RepositorySystemSession session, RemoteRepository repository)
            throws NoTransporterException {
        String protocol = repository.getProtocol();
        if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
            throw new NoTransporterException(repository, "only http/https handled by HttpSenderTransporter");
        }
        ResolverSettings settings = ResolverSettings.from(session);
        if (settings == null) {
            throw new NoTransporterException(repository,
                    "no ResolverSettings in session config property '" + ResolverSettings.SESSION_KEY + "'");
        }

        String username = null;
        String password = null;
        AuthenticationContext authentication = AuthenticationContext.forRepository(session, repository);
        if (authentication != null) {
            try {
                username = authentication.get(AuthenticationContext.USERNAME);
                password = authentication.get(AuthenticationContext.PASSWORD);
            } finally {
                authentication.close();
            }
        }
        return new HttpSenderTransporter(settings.repositoryRequests(),
                mavenRepository(repository, username, password), FailedRequests.of(session));
    }

    private static MavenRepository mavenRepository(RemoteRepository repository, @Nullable String username,
                                                   @Nullable String password) {
        return new MavenRepository(repository.getId(), repository.getUrl(), null, null, false,
                username, password, null, null);
    }

    @Override
    public float getPriority() {
        // Beat the stock ApacheTransporterFactory (priority 5.0f) so this is chosen for http/https.
        return 100.0f;
    }
}
