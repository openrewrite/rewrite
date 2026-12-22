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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.stats.CacheStats;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Exclusion;
import org.apache.maven.model.Model;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.MavenResolution;
import org.openrewrite.maven.internal.MissingDependencyPoms;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenRepositoryCredentials;
import org.openrewrite.maven.tree.MavenRepositoryMirror;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;


/**
 * Resolves a pom's effective model and dependency graph with Maven's model builder and Maven Resolver.
 */
public final class DefaultMavenResolution implements MavenResolution {

    // Each key names the classloader, because a test can load this class twice. Each copy must read only its own
    // objects from the context.
    static final String LOADER =
            "@" + Integer.toHexString(System.identityHashCode(DefaultMavenResolution.class.getClassLoader()));
    private static final String SESSION_HANDLE_KEY = "org.openrewrite.maven.internal.resolution.handle" + LOADER;
    private static final String COLLECTOR_HANDLE_KEY = "org.openrewrite.maven.internal.resolution.collector" + LOADER;
    private static final String EFFECTIVE_MEMO_KEY = "org.openrewrite.maven.internal.resolution.effectiveMemo" + LOADER;

    // A unit of weight is one dependency, managed dependency or reactor pom, which takes about 150 bytes. The pom XML in
    // the key counts by its size. The limit is then about 150 MB, enough for about 600 modules that each import the
    // Spring Boot BOM.
    private static final int BYTES_PER_WEIGHT = 150;
    private static final int BASE_MODEL_WEIGHT = 50;
    private static final long MAX_MEMO_WEIGHT = 1_000_000;

    private static final Scope[] RESOLVE_SCOPES = {Scope.Compile, Scope.Runtime, Scope.Test, Scope.Provided};

    @Override
    public ResolvedPom effectivePom(Pom requested, Iterable<String> activeProfiles, @Nullable String mavenVersion,
                                    @Nullable List<MavenRepository> initialRepositories, MavenPomDownloader downloader,
                                    ExecutionContext ctx) throws MavenDownloadingException {
        return buildEffectiveModel(requested, toList(activeProfiles), mavenVersion, initialRepositories, downloader, ctx).pom;
    }

