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

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.MavenPomCache;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.ArtifactProperties;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.util.graph.manager.DependencyManagerUtils;
import org.eclipse.aether.util.graph.transformer.ConflictResolver;
import org.openrewrite.maven.tree.*;

import java.net.URI;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;

/**
 * Projects the single verbose collect ({@link CollectedGraph}) into the frozen per-scope
 * {@code Map<Scope, List<ResolvedDependency>>}. One mediated graph, four projections:
 * <ul>
 *   <li>Per-scope root seeding follows {@link Scope#isDirectlyIncludedIn(Scope)} with root propagation scope
 *       {@code Compile}; children are filtered by {@link Scope#transitiveOf(Scope)} and
 *       {@link Scope#isInClasspathOf(Scope)}.</li>
 *   <li>Winner nodes only: conflict losers ({@code NODE_DATA_WINNER}) are skipped, so each node links to its single
 *       nearest-declaring parent, the shape rewrite-maven has always produced. The exception is a winner that a scope
 *       does not reach through its own path while a loser on a path in that scope does. Maven gives a winner the
 *       widest scope in its conflict group, so the winner is on that classpath, placed where the loser is.</li>
 *   <li>Instances are shared within a scope between the flat list and the nested {@code dependencies} graph, and are
 *       never shared across scopes (each scope projects a fresh tree).</li>
 *   <li>{@code requested} threads the original {@link Dependency} instance of the declaring pom at depth 0; transitive
 *       nodes carry the declaring pom's declared coordinates.</li>
 * </ul>
 * Direct (depth-1) failures are aggregated into {@link MavenDownloadingExceptions} (deduped by root GA + failed GAV,
 * the failing scope omitted), carrying the complete model of the resolvable scopes as {@code partialResult}.
 * {@code effectiveExclusions} are attributed by {@link ExclusionAttributor} as a reporting post-pass.
 */
public class DependencyGraphMapper {

    private static final Scope[] RESOLVE_SCOPES = {Scope.Compile, Scope.Runtime, Scope.Test, Scope.Provided};

    private final MavenPomCache pomCache;

    public DependencyGraphMapper(MavenPomCache pomCache) {
        this.pomCache = pomCache;
    }

    public Map<Scope, List<ResolvedDependency>> map(CollectedGraph outcome, ResolvedPom resolvedPom,
                                                    Pom requested, ExecutionContext ctx) throws MavenDownloadingExceptions {
        Index index = new Index(outcome.getServedBy(), outcome.getDeclaredDependencies(), pomCache,
                MavenExecutionContextView.view(ctx).getPinnedSnapshotVersions());
        List<Dependency> requestedDependencies = resolvedPom.getRequestedDependencies();

        Map<Scope, List<ResolvedDependency>> result = new LinkedHashMap<>();
        MavenDownloadingExceptions exceptions = null;
        // Mirrors MavenResolutionResult.resolveDependencies: one exception per (root GA, failed GAV) across scopes.
        Map<GroupArtifact, Set<GroupArtifactVersion>> seenFailures = new HashMap<>();

        for (Scope scope : RESOLVE_SCOPES) {
            List<MavenDownloadingException> scopeFailures = failuresForScope(outcome.getDirectFailures(), requestedDependencies, scope);
            if (!scopeFailures.isEmpty()) {
                for (MavenDownloadingException e : scopeFailures) {
                    GroupArtifactVersion root = e.getRoot();
                    GroupArtifact ga = new GroupArtifact(root.getGroupId() == null ? "" : root.getGroupId(), root.getArtifactId());
                    if (seenFailures.computeIfAbsent(ga, k -> new HashSet<>()).add(e.getFailedOn())) {
                        exceptions = MavenDownloadingExceptions.append(exceptions, e);
                    }
                }
                // A failure in a scope discards that whole scope's list, as rewrite-maven always has.
                continue;
            }
            result.put(scope, project(outcome.getRoot(), scope, requestedDependencies, resolvedPom, index));
        }

        if (exceptions != null) {
            throw exceptions.setPartialResult(partial(resolvedPom, result));
        }
        return result;
    }

