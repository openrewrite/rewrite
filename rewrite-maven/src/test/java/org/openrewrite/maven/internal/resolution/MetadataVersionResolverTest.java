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

import org.eclipse.aether.DefaultRepositorySystemSession;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.*;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.transport.file.FileTransporterFactory;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static java.util.stream.Collectors.joining;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compares {@link MetadataVersionResolver} with Maven's own version resolvers on the same repositories.
 */
class MetadataVersionResolverTest {

    @TempDir
    Path tmp;

    List<RemoteRepository> repositories;

    @BeforeEach
    void repositories() throws IOException {
        // The second repository is newer, the third has only snapshots enabled and the fourth only releases
        repositories = List.of(repository("first", true, true), repository("second", true, true),
                repository("snapshots", false, true), repository("releases", true, false));

        metadata("first", "both", null, versioning("2.0-SNAPSHOT", "1.1", "20260101000000", "1.0", "1.1", "2.0-SNAPSHOT"));
        metadata("second", "both", null, versioning("2.1", "2.1", "20260201000000", "1.1", "2.0", "2.1", "2.1-rc-1"));
        metadata("snapshots", "both", null, versioning("3.0-SNAPSHOT", "1.5", "20250101000000", "1.5", "3.0-SNAPSHOT"));
        metadata("releases", "both", null, versioning(null, "1.7", "20250101000000", "1.7", "1.8-SNAPSHOT"));

        metadata("first", "latest-is-snapshot", null, versioning("2.0-SNAPSHOT", null, "20260101000000", "2.0-SNAPSHOT"));
        metadata("first", "latest-is-snapshot", "2.0-SNAPSHOT", builds("20260101.000000-3", "20260101000000"));
        metadata("first", "no-latest", null, versioning(null, "1.0", "20260101000000", "1.0"));
        metadata("first", "no-versions", null,
                "<versioning><latest>2.0</latest><release>1.0</release><lastUpdated>20260101000000</lastUpdated></versioning>");
        metadata("first", "no-times", null, versioning("1.0", "1.0", null, "1.0"));
        metadata("second", "no-times", null, versioning("2.0", "2.0", null, "2.0"));
        metadata("first", "path", null, versioning("../../evil", "1.0", "20260101000000", "1.0", "2.0"));
        metadata("second", "path", null, versioning("1.5", "1.5", "20250101000000", "1.5"));

        metadata("first", "snap", "1.0-SNAPSHOT", builds("20260101.000000-1", "20260101000000"));
        metadata("second", "snap", "1.0-SNAPSHOT", builds("20260301.000000-9", "20260301000000"));
        metadata("first", "old-format", "1.0-SNAPSHOT", snapshot("20260101.000000", "7", "20260101000000"));
        metadata("first", "mixed-formats", "1.0-SNAPSHOT", builds("20260101.000000-1", "20260101000000"));
        metadata("second", "mixed-formats", "1.0-SNAPSHOT", snapshot("20260201.000000", "8", "20260201000000"));
        metadata("first", "no-build", "1.0-SNAPSHOT", "<versioning><snapshot><localCopy>true</localCopy></snapshot></versioning>");
        metadata("releases", "release-only-repo", "1.0-SNAPSHOT", builds("20260101.000000-1", "20260101000000"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "both:RELEASE", "both:LATEST", "both:1.0", "both:9.9",
            "latest-is-snapshot:LATEST", "latest-is-snapshot:RELEASE",
            "no-latest:LATEST", "no-latest:RELEASE",
            "no-versions:LATEST", "no-versions:RELEASE",
            "no-times:LATEST", "no-times:RELEASE",
            "path:LATEST", "path:RELEASE",
            "snap:1.0-SNAPSHOT", "old-format:1.0-SNAPSHOT", "mixed-formats:1.0-SNAPSHOT", "no-build:1.0-SNAPSHOT",
            "release-only-repo:1.0-SNAPSHOT",
            "missing:RELEASE", "missing:LATEST", "missing:1.0-SNAPSHOT"
    })
    void versionAsMavenResolvesIt(String artifactAndVersion) throws Exception {
        VersionRequest request = new VersionRequest(new DefaultArtifact("g:" + pom(artifactAndVersion)), repositories, "");
        assertThat(ours((system, session) -> version(system, session, request)))
                .isEqualTo(mavens((system, session) -> version(system, session, request)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "both:[1.0,2.0)", "both:[1.0,)", "both:(,1.5]", "both:[2.0]", "both:[1.0,1.1],[2.0,)", "both:1.0", "both:(9,)",
            "no-versions:[1.0,)", "no-times:[1.0,)", "missing:[1.0,)", "both:[1.0", "both:[1.8-SNAPSHOT,3.0-SNAPSHOT]"
    })
    void rangeAsMavenResolvesIt(String artifactAndRange) throws Exception {
        VersionRangeRequest request = new VersionRangeRequest(new DefaultArtifact("g:" + pom(artifactAndRange)), repositories, "");
        assertThat(ours((system, session) -> range(system, session, request)))
                .isEqualTo(mavens((system, session) -> range(system, session, request)));
    }

    private static String pom(String artifactAndVersion) {
        return artifactAndVersion.replaceFirst(":", ":pom:");
    }

    private static String version(RepositorySystem system, RepositorySystemSession session, VersionRequest request) {
        try {
            VersionResult result = system.resolveVersion(session, request);
            return result.getVersion() + " from " + (result.getRepository() == null ? null : result.getRepository().getId());
        } catch (VersionResolutionException e) {
            return "unresolved";
        }
    }

    private static String range(RepositorySystem system, RepositorySystemSession session, VersionRangeRequest request) {
        try {
            VersionRangeResult result = system.resolveVersionRange(session, request);
            return result.getVersions().stream()
                    .map(v -> v + " from " + (result.getRepository(v) == null ? null : result.getRepository(v).getId()))
                    .collect(joining(", "));
        } catch (VersionRangeResolutionException e) {
            return "unresolved";
        }
    }

    private interface Resolve {
        String with(RepositorySystem system, RepositorySystemSession session);
    }

    private String ours(Resolve resolve) {
        try (RepositorySystemSessionFactory factory = new RepositorySystemSessionFactory();
             CloseableSession session = factory.newSession(TestResolverSettings.of(new InMemoryExecutionContext()))) {
            return resolve.with(factory.getRepositorySystem(), session);
        }
    }

    private String mavens(Resolve resolve) {
        RepositorySystem system = new RepositorySystemSupplier() {
            @Override
            protected Map<String, TransporterFactory> createTransporterFactories() {
                return Map.of(FileTransporterFactory.NAME, new FileTransporterFactory());
            }
        }.get();
        try (RepositorySystemSessionFactory factory = new RepositorySystemSessionFactory();
             CloseableSession template = factory.newSession(TestResolverSettings.of(new InMemoryExecutionContext()))) {
            DefaultRepositorySystemSession session = new DefaultRepositorySystemSession(template);
            session.setLocalRepositoryManager(
                    system.newLocalRepositoryManager(session, new LocalRepository(tmp.resolve("local"))));
            return resolve.with(system, session);
        } finally {
            system.shutdown();
        }
    }

    private RemoteRepository repository(String id, boolean releases, boolean snapshots) {
        return new RemoteRepository.Builder(id, "default", tmp.resolve(id).toUri().toString())
                .setReleasePolicy(policy(releases))
                .setSnapshotPolicy(policy(snapshots))
                .build();
    }

    private static RepositoryPolicy policy(boolean enabled) {
        return new RepositoryPolicy(enabled, RepositoryPolicy.UPDATE_POLICY_ALWAYS, RepositoryPolicy.CHECKSUM_POLICY_IGNORE);
    }

    private void metadata(String repository, String artifactId, @Nullable String version, String versioning) throws IOException {
        Path dir = tmp.resolve(repository).resolve("g").resolve(artifactId);
        dir = Files.createDirectories(version == null ? dir : dir.resolve(version));
        Files.writeString(dir.resolve("maven-metadata.xml"), "<metadata><groupId>g</groupId><artifactId>" + artifactId +
                "</artifactId>" + versioning + "</metadata>");
    }

    private static String versioning(@Nullable String latest, @Nullable String release,
                                     @Nullable String lastUpdated, String... versions) {
        return "<versioning>" +
                (latest == null ? "" : "<latest>" + latest + "</latest>") +
                (release == null ? "" : "<release>" + release + "</release>") +
                "<versions>" + List.of(versions).stream().map(v -> "<version>" + v + "</version>").collect(joining()) + "</versions>" +
                (lastUpdated == null ? "" : "<lastUpdated>" + lastUpdated + "</lastUpdated>") +
                "</versioning>";
    }

    private static String builds(String build, String updated) {
        return "<versioning><lastUpdated>" + updated + "</lastUpdated><snapshotVersions>" +
                "<snapshotVersion><extension>pom</extension><value>1.0-" + build + "</value><updated>" + updated + "</updated></snapshotVersion>" +
                "<snapshotVersion><classifier>sources</classifier><extension>jar</extension><value>1.0-other-1</value><updated>" + updated +
                "</updated></snapshotVersion></snapshotVersions></versioning>";
    }

    private static String snapshot(String timestamp, String buildNumber, String lastUpdated) {
        return "<versioning><snapshot><timestamp>" + timestamp + "</timestamp><buildNumber>" + buildNumber +
                "</buildNumber></snapshot><lastUpdated>" + lastUpdated + "</lastUpdated></versioning>";
    }
}
