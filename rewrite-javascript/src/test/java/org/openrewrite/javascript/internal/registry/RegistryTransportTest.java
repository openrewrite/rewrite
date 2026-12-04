/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.javascript.internal.registry;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.javascript.NodeRegistry;
import org.openrewrite.javascript.internal.lock.CannotKnow;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryTransportTest {
    private static NodeRegistry registry(String url) {
        return new NodeRegistry(null, url, null, null, null, null, false, null, true, false);
    }

    @Test
    void httpsUsesConnectAndDoesNotFallBackToTheRegistry() throws Exception {
        try (ServerSocket proxy = new ServerSocket(0)) {
            CompletableFuture<String> request = CompletableFuture.supplyAsync(() -> {
                try (var socket = proxy.accept()) {
                    socket.setSoTimeout(5000);
                    String first = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)).readLine();
                    socket.getOutputStream().write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    return first;
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            NpmRegistryClient client = new NpmRegistryClient(new HttpUrlConnectionSender())
                    .withTransport(new RegistryTransport(null, "http://127.0.0.1:" + proxy.getLocalPort(), ""));
            assertThatThrownBy(() -> client.getPackumentText(registry("https://registry.invalid/"), "synthetic", false))
                    .isInstanceOf(NodeRegistryException.class).hasMessageContaining("configured registry transport");
            assertThat(request.get(10, TimeUnit.SECONDS)).isEqualTo("CONNECT registry.invalid:443 HTTP/1.1");
        }
    }

    @Test
    void anExplicitBypassUsesDirectAndADifferentTransportCannotReuseItsCache() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger direct = new AtomicInteger();
        server.createContext("/", exchange -> {
            direct.incrementAndGet();
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        int refused;
        try (ServerSocket port = new ServerSocket(0)) {
            refused = port.getLocalPort();
        }
        try {
            NodeRegistry registry = registry("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            NpmRegistryClient base = new NpmRegistryClient(new HttpUrlConnectionSender(Duration.ofSeconds(1), Duration.ofSeconds(1)));
            String proxy = "http://127.0.0.1:" + refused;
            NpmRegistryClient bypass = base.withTransport(new RegistryTransport(proxy, proxy, ".127.0.0.1"));
            assertThat(bypass.getPackumentText(registry, "synthetic", false)).isEqualTo("{}");
            assertThat(bypass.getPackumentText(registry, "synthetic", false)).isEqualTo("{}");
            assertThat(direct).hasValue(1);
            assertThatThrownBy(() -> base.withTransport(new RegistryTransport(proxy, proxy, ""))
                    .getPackumentText(registry, "synthetic", false))
                    .isInstanceOf(NodeRegistryException.class).hasMessageContaining("configured registry transport");
            assertThat(direct).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void unsupportedCapabilitiesDoNotReachAnInjectedSenderOrExposeSecrets() {
        AtomicInteger sent = new AtomicInteger();
        HttpSender sender = request -> {
            sent.incrementAndGet();
            throw new AssertionError("must not send");
        };
        for (String proxy : new String[]{"http://user:synthetic-secret@localhost:1234", "https://localhost:1234", "socks5://localhost:1234", "http://[invalid"}) {
            assertThatThrownBy(() -> new NpmRegistryClient(sender).withTransport(new RegistryTransport(proxy, proxy, ""))
                    .getPackumentText(registry("https://registry.invalid/"), "synthetic", false))
                    .isInstanceOf(CannotKnow.class).hasMessageNotContaining("synthetic-secret");
        }
        assertThatThrownBy(() -> new RegistryTransport("http://localhost:1234", null, "").sender(sender, "http://registry.invalid/"))
                .isInstanceOf(CannotKnow.class).hasMessageContaining("withProxySelector");
        assertThat(sent).hasValue(0);
        assertThat(RegistryTransport.DEFAULT.sender(sender, "https://registry.invalid/")).isSameAs(sender);
        assertThatThrownBy(() -> new RegistryTransport("http://localhost:1234", null, "registry.invalid")
                .sender(sender, "http://registry.invalid/"))
                .isInstanceOf(CannotKnow.class).hasMessageContaining("withProxySelector");
    }

    @Test
    void npmAndPnpmUseTheirOwnProxyPrecedenceAndHostnameBypassRules() {
        ProxyRecorder sender = new ProxyRecorder();
        RegistryTransport npm = RegistryTransport.npm(Map.of("proxy", "http://localhost:1234", "https-proxy", "http://localhost:2345", "noproxy", ".example.test"), Map.of("HTTPS_PROXY", "http://localhost:3456"));
        npm.sender(sender, "https://registry.invalid/");
        assertThat(((InetSocketAddress) sender.route("https://registry.invalid/").address()).getPort()).isEqualTo(2345);
        npm.sender(sender, "http://registry.invalid/");
        assertThat(((InetSocketAddress) sender.route("http://registry.invalid/").address()).getPort()).isEqualTo(2345);
        npm.sender(sender, "https://example.test/");
        assertThat(sender.route("https://example.test/")).isEqualTo(Proxy.NO_PROXY);
        npm.sender(sender, "https://a.example.test/");
        assertThat(sender.route("https://a.example.test/")).isEqualTo(Proxy.NO_PROXY);
        npm.sender(sender, "https://notexample.test/");
        assertThat(sender.route("https://notexample.test/")).isNotEqualTo(Proxy.NO_PROXY);
        for (String noProxy : new String[]{"*", "example.test:443", "EXAMPLE.test"}) {
            RegistryTransport.npm(Map.of("proxy", "http://localhost:1234", "noproxy", noProxy), Map.of())
                    .sender(sender, "https://example.test/");
            assertThat(sender.route("https://example.test/")).isNotEqualTo(Proxy.NO_PROXY);
        }
        RegistryTransport pnpm = RegistryTransport.pnpm(Map.of("httpsProxy", "http://localhost:1234", "httpProxy", "http://localhost:2345"), Map.of());
        pnpm.sender(sender, "https://registry.invalid/");
        assertThat(((InetSocketAddress) sender.route("https://registry.invalid/").address()).getPort()).isEqualTo(1234);
        pnpm.sender(sender, "http://registry.invalid/");
        assertThat(((InetSocketAddress) sender.route("http://registry.invalid/").address()).getPort()).isEqualTo(2345);
        for (String key : new String[]{"ca", "cert", "key", "local-address"}) {
            assertThatThrownBy(() -> RegistryTransport.npm(Map.of(key, "strict-ssl".equals(key) ? false : "synthetic"), Map.of()))
                    .isInstanceOf(CannotKnow.class);
        }
    }

    @Test
    void tlsOptionsPreserveTheExistingInjectedSenderContract() {
        HttpSender custom = request -> { throw new AssertionError("selection only"); };
        for (Map<String, Object> config : java.util.List.of(Map.<String, Object>of("cafile", "synthetic-ca.pem"),
                Map.<String, Object>of("strict-ssl", false))) {
            RegistryTransport transport = RegistryTransport.npm(config, Map.of());
            assertThatThrownBy(() -> transport.sender(new HttpUrlConnectionSender(), "https://registry.invalid/"))
                    .isInstanceOf(CannotKnow.class).hasMessageContaining("TLS-capable HttpSender");
            assertThat(transport.sender(custom, "https://registry.invalid/")).isSameAs(custom);
        }
    }

    @Test
    void redirectsCannotCarryAnExplicitBypassOutsideItsHost() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger target = new AtomicInteger();
        server.createContext("/synthetic", exchange -> {
            exchange.getResponseHeaders().add("Location", "http://localhost:" + server.getAddress().getPort() + "/other");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        server.createContext("/other", exchange -> {
            target.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            NpmRegistryClient client = new NpmRegistryClient(new HttpUrlConnectionSender())
                    .withTransport(new RegistryTransport("http://127.0.0.1:1", null, "127.0.0.1"));
            assertThatThrownBy(() -> client.getPackumentText(registry("http://127.0.0.1:" + server.getAddress().getPort()), "synthetic", false))
                    .isInstanceOf(NodeRegistryException.class).hasMessageContaining("302");
            assertThat(target).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void theSelectorAppliesTheBypassToLaterHops() {
        ProxyRecorder sender = new ProxyRecorder();
        new RegistryTransport("http://localhost:1234", "http://localhost:1234", "internal.test")
                .sender(sender, "https://internal.test/");
        assertThat(sender.route("https://internal.test/a.tgz")).isEqualTo(Proxy.NO_PROXY);
        assertThat(((InetSocketAddress) sender.route("https://blobs.invalid/a.tgz").address()).getPort()).isEqualTo(1234);
    }

    static class ProxyRecorder implements HttpSender {
        ProxySelector selector;

        @Override
        public HttpSender withProxySelector(ProxySelector selector) {
            this.selector = selector;
            return this;
        }

        Proxy route(String url) {
            return selector.select(URI.create(url)).get(0);
        }

        @Override
        public Response send(Request request) {
            throw new AssertionError("selection only");
        }
    }
}
