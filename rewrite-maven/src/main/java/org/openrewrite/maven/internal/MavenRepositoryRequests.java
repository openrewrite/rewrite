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
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.ProxyStatus;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolutionEventListener;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static java.util.Collections.emptyList;

/**
 * Sends requests to Maven repositories. A request goes out without credentials first, and again with them when the
 * repository answers with a 4xx or not at all. Timeouts are retried. Hosts that asked for credentials, answered 429 or
 * could not be reached are remembered on the execution context.
 */
@RequiredArgsConstructor
public class MavenRepositoryRequests {
    private static final RetryPolicy<Object> RETRY_POLICY = RetryPolicy.builder()
            .handle(SocketTimeoutException.class, TimeoutException.class)
            .handleIf(throwable -> throwable instanceof UncheckedIOException && throwable.getCause() instanceof SocketTimeoutException)
            .withDelay(Duration.ofMillis(500))
            .withJitter(0.1)
            .withMaxRetries(5)
            .build();

    /**
     * A reachability check retries a timeout only once. Otherwise a host that accepts connections but never answers
     * would hold each check for six timeouts.
     */
    private static final RetryPolicy<Object> PROBE_RETRY_POLICY = RetryPolicy.builder(RETRY_POLICY.getConfig())
            .withMaxRetries(1)
            .build();

    /**
     * When a repository has credentials, the first request without them retries a timeout only once. The request with
     * credentials that follows gets the full number of retries.
     */
    private static final RetryPolicy<Object> ANONYMOUS_RETRY_POLICY = RetryPolicy.builder(RETRY_POLICY.getConfig())
            .withMaxRetries(1)
            .build();

    private static final Duration THROTTLE_COOLDOWN = Duration.ofSeconds(60);

    private final HttpSender httpSender;
    private final MavenExecutionContextView ctx;

    /** The settings whose servers set each repository's timeout and HTTP headers. */
    private final @Nullable MavenSettings settings;

    /**
     * Sends a request without credentials first, unless its host already asked for them. If that gets a 4xx or no
     * answer, the request is sent again with credentials.
     *
     * @return The response body.
     * @throws HttpSenderResponseException When the repository answers with an error status, or its host answered 429
     * too recently to be asked again.
     * @throws IOException When the repository could not be reached, now or earlier in this run.
     */
    public byte[] send(MavenRepository repository, HttpSender.Method method, String url)
            throws HttpSenderResponseException, IOException {
        return send(repository, method, url, bytes(method));
    }

