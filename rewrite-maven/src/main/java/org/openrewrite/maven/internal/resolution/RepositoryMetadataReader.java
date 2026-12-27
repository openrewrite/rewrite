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
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.metadata.DefaultMetadata;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.transfer.MetadataNotFoundException;
import org.eclipse.aether.transfer.MetadataTransferException;
import org.eclipse.aether.util.concurrency.RunnableErrorForwarder;
import org.eclipse.aether.util.concurrency.SmartExecutor;
import org.eclipse.aether.util.concurrency.SmartExecutorUtils;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenMetadata;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads {@code maven-metadata.xml} through {@link MavenPomCache}, the same way {@link RepositoryPomReader} reads poms.
 * Pinned snapshots never get here, because {@link PinnedVersionResolver} answers them first.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class RepositoryMetadataReader {

    // As many as Maven Resolver uses by default
    private static final int THREADS = 4;

    private final RepositoryFiles files;

    // Repositories that refused a directory listing, which are not asked again. Listings run one at a time per
    // repository, so other threads see a refusal before they send their own request.
    private final Set<String> derivationDisabled = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Object> derivationLocks = new ConcurrentHashMap<>();

    /**
     * What one repository answered. It has neither metadata nor an exception when the file is empty.
     */
    @Value
    static class Result {
        RemoteRepository repository;

        @Nullable
        MavenMetadata metadata;

        @Nullable
        Exception exception;

        MavenMetadata.@Nullable Versioning versioning() {
            return metadata == null ? null : metadata.getVersioning();
        }
    }

    /**
     * @param version A snapshot version, or null for the metadata that lists every version.
     * @param nature  Repositories whose policies allow none of these versions are left out.
     */
    List<Result> read(RepositorySystemSession session, String groupId, String artifactId, @Nullable String version,
                      Metadata.Nature nature, List<RemoteRepository> repositories) {
        Metadata metadata = new DefaultMetadata(groupId, artifactId, version == null ? "" : version,
                "maven-metadata.xml", nature);
        GroupArtifactVersion gav = new GroupArtifactVersion(groupId, artifactId, version);
        Map<RemoteRepository, Result> results = new LinkedHashMap<>();
        List<RemoteRepository> misses = new ArrayList<>();
        for (RemoteRepository repository : repositories) {
            if (!isEnabled(repository, nature)) {
                continue;
            }
            Optional<MavenMetadata> cached = cached(session, repository, gav);
            if (cached == null) {
                misses.add(repository);
                results.put(repository, new Result(repository, null, null)); // keeps the order of the repositories
            } else {
                results.put(repository, new Result(repository, cached.orElse(null),
                        cached.isPresent() ? null : new MetadataNotFoundException(metadata, repository)));
            }
        }
        if (!misses.isEmpty()) {
            Map<RemoteRepository, Result> downloaded = new ConcurrentHashMap<>();
            try (SmartExecutor executor = SmartExecutorUtils.newSmartExecutor(misses.size(), THREADS,
                    getClass().getSimpleName() + "-")) {
                RunnableErrorForwarder errors = new RunnableErrorForwarder();
                for (RemoteRepository repository : misses) {
                    executor.submit(errors.wrap(() -> downloaded.put(repository, download(session, repository, metadata))));
                }
                errors.await();
            }
            for (RemoteRepository repository : misses) {
                Result result = downloaded.get(repository);
                Exception exception = result.getException();
                if (version == null && exception instanceof MetadataNotFoundException) {
                    MavenMetadata derived = derive(session, repository, groupId, artifactId);
                    if (derived != null) {
                        result = new Result(repository, derived, null);
                        exception = null;
                    }
                }
                // A "not found" answer is cached, and so is a refusal like a 401, as MavenPomDownloader caches it.
                // Then nothing in this run asks that repository again. A network error is not cached.
                if (result.getMetadata() != null || exception instanceof MetadataNotFoundException ||
                    exception != null && refused(exception)) {
                    cache(session, repository, gav, result.getMetadata());
                }
                results.put(repository, result);
            }
        }
        return new ArrayList<>(results.values());
    }

    private static boolean isEnabled(RemoteRepository repository, Metadata.Nature nature) {
        return nature != Metadata.Nature.SNAPSHOT && repository.getPolicy(false).isEnabled() ||
               nature != Metadata.Nature.RELEASE && repository.getPolicy(true).isEnabled();
    }

    private Result download(RepositorySystemSession session, RemoteRepository repository, Metadata metadata) {
        try {
            return new Result(repository, MavenMetadata.parse(files.read(session, repository, metadata)), null);
        } catch (FileNotFoundException e) {
            return new Result(repository, null, new MetadataNotFoundException(metadata, repository, e.getMessage(), e));
        } catch (IOException e) {
            return new Result(repository, null, new MetadataTransferException(metadata, repository, e));
        }
    }

    // Some pom caches don't keep metadata, so the session's cache keeps it too
    @SuppressWarnings("OptionalAssignedToNull")
    private static @Nullable Optional<MavenMetadata> cached(RepositorySystemSession session, RemoteRepository repository,
                                                            GroupArtifactVersion gav) {
        URI uri = URI.create(repository.getUrl());
        Optional<MavenMetadata> cached = pomCache(session).getMavenMetadata(uri, gav);
        //noinspection unchecked
        return cached != null || session.getCache() == null ? cached :
                (Optional<MavenMetadata>) session.getCache().get(session, new SessionCacheKey(uri, gav));
    }

    private static void cache(RepositorySystemSession session, RemoteRepository repository, GroupArtifactVersion gav,
                              @Nullable MavenMetadata metadata) {
        URI uri = URI.create(repository.getUrl());
        pomCache(session).putMavenMetadata(uri, gav, metadata);
        if (session.getCache() != null) {
            session.getCache().put(session, new SessionCacheKey(uri, gav), Optional.ofNullable(metadata));
        }
    }

    @Value
    private static class SessionCacheKey {
        URI repository;
        GroupArtifactVersion gav;
    }

    private static MavenPomCache pomCache(RepositorySystemSession session) {
        return settings(session).pomCache();
    }

    private static ResolverSettings settings(RepositorySystemSession session) {
        ResolverSettings settings = ResolverSettings.from(session);
        if (settings == null) {
            throw new IllegalStateException("no ResolverSettings in session config property '" + ResolverSettings.SESSION_KEY + "'");
        }
        return settings;
    }

    /**
     * When {@code maven-metadata.xml} is missing and no version was asked for, reads the versions from the
     * repository's HTML directory listing. It only runs where Maven would fail, and its result is cached.
     */
    private @Nullable MavenMetadata derive(RepositorySystemSession session, RemoteRepository repository,
                                           String groupId, String artifactId) {
        String protocol = repository.getProtocol();
        if (!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol)) {
            return null;
        }
        String base = repository.getUrl().endsWith("/") ? repository.getUrl() : repository.getUrl() + "/";
        MavenRepository requestRepo = requestRepository(session, base);
        if (requestRepo != null && Boolean.FALSE.equals(requestRepo.getDeriveMetadataIfMissing())) {
            return null;
        }
        String indexUrl = base + groupId.replace('.', '/') + '/' + artifactId + '/';
        MavenMetadata.Versioning versioning;
        synchronized (derivationLocks.computeIfAbsent(base, k -> new Object())) {
            if (derivationDisabled.contains(base)) {
                return null;
            }
            versioning = scrape(settings(session).getRepositoryRequests(),
                    requestRepo != null ? requestRepo : MavenRepository.builder().uri(base).build(), base, indexUrl);
        }
        return versioning == null ? null : new MavenMetadata(versioning);
    }

    private MavenMetadata.@Nullable Versioning scrape(MavenRepositoryRequests requests, MavenRepository repo,
                                                      String base, String indexUrl) {
        try {
            byte[] body = requests.send(repo, HttpSender.Method.GET, indexUrl);
            return htmlIndexToVersioning(new String(body, StandardCharsets.UTF_8), indexUrl);
        } catch (HttpSenderResponseException e) {
            Integer code = e.getResponseCode();
            if (code != null && code != 404 && e.isClientSideException()) {
                derivationDisabled.add(base);
            }
            return null;
        } catch (IOException | RuntimeException e) {
            return null; // a network error does not stop later listings
        }
    }

    private static @Nullable MavenRepository requestRepository(RepositorySystemSession session, String base) {
        Object collect = session.getConfigProperties().get(CollectContext.SESSION_KEY);
        List<MavenRepository> repositories = collect instanceof CollectContext ?
                ((CollectContext) collect).getRequestRepositories() : settings(session).configuredRepositories();
        for (MavenRepository repo : repositories) {
            String uri = repo.getUri().endsWith("/") ? repo.getUri() : repo.getUri() + "/";
            if (uri.equals(base)) {
                return repo;
            }
        }
        return null;
    }

    // Each link that ends in "/", other than "../", is a version directory.
    private static MavenMetadata.@Nullable Versioning htmlIndexToVersioning(String responseBody, String uri) {
        List<String> versions = new ArrayList<>();
        int start = responseBody.indexOf("<a href=\"");
        while (start > 0) {
            start += 9;
            int end = responseBody.indexOf("\"", start);
            if (end < 0) {
                break;
            }
            String href = responseBody.substring(start, end).trim();
            if (!href.startsWith("../") && href.endsWith("/")) {
                versions.add(hrefToVersion(href, uri));
            }
            start = responseBody.indexOf("<a href=\"", end);
        }
        return versions.isEmpty() ? null : new MavenMetadata.Versioning(versions, null, null, null, null, null);
    }

    private static String hrefToVersion(String href, String rootUri) {
        String version = href.startsWith(rootUri) ? href.substring(rootUri.length()) : href;
        return version.endsWith("/") ? version.substring(0, version.length() - 1) : version;
    }

    // A 4xx answer that asking again would not change
    private static boolean refused(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof HttpSenderResponseException) {
                return ((HttpSenderResponseException) c).isClientSideException();
            }
        }
        return false;
    }
}
