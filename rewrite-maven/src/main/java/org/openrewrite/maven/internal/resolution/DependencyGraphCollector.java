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

import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.MavenPomCache;
import org.apache.maven.model.Model;
import org.apache.maven.model.resolution.UnresolvableModelException;
import org.eclipse.aether.ConfigurationProperties;
import org.eclipse.aether.DefaultRepositoryCache;
import org.eclipse.aether.RepositoryCache;
import org.eclipse.aether.RepositorySystem;
import org.eclipse.aether.RepositorySystemSession;
import org.eclipse.aether.RepositorySystemSession.CloseableSession;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.collection.CollectResult;
import org.eclipse.aether.collection.DependencyCollectionException;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyCycle;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ResolutionErrorPolicy;
import org.eclipse.aether.supplier.SessionBuilderSupplier;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.eclipse.aether.util.graph.transformer.ChainedDependencyGraphTransformer;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;
import org.eclipse.aether.util.graph.transformer.JavaDependencyContextRefiner;
import org.eclipse.aether.util.graph.transformer.JavaScopeDeriver;
import org.eclipse.aether.util.graph.transformer.JavaScopeSelector;
import org.eclipse.aether.util.graph.transformer.SimpleOptionalitySelector;
import org.eclipse.aether.util.graph.traverser.StaticDependencyTraverser;
import org.eclipse.aether.util.repository.AuthenticationBuilder;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;
import org.eclipse.aether.util.repository.SimpleResolutionErrorPolicy;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.eclipse.aether.impl.ArtifactDescriptorReader;
import org.eclipse.aether.impl.MetadataResolver;
import org.eclipse.aether.impl.VersionResolver;

import java.io.Closeable;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Collects a project's dependency graph with Maven Resolver, covering the direct dependencies of every scope at once.
 * Poms are read by {@link PomArtifactDescriptorReader}, which builds effective models with
 * {@link EffectiveModelBuilder}. A failure Maven would stop on is returned as a {@link MavenDownloadingException}.
 * {@link DependencyGraphMapper} then builds each scope's tree from the {@link CollectedGraph}.
 */
public class DependencyGraphCollector implements Closeable {

    private final RepositorySystem system = new SystemSupplier().get();

    // Scoped by reactor state (epoch + projectPoms) so sibling modules in the same reactor reuse DataPool
    // descriptors and declaredDependencies, while any reactor edit or different project gets a fresh cache.
    private final EpochCache<ReactorCacheKey, ReactorState> reactorStates =
            new EpochCache<>(Caffeine.newBuilder().maximumSize(16).build());

    @Value
    private static class ReactorCacheKey {
        int epoch;
        Map<Path, Pom> projectPoms;
        EffectiveSettings.CacheKey settings;
        Set<ResolvedGroupArtifactVersion> pinnedSnapshotVersions;
    }

    private static final class ReactorState {
        final RepositoryCache repositoryCache = new DefaultRepositoryCache();
        final Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy = new ConcurrentHashMap<>();
        final Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies = new ConcurrentHashMap<>();
        final Map<ResolvedGroupArtifactVersion, Pom> reactorPoms = new ConcurrentHashMap<>();
    }

    public CollectedGraph collect(Model rootEffectiveModel, Pom requested,
                                  List<MavenRepository> requestRepositories, EffectiveSettings settings,
                                  ResolverSettings resolverSettings, ReactorWorkspace reactor, Path scratch,
                                  ExecutionContext ctx) {
        return collect(rootEffectiveModel, requested, requestRepositories, settings, resolverSettings, reactor, scratch,
                ctx, false);
    }

