/*
 * Copyright 2023 the original author or authors.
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

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.SourceFile;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.cache.LocalMavenArtifactCache;
import org.openrewrite.maven.cache.MavenArtifactCache;
import org.openrewrite.maven.tree.*;

import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.openrewrite.maven.MavenCentralMirrorExtension.withMavenCentralMirror;

class MavenArtifactDownloaderTest {

    @Test
    void downloadDependencies(@TempDir Path tempDir) {
        ExecutionContext ctx = withMavenCentralMirror(new InMemoryExecutionContext(Throwable::printStackTrace));
        MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
        MavenArtifactDownloader downloader = new MavenArtifactDownloader(
          artifactCache, null, ctx.getOnError(), ctx);
        ResolvedGroupArtifactVersion recipeGav = new ResolvedGroupArtifactVersion(
          "https://repo1.maven.org/maven2",
          "org.openrewrite.recipe",
          "rewrite-testing-frameworks",
          "1.6.0", null);

        MavenParser mavenParser = MavenParser.builder().build();
        SourceFile parsed = mavenParser.parse(ctx,
                """
              <project>
                  <groupId>org.openrewrite</groupId>
                  <artifactId>maven-downloader-test</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>%s</groupId>
                          <artifactId>%s</artifactId>
                          <version>%s</version>
                      </dependency>
                  </dependencies>
              </project>
              """.formatted(recipeGav.getGroupId(), recipeGav.getArtifactId(), recipeGav.getVersion()).formatted()
        ).findFirst().orElseThrow(() -> new IllegalArgumentException("Could not parse as XML"));

        MavenResolutionResult mavenModel = parsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertThat(mavenModel.getDependencies()).isNotEmpty();

        List<ResolvedDependency> runtimeDependencies = mavenModel.getDependencies().get(Scope.Runtime);
        for (ResolvedDependency runtimeDependency : runtimeDependencies) {
            if (!("bom".equals(runtimeDependency.getType()))) {
                assertNotNull(
                  downloader.downloadArtifact(runtimeDependency),
                        "%s:%s:%s:%s failed to download".formatted(
                                runtimeDependency.getGroupId(),
                                runtimeDependency.getArtifactId(),
                                runtimeDependency.getVersion(),
                                runtimeDependency.getType()));
            }
        }
    }

    @Test
    void downloadDependenciesWithClassifier(@TempDir Path tempDir) {
        ExecutionContext ctx = withMavenCentralMirror(new InMemoryExecutionContext(Throwable::printStackTrace));
        MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
        MavenArtifactDownloader downloader = new MavenArtifactDownloader(
          artifactCache, null, ctx.getOnError(), ctx);

        MavenParser mavenParser = MavenParser.builder().build();
        SourceFile parsed = mavenParser.parse(ctx,
          //language=xml
          """
            <project>
                <groupId>org.openrewrite</groupId>
                <artifactId>maven-downloader-test</artifactId>
                <version>1</version>
                <dependencies>
                    <dependency>
                        <groupId>net.sf.json-lib</groupId>
                        <artifactId>json-lib</artifactId>
                        <version>2.4</version>
                        <classifier>jdk15</classifier>
                    </dependency>
                </dependencies>
            </project>
            """
        ).findFirst().orElseThrow(() -> new IllegalArgumentException("Could not parse as XML"));

        MavenResolutionResult mavenModel = parsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertThat(mavenModel.getDependencies()).isNotEmpty();

        List<ResolvedDependency> runtimeDependencies = mavenModel.getDependencies().get(Scope.Runtime);
        for (ResolvedDependency runtimeDependency : runtimeDependencies) {
            if (!("bom".equals(runtimeDependency.getType()))) {
                assertNotNull(
                  downloader.downloadArtifact(runtimeDependency),
                        "%s:%s:%s:%s failed to download".formatted(
                                runtimeDependency.getGroupId(),
                                runtimeDependency.getArtifactId(),
                                runtimeDependency.getVersion(),
                                runtimeDependency.getType()));
            }
        }
    }

    @Test
    void retriesWithCredentialsWhenAnonymousReturns401(@TempDir Path tempDir) throws Exception {
        byte[] jarBytes = {0x50, 0x4B, 0x03, 0x04};

        try (MockWebServer mockRepo = new MockWebServer()) {
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (request.getHeader("Authorization") == null) {
                        return new MockResponse().setResponseCode(401);
                    }
                    return new MockResponse().setResponseCode(200)
                      .setBody(new okio.Buffer().write(jarBytes));
                }
            });
            mockRepo.start();

            String repoUrl = "http://" + mockRepo.getHostName() + ":" + mockRepo.getPort();
            MavenSettings settings = MavenSettings.parse(new Parser.Input(
              Path.of("settings.xml"), () -> new ByteArrayInputStream(
              //language=xml
              """
                <settings>
                    <servers>
                        <server>
                            <id>mock-repo</id>
                            <username>bad-user</username>
                            <password>bad-password</password>
                        </server>
                    </servers>
                </settings>
                """.getBytes())), new InMemoryExecutionContext());

            MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
            AtomicReference<Throwable> error = new AtomicReference<>();
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              artifactCache, settings, error::set, new InMemoryExecutionContext());

            MavenRepository repo = new MavenRepository(
              "mock-repo", repoUrl, "true", "false", true, null, null, null, false);
            GroupArtifactVersion gav = new GroupArtifactVersion("com.example", "test-lib", "1.0.0");
            ResolvedDependency dep = ResolvedDependency.builder()
              .repository(repo)
              .gav(new ResolvedGroupArtifactVersion(repoUrl, gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), null))
              .requested(Dependency.builder().gav(gav).build())
              .build();

            Path artifact = downloader.downloadArtifact(dep);

            assertThat(artifact).isNotNull();
            assertThat(error.get()).isNull();
            assertThat(mockRepo.getRequestCount()).isEqualTo(2);
            assertThat(mockRepo.takeRequest().getHeader("Authorization")).isNull();
            assertThat(mockRepo.takeRequest().getHeader("Authorization")).isNotNull();
        }
    }

    @Test
    void retriesWithHttpHeaderAuthWhenAnonymousReturns401(@TempDir Path tempDir) throws Exception {
        byte[] jarBytes = {0x50, 0x4B, 0x03, 0x04};

        try (MockWebServer mockRepo = new MockWebServer()) {
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (request.getHeader("X-Auth-Token") == null) {
                        return new MockResponse().setResponseCode(401);
                    }
                    return new MockResponse().setResponseCode(200)
                      .setBody(new okio.Buffer().write(jarBytes));
                }
            });
            mockRepo.start();

            String repoUrl = "http://" + mockRepo.getHostName() + ":" + mockRepo.getPort();
            MavenSettings settings = MavenSettings.parse(new Parser.Input(
              Path.of("settings.xml"), () -> new ByteArrayInputStream(
              //language=xml
              """
                <settings>
                    <servers>
                        <server>
                            <id>mock-repo</id>
                            <configuration>
                                <httpHeaders>
                                    <property>
                                        <name>X-Auth-Token</name>
                                        <value>bad-token</value>
                                    </property>
                                </httpHeaders>
                            </configuration>
                        </server>
                    </servers>
                </settings>
                """.getBytes())), new InMemoryExecutionContext());

            MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
            AtomicReference<Throwable> error = new AtomicReference<>();
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              artifactCache, settings, error::set, new InMemoryExecutionContext());

            MavenRepository repo = new MavenRepository(
              "mock-repo", repoUrl, "true", "false", true, null, null, null, false);
            GroupArtifactVersion gav = new GroupArtifactVersion("com.example", "test-lib", "1.0.0");
            ResolvedDependency dep = ResolvedDependency.builder()
              .repository(repo)
              .gav(new ResolvedGroupArtifactVersion(repoUrl, gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), null))
              .requested(Dependency.builder().gav(gav).build())
              .build();

            Path artifact = downloader.downloadArtifact(dep);

            assertThat(artifact).isNotNull();
            assertThat(error.get()).isNull();
            assertThat(mockRepo.getRequestCount()).isEqualTo(2);
            assertThat(mockRepo.takeRequest().getHeader("X-Auth-Token")).isNull();
            assertThat(mockRepo.takeRequest().getHeader("X-Auth-Token")).isNotNull();
        }
    }

    @Test
    void doesNotFallBackToAnonymousOnTransientClientError(@TempDir Path tempDir) throws Exception {
        try (MockWebServer mockRepo = new MockWebServer()) {
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    // 429 is a transient rate-limit, not a credential rejection, so no authenticated retry should follow
                    return new MockResponse().setResponseCode(429);
                }
            });
            mockRepo.start();

            String repoUrl = "http://" + mockRepo.getHostName() + ":" + mockRepo.getPort();
            MavenSettings settings = MavenSettings.parse(new Parser.Input(
              Path.of("settings.xml"), () -> new ByteArrayInputStream(
              //language=xml
              """
                <settings>
                    <servers>
                        <server>
                            <id>mock-repo</id>
                            <username>bad-user</username>
                            <password>bad-password</password>
                        </server>
                    </servers>
                </settings>
                """.getBytes())), new InMemoryExecutionContext());

            MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
            AtomicReference<Throwable> error = new AtomicReference<>();
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              artifactCache, settings, error::set, new InMemoryExecutionContext());

            MavenRepository repo = new MavenRepository(
              "mock-repo", repoUrl, "true", "false", true, null, null, null, false);
            GroupArtifactVersion gav = new GroupArtifactVersion("com.example", "test-lib", "1.0.0");
            ResolvedDependency dep = ResolvedDependency.builder()
              .repository(repo)
              .gav(new ResolvedGroupArtifactVersion(repoUrl, gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), null))
              .requested(Dependency.builder().gav(gav).build())
              .build();

            Path artifact = downloader.downloadArtifact(dep);

            assertThat(artifact).isNull();
            assertThat(error.get()).isNotNull();
            assertThat(mockRepo.getRequestCount()).isEqualTo(1);
            assertThat(mockRepo.takeRequest().getHeader("Authorization")).isNull();
        }
    }

    @Test
    void fallsBackToAnonymousWhenCredentialsRejected(@TempDir Path tempDir) throws Exception {
        byte[] jarBytes = {0x50, 0x4B, 0x03, 0x04}; // minimal ZIP magic bytes

        try (MockWebServer mockRepo = new MockWebServer()) {
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (request.getHeader("Authorization") != null) {
                        return new MockResponse().setResponseCode(403); // Throw if used; it should not be called at all
                    }
                    return new MockResponse().setResponseCode(200)
                      .setBody(new okio.Buffer().write(jarBytes));
                }
            });
            mockRepo.start();

            String repoUrl = "http://" + mockRepo.getHostName() + ":" + mockRepo.getPort();
            MavenSettings settings = MavenSettings.parse(new Parser.Input(
              Path.of("settings.xml"), () -> new ByteArrayInputStream(
              //language=xml
              """
                <settings>
                    <servers>
                        <server>
                            <id>mock-repo</id>
                            <username>${placeholder}</username>
                            <password>${placeholder}</password>
                        </server>
                    </servers>
                </settings>
                """.getBytes())), new InMemoryExecutionContext());

            MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
            AtomicReference<Throwable> error = new AtomicReference<>();
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              artifactCache, settings, error::set, new InMemoryExecutionContext());

            MavenRepository repo = new MavenRepository(
              "mock-repo", repoUrl, "true", "false", true, null, null, null, false);
            GroupArtifactVersion gav = new GroupArtifactVersion("com.example", "test-lib", "1.0.0");
            ResolvedDependency dep = ResolvedDependency.builder()
              .repository(repo)
              .gav(new ResolvedGroupArtifactVersion(repoUrl, gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), null))
              .requested(Dependency.builder().gav(gav).build())
              .build();

            Path artifact = downloader.downloadArtifact(dep);

            assertThat(artifact).isNotNull();
            assertThat(error.get()).isNull();
            assertThat(mockRepo.getRequestCount()).isEqualTo(1);
        }
    }

    @Test
    void authenticatesPreemptivelyAfterFirstChallengeForSameHost(@TempDir Path tempDir) throws Exception {
        byte[] jarBytes = {0x50, 0x4B, 0x03, 0x04};

        try (MockWebServer mockRepo = new MockWebServer()) {
            // Private repository: anonymous requests are rejected, authenticated requests succeed
            mockRepo.setDispatcher(new Dispatcher() {
                @Override
                public MockResponse dispatch(RecordedRequest request) {
                    if (request.getHeader("Authorization") == null) {
                        return new MockResponse().setResponseCode(401);
                    }
                    return new MockResponse().setResponseCode(200)
                      .setBody(new okio.Buffer().write(jarBytes));
                }
            });
            mockRepo.start();

            String repoUrl = "http://" + mockRepo.getHostName() + ":" + mockRepo.getPort();
            MavenSettings settings = MavenSettings.parse(new Parser.Input(
              Path.of("settings.xml"), () -> new ByteArrayInputStream(
              //language=xml
              """
                <settings>
                    <servers>
                        <server>
                            <id>mock-repo</id>
                            <username>good-user</username>
                            <password>good-password</password>
                        </server>
                    </servers>
                </settings>
                """.getBytes())), new InMemoryExecutionContext());

            MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
            AtomicReference<Throwable> error = new AtomicReference<>();
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              artifactCache, settings, error::set, new InMemoryExecutionContext());

            MavenRepository repo = new MavenRepository(
              "mock-repo", repoUrl, "true", "false", true, null, null, null, false);

            Path first = downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "lib-a"));
            Path second = downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "lib-b"));

            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(error.get()).isNull();
            // First artifact probes anonymously (401) then authenticates (200). Once the host is known to
            // require credentials, the second artifact authenticates preemptively: three requests, not four.
            assertThat(mockRepo.getRequestCount()).isEqualTo(3);
            assertThat(mockRepo.takeRequest().getHeader("Authorization")).isNull();
            assertThat(mockRepo.takeRequest().getHeader("Authorization")).isNotNull();
            assertThat(mockRepo.takeRequest().getHeader("Authorization")).isNotNull();
        }
    }

    @Test
    void emptyClassifierResolvesTheUnclassifiedArtifact(@TempDir Path tempDir) throws Exception {
        byte[] jarBytes = {0x50, 0x4B, 0x03, 0x04};

        try (MockWebServer mockRepo = new MockWebServer()) {
            mockRepo.enqueue(new MockResponse().setResponseCode(200)
              .setBody(new okio.Buffer().write(jarBytes)));
            mockRepo.start();

            String repoUrl = "http://" + mockRepo.getHostName() + ":" + mockRepo.getPort();
            MavenArtifactCache artifactCache = new LocalMavenArtifactCache(tempDir);
            AtomicReference<Throwable> error = new AtomicReference<>();
            MavenArtifactDownloader downloader = new MavenArtifactDownloader(
              artifactCache, null, error::set, new InMemoryExecutionContext());

            MavenRepository repo = new MavenRepository(
              "mock-repo", repoUrl, "true", "false", true, null, null, null, false);
            ResolvedDependency dep = emptyClassifier(resolvedDependency(repo, repoUrl, "test-lib"));

            assertThat(downloader.downloadArtifact(dep)).isNotNull();
            assertThat(error.get()).isNull();
            assertThat(mockRepo.takeRequest().getPath())
              .isEqualTo("/com/example/test-lib/1.0.0/test-lib-1.0.0.jar");
        }
    }

    @Test
    void doesNotAskAnEndpointThatCouldNotBeConnectedToAgain(@TempDir Path tempDir) {
        String repoUrl = "https://unreachable.example.invalid:8443/maven";
        AtomicInteger sent = new AtomicInteger();
        ExecutionContext ctx = new InMemoryExecutionContext();
        List<Throwable> errors = new ArrayList<>();
        MavenArtifactDownloader downloader = new MavenArtifactDownloader(
          new LocalMavenArtifactCache(tempDir), null, refusing(sent), errors::add, ctx);
        MavenRepository repo = new MavenRepository(
          "unreachable", repoUrl, "true", "false", true, null, null, null, false);

        assertThat(downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "first"))).isNull();
        assertThat(downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "second"))).isNull();

        assertThat(sent).hasValue(1);
        assertThat(MavenExecutionContextView.view(ctx).getUnreachableEndpoints())
          .containsExactly("unreachable.example.invalid:8443");
        assertThat(errors).hasSize(2);
        assertThat(errors.get(1)).hasMessageContaining("could not be connected to earlier in this run");
    }

    @Test
    void triesCredentialsBeforeWritingOffAHostThatDropsAnonymousConnections(@TempDir Path tempDir) {
        String repoUrl = "https://private.example.invalid:8443/maven";
        byte[] jarBytes = {0x50, 0x4B, 0x03, 0x04};
        HttpSender dropsAnonymous = request -> {
            if (!request.getRequestHeaders().containsKey("Authorization")) {
                throw new UncheckedIOException(new SocketException("Connection reset"));
            }
            return new HttpSender.Response(200, new ByteArrayInputStream(jarBytes), () -> {
            });
        };
        ExecutionContext ctx = new InMemoryExecutionContext();
        AtomicReference<Throwable> error = new AtomicReference<>();
        MavenArtifactDownloader downloader = new MavenArtifactDownloader(
          new LocalMavenArtifactCache(tempDir), null, dropsAnonymous, error::set, ctx);
        MavenRepository repo = new MavenRepository(
          "private", repoUrl, "true", "false", true, "user", "password", null, false);

        assertThat(downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "test-lib"))).isNotNull();
        assertThat(error.get()).isNull();
        assertThat(MavenExecutionContextView.view(ctx).getUnreachableEndpoints()).isEmpty();
    }

    @Test
    void doesNotAskAnEndpointTheRepositoryProbeFoundUnreachable(@TempDir Path tempDir) {
        String repoUrl = "https://unreachable.example.invalid:8443/maven";
        AtomicInteger sent = new AtomicInteger();
        ExecutionContext ctx = new InMemoryExecutionContext();
        MavenExecutionContextView.view(ctx).getUnreachableEndpoints().add("unreachable.example.invalid:8443");
        MavenArtifactDownloader downloader = new MavenArtifactDownloader(
          new LocalMavenArtifactCache(tempDir), null, refusing(sent), t -> {
        }, ctx);
        MavenRepository repo = new MavenRepository(
          "unreachable", repoUrl, "true", "false", true, null, null, null, false);

        assertThat(downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "test-lib"))).isNull();
        assertThat(sent).hasValue(0);
    }

    @Test
    void anErrorResponseDoesNotMarkTheEndpointUnreachable(@TempDir Path tempDir) {
        String repoUrl = "https://notfound.example.invalid:8443/maven";
        AtomicInteger sent = new AtomicInteger();
        HttpSender notFound = request -> {
            sent.incrementAndGet();
            return new HttpSender.Response(404, null, () -> {
            });
        };
        ExecutionContext ctx = new InMemoryExecutionContext();
        MavenArtifactDownloader downloader = new MavenArtifactDownloader(
          new LocalMavenArtifactCache(tempDir), null, notFound, t -> {
        }, ctx);
        MavenRepository repo = new MavenRepository(
          "notfound", repoUrl, "true", "false", true, null, null, null, false);

        assertThat(downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "first"))).isNull();
        assertThat(downloader.downloadArtifact(resolvedDependency(repo, repoUrl, "second"))).isNull();

        assertThat(sent).hasValue(2);
        assertThat(MavenExecutionContextView.view(ctx).getUnreachableEndpoints()).isEmpty();
    }

    private static HttpSender refusing(AtomicInteger sent) {
        return request -> {
            sent.incrementAndGet();
            throw new UncheckedIOException(new ConnectException("Connection refused"));
        };
    }

    /**
     * A POM may spell the absence of a classifier out as {@code <classifier></classifier>}, which
     * deserializes to an empty string rather than to null.
     */
    private static ResolvedDependency emptyClassifier(ResolvedDependency dependency) {
        return dependency.withClassifier("")
          .withRequested(dependency.getRequested().withClassifier(""));
    }

    private static ResolvedDependency resolvedDependency(MavenRepository repo, String repoUrl, String artifactId) {
        GroupArtifactVersion gav = new GroupArtifactVersion("com.example", artifactId, "1.0.0");
        return ResolvedDependency.builder()
          .repository(repo)
          .gav(new ResolvedGroupArtifactVersion(repoUrl, gav.getGroupId(), gav.getArtifactId(), gav.getVersion(), null))
          .requested(Dependency.builder().gav(gav).build())
          .build();
    }
}