    // Builds the effective pom, along with the Maven model and settings that dependency collection needs.
    private static EffectiveModel buildEffectiveModel(Pom requested, List<String> profiles,
                                                      @Nullable String mavenVersion,
                                                      @Nullable List<MavenRepository> callerRepositories,
                                                      MavenPomDownloader downloader,
                                                      ExecutionContext ctx) throws MavenDownloadingException {
        // Null for a pom created without its builder, which skips the default of the field
        List<MavenRepository> initialRepositories = callerRepositories == null ?
                Collections.<MavenRepository>emptyList() : callerRepositories;
        MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
        Map<String, String> injected = PomXmlRegistry.injectedProperties(ctx);

        byte[] xml = PomXmlRegistry.get(ctx, requested);
        if (xml == null) {
            // No stored XML matches this pom. That happens for a pom built in code or changed by a recipe, so print
            // the XML from the pom itself.
            xml = new PomToModelConverter().toXml(requested);
        }
        xml = ensureModelVersion(xml);

        MavenSettings settings = downloader.getMavenSettings() != null ? downloader.getMavenSettings() : mctx.getSettings();
        ResolverSettings resolverSettings = new ResolverSettings(mctx, settings, profiles);
        // Every repository held as an object, which can carry credentials: the caller's, then the pom's own. No pom
        // and no settings declare the caller's, such as the repositories of a Gradle project.
        List<MavenRepository> declared = concat(initialRepositories, requested.getEffectiveRepositories());
        List<MavenRepository> requestRepositories = resolverSettings.requestRepositories(
                declared,
                ResolverSettings.addLocalRepository(mctx),
                ResolverSettings.addCentralRepository(mctx),
                requested.getProperties());
        EffectiveSettings effectiveSettings = resolverSettings.effectiveSettings(injected, mavenVersion);

        // Remembers each built model, keyed by everything the build reads. The key includes an epoch that each
        // re-resolution bumps, so a changed parent is never served stale to its modules. The key leaves out the
        // project poms, which can differ between two downloaders at the same epoch, so a hit also requires the
        // cached build's reactor lookups to match what this downloader holds.
        Map<Path, Pom> projectPoms = PomXmlRegistry.current(ctx, downloader.getProjectPoms());
        int epoch = PomXmlRegistry.epoch(ctx);
        EpochCache<EffectiveMemoKey, EffectiveModel> memo = effectiveMemo(ctx);
        EffectiveMemoKey memoKey = effectiveMemoKey(epoch, EffectiveModelBuilder.isRecipeRunning(ctx),
                profiles, mavenVersion, requested, xml, injected, PomXmlRegistry.projectRoot(ctx),
                requestRepositories, effectiveSettings, settings, mctx);
        EffectiveModel memoized = memo.at(epoch).getIfPresent(memoKey);
        if (memoized != null && memoized.reactor.servedSamePoms(projectPoms)) {
            return memoized;
        }

        ReactorWorkspace reactor = new ReactorWorkspace(
                projectPoms, pom -> PomXmlRegistry.get(ctx, pom), epoch);

        SessionHandle handle = sessionHandle(ctx);
        ResolvedPom pom;
        Model effectiveModel;
        // Each build gets its own session, so its requests use the settings given to this build.
        try (CloseableSession session = handle.sessionFactory.newSession(handle.localRepository, resolverSettings)) {
            // No shared model cache here. This build then records which repository served every pom it reads.
            EffectiveModelBuilder modelBuilder = new EffectiveModelBuilder(
                    handle.sessionFactory.getRepositorySystem(), session, requestRepositories, null, true);
            ModelBuildingOutcome outcome = modelBuilder.build(xml, requested, effectiveSettings, reactor, ctx);
            if (!outcome.isSuccess()) {
                throw rethrow(outcome.getFailure());
            }
            BomGavAttributor attributor = new BomGavAttributor(modelBuilder, effectiveSettings, reactor, ctx, mctx.getPomCache());
            EffectivePomMapper mapper = new EffectivePomMapper(mctx.getPomCache(), attributor, reactor);
            pom = mapper.map(outcome, requested, profiles, injected, initialRepositories).withMavenVersion(mavenVersion);
            effectiveModel = requireNonNull(outcome.getResult()).getEffectiveModel();
        } finally {
            reactor.releaseModels();
        }
        // Collect dependencies from the effective model's repositories, which include those inherited from parents.
        // A repository declared only in a parent then gets credit for the files it serves. The model lists all of
        // them without credentials, so restore those of the declared repositories.
        List<MavenRepository> fromModel = withCredentialsOf(modelRepositories(effectiveModel), declared);
        // The caller's repositories are in no pom, so the model lacks them. They come first, as they do when
        // building the model.
        List<MavenRepository> collectRepositories = resolverSettings.requestRepositories(
                withoutCentral(concat(initialRepositories, fromModel)),
                ResolverSettings.addLocalRepository(mctx),
                ResolverSettings.addCentralRepository(mctx), requested.getProperties());
        EffectiveModel built = new EffectiveModel(pom, collectedModel(effectiveModel), requestRepositories,
                collectRepositories, effectiveSettings, resolverSettings, reactor);
        memo.put(epoch, memoKey, built);
        return built;
    }

    private static EpochCache<EffectiveMemoKey, EffectiveModel> effectiveMemo(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(EFFECTIVE_MEMO_KEY, k -> new EpochCache<>(Caffeine.newBuilder()
                .maximumWeight(MAX_MEMO_WEIGHT)
                .weigher((EffectiveMemoKey key, EffectiveModel model) -> model.weight() + key.weight())
                .recordStats()
                .build()));
    }

