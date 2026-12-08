/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.maven.utilities;

import dev.failsafe.Failsafe;
import dev.failsafe.FailsafeException;
import dev.failsafe.RetryPolicy;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.ipc.http.ProxyStatus;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.cache.MavenArtifactCache;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toMap;
import static org.openrewrite.internal.StreamUtils.readAllBytes;
import static org.openrewrite.internal.StringUtils.isNullOrEmpty;

public class MavenArtifactDownloader {
    private static final RetryPolicy<Object> retryPolicy = RetryPolicy.builder()
            .handle(SocketTimeoutException.class, TimeoutException.class)
            .handleIf(throwable -> throwable instanceof UncheckedIOException && throwable.getCause() instanceof SocketTimeoutException)
            .withDelay(Duration.ofMillis(500))
            .withJitter(0.1)
            .withMaxRetries(5)
            .build();

    private final MavenArtifactCache mavenArtifactCache;
    private final Map<String, MavenSettings.Server> serverIdToServer;
    private final Consumer<Throwable> onError;
    private final HttpSender httpSender;
    private final ExecutionContext ctx;


    /**
     * @deprecated Use {@link #MavenArtifactDownloader(MavenArtifactCache, MavenSettings, Consumer, ExecutionContext)}
     * and pass the session {@link ExecutionContext} so the anonymous-first authentication cache is shared with
     * POM/metadata resolution instead of living on a throwaway context.
     */
    @Deprecated
    public MavenArtifactDownloader(MavenArtifactCache mavenArtifactCache,
                                   @Nullable MavenSettings settings,
                                   Consumer<Throwable> onError) {
        this(mavenArtifactCache, settings, new HttpUrlConnectionSender(), onError, new InMemoryExecutionContext());
    }

    public MavenArtifactDownloader(MavenArtifactCache mavenArtifactCache,
                                   @Nullable MavenSettings settings,
                                   Consumer<Throwable> onError,
                                   ExecutionContext ctx) {
        this(mavenArtifactCache, settings, new HttpUrlConnectionSender(), onError, ctx);
    }

    /**
     * @deprecated Use {@link #MavenArtifactDownloader(MavenArtifactCache, MavenSettings, HttpSender, Consumer, ExecutionContext)}
     * and pass the session {@link ExecutionContext} so the anonymous-first authentication cache is shared with
     * POM/metadata resolution instead of living on a throwaway context.
     */
    @Deprecated
    public MavenArtifactDownloader(MavenArtifactCache mavenArtifactCache,
                                   @Nullable MavenSettings settings,
                                   HttpSender httpSender,
                                   Consumer<Throwable> onError) {
        this(mavenArtifactCache, settings, httpSender, onError, new InMemoryExecutionContext());
    }

    public MavenArtifactDownloader(MavenArtifactCache mavenArtifactCache,
                                   @Nullable MavenSettings settings,
                                   HttpSender httpSender,
                                   Consumer<Throwable> onError,
                                   ExecutionContext ctx) {
        this.httpSender = httpSender;
        this.mavenArtifactCache = mavenArtifactCache;
        this.onError = onError;
        this.ctx = ctx;
        this.serverIdToServer = settings == null || settings.getServers() == null ?
                new HashMap<>() :
                settings.getServers().getServers().stream()
                        .collect(toMap(MavenSettings.Server::getId, Function.identity()));
    }

