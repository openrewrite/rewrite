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

import org.eclipse.aether.spi.connector.transport.AbstractTransporter;
import org.eclipse.aether.spi.connector.transport.GetTask;
import org.eclipse.aether.spi.connector.transport.PeekTask;
import org.eclipse.aether.spi.connector.transport.PutTask;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.net.URI;

/**
 * Maven Resolver's only network {@link org.eclipse.aether.spi.connector.transport.Transporter}. Its requests go through
 * {@link MavenRepositoryRequests}, as {@code MavenPomDownloader}'s do, and it tells Maven Resolver whether each failure
 * means the resource is not found or could not be fetched.
 */
class HttpSenderTransporter extends AbstractTransporter {

    private final MavenRepositoryRequests requests;
    private final MavenRepository repository;
    private final FailedRequests failedRequests;
    private final URI baseUri;

    // An http:// repository URL is tried over https once an http request fails to connect (a TLS-only endpoint
    // answering plaintext with garbage, say), and a TLS answer sticks for the rest of this transporter's life.
    private volatile boolean httpsUpgraded;

    HttpSenderTransporter(MavenRepositoryRequests requests, MavenRepository repository, FailedRequests failedRequests) {
        this.requests = requests;
        this.repository = repository;
        this.failedRequests = failedRequests;
        String url = repository.getUri();
        this.baseUri = URI.create(url.endsWith("/") ? url : url + "/");
    }

    /**
     * The one method driving all of Maven's negative caching. A deterministic 4xx (client error unlikely to change:
     * everything except 408/425/429) means the resource is authoritatively absent, so {@code ERROR_NOT_FOUND}; anything
     * else (5xx, timeouts, the transient 4xx, connection failures) is a transfer error, so {@code ERROR_OTHER}. A
     * refused credential (401&ndash;403) says nothing about whether the resource exists, so it is a transfer error too.
     */
    @Override
    public int classify(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof HttpSenderResponseException) {
                HttpSenderResponseException e = (HttpSenderResponseException) t;
                return e.isClientSideException() && !e.isAccessDenied() ? ERROR_NOT_FOUND : ERROR_OTHER;
            }
        }
        return ERROR_OTHER;
    }

    @Override
    protected void implPeek(PeekTask task) throws Exception {
        send(HttpSender.Method.HEAD, task.getLocation());
    }

    @Override
    protected void implGet(GetTask task) throws Exception {
        byte[] body = send(HttpSender.Method.GET, task.getLocation());
        try (InputStream in = new ByteArrayInputStream(body)) {
            utilGet(task, in, true, body.length, false);
        }
    }

    @Override
    protected void implPut(PutTask task) {
        // Resolution never deploys
        throw new UnsupportedOperationException("HttpSenderTransporter does not support PUT (deploy)");
    }

    @Override
    protected void implClose() {
    }

    private byte[] send(HttpSender.Method method, URI location) throws HttpSenderResponseException, IOException {
        String url = baseUri.resolve(location).toString();
        try {
            return send(method, url);
        } catch (HttpSenderResponseException e) {
            failedRequests.record(url, e.getMessage());
            throw e;
        }
    }

    /**
     * When an http request and its https retry both fail to connect, the endpoint is remembered as unreachable for
     * the rest of the run and the http failure propagates.
     */
    private byte[] send(HttpSender.Method method, String url) throws HttpSenderResponseException, IOException {
        try {
            return requests.send(repository, method, httpsUpgraded ? toHttps(url) : url);
        } catch (IOException e) {
            if (httpsUpgraded || !url.regionMatches(true, 0, "http://", 0, 7)) {
                markUnreachable(url, e);
                throw e;
            }
            try {
                byte[] body = requests.send(repository, method, toHttps(url));
                httpsUpgraded = true;
                return body;
            } catch (HttpSenderResponseException tls) {
                httpsUpgraded = true; // the server answered over TLS; its status is the authoritative answer
                throw tls;
            } catch (IOException tlsFailure) {
                markUnreachable(url, e);
                throw e;
            }
        }
    }

    private void markUnreachable(String url, IOException e) {
        if (!(e instanceof SocketTimeoutException)) {
            requests.markUnreachable(url);
        }
    }

    private static String toHttps(String url) {
        return "https://" + url.substring("http://".length());
    }
}
