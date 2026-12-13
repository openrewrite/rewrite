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
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.MavenDownloadingException;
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
import org.openrewrite.maven.tree.ResolutionEventListener;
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
 * Reads the pom XML of parents and imported BOMs for the model builder. It checks {@link MavenPomCache} first, then
 * downloads the pom with Maven Resolver and caches its bytes and parsed {@link Pom}. It records which repository served
 * each pom. A "not found" answer is cached for each repository, but a network error never is.
 */
@RequiredArgsConstructor
public class RepositoryPomReader {

    private final RepositorySystem system;
    @Getter(AccessLevel.PACKAGE)
    private final RepositorySystemSession session;
    private final MavenPomCache pomCache;

    /** The repository that served each pom in this build. */
    @Getter
    private final Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy = new ConcurrentHashMap<>();
    /** Raw XML bytes of reactor poms served in this build, kept off the shared {@link MavenPomCache}. */
    @Getter
    private final Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes = new ConcurrentHashMap<>();
    /** Parsed {@link Pom}s of reactor poms served in this build, kept off the shared {@link MavenPomCache}. */
    @Getter
    private final Map<ResolvedGroupArtifactVersion, Pom> reactorPoms = new ConcurrentHashMap<>();
    private final Map<GroupArtifactVersion, Map<MavenRepository, String>> responsesByGav = new ConcurrentHashMap<>();
    private final Set<GroupArtifactVersion> notFoundEverywhere = ConcurrentHashMap.newKeySet();

    // Stands in for the project itself, so a BOM imported from a project module is recorded like a downloaded one.
    private static final MavenRepository REACTOR =
            new MavenRepository("reactor", "reactor:workspace", "true", "true", true, null, null, null, false);

    /**
     * Records a BOM or module served from the reactor, kept in memory for this build rather than written to the
     * shared {@link MavenPomCache} (which may be shared across runs, projects, or persisted to disk).
     */
    public void recordReactorServed(String groupId, String artifactId, String version, byte[] bytes) {
        ResolvedGroupArtifactVersion key =
                new ResolvedGroupArtifactVersion(REACTOR.getUri(), groupId, artifactId, version, null);
        servedBy.put(key, REACTOR);
        reactorPomBytes.put(key, bytes);
        Path inputPath = Paths.get(key.getGroupId(), key.getArtifactId(), key.getVersion());
        RawPom raw = RawPom.parse(new ByteArrayInputStream(bytes), null);
        reactorPoms.put(key, raw.toPom(inputPath, REACTOR).withGav(key));
    }

    /** What each repository answered for a GAV that failed to resolve, used by {@link ModelBuildingErrors}. */
    public @Nullable Map<MavenRepository, String> responsesFor(GroupArtifactVersion gav) {
        return responsesByGav.get(gav);
    }

    /** Whether every repository said it does not have the pom of a GAV that failed to resolve. */
    public boolean isNotFoundEverywhere(GroupArtifactVersion gav) {
        return notFoundEverywhere.contains(gav);
    }

