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
package org.openrewrite.gradle.internal.gradle99;

import org.gradle.api.credentials.Credentials;
import org.gradle.api.credentials.PasswordCredentials;
import org.gradle.authentication.Authentication;
import org.gradle.authentication.http.BasicAuthentication;
import org.gradle.authentication.http.DigestAuthentication;
import org.gradle.authentication.http.HttpHeaderAuthentication;
import org.gradle.internal.authentication.AllSchemesAuthentication;
import org.gradle.internal.authentication.AuthenticationInternal;
import org.gradle.internal.resource.ExternalResource;
import org.gradle.internal.resource.ExternalResourceName;
import org.gradle.internal.resource.ReadableContent;
import org.gradle.internal.resource.ResourceExceptions;
import org.gradle.internal.resource.connector.ResourceConnectorFactory;
import org.gradle.internal.resource.connector.ResourceConnectorSpecification;
import org.gradle.internal.resource.metadata.DefaultExternalResourceMetaData;
import org.gradle.internal.resource.metadata.ExternalResourceMetaData;
import org.gradle.internal.resource.transfer.ExternalResourceConnector;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.internal.MavenPomDownloader.HttpSenderResponseException;
import org.openrewrite.maven.internal.MavenRepositoryRequests;
import org.openrewrite.maven.tree.MavenRepository;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Gradle's transport for http and https repositories, sending through rewrite's {@link HttpSender} the same way Maven
 * resolution does: without credentials first, then with them when the repository answers with a 4xx. It replaces
 * Gradle's own transport, which the bundle leaves out.
 */
final class RewriteResourceConnectorFactory implements ResourceConnectorFactory {

    private static final ThreadLocal<@Nullable MavenRepositoryRequests> REQUESTS = new ThreadLocal<>();
    private static final ThreadLocal<@Nullable CachedMetadata> CACHED = new ThreadLocal<>();
    private static final ThreadLocal<@Nullable Path> DOWNLOADS = new ThreadLocal<>();

    /**
     * Sets how the resolution about to run on this thread sends requests and which metadata files it already has. Gradle
     * creates a repository's connector on this thread, and then uses it on others.
     *
     * @param downloads Where a file is while it downloads, which should be on the disk that Gradle then keeps it on.
     */
    static void use(MavenRepositoryRequests requests, CachedMetadata cached, Path downloads) {
        REQUESTS.set(requests);
        CACHED.set(cached);
        DOWNLOADS.set(downloads);
    }

    static void clear() {
        REQUESTS.remove();
        CACHED.remove();
        DOWNLOADS.remove();
    }

    @Override
    public Set<String> getSupportedProtocols() {
        return new HashSet<>(Arrays.asList("http", "https"));
    }

    @Override
    public Set<Class<? extends Authentication>> getSupportedAuthentication() {
        return new HashSet<>(Arrays.asList(BasicAuthentication.class, DigestAuthentication.class, HttpHeaderAuthentication.class,
                AllSchemesAuthentication.class));
    }

    @Override
    public ExternalResourceConnector createResourceConnector(ResourceConnectorSpecification connection) {
        String username = null;
        String password = null;
        for (Authentication authentication : connection.getAuthentications()) {
            Credentials credentials = authentication instanceof AuthenticationInternal ?
                    ((AuthenticationInternal) authentication).getCredentials() : null;
            if (credentials instanceof PasswordCredentials) {
                username = ((PasswordCredentials) credentials).getUsername();
                password = ((PasswordCredentials) credentials).getPassword();
            }
        }
        MavenRepositoryRequests requests = REQUESTS.get();
        CachedMetadata cached = CACHED.get();
        Path downloads = DOWNLOADS.get();
        if (requests == null || cached == null || downloads == null) {
            throw new IllegalStateException("Gradle set up a repository outside of GradleResolution.resolve");
        }
        return new Connector(requests, cached, downloads, username, password);
    }

    private static final class Connector implements ExternalResourceConnector {
        private final MavenRepositoryRequests requests;
        private final CachedMetadata cached;
        private final Path downloads;
        private final @Nullable String username;
        private final @Nullable String password;

