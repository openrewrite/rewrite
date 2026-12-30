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
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.impl.VersionResolver;
import org.eclipse.aether.resolution.VersionRequest;
import org.eclipse.aether.resolution.VersionResolutionException;
import org.eclipse.aether.resolution.VersionResult;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

/**
 * Resolves a pinned snapshot to its pinned timestamped build without reading metadata. Pins come from
 * {@code MavenExecutionContextView.getPinnedSnapshotVersions()} and apply to transitive snapshots too. Every other
 * version goes to the wrapped resolver.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
class PinnedVersionResolver implements VersionResolver {

    private final VersionResolver delegate;

    @Override
    public VersionResult resolveVersion(RepositorySystemSession session, VersionRequest request)
            throws VersionResolutionException {
        Artifact artifact = request.getArtifact();
        String version = artifact.getVersion();
        if (version != null && version.endsWith("-SNAPSHOT")) {
            for (ResolvedGroupArtifactVersion pinned : CollectContext.from(session).getPinnedSnapshotVersions()) {
                if (pinned.getDatedSnapshotVersion() != null &&
                    pinned.getGroupId().equals(artifact.getGroupId()) &&
                    pinned.getArtifactId().equals(artifact.getArtifactId()) &&
                    pinned.getVersion().equals(version)) {
                    return new VersionResult(request).setVersion(pinned.getDatedSnapshotVersion());
                }
            }
        }
        return delegate.resolveVersion(session, request);
    }
}
