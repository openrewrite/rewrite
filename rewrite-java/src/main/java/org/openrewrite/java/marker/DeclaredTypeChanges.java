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

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;

/**
 * The type declarations that recipes of a run renamed or added, in the order the recipes run, for
 * {@link JavaSourceSet#current(org.openrewrite.SourceFile, org.openrewrite.ExecutionContext)}.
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

        boolean isBefore(int cycle, int recipePosition) {
            return this.cycle < cycle || this.cycle == cycle && this.recipePosition < recipePosition;
        }
    }

    @Value
    private static class Applied {
        WeakReference<JavaSourceSet> sourceSet;
        JavaSourceSet current;
    }

    private final List<Change> changes = new CopyOnWriteArrayList<>();

    /**
     * The last source set the first n changes were applied to, by n. A run visits the files of a source set one after
     * another, and they share its marker.
     */
    private final Map<Integer, Applied> applied = new ConcurrentHashMap<>();

    /**
     * The names that files declare after the recipes so far, for the files of which one renamed a declaration in this
     * cycle. A recipe scans every file before any recipe changes one, so its scan has the names from before them.
     */
    private final Map<Path, Set<String>> declaredByFile = new LinkedHashMap<>();
    private int declaredInCycle;

    synchronized void rename(int cycle, int recipePosition, Map<Path, Set<String>> scanned,
                             Function<Set<String>, Map<String, String>> rename) {
        if (declaredInCycle != cycle) {
            declaredByFile.clear();
            declaredInCycle = cycle;
        }
        Map<Path, Set<String>> declared = new LinkedHashMap<>(scanned);
        declared.putAll(declaredByFile);
        Map<String, String> renamed = new LinkedHashMap<>();
        declared.forEach((file, names) -> {
            Map<String, String> inFile = rename.apply(names);
            if (!inFile.isEmpty()) {
                renamed.putAll(inFile);
                Set<String> current = new LinkedHashSet<>();
                for (String name : names) {
                    current.add(inFile.getOrDefault(name, name));
                }
                declaredByFile.put(file, current);
            }
        });
        if (!renamed.isEmpty()) {
            changes.add(new Change(cycle, recipePosition, renamed, emptySet()));
        }
    }

    void add(int cycle, int recipePosition, Collection<String> added) {
        changes.add(new Change(cycle, recipePosition, emptyMap(), new LinkedHashSet<>(added)));
    }

    JavaSourceSet applyTo(JavaSourceSet sourceSet, int cycle, int recipePosition) {
        int before = 0;
        for (Change change : changes) {
            if (!change.isBefore(cycle, recipePosition)) {
                break;
            }
            before++;
        }
        if (before == 0) {
            return sourceSet;
        }
        Applied last = applied.get(before);
        if (last == null || last.getSourceSet().get() != sourceSet) {
            last = new Applied(new WeakReference<>(sourceSet), apply(sourceSet, changes.subList(0, before)));
            applied.put(before, last);
        }
        return last.getCurrent();
    }

    private static JavaSourceSet apply(JavaSourceSet sourceSet, List<Change> changes) {
        Set<String> names = new HashSet<>();
        for (Change change : changes) {
            names.addAll(change.getRenamed().keySet());
            names.addAll(change.getRenamed().values());
            names.addAll(change.getAdded());
        }
        List<JavaType.FullyQualified> classpath = sourceSet.getClasspath();
        Map<String, List<Integer>> listed = new HashMap<>();
        int index = 0;
        for (JavaType.FullyQualified type : classpath) {
            String name = type.getFullyQualifiedName();
            if (names.contains(name)) {
                listed.computeIfAbsent(name, n -> new ArrayList<>(1)).add(index);
            }
            index++;
        }

        Set<String> current = new LinkedHashSet<>(listed.keySet());
        Set<String> fromDependencies = null;
        for (Change change : changes) {
            List<String> renamed = new ArrayList<>();
            for (String oldName : change.getRenamed().keySet()) {
                // A source set that doesn't list the type can't see it, or lists none of its own
                if (current.contains(oldName)) {
                    renamed.add(oldName);
                }
            }
            if (!renamed.isEmpty() && fromDependencies == null) {
                fromDependencies = namesFromDependencies(sourceSet, listed.keySet());
            }
            for (String oldName : renamed) {
                // A dependency may have a type of the name too, which no recipe renames
                if (!fromDependencies.contains(oldName)) {
                    current.remove(oldName);
                }
            }
            for (String oldName : renamed) {
                current.add(change.getRenamed().get(oldName));
            }
            current.addAll(change.getAdded());
        }

        BitSet removed = new BitSet();
        listed.forEach((name, indices) -> {
            if (!current.contains(name)) {
                indices.forEach(removed::set);
            }
        });
        List<JavaType.FullyQualified> added = new ArrayList<>();
        for (String name : current) {
            if (!listed.containsKey(name)) {
                added.add(JavaType.ShallowClass.build(name));
            }
        }
        return removed.isEmpty() && added.isEmpty() ? sourceSet :
                sourceSet.withClasspath(new ChangedClasspath(classpath, removed, added));
    }

    private static Set<String> namesFromDependencies(JavaSourceSet sourceSet, Set<String> names) {
        Set<String> fromDependencies = new HashSet<>();
        for (List<JavaType.FullyQualified> types : sourceSet.getGavToTypes().values()) {
            for (JavaType.FullyQualified type : types) {
                if (names.contains(type.getFullyQualifiedName())) {
                    fromDependencies.add(type.getFullyQualifiedName());
                }
            }
        }
        return fromDependencies;
    }

    /**
     * A view, since a classpath can have tens of thousands of types that it resolves when read.
     */
    private static class ChangedClasspath extends AbstractList<JavaType.FullyQualified> implements RandomAccess {
        private final List<JavaType.FullyQualified> before;
        private final int[] removed;
        private final List<JavaType.FullyQualified> added;

        ChangedClasspath(List<JavaType.FullyQualified> before, BitSet removed, List<JavaType.FullyQualified> added) {
            this.before = before;
            this.removed = removed.stream().toArray();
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