    // ---- per-scope projection ----

    private List<ResolvedDependency> project(@Nullable DependencyNode root, Scope scope,
                                             List<Dependency> requestedDependencies, ResolvedPom rootPom, Index index) {
        if (root == null) {
            return new ArrayList<>();
        }
        Map<DependencyNode, Node> byNode = new IdentityHashMap<>();
        Set<DependencyNode> members = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<DependencyNode> direct = Collections.newSetFromMap(new IdentityHashMap<>());
        direct.addAll(root.getChildren());
        List<Node> flat = new ArrayList<>();
        List<Node> roots = new ArrayList<>();

        LinkedHashMap<GroupArtifactClassifierType, Frame> seeds = new LinkedHashMap<>();
        for (DependencyNode child : winners(root)) {
            Scope dScope = scopeOf(child);
            if (dScope.isDirectlyIncludedIn(scope)) {
                seeds.putIfAbsent(gact(child), new Frame(child, Scope.Compile, null, matchRequested(child, requestedDependencies, rootPom)));
            }
        }

        List<Frame> level = new ArrayList<>(seeds.values());
        int depth = 0;
        while (!level.isEmpty()) {
            LinkedHashMap<GroupArtifactClassifierType, Frame> next = new LinkedHashMap<>();
            for (Frame frame : level) {
                Node node;
                if (frame.loser) {
                    // A loser stands for its winner only where the winner is not already in this scope, and is never
                    // linked as a non-member
                    if (members.contains(frame.aether) || frame.propagationScope.transitiveOf(scope) != scope) {
                        continue;
                    }
                    node = buildNode(frame, depth, index);
                    byNode.put(frame.aether, node);
                    requireNonNull(frame.parent).children.add(node);
                } else {
                    node = byNode.get(frame.aether);
                    if (node == null) {
                        node = buildNode(frame, depth, index);
                        byNode.put(frame.aether, node);
                        if (depth == 0) {
                            roots.add(node);
                        }
                    }
                    if (frame.parent != null) {
                        frame.parent.children.add(node);
                    }
                    // Membership uses the propagation scope; a node that fails it is still linked to its parent but is
                    // not in the flat list and its subtree is not walked.
                    if (frame.propagationScope.transitiveOf(scope) != scope) {
                        continue;
                    }
                }
                flat.add(node);
                members.add(frame.aether);
                List<Pom> declaringLineage = index.lineageFor(node.gav);
                for (DependencyNode child : frame.aether.getChildren()) {
                    DependencyNode winner = winnerOf(child);
                    // Maven keeps a direct dependency's own scope, so only a transitive winner takes a loser's place
                    if (winner != child && (direct.contains(winner) || members.contains(winner))) {
                        continue;
                    }
                    // The child's scope as DECLARED in its containing pom — not aether's scope, which the
                    // JavaScopeDeriver has already promoted (a compile dependency of a test/provided parent becomes
                    // test/provided). Every root propagates as Compile, so a test-scoped direct dependency's compile
                    // transitives stay compile-reachable and populate the Test/Provided classpath (verified against
                    // `mvn dependency:tree`).
                    Scope childScope = childScope(child, declaringLineage, rootPom);
                    if (childScope.isInClasspathOf(frame.propagationScope)) {
                        next.putIfAbsent(gact(child), new Frame(winner, childScope, node,
                                transitiveRequested(child, declaringLineage), winner != child));
                    }
                }
            }
            level = new ArrayList<>(next.values());
            depth++;
        }

        new ExclusionAttributor(index::declaredDepsFor).attribute(roots);

        Map<Node, ResolvedDependency> resolved = new IdentityHashMap<>();
        List<ResolvedDependency> out = new ArrayList<>(flat.size());
        for (Node node : flat) {
            out.add(toResolvedDependency(node, resolved));
        }
        return out;
    }

