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

import org.eclipse.aether.spi.connector.transport.Transporter;
import org.junit.jupiter.api.Test;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * {@code classify()} drives all of Maven's negative caching, so it is tested exhaustively. A deterministic 4xx
 * (everything except 408/425/429, and except a refused credential, 401&ndash;403) means the resource is authoritatively
 * absent — {@code ERROR_NOT_FOUND}; anything else is a transfer error — {@code ERROR_OTHER}.
 */
class HttpSenderTransporterClassifyTest {

    private static final HttpSender NOOP_SENDER = request -> {
        throw new UnsupportedOperationException("classify does not send");
    };

    private final HttpSenderTransporter transporter = new HttpSenderTransporter(
            new MavenRepositoryRequests(NOOP_SENDER, MavenExecutionContextView.view(new InMemoryExecutionContext()), null),
            MavenRepository.builder().id("example").uri("https://example.com/").build(), new FailedRequests());

    @Test
    void classifyMapsEveryHttpStatus() {
        for (int code = 400; code <= 599; code++) {
            int expected = (code <= 499 && code != 408 && code != 425 && code != 429 && (code < 401 || code > 403))
                    ? Transporter.ERROR_NOT_FOUND : Transporter.ERROR_OTHER;
            assertEquals(expected, transporter.classify(response(code)), "classify(HTTP " + code + ")");
        }
    }

    @Test
    void transientClientErrorsAreNotNotFound() {
        // 408/425/429 are likely to change on retry — never negatively cached.
        for (int code : new int[]{408, 425, 429}) {
            assertEquals(Transporter.ERROR_OTHER, transporter.classify(response(code)), "HTTP " + code);
        }
    }

    @Test
    void refusedCredentialsAreNotNotFound() {
        // A 401-403 says nothing about whether the resource exists, so it is never negatively cached
        for (int code : new int[]{401, 402, 403}) {
            assertEquals(Transporter.ERROR_OTHER, transporter.classify(response(code)), "HTTP " + code);
        }
    }

    @Test
    void classifyUnwrapsNestedCause() {
        Throwable nested = new RuntimeException("wrapper", response(404));
        assertEquals(Transporter.ERROR_NOT_FOUND, transporter.classify(nested));
    }

    @Test
    void nonHttpErrorsAreOther() {
        assertEquals(Transporter.ERROR_OTHER, transporter.classify(new IOException("connection reset")));
        assertEquals(Transporter.ERROR_OTHER, transporter.classify(new RuntimeException("boom")));
    }

    private static HttpSenderResponseException response(int code) {
        return new HttpSenderResponseException(null, code, "");
    }
}