    // Only what dependency collection reads. The effective model also holds an InputLocation for every element, which
    // takes several times the memory of the dependencies themselves.
    static Model collectedModel(Model effective) {
        Model model = new Model();
        model.setGroupId(effective.getGroupId());
        model.setArtifactId(effective.getArtifactId());
        model.setVersion(effective.getVersion());
        model.setPackaging(effective.getPackaging());
        model.setDependencies(withoutLocations(effective.getDependencies()));
        if (effective.getDependencyManagement() != null) {
            DependencyManagement management = new DependencyManagement();
            management.setDependencies(withoutLocations(effective.getDependencyManagement().getDependencies()));
            model.setDependencyManagement(management);
        }
        return model;
    }

    private static List<Dependency> withoutLocations(List<Dependency> dependencies) {
        List<Dependency> copies = new ArrayList<>(dependencies.size());
        for (Dependency dependency : dependencies) {
            Dependency copy = new Dependency();
            copy.setGroupId(dependency.getGroupId());
            copy.setArtifactId(dependency.getArtifactId());
            copy.setVersion(dependency.getVersion());
            copy.setType(dependency.getType());
            copy.setClassifier(dependency.getClassifier());
            copy.setScope(dependency.getScope());
            copy.setSystemPath(dependency.getSystemPath());
            copy.setOptional(dependency.getOptional());
            for (Exclusion exclusion : dependency.getExclusions()) {
                Exclusion exclusionCopy = new Exclusion();
                exclusionCopy.setGroupId(exclusion.getGroupId());
                exclusionCopy.setArtifactId(exclusion.getArtifactId());
                copy.addExclusion(exclusionCopy);
            }
            copies.add(copy);
        }
        return copies;
    }

    /** Hit and miss counts of the effective model cache, which {@code ReResolutionTest} checks. */
    static CacheStats effectiveMemoStats(ExecutionContext ctx) {
        return effectiveMemo(ctx).current().stats();
    }

    /** The number of cached effective models, which {@code ReResolutionTest} checks. */
    static long effectiveMemoSize(ExecutionContext ctx) {
        Cache<EffectiveMemoKey, EffectiveModel> memo = effectiveMemo(ctx).current();
        memo.cleanUp();
        return memo.estimatedSize();
    }

    // A cache hit must come from the exact same pom bytes, profiles, Maven version, epoch, injected properties,
    // source path, project root, request repositories (including credentials), and settings.
    private static EffectiveMemoKey effectiveMemoKey(int epoch, boolean lenient, List<String> profiles,
                                                     @Nullable String mavenVersion, Pom requested, byte[] xml,
                                                     Map<String, String> injected, @Nullable Path projectRoot,
                                                     List<MavenRepository> requestRepositories,
                                                     EffectiveSettings effectiveSettings,
                                                     @Nullable MavenSettings settings,
                                                     MavenExecutionContextView mctx) {
        List<RepoKey> repoKeys = new ArrayList<>(requestRepositories.size());
        for (MavenRepository repo : requestRepositories) {
            repoKeys.add(RepoKey.from(repo));
        }
        return new EffectiveMemoKey(
                epoch,
                lenient,
                new ArrayList<>(profiles),
                mavenVersion,
                requested.getGav(),
                requested.getSourcePath(),
                projectRoot,
                ByteBuffer.wrap(xml.clone()),
                new LinkedHashMap<>(injected),
                effectiveSettings.cacheKey(mctx.getActivationSystemProperties()),
                repoKeys,
                SettingsKey.from(mctx, settings)
        );
    }

    @lombok.Value
    private static class EffectiveMemoKey {
        int epoch;
        boolean lenient;
        List<String> profiles;
        @Nullable
        String mavenVersion;
        ResolvedGroupArtifactVersion gav;
        @Nullable
        Path sourcePath;
        @Nullable
        Path projectRoot;
        ByteBuffer xml;
        Map<String, String> injected;
        EffectiveSettings.CacheKey effectiveSettings;
        List<RepoKey> requestRepositories;
        SettingsKey settings;