    private static ResolvedDependency toResolvedDependency(Node node, Map<Node, ResolvedDependency> resolved) {
        ResolvedDependency existing = resolved.get(node);
        if (existing != null) {
            return existing;
        }
        List<ResolvedDependency> children = node.children.isEmpty() ? emptyList() : new ArrayList<>(node.children.size());
        ResolvedDependency rd = ResolvedDependency.builder()
                .repository(node.repository)
                .gav(node.resolvedGav)
                .requested(node.requested)
                .dependencies(children)
                .licenses(node.licenses)
                .type(node.type)
                .classifier(node.classifier)
                .optional(node.optional)
                .depth(node.depth)
                .effectiveExclusions(node.effectiveExclusions.isEmpty() ? null : node.effectiveExclusions)
                .build();
        resolved.put(node, rd);
        for (Node child : node.children) {
            children.add(toResolvedDependency(child, resolved));
        }
        return rd;
    }

    private Node buildNode(Frame frame, int depth, Index index) {
        Artifact artifact = frame.aether.getArtifact();
        GroupArtifactVersion gav = new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion());
        MavenRepository repository = index.repoFor(gav);
        String repositoryUri = repository == null ? null : repository.getUri();
        // A remote pom carries datedSnapshotVersion (the timestamped build for a snapshot, the plain version duplicated
        // for a release); a project/reactor pom carries null, the shape rewrite-maven has always produced.
        String datedSnapshotVersion = repository == null ? null :
                index.datedSnapshotVersion(artifact, frame.requested.getClassifier(), repository);
        ResolvedGroupArtifactVersion resolvedGav = new ResolvedGroupArtifactVersion(
                repositoryUri, artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion(), datedSnapshotVersion);

