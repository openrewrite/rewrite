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

import dev.failsafe.Failsafe;
import dev.failsafe.FailsafeException;
import dev.failsafe.RetryPolicy;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.ProxyStatus;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static java.util.Collections.emptyList;

/**
 * Sends requests to Maven repositories: anonymously first and with the repository's credentials and server headers
 * once it answers with a 4xx, as Maven's transport does, or does not answer at all, retrying timeouts. Endpoints that
 * asked for credentials, answered 429 or could not be connected to are remembered on the execution context for the
 * rest of the run.
 */
public class MavenRepositoryRequests {
    private static final RetryPolicy<Object> RETRY_POLICY = RetryPolicy.builder()
            .handle(SocketTimeoutException.class, TimeoutException.class)
            .handleIf(throwable -> throwable instanceof UncheckedIOException && throwable.getCause() instanceof SocketTimeoutException)
            .withDelay(Duration.ofMillis(500))
            .withJitter(0.1)
            .withMaxRetries(5)
            .build();

    /**
     * Repository reachability probes retry a timeout once rather than five times. Each probe of a host that accepts
     * connections but never answers would otherwise wait out six timeouts before normalization moved on.
     */
    private static final RetryPolicy<Object> PROBE_RETRY_POLICY = RetryPolicy.builder(RETRY_POLICY.getConfig())
            .withMaxRetries(1)
            .build();

    /**
     * The anonymous request to a repository with credentials retries a timeout once, as the credentialed request that
     * follows when the host does not answer gets the full retry budget.
     */
    private static final RetryPolicy<Object> ANONYMOUS_RETRY_POLICY = RetryPolicy.builder(RETRY_POLICY.getConfig())
            .withMaxRetries(1)
            .build();

    private static final Duration THROTTLE_COOLDOWN = Duration.ofSeconds(60);

    private final HttpSender httpSender;
    private final MavenExecutionContextView ctx;
    private final @Nullable MavenSettings settings;

    /**
     * @param settings The settings whose servers give each repository's timeout and HTTP headers, by repository id.
     */
    public MavenRepositoryRequests(HttpSender httpSender, ExecutionContext ctx, @Nullable MavenSettings settings) {
        this.httpSender = httpSender;
        this.ctx = MavenExecutionContextView.view(ctx);
        this.settings = settings;
    }

    /**
     * Sends a request anonymously, unless its endpoint already asked for credentials in this run, and again with
     * credentials when the anonymous request is answered with a 4xx, like Maven's {@code DeferredCredentialsProvider},
     * or gets no response, as a private repository may drop anonymous connections rather than answer 401.
     *
     * @return The response body.
     * @throws HttpSenderResponseException When the repository answers with an error status, or its endpoint answered
     *                                     429 too recently to be asked again.
     * @throws IOException                 When the repository could not be reached, now or earlier in this run.
     */
    public byte[] send(MavenRepository repository, HttpSender.Method method, String url)
            throws HttpSenderResponseException, IOException {
        String endpoint = endpoint(URI.create(url));
        if (endpoint != null && ctx.getUnreachableEndpoints().contains(endpoint)) {
            throw new IOException("Host " + endpoint + " could not be connected to earlier in this run");
        }
        if (isThrottled(url)) {
            throw new HttpSenderResponseException(null, 429, "");
        }
        boolean authenticate = hasAuthentication(repository);
        if (authenticate && endpoint != null && ctx.getAuthenticationRequiredEndpoints().contains(endpoint)) {
            return send(request(repository, method, url, true), RETRY_POLICY);
        }
        try {
            return send(request(repository, method, url, false), authenticate ? ANONYMOUS_RETRY_POLICY : RETRY_POLICY);
        } catch (HttpSenderResponseException e) {
            if (authenticate && e.isClientSideException()) {
                return retryWithAuthentication(repository, method, url, e);
            }
            throw e;
        } catch (IOException e) {
            if (authenticate) {
                return retryWithAuthentication(repository, method, url, null);
            }
            throw e;
        }
    }

    /**
     * Sends one request to find out whether a repository's host answers, retrying a timeout only once.
     */
    public void probe(MavenRepository repository, HttpSender.Method method, String url, boolean authenticated)
            throws HttpSenderResponseException, IOException {
        send(request(repository, method, url, authenticated), PROBE_RETRY_POLICY);
    }

    /**
     * Whether an authenticated request to this repository would differ from an anonymous one at all, and so
     * whether retrying with authentication after a 4xx is worth a round-trip. A {@code <server>} may carry
     * only {@code <httpHeaders>} (a bearer token or PAT) with no username or password, which authenticates
     * just as much as basic credentials do.
     */
    public boolean hasAuthentication(MavenRepository repository) {
        return hasCredentials(repository) || !httpHeaders(repository).isEmpty();
    }

    /**
     * Whether the endpoint of {@code url} answered HTTP 429 recently enough that it is still cooling down.
     */
    public boolean isThrottled(String url) {
        Map<String, Instant> throttled = ctx.getThrottledEndpoints();
        if (throttled.isEmpty()) {
            return false;
        }
        String endpoint = endpoint(URI.create(url));
        Instant until = endpoint == null ? null : throttled.get(endpoint);
        if (until == null) {
            return false;
        }
        if (Instant.now().isBefore(until)) {
            return true;
        }
        throttled.remove(endpoint, until);
        return false;
    }

    /**
     * Remembers that the endpoint of {@code url} could not be connected to, so later requests to it fail at once.
     */
    public void markUnreachable(String url) {
        String endpoint = endpoint(URI.create(url));
        if (endpoint != null) {
            ctx.getUnreachableEndpoints().add(endpoint);
        }
    }

