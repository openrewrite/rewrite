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
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.apache.maven.model.Model;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.MavenResolution;
import org.openrewrite.maven.internal.MissingDependencyPoms;
import org.openrewrite.maven.internal.PomXmlRegistry;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;

/**
 * Resolves a pom's effective model and dependency graph with Maven's model builder and Maven Resolver.
 */
public final class DefaultMavenResolution implements MavenResolution {

    // The context keeps instances of this package's classes, so a key is per classloader: a test that uses this class
    // directly next to the MavenResolverClassLoader would otherwise read the other copy's instances
    private static final String LOADER = "@" + Integer.toHexString(System.identityHashCode(DefaultMavenResolution.class.getClassLoader()));
    private static final String SESSION_HANDLE_KEY = "org.openrewrite.maven.internal.resolution.handle" + LOADER;
    private static final String COLLECTOR_HANDLE_KEY = "org.openrewrite.maven.internal.resolution.collector" + LOADER;
    private static final String EFFECTIVE_MEMO_KEY = "org.openrewrite.maven.internal.resolution.effectiveMemo" + LOADER;

    private static final Scope[] RESOLVE_SCOPES = {Scope.Compile, Scope.Runtime, Scope.Test, Scope.Provided};

    public DefaultMavenResolution() {
    }

    @Override
    public ResolvedPom effectivePom(Pom requested, Iterable<String> activeProfiles, @Nullable String mavenVersion,
                                           MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingException {
        return buildEffectiveModel(requested, toList(activeProfiles), mavenVersion, downloader, ctx).pom;
    }

    // The effective pom plus the Maven Model and settings the dependency collector needs. The effective model already
    // had every scope's direct deps DM-injected by model building; the collector seeds a single verbose collect from
    // it. Model builds are served warm from the bytes cache, so rebuilding here (rather than stashing the Model on the
    // frozen ResolvedPom) stays cheap.
    private static EffectiveModel buildEffectiveModel(Pom requested, List<String> profiles,
                                                      @Nullable String mavenVersion, MavenPomDownloader downloader,
                                                      ExecutionContext ctx) throws MavenDownloadingException {
        MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
        Map<String, String> injected = PomXmlRegistry.injectedProperties(ctx);

        byte[] xml = PomXmlRegistry.get(ctx, requested);
        if (xml == null) {
            // No registry bytes match this requested pom: a synthetic Pom.builder() graph (rewrite-gradle), or a recipe
            // that mutated the requested pom and re-resolved without refreshing the registry. Print from the converter.
            xml = new PomToModelConverter().toXml(requested);
        }
        xml = ensureModelVersion(xml);

        // Effective-model memo: the mapped effective result is a pure function of the requested pom's bytes,
        // the active profiles, the Maven version and the reactor epoch. Keying on them lets repeated builds of the same
        // module skip ModelBuilder entirely — the resolution facade and the dependency-graph facade each build the same module's
        // effective pom, and a steady-state re-resolution loop rebuilds every module every cycle. The global epoch (bumped
        // by every UpdateMavenModel re-resolution) invalidates the whole memo when any reactor member mutates, so a mutated
        // parent is never served stale to an inheriting sibling; remote-only builds share one epoch and stay warm.
        Cache<String, EffectiveModel> memo = effectiveMemo(ctx);
        String memoKey = effectiveMemoKey(PomXmlRegistry.epoch(ctx), EffectiveModelBuilder.isRecipeRunning(ctx),
                profiles, mavenVersion, requested, xml);
        EffectiveModel memoized = memo.getIfPresent(memoKey);
        if (memoized != null) {
            if (ResolutionProfiler.ENABLED) {
                ResolutionProfiler.effectiveMemoHits.incrementAndGet();
            }
            return memoized;
        }
        if (ResolutionProfiler.ENABLED) {
            ResolutionProfiler.effectiveMemoMisses.incrementAndGet();
        }

        ReactorWorkspace reactor = new ReactorWorkspace(
                downloader.getProjectPoms(), PomXmlRegistry.pathSource(ctx), PomXmlRegistry.epoch(ctx));

        MavenSettings settings = downloader.getMavenSettings() != null ? downloader.getMavenSettings() : mctx.getSettings();
        ResolverSettings resolverSettings = new ResolverSettings(mctx, settings, profiles);
        List<MavenRepository> requestRepositories = resolverSettings.requestRepositories(
                requested.getEffectiveRepositories(),
                ResolverSettings.addLocalRepository(mctx),
                ResolverSettings.addCentralRepository(mctx),
                requested.getProperties());
        EffectiveSettings effectiveSettings = resolverSettings.effectiveSettings(injected, mavenVersion);

        SessionHandle handle = sessionHandle(ctx);
        ResolvedPom pom;
        Model effectiveModel;
        // A session per build, so the settings this build was given are the ones its requests use
        try (CloseableSession session = handle.sessionFactory.newSession(handle.localRepository, resolverSettings)) {
            // Root project build: a fresh per-build model cache (null store) so its own servedBy is complete — the
            // mapper reads this build's attribution directly, not an accumulated one.
            EffectiveModelBuilder modelBuilder = new EffectiveModelBuilder(
                    handle.sessionFactory.getRepositorySystem(), session, requestRepositories, null);
            ModelBuildingOutcome outcome = modelBuilder.build(xml, requested, effectiveSettings, reactor, ctx);
            if (!outcome.isSuccess()) {
                throw rethrow(outcome.getFailure());
            }
            BomGavAttributor attributor = new BomGavAttributor(modelBuilder, effectiveSettings, reactor, ctx, mctx.getPomCache());
            EffectivePomMapper mapper = new EffectivePomMapper(mctx.getPomCache(), attributor, reactor);
            pom = mapper.map(outcome, requested, profiles, injected).withMavenVersion(mavenVersion);
            effectiveModel = requireNonNull(outcome.getResult()).getEffectiveModel();
        }
        // The collect resolves transitives through the parent-merged effective repositories (declared order), not the
        // requested pom's own list, so a pom that inherits a repository from its parent attributes bytes to it (spark
        // declares gcs-maven-central-mirror before central in its parent, so bytes are attributed to the GCS mirror).
        List<MavenRepository> collectRepositories = resolverSettings.requestRepositories(
                modelRepositories(effectiveModel), ResolverSettings.addLocalRepository(mctx),
                ResolverSettings.addCentralRepository(mctx), requested.getProperties());
        EffectiveModel built = new EffectiveModel(pom, effectiveModel, requestRepositories, collectRepositories,
                effectiveSettings, resolverSettings, reactor);
        memo.put(memoKey, built);
        return built;
    }

    @SuppressWarnings("unchecked")
    private static Cache<String, EffectiveModel> effectiveMemo(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(EFFECTIVE_MEMO_KEY,
                k -> Caffeine.newBuilder().maximumSize(4096).recordStats().<String, EffectiveModel>build());
    }

    /** Memo hit/miss stats for the perf-correctness gate ({@code ReResolutionTest}). */
    static CacheStats effectiveMemoStats(ExecutionContext ctx) {
        return effectiveMemo(ctx).stats();
    }

    // The memo identity: reactor epoch + active profiles + Maven version + the requested pom's gav and exact bytes. The
    // gav keeps distinct modules apart at one epoch; the byte length + hash guards the rare synthetic graph that shares a
    // gav, so a memo hit only ever returns a result built from byte-identical input under the same profiles, Maven
    // version and epoch.
    private static String effectiveMemoKey(int epoch, boolean lenient, List<String> profiles,
                                           @Nullable String mavenVersion, Pom requested, byte[] xml) {
        return epoch + "|" + lenient + "|" + String.join(",", profiles) + "|" + mavenVersion + "|" +
                requested.getGav() + "|" +
                xml.length + ":" + Arrays.hashCode(xml);
    }

    // The parent-merged declared repositories the effective model carries, in declaration order (the request universe
    // the collect resolves and attributes bytes through). Unlike EffectivePomMapper's projected list this is unfiltered
    // by super-POM provenance — it is a resolution input, not output shape.
    private static List<MavenRepository> modelRepositories(Model effectiveModel) {
        List<MavenRepository> repositories = new ArrayList<>();
        for (Repository repo : effectiveModel.getRepositories()) {
            // Drop the canonical Maven Central (super-POM injected, or a declared central pointing at it): it is re-added
            // by the addCentralRepository seam, and letting it into the request universe would clobber a ctx-injected
            // repo sharing the id 'central' (e.g. a mock/mirror central).
            if (isCanonicalCentral(repo.getUrl())) {
                continue;
            }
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

    private static final class EffectiveModel {
        final ResolvedPom pom;
        final Model effectiveModel;
        final List<MavenRepository> requestRepositories;
        final List<MavenRepository> collectRepositories;
        final EffectiveSettings effectiveSettings;
        final ResolverSettings resolverSettings;
        final ReactorWorkspace reactor;

        EffectiveModel(ResolvedPom pom, Model effectiveModel, List<MavenRepository> requestRepositories,
                       List<MavenRepository> collectRepositories, EffectiveSettings effectiveSettings,
                       ResolverSettings resolverSettings, ReactorWorkspace reactor) {
            this.pom = pom;
            this.effectiveModel = effectiveModel;
            this.requestRepositories = requestRepositories;
            this.collectRepositories = collectRepositories;
            this.effectiveSettings = effectiveSettings;
            this.resolverSettings = resolverSettings;
            this.reactor = reactor;
        }
    }

    // --- dependency-graph routing ---------------------------------------------------------------------------------

    @Override
    public Map<Scope, List<ResolvedDependency>> dependencyGraph(
            ResolvedPom pom, Iterable<String> activeProfiles, MavenPomDownloader downloader, ExecutionContext ctx)
            throws MavenDownloadingExceptions {
        // A Maven-1 pom (<pomVersion>) is deliberately parsed without dependency resolution, so recipes like
        // ModernizeObsoletePoms can rewrite it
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

    // Builds the effective model, runs one verbose collect, and projects all four scopes. A direct-dependency
    // failure is captured with the partial projection rather than thrown.
    private static DependencyGraph resolveDependencyGraph(ResolvedPom callerPom, List<String> profiles,
                                                          MavenPomDownloader downloader, ExecutionContext ctx,
                                                          boolean directOnly) throws MavenDownloadingException {
        Pom requested = callerPom.getRequested();
        long t0 = ResolutionProfiler.ENABLED ? System.nanoTime() : 0;
        EffectiveModel effective =
                buildEffectiveModel(requested, profiles, callerPom.getMavenVersion(), downloader, ctx);
        if (ResolutionProfiler.ENABLED) {
            ResolutionProfiler.effectiveNanos.addAndGet(System.nanoTime() - t0);
        }
        // ResolvedPom.resolve's no-change contract: a value-unchanged re-resolution returns the caller's instance, whose
        // requested/requestedBom thread the PREVIOUS requested pom's declarations (UpdateMavenModel swaps a re-mapped
        // requested onto it). Thread against the caller's pom whenever the rebuilt pom's threading inputs are
        // value-equal, so consumers' reference lookups see the instances they already hold.
        ResolvedPom pom = threadingEqual(effective.pom, callerPom) ? callerPom : effective.pom;
        CollectorHandle handle = collectorHandle(ctx);
        long tCollect = ResolutionProfiler.ENABLED ? System.nanoTime() : 0;
        CollectedGraph outcome = handle.collector.collect(effective.effectiveModel, requested,
                effective.collectRepositories, effective.effectiveSettings, effective.resolverSettings, effective.reactor,
                handle.scratch, ctx, directOnly);
        if (ResolutionProfiler.ENABLED) {
            ResolutionProfiler.collectNanos.addAndGet(System.nanoTime() - tCollect);
        }
        MissingDependencyPoms.record(ctx, requested.getSourcePath(), outcome.getMissingDirectPoms());
        DependencyGraphMapper mapper = new DependencyGraphMapper(MavenExecutionContextView.view(ctx).getPomCache());
        long tProject = ResolutionProfiler.ENABLED ? System.nanoTime() : 0;
        try {
            DependencyGraph g = new DependencyGraph(pom, mapper.map(outcome, pom, requested, ctx), null);
            if (ResolutionProfiler.ENABLED) {
                ResolutionProfiler.projectNanos.addAndGet(System.nanoTime() - tProject);
            }
            return g;
        } catch (MavenDownloadingExceptions e) {
            Map<Scope, List<ResolvedDependency>> partial = e.getPartialResult() == null ?
                    new LinkedHashMap<>() : e.getPartialResult().getDependencies();
            return new DependencyGraph(pom, partial, e);
        }
    }

    // The dependency-threading inputs (requested dependencies + managed coordinates) compared by value; managed entries
    // align by g:a:classifier:type (unique on both sides) and ignore the resolved repository spelling and the threaded
    // requested/requestedBom instances, so a value-unchanged re-resolution reuses the caller's pom.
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

    private static final class DependencyGraph {
        final ResolvedPom pom;
        final Map<Scope, List<ResolvedDependency>> dependencies;
        final @Nullable MavenDownloadingExceptions failure;

        DependencyGraph(ResolvedPom pom, Map<Scope, List<ResolvedDependency>> dependencies, @Nullable MavenDownloadingExceptions failure) {
            this.pom = pom;
            this.dependencies = dependencies;
            this.failure = failure;
        }
    }

    private static CollectorHandle collectorHandle(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(COLLECTOR_HANDLE_KEY, k -> {
            try {
                long t0 = ResolutionProfiler.ENABLED ? System.nanoTime() : 0;
                Path scratch = Files.createTempDirectory("rewrite-maven-collect-");
                scratch.toFile().deleteOnExit();
                CollectorHandle h = new CollectorHandle(new DependencyGraphCollector(), scratch);
                if (ResolutionProfiler.ENABLED) {
                    ResolutionProfiler.bootstrapNanos.addAndGet(System.nanoTime() - t0);
                }
                return h;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
    }

    // Bootstrapped once per ExecutionContext; its RepositorySystem + shared RepositoryCache keep re-collects warm across
    // a reactor's modules. The collector (Closeable) is intentionally not closed; it dies with the ctx.
    private static final class CollectorHandle {
        final DependencyGraphCollector collector;
        final Path scratch;

        CollectorHandle(DependencyGraphCollector collector, Path scratch) {
            this.collector = collector;
            this.scratch = scratch;
        }
    }

    // Rewrite's RawPom parses poms with no explicit <modelVersion> (it defaults to 4.0.0); Maven's ModelBuilder rejects
    // them. Default it so the model builder deliberately reads the same lenient model rewrite's parser does.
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

    /** The repository system and its sessions' local repository, bootstrapped once per {@link ExecutionContext}. */
    private static final class SessionHandle {
        final RepositorySystemSessionFactory sessionFactory;
        final Path localRepository;

        SessionHandle(RepositorySystemSessionFactory sessionFactory, Path localRepository) {
            this.sessionFactory = sessionFactory;
            this.localRepository = localRepository;
        }
    }

    private static SessionHandle sessionHandle(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(SESSION_HANDLE_KEY, k -> {
            long t0 = ResolutionProfiler.ENABLED ? System.nanoTime() : 0;
            SessionHandle h = newSessionHandle();
            if (ResolutionProfiler.ENABLED) {
                ResolutionProfiler.bootstrapNanos.addAndGet(System.nanoTime() - t0);
            }
            return h;
        });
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