        Node node = new Node();
        node.gav = gav;
        node.resolvedGav = resolvedGav;
        node.repository = repository;
        node.requested = frame.requested;
        node.type = frame.requested.getType();
        node.classifier = frame.requested.getClassifier();
        node.optional = Boolean.valueOf(frame.requested.getOptional());
        node.depth = depth;
        node.licenses = index.licensesFor(gav);
        // Effective exclusions (requested + dependencyManagement-sourced) prune the accumulated set; the requested-only
        // subset drives the attribution walk (which ancestor an effective exclusion is reported on).
        node.ownExclusions = toGroupArtifacts(frame.aether.getDependency() == null ? null :
                frame.aether.getDependency().getExclusions());
        node.requestedExclusions = (frame.aether.getManagedBits() & DependencyNode.MANAGED_EXCLUSIONS) != 0 ?
                toGroupArtifacts(DependencyManagerUtils.getPremanagedExclusions(frame.aether)) : node.ownExclusions;
        return node;
    }

    private static List<GroupArtifact> toGroupArtifacts(@Nullable Collection<org.eclipse.aether.graph.Exclusion> exclusions) {
        if (exclusions == null || exclusions.isEmpty()) {
            return emptyList();
        }
        List<GroupArtifact> out = new ArrayList<>(exclusions.size());
        for (org.eclipse.aether.graph.Exclusion e : exclusions) {
            out.add(new GroupArtifact(e.getGroupId(), e.getArtifactId()));
        }
        return out;
    }

    // The original declared Dependency instance from the requesting pom, so getResolvedDependency stays reference-exact.
    // Duplicate direct declarations resolve last-declaration-wins, as rewrite-maven always has, so a doubly-declared
    // coordinate threads its LAST declared instance. A declaration of the node's own type comes first, so a jar and a
    // test-jar of one artifact each thread their own declaration.
    private @Nullable Dependency matchRequested(DependencyNode node, List<Dependency> requestedDependencies, ResolvedPom rootPom) {
        Artifact artifact = node.getArtifact();
        String classifier = emptyToNull(artifact.getClassifier());
        String type = typeOf(artifact);
        Dependency typed = null;
        Dependency typedDefaultClassifier = null;
        Dependency exact = null;
        Dependency byGa = null;
        // Interpolate each requested coordinate against the root pom's effective properties (groupId/artifactId can both
        // be ${...}, possibly inherited), so the depth-0 requested threads the original declared instance — the identity
        // getResolvedDependency relies on — rather than a value-equal synthetic.
        for (Dependency dependency : requestedDependencies) {
            if (!artifact.getArtifactId().equals(rootPom.getValue(dependency.getArtifactId())) ||
                    !artifact.getGroupId().equals(rootPom.getValue(dependency.getGroupId()))) {
                continue;
            }
            byGa = dependency;
            String declaredClassifier = emptyToNull(rootPom.getValue(dependency.getClassifier()));
            boolean typeMatches = type.equals(declaredType(rootPom.getValue(dependency.getType())));
            if (Objects.equals(declaredClassifier, classifier)) {
                exact = dependency;
                if (typeMatches) {
                    typed = dependency;
                }
            } else if (typeMatches && declaredClassifier == null) {
                // The type implies the classifier, as test-jar implies tests
                typedDefaultClassifier = dependency;
            }
        }
        if (typed != null) {
            return typed;
        }
        if (typedDefaultClassifier != null) {
            return typedDefaultClassifier;
        }
        if (exact != null) {
            return exact;
        }
        return byGa != null ? byGa : synthetic(artifact);
    }

    // The type a dependency was declared with, which Maven keeps on the artifact it resolves
    private static String typeOf(Artifact artifact) {
        return artifact.getProperty(ArtifactProperties.TYPE, artifact.getExtension());
    }

    private static String declaredType(@Nullable String type) {
        return type == null || type.isEmpty() ? "jar" : type;
    }

    // A transitive node's requested coordinates are what rewrite-maven has always threaded as
    // ResolvedDependency.requested: the declaring pom's *parent-merged* declared version (ancestor-declared
    // <dependencies> merged, child-wins), interpolated through the lineage's properties exactly as ResolvedPom.getValue
    // — null when declared without a version (management supplied it), the literal when a placeholder cannot resolve.
    // Fall back to the aether (pre-management) version only when no lineage pom declares the coordinate at all.
    private static Dependency transitiveRequested(DependencyNode node, List<Pom> declaringLineage) {
        Artifact artifact = node.getArtifact();
        Dependency declared = matchDeclared(declaringLineage, artifact);
        String version;
        if (declared != null) {
            version = interpolateIfPlaceholder(declaringLineage, declared.getVersion());
        } else {
            version = artifact.getBaseVersion();
            if ((node.getManagedBits() & DependencyNode.MANAGED_VERSION) != 0) {
                String premanaged = DependencyManagerUtils.getPremanagedVersion(node);
                if (premanaged != null) {
                    version = premanaged;
                }
            }
        }
        // Thread the declaring pom's declared classifier, interpolated through its lineage's properties: an explicit
        // empty <classifier></classifier> in a transitive descriptor stays "" — not aether's null — so the resolved
        // classifier and its snapshot ref (`val:g:a:v:`) keep the shape rewrite-maven has always produced. Only
        // synthesize from aether when no lineage pom declares the coordinate.
        String classifier = declared != null ? interpolateIfPlaceholder(declaringLineage, declared.getClassifier()) :
                emptyToNull(artifact.getClassifier());
        return Dependency.builder()
                .gav(new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), version))
                .classifier(classifier)
                .type(artifact.getExtension())
                .build();
    }

    // The declaring instance for a coordinate: the declaring pom's own <dependencies> first, then each ancestor's
    // (child-wins). A declaration of the artifact's own type comes first, so a jar and a test-jar of one artifact each
    // find their own declaration.
    private static @Nullable Dependency matchDeclared(List<Pom> declaringLineage, Artifact artifact) {
        String classifier = emptyToNull(artifact.getClassifier());
        String type = typeOf(artifact);
        for (Pom pom : declaringLineage) {
            Dependency typedDefaultClassifier = null; // g:a and type match, the type implying the classifier
            Dependency byClassifier = null; // g:a and classifier match, another type
            Dependency byGa = null;      // exact interpolated g:a match, classifier not yet confirmed
            Dependency byArtifact = null; // artifactId (+classifier) match, groupId a placeholder we could not resolve
            for (Dependency d : pom.getDependencies()) {
                if (!artifact.getArtifactId().equals(d.getArtifactId())) {
                    continue;
                }
                String declaredClassifier = emptyToNull(interpolateIfPlaceholder(declaringLineage, d.getClassifier()));
                boolean classifierMatches = Objects.equals(declaredClassifier, classifier);
                boolean typeMatches = type.equals(declaredType(interpolateIfPlaceholder(declaringLineage, d.getType())));
                if (groupIdMatches(declaringLineage, d.getGroupId(), artifact.getGroupId())) {
                    if (classifierMatches && typeMatches) {
                        return d;
                    }
                    if (classifierMatches && byClassifier == null) {
                        byClassifier = d;
                    } else if (typeMatches && declaredClassifier == null && typedDefaultClassifier == null) {
                        typedDefaultClassifier = d;
                    }
                    if (byGa == null) {
                        byGa = d;
                    }
                } else if (classifierMatches && byArtifact == null) {
                    byArtifact = d;
                }
            }
            if (typedDefaultClassifier != null) {
                return typedDefaultClassifier;
            }
            if (byClassifier != null) {
                return byClassifier;
            }
            if (byGa != null || byArtifact != null) {
                return byGa != null ? byGa : byArtifact;
            }
        }
        return null;
    }

    // A declared groupId may be inherited (null → the containing pom's) or an uninterpolated placeholder like
    // ${project.groupId}; resolve those against the declaring lineage before comparing, so the raw declared version
    // still threads onto the child (the coordinate is interpolated, the requested version stays raw).
    private static boolean groupIdMatches(List<Pom> declaringLineage, @Nullable String declaredGroupId, String artifactGroupId) {
        if (declaredGroupId == null || artifactGroupId.equals(declaredGroupId)) {
            return true;
        }
        return declaredGroupId.contains("${") && artifactGroupId.equals(interpolate(declaringLineage, declaredGroupId));
    }

    private static @Nullable String interpolateIfPlaceholder(List<Pom> lineage, @Nullable String value) {
        return value != null && value.contains("${") ? interpolate(lineage, value) : value;
    }

    // Mirrors ResolvedPom.getValue over the declaring pom's raw-lineage property merge (child-first, first-wins):
    // placeholders resolve recursively; an unresolvable placeholder stays literal.
    private static @Nullable String interpolate(List<Pom> lineage, String value) {
        return ResolvedPom.placeholderHelper.replacePlaceholders(value, key -> lineageProperty(lineage, key));
    }

    private static @Nullable String lineageProperty(List<Pom> lineage, String key) {
        if (lineage.isEmpty()) {
            return null;
        }
        Pom pom = lineage.get(0);
        switch (key) {
            case "groupId":
            case "project.groupId":
            case "pom.groupId":
                return pom.getGroupId();
            case "project.parent.groupId":
            case "parent.groupId":
                return pom.getParent() == null ? null : pom.getParent().getGroupId();
            case "artifactId":
            case "project.artifactId":
            case "pom.artifactId":
                return pom.getArtifactId();
            case "project.parent.artifactId":
            case "parent.artifactId":
                return pom.getParent() == null ? null : pom.getParent().getArtifactId();
            case "version":
            case "project.version":
            case "pom.version":
                return pom.getVersion();
            case "project.parent.version":
            case "parent.version":
                return pom.getParent() == null ? null : pom.getParent().getVersion();
            default:
                for (Pom p : lineage) {
                    String v = p.getProperties().get(key);
                    if (v != null) {
                        return v;
                    }
                }
                return null;
        }
    }

    private static Dependency synthetic(Artifact artifact) {
        return Dependency.builder()
                .gav(new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion()))
                .classifier(emptyToNull(artifact.getClassifier()))
                .type(artifact.getExtension())
                .build();
    }

    // ---- failure aggregation ----

    private List<MavenDownloadingException> failuresForScope(List<MavenDownloadingException> failures,
                                                             List<Dependency> requestedDependencies, Scope scope) {
        if (failures.isEmpty()) {
            return emptyList();
        }
        List<MavenDownloadingException> out = new ArrayList<>();
        for (MavenDownloadingException failure : failures) {
            Scope declared = declaredScope(failure.getRoot(), requestedDependencies);
            if (declared.isDirectlyIncludedIn(scope)) {
                out.add(failure);
            }
        }
        return out;
    }

    private static Scope declaredScope(GroupArtifactVersion root, List<Dependency> requestedDependencies) {
        for (Dependency dependency : requestedDependencies) {
            if (Objects.equals(dependency.getGroupId(), root.getGroupId()) &&
                    dependency.getArtifactId().equals(root.getArtifactId())) {
                return Scope.fromName(dependency.getScope());
            }
        }
        return Scope.Compile;
    }

    private static MavenResolutionResult partial(ResolvedPom pom, Map<Scope, List<ResolvedDependency>> dependencies) {
        List<String> activeProfiles = new ArrayList<>();
        pom.getActiveProfiles().forEach(activeProfiles::add);
        return new MavenResolutionResult(UUID.randomUUID(), null, pom, emptyList(), null, dependencies, null,
                activeProfiles, emptyMap());
    }

    // ---- aether graph helpers ----

    private static DependencyNode winnerOf(DependencyNode node) {
        Object winner = node.getData().get(ConflictResolver.NODE_DATA_WINNER);
        return winner instanceof DependencyNode ? (DependencyNode) winner : node;
    }

    private static List<DependencyNode> winners(DependencyNode node) {
        List<DependencyNode> out = new ArrayList<>(node.getChildren().size());
        for (DependencyNode child : node.getChildren()) {
            if (child.getData().get(ConflictResolver.NODE_DATA_WINNER) == null) {
                out.add(child);
            }
        }
        return out;
    }

    private static Scope scopeOf(DependencyNode node) {
        String scope = node.getDependency() == null ? null : node.getDependency().getScope();
        return scope == null || scope.isEmpty() ? Scope.Compile : Scope.fromName(scope);
    }

    // The child's scope declared in its containing pom (else Compile), then the root pom's managed scope only when that
    // would not promote the dependency into a classpath it was not already in.
    private static Scope childScope(DependencyNode child, List<Pom> declaringLineage, ResolvedPom rootPom) {
        Artifact a = child.getArtifact();
        Dependency declared = matchDeclared(declaringLineage, a);
        Scope inContaining = declared != null && declared.getScope() != null ?
                Scope.fromName(declared.getScope()) : Scope.Compile;
        Scope inProject = rootPom.getManagedScope(a.getGroupId(), a.getArtifactId(), a.getExtension(),
                emptyToNull(a.getClassifier()));
        Scope pomScope = inProject == null ? inContaining :
                (inContaining.isInClasspathOf(inProject) ? inProject : inContaining);
        // Maven selects a coordinate's effective scope as the widest (most-visible) across every path that reaches its
        // winning version; aether records that selection as the winner edge's scope. When the raw declared scope in the
        // containing pom is NARROWER than what Maven kept (e.g. grpc-core declares error_prone_annotations `runtime`
        // while grpc-api declares it `compile`, so Maven keeps it `compile`), trust aether's wider scope so the
        // coordinate lands in the classpaths Maven does. When aether instead PROMOTED it narrower — a compile child of a
        // test/provided parent that its JavaScopeDeriver moved to test/provided — the declared scope is wider and wins,
        // preserving the test-closure population.
        Scope aetherScope = scopeOf(child);
        return Scope.maxPrecedence(aetherScope, pomScope) == aetherScope && aetherScope != pomScope ?
                aetherScope : pomScope;
    }

    private static GroupArtifactClassifierType gact(DependencyNode node) {
        Artifact artifact = node.getArtifact();
        return new GroupArtifactClassifierType(artifact.getGroupId(), artifact.getArtifactId(),
                emptyToNull(artifact.getClassifier()), artifact.getExtension());
    }

    private static @Nullable String emptyToNull(@Nullable String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /** A mutable projection node, converted to the immutable {@link ResolvedDependency} once the tree is fully shaped. */
    static final class Node {
        GroupArtifactVersion gav;
        ResolvedGroupArtifactVersion resolvedGav;
        @Nullable MavenRepository repository;
        Dependency requested;
        @Nullable String type;
        @Nullable String classifier;
        Boolean optional;
        int depth;
        List<License> licenses = emptyList();
        List<GroupArtifact> ownExclusions = emptyList();      // requested + managed — prunes the accumulated set
        List<GroupArtifact> requestedExclusions = emptyList(); // requested only — drives the attribution walk
        final List<Node> children = new ArrayList<>();
        final List<GroupArtifact> effectiveExclusions = new ArrayList<>();
    }

    private static final class Frame {
        final DependencyNode aether;
        final Scope propagationScope;
        final @Nullable Node parent;
        final Dependency requested;
        // Placed where a conflict loser is, standing for its winner
        final boolean loser;

        Frame(DependencyNode aether, Scope propagationScope, @Nullable Node parent, @Nullable Dependency requested) {
            this(aether, propagationScope, parent, requested, false);
        }

        Frame(DependencyNode aether, Scope propagationScope, @Nullable Node parent, @Nullable Dependency requested,
              boolean loser) {
            this.aether = aether;
            this.propagationScope = propagationScope;
            this.parent = parent;
            this.requested = requested == null ? synthetic(aether.getArtifact()) : requested;
            this.loser = loser;
        }
    }

    /** {@code gav → repository / cached Pom} lookups derived from the collect's {@code servedBy} attribution. */
    static final class Index {
        private final Map<GroupArtifactVersion, MavenRepository> repositoryByGav = new HashMap<>();
        private final Map<GroupArtifactVersion, ResolvedGroupArtifactVersion> keyByGav = new HashMap<>();
        private final Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies;
        private final MavenPomCache pomCache;
        private final Collection<ResolvedGroupArtifactVersion> pinnedSnapshotVersions;

        Index(Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
              Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies, MavenPomCache pomCache,
              Collection<ResolvedGroupArtifactVersion> pinnedSnapshotVersions) {
            this.declaredDependencies = declaredDependencies;
            this.pomCache = pomCache;
            this.pinnedSnapshotVersions = pinnedSnapshotVersions;
            for (Map.Entry<ResolvedGroupArtifactVersion, MavenRepository> entry : servedBy.entrySet()) {
                ResolvedGroupArtifactVersion key = entry.getKey();
                GroupArtifactVersion gav = new GroupArtifactVersion(key.getGroupId(), key.getArtifactId(), key.getVersion());
                repositoryByGav.putIfAbsent(gav, entry.getValue());
                keyByGav.putIfAbsent(gav, key);
            }
        }

        // The node's effective (parent-merged) declared dependencies captured at descriptor-read time; falls back to the
        // cached pom's own <dependencies> when the descriptor was never read (e.g. a purely reactor-local pom).
        List<GroupArtifact> declaredDepsFor(GroupArtifactVersion gav) {
            List<GroupArtifact> declared = declaredDependencies.get(gav);
            if (declared != null) {
                return declared;
            }
            Pom pom = pomFor(gav);
            if (pom == null) {
                return emptyList();
            }
            List<GroupArtifact> out = new ArrayList<>(pom.getDependencies().size());
            for (Dependency d : pom.getDependencies()) {
                out.add(new GroupArtifact(d.getGroupId() == null ? "" : d.getGroupId(), d.getArtifactId()));
            }
            return out;
        }

        // Mirrors MavenPomDownloader's dated-snapshot derivation for a repository-resolved coordinate: a pinned
        // snapshot wins with no metadata read, then the newest <snapshotVersion> whose classifier matches the declared
        // one, then the <snapshot> timestamp/buildNumber fallback; a release, an explicitly timestamped declaration,
        // or a snapshot without usable metadata duplicates the plain version. The metadata region was populated when
        // the collect resolved the pom.
        @Nullable String datedSnapshotVersion(Artifact artifact, @Nullable String declaredClassifier,
                                              MavenRepository repository) {
            String version = artifact.getVersion();
            if (!version.endsWith("-SNAPSHOT")) {
                return version;
            }
            for (ResolvedGroupArtifactVersion pinned : pinnedSnapshotVersions) {
                if (pinned.getDatedSnapshotVersion() != null &&
                        pinned.getGroupId().equals(artifact.getGroupId()) &&
                        pinned.getArtifactId().equals(artifact.getArtifactId()) &&
                        pinned.getVersion().equals(version)) {
                    return pinned.getDatedSnapshotVersion();
                }
            }
            MavenMetadata metadata = metadataFor(repository,
                    new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getBaseVersion()));
            MavenMetadata.Versioning versioning = metadata == null ? null : metadata.getVersioning();
            if (versioning == null) {
                return version;
            }
            List<MavenMetadata.SnapshotVersion> snapshotVersions = versioning.getSnapshotVersions();
            if (snapshotVersions != null) {
                MavenMetadata.SnapshotVersion match = snapshotVersions.stream()
                        .sorted(Comparator.comparing(MavenMetadata.SnapshotVersion::getUpdated).reversed())
                        .filter(s -> Objects.equals(s.getClassifier(), declaredClassifier))
                        .findFirst()
                        .orElse(null);
                if (match != null) {
                    return match.getValue();
                }
            }
            MavenMetadata.Snapshot snapshot = versioning.getSnapshot();
            if (snapshot != null && snapshot.getTimestamp() != null) {
                return version.replaceFirst("SNAPSHOT$", snapshot.getTimestamp() + "-" + snapshot.getBuildNumber());
            }
            return version;
        }

        private @Nullable MavenMetadata metadataFor(MavenRepository repository, GroupArtifactVersion gav) {
            try {
                Optional<MavenMetadata> metadata = pomCache.getMavenMetadata(URI.create(repository.getUri()), gav);
                //noinspection OptionalAssignedToNull
                return metadata != null && metadata.isPresent() ? metadata.get() : null;
            } catch (Exception ignored) {
                return null; // treat as absent
            }
        }

        @Nullable MavenRepository repoFor(GroupArtifactVersion gav) {
            MavenRepository repository = repositoryByGav.get(gav);
            // A reactor-served pom stands in with a synthetic repository; it is a project dependency (null repository).
            return repository == null || "reactor:workspace".equals(repository.getUri()) ? null : repository;
        }

        @Nullable Pom pomFor(GroupArtifactVersion gav) {
            ResolvedGroupArtifactVersion key = keyByGav.get(gav);
            if (key == null) {
                return null;
            }
            try {
                Optional<Pom> pom = pomCache.getPom(key);
                //noinspection OptionalAssignedToNull
                if (pom != null && pom.isPresent()) {
                    return pom.get();
                }
            } catch (Exception ignored) {
                // treat as absent
            }
            return null;
        }

        // The raw pom plus its ancestors (child-first), resolved through the collect's servedBy attribution; a parent
        // gav's ${...} coordinates are interpolated against the chain gathered so far. Cycle-guarded.
        List<Pom> lineageFor(GroupArtifactVersion gav) {
            List<Pom> lineage = new ArrayList<>(4);
            Set<GroupArtifactVersion> visited = new HashSet<>();
            for (Pom pom = pomFor(gav); pom != null; ) {
                GroupArtifactVersion id = new GroupArtifactVersion(pom.getGroupId(), pom.getArtifactId(), pom.getVersion());
                if (!visited.add(id)) {
                    break;
                }
                lineage.add(pom);
                Parent parent = pom.getParent();
                if (parent == null) {
                    break;
                }
                GroupArtifactVersion parentGav = parent.getGav();
                String parentGroupId = resolveCoordinate(lineage, parentGav.getGroupId());
                String parentVersion = resolveCoordinate(lineage, parentGav.getVersion());
                if (parentGroupId == null || parentVersion == null) {
                    break;
                }
                pom = pomFor(new GroupArtifactVersion(parentGroupId, parentGav.getArtifactId(), parentVersion));
            }
            return lineage;
        }

        private static @Nullable String resolveCoordinate(List<Pom> lineage, @Nullable String value) {
            if (value == null || !value.contains("${")) {
                return value;
            }
            String resolved = interpolate(lineage, value);
            return resolved == null || resolved.contains("${") ? null : resolved;
        }

        List<License> licensesFor(GroupArtifactVersion gav) {
            Pom pom = pomFor(gav);
            return pom == null ? emptyList() : pom.getLicenses();
        }
    }
}