        int weight() {
            return xml.remaining() / BYTES_PER_WEIGHT;
        }
    }

    @lombok.Value
    private static class RepoKey {
        @Nullable
        String id;
        String uri;
        @Nullable
        String releases;
        @Nullable
        String snapshots;
        boolean knownToExist;
        @Nullable
        String username;
        @lombok.ToString.Exclude
        @Nullable
        String password;

        static RepoKey from(MavenRepository repo) {
            return new RepoKey(repo.getId(), repo.getUri(), repo.getReleases(), repo.getSnapshots(),
                    repo.isKnownToExist(), repo.getUsername(), repo.getPassword());
        }
    }

    @lombok.Value
    private static class SettingsKey {
        @Nullable
        String localRepository;
        RepoKey contextLocalRepository;
        boolean addLocalRepository;
        boolean addCentralRepository;
        List<MavenRepositoryMirror> mirrors;
        List<MavenRepositoryCredentials> credentials;
        List<ServerKey> servers;
        List<ProxyKey> proxies;

        static SettingsKey from(MavenExecutionContextView mctx, @Nullable MavenSettings settings) {
            List<ServerKey> serverKeys = new ArrayList<>();
            if (settings != null && settings.getServers() != null) {
                for (MavenSettings.Server s : settings.getServers().getServers()) {
                    List<HeaderKey> headers = new ArrayList<>();
                    Long timeout = null;
                    if (s.getConfiguration() != null) {
                        timeout = s.getConfiguration().getTimeout();
                        if (s.getConfiguration().getHttpHeaders() != null) {
                            for (MavenSettings.HttpHeader h : s.getConfiguration().getHttpHeaders()) {
                                headers.add(new HeaderKey(h.getName(), h.getValue()));
                            }
                        }
                    }
                    serverKeys.add(new ServerKey(s.getId(), s.getUsername(), s.getPassword(), timeout, headers));
                }
            }
            List<ProxyKey> proxyKeys = new ArrayList<>();
            if (settings != null && settings.getProxies() != null) {
                for (MavenSettings.Proxy p : settings.getProxies().getProxies()) {
                    proxyKeys.add(new ProxyKey(p.getId(), p.getActive(), p.getProtocol(), p.getHost(), p.getPort(),
                            p.getUsername(), p.getPassword(), p.getNonProxyHosts()));
                }
            }
            return new SettingsKey(
                    settings == null ? null : settings.getLocalRepository(),
                    RepoKey.from(mctx.getLocalRepository()),
                    ResolverSettings.addLocalRepository(mctx),
                    ResolverSettings.addCentralRepository(mctx),
                    new ArrayList<>(mctx.getMirrors(settings)),
                    new ArrayList<>(mctx.getCredentials(settings)),
                    serverKeys,
                    proxyKeys
            );
        }
    }

    @lombok.Value
    private static class ServerKey {
        String id;
        @Nullable
        String username;
        @lombok.ToString.Exclude
        @Nullable
        String password;
        @Nullable
        Long timeout;
        List<HeaderKey> headers;
    }

    @lombok.Value
    private static class HeaderKey {
        @Nullable
        String name;
        @lombok.ToString.Exclude
        @Nullable
        String value;
    }

    @lombok.Value
    private static class ProxyKey {
        @Nullable
        String id;
        @Nullable
        Boolean active;
        @Nullable
        String protocol;
        @Nullable
        String host;
        @Nullable
        Integer port;
        @Nullable
        String username;
        @lombok.ToString.Exclude
        @Nullable
        String password;
        @Nullable
        String nonProxyHosts;
    }

    private static List<MavenRepository> concat(List<MavenRepository> first, List<MavenRepository> second) {
        if (first.isEmpty()) {
            return second;
        }
        List<MavenRepository> repositories = new ArrayList<>(first.size() + second.size());
        repositories.addAll(first);
        repositories.addAll(second);
        return repositories;
    }

