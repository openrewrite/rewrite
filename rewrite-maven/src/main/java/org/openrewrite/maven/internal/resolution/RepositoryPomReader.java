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

import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.MavenPomCache;
import org.apache.maven.model.building.ModelSource;
import org.apache.maven.model.building.StringModelSource;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.resolution.ArtifactResolutionException;
import org.eclipse.aether.resolution.ArtifactResult;
import org.eclipse.aether.resolution.VersionRangeRequest;
import org.eclipse.aether.resolution.VersionRangeResolutionException;
import org.eclipse.aether.resolution.VersionRangeResult;
import org.eclipse.aether.resolution.VersionRequest;
import org.eclipse.aether.resolution.VersionResolutionException;
import org.eclipse.aether.resolution.VersionResult;
import org.eclipse.aether.transfer.ArtifactNotFoundException;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.eclipse.aether.version.Version;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.net.URI;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The pom-XML supply chain the model builder resolves parents and imported BOMs through. Given a GAV, it consults the
 * pom-bytes region of {@link MavenPomCache} (tri-state: a known-absent entry replays the not-found with no I/O), and on
 * a miss resolves the {@code .pom} through Maven Resolver's {@link RepositorySystem} (the {@code ArtifactResolver} path
 * over the private per-run scratch LRM, {@code HttpSenderTransporter} doing the byte transfer and 4xx/transfer
 * classification). Success populates the bytes region and, parse-through, the parsed-{@link Pom} region; the repository
 * that served each GAV is recorded so the mappers can attribute {@code gav → repository}.
 * <p>
 * Repository iteration mirrors {@code MavenPomDownloader.download}: each repository is keyed independently
 * ({@code ResolvedGroupArtifactVersion(repo.uri, g, a, v)}), so a warm hit or a cached negative is per-repository, and a
 * deterministic 4xx caches a negative while a transfer error never does.
 */
public class RepositoryPomReader {

    private final RepositorySystem system;
    private final RepositorySystemSession session;
    private final MavenPomCache pomCache;

    private final Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy = new ConcurrentHashMap<>();
    private final Map<GroupArtifactVersion, Map<MavenRepository, String>> responsesByGav = new ConcurrentHashMap<>();
    private final Set<GroupArtifactVersion> notFoundEverywhere = ConcurrentHashMap.newKeySet();

    public RepositoryPomReader(RepositorySystem system, RepositorySystemSession session, MavenPomCache pomCache) {
        this.system = system;
        this.session = session;
        this.pomCache = pomCache;
    }

    // A synthetic repository standing in for reactor-served poms so an imported reactor BOM is recorded in servedBy /
    // the pom regions exactly like a repository-resolved one (its identity never surfaces — bomGav renders g:a:v only).
    private static final MavenRepository REACTOR =
            new MavenRepository("reactor", "reactor:workspace", "true", "true", true, null, null, null, false);

    /** {@code gav → repository} that served it this run; empty for GAVs answered from the warm bytes region (no repo re-derived). */
    public Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy() {
        return servedBy;
    }

    /**
     * Record a reactor-served import BOM (bytes already model-version-ensured) into {@code servedBy} and the pom-bytes /
     * parsed-{@link Pom} regions so {@link BomGavAttributor} and {@link EffectivePomMapper}'s declaring-pom join treat it
     * uniformly with a repository-resolved BOM. The model builder reads the import from the {@code ModelSource}
     * {@link PomCacheModelResolver} returns; this only backs the mappers' cache lookups.
     */
    public void recordReactorServed(String groupId, String artifactId, String version, byte[] bytes) {
        ResolvedGroupArtifactVersion key =
                new ResolvedGroupArtifactVersion(REACTOR.getUri(), groupId, artifactId, version, null);
        servedBy.put(key, REACTOR);
        pomCache.putPomBytes(key, bytes);
        parseThrough(key, REACTOR, bytes);
    }

    /** The per-repository responses recorded for a GAV that failed to resolve, for {@link ModelBuildingErrors}. */
    public @Nullable Map<MavenRepository, String> responsesFor(GroupArtifactVersion gav) {
        return responsesByGav.get(gav);
    }

