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

import lombok.RequiredArgsConstructor;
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
 * Builds a tree of resolved dependencies for each scope from the {@link CollectedGraph}. Each tree uses only the
 * nodes that won their version conflicts. Maven gives a winner the widest scope in its group, so a winner also stands
 * in where a scope reaches only its loser. Failed direct dependencies are thrown as {@link MavenDownloadingExceptions}
 * that carry the scopes that did resolve.
 */
@RequiredArgsConstructor
public class DependencyGraphMapper {

    private static final Scope[] RESOLVE_SCOPES = {Scope.Compile, Scope.Runtime, Scope.Test, Scope.Provided};

    private final MavenPomCache pomCache;

    public Map<Scope, List<ResolvedDependency>> map(CollectedGraph outcome, ResolvedPom resolvedPom,
                                                    Pom requested, ExecutionContext ctx) throws MavenDownloadingExceptions {
        Index index = new Index(outcome.getServedBy(), outcome.getDeclaredDependencies(), outcome.getReactorPoms(),
                pomCache, MavenExecutionContextView.view(ctx).getPinnedSnapshotVersions());
        List<Dependency> requestedDependencies = resolvedPom.getRequestedDependencies();

        Map<Scope, List<ResolvedDependency>> result = new LinkedHashMap<>();
        MavenDownloadingExceptions exceptions = null;
        // Report each failure once per direct dependency, even when it fails in several scopes.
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
                // A scope with a failure is left out of the result.
                continue;
            }
            result.put(scope, project(outcome.getRoot(), scope, requestedDependencies, resolvedPom, index));
        }

        if (exceptions != null) {
            throw exceptions.setPartialResult(partial(resolvedPom, result));
        }
        return result;
    }

    // ---- per-scope trees ----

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
                    // A loser stands in for its winner only when the winner is not yet in this scope. Unlike a winner,
                    // it is not linked to its parent unless it joins the scope.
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
                    // A node whose path does not reach this scope stays linked to its parent. It is left out of the
                    // flat list, and its children are not visited.
                    if (frame.propagationScope.transitiveOf(scope) != scope) {
                        continue;
                    }
                }
                flat.add(node);
                members.add(frame.aether);
                List<Pom> declaringLineage = index.lineageFor(node.gav);
                for (DependencyNode child : frame.aether.getChildren()) {
                    DependencyNode winner = winnerOf(child);
                    // Skip a loser whose winner is direct or already in this scope. Maven keeps a direct dependency's
                    // own scope.
                    if (winner != child && (direct.contains(winner) || members.contains(winner))) {
                        continue;
                    }
                    // Use the child's declared scope, not the narrower one Maven Resolver derives from a test or
                    // provided parent. Every direct dependency starts as compile, so the compile children of a test
                    // dependency still reach the test classpath.
                    Scope childScope = childScope(child, declaringLineage, rootPom);
                    if (childScope.isInClasspathOf(frame.propagationScope)) {
                        next.putIfAbsent(gact(child), new Frame(winner, childScope, node,
                                transitiveRequested(child, declaringLineage, node.requested), winner != child));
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
                .scm(node.scm)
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
        // LATEST and a timestamped version read their pom at the timestamp, which the base version does not name.
        GroupArtifactVersion servedGav = new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), artifact.getVersion());
        MavenRepository repository = index.repoFor(servedGav);
        String repositoryUri = repository == null ? null : repository.getUri();
        // A dependency served by a repository gets a dated version, which for a snapshot is its timestamped build.
        // A reactor project gets none.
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
        node.licenses = index.licensesFor(servedGav);
        node.scm = index.scmFor(servedGav);
        // All exclusions, including those from dependency management, decide what is removed. Only the ones declared
        // on the dependency itself decide which ancestor an exclusion is reported on.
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

    // Finds the root pom's own Dependency object, so getResolvedDependency can match it by identity. A relocated
    // dependency is declared with the coordinates it was relocated from.
    private Dependency matchRequested(DependencyNode node, List<Dependency> requestedDependencies, ResolvedPom rootPom) {
        Dependency declared = matchDeclaration(node.getArtifact(), requestedDependencies, rootPom);
        for (Artifact relocatedFrom : node.getRelocations()) {
            if (declared != null) {
                break;
            }
            declared = matchDeclaration(relocatedFrom, requestedDependencies, rootPom);
        }
        return declared != null ? declared : synthetic(node.getArtifact());
    }

    // It prefers a declaration of the artifact's own type, and otherwise the last one declared.
    private @Nullable Dependency matchDeclaration(Artifact artifact, List<Dependency> requestedDependencies, ResolvedPom rootPom) {
        String classifier = emptyToNull(artifact.getClassifier());
        String type = typeOf(artifact);
        Dependency typed = null;
        Dependency typedDefaultClassifier = null;
        Dependency exact = null;
        Dependency byGa = null;
        // Declared coordinates may use ${...} properties, so resolve them before comparing.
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
        return byGa;
    }

    // The type a dependency was declared with, which Maven keeps on the artifact it resolves
    private static String typeOf(Artifact artifact) {
        return artifact.getProperty(ArtifactProperties.TYPE, artifact.getExtension());
    }

    private static String declaredType(@Nullable String type) {
        return type == null || type.isEmpty() ? "jar" : type;
    }

    // Builds a transitive node's requested dependency from what its pom or a parent pom declares, with properties
    // filled in. When no pom declares it, uses the version from before dependency management. Its exclusions are its
    // own followed by those its dependent's requested dependency carries, since Maven applies them down the path.
    private static Dependency transitiveRequested(DependencyNode node, List<Pom> declaringLineage, Dependency dependent) {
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
        // Use the declared classifier, so an empty <classifier/> stays empty rather than null.
        String classifier = declared != null ? interpolateIfPlaceholder(declaringLineage, declared.getClassifier()) :
                emptyToNull(artifact.getClassifier());
        return Dependency.builder()
                .gav(new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), version))
                .classifier(classifier)
                .type(artifact.getExtension())
                .scope(declared != null ? interpolateIfPlaceholder(declaringLineage, declared.getScope()) : null)
                .optional(declared != null ? interpolateIfPlaceholder(declaringLineage, declared.getOptional()) : null)
                .exclusions(exclusions(declared, declaringLineage, dependent))
                .build();
    }

    private static List<GroupArtifact> exclusions(@Nullable Dependency declared, List<Pom> declaringLineage,
                                                  Dependency dependent) {
        List<GroupArtifact> own = declared == null || declared.getExclusions() == null ? emptyList() : declared.getExclusions();
        List<GroupArtifact> inherited = dependent.getExclusions() == null ? emptyList() : dependent.getExclusions();
        if (own.isEmpty() && inherited.isEmpty()) {
            return emptyList();
        }
        List<GroupArtifact> exclusions = new ArrayList<>(own.size() + inherited.size());
        for (GroupArtifact exclusion : own) {
            exclusions.add(new GroupArtifact(
                    interpolateIfPlaceholder(declaringLineage, exclusion.getGroupId()),
                    interpolateIfPlaceholder(declaringLineage, exclusion.getArtifactId())));
        }
        exclusions.addAll(inherited);
        return exclusions;
    }

    // Finds an artifact's declaration in its pom, then in each parent pom. A declaration of the artifact's own type is
    // preferred, so a jar and a test-jar of one artifact each find their own.
    private static @Nullable Dependency matchDeclared(List<Pom> declaringLineage, Artifact artifact) {
        String classifier = emptyToNull(artifact.getClassifier());
        String type = typeOf(artifact);
        for (Pom pom : declaringLineage) {
            Dependency typedDefaultClassifier = null; // g:a and type match, and the type implies the classifier
            Dependency byClassifier = null; // g:a and classifier match, but not the type
            Dependency byGa = null;      // g:a match only
            Dependency byArtifact = null; // artifactId and classifier match, groupId may be an unresolved placeholder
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

    // A null groupId is inherited from the declaring pom, so it matches. A placeholder like ${project.groupId} is
    // resolved before comparing.
    private static boolean groupIdMatches(List<Pom> declaringLineage, @Nullable String declaredGroupId, String artifactGroupId) {
        if (declaredGroupId == null || artifactGroupId.equals(declaredGroupId)) {
            return true;
        }
        return declaredGroupId.contains("${") && artifactGroupId.equals(interpolate(declaringLineage, declaredGroupId));
    }

    private static @Nullable String interpolateIfPlaceholder(List<Pom> lineage, @Nullable String value) {
        return value != null && value.contains("${") ? interpolate(lineage, value) : value;
    }

    // Fills in placeholders from the lineage's properties, nearest pom first. A placeholder that cannot be resolved
    // stays as written.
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

    // ---- failures ----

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

    // ---- graph helpers ----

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

    // The scope the child's pom declares, or compile. The root pom's managed scope can narrow that scope but never
    // widen it.
    private static Scope childScope(DependencyNode child, List<Pom> declaringLineage, ResolvedPom rootPom) {
        Artifact a = child.getArtifact();
        Dependency declared = matchDeclared(declaringLineage, a);
        Scope inContaining = declared != null && declared.getScope() != null ?
                Scope.fromName(declared.getScope()) : Scope.Compile;
        Scope inProject = rootPom.getManagedScope(a.getGroupId(), a.getArtifactId(), a.getExtension(),
                emptyToNull(a.getClassifier()));
        Scope pomScope = inProject == null ? inContaining :
                (inContaining.isInClasspathOf(inProject) ? inProject : inContaining);
        // Maven gives a conflict winner the widest scope in its conflict group, so use the wider of Maven
        // Resolver's scope and the pom's. Maven Resolver's scope is narrower when it comes from a test or provided
        // parent.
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

    /** A node that can still change while a scope's tree is built, then becomes a {@link ResolvedDependency}. */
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
        @Nullable Scm scm;
        List<GroupArtifact> ownExclusions = emptyList();      // declared and managed, decide what is removed
        List<GroupArtifact> requestedExclusions = emptyList(); // declared only, decide where it is reported
        final List<Node> children = new ArrayList<>();
        final List<GroupArtifact> effectiveExclusions = new ArrayList<>();
    }

    private static final class Frame {
        final DependencyNode aether;
        final Scope propagationScope;
        final @Nullable Node parent;
        final Dependency requested;
        // Whether this frame puts the winner where one of its conflict losers is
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

    /** Looks up the repository that served each GAV, and its cached pom. */
    static final class Index {
        private final Map<GroupArtifactVersion, MavenRepository> repositoryByGav = new HashMap<>();
        private final Map<GroupArtifactVersion, ResolvedGroupArtifactVersion> keyByGav = new HashMap<>();
        private final Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies;
        private final Map<ResolvedGroupArtifactVersion, Pom> reactorPoms;
        private final MavenPomCache pomCache;
        private final Collection<ResolvedGroupArtifactVersion> pinnedSnapshotVersions;
        // A dependency is built into a node once for each scope it is in
        private final Map<GroupArtifactVersion, Optional<Scm>> scmByGav = new HashMap<>();

        Index(Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
              Map<GroupArtifactVersion, List<GroupArtifact>> declaredDependencies,
              Map<ResolvedGroupArtifactVersion, Pom> reactorPoms,
              MavenPomCache pomCache,
              Collection<ResolvedGroupArtifactVersion> pinnedSnapshotVersions) {
            this.declaredDependencies = declaredDependencies;
            this.reactorPoms = reactorPoms;
            this.pomCache = pomCache;
            this.pinnedSnapshotVersions = pinnedSnapshotVersions;
            for (Map.Entry<ResolvedGroupArtifactVersion, MavenRepository> entry : servedBy.entrySet()) {
                ResolvedGroupArtifactVersion key = entry.getKey();
                GroupArtifactVersion gav = new GroupArtifactVersion(key.getGroupId(), key.getArtifactId(), key.getVersion());
                repositoryByGav.putIfAbsent(gav, entry.getValue());
                keyByGav.putIfAbsent(gav, key);
            }
        }

        // The dependencies a node's effective pom declares, including those from parent poms. Uses the cached pom's
        // own dependencies when the pom was never read as a descriptor.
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

        // Finds a snapshot's timestamped build, from a pin or else from the repository metadata the collect cached.
        // A release, or a snapshot without usable metadata, keeps its plain version.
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
            // A reactor pom is served by a placeholder repository. It is a project dependency, so it has no repository.
            return repository == null || "reactor:workspace".equals(repository.getUri()) ? null : repository;
        }

        @Nullable Pom pomFor(GroupArtifactVersion gav) {
            ResolvedGroupArtifactVersion key = keyByGav.get(gav);
            if (key == null) {
                return null;
            }
            Pom reactorPom = reactorPoms.get(key);
            if (reactorPom != null) {
                return reactorPom;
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

        // The pom and its parent poms, nearest first. Placeholders in a parent's coordinates are filled in from the
        // poms found so far.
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

        // The effective <scm> of the pom, from it and its parent poms
        @Nullable Scm scmFor(GroupArtifactVersion gav) {
            return scmByGav.computeIfAbsent(gav, g -> {
                List<Pom> lineage = lineageFor(g);
                return Optional.ofNullable(ScmInheritance.effectiveScm(lineage, value -> interpolate(lineage, value)));
            }).orElse(null);
        }

        List<License> licensesFor(GroupArtifactVersion gav) {
            Pom pom = pomFor(gav);
            return pom == null ? emptyList() : pom.getLicenses();
        }
    }
}
