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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.python.internal.pdmlock.PdmProjection;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.python.internal.poetrylock.PoetryProjection;

import java.util.*;

/**
 * A manifest's direct declarations, each by the group Poetry or PDM records it under, and what each declaration says
 * besides its version (extras, marker, URL, or Poetry's other table keys). Poetry and PDM record every locked package's
 * groups, and the markers it carries per group, from the groups whose declarations reach it, so an edit that changes
 * a declaration's shape or which groups reach a package changes entries the version-only engines do not compute.
 */
public final class GroupedDeclarations {

    /**
     * Canonical name to the scopes declaring it, each with that declaration's shape. A scope is the group, followed by
     * {@code [extra]} for an optional dependency, so a name declared both as a dependency and in an extra is two scopes.
     */
    private final Map<String, Map<String, String>> shapes = new TreeMap<>();

    private final List<Declaration> declarations = new ArrayList<>();

    private GroupedDeclarations() {
    }

    /**
     * Poetry's groups: {@code [project]} dependencies, optional dependencies and {@code [tool.poetry.dependencies]}
     * are {@code main}, each {@code [tool.poetry.group.<name>]} and PEP 735 group its own.
     */
    public static GroupedDeclarations poetry(PoetryProjection pyproject) {
        GroupedDeclarations d = new GroupedDeclarations();
        d.addPep508("main", pyproject.getDependencies());
        if (pyproject.getOptionalDependencies() != null) {
            for (Map.Entry<String, List<ManifestValue>> extra : pyproject.getOptionalDependencies().entrySet()) {
                d.addPep508("main[" + extra.getKey() + "]", extra.getValue());
            }
        }
        for (Map.Entry<String, List<ManifestValue>> group : pyproject.getDependencyGroups().entrySet()) {
            d.addPep508(group.getKey(), group.getValue());
        }
        d.addPoetry("main", pyproject.getPoetryDependencies());
        if (pyproject.getGroups() != null) {
            for (Map.Entry<String, PoetryProjection.Group> group : pyproject.getGroups().entrySet()) {
                d.addPoetry(group.getKey(), group.getValue().getDependencies());
            }
        }
        return d;
    }

    /**
     * PDM's groups: {@code [project]} dependencies are {@code default}, each optional dependency, PEP 735 group and
     * {@code [tool.pdm.dev-dependencies]} group its own.
     */
    public static GroupedDeclarations pdm(PdmProjection pyproject) {
        GroupedDeclarations d = new GroupedDeclarations();
        d.addPep508("default", pyproject.getDependencies());
        if (pyproject.getOptionalDependencies() != null) {
            for (Map.Entry<String, List<ManifestValue>> extra : pyproject.getOptionalDependencies().entrySet()) {
                d.addPep508(Pep508Requirement.canonicalize(extra.getKey()), extra.getValue());
            }
        }
        for (Map.Entry<String, List<ManifestValue>> group : pyproject.getDependencyGroups().entrySet()) {
            d.addPep508(Pep508Requirement.canonicalize(group.getKey()), group.getValue());
        }
        for (Map.Entry<String, List<ManifestValue>> group : pyproject.getDevDependencies().entrySet()) {
            d.addPep508(Pep508Requirement.canonicalize(group.getKey()), group.getValue());
        }
        return d;
    }

    /**
     * The first name declared in a scope both manifests share whose declaration there changed more than its version,
     * or null when every such change is to a version alone.
     */
    public @Nullable String firstReshaped(GroupedDeclarations edited) {
        for (Map.Entry<String, Map<String, String>> before : shapes.entrySet()) {
            Map<String, String> after = edited.shapes.get(before.getKey());
            if (after == null) {
                continue;
            }
            for (Map.Entry<String, String> scope : before.getValue().entrySet()) {
                String shape = after.get(scope.getKey());
                if (shape != null && !shape.equals(scope.getValue())) {
                    return before.getKey();
                }
            }
        }
        return null;
    }