    /**
     * Fetch the jar file indicated by the dependency.
     *
     * @param dependency The dependency to download.
     * @return The path on disk of the downloaded artifact or <code>null</code> if unable to download.
     */
    public @Nullable Path downloadArtifact(ResolvedDependency dependency) {
        if (dependency.getRequested().getType() != null && !"jar".equals(dependency.getRequested().getType())) {
            return null;
        }
        return mavenArtifactCache.computeArtifact(dependency, () -> {
            String baseUri = requireNonNull(dependency.getRepository(),
                    String.format("Repository for dependency '%s' was null.", dependency)).getUri();
            String path = dependency.getGroupId().replace('.', '/') + '/' +
                          dependency.getArtifactId() + '/' +
                          dependency.getVersion() + '/' +
                          dependency.getArtifactId() + '-' +
                          (dependency.getDatedSnapshotVersion() == null ? dependency.getVersion() : dependency.getDatedSnapshotVersion()) +
                          // An empty classifier is unclassified, as it is to Maven: a POM may spell the absence out
                          (isNullOrEmpty(dependency.getClassifier()) ? "" : "-" + dependency.getClassifier()) +
                          ".jar";
            String uri = baseUri + (baseUri.endsWith("/") ? "" : "/") + path;

            InputStream bodyStream;

            if (uri.startsWith("~")) {
                bodyStream = Files.newInputStream(Paths.get(System.getProperty("user.home") + uri.substring(1)));
            } else if ("file".equals(URI.create(uri).getScheme())) {
                bodyStream = Files.newInputStream(Paths.get(URI.create(uri)));
            } else {
                try {
                    MavenRepository repository = dependency.getRepository();
                    // Mirror Apache Maven's DeferredCredentialsProvider: anonymous first, unless this host has
                    // already required credentials in this session, in which case authenticate preemptively.
                    MavenExecutionContextView mavenCtx = MavenExecutionContextView.view(ctx);
                    Set<String> authenticationRequiredEndpoints = mavenCtx.getAuthenticationRequiredEndpoints();
                    String endpoint = endpointOrNull(uri);
                    if (endpoint != null && mavenCtx.getUnreachableEndpoints().contains(endpoint)) {
                        onError.accept(new MavenDownloadingException(String.format("Unable to download dependency %s:%s:%s%s from %s. " +
                                                                                   "Its host could not be connected to earlier in this run",
                                dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion(),
                                isNullOrEmpty(dependency.getClassifier()) ? "" : ":" + dependency.getClassifier(),
                                uri), null, dependency.getRequested().getGav()));
                        return null;
                    }
                    boolean preemptive = hasAuthentication(repository) && endpoint != null &&
                                         authenticationRequiredEndpoints.contains(endpoint);
                    byte[] responseBytes = null;
                    int responseCode;
                    List<ProxyStatus> proxyStatus;
                    HttpSender.Request firstRequest = preemptive ?
                            applyAuthentication(repository, httpSender.get(uri)).build() :
                            httpSender.get(uri).build();
                    try (HttpSender.Response response = send(firstRequest, endpoint);
                         InputStream body = response.getBody()) {
                        responseCode = response.getCode();
                        proxyStatus = ProxyStatus.parse(response.getHeaders());
                        if (response.isSuccessful() && body != null) {
                            responseBytes = readAllBytes(body);
                        }
                    }
                    // Retry with credentials if the anonymous request failed with a client error
                    if (responseBytes == null && !preemptive && isClientSideError(responseCode) && hasAuthentication(repository)) {
                        // Only a 401 asks for credentials: a 403 is a decision about credentials already sent,
                        // and a 407 asks on the proxy's behalf. Without a challenge this endpoint must not be
                        // remembered, or credentials would go to a repository that serves anonymously.
                        boolean challenged = responseCode == 401;
                        HttpSender.Request.Builder request = applyAuthentication(repository, httpSender.get(uri));
                        try (HttpSender.Response response = send(request.build(), endpoint);
                             InputStream body = response.getBody()) {
                            responseCode = response.getCode();
                            proxyStatus = ProxyStatus.parse(response.getHeaders());
                            if (response.isSuccessful() && body != null) {
                                responseBytes = readAllBytes(body);
                            }
                        }
                        if (endpoint != null && challenged && isCredentialsAccepted(responseCode)) {
                            authenticationRequiredEndpoints.add(endpoint);
                        }
                    }
                    if (responseBytes == null) {
                        onError.accept(new MavenDownloadingException(String.format("Unable to download dependency %s:%s:%s%s from %s. Response was %d%s",
                                dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion(),
                                isNullOrEmpty(dependency.getClassifier()) ? "" : ":" + dependency.getClassifier(),
                                uri, responseCode, ProxyStatus.render(proxyStatus)), null,
                                dependency.getRequested().getGav()));
                        return null;
                    }
                    bodyStream = new ByteArrayInputStream(responseBytes);
                } catch (Throwable t) {
                    Throwable cause = t instanceof FailsafeException && t.getCause() != null ? t.getCause() : t;
                    throw new MavenDownloadingException("Unable to download dependency", cause,
                            dependency.getRequested().getGav());
                }
            }
            return bodyStream;
        }, onError);
    }

