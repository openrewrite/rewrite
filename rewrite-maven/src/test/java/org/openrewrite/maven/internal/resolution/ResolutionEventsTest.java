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

import org.junit.jupiter.api.Test;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomPath;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

/**
 * The resolution listener events that the Maven plugin and the Moderne CLI use. The CLI's progress bar follows
 * {@code download} and {@code downloadSuccess}.
 */
class ResolutionEventsTest {
    private static final String G = "org.example";

    @Test
    void downloadedPomIsReported() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            repo.serve(pomPath(G, "a", "1.0", "1.0"), pomXml(G, "a", "1.0"));
            MavenRepository mock = repo.repo("mock");
            SyntheticHarness.Session session = new SyntheticHarness.Session(ctx -> ctx.setRepositories(List.of(mock)));

            session.resolve(rootPom(dependencies(G + ":a:1.0")));

            assertThat(events(session)).contains(
              "download:org.example:a:1.0",
              "repository:" + mock.getUri() + "<-null",
              "downloadSuccess:org.example:a:1.0<-null");
        }
    }

    @Test
    void missingPomIsReported() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            SyntheticHarness.Session session =
              new SyntheticHarness.Session(ctx -> ctx.setRepositories(List.of(repo.repo("mock"))));

            session.resolve(rootPom(dependencies(G + ":missing:1.0")));

            assertThat(events(session)).anyMatch(e -> e.startsWith("downloadError:org.example:missing:1.0<-null:"));
            assertThat(events(session)).noneMatch(e -> e.startsWith("downloadSuccess:org.example:missing"));
        }
    }

    @Test
    void unreachableRepositoryIsReportedOnceThenAsEarlierFailure() {
        MavenRepository dead = MavenRepository.builder()
          .id("dead").uri("http://localhost:" + closedPort() + "/repo").build();
        try (MockMavenRepo live = new MockMavenRepo()) {
            live.serve(pomPath(G, "a", "1.0", "1.0"), pomXml(G, "a", "1.0"));
            live.serve(pomPath(G, "b", "1.0", "1.0"), pomXml(G, "b", "1.0"));
            SyntheticHarness.Session session =
              new SyntheticHarness.Session(ctx -> ctx.setRepositories(List.of(dead, live.repo("live"))));

            session.resolve(rootPom(dependencies(G + ":a:1.0")));
            assertThat(events(session)).filteredOn(e -> e.startsWith("repositoryAccessFailed:" + dead.getUri()))
              .hasSize(1);
            assertThat(events(session)).contains("downloadSuccess:org.example:a:1.0<-null");

            // The same run doesn't try the host again
            session.resolve(rootPom(dependencies(G + ":b:1.0")));
            assertThat(events(session)).filteredOn(e -> e.startsWith("repositoryAccessFailed:" + dead.getUri()))
              .hasSize(1);
            assertThat(events(session)).contains("repositoryAccessFailedPreviously:" + dead.getUri(),
              "downloadSuccess:org.example:b:1.0<-null");
        }
    }

    private static List<String> events(SyntheticHarness.Session session) {
        return session.listener.getEvents().stream().map(Object::toString).toList();
    }

    private static int closedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
