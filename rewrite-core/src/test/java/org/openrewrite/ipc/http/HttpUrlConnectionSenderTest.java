/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.ipc.http;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpUrlConnectionSenderTest {

    @Test
    void aBoundSenderPreservesTimeoutsAndRequestOverrides() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var executor = Executors.newCachedThreadPool();
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try {
                Thread.sleep(200);
                exchange.sendResponseHeaders(200, -1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            HttpSender sender = new HttpUrlConnectionSender(Duration.ofSeconds(2), Duration.ofMillis(30))
                    .withProxySelector(ProxySelector.of(null));
            assertThatThrownBy(() -> sender.send(sender.get(url).build())).hasRootCauseInstanceOf(SocketTimeoutException.class);
            try (HttpSender.Response response = sender.send(sender.get(url).withReadTimeout(Duration.ofSeconds(3)).build())) {
                assertThat(response.getCode()).isEqualTo(200);
            }
        } finally {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    @Test
    void aCustomSubclassIsNotReplacedWithABaseSender() {
        HttpUrlConnectionSender custom = new HttpUrlConnectionSender() { };
        assertThatThrownBy(() -> custom.withProxySelector(ProxySelector.getDefault()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void aSelectorChoosesTheRouteOfEachRequest() throws Exception {
        HttpServer proxy = serverAnswering("proxy");
        HttpServer origin = serverAnswering("origin");
        try {
            String url = "http://127.0.0.1:" + origin.getAddress().getPort();
            Proxy route = new Proxy(Proxy.Type.HTTP, proxy.getAddress());
            HttpSender sender = new HttpUrlConnectionSender(Duration.ofSeconds(2), Duration.ofSeconds(5))
                    .withProxySelector(new ProxySelector() {
                        @Override
                        public List<Proxy> select(URI uri) {
                            return List.of("/direct".equals(uri.getPath()) ? Proxy.NO_PROXY : route);
                        }

                        @Override
                        public void connectFailed(URI uri, SocketAddress address, IOException e) {
                        }
                    });
            try (HttpSender.Response direct = sender.send(sender.get(url + "/direct").build());
                 HttpSender.Response proxied = sender.send(sender.get(url + "/proxied").build())) {
                assertThat(new String(direct.getBodyAsBytes(), StandardCharsets.UTF_8)).isEqualTo("origin");
                assertThat(new String(proxied.getBodyAsBytes(), StandardCharsets.UTF_8)).isEqualTo("proxy");
            }
        } finally {
            proxy.stop(0);
            origin.stop(0);
        }
    }

    @Test
    void aSelectorBoundSenderRoutesEachRedirectHopAndKeepsCredentialsWithTheirOrigin() throws Exception {
        List<String> proxiedAuthorization = new ArrayList<>();
        HttpServer proxy = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        proxy.createContext("/", exchange -> {
            proxiedAuthorization.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] bytes = "proxied".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        proxy.start();
        HttpServer origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin.createContext("/", exchange -> {
            // Unresolvable, so only the proxy can answer for it
            exchange.getResponseHeaders().add("Location", "http://blobs.invalid/blob");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        origin.start();
        try {
            Proxy route = new Proxy(Proxy.Type.HTTP, proxy.getAddress());
            HttpSender sender = new HttpUrlConnectionSender(Duration.ofSeconds(2), Duration.ofSeconds(5))
                    .withProxySelector(new ProxySelector() {
                        @Override
                        public List<Proxy> select(URI uri) {
                            return List.of("blobs.invalid".equals(uri.getHost()) ? route : Proxy.NO_PROXY);
                        }

                        @Override
                        public void connectFailed(URI uri, SocketAddress address, IOException e) {
                        }
                    });
            String url = "http://127.0.0.1:" + origin.getAddress().getPort() + "/tarball";
            try (HttpSender.Response response = sender.send(sender.get(url)
                    .withHeader("Authorization", "Bearer synthetic").build())) {
                assertThat(new String(response.getBodyAsBytes(), StandardCharsets.UTF_8)).isEqualTo("proxied");
            }
            assertThat(proxiedAuthorization).containsExactly((String) null);
        } finally {
            proxy.stop(0);
            origin.stop(0);
        }
    }

    @Test
    void aConstructorProxyCarriesEveryRequest() throws Exception {
        HttpServer proxy = serverAnswering("proxy");
        try {
            HttpSender sender = new HttpUrlConnectionSender(Duration.ofSeconds(2), Duration.ofSeconds(5),
                    new Proxy(Proxy.Type.HTTP, proxy.getAddress()));
            try (HttpSender.Response response = sender.send(sender.get("http://registry.invalid/a").build())) {
                assertThat(new String(response.getBodyAsBytes(), StandardCharsets.UTF_8)).isEqualTo("proxy");
            }
        } finally {
            proxy.stop(0);
        }
    }

    private static HttpServer serverAnswering(String body) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }


    @Test
    void withMultipartContentWithApplicationJsonType() throws Exception {
        HttpSender.Request request =
          new HttpUrlConnectionSender().newRequest("http://github.com")
            .withMultipartContent(HttpSender.Request.Builder.APPLICATION_JSON,
              "json", "{\"foo\":\"bar\"}")
            .build();
        assertThat(new String(request.getEntity())).matches(Pattern.compile("""
          --.*\r
          Content-Disposition: form-data; name="json"\r
          Content-Type: application/json\r
          \r
          \\{"foo":"bar"}\r
          --.*--\r
          """));
    }

    @Test
    void withMultipartContentWithApplicationJsonAndTextPlainType() throws Exception {
        HttpSender.Request request = new HttpUrlConnectionSender().newRequest("http://github.com")
          .withMultipartContent(HttpSender.Request.Builder.APPLICATION_JSON, "json", "{\"foo\":\"bar\"}")
          .withMultipartContent(HttpSender.Request.Builder.TEXT_PLAIN, "text", "abc123")
          .build();
        assertThat(new String(request.getEntity())).matches(Pattern.compile("""
          --.*\r
          Content-Disposition: form-data; name="json"\r
          Content-Type: application/json\r
          \r
          \\{"foo":"bar"}\r
          --.*\r
          Content-Disposition: form-data; name="text"\r
          Content-Type: text/plain\r
          \r
          abc123\r
          --.*--\r
          """));
    }

    @Test
    void withMultipartContentWithTextPlainAndFileType(@TempDir Path tempDir) throws Exception {
        Path path = tempDir.resolve("file.dat");
        Files.writeString(path, "The quick brown fox...");
        HttpSender.Request request = new HttpUrlConnectionSender().newRequest("http://github.com")
          .withMultipartContent(HttpSender.Request.Builder.TEXT_PLAIN, "text", "abc123")
          .withMultipartFile(path, "file")
          .build();
        assertThat(new String(request.getEntity())).matches(Pattern.compile("""
          --.*\r
          Content-Disposition: form-data; name="text"\r
          Content-Type: text/plain\r
          \r
          abc123\r
          --.*\r
          Content-Disposition: form-data; name="file"; filename="file.dat"\r
          Content-Type: application/octet-stream\r
          \r
          The quick brown fox...\r
          --.*--\r
          """));
    }
}
