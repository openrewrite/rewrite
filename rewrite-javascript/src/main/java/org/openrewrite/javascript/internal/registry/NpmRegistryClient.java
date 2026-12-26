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

import org.jspecify.annotations.Nullable;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.ipc.http.HttpUrlConnectionSender;
import org.openrewrite.javascript.NodeRegistry;
import org.openrewrite.javascript.internal.registry.NodeRegistryException.Reason;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterOutputStream;

/**
 * The registry documents and tarballs the lock regeneration ports read, as the registry serves them, cached in
 * memory per run.
 */
public class NpmRegistryClient {
    // https://github.com/npm/registry/blob/main/docs/responses/package-metadata.md
    private static final String PACKUMENT_ACCEPT =
            "application/vnd.npm.install-v1+json; q=1.0, application/json; q=0.8, */*";

    private static final String FULL_ACCEPT = "application/json";

    private final HttpSender httpSender;
    private final RegistryTransport transport;
    // Never let a response obtained with one credential bypass another project's registry authorization.
    // Registry values are memory-only keys; credentials are not embedded in printable URL/cache-key strings.
    private final Map<NodeRegistry, Map<String, byte[]>> tarballCache = new ConcurrentHashMap<>();
    // deflated, as a large lock reads hundreds of megabytes of packuments
    private final Map<NodeRegistry, Map<String, byte[]>> documentCache = new ConcurrentHashMap<>();
    // each regeneration asks for its route again
    private final Map<RegistryTransport, NpmRegistryClient> bound = new ConcurrentHashMap<>();

    public NpmRegistryClient(HttpSender httpSender) {
        this(httpSender, RegistryTransport.DEFAULT);
    }

    private NpmRegistryClient(HttpSender httpSender, RegistryTransport transport) {
        this.httpSender = httpSender;
        this.transport = transport;
    }

    /**
     * The client bound to a transport, with its own credential and response caches. No response fetched on another route
     * can satisfy a request on this route, including one whose configuration must be refused.
     */
    public NpmRegistryClient withTransport(RegistryTransport transport) {
        return bound.computeIfAbsent(transport, t -> new NpmRegistryClient(httpSender, t));
    }

    /**
     * The packument as the registry serves it: abbreviated ({@code application/vnd.npm.install-v1+json}) or,
     * with {@code fullMetadata}, full ({@code application/json}, with publish times). Cached per run.
     */
    public String getPackumentText(NodeRegistry registry, String name, boolean fullMetadata) {
        String key = (fullMetadata ? "full:" : "corgi:") + registry.getUrl() + "#" + name;
        return document(registry, key, () -> send(registry, name, null, base(registry) + "/" + Urls.encodeName(name),
                fullMetadata ? FULL_ACCEPT : PACKUMENT_ACCEPT, true));
    }

    /**
     * The single-version manifest as the registry serves it. Cached per run.
     */
    public String getManifestText(NodeRegistry registry, String name, String version) {
        String key = "manifest:" + registry.getUrl() + "#" + name + "@" + version;
        return document(registry, key, () -> send(registry, name, version,
                base(registry) + "/" + Urls.encodeName(name) + "/" + version, FULL_ACCEPT, false));
    }

    /**
     * Another document the registry serves for a package version, at {@code url} (an attestations bundle). Cached
     * per run.
     */
    public String getDocumentText(NodeRegistry registry, String name, String version, String url) {
        return document(registry, "document:" + url, () -> send(registry, name, version, url, FULL_ACCEPT, false));
    }

    private String document(NodeRegistry registry, String key, Supplier<byte[]> fetch) {
        Map<String, byte[]> cache = documentCache.computeIfAbsent(registry, r -> new ConcurrentHashMap<>());
        byte[] deflated = cache.get(key);
        if (deflated != null) {
            return new String(inflate(deflated), StandardCharsets.UTF_8);
        }
        guard(registry);
        byte[] body = fetch.get();
        cache.put(key, deflate(body));
        return new String(body, StandardCharsets.UTF_8);
    }

