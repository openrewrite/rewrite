/*
 * Copyright 2025 the original author or authors.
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
package org.openrewrite.maven.graph;

import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.semver.DependencyMatcher;

import java.util.*;

/**
 * Walks a dependency tree lazily, finding dependencies that match a given matcher.
 * Uses depth-first pre-order traversal with cycle detection to avoid infinite loops.
 * Pre-order means parent dependencies are visited before their children.
 * <p>
 * This class encapsulates the common pattern used by dependency insight recipes
 * to traverse dependency trees without creating intermediate objects for
 * non-matching dependencies, reducing GC pressure on large dependency graphs.
 */
public class DependencyTreeWalker {
    /**
     * Callback interface for handling dependencies during tree traversal.
     */
    @FunctionalInterface
    public interface Callback {
        /**
         * Called once per matching dependency reachable from a given root, with a single
         * representative path (the first one reached in depth-first order). Because the walk
         * dedups dependencies it has already visited, a dependency reachable through multiple
         * paths (a diamond) fires the callback only once rather than once per path.
         * <p>
         * The path is in <b>leaf-to-root order</b>: {@code path.getFirst()} returns the current
         * dependency, {@code path.getLast()} returns the direct (root) dependency.
         *
         * @param dependency the current dependency being visited/matched
         * @param path       the path from this dependency to direct dependency (leaf-to-root order);
         *                   use {@code getLast()} for the direct dependency, iterate normally for leaf-to-root
         */
        void accept(ResolvedDependency dependency, Deque<ResolvedDependency> path);
    }

    /**
     * Walks the dependency tree starting from the given roots, calling the callback
     * for each dependency that matches the matcher (or all dependencies if matcher is null).
     * Uses caching to avoid re-traversing duplicate dependencies.
     *
     * @param roots    the direct dependencies to start traversal from
     * @param matcher  the matcher to test dependencies against, or null to visit all
     * @param callback called for each matching dependency with its path
     */
    public static void walk(List<ResolvedDependency> roots, @Nullable DependencyMatcher matcher, Callback callback) {
        for (ResolvedDependency root : roots) {
            walk(root, matcher, callback);
        }
    }

    /**
     * Walks a single dependency tree, calling the callback for each match.
     *
     * @param root     the direct dependency to start traversal from
     * @param matcher  the matcher to test dependencies against, or null to visit all
     * @param callback called for each matching dependency with its path
     */
    public static void walk(ResolvedDependency root, @Nullable DependencyMatcher matcher, Callback callback) {
        walkRecursive(root, matcher, new ArrayDeque<>(), new HashSet<>(), callback);
    }

    private static void walkRecursive(
            ResolvedDependency dependency,
            @Nullable DependencyMatcher matcher,
            Deque<ResolvedDependency> path,
            Set<GroupArtifactVersion> visited,
            Callback callback
    ) {
        // A single visited-set spanning the whole walk (not just the current path) both prevents
        // cycles and dedups subtrees reachable through multiple paths. Without it a diamond-heavy
        // graph expands combinatorially into O(paths); with it the walk stays O(nodes).
        if (!visited.add(dependency.getGav().asGroupArtifactVersion())) {
            return;
        }

        path.addFirst(dependency);
        if (matcher == null || matcher.matches(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion())) {
            callback.accept(dependency, new ArrayDeque<>(path));
        }

        for (ResolvedDependency child : dependency.getDependencies()) {
            walkRecursive(child, matcher, path, visited, callback);
        }
        path.removeFirst();
    }

    /**
     * Renders a dependency path as an inverse tree string for display.
     * Shows the matched dependency at the top, with parents indented below,
     * ending with the scope/configuration.
     * <p>
     * Example output for a transitive dependency:
     * <pre>
     * matched:artifact:1.0
     * \--- parent:artifact:2.0
     *      \--- direct:artifact:3.0
     *           \--- compile
     * </pre>
     *
     * @param scopeOrConfig  the scope (Maven) or configuration name (Gradle)
     * @param dependencyPath the path in leaf-to-root order (matched dependency first, direct dependency last)
     * @return formatted inverse dependency tree string
     */
    public static String renderPath(String scopeOrConfig, Deque<ResolvedDependency> dependencyPath) {
        if (dependencyPath.isEmpty()) {
            return "";
        }

        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (ResolvedDependency dep : dependencyPath) {
            if (depth == 0) {
                sb.append(formatDependency(dep.getGav()));
            } else {
                appendIndentedLine(sb, depth - 1, formatDependency(dep.getGav()));
            }
            depth++;
        }
        appendIndentedLine(sb, depth - 1, scopeOrConfig);
        return sb.toString();
    }

