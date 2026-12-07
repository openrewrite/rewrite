/*
 * Copyright 2022 the original author or authors.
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

import org.jspecify.annotations.Nullable;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.URISyntaxException;
import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * {@link HttpURLConnection}-based {@link HttpSender}.
 *
 * @author Jonathan Schneider
 * @author Johnny Lim
 */
public class HttpUrlConnectionSender implements HttpSender {
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 1000;
    private static final int DEFAULT_READ_TIMEOUT_MS = 10000;

    private final int connectTimeoutMs;
    private final int readTimeoutMs;
    private final @Nullable Proxy proxy;
    private final @Nullable ProxySelector proxySelector;
    private final boolean followRedirects;

    /**
     * Creates a sender with the specified timeouts but uses the default proxy settings.
     *
     * @param connectTimeout connect timeout when establishing a connection
     * @param readTimeout    read timeout when receiving a response
     */
    public HttpUrlConnectionSender(Duration connectTimeout, Duration readTimeout) {
        this(connectTimeout, readTimeout, null);
    }

    /**
     * Creates a sender with the specified timeouts and proxy settings.
     *
     * @param connectTimeout connect timeout when establishing a connection
     * @param readTimeout    read timeout when receiving a response
     * @param proxy          proxy to use when establishing a connection
     * @since 1.2.0
     */
    public HttpUrlConnectionSender(Duration connectTimeout, Duration readTimeout, @Nullable Proxy proxy) {
        this(connectTimeout, readTimeout, proxy, null, true);
    }

    private HttpUrlConnectionSender(Duration connectTimeout, Duration readTimeout, @Nullable Proxy proxy,
                                    @Nullable ProxySelector proxySelector, boolean followRedirects) {
        this.followRedirects = followRedirects;
        this.proxySelector = proxySelector;
        this.connectTimeoutMs = (int) connectTimeout.toMillis();
        this.readTimeoutMs = (int) readTimeout.toMillis();
        this.proxy = proxy;
    }

    /**
     * Use the default timeouts and proxy settings for the sender.
     */
    public HttpUrlConnectionSender() {
        this.connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS;
        this.readTimeoutMs = DEFAULT_READ_TIMEOUT_MS;
        this.proxy = null;
        this.proxySelector = null;
        this.followRedirects = true;
    }

    @Override
    public HttpUrlConnectionSender withProxy(Proxy proxy) {
        // A subclass may carry TLS or request behavior which a base-class clone would discard.
        if (getClass() != HttpUrlConnectionSender.class) {
            throw new UnsupportedOperationException("Custom HttpUrlConnectionSender must implement withProxy");
        }
        return new HttpUrlConnectionSender(Duration.ofMillis(connectTimeoutMs), Duration.ofMillis(readTimeoutMs), proxy, null, false);
    }

    @Override
    public HttpUrlConnectionSender withProxySelector(ProxySelector selector) {
        if (getClass() != HttpUrlConnectionSender.class) {
            throw new UnsupportedOperationException("Custom HttpUrlConnectionSender must implement withProxySelector");
        }
        return new HttpUrlConnectionSender(Duration.ofMillis(connectTimeoutMs), Duration.ofMillis(readTimeoutMs), null,
                selector, false);
    }

    @Override
    public Response send(Request request) {
        if (proxySelector == null) {
            return exchange(request, request.getUrl(), proxy, true);
        }
        // The withProxySelector contract: a redirect is followed only by asking the selector again for its target.
        URL url = request.getUrl();
        boolean sendAuthorization = true;
        for (int hop = 0; ; hop++) {
            Response response = exchange(request, url, select(proxySelector, url), sendAuthorization);
            // HttpURLConnection's own limit, http.maxRedirects
            URL next = hop < 20 ? redirect(request, url, response) : null;
            if (next == null) {
                return response;
            }
            response.close();
            sendAuthorization &= sameOrigin(url, next);
            url = next;
        }
    }

    private static Proxy select(ProxySelector selector, URL url) {
        try {
            return selector.select(url.toURI()).get(0);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /**
     * Where a GET or HEAD is redirected: to http or https, but never from https down to http.
     */
    private static @Nullable URL redirect(Request request, URL from, Response response) {
        int code = response.getCode();
        if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308 ||
            request.getMethod() != Method.GET && request.getMethod() != Method.HEAD) {
            return null;
        }
        for (Map.Entry<String, List<String>> header : response.getHeaders().entrySet()) {
            if ("Location".equalsIgnoreCase(header.getKey()) && !header.getValue().isEmpty()) {
                try {
                    URL to = new URL(from, header.getValue().get(0));
                    if ("https".equals(to.getProtocol())) {
                        return to;
                    }
                    return "http".equals(to.getProtocol()) && "http".equals(from.getProtocol()) ? to : null;
                } catch (MalformedURLException e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static boolean sameOrigin(URL a, URL b) {
        return a.getProtocol().equals(b.getProtocol()) && a.getHost().equalsIgnoreCase(b.getHost()) &&
               (a.getPort() == -1 ? a.getDefaultPort() : a.getPort()) == (b.getPort() == -1 ? b.getDefaultPort() : b.getPort());
    }

    private Response exchange(Request request, URL url, @Nullable Proxy route, boolean sendAuthorization) {
        HttpURLConnection con;
        try {
            con = (HttpURLConnection) (route != null ? url.openConnection(route) : url.openConnection());
            con.setInstanceFollowRedirects(followRedirects);
            if (request.getConnectTimeout() != null) {
                con.setConnectTimeout((int) request.getConnectTimeout().toMillis());
            } else {
                con.setConnectTimeout(connectTimeoutMs);
            }
            if (request.getReadTimeout() != null) {
                con.setReadTimeout((int) request.getReadTimeout().toMillis());
            } else {
                con.setReadTimeout(readTimeoutMs);
            }
            Method method = request.getMethod();
            con.setRequestMethod(method.name());

            for (Map.Entry<String, String> header : request.getRequestHeaders().entrySet()) {
                if (sendAuthorization || !"Authorization".equalsIgnoreCase(header.getKey())) {
                    con.setRequestProperty(header.getKey(), header.getValue());
                }
            }

            if (method != Method.GET) {
                con.setDoOutput(true);
                try (OutputStream os = con.getOutputStream()) {
                    os.write(request.getEntity());
                    os.flush();
                }
            }

            int status = con.getResponseCode();

            Runnable onClose = () -> {
                try {
                    con.disconnect();
                } catch (Exception ignore) {
                }
            };

            InputStream is;
            if (con.getErrorStream() != null) {
                is = con.getErrorStream();
            } else if (status < 400 && con.getInputStream() != null) {
                is = con.getInputStream();
            } else {
                return new Response(status, new ByteArrayInputStream(new byte[0]), con.getHeaderFields(), onClose);
            }
            return new Response(status, is, con.getHeaderFields(), onClose);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
