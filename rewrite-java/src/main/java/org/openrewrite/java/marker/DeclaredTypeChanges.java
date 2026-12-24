/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.java.marker;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.java.tree.JavaType;

import java.util.*;
import java.util.function.Function;

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Comparator.comparingInt;

/**
 * The type declarations that recipes of a run renamed or added so far, and the renames that recipes started and may
 * still make on files the run hasn't come to. {@link JavaSourceSet#current} and {@link JavaSourceSet#currentWithPending}
 * read them.
 */
class DeclaredTypeChanges {

    @Value
    private static class Change {
        int cycle;
        int recipePosition;

        /**
         * New names by old name.
         */
        Map<String, String> renamed;

        Set<String> added;
    }

    @Value
    private static class Started {
        int recipePosition;
        Object rename;
    }

    @Value
    private static class Reader {
        int recipePosition;
        boolean withPending;
    }

    @Value
    private static class Read {
        JavaSourceSet sourceSet;
        int cycle;
        int changes;
        int started;
        JavaSourceSet current;
    }

    /**
     * In the order of the recipes, and for one recipe in the order it made them. The run takes a file through all
     * recipes before the next file, so they aren't recorded in this order.
     */
    private final List<Change> changes = new ArrayList<>();

    /**
     * The renames that started in {@link #startedInCycle}, with the new names by old that each gives the names of a
     * source set. Those of earlier cycles have visited every file, so all they renamed is in {@link #changes}.
     */
    private final Map<Started, Function<NavigableSet<String>, Map<String, String>>> started = new LinkedHashMap<>();
    private int startedInCycle;

    /**
     * What each reader got last. A run visits the files of a source set one after another, and they share its marker.
     */
    private final Map<Reader, Read> reads = new HashMap<>();
    private @Nullable Listed lastListed;

    synchronized void start(int cycle, int recipePosition, Object rename,
                            Function<NavigableSet<String>, Map<String, String>> newNames) {
        if (startedInCycle != cycle) {
            started.clear();
            startedInCycle = cycle;
        }
        started.putIfAbsent(new Started(recipePosition, rename), newNames);
    }

    synchronized void rename(int cycle, int recipePosition, Map<String, String> renamed) {
        record(new Change(cycle, recipePosition, renamed, emptySet()));
    }

    synchronized void add(int cycle, int recipePosition, Collection<String> added) {
        record(new Change(cycle, recipePosition, emptyMap(), new LinkedHashSet<>(added)));
    }

    private void record(Change change) {
        int index = changes.size();
        while (index > 0 && isBefore(change, changes.get(index - 1).getCycle(), changes.get(index - 1).getRecipePosition())) {
            index--;
        }
        changes.add(index, change);
    }

    private static boolean isBefore(Change change, int cycle, int recipePosition) {
        return change.getCycle() < cycle || change.getCycle() == cycle && change.getRecipePosition() < recipePosition;
    }

    synchronized JavaSourceSet read(JavaSourceSet sourceSet, int cycle, int recipePosition, boolean withPending) {
        List<Change> before = new ArrayList<>();
        for (Change change : changes) {
            if (!isBefore(change, cycle, recipePosition)) {
                break;
            }
            before.add(change);
        }
        List<Function<NavigableSet<String>, Map<String, String>>> pending = new ArrayList<>();
        if (withPending && startedInCycle == cycle) {
            // One recipe can both rename and read, in either order, so its own renames may be pending too
            started.entrySet().stream()
                    .filter(s -> s.getKey().getRecipePosition() <= recipePosition)
                    .sorted(comparingInt(s -> s.getKey().getRecipePosition()))
                    .forEach(s -> pending.add(s.getValue()));
        }
        if (before.isEmpty() && pending.isEmpty()) {
            return sourceSet;
        }
        Reader reader = new Reader(recipePosition, withPending);
        Read last = reads.get(reader);
        if (last == null || last.getSourceSet() != sourceSet || last.getCycle() != cycle ||
            last.getChanges() != before.size() || last.getStarted() != pending.size()) {
            last = new Read(sourceSet, cycle, before.size(), pending.size(),
                    sourceSet.withClasspath(new CurrentClasspath(sourceSet, before, pending)));
            reads.put(reader, last);
        }
        return last.getCurrent();
    }

    private synchronized Listed listed(JavaSourceSet sourceSet) {
        if (lastListed == null || lastListed.sourceSet != sourceSet) {
            lastListed = new Listed(sourceSet);
        }
        return lastListed;
    }