    List<Declaration> getDeclarations() {
        return declarations;
    }

    /**
     * One declaration of a package in a group.
     */
    @Value
    static class Declaration {
        String name;
        Set<String> extras;
        String group;

        /**
         * The conditions it applies under: its marker, and the extra that brings it in. One that is no marker stands for
         * itself.
         */
        List<String> conditions;

        boolean optional;
    }

    private void addPep508(String scope, @Nullable List<ManifestValue> list) {
        if (list == null) {
            return;
        }
        for (ManifestValue item : list) {
            if (item.asString() != null) {
                Pep508Requirement req = Pep508Requirement.parse(item.asString());
                if (req != null) {
                    String shape = new TreeSet<>(req.getExtras()) + "|" + (req.getUrl() == null ? "" : req.getUrl()) +
                                   "|" + (req.getMarker() == null ? "" : req.getMarker().toString());
                    put(req.getCanonicalName(), scope, shape);
                    boolean optional = scope.contains("[");
                    List<String> conditions = new ArrayList<>(2);
                    if (req.getMarker() != null) {
                        conditions.add(req.getMarker().toString());
                    }
                    if (optional) {
                        conditions.add("extra == \"" + scope.substring(scope.indexOf('[') + 1, scope.length() - 1) + "\"");
                    }
                    Set<String> extras = new TreeSet<>();
                    for (String extra : req.getExtras()) {
                        extras.add(Pep508Requirement.canonicalize(extra));
                    }
                    declarations.add(new Declaration(req.getCanonicalName(), extras, group(scope), conditions, optional));
                }
            }
        }
    }

    private static String group(String scope) {
        return Pep508Requirement.canonicalize(scope.contains("[") ? scope.substring(0, scope.indexOf('[')) : scope);
    }

    @SuppressWarnings("unchecked")
    private void addPoetry(String scope, @Nullable Map<String, ManifestValue> table) {
        if (table == null) {
            return;
        }
        for (Map.Entry<String, ManifestValue> e : table.entrySet()) {
            if ("python".equals(e.getKey())) {
                continue;
            }
            Object value = e.getValue().toJava();
            String shape;
            if (value instanceof String) {
                shape = "";
            } else if (value instanceof Map) {
                Map<String, Object> rest = new TreeMap<>((Map<String, Object>) value);
                rest.remove("version");
                shape = rest.toString();
            } else {
                // a multiple-constraints list: any change to it is more than a version
                shape = String.valueOf(value);
            }
            String name = Pep508Requirement.canonicalize(e.getKey());
            put(name, scope, shape);
            declarations.add(poetryDeclaration(name, scope, value));
        }
    }

    private static Declaration poetryDeclaration(String name, String group, Object value) {
        Set<String> extras = new TreeSet<>();
        List<String> conditions = new ArrayList<>(1);
        boolean optional = false;
        if (value instanceof Map) {
            Map<?, ?> table = (Map<?, ?>) value;
            if (table.get("extras") instanceof List) {
                for (Object extra : (List<?>) table.get("extras")) {
                    extras.add(Pep508Requirement.canonicalize(String.valueOf(extra)));
                }
            }
            optional = Boolean.TRUE.equals(table.get("optional"));
            // poetry turns python and platform into markers, and optional into those of the extras that list it
            if (table.containsKey("python") || table.containsKey("platform") || table.containsKey("markers") || optional) {
                conditions.add(name + " " + table);
            }
        } else if (!(value instanceof String)) {
            conditions.add(name + " " + value);
        }
        return new Declaration(name, extras, group(group), conditions, optional);
    }

    private void put(String name, String scope, String shape) {
        // a name declared twice in one scope (under different markers) is one shape of both
        shapes.computeIfAbsent(name, n -> new TreeMap<>()).merge(scope, shape, (a, b) -> a + "\n" + b);
    }
}