    // Skip Maven Central, which requestRepositories adds back when allowed. Keeping it here would replace a context
    // repository that also uses the id "central", such as a mirror.
    private static List<MavenRepository> withoutCentral(List<MavenRepository> repositories) {
        List<MavenRepository> kept = new ArrayList<>(repositories.size());
        for (MavenRepository repo : repositories) {
            if (!isCanonicalCentral(repo.getUri())) {
                kept.add(repo);
            }
        }
        return kept;
    }

    // The effective model lists repositories as the pom XML does, without credentials. Restore those of the
    // repository objects the caller and the pom hold.
    private static List<MavenRepository> withCredentialsOf(List<MavenRepository> fromModel, List<MavenRepository> known) {
        List<MavenRepository> repositories = new ArrayList<>(fromModel.size());
        for (MavenRepository repo : fromModel) {
            for (MavenRepository knownRepo : known) {
                repo = ResolverSettings.keepCredentials(repo, knownRepo);
            }
            repositories.add(repo);
        }
        return repositories;
    }

    // The effective model's repositories in declared order, including those inherited from parents. Dependency
    // collection downloads from these.
    private static List<MavenRepository> modelRepositories(Model effectiveModel) {
        List<MavenRepository> repositories = new ArrayList<>();
        for (Repository repo : effectiveModel.getRepositories()) {
            repositories.add(new MavenRepository(repo.getId(), repo.getUrl(),
                    enabled(repo.getReleases()), enabled(repo.getSnapshots()), false, null, null, null, null));
        }
        return repositories;
    }

    private static boolean isCanonicalCentral(@Nullable String url) {
        if (url == null) {
            return false;
        }
        String normalized = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        return normalized.equals(MavenRepository.MAVEN_CENTRAL.getUri());
    }

    private static @Nullable String enabled(@Nullable RepositoryPolicy policy) {
        return policy == null ? null : policy.getEnabled();
    }

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class EffectiveModel {
        final ResolvedPom pom;
        final Model effectiveModel;
        final List<MavenRepository> requestRepositories;
        final List<MavenRepository> collectRepositories;
        final EffectiveSettings effectiveSettings;
        final ResolverSettings resolverSettings;
        final ReactorWorkspace reactor;

        int weight() {
            int managed = effectiveModel.getDependencyManagement() == null ? 0 :
                    effectiveModel.getDependencyManagement().getDependencies().size();
            return BASE_MODEL_WEIGHT + effectiveModel.getDependencies().size() + managed +
                    reactor.getProjectPoms().size();
        }
    }

    // --- dependency graph -----------------------------------------------------------------------------------------

    @Override
    public Map<Scope, List<ResolvedDependency>> dependencyGraph(
            ResolvedPom pom, Iterable<String> activeProfiles, MavenPomDownloader downloader, ExecutionContext ctx)
            throws MavenDownloadingExceptions {
        // Skip dependencies for a Maven 1 pom, so recipes like ModernizeObsoletePoms can still rewrite it.
        if (pom.getRequested().getObsoletePomVersion() != null) {
            Map<Scope, List<ResolvedDependency>> empty = new LinkedHashMap<>();
            for (Scope scope : RESOLVE_SCOPES) {
                empty.put(scope, new ArrayList<>());
            }
            return empty;
        }
        DependencyGraph graph;
        try {
            graph = resolveDependencyGraph(pom, toList(activeProfiles), downloader, ctx, false);
        } catch (MavenDownloadingException e) {
            throw MavenDownloadingExceptions.append(null, e);
        }
        if (graph.failure != null) {
            throw graph.failure;
        }
        return graph.dependencies;
    }

