/*
 * Copyright 2020 the original author or authors.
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
package org.openrewrite.maven.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.binder.cache.CaffeineCacheMetrics;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.tree.*;

import java.net.URI;
import java.util.Optional;

public class InMemoryMavenPomCache implements MavenPomCache {
    @Value
    public static class MetadataKey {
        URI repository;
        GroupArtifactVersion gav;
    }

    private final Cache<ResolvedGroupArtifactVersion, Optional<Pom>> pomCache;
    private final Cache<ResolvedGroupArtifactVersion, Integer> missingPomCache;
    private final Cache<ResolvedGroupArtifactVersion, Integer> jarResponseCache;
    private final Cache<ResolvedGroupArtifactVersion, Optional<byte[]>> pomBytesCache;
    private final Cache<ResolvedGroupArtifactVersion, Optional<byte[]>> gradleModuleBytesCache;
    private final Cache<MetadataKey, Optional<MavenMetadata>> mavenMetadataCache;
    private final Cache<MavenRepository, Optional<MavenRepository>> repositoryCache;
    private final Cache<ResolvedGroupArtifactVersion, ResolvedPom> dependencyCache;

    public InMemoryMavenPomCache() {
        this(
                Caffeine.newBuilder()
                        .recordStats()
                        .maximumSize(100_000)
                        .build(),
                Caffeine.newBuilder()
                        .recordStats()
                        .maximumSize(100_000)
                        .build(),
                Caffeine.newBuilder()
                        .recordStats()
                        .maximumSize(10_000)
                        .build(),
                Caffeine.newBuilder()
                        .recordStats()
                        .maximumSize(100_000)
                        .build()
        );
    }

    public InMemoryMavenPomCache(String cacheNickname,
                                 Cache<ResolvedGroupArtifactVersion, Optional<Pom>> pomCache,
                                 Cache<MetadataKey, Optional<MavenMetadata>> mavenMetadataCache,
                                 Cache<MavenRepository, Optional<MavenRepository>> repositoryCache,
                                 Cache<ResolvedGroupArtifactVersion, ResolvedPom> dependencyCache) {

        this.pomCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry, pomCache, "Maven POMs - " + cacheNickname);
        // These are built here so the public constructors keep their signatures.
        // They hold as many entries as the default pom cache.
        this.missingPomCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry,
                Caffeine.newBuilder().recordStats().maximumSize(100_000).build(), "Missing Maven POMs - " + cacheNickname);
        this.jarResponseCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry,
                Caffeine.newBuilder().recordStats().maximumSize(100_000).build(), "Maven jar responses - " + cacheNickname);
        this.pomBytesCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry,
                Caffeine.newBuilder().recordStats().maximumSize(100_000).build(), "Maven POM bytes - " + cacheNickname);
        this.gradleModuleBytesCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry,
                Caffeine.newBuilder().recordStats().maximumSize(100_000).build(), "Gradle module bytes - " + cacheNickname);
        this.mavenMetadataCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry, mavenMetadataCache, "Maven metadata - " + cacheNickname);
        this.repositoryCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry, repositoryCache, "Maven repositories - " + cacheNickname);
        this.dependencyCache = CaffeineCacheMetrics.monitor(Metrics.globalRegistry, dependencyCache, "Resolved dependency POMs - " + cacheNickname);
    }

    public InMemoryMavenPomCache(Cache<ResolvedGroupArtifactVersion, Optional<Pom>> pomCache,
                                 Cache<MetadataKey, Optional<MavenMetadata>> mavenMetadataCache,
                                 Cache<MavenRepository, Optional<MavenRepository>> repositoryCache,
                                 Cache<ResolvedGroupArtifactVersion, ResolvedPom> dependencyCache) {
        this("default", pomCache, mavenMetadataCache, repositoryCache, dependencyCache);
    }

    @Override
    public @Nullable ResolvedPom getResolvedDependencyPom(ResolvedGroupArtifactVersion dependency) {
        return dependencyCache.getIfPresent(dependency);
    }

    @Override
    public void putResolvedDependencyPom(ResolvedGroupArtifactVersion dependency, ResolvedPom resolved) {
        dependencyCache.put(dependency, resolved.deduplicate());
    }

    @Override
    public @Nullable Optional<MavenMetadata> getMavenMetadata(URI repo, GroupArtifactVersion gav) {
        return mavenMetadataCache.getIfPresent(new MetadataKey(repo, gav));
    }

    @Override
    public void putMavenMetadata(URI repo, GroupArtifactVersion gav, @Nullable MavenMetadata metadata) {
        mavenMetadataCache.put(new MetadataKey(repo, gav), Optional.ofNullable(metadata));
    }

    @Override
    public @Nullable Optional<Pom> getPom(ResolvedGroupArtifactVersion gav) {
        return pomCache.getIfPresent(gav);
    }

    @Override
    public void putPom(ResolvedGroupArtifactVersion gav, @Nullable Pom pom) {
        pomCache.put(gav, Optional.ofNullable(pom));
    }

    @Override
    public void putMissingPom(ResolvedGroupArtifactVersion gav, int responseCode) {
        missingPomCache.put(gav, responseCode);
        putPom(gav, null);
    }

    @Override
    public @Nullable Integer getMissingPomResponseCode(ResolvedGroupArtifactVersion gav) {
        return missingPomCache.getIfPresent(gav);
    }

    @Override
    public void putJarResponseCode(ResolvedGroupArtifactVersion gav, int responseCode) {
        jarResponseCache.put(gav, responseCode);
    }

    @Override
    public @Nullable Integer getJarResponseCode(ResolvedGroupArtifactVersion gav) {
        return jarResponseCache.getIfPresent(gav);
    }

    @Override
    public @Nullable Optional<byte[]> getPomBytes(ResolvedGroupArtifactVersion gav) {
        return pomBytesCache.getIfPresent(gav);
    }

    @Override
    public void putPomBytes(ResolvedGroupArtifactVersion gav, byte @Nullable [] bytes) {
        pomBytesCache.put(gav, Optional.ofNullable(bytes));
    }

    @Override
    public @Nullable Optional<byte[]> getGradleModuleBytes(ResolvedGroupArtifactVersion gav) {
        return gradleModuleBytesCache.getIfPresent(gav);
    }

    @Override
    public void putGradleModuleBytes(ResolvedGroupArtifactVersion gav, byte @Nullable [] bytes) {
        gradleModuleBytesCache.put(gav, Optional.ofNullable(bytes));
    }

    @Override
    public @Nullable Optional<MavenRepository> getNormalizedRepository(MavenRepository repository) {
        return repositoryCache.getIfPresent(repository);
    }

    @Override
    public void putNormalizedRepository(MavenRepository repository, MavenRepository normalized) {
        repositoryCache.put(repository, Optional.ofNullable(normalized));
    }
}
