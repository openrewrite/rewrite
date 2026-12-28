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
import org.apache.maven.artifact.ArtifactUtils;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.impl.VersionRangeResolver;
import org.eclipse.aether.impl.VersionResolver;
import org.eclipse.aether.metadata.Metadata;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.resolution.VersionRangeRequest;
import org.eclipse.aether.resolution.VersionRangeResolutionException;
import org.eclipse.aether.resolution.VersionRangeResult;
import org.eclipse.aether.resolution.VersionRequest;
import org.eclipse.aether.resolution.VersionResolutionException;
import org.eclipse.aether.resolution.VersionResult;
import org.eclipse.aether.util.version.GenericVersionScheme;
import org.eclipse.aether.version.InvalidVersionSpecificationException;
import org.eclipse.aether.version.Version;
import org.eclipse.aether.version.VersionConstraint;
import org.eclipse.aether.version.VersionRange;
import org.eclipse.aether.version.VersionScheme;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.tree.MavenMetadata;

import java.io.IOException;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Resolves RELEASE, LATEST, snapshots and version ranges by the rules of Maven's {@code DefaultVersionResolver} and
 * {@code DefaultVersionRangeResolver}, which can only read metadata from a file.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class MetadataVersionResolver implements VersionResolver, VersionRangeResolver {

    private static final String RELEASE = "RELEASE";
    private static final String LATEST = "LATEST";
    private static final String SNAPSHOT = "SNAPSHOT";

    private static final DateTimeFormatter LAST_UPDATED =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private final RepositoryMetadataReader metadataReader;
    private final VersionScheme versionScheme = new GenericVersionScheme();

    @Override
    public VersionResult resolveVersion(RepositorySystemSession session, VersionRequest request)
            throws VersionResolutionException {
        Artifact artifact = request.getArtifact();
        String version = artifact.getVersion();
        VersionResult result = new VersionResult(request);
        if (!RELEASE.equals(version) && !LATEST.equals(version) && !version.endsWith(SNAPSHOT)) {
            return result.setVersion(version);
        }

        boolean snapshot = version.endsWith(SNAPSHOT);
        Metadata.Nature nature = snapshot ? Metadata.Nature.SNAPSHOT :
                RELEASE.equals(version) ? Metadata.Nature.RELEASE : Metadata.Nature.RELEASE_OR_SNAPSHOT;
        Map<String, Candidate> candidates = new HashMap<>();
        for (RepositoryMetadataReader.Result read : metadataReader.read(session, artifact.getGroupId(),
                artifact.getArtifactId(), snapshot ? version : null, nature, request.getRepositories())) {
            if (read.getException() != null) {
                result.addException(read.getException());
            }
            MavenMetadata.Versioning versioning = read.versioning();
            if (versioning == null) {
                continue;
            }
            try {
                validateVersions(versioning);
                addCandidates(candidates, artifact, versioning, read.getRepository());
            } catch (IOException e) {
                result.addException(e);
            }
        }

        if (snapshot) {
            Candidate build = candidates.get(snapshotKey(artifact.getClassifier(), artifact.getExtension()));
            Candidate latest = candidates.get(SNAPSHOT);
            // A repository that lists no build per file still says which build is its latest
            if (build == null || latest != null && latest.isNewerThan(build) && latest.getRepository() != build.getRepository()) {
                build = latest;
            }
            if (build == null) {
                return result.setVersion(version);
            }
            return result.setVersion(build.getVersion()).setRepository(build.getRepository());
        }

        Candidate chosen = candidates.get(version);
        if (chosen == null) {
            chosen = candidates.get(RELEASE);
        }
        if (chosen == null) {
            throw new VersionResolutionException(result);
        }
        result.setVersion(chosen.getVersion()).setRepository(chosen.getRepository());
        if (LATEST.equals(version) && chosen.getVersion().endsWith(SNAPSHOT)) {
            VersionResult build = resolveVersion(session, new VersionRequest(artifact.setVersion(chosen.getVersion()),
                    Collections.singletonList(chosen.getRepository()), request.getRequestContext()));
            result.setVersion(build.getVersion()).setRepository(build.getRepository());
            build.getExceptions().forEach(result::addException);
        }
        return result;
    }

    private static void addCandidates(Map<String, Candidate> candidates, Artifact artifact,
                                      MavenMetadata.Versioning versioning, RemoteRepository repository) {
        String lastUpdated = versioning.getLastUpdated() == null ? "" : LAST_UPDATED.format(versioning.getLastUpdated());
        addCandidate(candidates, RELEASE, versioning.getRelease(), lastUpdated, repository);
        addCandidate(candidates, LATEST, versioning.getLatest(), lastUpdated, repository);

        List<MavenMetadata.SnapshotVersion> builds = versioning.getSnapshotVersions();
        if (builds != null && !builds.isEmpty()) {
            for (MavenMetadata.SnapshotVersion build : builds) {
                addCandidate(candidates, snapshotKey(build.getClassifier(), build.getExtension()), build.getValue(),
                        build.getUpdated() == null ? "" : build.getUpdated(), repository);
            }
        } else if (versioning.getSnapshot() != null) {
            MavenMetadata.Snapshot latest = versioning.getSnapshot();
            String version = artifact.getVersion();
            if (latest.getTimestamp() != null && buildNumber(latest) > 0) {
                version = version.substring(0, version.length() - SNAPSHOT.length()) +
                          latest.getTimestamp() + '-' + buildNumber(latest);
            }
            addCandidate(candidates, SNAPSHOT, version, lastUpdated, repository);
        }
    }

    private static void addCandidate(Map<String, Candidate> candidates, String key, @Nullable String version,
                                     String updated, RemoteRepository repository) {
        if (version != null && !version.isEmpty()) {
            candidates.merge(key, new Candidate(version, updated, repository),
                    (known, added) -> added.isNewerThan(known) ? added : known);
        }
    }

    private static String snapshotKey(@Nullable String classifier, @Nullable String extension) {
        return SNAPSHOT + (classifier == null ? "" : classifier) + ':' + (extension == null ? "" : extension);
    }

    private static int buildNumber(MavenMetadata.Snapshot snapshot) {
        try {
            return snapshot.getBuildNumber() == null ? 0 : Integer.parseInt(snapshot.getBuildNumber().trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Value
    private static class Candidate {
        String version;
        String updated;
        RemoteRepository repository;

        boolean isNewerThan(Candidate other) {
            return updated.compareTo(other.updated) > 0;
        }
    }

    @Override
    public VersionRangeResult resolveVersionRange(RepositorySystemSession session, VersionRangeRequest request)
            throws VersionRangeResolutionException {
        VersionRangeResult result = new VersionRangeResult(request);
        VersionConstraint constraint;
        try {
            constraint = versionScheme.parseVersionConstraint(request.getArtifact().getVersion());
        } catch (InvalidVersionSpecificationException e) {
            result.addException(e);
            throw new VersionRangeResolutionException(result);
        }
        result.setVersionConstraint(constraint);
        VersionRange range = constraint.getRange();
        if (range == null) {
            return result.addVersion(constraint.getVersion());
        }
        if (range.getLowerBound() != null && range.getLowerBound().equals(range.getUpperBound())) {
            return result.addVersion(range.getLowerBound().getVersion());
        }

        Map<String, RemoteRepository> repositoryByVersion = new LinkedHashMap<>();
        for (RepositoryMetadataReader.Result read : metadataReader.read(session, request.getArtifact().getGroupId(),
                request.getArtifact().getArtifactId(), null, request.getNature(), request.getRepositories())) {
            if (read.getException() != null) {
                result.addException(read.getException());
            }
            MavenMetadata.Versioning versioning = read.versioning();
            if (versioning == null || versioning.getVersions() == null) {
                continue;
            }
            try {
                validateVersions(versioning);
            } catch (IOException e) {
                result.addException(e);
                continue;
            }
            for (String version : versioning.getVersions()) {
                if (read.getRepository().getPolicy(ArtifactUtils.isSnapshot(version)).isEnabled()) {
                    repositoryByVersion.putIfAbsent(version, read.getRepository());
                }
            }
        }

        List<Version> versions = new ArrayList<>();
        repositoryByVersion.forEach((v, repository) -> {
            try {
                Version version = versionScheme.parseVersion(v);
                if (constraint.containsVersion(version)) {
                    versions.add(version);
                    result.setRepository(version, repository);
                }
            } catch (InvalidVersionSpecificationException e) {
                result.addException(e);
            }
        });
        Collections.sort(versions);
        return result.setVersions(versions);
    }

    /**
     * As in Maven, a version from a repository must not be able to change the URL it ends up in.
     */
    private static void validateVersions(MavenMetadata.Versioning versioning) throws IOException {
        validateVersion(versioning.getLatest());
        validateVersion(versioning.getRelease());
        if (versioning.getVersions() != null) {
            for (String version : versioning.getVersions()) {
                validateVersion(version);
            }
        }
        if (versioning.getSnapshotVersions() != null) {
            for (MavenMetadata.SnapshotVersion build : versioning.getSnapshotVersions()) {
                validateVersion(build.getValue());
            }
        }
        if (versioning.getSnapshot() != null) {
            validateVersion(versioning.getSnapshot().getTimestamp());
        }
    }

    private static void validateVersion(@Nullable String version) throws IOException {
        if (version != null && ("..".equals(version) ||
                version.chars().anyMatch(c -> c == '/' || c == '\\' || c == ':' || Character.isISOControl(c)))) {
            throw new IOException("Metadata contains an invalid version token: '" + version + "'");
        }
    }
}
