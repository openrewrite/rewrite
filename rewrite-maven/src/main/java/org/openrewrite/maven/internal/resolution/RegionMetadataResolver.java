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
import org.jspecify.annotations.Nullable;
import org.openrewrite.Checksum;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.impl.MetadataResolver;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.MetadataRequest;
import org.eclipse.aether.resolution.MetadataResult;
import org.eclipse.aether.transfer.MetadataNotFoundException;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenMetadata;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Serves Maven Resolver's metadata reads from {@link MavenPomCache}, the same way {@link RepositoryPomReader} serves
 * poms. A cached entry is written to a local {@code maven-metadata.xml} for the version resolver to read. A miss goes
 * to Maven Resolver, and its answer is cached. Pinned snapshots never get here, because {@link PinnedVersionResolver}
 * answers them first.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class RegionMetadataResolver implements MetadataResolver {

    private static final DateTimeFormatter LAST_UPDATED =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private final MetadataResolver delegate;

    // Repositories that refused a directory listing, which are not asked again. Listings run one at a time per
    // repository, so other threads see a refusal before they send their own request.
    private final Set<String> derivationDisabled = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, Object> derivationLocks = new ConcurrentHashMap<>();
    private final Map<Path, File> materialized = new ConcurrentHashMap<>();

    @Override
    public List<MetadataResult> resolveMetadata(RepositorySystemSession session,
                                                Collection<? extends MetadataRequest> requests) {
        MavenPomCache cache = CollectContext.from(session).getPomCache();
        Path scratch = CollectContext.from(session).getMaterializeDir();

        List<MetadataResult> results = new ArrayList<>(requests.size());
        List<MetadataRequest> misses = new ArrayList<>();
        List<Integer> missSlots = new ArrayList<>();

        for (MetadataRequest request : requests) {
            URI repo = repoUri(request);
            if (repo == null) { // local repository metadata is not cached
                results.add(null);
                missSlots.add(results.size() - 1);
                misses.add(request);
                continue;
            }
            GroupArtifactVersion gav = keyFor(request.getMetadata());
            Optional<MavenMetadata> region = cache.getMavenMetadata(repo, gav);
            if (region == null) {
                results.add(null);
                missSlots.add(results.size() - 1);
                misses.add(request);
            } else if (region.isPresent()) {
                results.add(hit(request, region.get(), scratch));
            } else {
                results.add(absent(request));
            }
        }

        if (!misses.isEmpty()) {
            List<MetadataResult> delegated = delegate.resolveMetadata(session, misses);
            for (int i = 0; i < delegated.size(); i++) {
                MetadataResult r = delegated.get(i);
                MetadataResult derived = deriveIfMissing(session, cache, scratch, misses.get(i), r);
                if (derived != null) {
                    results.set(missSlots.get(i), derived);
                } else {
                    results.set(missSlots.get(i), r);
                    store(cache, misses.get(i), r);
                }
            }
        }
        return results;
    }

    /**
     * When {@code maven-metadata.xml} is missing and no version was asked for, reads the versions from the
     * repository's HTML directory listing. It only runs where Maven would fail, and its result is cached.
     */
    private @Nullable MetadataResult deriveIfMissing(RepositorySystemSession session, MavenPomCache cache,
                                                     Path scratch, MetadataRequest request, MetadataResult result) {
        Exception exception = result.getException();
        if (exception == null || !rootedIn(exception, MetadataNotFoundException.class)) {
            return null;
        }
        Metadata metadata = request.getMetadata();
        URI repoUri = repoUri(request);
        if (repoUri == null || metadata.getVersion() != null && !metadata.getVersion().isEmpty()) {
            return null;
        }
        String scheme = repoUri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            return null;
        }
        String base = repoUri.toString().endsWith("/") ? repoUri.toString() : repoUri + "/";
        MavenRepository requestRepo = requestRepository(session, base);
        if (requestRepo != null && Boolean.FALSE.equals(requestRepo.getDeriveMetadataIfMissing())) {
            return null;
        }
        ResolverSettings settings = ResolverSettings.from(session);
        if (settings == null) {
            return null;
        }
        String indexUrl = base + metadata.getGroupId().replace('.', '/') + '/' + metadata.getArtifactId() + '/';
        MavenMetadata.Versioning versioning;
        synchronized (derivationLocks.computeIfAbsent(base, k -> new Object())) {
            if (derivationDisabled.contains(base)) {
                return null;
            }
            versioning = scrape(settings.getRepositoryRequests(),
                    requestRepo != null ? requestRepo : MavenRepository.builder().uri(base).build(), base, indexUrl);
        }
        if (versioning == null) {
            return null;
        }
        MavenMetadata derived = new MavenMetadata(versioning);
        cache.putMavenMetadata(repoUri, keyFor(metadata), derived);
        return hit(request, derived, scratch);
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
        for (MavenRepository repo : CollectContext.from(session).getRequestRepositories()) {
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

    private MetadataResult hit(MetadataRequest request, MavenMetadata md, Path scratch) {
        Metadata metadata = request.getMetadata();
        File file = materialize(scratch, request, toXml(metadata, md));
        return new MetadataResult(request).setMetadata(metadata.setFile(file)).setUpdated(true);
    }

    private static MetadataResult absent(MetadataRequest request) {
        return new MetadataResult(request).setException(
                new MetadataNotFoundException(request.getMetadata(), request.getRepository()));
    }

    private void store(MavenPomCache cache, MetadataRequest request, MetadataResult result) {
        URI repo = repoUri(request);
        if (repo == null) {
            return;
        }
        GroupArtifactVersion gav = keyFor(request.getMetadata());
        Exception exception = result.getException();
        if (exception != null) {
            // A "not found" answer is cached, and so is a refusal like a 401, as MavenPomDownloader caches it. Then
            // nothing in this run asks that repository again. A network error is not cached.
            if (rootedIn(exception, MetadataNotFoundException.class) || refused(exception)) {
                cache.putMavenMetadata(repo, gav, null);
            }
            return;
        }
        File file = result.getMetadata() == null ? null : result.getMetadata().getFile();
        if (file == null || !file.isFile()) {
            return;
        }
        try {
            MavenMetadata parsed = MavenMetadata.parse(Files.readAllBytes(file.toPath()));
            if (parsed != null) {
                cache.putMavenMetadata(repo, gav, parsed);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static @Nullable URI repoUri(MetadataRequest request) {
        RemoteRepository repo = request.getRepository();
        return repo == null ? null : URI.create(repo.getUrl());
    }

    // Artifact-level metadata has a null version, and snapshot metadata has the base version. Maven Resolver uses an
    // empty string for a missing version.
    private static GroupArtifactVersion keyFor(Metadata metadata) {
        String version = metadata.getVersion();
        return new GroupArtifactVersion(metadata.getGroupId(), metadata.getArtifactId(),
                version == null || version.isEmpty() ? null : version);
    }

    // Collector threads read these files while others materialize the same metadata. Each path is written once, by
    // an atomic move, and never replaced: on Windows, opening a file while it is being replaced fails.
    private File materialize(Path scratch, MetadataRequest request, byte[] bytes) {
        Metadata m = request.getMetadata();
        String repoId = request.getRepository() == null ? "local" : request.getRepository().getId();
        Path dir = scratch.resolve("metadata").resolve(repoId)
                .resolve(m.getGroupId()).resolve(m.getArtifactId())
                .resolve(m.getVersion() == null || m.getVersion().isEmpty() ? "" : m.getVersion());
        Path file = dir.resolve("maven-metadata-" + contentHash(bytes) + ".xml");
        return materialized.computeIfAbsent(file, f -> {
            if (Files.isRegularFile(f)) {
                return f.toFile();
            }
            try {
                Files.createDirectories(dir);
                Path tmp = Files.createTempFile(dir, "maven-metadata", ".tmp");
                try {
                    Files.write(tmp, bytes);
                    Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE);
                } finally {
                    tmp.toFile().delete();
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return f.toFile();
        });
    }

    // 64 bits are plenty for the few contents one directory sees, and keep the path short on Windows
    private static String contentHash(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return new Checksum("SHA-256", digest).getHexValue().substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // Writes a small maven-metadata.xml with only the fields the version resolver reads.
    private static byte[] toXml(Metadata coords, MavenMetadata md) {
        StringBuilder sb = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<metadata>\n");
        element(sb, "groupId", coords.getGroupId());
        element(sb, "artifactId", coords.getArtifactId());
        if (coords.getVersion() != null && !coords.getVersion().isEmpty()) {
            element(sb, "version", coords.getVersion());
        }
        MavenMetadata.Versioning v = md.getVersioning();
        if (v != null) {
            sb.append("  <versioning>\n");
            element(sb, "latest", v.getLatest());
            element(sb, "release", v.getRelease());
            if (v.getSnapshot() != null) {
                sb.append("    <snapshot>\n");
                element(sb, "timestamp", v.getSnapshot().getTimestamp());
                element(sb, "buildNumber", v.getSnapshot().getBuildNumber());
                sb.append("    </snapshot>\n");
            }
            if (v.getVersions() != null && !v.getVersions().isEmpty()) {
                sb.append("    <versions>\n");
                for (String ver : v.getVersions()) {
                    element(sb, "version", ver);
                }
                sb.append("    </versions>\n");
            }
            if (v.getSnapshotVersions() != null && !v.getSnapshotVersions().isEmpty()) {
                sb.append("    <snapshotVersions>\n");
                for (MavenMetadata.SnapshotVersion sv : v.getSnapshotVersions()) {
                    sb.append("      <snapshotVersion>\n");
                    element(sb, "classifier", sv.getClassifier());
                    element(sb, "extension", sv.getExtension());
                    element(sb, "value", sv.getValue());
                    element(sb, "updated", sv.getUpdated());
                    sb.append("      </snapshotVersion>\n");
                }
                sb.append("    </snapshotVersions>\n");
            }
            if (v.getLastUpdated() != null) {
                element(sb, "lastUpdated", LAST_UPDATED.format(v.getLastUpdated()));
            }
            sb.append("  </versioning>\n");
        }
        sb.append("</metadata>\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void element(StringBuilder sb, String name, @Nullable String value) {
        if (value != null) {
            sb.append("    <").append(name).append('>').append(value).append("</").append(name).append(">\n");
        }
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

    private static boolean rootedIn(Throwable t, Class<? extends Throwable> type) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (type.isInstance(c)) {
                return true;
            }
        }
        return false;
    }
}
