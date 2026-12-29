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

import lombok.Getter;
import org.eclipse.aether.ConfigurationProperties;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.RepositoryCache;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.RepositorySystemSession.SessionBuilder;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.impl.VersionRangeResolver;
import org.eclipse.aether.impl.VersionResolver;
import org.eclipse.aether.resolution.ResolutionErrorPolicy;
import org.eclipse.aether.supplier.SessionBuilderSupplier;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;
import org.eclipse.aether.util.repository.SimpleResolutionErrorPolicy;
import org.eclipse.aether.spi.connector.filter.RemoteRepositoryFilterSource;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.transport.file.FileTransporterFactory;

import org.jspecify.annotations.Nullable;

import java.io.Closeable;
import java.util.HashMap;
import java.util.Map;

/**
 * Creates Maven Resolver's {@link RepositorySystem} and opens sessions on it. All sessions share one
 * {@link RepositoryCache}. {@link DefaultMavenResolution} keeps one factory per {@code ExecutionContext} and opens one
 * session per effective model build.
 */
public class RepositorySystemSessionFactory implements Closeable {

    private final SystemSupplier supplier = new SystemSupplier();

    @Getter
    private final RepositorySystem repositorySystem = supplier.get();

    // Selects in-memory locks instead of Maven Resolver's default file locks.
    static final String NAMED_LOCK_FACTORY_KEY = "aether.syncContext.named.factory";
    static final String NAMED_LOCK_FACTORY_LOCAL = "rwlock-local";

    // Shared by every session, so pom and model results are reused across builds.
    private final RepositoryCache repositoryCache = new DefaultRepositoryCache();

    /**
     * Opens a session that never writes files. Its other settings match the sessions that Maven 3.9 opens.
     *
     * @param settings the session's mirrors, credentials and repository requests
     */
    public CloseableSession newSession(ResolverSettings settings) {
        SessionBuilder builder = new SessionBuilderSupplier(repositorySystem).get()
                .setCache(repositoryCache)
                .setConfigProperty(ConfigurationProperties.USER_AGENT, userAgent())
                .setLocalRepositoryManager(new NoLocalRepository())
                .setConfigProperty(RepositoryFiles.SESSION_KEY, supplier.repositoryFiles())
                .setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_IGNORE)
                // Use each repository's own update policy.
                .setUpdatePolicy(null)
                // Cache only "not found" answers for metadata. MavenPomCache remembers missing poms.
                .setResolutionErrorPolicy(
                        new SimpleResolutionErrorPolicy(0, ResolutionErrorPolicy.CACHE_NOT_FOUND))
                // Search the repositories that dependency poms declare for their own dependencies too.
                .setIgnoreArtifactDescriptorRepositories(false)
                // Tolerate missing or invalid dependency poms, as mvn dependency:tree does.
                .setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(true, true))
                // Use in-memory locks. The default is a file per artifact.
                .setConfigProperty(NAMED_LOCK_FACTORY_KEY, NAMED_LOCK_FACTORY_LOCAL)
                // Mirror and authenticate repositories that poms declare, the same way as the request repositories.
                .setMirrorSelector(settings.mirrorSelector())
                .setAuthenticationSelector(settings.authenticationSelector())
                .setConfigProperty(ResolverSettings.SESSION_KEY, settings);
        return builder.build();
    }

    private static String userAgent() {
        return "OpenRewrite-Maven (Java " + System.getProperty("java.version") + "; " +
                System.getProperty("os.name") + " " + System.getProperty("os.version") + ")";
    }

    @Override
    public void close() {
        repositorySystem.shutdown();
    }

    /**
     * Maven Resolver's standard {@link RepositorySystemSupplier} with three changes. Poms and metadata are read into
     * memory with {@link RepositoryFiles}, so versions are resolved by {@link MetadataVersionResolver}.
     * {@link HttpSenderTransporter.Factory} is the only HTTP transport. Repository filters are off, because they
     * download extra files that Maven 3.9 does not. {@link DependencyGraphCollector.SystemSupplier} extends this class,
     * so it gets the same changes.
     */
    static class SystemSupplier extends RepositorySystemSupplier {

        private @Nullable RepositoryFiles repositoryFiles;
        private @Nullable MetadataVersionResolver metadataVersionResolver;

        RepositoryFiles repositoryFiles() {
            if (repositoryFiles == null) {
                repositoryFiles = new RepositoryFiles(getTransporterProvider(), getRepositoryLayoutProvider());
            }
            return repositoryFiles;
        }

        private MetadataVersionResolver metadataVersionResolver() {
            if (metadataVersionResolver == null) {
                metadataVersionResolver = new MetadataVersionResolver(new RepositoryMetadataReader(repositoryFiles()));
            }
            return metadataVersionResolver;
        }

        @Override
        protected VersionResolver createVersionResolver() {
            return metadataVersionResolver();
        }

        @Override
        protected VersionRangeResolver createVersionRangeResolver() {
            return metadataVersionResolver();
        }

        @Override
        protected Map<String, TransporterFactory> createTransporterFactories() {
            Map<String, TransporterFactory> factories = new HashMap<>();
            factories.put(FileTransporterFactory.NAME, new FileTransporterFactory());
            // No Apache transport, so HttpSenderTransporter handles every http and https request.
            factories.put("openrewrite-http", new HttpSenderTransporter.Factory());
            return factories;
        }

        @Override
        protected Map<String, RemoteRepositoryFilterSource> createRemoteRepositoryFilterSources() {
            return new HashMap<>();
        }
    }
}
