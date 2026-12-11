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
import org.eclipse.aether.resolution.ResolutionErrorPolicy;
import org.eclipse.aether.supplier.SessionBuilderSupplier;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;
import org.eclipse.aether.util.repository.SimpleResolutionErrorPolicy;
import org.eclipse.aether.spi.connector.filter.RemoteRepositoryFilterSource;
import org.eclipse.aether.spi.connector.transport.TransporterFactory;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.transport.file.FileTransporterFactory;

import java.io.Closeable;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * Creates Maven Resolver's {@link RepositorySystem} and opens sessions on it. All sessions share one
 * {@link RepositoryCache}. {@link DefaultMavenResolution} keeps one factory per {@code ExecutionContext} and opens one
 * session per effective model build.
 */
public class RepositorySystemSessionFactory implements Closeable {

    @Getter
    private final RepositorySystem repositorySystem;

    @Getter
    private final ResolutionOptions options;

    // Selects in-memory locks instead of Maven Resolver's default file locks.
    static final String NAMED_LOCK_FACTORY_KEY = "aether.syncContext.named.factory";
    static final String NAMED_LOCK_FACTORY_LOCAL = "rwlock-local";

    // Shared by every session, so pom and model results are reused across builds.
    private final RepositoryCache repositoryCache = new DefaultRepositoryCache();

    public RepositorySystemSessionFactory(ResolutionOptions options) {
        this.options = options;
        this.repositorySystem = new SystemSupplier().get();
    }

    public RepositorySystemSessionFactory() {
        this(ResolutionOptions.DEFAULT);
    }

    /**
     * Opens a session that uses a private local repository. Its settings match the sessions that Maven 3.9 opens.
     *
     * @param localRepositoryScratch a private directory for this run, so resolution never writes to {@code ~/.m2}
     * @param settings               the session's mirrors, credentials and repository requests
     */
    public CloseableSession newSession(Path localRepositoryScratch, ResolverSettings settings) {
        SessionBuilder builder = new SessionBuilderSupplier(repositorySystem).get()
                .setCache(repositoryCache)
                .setConfigProperty(ConfigurationProperties.USER_AGENT, userAgent())
                .withLocalRepositoryBaseDirectories(localRepositoryScratch)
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
                // Use in-memory locks. No other process shares this local repository, and file locks keep files open
                // until a large project runs out of file handles.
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
     * Maven Resolver's standard {@link RepositorySystemSupplier} with two changes.
     * {@link HttpSenderTransporter.Factory} is the only HTTP transport. Repository filters are off, because they
     * download extra files that Maven 3.9 does not. {@link DependencyGraphCollector.SystemSupplier} extends this class,
     * so it gets the same changes.
     */
    static class SystemSupplier extends RepositorySystemSupplier {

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