    /**
     * Downloads a file as {@link #send(MavenRepository, HttpSender.Method, String)} does, without holding it in memory.
     *
     * @param destination The file to write the response body to, replacing what it has.
     */
    public void download(MavenRepository repository, String url, Path destination)
            throws HttpSenderResponseException, IOException {
        send(repository, HttpSender.Method.GET, url, response -> {
            try (InputStream body = response.getBody()) {
                return Files.copy(body, destination, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                // As getBodyAsBytes does, so that a transfer that times out is retried
                throw new UncheckedIOException(e);
            }
        });
    }

    private <T> T send(MavenRepository repository, HttpSender.Method method, String url, ResponseReader<T> reader)
            throws HttpSenderResponseException, IOException {
        if (isUnreachable(url)) {
            throw new IOException("Host " + endpoint(URI.create(url)) + " could not be connected to earlier in this run");
        }
        String endpoint = endpoint(URI.create(url));
        if (isThrottled(url)) {
            throw new HttpSenderResponseException(null, 429, "");
        }
        boolean authenticate = hasAuthentication(repository);
        if (authenticate && endpoint != null && ctx.getAuthenticationRequiredEndpoints().contains(endpoint)) {
            return exchange(request(repository, method, url, true), RETRY_POLICY, reader);
        }
        try {
            return exchange(request(repository, method, url, false), authenticate ? ANONYMOUS_RETRY_POLICY : RETRY_POLICY, reader);
        } catch (HttpSenderResponseException e) {
            if (authenticate && e.isClientSideException()) {
                return retryWithAuthentication(repository, method, url, reader, e);
            }
            throw e;
        } catch (IOException e) {
            if (authenticate) {
                return retryWithAuthentication(repository, method, url, reader, null);
            }
            throw e;
        }
    }

    /**
     * Sends one request to find out whether a repository's host answers, retrying a timeout only once.
     */
    public void probe(MavenRepository repository, HttpSender.Method method, String url, boolean authenticated)
            throws HttpSenderResponseException, IOException {
        exchange(request(repository, method, url, authenticated), PROBE_RETRY_POLICY, bytes(method));
    }

    /**
     * Whether a request with credentials would differ from one without. A {@code <server>} with only
     * {@code <httpHeaders>}, such as a bearer token, counts as credentials too.
     */
    public boolean hasAuthentication(MavenRepository repository) {
        return hasCredentials(repository) || !httpHeaders(repository).isEmpty();
    }

    /**
     * Whether the host of {@code url} answered HTTP 429 and is still cooling down.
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
     * Whether the host of {@code url} could not be reached earlier in this run.
     */
    public boolean isUnreachable(String url) {
        String endpoint = endpoint(URI.create(url));
        return endpoint != null && ctx.getUnreachableEndpoints().contains(endpoint);
    }

    /**
     * The listener to tell about downloads and repositories that can't be reached. It gets one event at a time.
     */
    public ResolutionEventListener listener() {
        return new SynchronizedResolutionEventListener(ctx.getResolutionListener());
    }

    /**
     * Remembers that the host of {@code url} could not be reached, so later requests to it fail at once.
     */
    public void markUnreachable(String url) {
        String endpoint = endpoint(URI.create(url));
        if (endpoint != null) {
            ctx.getUnreachableEndpoints().add(endpoint);
        }
    }

    /**
     * The {@code host:port} key that {@link MavenExecutionContextView} uses to remember hosts.
     */
    public static @Nullable String endpoint(URI uri) {
        String host = uri.getHost();
        return host == null ? null : host + ':' + uri.getPort();
    }

    /**
     * @param anonymousException The error answer to the request without credentials, or null if it got no answer.
     */
    private <T> T retryWithAuthentication(MavenRepository repository, HttpSender.Method method, String url,
                                          ResponseReader<T> reader, @Nullable HttpSenderResponseException anonymousException)
            throws HttpSenderResponseException, IOException {
        // Some private repositories drop requests without credentials, so no answer counts the same as a 401.
        boolean challenged = anonymousException == null || anonymousException.isAuthenticationChallenge();
        try {
            T responseBody = exchange(request(repository, method, url, true), RETRY_POLICY, reader);
            // It refused the request without credentials but served it with them.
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
     * Remembers that a host needs credentials, so later requests send them first. Call it when the host ignored a
     * request without credentials and then answered one with them, or refused it and then served it with credentials.
     * After a 401, any answer with credentials counts unless it is a refusal. A 404 counts too, because most
     * requests ask a repository for files it does not have.
     */
    private void rememberAuthenticationRequired(String url) {
        String endpoint = endpoint(URI.create(url));
        if (endpoint != null) {
            ctx.getAuthenticationRequiredEndpoints().add(endpoint);
        }
    }

    private interface ResponseReader<T> {
        T read(HttpSender.Response response);
    }

    private static ResponseReader<byte[]> bytes(HttpSender.Method method) {
        // A response to HEAD has no body to read
        return response -> method == HttpSender.Method.HEAD ? new byte[0] : response.getBodyAsBytes();
    }

    private <T> T exchange(HttpSender.Request request, RetryPolicy<Object> policy, ResponseReader<T> reader)
            throws HttpSenderResponseException, IOException {
        long start = System.nanoTime();
        try {
            return Failsafe.with(policy).get(() -> {
                try (HttpSender.Response response = httpSender.send(request)) {
                    if (!response.isSuccessful()) {
                        throw new HttpSenderResponseException(null, response.getCode(),
                                new String(bytes(request.getMethod()).read(response)), ProxyStatus.parse(response.getHeaders()));
                    }
                    return reader.read(response);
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
     * Builds a request with the repository's timeouts. When {@code authenticated}, it also adds the server's HTTP
     * headers and credentials.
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
