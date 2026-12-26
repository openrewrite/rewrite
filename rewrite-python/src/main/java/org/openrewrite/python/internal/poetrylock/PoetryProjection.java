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
package org.openrewrite.python.internal.poetrylock;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.ManifestValue;
import org.openrewrite.python.internal.PyprojectData;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.toml.tree.Toml;

import java.util.*;
import java.util.function.Predicate;

import static org.openrewrite.python.internal.ManifestValue.*;

/**
 * The parts of a pyproject.toml that Poetry hashes into {@code content-hash}, which are also almost all the lock
 * engine reads. A section is null when the manifest does not have it.
 */
@Value
public class PoetryProjection {
    private static final List<String> DYNAMIC_DEPENDENCIES = Arrays.asList("dependencies", "optional-dependencies");

    // [project]
    @Nullable
    String requiresPython;

    @Nullable
    List<ManifestValue> dependencies;

    @Nullable
    Map<String, List<ManifestValue>> optionalDependencies;

    /**
     * Whether {@code [project]} leaves its dependencies or its extras to {@code [tool.poetry]}. The hash leaves this out.
     */
    boolean dynamicDependencies;

    // [dependency-groups], PEP 735: requirements and include-group tables
    Map<String, List<ManifestValue>> dependencyGroups;

    // [tool.poetry]
    @Nullable
    Map<String, ManifestValue> poetryDependencies;

    @Nullable
    List<ManifestValue> sources;

    @Nullable
    Map<String, List<ManifestValue>> extras;

    @Nullable
    Map<String, ManifestValue> devDependencies;

    @Nullable
    Map<String, Group> groups;

    /**
     * A {@code [tool.poetry.group.<name>]} table: its dependencies, and its other keys such as {@code optional}.
     */
    @Value
    public static class Group {
        @Nullable
        Map<String, ManifestValue> dependencies;

        Map<String, ManifestValue> settings;

        Map<String, Object> toJava() {
            Map<String, Object> group = new LinkedHashMap<>(ManifestValue.toJava(settings));
            if (dependencies != null) {
                group.put("dependencies", ManifestValue.toJava(dependencies));
            }
            return group;
        }
    }

    /**
     * @throws IllegalArgumentException when a section Poetry reads has the wrong shape
     */
    public static PoetryProjection of(Toml.Document pyproject) {
        return of(PyprojectData.toNestedMap(pyproject));
    }

    /**
     * @param root the pyproject as {@link PyprojectData#toNestedMap} reads it
     * @throws IllegalArgumentException when a section Poetry reads has the wrong shape
     */
    private static PoetryProjection of(Map<String, Object> root) {
        Map<String, ManifestValue> project = root.containsKey("project") ? table(root.get("project"), "project") : Collections.emptyMap();
        Map<String, ManifestValue> tool = root.containsKey("tool") ? table(root.get("tool"), "tool") : Collections.emptyMap();
        Map<String, ManifestValue> poetry = tool.containsKey("poetry") ?
                table(tool.get("poetry").toJava(), "tool.poetry") : Collections.emptyMap();

        Map<String, Group> groups = null;
        if (present(poetry, "group")) {
            groups = new LinkedHashMap<>();
            for (Map.Entry<String, ManifestValue> group : table(poetry.get("group").toJava(), "tool.poetry.group").entrySet()) {
                String where = "tool.poetry.group." + group.getKey();
                Map<String, ManifestValue> settings = new LinkedHashMap<>(table(group.getValue().toJava(), where));
                ManifestValue deps = settings.remove("dependencies");
                groups.put(group.getKey(), new Group(
                        deps == null ? null : table(deps.toJava(), where + ".dependencies"),
                        Collections.unmodifiableMap(settings)));
            }
        }

        return new PoetryProjection(
                present(project, "requires-python") ? string(project.get("requires-python").toJava(), "project.requires-python") : null,
                present(project, "dependencies") ? array(project.get("dependencies").toJava(), "project.dependencies") : null,
                present(project, "optional-dependencies") ?
                        tableOfArrays(project.get("optional-dependencies").toJava(), "project.optional-dependencies") : null,
                present(project, "dynamic") && project.get("dynamic").toJava() instanceof List &&
                        !Collections.disjoint((List<?>) project.get("dynamic").toJava(), DYNAMIC_DEPENDENCIES),
                root.containsKey("dependency-groups") ?
                        tableOfArrays(root.get("dependency-groups"), "dependency-groups") : Collections.emptyMap(),
                present(poetry, "dependencies") ? table(poetry.get("dependencies").toJava(), "tool.poetry.dependencies") : null,
                present(poetry, "source") ? array(poetry.get("source").toJava(), "tool.poetry.source") : null,
                present(poetry, "extras") ? tableOfArrays(poetry.get("extras").toJava(), "tool.poetry.extras") : null,
                present(poetry, "dev-dependencies") ?
                        table(poetry.get("dev-dependencies").toJava(), "tool.poetry.dev-dependencies") : null,
                groups == null ? null : Collections.unmodifiableMap(groups));
    }