    /**
     * Returns the pom from the first repository that has it. A cached pom or a cached "not found" answer needs no
     * download.
     */
    public ModelSource resolvePom(String groupId, String artifactId, String version, List<MavenRepository> repositories)
            throws UnresolvableModelException {
        GroupArtifactVersion gav = new GroupArtifactVersion(groupId, artifactId, version);
        ResolutionEventListener listener = listener();
        listener.download(gav);
        Map<MavenRepository, String> responses = new LinkedHashMap<>();
        List<String> attemptedUris = new ArrayList<>();
        boolean notFound = true;
        boolean snapshot = new DefaultArtifact(groupId, artifactId, "", "pom", version).isSnapshot();
        for (MavenRepository repo : repositories) {
            listener.repository(repo, null);
            // Skip a repository whose policy refuses this version. Don't cache that as not found, because the same
            // URL may allow the version when another pom declares it.
            if ("false".equalsIgnoreCase(snapshot ? repo.getSnapshots() : repo.getReleases())) {
                responses.put(repo, snapshot ? "snapshots disabled" : "releases disabled");
                continue;
            }
            ResolvedGroupArtifactVersion key = new ResolvedGroupArtifactVersion(repo.getUri(), groupId, artifactId,
                    version, timestampedBuild(repo, groupId, artifactId, version));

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
                // A file repository like ~/.m2 serves a jar artifact only when its jar is there too. Otherwise a
                // remote repository gets the credit.
                if (isFileRepository(repo) && !jarPresentForJarPackaging(repo, groupId, artifactId, version, bytes)) {
                    responses.put(repo, "not found");
                    continue;
                }
                pomCache.putPomBytes(key, bytes);
                parseThrough(key, repo, bytes);
                servedBy.put(key, repo);
                listener.downloadSuccess(key, null);
                return byteSource(groupId, artifactId, version, bytes);
            } catch (ArtifactResolutionException e) {
                if (isNotFound(e)) {
                    pomCache.putPomBytes(key, null); // a "not found" answer is cached
                    responses.put(repo, notFoundResponse(url));
                } else {
                    notFound = false;
                    // a network error is never cached
                    responses.put(repo, failureResponse(repo, groupId, artifactId, version, e));
                }
            } catch (IOException e) {
                notFound = false;
                responses.put(repo, rootMessage(e));
            }
        }
        responsesByGav.put(gav, responses);
        if (notFound) {
            notFoundEverywhere.add(gav);
        }
        listener.downloadError(gav, attemptedUris, null);
        throw new UnresolvableModelException(
                "Could not resolve " + groupId + ":" + artifactId + ":" + version + " " + responses,
                groupId, artifactId, version);
    }

    // A snapshot's pom is cached under its timestamped build, so a newer build never gets an older build's pom. A pom
    // cache may keep poms but not metadata, so this reads the metadata even when the pom is cached. A snapshot without
    // metadata, like one in ~/.m2, has no timestamped build.
    private @Nullable String timestampedBuild(MavenRepository repo, String groupId, String artifactId, String version) {
        if (!version.endsWith("-SNAPSHOT")) {
            return null;
        }
        try {
            String build = system.resolveVersion(session, new VersionRequest(
                    new DefaultArtifact(groupId, artifactId, "", "pom", version),
                    Collections.singletonList(toRemote(repo)), "")).getVersion();
            return version.equals(build) ? null : build;
        } catch (VersionResolutionException e) {
            return null;
        }
    }

    private ResolutionEventListener listener() {
        ResolverSettings settings = ResolverSettings.from(session);
        return settings == null ? ResolutionEventListener.NOOP : settings.listener();
    }

    // The status the repository answered, such as "HTTP 404". Maven Resolver's not-found error leaves it out.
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
     * Turns a parent or BOM version range, or {@code RELEASE} or {@code LATEST}, into a concrete version. A plain
     * version is returned as it is.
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
            return null; // a failed cache read counts as a miss
        }
    }

    private static boolean isFileRepository(MavenRepository repo) {
        return repo.getUri().regionMatches(true, 0, "file:", 0, 5);
    }

    // A jar or bundle artifact needs a non-empty jar next to its pom. Other packagings need no jar.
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

    // The model builder reads these bytes directly, so no file is written or opened.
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
            // A repository declared in a pom has no credentials of its own, so look them up by its id.
            builder.setAuthentication(session.getAuthenticationSelector().getAuthentication(builder.build()));
        }
        return builder.build();
    }

    // Ignore checksums, as the session does. Always update, because the local repository starts empty.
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

    // RELEASE, LATEST and snapshots are read from maven-metadata.xml first. When that request failed, its status, like
    // "HTTP 401", says more than Maven Resolver's message about its own local repository.
    private String failureResponse(MavenRepository repo, String groupId, String artifactId, String version,
                                   Exception e) {
        String artifactUrl = repo.getUri() + (repo.getUri().endsWith("/") ? "" : "/") +
                groupId.replace('.', '/') + '/' + artifactId + '/';
        FailedRequests failed = FailedRequests.of(session);
        for (String metadataUrl : Arrays.asList(artifactUrl + "maven-metadata.xml",
                artifactUrl + version + "/maven-metadata.xml")) {
            String response = failed.response(metadataUrl);
            if (response != null) {
                return response;
            }
        }
        return rootMessage(e);
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
