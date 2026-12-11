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
package org.openrewrite.maven.parity.synthetic;

import okhttp3.mockwebserver.MockResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.parity.synthetic.MockMavenRepo.pomPath;
import static org.openrewrite.maven.parity.synthetic.MockMavenRepo.pomXml;
import static org.openrewrite.maven.parity.synthetic.SyntheticHarness.dependencies;
import static org.openrewrite.maven.parity.synthetic.SyntheticHarness.rootPom;

/**
 * Failure-caching semantics: deterministic 4xx negatively cached in the pom cache, retryable
 * statuses (408/425/429, 5xx) never cached ({@code RepositoryPomReader}'s tri-state pom-bytes region +
 * {@code HttpSenderTransporter.classify}), with a single descriptor read and no pom-less-jar HEAD
 * probe.
 */
class NegativeCachingTest {
    private static final String G = "org.parity.synthetic";
    private static final String MISSING_POM = pomPath(G, "missing", "1.0", "1.0");

    @Test
    void deterministicNotFoundIsNegativelyCached() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            // The engine memoizes a whole resolution per context, so cross-resolution cache semantics
            // are observed with a fresh context sharing the pom cache — the recipe-loop-adjacent shape.
            InMemoryMavenPomCache cache = new InMemoryMavenPomCache();
            Consumer<MavenExecutionContextView> customize = ctx -> {
                ctx.setRepositories(List.of(repo.repo("mock")));
                ctx.setPomCache(cache);
            };
            String pom = rootPom(dependencies(G + ":missing:1.0"));

            SyntheticHarness.Resolution first = new SyntheticHarness.Session(customize).resolve(pom);
            // Like Maven, the dependency whose POM is missing stays in the graph without transitive dependencies
            assertThat(first.failed()).isFalse();
            assertThat(first.errored()).isFalse();
            // One pom GET for the whole resolution: the engine reads the descriptor once and the
            // deterministic 404 is negatively cached; no pom-less-jar HEAD probe on the engine path
            assertThat(repo.requests()).containsExactly("GET " + MISSING_POM);

            SyntheticHarness.Resolution second = new SyntheticHarness.Session(customize).resolve(pom);
            assertThat(second.failed()).isFalse();
            assertThat(repo.requests()).hasSize(1); // zero new requests
            assertThat(second.errors()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 425, 429, 500, 503})
    void retryableStatusesAreNotCached(int status) {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(MISSING_POM, request -> new MockResponse().setResponseCode(status));
            InMemoryMavenPomCache cache = new InMemoryMavenPomCache();
            Consumer<MavenExecutionContextView> customize = ctx -> {
                ctx.setRepositories(List.of(repo.repo("mock")));
                ctx.setPomCache(cache);
            };
            String pom = rootPom(dependencies(G + ":missing:1.0"));

            SyntheticHarness.Resolution first = new SyntheticHarness.Session(customize).resolve(pom);
            assertThat(first.failed()).isFalse();
            assertThat(first.errored()).isTrue();
            assertThat(repo.requests()).containsExactly("GET " + MISSING_POM);

            // Nothing cached: the transfer error is never negatively cached, so a fresh context
            // sharing the pom cache re-requests
            new SyntheticHarness.Session(customize).resolve(pom);
            assertThat(repo.requests()).hasSize(2);
        }
    }

    @Test
    void deadEndpointsDoNotBlockALiveRepository() {
        int deadPort = closedPort();
        MavenRepository deadOne = MavenRepository.builder()
          .id("dead-one").uri("http://localhost:" + deadPort + "/repo-one").build();
        // Same host:port under a different id and path
        MavenRepository deadTwo = MavenRepository.builder()
          .id("dead-two").uri("http://localhost:" + deadPort + "/repo-two").build();

        try (MockMavenRepo live = new MockMavenRepo()) {
            live.serve(pomPath(G, "a", "1.0", "1.0"), pomXml(G, "a", "1.0"));
            live.serve(pomPath(G, "b", "1.0", "1.0"), pomXml(G, "b", "1.0"));

            SyntheticHarness.Resolution resolution = SyntheticHarness.resolve(
              rootPom(dependencies(G + ":a:1.0", G + ":b:1.0")),
              ctx -> ctx.setRepositories(List.of(deadOne, deadTwo, live.repo("live"))));

            assertThat(resolution.failed()).isFalse();
            assertThat(resolution.errors()).isEmpty();
            assertThat(live.artifactRequests()).contains(
              "GET " + pomPath(G, "a", "1.0", "1.0"),
              "GET " + pomPath(G, "b", "1.0", "1.0"));
            assertThat(resolution.snapshot().getJson().at("/scopes/Compile/0/gav").asText()).isEqualTo(G + ":a:1.0");
            assertThat(resolution.snapshot().getJson().at("/scopes/Compile/1/gav").asText()).isEqualTo(G + ":b:1.0");
        }
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