        Connector(MavenRepositoryRequests requests, CachedMetadata cached, Path downloads,
                  @Nullable String username, @Nullable String password) {
            this.requests = requests;
            this.cached = cached;
            this.downloads = downloads;
            this.username = username;
            this.password = password;
        }

        @Override
        public <T> @Nullable T withContent(ExternalResourceName location, boolean revalidate,
                                           ExternalResource.ContentAndMetadataAction<T> action) {
            URI uri = location.getUri();
            if (uri.toString().endsWith(".sha1") && cached.keeps(uri.toString().replaceFirst("\\.sha1$", ""))) {
                // Without a checksum to compare with another repository's copy, Gradle gets the file itself, which is then kept
                return null;
            }
            if (!cached.keeps(uri.toString())) {
                return withDownload(uri, action);
            }
            byte[] content = cached.get(uri, () -> send(uri, repository -> requests.send(repository, HttpSender.Method.GET, uri.toString())));
            if (content == null) {
                return null;
            }
            try {
                return action.execute(new ByteArrayInputStream(content), new DefaultExternalResourceMetaData(uri, 0, content.length));
            } catch (IOException e) {
                throw ResourceExceptions.getFailed(uri, e);
            }
        }

        /**
         * Goes through a file, since a jar can be larger than what is left of the heap.
         */
        private <T> @Nullable T withDownload(URI uri, ExternalResource.ContentAndMetadataAction<T> action) {
            Path download = null;
            try {
                Files.createDirectories(downloads);
                Path file = download = Files.createTempFile(downloads, "rewrite-gradle", ".download");
                Long size = send(uri, repository -> {
                    requests.download(repository, uri.toString(), file);
                    return Files.size(file);
                });
                if (size == null) {
                    return null;
                }
                try (InputStream content = Files.newInputStream(file)) {
                    return action.execute(content, new DefaultExternalResourceMetaData(uri, 0, size));
                }
            } catch (IOException e) {
                throw ResourceExceptions.getFailed(uri, e);
            } finally {
                if (download != null) {
                    //noinspection ResultOfMethodCallIgnored
                    download.toFile().delete();
                }
            }
        }

        @Override
        public @Nullable ExternalResourceMetaData getMetaData(ExternalResourceName location, boolean revalidate) {
            URI uri = location.getUri();
            if (cached.keeps(uri.toString())) {
                // Gradle gets the file next, and finds out then whether it exists
                return new DefaultExternalResourceMetaData(uri, 0, -1);
            }
            byte[] found = send(uri, repository -> requests.send(repository, HttpSender.Method.HEAD, uri.toString()));
            return found == null ? null : new DefaultExternalResourceMetaData(uri, 0, -1);
        }

        @Override
        public @Nullable List<String> list(ExternalResourceName parent) {
            // Maven repositories list versions in maven-metadata.xml, which Gradle reads first
            return null;
        }

        @Override
        public void upload(ReadableContent resource, ExternalResourceName destination) {
            throw new UnsupportedOperationException("The bundled Gradle resolver does not publish");
        }

        /**
         * @return what the request gives, or null when the repository does not have the resource.
         */
        private <T> @Nullable T send(URI uri, RepositoryRequest<T> request) {
            MavenRepository.Builder builder = MavenRepository.builder()
                    .id(uri.getHost())
                    .uri(uri.getScheme() + "://" + uri.getRawAuthority());
            if (username != null && password != null) {
                builder.username(username).password(password);
            }
            MavenRepository repository = builder.build();
            try {
                return request.send(repository);
            } catch (HttpSenderResponseException e) {
                Integer status = e.getResponseCode();
                if (status != null && (status == 404 || status == 410)) {
                    return null;
                }
                throw ResourceExceptions.getFailed(uri, e);
            } catch (IOException e) {
                throw ResourceExceptions.getFailed(uri, e);
            }
        }
    }

    private interface RepositoryRequest<T> {
        T send(MavenRepository repository) throws HttpSenderResponseException, IOException;
    }
}