    /** Whether every repository answered that it does not have the POM of a GAV that failed to resolve. */
    public boolean isNotFoundEverywhere(GroupArtifactVersion gav) {
        return notFoundEverywhere.contains(gav);
    }

    RepositorySystemSession session() {
        return session;
    }

    /**
     * Resolve a pom to a {@link ModelSource}, walking {@code repositories} in order. The source is byte-backed (the
     * model builder reads bytes, not a {@link Path}; a repository pom needs no local file), so a warm hit is served with
     * no file I/O. A known-absent entry short-circuits that repository with no I/O; a miss is resolved through Maven
     * Resolver and cached (positive bytes + parse-through, or a 4xx negative).
     */
    public ModelSource resolvePom(String groupId, String artifactId, String version, List<MavenRepository> repositories)
            throws UnresolvableModelException {
        Map<MavenRepository, String> responses = new LinkedHashMap<>();
        List<String> attemptedUris = new ArrayList<>();
        boolean notFound = true;
        boolean snapshot = new DefaultArtifact(groupId, artifactId, "", "pom", version).isSnapshot();
        for (MavenRepository repo : repositories) {
            // Maven Resolver answers not found for a repository whose policy refuses the version, without a request.
            // That is no negative to cache, because the same URL can serve the version for another declaration.
            if ("false".equalsIgnoreCase(snapshot ? repo.getSnapshots() : repo.getReleases())) {
                responses.put(repo, snapshot ? "snapshots disabled" : "releases disabled");
                continue;
            }
            ResolvedGroupArtifactVersion key =
                    new ResolvedGroupArtifactVersion(repo.getUri(), groupId, artifactId, version, null);

            Optional<byte[]> cached = readBytes(key);
            if (cached != null) {
                if (cached.isPresent()) {
                    servedBy.put(key, repo);
                    return byteSource(groupId, artifactId, version, cached.get());
                }
                responses.put(repo, "not found (cached)");
                continue;
            }
            String url = pomUrl(repo, groupId, artifactId, version);
            attemptedUris.add(url);

            try {
                ArtifactResult result = resolveArtifact(repo, groupId, artifactId, version);
                File pomFile = result.getArtifact().getFile();
                byte[] bytes = Files.readAllBytes(pomFile.toPath());
                // A file repository (notably the local ~/.m2) only *serves* a jar-packaged artifact when its jar is
                // present and non-empty, mirroring MavenPomDownloader's local-repo gate. Otherwise skip it so
                // attribution falls through to the remote — a partially-populated ~/.m2 never rewrites the repository
                // attribution.
                if (isFileRepository(repo) && !jarPresentForJarPackaging(repo, groupId, artifactId, version, bytes)) {
                    responses.put(repo, "not found");
                    continue;
                }
                pomCache.putPomBytes(key, bytes);
                parseThrough(key, repo, bytes);
                servedBy.put(key, repo);
                return byteSource(groupId, artifactId, version, bytes);
            } catch (ArtifactResolutionException e) {
                if (isNotFound(e)) {
                    pomCache.putPomBytes(key, null); // deterministic 4xx → cache the negative
                    responses.put(repo, notFoundResponse(url));
                } else {
                    notFound = false;
                    responses.put(repo, rootMessage(e)); // transfer error → never cached
                }
            } catch (IOException e) {
                notFound = false;
                responses.put(repo, rootMessage(e));
            }
        }
        GroupArtifactVersion gav = new GroupArtifactVersion(groupId, artifactId, version);
        responsesByGav.put(gav, responses);
        if (notFound) {
            notFoundEverywhere.add(gav);
        }
        // The definitive pom-download failure: every repository declined. Mirrors MavenPomDownloader's event.
        notifyDownloadError(gav, attemptedUris);
        throw new UnresolvableModelException(
                "Could not resolve " + groupId + ":" + artifactId + ":" + version + " " + responses,
                groupId, artifactId, version);
    }