    /**
     * @param directOnly Whether to read only the direct dependencies' poms, not their children.
     */
    public CollectedGraph collect(Model rootEffectiveModel, Pom requested,
                                  List<MavenRepository> requestRepositories, EffectiveSettings settings,
                                  ResolverSettings resolverSettings, ReactorWorkspace reactor, Path scratch,
                                  ExecutionContext ctx, boolean directOnly) {
        MavenExecutionContextView mctx = MavenExecutionContextView.view(ctx);
        MavenPomCache pomCache = mctx.getPomCache();
        Path materializeDir = scratch.resolve("materialize");

        Collection<ResolvedGroupArtifactVersion> pinnedSnapshots = mctx.getPinnedSnapshotVersions();
        int epoch = reactor.getEpoch();
        ReactorCacheKey cacheKey = new ReactorCacheKey(
                epoch,
                new HashMap<>(reactor.getProjectPoms()),
                settings.cacheKey(mctx.getActivationSystemProperties()),
                pinnedSnapshots.isEmpty() ? Collections.emptySet() : new HashSet<>(pinnedSnapshots));
        ReactorState state = reactorStates.at(epoch).get(cacheKey, k -> new ReactorState());

        CollectContext cc = new CollectContext(system, materializeDir, pomCache, reactor, settings, ctx,
                requestRepositories, pinnedSnapshots, state.servedBy, state.declaredDependencies,
                state.reactorPoms);

        try (CloseableSession session = newSession(scratch.resolve("lrm"), state.repositoryCache, resolverSettings, cc, directOnly)) {
            List<MavenDownloadingException> hardFailures = new ArrayList<>();
            CollectRequest request = collectRequest(session, rootEffectiveModel, requestRepositories, cc, hardFailures);
            DependencyNode root;
            try {
                CollectResult result = system.collectDependencies(session, request);
                root = result.getRoot();
                return outcome(root, cc, result.getCycles(), hardFailures);
            } catch (DependencyCollectionException e) {
                // Maven failed the whole collect, for example on a dependency's missing parent or BOM. Report the
                // failure with the partial graph.
                CollectResult partial = e.getResult();
                root = partial == null ? null : partial.getRoot();
                hardFailures.add(toDownloadingException(e, requested));
                List<DependencyCycle> cycles = partial == null ? Collections.emptyList() : partial.getCycles();
                return outcome(root, cc, cycles, hardFailures);
            }
        }
    }

    private CollectedGraph outcome(@Nullable DependencyNode root, CollectContext cc, List<DependencyCycle> cycles,
                                   List<MavenDownloadingException> hardFailures) {
        Map<GroupArtifactVersion, NodeInfo> nodes = new LinkedHashMap<>();
        if (root != null) {
            walk(root, 0, null, nodes, Collections.newSetFromMap(new IdentityHashMap<>()));
        }

        List<MavenDownloadingException> directFailures = new ArrayList<>(hardFailures);
        List<GroupArtifactVersion> tolerated = new ArrayList<>();
        List<MavenDownloadingException> missingDirectPoms = new ArrayList<>();
        cc.getDescriptorFailures().forEach((gav, failure) -> {
            NodeInfo info = nodes.get(gav);
            int depth = info == null ? -1 : info.depth;
            // As in Maven, a dependency whose POM is not found or is invalid stays in the graph without children.
            // Other download errors fail the build for a direct dependency, or for a required transitive jar that won
            // its conflict.
            boolean notFound = failure.isMissing() && failure.isNotFound();
            boolean failsBuild = failure.isMissing() && !notFound && (depth == 1 ||
                    (depth >= 2 && info != null && info.jarLike && !info.optional && info.winner));
            // Tie the failure to its direct dependency, so the mapper fails only the scopes that dependency is in. The
            // message includes the GAV, because callers search messages for it.
            GroupArtifactVersion root0 = info != null && info.directAncestor != null ? info.directAncestor : gav;
            MavenDownloadingException ex = new MavenDownloadingException(
                    "Unable to download POM: " + gav + ".", null, gav).setRoot(root0);
            if (!failure.getRepositoryResponses().isEmpty()) {
                ex.setRepositoryResponses(failure.getRepositoryResponses());
            }
            if (failsBuild) {
                directFailures.add(ex);
            } else {
                tolerated.add(gav);
                if (notFound && depth == 1) {
                    missingDirectPoms.add(ex);
                }
            }
        });

        return new CollectedGraph(root, cc.getServedBy(), cc.getDeclaredDependencies(), cc.getReactorPoms(),
                cycles, directFailures, tolerated, missingDirectPoms, cc.getDescriptorReads().get());
    }

