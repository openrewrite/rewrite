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
package org.openrewrite.maven.internal;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MavenRepositoryRequestsTest {

    private static final String REPOSITORY_URL = "https://repo.example.com/maven2/";

    private final List<String> requests = new CopyOnWriteArrayList<>();

    @Test
    void credentialsComeFirstOnceAHostDropsAnAnonymousRequest() throws Exception {
        MavenRepositoryRequests repositoryRequests = repositoryRequests(authenticated -> {
            if (!authenticated) {
                throw new UncheckedIOException(new ConnectException("Connection reset"));
            }
            return 200;
        });

        repositoryRequests.send(repository("user"), HttpSender.Method.GET, REPOSITORY_URL + "a.pom");
        repositoryRequests.send(repository("user"), HttpSender.Method.GET, REPOSITORY_URL + "b.pom");

        assertThat(requests).containsExactly("anonymous a.pom", "credentials a.pom", "credentials b.pom");
    }

    @Test
    void credentialsComeFirstOnceAHostServesWithThemWhatItRefusedAnonymously() throws Exception {
        MavenRepositoryRequests repositoryRequests = repositoryRequests(authenticated -> authenticated ? 200 : 404);

        repositoryRequests.send(repository("user"), HttpSender.Method.GET, REPOSITORY_URL + "a.pom");
        repositoryRequests.send(repository("user"), HttpSender.Method.GET, REPOSITORY_URL + "b.pom");

        assertThat(requests).containsExactly("anonymous a.pom", "credentials a.pom", "credentials b.pom");
    }

    @Test
    void aResourceMissingEitherWayLeavesTheHostAnonymous() {
        MavenRepositoryRequests repositoryRequests = repositoryRequests(authenticated -> 404);

        for (String file : new String[]{"a.pom", "b.pom"}) {
            assertThatThrownBy(() ->
              repositoryRequests.send(repository("user"), HttpSender.Method.GET, REPOSITORY_URL + file))
              .isInstanceOf(HttpSenderResponseException.class);
        }

        assertThat(requests)
          .containsExactly("anonymous a.pom", "credentials a.pom", "anonymous b.pom", "credentials b.pom");
    }

    @Test
    void aHostThatDropsAnonymousRequestsWithoutCredentialsToTryIsNotRetried() {
        MavenRepositoryRequests repositoryRequests = repositoryRequests(authenticated -> {
            throw new UncheckedIOException(new ConnectException("Connection reset"));
        });

        assertThatThrownBy(() ->
          repositoryRequests.send(repository(null), HttpSender.Method.GET, REPOSITORY_URL + "a.pom"))
          .isInstanceOf(IOException.class);

        assertThat(requests).containsExactly("anonymous a.pom");
    }

    @Test
    void aDownloadThatTimesOutPartWayStartsOver(@TempDir Path dir) throws Exception {
        HttpSender sender = request -> {
            requests.add(request.getUrl().getPath());
            InputStream whole = new ByteArrayInputStream("the whole jar".getBytes(StandardCharsets.UTF_8));
            InputStream body = requests.size() > 1 ? whole : new SequenceInputStream(new ByteArrayInputStream(new byte[100]), new InputStream() {
                @Override
                public int read() throws IOException {
                    throw new SocketTimeoutException("Read timed out");
                }
            });
            return new HttpSender.Response(200, body, () -> {
            });
        };
        Path jar = dir.resolve("a.jar");

        new MavenRepositoryRequests(sender, MavenExecutionContextView.view(new InMemoryExecutionContext()), null)
          .download(repository(null), REPOSITORY_URL + "a.jar", jar);

        assertThat(jar).hasContent("the whole jar");
        assertThat(requests).hasSize(2);
    }

    private MavenRepositoryRequests repositoryRequests(Function<Boolean, Integer> status) {
        HttpSender sender = request -> {
            boolean authenticated = request.getRequestHeaders().containsKey("Authorization");
            String path = request.getUrl().getPath();
            requests.add((authenticated ? "credentials " : "anonymous ") + path.substring(path.lastIndexOf('/') + 1));
            return new HttpSender.Response(status.apply(authenticated),
              new ByteArrayInputStream("body".getBytes(StandardCharsets.UTF_8)), () -> {
            });
        };
        return new MavenRepositoryRequests(sender, MavenExecutionContextView.view(new InMemoryExecutionContext()), null);
    }

    private static MavenRepository repository(@Nullable String username) {
        MavenRepository.Builder repository = MavenRepository.builder().id("private").uri(REPOSITORY_URL);
        return username == null ? repository.build() : repository.username(username).password("secret").build();
    }
}