    private void notifyDownloadError(GroupArtifactVersion gav, List<String> attemptedUris) {
        Object cc = session.getConfigProperties().get(CollectContext.SESSION_KEY);
        if (cc instanceof CollectContext) {
            MavenExecutionContextView.view(((CollectContext) cc).getCtx())
                    .getResolutionListener().downloadError(gav, attemptedUris, null);
        }
    }

    // The status the repository answered, such as "HTTP 404", which Maven Resolver's not-found exception leaves out
    private String notFoundResponse(String url) {
        String response = FailedRequests.of(session).response(url);
        return response == null ? "not found" : response;
    }

    private static String pomUrl(MavenRepository repo, String groupId, String artifactId, String version) {
        return repo.getUri() + (repo.getUri().endsWith("/") ? "" : "/") +
                groupId.replace('.', '/') + '/' + artifactId + '/' + version + '/' +
                artifactId + '-' + version + ".pom";
    }

    /**
     * Resolve a {@code <parent>}/BOM version to a concrete version: a range (e.g. {@code [1.0,2.0)}) via Maven
     * Resolver's {@code VersionRangeResolver}, a {@code RELEASE}/{@code LATEST} metaversion (case-insensitive, as
     * rewrite-maven has always accepted them) via the {@code VersionResolver}/metadata path; a plain version is
     * returned unchanged with no I/O.
     */
    public String resolveHighestMatchingVersion(String groupId, String artifactId, String version,
                                                List<MavenRepository> repositories) throws UnresolvableModelException {
        if (isMetaVersion(version)) {
            return resolveMetaVersion(groupId, artifactId, version.toUpperCase(), repositories);
        }
        if (!isRange(version)) {
            return version;
        }
        VersionRangeRequest request = new VersionRangeRequest(
                new DefaultArtifact(groupId, artifactId, "", "pom", version), toRemote(repositories), "");
        try {
            VersionRangeResult result = system.resolveVersionRange(session, request);
            Version highest = result.getHighestVersion();
            if (highest == null) {
                throw new UnresolvableModelException(
                        "No versions available for " + groupId + ":" + artifactId + ":" + version,
                        groupId, artifactId, version);
            }
            return highest.toString();
        } catch (VersionRangeResolutionException e) {
            throw new UnresolvableModelException(e, groupId, artifactId, version);
        }
    }

    private String resolveMetaVersion(String groupId, String artifactId, String metaVersion,
                                      List<MavenRepository> repositories) throws UnresolvableModelException {
        VersionRequest request = new VersionRequest(
                new DefaultArtifact(groupId, artifactId, "", "pom", metaVersion), toRemote(repositories), "");
        try {
            VersionResult result = system.resolveVersion(session, request);
            if (result.getVersion() == null || isMetaVersion(result.getVersion())) {
                throw new UnresolvableModelException(
                        "No " + metaVersion + " version available for " + groupId + ":" + artifactId,
                        groupId, artifactId, metaVersion);
            }
            return result.getVersion();
        } catch (VersionResolutionException e) {
            throw new UnresolvableModelException(e, groupId, artifactId, metaVersion);
        }
    }

    @SuppressWarnings("OptionalAssignedToNull")
    private @Nullable Optional<byte[]> readBytes(ResolvedGroupArtifactVersion key) {
        try {
            return pomCache.getPomBytes(key);
        } catch (MavenDownloadingException e) {
            return null; // a cache read failure is treated as unknown and resolved fresh
        }
    }

    private static boolean isFileRepository(MavenRepository repo) {
        return repo.getUri().regionMatches(true, 0, "file:", 0, 5);
    }

    // Mirrors MavenPomDownloader's local/file-repo gate: a jar-packaged artifact (packaging null/jar/bundle) is only
    // resolvable from a file repo when a non-empty sibling jar exists; a pom/other-packaged artifact needs no jar.
    private static boolean jarPresentForJarPackaging(MavenRepository repo, String groupId, String artifactId,
                                                     String version, byte[] pomBytes) {
        String packaging = RawPom.parse(new ByteArrayInputStream(pomBytes), null).getPackaging();
        boolean jarLike = packaging == null || "jar".equals(packaging) || "bundle".equals(packaging);
        if (!jarLike) {
            return true;
        }
        File jar = fileRepoArtifact(repo, groupId, artifactId, version, ".jar");
        return jar != null && jar.isFile() && jar.length() > 0;
    }