    private static void appendIndentedLine(StringBuilder tree, int depth, String content) {
        tree.append("\n");
        for (int i = 0; i < depth; i++) {
            tree.append("     ");
        }
        tree.append("\\--- ").append(content);
    }

    private static String formatDependency(ResolvedGroupArtifactVersion gav) {
        return formatDependency(gav.asGroupArtifactVersion());
    }

    private static String formatDependency(GroupArtifactVersion gav) {
        return gav.getGroupId() + ":" + gav.getArtifactId() + ":" + gav.getVersion();
    }

    /**
     * Collects dependency match information while walking the dependency tree.
     * This collector builds two maps that track:
     * <ul>
     *   <li>Which scopes/configurations contain direct dependencies that match or transitively depend on matches</li>
     *   <li>Which target dependencies are reachable from each direct dependency</li>
     * </ul>
     * <p>
     * This is the pattern used by dependency insight recipes to mark direct dependencies
     * based on their transitive dependencies.
     *
     * @param <S> the scope type (e.g., Maven Scope or Gradle configuration name String)
     */
    public static class Matches<S> {
        private static final Comparator<GroupArtifactVersion> BY_COORDINATES = Comparator.comparing(DependencyTreeWalker::formatDependency);

        private final Map<S, Set<GroupArtifactVersion>> scopeToDirectDependency = new HashMap<>();
        private final Map<GroupArtifactVersion, Set<GroupArtifactVersion>> directDependencyToTargetDependency = new HashMap<>();

        /**
         * What each direct dependency resolved to, once per scope that it has a match in.
         */
        private final Map<GroupArtifactVersion, List<ResolvedDependency>> resolvedDirectDependencies = new HashMap<>();

        /**
         * Walks the dependency tree for a given scope, collecting match mappings.
         *
         * @param scope      the scope or configuration name
         * @param root       the direct dependency to walk from
         * @param matcher    the matcher to test dependencies against
         * @param callback   optional callback for additional per-match processing (may be null)
         */
        public void collect(S scope, ResolvedDependency root, DependencyMatcher matcher, @Nullable Callback callback) {
            boolean[] found = new boolean[1];
            walk(root, matcher, (matched, path) -> {
                found[0] = true;
                // path is in leaf-to-root order: getLast() gives direct dependency
                ResolvedDependency directDependency = path.getLast();
                GroupArtifactVersion directGav = directDependency.getGav().asGroupArtifactVersion();
                GroupArtifactVersion matchedGav = matched.getGav().asGroupArtifactVersion();

                scopeToDirectDependency.computeIfAbsent(scope, __ -> new HashSet<>()).add(directGav);
                directDependencyToTargetDependency.computeIfAbsent(directGav, __ -> new HashSet<>()).add(matchedGav);

                if (callback != null) {
                    callback.accept(matched, path);
                }
            });
            if (found[0]) {
                resolvedDirectDependencies.computeIfAbsent(root.getGav().asGroupArtifactVersion(), __ -> new ArrayList<>()).add(root);
            }
        }

        /**
         * Returns the mapping from scope to direct dependencies that have matching transitives.
         */
        public Map<S, Set<GroupArtifactVersion>> byScope() {
            return scopeToDirectDependency;
        }

        /**
         * Returns the mapping from direct dependency to the transitive dependencies that matched.
         */
        public Map<GroupArtifactVersion, Set<GroupArtifactVersion>> byDirectDependency() {
            return directDependencyToTargetDependency;
        }

        /**
         * Describes how direct dependencies bring in everything that matched beneath them.
         *
         * @see #describe(Collection, Set)
         */
        public String describe(Collection<GroupArtifactVersion> directDependencies) {
            Set<GroupArtifactVersion> targets = new HashSet<>();
            for (GroupArtifactVersion direct : directDependencies) {
                targets.addAll(directDependencyToTargetDependency.getOrDefault(direct, Collections.emptySet()));
            }
            return describe(directDependencies, targets);
        }

