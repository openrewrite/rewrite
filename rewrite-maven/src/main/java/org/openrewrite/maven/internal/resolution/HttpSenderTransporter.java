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
import org.eclipse.aether.spi.connector.transport.AbstractTransporter;
import org.eclipse.aether.spi.connector.transport.GetTask;
import org.eclipse.aether.spi.connector.transport.PeekTask;
import org.eclipse.aether.spi.connector.transport.PutTask;
import org.eclipse.aether.spi.connector.transport.Transporter;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.transfer.NoTransporterException;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;

/**
 * Maven Resolver's only HTTP transport. It sends requests through {@link MavenRepositoryRequests} and tells Maven
 * Resolver whether each failure means the file is missing or could not be fetched. {@link Factory} makes one for
 * each repository.
 */
class HttpSenderTransporter extends AbstractTransporter {

    private final MavenRepositoryRequests requests;
    private final MavenRepository repository;
    private final FailedRequests failedRequests;
    private final URI baseUri;

    // When an http:// request fails to connect, it is retried over https. Once https answers, this transporter keeps
    // using it.
    private volatile boolean httpsUpgraded;

    HttpSenderTransporter(MavenRepositoryRequests requests, MavenRepository repository, FailedRequests failedRequests) {
        this.requests = requests;
        this.repository = repository;
        this.failedRequests = failedRequests;
        String url = repository.getUri();
        this.baseUri = URI.create(url.endsWith("/") ? url : url + "/");
    }

    /**
     * Decides which failures Maven Resolver caches as "not found". That is a 4xx answer that a retry would not change.
     * Refused credentials, 5xx answers, timeouts and connection failures mean the file could not be fetched.
     */
    @Override
    public int classify(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof HttpSenderResponseException) {
                HttpSenderResponseException e = (HttpSenderResponseException) t;
                return e.isClientSideException() && !e.isAccessDenied() ? ERROR_NOT_FOUND : ERROR_OTHER;
            }
        }
        return ERROR_OTHER;
    }

    @Override
    protected void implPeek(PeekTask task) throws Exception {
        send(HttpSender.Method.HEAD, task.getLocation());
    }

    @Override
    protected void implGet(GetTask task) throws Exception {
        byte[] body = send(HttpSender.Method.GET, task.getLocation());
        try (InputStream in = new ByteArrayInputStream(body)) {
            utilGet(task, in, true, body.length, false);
        }
    }

    @Override
    protected void implPut(PutTask task) {
        // Resolution never deploys
        throw new UnsupportedOperationException("HttpSenderTransporter does not support PUT (deploy)");
    }

    @Override
    protected void implClose() {
    }

    private byte[] send(HttpSender.Method method, URI location) throws HttpSenderResponseException, IOException {
        String url = baseUri.resolve(location).toString();
        try {
            return send(method, url);
        } catch (HttpSenderResponseException e) {
            failedRequests.record(url, e.getMessage());
            throw e;
        }
    }

    /**
     * Sends a request, and retries an http:// URL over https when it fails to connect. If both fail, the URL is marked
     * unreachable and the http error is thrown.
     */
    private byte[] send(HttpSender.Method method, String url) throws HttpSenderResponseException, IOException {
        String target = httpsUpgraded ? toHttps(url) : url;
        if (requests.isUnreachable(target) || requests.isThrottled(target)) {
            // Fails at once with what happened before
            requests.listener().repositoryAccessFailedPreviously(repository.getUri());
            return requests.send(repository, method, target);
        }
        try {
            return requests.send(repository, method, target);
        } catch (IOException e) {
            if (httpsUpgraded || !url.regionMatches(true, 0, "http://", 0, 7)) {
                markUnreachable(url, e);
                throw e;
            }
            try {
                byte[] body = requests.send(repository, method, toHttps(url));
                httpsUpgraded = true;
                return body;
            } catch (HttpSenderResponseException tls) {
                httpsUpgraded = true; // https answered, so keep using it and report its status
                throw tls;
            } catch (IOException tlsFailure) {
                markUnreachable(url, e);
                throw e;
            }
        }
    }

    // Tells the listener, and remembers the host unless the request only timed out.
    private void markUnreachable(String url, IOException e) {
        requests.listener().repositoryAccessFailed(repository.getUri(), e);
        if (!(e instanceof SocketTimeoutException)) {
            requests.markUnreachable(url);
        }
    }

    private static String toHttps(String url) {
        return "https://" + url.substring("http://".length());
    }

    /**
     * Creates the {@link HttpSenderTransporter} for each http or https repository. It reads the
     * {@link MavenRepositoryRequests} from each session's {@link ResolverSettings}, so one repository system can serve
     * many sessions.
     */
    static class Factory implements TransporterFactory {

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
            return new HttpSenderTransporter(settings.getRepositoryRequests(),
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
}
