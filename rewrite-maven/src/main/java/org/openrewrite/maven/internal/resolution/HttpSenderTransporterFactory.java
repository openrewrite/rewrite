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
 * Creates the {@link HttpSenderTransporter} for each http or https repository. It reads the
 * {@link MavenRepositoryRequests} from each session's {@link ResolverSettings}, so one repository system can serve
 * many sessions.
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
        // Higher than Maven Resolver's own HTTP transports, so this one is chosen.
        return 100.0f;
    }
}