    @Override
    public List<ResolvedDependency> directDependencies(
            ResolvedPom pom, Scope scope, MavenPomDownloader downloader, ExecutionContext ctx)
            throws MavenDownloadingExceptions {
        if (pom.getRequested().getObsoletePomVersion() != null) {
            return new ArrayList<>();
        }
        DependencyGraph graph;
        try {
            graph = resolveDependencyGraph(pom, toList(pom.getActiveProfiles()), downloader, ctx, true);
        } catch (MavenDownloadingException e) {
            throw MavenDownloadingExceptions.append(null, e);
        }
        if (graph.dependencies.containsKey(scope)) {
            return graph.dependencies.get(scope);
        }
        if (graph.failure != null) {
            throw graph.failure;
        }
        return new ArrayList<>();
    }

    @Override
    public List<ResolvedDependency> dependencyGraphScope(
            ResolvedPom pom, Scope scope, MavenPomDownloader downloader, ExecutionContext ctx)
            throws MavenDownloadingExceptions {
        if (pom.getRequested().getObsoletePomVersion() != null) {
            return new ArrayList<>();
        }
        DependencyGraph graph;
        try {
            graph = resolveDependencyGraph(pom, toList(pom.getActiveProfiles()), downloader, ctx, false);
        } catch (MavenDownloadingException e) {
            throw MavenDownloadingExceptions.append(null, e);
        }
        if (graph.dependencies.containsKey(scope)) {
            return graph.dependencies.get(scope);
        }
        if (graph.failure != null) {
            throw graph.failure;
        }
        return new ArrayList<>();
    }

    // Builds the effective model, collects the graph once and maps all four scopes. A download failure is returned
    // with the partial result instead of being thrown.
    private static DependencyGraph resolveDependencyGraph(ResolvedPom callerPom, List<String> profiles,
                                                          MavenPomDownloader downloader, ExecutionContext ctx,
                                                          boolean directOnly) throws MavenDownloadingException {
        Pom requested = callerPom.getRequested();
        EffectiveModel effective =
                buildEffectiveModel(requested, profiles, callerPom.getMavenVersion(),
                        callerPom.getInitialRepositories(), downloader, ctx);
        // When nothing changed, reuse the caller's pom. The dependencies then point at the declarations the caller
        // already holds, so lookups by reference still work.
        ResolvedPom pom = threadingEqual(effective.pom, callerPom) ? callerPom : effective.pom;
        CollectorHandle handle = collectorHandle(ctx);
        // Build a workspace for the caller's current projectPoms rather than reusing effective.reactor, which may
        // have come from a memoized effective-model build with a different/empty reactor that didn't touch sibling deps.
        Map<Path, Pom> projectPoms = PomXmlRegistry.current(ctx, downloader.getProjectPoms());
        ReactorWorkspace collectReactor = new ReactorWorkspace(
                projectPoms, pomItem -> PomXmlRegistry.get(ctx, pomItem), PomXmlRegistry.epoch(ctx));
        CollectedGraph outcome = handle.collector.collect(effective.effectiveModel, requested,
                effective.collectRepositories, effective.effectiveSettings, effective.resolverSettings, collectReactor,
                handle.scratch, ctx, directOnly);
        MissingDependencyPoms.record(ctx, requested.getSourcePath(), outcome.getMissingDirectPoms());
        DependencyGraphMapper mapper = new DependencyGraphMapper(MavenExecutionContextView.view(ctx).getPomCache());
        try {
            return new DependencyGraph(pom, mapper.map(outcome, pom, requested, ctx), null);
        } catch (MavenDownloadingExceptions e) {
            Map<Scope, List<ResolvedDependency>> partial = e.getPartialResult() == null ?
                    new LinkedHashMap<>() : e.getPartialResult().getDependencies();
            return new DependencyGraph(pom, partial, e);
        }
    }