        /**
         * Describes how direct dependencies bring in the {@code targets}, as a nested Markdown list. Each direct
         * dependency starts a tree that has every target beneath it once, in bold, on the shortest path to it:
         * <pre>
         * - `com.amazonaws:aws-java-sdk-s3:1.12.353`
         *   - `com.amazonaws:aws-java-sdk-core:1.12.353`
         *     - **`com.fasterxml.jackson.core:jackson-databind:2.12.7.1`**
         *       - **`com.fasterxml.jackson.core:jackson-core:2.12.7`**
         * </pre>
         * A direct dependency that is itself the only target needs no list, so it is described by its coordinates alone.
         *
         * @param directDependencies the direct dependencies to start from; those that reach no target are left out
         * @param targets            the matched dependencies to show
         * @return the description, or an empty string if no target is reached
         */
        public String describe(Collection<GroupArtifactVersion> directDependencies, Set<GroupArtifactVersion> targets) {
            Map<GroupArtifactVersion, Map<GroupArtifactVersion, Set<GroupArtifactVersion>>> trees = new TreeMap<>(BY_COORDINATES);
            for (GroupArtifactVersion direct : directDependencies) {
                Map<GroupArtifactVersion, Set<GroupArtifactVersion>> tree = shortestPaths(direct, targets);
                if (!tree.isEmpty() || targets.contains(direct)) {
                    trees.put(direct, tree);
                }
            }
            if (trees.size() == 1 && trees.values().iterator().next().isEmpty()) {
                return "`" + formatDependency(trees.keySet().iterator().next()) + "`";
            }
            List<String> lines = new ArrayList<>();
            trees.forEach((direct, tree) -> appendTree(lines, "", direct, tree, targets));
            return String.join("\n", lines);
        }

        private static void appendTree(List<String> lines, String indent, GroupArtifactVersion gav,
                                       Map<GroupArtifactVersion, Set<GroupArtifactVersion>> tree, Set<GroupArtifactVersion> targets) {
            String emphasis = targets.contains(gav) ? "**" : "";
            lines.add(indent + "- " + emphasis + "`" + formatDependency(gav) + "`" + emphasis);
            for (GroupArtifactVersion child : tree.getOrDefault(gav, Collections.emptySet())) {
                appendTree(lines, indent + "  ", child, tree, targets);
            }
        }

        /**
         * Finds the shortest path from a direct dependency to each target by walking breadth-first, so the first
         * parent to reach a dependency is on a shortest path to it.
         *
         * @return the children of each dependency on those paths
         */
        private Map<GroupArtifactVersion, Set<GroupArtifactVersion>> shortestPaths(GroupArtifactVersion direct, Set<GroupArtifactVersion> targets) {
            Map<GroupArtifactVersion, GroupArtifactVersion> parents = new HashMap<>();
            parents.put(direct, null);
            // The same coordinates can have different children in each scope, so visit every instance rather than
            // every coordinate. Instances are shared within a scope, which keeps this to O(nodes + edges).
            Set<ResolvedDependency> visited = Collections.newSetFromMap(new IdentityHashMap<>());
            Deque<ResolvedDependency> queue = new ArrayDeque<>(resolvedDirectDependencies.getOrDefault(direct, Collections.emptyList()));
            while (!queue.isEmpty()) {
                ResolvedDependency dependency = queue.remove();
                if (!visited.add(dependency)) {
                    continue;
                }
                GroupArtifactVersion parent = dependency.getGav().asGroupArtifactVersion();
                List<ResolvedDependency> children = new ArrayList<>(dependency.getDependencies());
                children.sort(Comparator.comparing(child -> formatDependency(child.getGav())));
                for (ResolvedDependency child : children) {
                    GroupArtifactVersion childGav = child.getGav().asGroupArtifactVersion();
                    // Not putIfAbsent, which would give the direct dependency a parent when a cycle leads back to it
                    if (!parents.containsKey(childGav)) {
                        parents.put(childGav, parent);
                    }
                    queue.add(child);
                }
            }

            Map<GroupArtifactVersion, Set<GroupArtifactVersion>> tree = new HashMap<>();
            for (GroupArtifactVersion target : targets) {
                GroupArtifactVersion child = target;
                GroupArtifactVersion parent = parents.get(child);
                while (parent != null && tree.computeIfAbsent(parent, __ -> new TreeSet<>(BY_COORDINATES)).add(child)) {
                    child = parent;
                    parent = parents.get(child);
                }
            }
            return tree;
        }

        /**
         * Returns true if no matches were found.
         */
        public boolean isEmpty() {
            return directDependencyToTargetDependency.isEmpty();
        }
    }
}