    /**
     * The entries of {@code [tool.poetry.dependencies]} that Poetry locks. Beside {@code [project]} dependencies, one
     * says more about a package that those declare, and any other is ignored.
     */
    public Map<String, ManifestValue> lockedPoetryDependencies() {
        if (poetryDependencies == null) {
            return Collections.emptyMap();
        }
        Set<String> declared = new HashSet<>();
        if (dependencies != null) {
            addNames(dependencies, declared);
        }
        if (optionalDependencies != null) {
            optionalDependencies.values().forEach(extra -> addNames(extra, declared));
        }
        if (dynamicDependencies || declared.isEmpty()) {
            return poetryDependencies;
        }
        Map<String, ManifestValue> locked = new LinkedHashMap<>(poetryDependencies);
        locked.keySet().removeIf(name -> !declared.contains(Pep508Requirement.canonicalize(name)));
        return locked;
    }

    /**
     * This without the entries of Poetry's tables that {@code left} picks. One that says more about a package of
     * {@code [project]} stays.
     */
    PoetryProjection withoutEntries(Predicate<ManifestValue> left) {
        Map<String, Group> keptGroups = null;
        if (groups != null) {
            keptGroups = new LinkedHashMap<>();
            for (Map.Entry<String, Group> group : groups.entrySet()) {
                keptGroups.put(group.getKey(), new Group(without(group.getValue().getDependencies(), left), group.getValue().getSettings()));
            }
        }
        return new PoetryProjection(requiresPython, dependencies, optionalDependencies, dynamicDependencies, dependencyGroups,
                lockedPoetryDependencies() == poetryDependencies ? without(poetryDependencies, left) : poetryDependencies,
                sources, extras, without(devDependencies, left), keptGroups);
    }

    private static @Nullable Map<String, ManifestValue> without(@Nullable Map<String, ManifestValue> table, Predicate<ManifestValue> left) {
        if (table == null) {
            return null;
        }
        Map<String, ManifestValue> kept = new LinkedHashMap<>(table);
        kept.values().removeIf(left);
        return kept;
    }

    private static void addNames(List<ManifestValue> requirements, Set<String> names) {
        for (ManifestValue requirement : requirements) {
            Pep508Requirement parsed = requirement.asString() == null ? null : Pep508Requirement.parse(requirement.asString());
            if (parsed != null) {
                names.add(parsed.getCanonicalName());
            }
        }
    }

    /**
     * What Poetry before 2.0 reads, which is {@code [tool.poetry]} alone.
     */
    PoetryProjection poetryTablesOnly() {
        return new PoetryProjection(null, null, null, false, Collections.emptyMap(),
                poetryDependencies, sources, extras, devDependencies, groups);
    }

    private static boolean present(Map<String, ManifestValue> table, String key) {
        ManifestValue value = table.get(key);
        return value != null && value.toJava() != null;
    }

    /**
     * The object {@code content-hash} is the SHA-256 of, as {@code poetry.core}'s {@code relevant_content} builds it.
     * In a manifest with no {@code [project]} or {@code [dependency-groups]} content, the legacy keys it lacks are
     * hashed as null.
     *
     * @param withDependencyGroups false for what Poetry before 2.3 hashes, which leaves {@code [dependency-groups]} out
     */
    Object hashInput(boolean withDependencyGroups) {
        Map<String, Object> project = new LinkedHashMap<>();
        if (requiresPython != null) {
            project.put("requires-python", requiresPython);
        }
        if (dependencies != null) {
            project.put("dependencies", ManifestValue.toJava(dependencies));
        }
        if (optionalDependencies != null) {
            project.put("optional-dependencies", arraysToJava(optionalDependencies));
        }
        Map<String, Object> groupContent = withDependencyGroups ? arraysToJava(dependencyGroups) : Collections.emptyMap();
        boolean legacy = project.isEmpty() && groupContent.isEmpty();

        Map<String, Object> poetry = new LinkedHashMap<>();
        putOrNull(poetry, "dependencies", ManifestValue.toJava(poetryDependencies), legacy);
        putOrNull(poetry, "source", ManifestValue.toJava(sources), legacy);
        putOrNull(poetry, "extras", arraysToJava(extras), legacy);
        putOrNull(poetry, "dev-dependencies", ManifestValue.toJava(devDependencies), legacy);
        if (groups != null) {
            Map<String, Object> group = new LinkedHashMap<>();
            for (Map.Entry<String, Group> e : groups.entrySet()) {
                group.put(e.getKey(), e.getValue().toJava());
            }
            poetry.put("group", group);
        }

        if (legacy) {
            return poetry;
        }
        Map<String, Object> combined = new LinkedHashMap<>();
        if (!project.isEmpty()) {
            combined.put("project", project);
        }
        if (!groupContent.isEmpty()) {
            combined.put("dependency-groups", groupContent);
        }
        combined.put("tool", Collections.singletonMap("poetry", poetry));
        return combined;
    }

    private static void putOrNull(Map<String, Object> poetry, String key, @Nullable Object value, boolean legacy) {
        if (value != null || legacy) {
            poetry.put(key, value);
        }
    }
}