    private static @Nullable File fileRepoArtifact(MavenRepository repo, String groupId, String artifactId,
                                                   String version, String extension) {
        String base = repo.getUri();
        if (!base.endsWith("/")) {
            base += "/";
        }
        try {
            return new File(URI.create(base + groupId.replace('.', '/') + '/' + artifactId + '/' + version + '/' +
                    artifactId + '-' + version + extension));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private void parseThrough(ResolvedGroupArtifactVersion key, MavenRepository repo, byte[] bytes) {
        Path inputPath = Paths.get(key.getGroupId(), key.getArtifactId(), key.getVersion());
        RawPom raw = RawPom.parse(new ByteArrayInputStream(bytes), null);
        pomCache.putPom(key, raw.toPom(inputPath, repo).withGav(key));
    }

    // A byte-backed ModelSource: the model builder reads its bytes directly, so a repository pom is served with no
    // FileInputStream and no scratch file (a repository parent/BOM legitimately has no local pomFile; the reactor path
    // is already served from a StringModelSource). Eliminates the per-resolution file write and the GC-reclaimable
    // FileInputStream the model reader opened on the materialized file.
    private static ModelSource byteSource(String groupId, String artifactId, String version, byte[] bytes) {
        return new StringModelSource(new String(bytes, StandardCharsets.UTF_8),
                groupId + ':' + artifactId + ':' + version);
    }

    private ArtifactResult resolveArtifact(MavenRepository repo, String groupId, String artifactId, String version)
            throws ArtifactResolutionException {
        ArtifactRequest request = new ArtifactRequest(
                new DefaultArtifact(groupId, artifactId, "", "pom", version),
                Collections.singletonList(toRemote(repo)), "");
        return system.resolveArtifact(session, request);
    }

    private List<RemoteRepository> toRemote(List<MavenRepository> repositories) {
        List<RemoteRepository> remotes = new ArrayList<>(repositories.size());
        for (MavenRepository repo : repositories) {
            remotes.add(toRemote(repo));
        }
        return remotes;
    }

    private RemoteRepository toRemote(MavenRepository repo) {
        RemoteRepository.Builder builder = new RemoteRepository.Builder(
                repo.getId() == null ? repo.getUri() : repo.getId(), "default", repo.getUri())
                .setReleasePolicy(policy(repo.getReleases()))
                .setSnapshotPolicy(policy(repo.getSnapshots()));
        if (repo.getUsername() != null && repo.getPassword() != null) {
            builder.setAuthentication(new AuthenticationBuilder()
                    .addUsername(repo.getUsername())
                    .addPassword(repo.getPassword())
                    .build());
        } else if (session.getAuthenticationSelector() != null) {
            // A repository a POM declares carries no credentials of its own; the session's come by its id
            builder.setAuthentication(session.getAuthenticationSelector().getAuthentication(builder.build()));
        }
        return builder.build();
    }

    // CHECKSUM_POLICY_IGNORE mirrors the session (rewrite never validated); ALWAYS because the scratch LRM is empty.
    private static RepositoryPolicy policy(@Nullable String enabled) {
        return new RepositoryPolicy(!"false".equalsIgnoreCase(enabled),
                RepositoryPolicy.UPDATE_POLICY_ALWAYS, RepositoryPolicy.CHECKSUM_POLICY_IGNORE);
    }

    private static boolean isNotFound(ArtifactResolutionException e) {
        if (e.getResult() != null) {
            for (Exception ex : e.getResult().getExceptions()) {
                for (Throwable t = ex; t != null; t = t.getCause()) {
                    if (t instanceof ArtifactNotFoundException) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isRange(String version) {
        return version.startsWith("[") || version.startsWith("(");
    }

    private static boolean isMetaVersion(String version) {
        return "RELEASE".equalsIgnoreCase(version) || "LATEST".equalsIgnoreCase(version);
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