    private static byte[] deflate(byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Deflater fast = new Deflater(Deflater.BEST_SPEED);
        try (DeflaterOutputStream deflating = new DeflaterOutputStream(out, fast)) {
            deflating.write(body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            fast.end();
        }
        return out.toByteArray();
    }

    private static byte[] inflate(byte[] deflated) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(deflated.length * 8);
        try (InflaterOutputStream inflating = new InflaterOutputStream(out)) {
            inflating.write(deflated);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    /**
     * The raw gzipped tarball bytes from {@code dist.tarball}, cached per url. Needed to reproduce
     * a Yarn Berry checksum, which hashes the tarball's repacked contents.
     */
    public byte[] getTarball(NodeRegistry registry, String name, @Nullable String version, String tarballUrl) {
        Map<String, byte[]> cache = tarballCache.computeIfAbsent(registry, r -> new ConcurrentHashMap<>());
        byte[] cached = cache.get(tarballUrl);
        if (cached == null) {
            cached = send(registry, name, version, tarballUrl, HttpSender.Request.Builder.APPLICATION_JSON, false);
            cache.put(tarballUrl, cached);
        }
        return cached;
    }

    private byte[] send(NodeRegistry registry, String name, @Nullable String version, String url,
                        String accept, boolean packument) {
        guard(registry);
        if (hasAuthorization(registry) && !sameHttpsAuthority(registry.getUrl(), url)) {
            throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry), name, version,
                    "Registry credentials cannot be safely applied outside the configured HTTPS authority", null);
        }
        HttpSender sender = transport.sender(httpSender, url);
        HttpSender.Request request;
        try {
            HttpSender.Request.Builder builder = sender.get(url).accept(accept);
            applyAuth(builder, registry);
            request = builder.build();
        } catch (Exception e) {
            throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry), name, version,
                    "Invalid registry URL: " + Urls.stripUserinfo(url), null);
        }
        try (HttpSender.Response response = sender.send(request)) {
            int code = response.getCode();
            if (code == 401 || code == 403) {
                throw new NodeRegistryException(Reason.AUTH_FAILED, safeUrl(registry), name, version,
                        "HTTP " + code + " from " + Urls.stripUserinfo(url) + unresolvedCredentialsHint(registry), null);
            }
            if (code == 404) {
                Reason reason = packument ? Reason.PACKAGE_NOT_FOUND : Reason.VERSION_NOT_FOUND;
                throw new NodeRegistryException(reason, safeUrl(registry), name, version,
                        "HTTP 404 from " + Urls.stripUserinfo(url), null);
            }
            if (!response.isSuccessful()) {
                throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry), name, version,
                        "HTTP " + code + " from " + Urls.stripUserinfo(url), null);
            }
            return response.getBodyAsBytes();
        } catch (NodeRegistryException e) {
            throw e;
        } catch (Exception e) {
            throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry), name, version,
                    "Failed to fetch " + Urls.stripUserinfo(url) + " through the configured registry transport (" + failureKind(e) + ")", null);
        }
    }

    private static String failureKind(Exception failure) {
        Throwable cause = failure;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName();
    }

    private void guard(NodeRegistry registry) {
        if (hasAuthorization(registry) && !isHttps(registry.getUrl())) {
            throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry),
                    "Registry credentials require HTTPS; anonymous fallback cannot honor this configuration");
        }
        if (registry.isUnresolvedPlaceholders()) {
            throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry),
                    "Registry URL contains unresolved environment placeholders: " + safeUrl(registry));
        }
        // The default sender cannot load a custom CA or disable strict SSL; fail loud rather than
        // ignore the config and later throw an opaque handshake error.
        if ((registry.getCafile() != null || !registry.isStrictSsl()) &&
                httpSender.getClass() == HttpUrlConnectionSender.class) {
            throw new NodeRegistryException(Reason.UNREACHABLE, safeUrl(registry),
                    "Registry " + safeUrl(registry) + " requires a custom CA (cafile/strict-ssl) but no " +
                            "TLS-capable HttpSender was injected");
        }
    }

    /**
     * Why a rejected request may not have authenticated: its {@code .npmrc} credentials reference variables
     * that were unset where the recipe ran. Empty when every placeholder resolved.
     */
    private static String unresolvedCredentialsHint(NodeRegistry registry) {
        List<String> placeholders = registry.getUnresolvedCredentialPlaceholders();
        if (placeholders.isEmpty()) {
            return "";
        }
        return "; .npmrc credentials for this registry reference " + String.join(", ", placeholders) + ", which " +
                (placeholders.size() == 1 ? "is" : "are") + " not set in the environment the recipe runs in";
    }

    private static void applyAuth(HttpSender.Request.Builder builder, NodeRegistry registry) {
        // The request boundary rejects credentialed non-TLS and other-authority targets before this method.
        // Anonymous registries remain usable over HTTP.
        if (!isHttps(registry.getUrl())) {
            return;
        }
        if (registry.getAuthToken() != null) {
            builder.withAuthentication("Bearer", registry.getAuthToken());
        } else if (registry.getAuthBase64() != null) {
            builder.withAuthentication("Basic", registry.getAuthBase64());
        } else if (registry.getUsername() != null) {
            builder.withBasicAuthentication(registry.getUsername(), registry.getPassword());
        }
    }

    private static boolean hasAuthorization(NodeRegistry registry) {
        if (registry.getAuthToken() != null) {
            return !StringUtils.isBlank(registry.getAuthToken());
        }
        if (registry.getAuthBase64() != null) {
            return !StringUtils.isBlank(registry.getAuthBase64());
        }
        return !StringUtils.isBlank(registry.getUsername());
    }

    private static boolean sameHttpsAuthority(String registry, String target) {
        try {
            URI from = URI.create(registry);
            URI to = URI.create(target);
            return "https".equalsIgnoreCase(from.getScheme()) && "https".equalsIgnoreCase(to.getScheme()) &&
                   from.getHost() != null && from.getHost().equalsIgnoreCase(to.getHost()) &&
                   (from.getPort() < 0 ? 443 : from.getPort()) == (to.getPort() < 0 ? 443 : to.getPort());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean isHttps(String url) {
        return url.regionMatches(true, 0, "https://", 0, "https://".length());
    }

    private static String base(NodeRegistry registry) {
        String url = safeUrl(registry);
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    /**
     * The registry URL with any userinfo stripped, so a {@code user:token@host} credential never reaches a failure
     * detail.
     */
    private static String safeUrl(NodeRegistry registry) {
        return Urls.stripUserinfo(registry.getUrl());
    }
}