    /**
     * The names that the marker of a source set lists.
     */
    private static class Listed {
        private final JavaSourceSet sourceSet;
        private final TreeMap<String, List<Integer>> positions = new TreeMap<>();
        private @Nullable Set<String> fromDependencies;

        Listed(JavaSourceSet sourceSet) {
            this.sourceSet = sourceSet;
            int position = 0;
            for (JavaType.FullyQualified type : sourceSet.getClasspath()) {
                positions.computeIfAbsent(type.getFullyQualifiedName(), n -> new ArrayList<>(1)).add(position++);
            }
        }

        boolean isFromDependency(String name) {
            if (fromDependencies == null) {
                fromDependencies = new HashSet<>();
                for (List<JavaType.FullyQualified> types : sourceSet.getGavToTypes().values()) {
                    for (JavaType.FullyQualified type : types) {
                        fromDependencies.add(type.getFullyQualifiedName());
                    }
                }
            }
            return fromDependencies.contains(name);
        }
    }

    /**
     * The classpath of a source set after some changes. Many readers get one and never look, so it is worked out on
     * the first look.
     */
    private class CurrentClasspath extends AbstractList<JavaType.FullyQualified> implements RandomAccess {
        private final JavaSourceSet sourceSet;
        private final List<Change> changes;
        private final List<Function<NavigableSet<String>, Map<String, String>>> pending;
        private @Nullable List<JavaType.FullyQualified> current;

        CurrentClasspath(JavaSourceSet sourceSet, List<Change> changes,
                         List<Function<NavigableSet<String>, Map<String, String>>> pending) {
            this.sourceSet = sourceSet;
            this.changes = changes;
            this.pending = pending;
        }

        @Override
        public JavaType.FullyQualified get(int index) {
            return current().get(index);
        }

        @Override
        public int size() {
            return current().size();
        }

        private synchronized List<JavaType.FullyQualified> current() {
            if (current == null) {
                current = apply();
            }
            return current;
        }

        private List<JavaType.FullyQualified> apply() {
            Listed listed = listed(sourceSet);
            NavigableSet<String> names = new TreeSet<>(listed.positions.navigableKeySet());
            Set<String> touched = new LinkedHashSet<>();
            for (Change change : changes) {
                List<String> renamed = new ArrayList<>();
                for (String oldName : change.getRenamed().keySet()) {
                    // A source set that doesn't list the type can't see it, or lists none of its own
                    if (names.contains(oldName)) {
                        renamed.add(oldName);
                    }
                }
                for (String oldName : renamed) {
                    // A dependency may have a type of the name too, which no recipe renames
                    if (!listed.isFromDependency(oldName)) {
                        names.remove(oldName);
                        touched.add(oldName);
                    }
                }
                for (String oldName : renamed) {
                    names.add(change.getRenamed().get(oldName));
                    touched.add(change.getRenamed().get(oldName));
                }
                names.addAll(change.getAdded());
                touched.addAll(change.getAdded());
            }
            for (Function<NavigableSet<String>, Map<String, String>> newNames : pending) {
                Collection<String> possible = newNames.apply(Collections.unmodifiableNavigableSet(names)).values();
                names.addAll(possible);
                touched.addAll(possible);
            }

            BitSet removed = new BitSet();
            List<JavaType.FullyQualified> added = new ArrayList<>();
            for (String name : touched) {
                List<Integer> positions = listed.positions.get(name);
                if (positions == null && names.contains(name)) {
                    added.add(JavaType.ShallowClass.build(name));
                } else if (positions != null && !names.contains(name)) {
                    positions.forEach(removed::set);
                }
            }
            return removed.isEmpty() && added.isEmpty() ? sourceSet.getClasspath() :
                    new ChangedClasspath(sourceSet.getClasspath(), removed.stream().toArray(), added);
        }
    }

    /**
     * A view, since a classpath can have tens of thousands of types that it resolves when read.
     */
    private static class ChangedClasspath extends AbstractList<JavaType.FullyQualified> implements RandomAccess {
        private final List<JavaType.FullyQualified> before;
        private final int[] removed;
        private final List<JavaType.FullyQualified> added;

        ChangedClasspath(List<JavaType.FullyQualified> before, int[] removed, List<JavaType.FullyQualified> added) {
            this.before = before;
            this.removed = removed;
            this.added = added;
        }

        @Override
        public JavaType.FullyQualified get(int index) {
            int kept = before.size() - removed.length;
            if (index >= kept) {
                return added.get(index - kept);
            }
            int original = index;
            for (int r : removed) {
                if (r > original) {
                    break;
                }
                original++;
            }
            return before.get(original);
        }

        @Override
        public int size() {
            return before.size() - removed.length + added.size();
        }
    }
}