    // True when both poms request the same dependencies and manage the same versions, scopes and exclusions. Managed
    // entries are matched by group, artifact, classifier and type.
    private static boolean threadingEqual(ResolvedPom rebuilt, ResolvedPom caller) {
        if (!rebuilt.getRequestedDependencies().equals(caller.getRequestedDependencies())) {
            return false;
        }
        List<ResolvedManagedDependency> a = rebuilt.getDependencyManagement();
        List<ResolvedManagedDependency> b = caller.getDependencyManagement();
        if (a.size() != b.size()) {
            return false;
        }
        Map<String, ResolvedManagedDependency> byKey = new HashMap<>(b.size() * 2);
        for (ResolvedManagedDependency dm : b) {
            byKey.put(dmKey(dm), dm);
        }
        for (ResolvedManagedDependency dm : a) {
            ResolvedManagedDependency other = byKey.get(dmKey(dm));
            if (other == null ||
                    !Objects.equals(dm.getVersion(), other.getVersion()) ||
                    dm.getScope() != other.getScope() ||
                    !Objects.equals(dm.getExclusions(), other.getExclusions())) {
                return false;
            }
        }
        return true;
    }

    private static String dmKey(ResolvedManagedDependency dm) {
        return dm.getGroupId() + ':' + dm.getArtifactId() + ':' +
                (dm.getClassifier() == null ? "" : dm.getClassifier()) + ':' +
                (dm.getType() == null ? "jar" : dm.getType());
    }

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class DependencyGraph {
        final ResolvedPom pom;
        final Map<Scope, List<ResolvedDependency>> dependencies;
        final @Nullable MavenDownloadingExceptions failure;
    }

    private static CollectorHandle collectorHandle(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(COLLECTOR_HANDLE_KEY, k -> {
            try {
                Path scratch = Files.createTempDirectory("rewrite-maven-collect-");
                scratch.toFile().deleteOnExit();
                return new CollectorHandle(new DependencyGraphCollector(), scratch);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    // Created once per ExecutionContext, so its caches stay warm across a project's modules. The collector is never
    // closed. It lives as long as the context.
    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class CollectorHandle {
        final DependencyGraphCollector collector;
        final Path scratch;
    }

    // Rewrite's parser accepts a pom with no <modelVersion>, but Maven's model builder rejects it. Add 4.0.0 so both
    // accept the same poms.
    static byte[] ensureModelVersion(byte[] xml) {
        String s = new String(xml, StandardCharsets.UTF_8);
        if (s.contains("<modelVersion")) {
            return xml;
        }
        int projectOpen = s.indexOf("<project");
        if (projectOpen < 0) {
            return xml;
        }
        int tagClose = s.indexOf('>', projectOpen);
        if (tagClose < 0 || s.charAt(tagClose - 1) == '/') {
            return xml;
        }
        return (s.substring(0, tagClose + 1) + "<modelVersion>4.0.0</modelVersion>" + s.substring(tagClose + 1))
                .getBytes(StandardCharsets.UTF_8);
    }

    private static MavenDownloadingException rethrow(@Nullable Throwable failure) {
        if (failure instanceof MavenDownloadingException) {
            return (MavenDownloadingException) failure;
        }
        if (failure instanceof RuntimeException) {
            throw (RuntimeException) failure;
        }
        throw new IllegalStateException("Effective model build failed", failure);
    }

    // --- repository system session -------------------------------------------------------------------------------

    /** The repository system and the local repository its sessions use, created once per {@link ExecutionContext}. */
    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class SessionHandle {
        final RepositorySystemSessionFactory sessionFactory;
        final Path localRepository;
    }

    private static SessionHandle sessionHandle(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(SESSION_HANDLE_KEY, k -> newSessionHandle());
    }

    private static SessionHandle newSessionHandle() {
        try {
            Path scratch = Files.createTempDirectory("rewrite-maven-session-");
            scratch.toFile().deleteOnExit();
            return new SessionHandle(new RepositorySystemSessionFactory(), scratch.resolve("lrm"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> toList(Iterable<String> iterable) {
        List<String> list = new ArrayList<>();
        for (String s : iterable) {
            list.add(s);
        }
        return list;
    }

    private static <T> T requireNonNull(@Nullable T value) {
        if (value == null) {
            throw new IllegalStateException("Expected a non-null resolution result");
        }
        return value;
    }
}