    /**
     * A request that got no response at all, once its retries are spent, records its endpoint as unreachable, as
     * {@code MavenPomDownloader}'s repository probe does. Every other artifact asked of that endpoint in the run is
     * then skipped instead of waiting out the same connection timeout and its retries.
     */
    private HttpSender.Response send(HttpSender.Request request, @Nullable String endpoint) {
        try {
            return Failsafe.with(retryPolicy).get(() -> httpSender.send(request));
        } catch (RuntimeException e) {
            if (endpoint != null) {
                MavenExecutionContextView.view(ctx).getUnreachableEndpoints().add(endpoint);
            }
            throw e;
        }
    }

    private HttpSender.Request.Builder applyAuthentication(MavenRepository repository, HttpSender.Request.Builder request) {
        for (MavenSettings.HttpHeader header : resolveHttpHeaders(repository)) {
            request.withHeader(header.getName(), header.getValue());
        }
        String[] credentials = resolveCredentials(repository);
        if (credentials != null) {
            return request.withBasicAuthentication(credentials[0], credentials[1]);
        }
        return request;
    }

    private boolean hasAuthentication(MavenRepository repository) {
        return !resolveHttpHeaders(repository).isEmpty() || resolveCredentials(repository) != null;
    }

    private static @Nullable String endpointOrNull(String uri) {
        URI parsed = URI.create(uri);
        String host = parsed.getHost();
        return host == null ? null : host + ':' + parsed.getPort();
    }

    /**
     * All 400s are client-side errors, but 408 (timeout), 425 (too early) and 429 (too many requests) are transient
     * rather than credential rejections, so an anonymous retry is pointless for them. Mirrors
     * {@code MavenPomDownloader.HttpSenderResponseException#isClientSideException()}.
     */
    private static boolean isClientSideError(int responseCode) {
        if (responseCode < 400 || responseCode > 499) {
            return false;
        }
        return responseCode != 408 && responseCode != 425 && responseCode != 429;
    }

    /**
     * Whether a credentialed response, sent in answer to a challenge, was not refused. A 404 qualifies — the
     * repository simply does not carry this artifact — and it is the usual answer from every repository but the one
     * an artifact comes from, so arming only on a 200 would leave most artifacts paying another anonymous
     * round-trip.
     */
    private static boolean isCredentialsAccepted(int responseCode) {
        return responseCode >= 100 && (responseCode < 401 || responseCode > 403);
    }

    private List<MavenSettings.HttpHeader> resolveHttpHeaders(MavenRepository repository) {
        MavenSettings.Server authInfo = serverIdToServer.get(repository.getId());
        if (authInfo != null && authInfo.getConfiguration() != null && authInfo.getConfiguration().getHttpHeaders() != null) {
            return authInfo.getConfiguration().getHttpHeaders();
        }
        return emptyList();
    }

    private String @Nullable [] resolveCredentials(MavenRepository repository) {
        String username, password;
        MavenSettings.Server authInfo = serverIdToServer.get(repository.getId());
        if (authInfo != null) {
            username = authInfo.getUsername();
            password = authInfo.getPassword();
        } else {
            username = repository.getUsername();
            password = repository.getPassword();
        }
        if (username != null && !username.contains("${") &&
                password != null && !password.contains("${")) {
            return new String[]{username, password};
        }
        return null;
    }
}
