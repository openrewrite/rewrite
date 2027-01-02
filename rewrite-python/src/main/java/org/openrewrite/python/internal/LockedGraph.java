/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Moderne Source Available License (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://docs.moderne.io/licensing/moderne-source-available-license
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.python.internal;

import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.GroupedDeclarations.Declaration;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.python.internal.uvlock.markers.MarkerInterner;
import org.openrewrite.python.internal.uvlock.markers.MarkerParser;
import org.openrewrite.python.internal.uvlock.markers.MarkerTree;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * How a manifest's declarations reach the packages of a poetry.lock or pdm.lock. Both record a package's groups, and
 * its marker in each group, as the union over its dependents of the dependent's marker and that of the dependency. An
 * edit leaves an entry as it was where those unions come out the same, so it can be told from the lock alone.
 */
public final class LockedGraph {

    private final MarkerInterner interner = new MarkerInterner();
    private final Map<Node, List<Edge>> edges = new HashMap<>();

    /**
     * Add what a locked package depends on when it is asked for with {@code extras}.
     */
    public void add(String name, Collection<String> extras, String dependency, Collection<String> dependencyExtras,
                    @Nullable String marker) {
        // the extra is already met by asking for it
        MarkerTree when = marker == null ? always() : parse(marker).simplifyExtrasWith(extra -> true);
        edges.computeIfAbsent(node(name, extras), k -> new ArrayList<>()).add(new Edge(node(dependency, dependencyExtras), when));
    }

    /**
     * Extras or groups, each in its canonical form.
     */
    public static Set<String> canonical(Collection<String> extras) {
        Set<String> canonical = new TreeSet<>();
        for (String extra : extras) {
            canonical.add(Pep508Requirement.canonicalize(extra));
        }
        return canonical;
    }

    /**
     * Each package that {@code declarations} reach, by its {@link #key}.
     */
    public Map<String, Reach> reach(GroupedDeclarations declarations) {
        Map<Node, Reach> reached = new HashMap<>();
        Deque<Node> queue = new ArrayDeque<>();
        for (Declaration declared : declarations.getDeclarations()) {
            Node node = node(declared.getName(), declared.getExtras());
            MarkerTree when = always();
            for (String condition : declared.getConditions()) {
                when = when.and(parse(condition));
            }
            Reach reach = reached.computeIfAbsent(node, k -> new Reach());
            if (reach.add(declared.getGroup(), when) | reach.require(declared.isOptional())) {
                queue.add(node);
            }
        }
        while (!queue.isEmpty()) {
            Node node = queue.poll();
            Reach from = reached.get(node);
            for (Edge edge : from(node)) {
                Reach to = reached.computeIfAbsent(edge.to, k -> new Reach());
                boolean changed = to.require(from.optional);
                for (Map.Entry<String, MarkerTree> group : new ArrayList<>(from.groups.entrySet())) {
                    changed |= to.add(group.getKey(), group.getValue().and(edge.when));
                }
                if (changed) {
                    queue.add(edge.to);
                }
            }
        }
        Map<String, Reach> byKey = new HashMap<>();
        for (Map.Entry<Node, Reach> entry : reached.entrySet()) {
            byKey.put(entry.getKey().toString(), entry.getValue());
        }
        return byKey;
    }

    /**
     * How {@link #reach} and {@link #affected} name a package asked for with {@code extras}: its canonical name alone
     * where there are none.
     */
    public static String key(String name, @Nullable Collection<String> extras) {
        return node(name, extras == null ? Collections.<String>emptySet() : extras).toString();
    }

    private List<Edge> from(Node node) {
        List<Edge> own = edges.getOrDefault(node, Collections.emptyList());
        if (node.extras.isEmpty()) {
            return own;
        }
        // a package asked for with extras is asked for without them too
        List<Edge> from = new ArrayList<>(own);
        from.add(new Edge(node(node.name, Collections.emptySet()), always()));
        if (own.isEmpty() && node.extras.size() > 1) {
            for (String extra : node.extras) {
                from.add(new Edge(node(node.name, Collections.singleton(extra)), always()));
            }
        }
        return from;
    }

    /**
     * The packages that a declaration of only one of the two manifests reaches. Every other entry stays as it is.
     */
    public Set<String> affected(GroupedDeclarations before, GroupedDeclarations after) {
        Set<Declaration> differ = new LinkedHashSet<>(before.getDeclarations());
        differ.removeAll(after.getDeclarations());
        Set<Declaration> added = new LinkedHashSet<>(after.getDeclarations());
        added.removeAll(before.getDeclarations());
        differ.addAll(added);
        Set<Node> affected = new HashSet<>();
        Deque<Node> queue = new ArrayDeque<>();
        for (Declaration declared : differ) {
            queue.add(node(declared.getName(), declared.getExtras()));
        }
        Set<String> keys = new HashSet<>();
        while (!queue.isEmpty()) {
            Node node = queue.poll();
            if (affected.add(node)) {
                keys.add(node.toString());
                for (Edge edge : from(node)) {
                    queue.add(edge.to);
                }
            }
        }
        return keys;
    }

    private MarkerTree always() {
        return MarkerTree.trueIn(interner);
    }

    private MarkerTree parse(String condition) {
        try {
            return MarkerTree.parse(interner, condition);
        } catch (MarkerParser.MarkerSyntaxException e) {
            // a condition of its own, met or not independently of the others
            return opaque(condition);
        }
    }

    private MarkerTree opaque(String condition) {
        try {
            return MarkerTree.parse(interner, "extra == 'condition-" + Hashing.sha256Hex(condition.getBytes(StandardCharsets.UTF_8)) + "'");
        } catch (MarkerParser.MarkerSyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Node node(String name, Collection<String> extras) {
        return new Node(Pep508Requirement.canonicalize(name), canonical(extras));
    }

    @Value
    private static class Node {
        String name;
        Set<String> extras;

        @Override
        public String toString() {
            return extras.isEmpty() ? name : name + extras;
        }
    }

    @Value
    private static class Edge {
        Node to;
        MarkerTree when;
    }

    /**
     * The groups that reach a package, and under which markers.
     */
    public static final class Reach {
        private final Map<String, MarkerTree> groups = new TreeMap<>();

        /**
         * Whether only optional declarations reach the package.
         */
        @Getter
        private boolean optional = true;

        public Set<String> getGroups() {
            return groups.keySet();
        }

        /**
         * Whether {@code group} reaches the package under no marker.
         */
        public boolean isAlways(String group) {
            return groups.get(group).isTrue();
        }

        /**
         * Whether {@code group} reaches the package under the same marker as in {@code other}.
         */
        public boolean sameMarker(String group, Reach other) {
            return groups.get(group).equals(other.groups.get(group));
        }

        /**
         * {@link #isAlways(String)} for the groups together, which share one marker in a pdm.lock.
         */
        public boolean isAlways() {
            return together().isTrue();
        }

        /**
         * {@link #sameMarker(String, Reach)} for the groups together.
         */
        public boolean sameMarker(Reach other) {
            return together().equals(other.together());
        }

        private MarkerTree together() {
            return groups.values().stream().reduce(MarkerTree::or).orElseThrow(IllegalStateException::new);
        }

        /**
         * Whether an entry recorded for {@code other} also describes this.
         */
        public boolean sameAs(Reach other) {
            return optional == other.optional && groups.equals(other.groups);
        }

        private boolean require(boolean optional) {
            boolean changed = this.optional && !optional;
            this.optional &= optional;
            return changed;
        }

        private boolean add(String group, MarkerTree when) {
            MarkerTree was = groups.get(group);
            MarkerTree union = was == null ? when : was.or(when);
            groups.put(group, union);
            return !union.equals(was);
        }
    }
}
