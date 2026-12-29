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

import dev.failsafe.FailsafeException;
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
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toMap;
import static org.openrewrite.internal.StringUtils.isNullOrEmpty;

public class MavenArtifactDownloader {
    private final MavenArtifactCache mavenArtifactCache;
    private final Map<String, MavenSettings.Server> serverIdToServer;
    private final Consumer<Throwable> onError;
    private final MavenRepositoryRequests requests;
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
        this.mavenArtifactCache = mavenArtifactCache;
        this.onError = onError;
        this.ctx = ctx;
        this.requests = new MavenRepositoryRequests(httpSender, MavenExecutionContextView.view(ctx), settings);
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

            if (uri.startsWith("~")) {
                return Files.newInputStream(Paths.get(System.getProperty("user.home") + uri.substring(1)));
            } else if ("file".equals(URI.create(uri).getScheme())) {
                return Files.newInputStream(Paths.get(URI.create(uri)));
            }

            String endpoint = MavenRepositoryRequests.endpoint(URI.create(uri));
            if (endpoint != null && MavenExecutionContextView.view(ctx).getUnreachableEndpoints().contains(endpoint)) {
                onError.accept(new MavenDownloadingException(String.format("Unable to download dependency %s from %s. " +
                                                                           "Its host could not be connected to earlier in this run",
                        coordinates(dependency), uri), null, dependency.getRequested().getGav()));
                return null;
            }
            InputStream bodyStream;
            try {
                bodyStream = new ByteArrayInputStream(requests.send(
                        withServerCredentials(requireNonNull(dependency.getRepository())), HttpSender.Method.GET, uri));
            } catch (HttpSenderResponseException e) {
                onError.accept(new MavenDownloadingException(String.format("Unable to download dependency %s from %s. Response was %d%s",
                        coordinates(dependency), uri, e.getResponseCode(), ProxyStatus.render(e.getProxyStatus())), null,
                        dependency.getRequested().getGav()));
                return null;
            } catch (IOException e) {
                requests.markUnreachable(uri);
                throw new MavenDownloadingException("Unable to download dependency", e,
                        dependency.getRequested().getGav());
            } catch (RuntimeException e) {
                throw new MavenDownloadingException("Unable to download dependency",
                        e instanceof FailsafeException && e.getCause() != null ? e.getCause() : e,
                        dependency.getRequested().getGav());
            }
            return bodyStream;
        }, onError);
    }

    private static String coordinates(ResolvedDependency dependency) {
        return dependency.getGroupId() + ':' + dependency.getArtifactId() + ':' + dependency.getVersion() +
               (isNullOrEmpty(dependency.getClassifier()) ? "" : ":" + dependency.getClassifier());
    }

    /**
     * A resolved dependency's repository loses its credentials when it is serialized. This takes them from the
     * settings server with the same id, as POM downloads do.
     */
    private MavenRepository withServerCredentials(MavenRepository repository) {
        MavenSettings.Server server = serverIdToServer.get(repository.getId());
        return server == null ? repository :
                repository.withUsername(server.getUsername()).withPassword(server.getPassword());
    }
}
