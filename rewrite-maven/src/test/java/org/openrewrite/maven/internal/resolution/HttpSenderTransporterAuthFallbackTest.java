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

import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.eclipse.aether.spi.connector.transport.GetTask;
import org.eclipse.aether.spi.connector.transport.Transporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The transporter sends as {@code MavenPomDownloader} does, like Maven's {@code DeferredCredentialsProvider}:
 * anonymously first, and with credentials once the anonymous request is answered with a 4xx. When the credentialed
 * retry is refused (401&ndash;403), the anonymous answer propagates.
 */
class HttpSenderTransporterAuthFallbackTest {

    private MockWebServer server;

    @BeforeEach
    void start() throws Exception {
        server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override
            public MockResponse dispatch(RecordedRequest request) {
                boolean authed = request.getHeader("Authorization") != null;
                switch (request.getPath()) {
                    case "/auth-ok.pom":
                        return authed ? body("<project/>") : new MockResponse().setResponseCode(401);
                    case "/anon-ok.pom":
                        return authed ? new MockResponse().setResponseCode(404) : body("<anon/>");
                    case "/both-denied.pom":
                        return new MockResponse().setResponseCode(authed ? 401 : 403);
                    case "/anon-server-error.pom":
                        return authed ? body("<project/>") : new MockResponse().setResponseCode(500);
                    default:
                        return new MockResponse().setResponseCode(404);
                }
            }
        });
        server.start();
    }

    @AfterEach
    void stop() throws Exception {
        server.shutdown();
    }

    private HttpSenderTransporter transporter(String username, String password) {
        return transporter(new MavenRepository("test", server.url("/").toString(), null, null, false,
                username, password, null, null));
    }

    private HttpSenderTransporter transporter(MavenRepository repository) {
        return new HttpSenderTransporter(new MavenRepositoryRequests(
                new HttpUrlConnectionSender(Duration.ofSeconds(5), Duration.ofSeconds(5)),
                MavenExecutionContextView.view(new InMemoryExecutionContext()), null), repository,
                new FailedRequests());
    }

    private HttpSenderTransporter anonymousTransporter() {
        return transporter(MavenRepository.builder().id("test").uri(server.url("/").toString()).build());
    }

    private String get(HttpSenderTransporter transporter, String path) throws Exception {
        Path out = Files.createTempFile("get", ".pom");
        transporter.get(new GetTask(URI.create(path)).setDataPath(out));
        return new String(Files.readAllBytes(out));
    }

    @Test
    void anonymousSuccess_credentialsNotSent() throws Exception {
        assertEquals("<anon/>", get(transporter("user", "pass"), "anon-ok.pom"));
        assertEquals(1, server.getRequestCount());
        assertNull(server.takeRequest().getHeader("Authorization"));
    }

    @Test
    void anonymousChallenged_retriedWithCredentials() throws Exception {
        HttpSenderTransporter transporter = transporter("user", "pass");
        assertEquals("<project/>", get(transporter, "auth-ok.pom"));
        assertEquals(2, server.getRequestCount(), "anonymous 401, then credentialed 200");

        // The endpoint asked for credentials, so the next request sends them at once
        assertEquals("<project/>", get(transporter, "auth-ok.pom"));
        assertEquals(3, server.getRequestCount());
    }

    @Test
    void credentialedRetryAccessDenied_rethrowsAnonymous() {
        HttpSenderResponseException thrown = assertThrows(
                HttpSenderResponseException.class, () -> get(transporter("user", "pass"), "both-denied.pom"));
        // The anonymous 403, not the credentialed retry's 401
        assertEquals(403, thrown.getResponseCode());
    }

    @Test
    void anonymousServerError_notRetriedWithCredentials() {
        HttpSenderTransporter transporter = transporter("user", "pass");
        HttpSenderResponseException thrown = assertThrows(
                HttpSenderResponseException.class, () -> get(transporter, "anon-server-error.pom"));
        assertEquals(500, thrown.getResponseCode());
        assertEquals(1, server.getRequestCount(), "only a 4xx asks for credentials");
        assertEquals(Transporter.ERROR_OTHER, transporter.classify(thrown));
    }

    @Test
    void noCredentials_noRetry() {
        HttpSenderTransporter transporter = anonymousTransporter();
        HttpSenderResponseException thrown = assertThrows(
                HttpSenderResponseException.class, () -> get(transporter, "both-denied.pom"));
        assertEquals(403, thrown.getResponseCode());
        assertEquals(1, server.getRequestCount(), "no retry without credentials");
        assertEquals(Transporter.ERROR_OTHER, transporter.classify(thrown), "a refused credential is not a missing resource");
    }

    @Test
    void unresolvedPlaceholderCredentials_neverSent() throws Exception {
        HttpSenderTransporter transporter = transporter("${env.NO_SUCH_USER}", "${env.NO_SUCH_PASSWORD}");
        assertThrows(HttpSenderResponseException.class, () -> get(transporter, "auth-ok.pom"));
        assertEquals(1, server.getRequestCount(), "as in Maven, unresolved credentials are skipped");
        assertNull(server.takeRequest().getHeader("Authorization"));
    }

    private static MockResponse body(String content) {
        return new MockResponse().setResponseCode(200).setBody(content);
    }
}