    /**
     * The {@code host:port} key of the endpoint sets on {@link MavenExecutionContextView}.
     */
    public static @Nullable String endpoint(URI uri) {
        String host = uri.getHost();
        return host == null ? null : host + ':' + uri.getPort();
    }

    /**
     * @param anonymousException The anonymous request's error response, or null when it got no response.
     */
    private byte[] retryWithAuthentication(MavenRepository repository, HttpSender.Method method, String url,
                                           @Nullable HttpSenderResponseException anonymousException)
            throws HttpSenderResponseException, IOException {
        // A host that does not answer anonymous requests at all asks for credentials as plainly as a 401
        boolean challenged = anonymousException == null || anonymousException.isAuthenticationChallenge();
        try {
            byte[] responseBody = send(request(repository, method, url, true), RETRY_POLICY);
            // Served with credentials what it refused anonymously
            rememberAuthenticationRequired(url);
            return responseBody;
        } catch (HttpSenderResponseException retryException) {
            if (anonymousException != null && retryException.isAccessDenied()) {
                throw anonymousException;
            }
            if (challenged && retryException.isServerReached()) {
                rememberAuthenticationRequired(url);
            }
            throw retryException;
        }
    }

    /**
     * Call only once the endpoint has shown that it needs credentials, so they are sent first for the rest of the
     * run: a 401, or no answer at all to an anonymous request, answered with credentials the endpoint did not refuse
     * — the same two halves Apache HttpClient's {@code AuthCache} arms on, the layer Maven Resolver's auth cache is
     * built on — or a request refused anonymously and served with credentials. Otherwise the endpoint never asked for
     * credentials, and recording it would attach them to every later request to a server that serves anonymously.
     * After a 401 the credentialed request need only avoid a fresh challenge and not succeed: resolution asks every
     * repository in the list for every artifact, so most credentialed requests to any one repository answer 404, and
     * arming on a 200 alone would leave this set empty for as long as a repository serves nothing but misses — every
     * one of which then pays another anonymous round-trip.
     */
    private void rememberAuthenticationRequired(String url) {
        String endpoint = endpoint(URI.create(url));
        if (endpoint != null) {
            ctx.getAuthenticationRequiredEndpoints().add(endpoint);
        }
    }

    private byte[] send(HttpSender.Request request, RetryPolicy<Object> policy)
            throws HttpSenderResponseException, IOException {
        long start = System.nanoTime();
        try {
            return Failsafe.with(policy).get(() -> {
                try (HttpSender.Response response = httpSender.send(request)) {
                    // A response to HEAD has no body to read
                    byte[] body = request.getMethod() == HttpSender.Method.HEAD ? new byte[0] : response.getBodyAsBytes();
                    if (!response.isSuccessful()) {
                        throw new HttpSenderResponseException(null, response.getCode(), new String(body),
                                ProxyStatus.parse(response.getHeaders()));
                    }
                    return body;
                }
            });
        } catch (FailsafeException failsafeException) {
            if (failsafeException.getCause() instanceof HttpSenderResponseException) {
                HttpSenderResponseException e = (HttpSenderResponseException) failsafeException.getCause();
                if (e.isThrottled()) {
                    String endpoint = endpoint(URI.create(request.getUrl().toString()));
                    if (endpoint != null) {
                        ctx.getThrottledEndpoints().put(endpoint, Instant.now().plus(THROTTLE_COOLDOWN));
                    }
                }
                throw e;
            }
            throw failsafeException;
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            ctx.recordResolutionTime(Duration.ofNanos(System.nanoTime() - start));
        }
    }

    /**
     * A request with the repository's timeouts and, when {@code authenticated}, its server's HTTP headers and its
     * credentials.
     */
    private HttpSender.Request request(MavenRepository repository, HttpSender.Method method, String url,
                                       boolean authenticated) {
        HttpSender.Request.Builder request = httpSender.newRequest(url).withMethod(method);
        if (settings != null && settings.getServers() != null) {
            request.withConnectTimeout(repository.getTimeout() == null ? Duration.ofSeconds(10) : repository.getTimeout());
            request.withReadTimeout(repository.getTimeout() == null ? Duration.ofSeconds(30) : repository.getTimeout());
            for (MavenSettings.Server server : settings.getServers().getServers()) {
                if (server.getId().equals(repository.getId()) && server.getConfiguration() != null) {
                    MavenSettings.ServerConfiguration configuration = server.getConfiguration();
                    if (configuration.getTimeout() != null) {
                        request.withConnectTimeout(Duration.ofMillis(configuration.getTimeout()));
                        request.withReadTimeout(Duration.ofMillis(configuration.getTimeout()));
                    }
                }
            }
        }
        if (authenticated) {
            for (MavenSettings.HttpHeader header : httpHeaders(repository)) {
                request.withHeader(header.getName(), header.getValue());
            }
            if (hasCredentials(repository)) {
                request.withBasicAuthentication(repository.getUsername(), repository.getPassword());
            }
        }
        return request.build();
    }

    private List<MavenSettings.HttpHeader> httpHeaders(MavenRepository repository) {
        if (settings != null && settings.getServers() != null) {
            for (MavenSettings.Server server : settings.getServers().getServers()) {
                MavenSettings.ServerConfiguration configuration = server.getConfiguration();
                if (server.getId().equals(repository.getId()) && configuration != null &&
                    configuration.getHttpHeaders() != null) {
                    return configuration.getHttpHeaders();
                }
            }
        }
        return emptyList();
    }

    /**
     * Credentials with an unresolved {@code ${...}} placeholder are never sent, as in Maven.
     */
    private static boolean hasCredentials(MavenRepository repository) {
        return repository.getUsername() != null && !repository.getUsername().contains("${") &&
               repository.getPassword() != null && !repository.getPassword().contains("${");
    }
}
