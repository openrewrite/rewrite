/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.gradle.search;

import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.attributes.ProjectAttribute;
import org.openrewrite.gradle.internal.DependencyDeclarations;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.graph.DependencyGraph;
import org.openrewrite.maven.graph.DependencyTreeWalker;
import org.openrewrite.maven.table.DependenciesInUse;
import org.openrewrite.maven.table.ExplainDependenciesInUse;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;

import java.util.*;
import java.util.function.Function;

import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class DependencyInsight extends Recipe {
    transient DependenciesInUse dependenciesInUse = new DependenciesInUse(this);
    transient ExplainDependenciesInUse explainDependenciesInUse = new ExplainDependenciesInUse(this);

    private static final MethodMatcher DEPENDENCY_CLOSURE_MATCHER = new MethodMatcher("org.gradle.api.Project dependencies(..)", true);
    private static final Function<Object, Set<GroupArtifactVersion>> EMPTY = gav -> new HashSet<>();

    @Option(displayName = "Group pattern",
            description = "Group glob pattern used to match dependencies.",
            example = "com.fasterxml.jackson.module")
    String groupIdPattern;

    @Option(displayName = "Artifact pattern",
            description = "Artifact glob pattern used to match dependencies.",
            example = "jackson-module-*")
    String artifactIdPattern;

    @Option(displayName = "Version",
            description = "Match only dependencies with the specified resolved version. " +
                    "Node-style [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors) may be used." +
                    "All versions are searched by default.",
            example = "1.x",
            required = false)
    @Nullable
    String version;

    @Option(displayName = "Scope",
            description = "Match dependencies with the specified scope. If not specified, all configurations will be searched.",
            example = "compileClasspath",
            required = false)
    @Nullable
    String configuration;

    String displayName = "Gradle dependency insight";

    String description = "Find direct and transitive dependencies matching a group, artifact, resolved version, and optionally a configuration name. " +
                "Results include dependencies that either directly match or transitively include a matching dependency.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> v = super.validate()
                .and(Validated.test(
                        "coordinates",
                        "groupIdPattern AND artifactIdPattern must not both be generic wildcards",
                        this,
                        r -> !("*".equals(r.groupIdPattern) && "*".equals(artifactIdPattern))
                ));
        if (version != null) {
            v = v.and(Semver.validate(version, null));
        }
        return v;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return sourceFile.getMarkers().findFirst(GradleProject.class).isPresent();
            }

            @Override
            public Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                SourceFile sourceFile = (SourceFile) requireNonNull(tree);
                Optional<GradleProject> maybeGradleProject = sourceFile.getMarkers().findFirst(GradleProject.class);
                if (!maybeGradleProject.isPresent()) {
                    return sourceFile;
                }
                GradleProject gp = maybeGradleProject.get();
                String projectName = ProjectName.of(sourceFile);
                String sourceSetName = sourceFile.getMarkers()
                        .findFirst(JavaSourceSet.class)
                        .map(JavaSourceSet::getName)
                        .orElse("main");

                Map<String, Map<ResolvedGroupArtifactVersion, DependencyGraph>> dependencyPathsByConfiguration = new HashMap<>();
                DependencyTreeWalker.Matches<String> matches = new DependencyTreeWalker.Matches<>();
                collectMatchingDependencies(gp, dependencyPathsByConfiguration, matches);

                if (matches.isEmpty()) {
                    return sourceFile;
                }

                for (Map.Entry<String, Map<ResolvedGroupArtifactVersion, DependencyGraph>> configurationEntry : dependencyPathsByConfiguration.entrySet()) {
                    for (Map.Entry<ResolvedGroupArtifactVersion, DependencyGraph> entry : configurationEntry.getValue().entrySet()) {
                        ResolvedGroupArtifactVersion gav = entry.getKey();
                        dependenciesInUse.insertRow(ctx, new DependenciesInUse.Row(
                                projectName,
                                sourceSetName,
                                gav.getGroupId(),
                                gav.getArtifactId(),
                                gav.getVersion(),
                                gav.getDatedSnapshotVersion(),
                                configurationEntry.getKey(),
                                entry.getValue().getSize()
                        ));
                        explainDependenciesInUse.insertRow(ctx, new ExplainDependenciesInUse.Row(
                                projectName,
                                sourceSetName,
                                gav.getGroupId(),
                                gav.getArtifactId(),
                                gav.getVersion(),
                                gav.getDatedSnapshotVersion(),
                                configurationEntry.getKey(),
                                entry.getValue().getSize(),
                                entry.getValue().print()
                        ));
                    }
                }

                // Non-resolvable configurations may contain the requested which has been found to transitively depend on the target
                Map<String, Set<GroupArtifactVersion>> configurationToDirectDependency = matches.byScope();
                Map<GroupArtifactVersion, Set<GroupArtifactVersion>> directDependencyToTargetDependency = matches.byDirectDependency();
                for (GradleDependencyConfiguration c : gp.getConfigurations()) {
                    if (configurationToDirectDependency.containsKey(c.getName())) {
                        continue;
                    }
                    for (Dependency dependency : c.getRequested()) {
                        GroupArtifactVersion gav = dependency.getGav();
                        Optional<GroupArtifactVersion> matchingGroupArtifact = directDependencyToTargetDependency.keySet().stream().filter(key -> key.equals(gav)).findFirst();
                        if (!matchingGroupArtifact.isPresent()) {
                            matchingGroupArtifact = directDependencyToTargetDependency.keySet().stream().filter(key -> key.asGroupArtifact().equals(gav.asGroupArtifact())).findFirst();
                        }

                        matchingGroupArtifact.ifPresent(v ->
                                configurationToDirectDependency.computeIfAbsent(c.getName(), EMPTY).add(v));
                    }
                }
                return new MarkIndividualDependency(gp, configurationToDirectDependency, matches).attachMarkers(sourceFile, ctx);
            }

            private boolean matchesConfiguration(GradleDependencyConfiguration c) {
                return configuration == null || configuration.isEmpty() || c.getName().equals(configuration);
            }

            private void collectMatchingDependencies(
                    GradleProject gp,
                    Map<String, Map<ResolvedGroupArtifactVersion, DependencyGraph>> dependencyPathsByConfiguration,
                    DependencyTreeWalker.Matches<String> matches
            ) {
                VersionComparator versionComparator = version != null ? Semver.validate(version, null).getValue() : null;
                DependencyMatcher dependencyMatcher = new DependencyMatcher(groupIdPattern, artifactIdPattern, versionComparator);

                for (GradleDependencyConfiguration c : gp.getConfigurations()) {
                    if (!matchesConfiguration(c)) {
                        continue;
                    }
                    String configName = c.getName();
                    List<ResolvedDependency> roots = new ArrayList<>();
                    for (ResolvedDependency resolvedDependency : c.getDirectResolved()) {
                        if (!resolvedDependency.isDirect()) {
                            continue;
                        }
                        roots.add(resolvedDependency);
                        matches.collect(configName, resolvedDependency, dependencyMatcher, null);
                    }
                    Map<ResolvedGroupArtifactVersion, DependencyGraph> graphs =
                            DependencyGraph.build(configName, roots, dependencyMatcher);
                    if (!graphs.isEmpty()) {
                        dependencyPathsByConfiguration.computeIfAbsent(configName, __ -> new HashMap<>()).putAll(graphs);
                    }
                }
            }
        };
    }

    /**
     * Marks each declaration that brings in a match. Matches that no declaration accounts for, because it is written in
     * a way we don't recognize or is somewhere else entirely, go on the project's {@code dependencies} block, or on the
     * whole build file if it has none.
     */
    @RequiredArgsConstructor
    private static class MarkIndividualDependency extends JavaIsoVisitor<ExecutionContext> {
        private final GradleProject gradleProject;
        private final Map<String, Set<GroupArtifactVersion>> configurationToDirectDependency;
        private final DependencyTreeWalker.Matches<String> matches;
        private final Set<GroupArtifactVersion> individuallyMarkedDependencies = new HashSet<>();

        public Tree attachMarkers(Tree before, ExecutionContext ctx) {
            Tree after = visitNonNull(before, ctx);
            Set<GroupArtifactVersion> unmarked = new HashSet<>(matches.byDirectDependency().keySet());
            unmarked.removeAll(individuallyMarkedDependencies);
            if (unmarked.isEmpty()) {
                return after;
            }
            // Only now is it known which matches are left over, whatever order the blocks are written in
            String description = matches.describe(unmarked);
            UUID dependenciesBlock = findDependenciesBlock(after);
            if (dependenciesBlock == null) {
                return SearchResult.found(after, description);
            }
            return new JavaIsoVisitor<ExecutionContext>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                    return method.getId().equals(dependenciesBlock) ?
                            SearchResult.found(method, description) :
                            super.visitMethodInvocation(method, ctx);
                }
            }.visitNonNull(after, ctx);
        }

        /**
         * The block that declares dependencies for this file's own project, preferring one at the top level to one nested
         * in the configuration of something else, such as a task.
         */
        private static @Nullable UUID findDependenciesBlock(Tree buildFile) {
            List<UUID> topLevel = new ArrayList<>();
            List<UUID> nested = new ArrayList<>();
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                    boolean isNested = getCursor().getParentTreeCursor().firstEnclosing(J.MethodInvocation.class) != null;
                    if (!isNested) {
                        // By name, because Kotlin build scripts may not have type attribution
                        if ("dependencies".equals(method.getSimpleName()) && method.getSelect() == null) {
                            topLevel.add(method.getId());
                        }
                    } else if (DEPENDENCY_CLOSURE_MATCHER.matches(method)) {
                        String configured = DependencyDeclarations.block(getCursor());
                        if (configured == null || "allprojects".equals(configured)) {
                            nested.add(method.getId());
                        }
                    }
                    return super.visitMethodInvocation(method, p);
                }
            }.visit(buildFile, 0);
            return !topLevel.isEmpty() ? topLevel.get(0) : nested.isEmpty() ? null : nested.get(0);
        }

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            Set<GroupArtifactVersion> candidates = configurationToDirectDependency.get(m.getSimpleName());
            if (candidates == null || !GradleDependency.isDependencyDeclaration(getCursor())) {
                return m;
            }
            Set<GroupArtifact> declared = projectDependencies(m);
            new GradleDependency.Matcher().get(getCursor()).ifPresent(dependency ->
                    declared.add(dependency.getResolvedDependency().getGav().asGroupArtifact()));

            Set<GroupArtifactVersion> marked = new HashSet<>();
            for (GroupArtifact ga : declared) {
                candidates.stream()
                        .filter(dep -> dep.asGroupArtifact().equals(ga))
                        .findAny()
                        .ifPresent(marked::add);
            }
            if (marked.isEmpty()) {
                return m;
            }
            individuallyMarkedDependencies.addAll(marked);
            return SearchResult.found(m, matches.describe(marked));
        }

        /**
         * The coordinates of the projects that a declaration such as {@code implementation(project(":core"))} depends on.
         */
        private Set<GroupArtifact> projectDependencies(J.MethodInvocation declaration) {
            Set<GroupArtifact> projects = new HashSet<>();
            GradleDependencyConfiguration configuration = gradleProject.getConfiguration(declaration.getSimpleName());
            if (configuration != null) {
                Set<String> paths = new HashSet<>();
                addProjectPaths(declaration, paths);
                for (Dependency requested : configuration.getRequested()) {
                    if (paths.contains(requested.getAttributes().get(ProjectAttribute.key()))) {
                        projects.add(requested.getGav().asGroupArtifact());
                    }
                }
            }
            return projects;
        }

        private static void addProjectPaths(J.MethodInvocation call, Set<String> paths) {
            for (Expression argument : call.getArguments()) {
                if (argument instanceof J.MethodInvocation) {
                    // project(..) itself, or a wrapper around it such as platform(..) or testFixtures(..)
                    addProjectPaths((J.MethodInvocation) argument, paths);
                } else if ("project".equals(call.getSimpleName())) {
                    Expression value = argument instanceof G.MapEntry ? ((G.MapEntry) argument).getValue() :
                            argument instanceof J.Assignment ? ((J.Assignment) argument).getAssignment() : argument;
                    // A path starts with a colon, unlike the name of a configuration
                    if (value instanceof J.Literal && ((J.Literal) value).getValue() instanceof String &&
                        ((String) ((J.Literal) value).getValue()).startsWith(":")) {
                        paths.add((String) ((J.Literal) value).getValue());
                    }
                }
            }
        }
    }
}