    private CollectRequest collectRequest(RepositorySystemSession session, Model model,
                                          List<MavenRepository> requestRepositories, CollectContext cc,
                                          List<MavenDownloadingException> failures) {
        RepositoryPomReader pomReader = new RepositoryPomReader(system, session, cc.getPomCache());
        List<Dependency> direct = new ArrayList<>();
        for (Dependency dependency : DependencyConversions.toAether(model.getDependencies(),
                session.getArtifactTypeRegistry())) {
            // A direct dependency with no version cannot be collected. A recipe can leave a pom like that between
            // edits, so fail just that dependency.
            Artifact artifact = dependency.getArtifact();
            String version = artifact.getVersion();
            if (version == null || version.isEmpty()) {
                GroupArtifactVersion gav = new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), null);
                failures.add(new MavenDownloadingException("'dependencies.dependency.version' for " +
                        artifact.getGroupId() + ':' + artifact.getArtifactId() + ':' + artifact.getExtension() +
                        " is missing.", null, gav).setRoot(gav));
                continue;
            }
            // The effective model keeps RELEASE and LATEST as written, and no pom exists for them. Resolve them to a
            // real version from repository metadata first.
            if (isMetaVersion(version)) {
                try {
                    String concrete = pomReader.resolveHighestMatchingVersion(
                            artifact.getGroupId(), artifact.getArtifactId(), version, requestRepositories);
                    dependency = dependency.setArtifact(artifact.setVersion(concrete));
                } catch (UnresolvableModelException e) {
                    // Leave it as written, and let the collect report the failure.
                }
            }
            direct.add(dependency);
        }
        CollectRequest request = new CollectRequest();
        request.setRootArtifact(rootArtifact(model));
        request.setDependencies(direct);
        request.setManagedDependencies(DependencyConversions.managedOf(model, session.getArtifactTypeRegistry()));
        request.setRepositories(toRemote(requestRepositories));
        return request;
    }

    private static boolean isMetaVersion(String version) {
        return "RELEASE".equalsIgnoreCase(version) || "LATEST".equalsIgnoreCase(version);
    }

    private static Artifact rootArtifact(Model model) {
        String packaging = model.getPackaging();
        String extension = "pom".equals(packaging) ? "pom" : "jar";
        return new DefaultArtifact(model.getGroupId(), model.getArtifactId(), "", extension, model.getVersion());
    }

    // Uses the settings of RepositorySystemSessionFactory.newSession, plus the verbose collect settings and this run's
    // CollectContext. The collector needs its own system, because PomArtifactDescriptorReader is wired into it.
    private CloseableSession newSession(Path localRepositoryScratch, RepositoryCache repositoryCache,
                                        ResolverSettings settings, CollectContext cc,
                                        boolean directOnly) {
        RepositorySystemSession.SessionBuilder builder = new SessionBuilderSupplier(system).get();
        if (directOnly) {
            // Still read the direct dependencies' poms for their repository and type, but not their children
            builder.setDependencyTraverser(new StaticDependencyTraverser(false));
        }
        return builder
                .setCache(repositoryCache)
                .setConfigProperty(ConfigurationProperties.USER_AGENT, userAgent())
                .withLocalRepositoryBaseDirectories(localRepositoryScratch)
                .setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_IGNORE)
                .setUpdatePolicy(null)
                .setResolutionErrorPolicy(new SimpleResolutionErrorPolicy(0, ResolutionErrorPolicy.CACHE_NOT_FOUND))
                .setIgnoreArtifactDescriptorRepositories(false)
                .setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(true, true))
                // Use in-memory locks, since the local repository is private to this run. File locks keep a file
                // open per artifact, and a large collect can run out of file handles.
                .setConfigProperty("aether.syncContext.named.factory", "rwlock-local")
                // Mirror and authenticate repositories declared in POMs the same way as the request repositories
                .setMirrorSelector(settings.mirrorSelector())
                .setAuthenticationSelector(settings.authenticationSelector())
                .setConfigProperty(ResolverSettings.SESSION_KEY, settings)
                // Keep conflict losers with a link to their winner. Record each dependency's values from before
                // dependency management, which the mapper reads.
                .setConfigProperty(ConflictResolver.CONFIG_PROP_VERBOSE, ConflictResolver.Verbosity.STANDARD)
                .setDependencyGraphTransformer(new ChainedDependencyGraphTransformer(
                        new ConflictResolver(new LenientVersionSelector(), new JavaScopeSelector(),
                                new SimpleOptionalitySelector(), new JavaScopeDeriver()),
                        new JavaDependencyContextRefiner()))
                .setConfigProperty(DependencyManagerUtils.CONFIG_PROP_VERBOSE, Boolean.TRUE)
                .setConfigProperty(CollectContext.SESSION_KEY, cc)
                .build();
    }

    // Records the depth, direct ancestor and flags of each GAV in the graph. They decide whether a POM failure fails
    // the build, and in which scopes.
    private static void walk(DependencyNode node, int depth, @Nullable GroupArtifactVersion directAncestor,
                             Map<GroupArtifactVersion, NodeInfo> nodes, Set<DependencyNode> visited) {
        if (!visited.add(node)) {
            return;
        }
        Artifact artifact = node.getArtifact();
        GroupArtifactVersion gav = null;
        if (artifact != null) {
            gav = new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
            String extension = artifact.getExtension();
            boolean jarLike = extension == null || extension.isEmpty() ||
                    "jar".equals(extension) || "ejb".equals(extension);
            boolean optional = node.getDependency() != null && node.getDependency().isOptional();
            boolean winner = node.getData().get(ConflictResolver.NODE_DATA_WINNER) == null;
            NodeInfo info = new NodeInfo(depth, directAncestor, jarLike, optional, winner);
            // Keep the shallowest depth. A coordinate that wins anywhere counts as a winner.
            nodes.merge(gav, info, (existing, added) -> new NodeInfo(
                    Math.min(existing.depth, added.depth),
                    existing.depth <= added.depth ? existing.directAncestor : added.directAncestor,
                    existing.jarLike, existing.optional && added.optional, existing.winner || added.winner));
        }
        for (DependencyNode child : node.getChildren()) {
            walk(child, depth + 1, depth == 0 ? gavOf(child) : directAncestor, nodes, visited);
        }
    }

    private static @Nullable GroupArtifactVersion gavOf(DependencyNode node) {
        Artifact a = node.getArtifact();
        return a == null ? null : new GroupArtifactVersion(a.getGroupId(), a.getArtifactId(), a.getVersion());
    }

    @RequiredArgsConstructor(access = AccessLevel.PACKAGE)
    private static final class NodeInfo {
        final int depth;
        final @Nullable GroupArtifactVersion directAncestor;
        final boolean jarLike;
        final boolean optional;
        final boolean winner;
    }

    private MavenDownloadingException toDownloadingException(DependencyCollectionException e, Pom requested) {
        GroupArtifactVersion failedOn = new GroupArtifactVersion(
                requested.getGroupId(), requested.getArtifactId(), requested.getVersion());
        return new MavenDownloadingException(
                e.getMessage() == null ? "Dependency collection failed" : e.getMessage(), e, failedOn)
                .setRoot(failedOn);
    }

    private List<RemoteRepository> toRemote(List<MavenRepository> repositories) {
        List<RemoteRepository> remotes = new ArrayList<>(repositories.size());
        for (MavenRepository repo : repositories) {
            RemoteRepository.Builder builder = new RemoteRepository.Builder(
                    repo.getId() == null ? repo.getUri() : repo.getId(), "default", repo.getUri())
                    .setReleasePolicy(policy(repo.getReleases()))
                    .setSnapshotPolicy(policy(repo.getSnapshots()));
            if (repo.getUsername() != null && repo.getPassword() != null) {
                builder.setAuthentication(new AuthenticationBuilder()
                        .addUsername(repo.getUsername()).addPassword(repo.getPassword()).build());
            }
            remotes.add(builder.build());
        }
        return remotes;
    }

    private static RepositoryPolicy policy(@Nullable String enabled) {
        return new RepositoryPolicy(!"false".equalsIgnoreCase(enabled),
                RepositoryPolicy.UPDATE_POLICY_ALWAYS, RepositoryPolicy.CHECKSUM_POLICY_IGNORE);
    }

    private static String userAgent() {
        return "OpenRewrite-Maven (Java " + System.getProperty("java.version") + "; " +
                System.getProperty("os.name") + " " + System.getProperty("os.version") + ")";
    }

    @Override
    public void close() {
        system.shutdown();
    }

    /**
     * The {@code RepositorySystem} that collects dependencies. It extends
     * {@link RepositorySystemSessionFactory.SystemSupplier}, so it uses the same transport as the system that builds
     * models. It adds {@link PomArtifactDescriptorReader} to read poms, {@link PinnedVersionResolver} for pinned
     * snapshots, and {@link RegionMetadataResolver} to cache metadata.
     */
    static class SystemSupplier extends RepositorySystemSessionFactory.SystemSupplier {

        @Override
        protected ArtifactDescriptorReader createArtifactDescriptorReader() {
            return new PomArtifactDescriptorReader();
        }

        @Override
        protected VersionResolver createVersionResolver() {
            return new PinnedVersionResolver(super.createVersionResolver());
        }

        @Override
        protected MetadataResolver createMetadataResolver() {
            return new RegionMetadataResolver(super.createMetadataResolver());
        }
    }
}
