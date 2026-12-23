/*
 * Copyright 2026 the original author or authors.
 *
 * Moderne Proprietary. Only for use by Moderne customers under the terms of a commercial contract.
 */
package org.openrewrite.python.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Tree;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.toml.TomlIsoVisitor;
import org.openrewrite.toml.tree.Space;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.toml.tree.TomlRightPadded;
import org.openrewrite.toml.tree.TomlType;
import org.openrewrite.trait.SimpleTraitMatcher;

import java.util.*;

import static org.openrewrite.internal.ListUtils.concat;
import static org.openrewrite.internal.ListUtils.map;

/**
 * Trait implementation for Pipfile dependency files.
 * Pipfile uses key-value tables: {@code [packages]} for production and
 * {@code [dev-packages]} for development dependencies.
 */
@Value
public class PipfileFile implements PythonDependencyFile {

    Cursor cursor;
    PythonResolutionResult marker;

    @Override
    public PipfileFile withUpgradedVersions(Map<String, String> upgrades, @Nullable String scope, @Nullable String groupName) {
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document result = (Toml.Document) new PythonDependency.Matcher().scope(tableScope(scope))
                .<Map<String, String>>asVisitor((dependency, u) -> {
                    String version = PythonDependencyFile.getByNormalizedName(u, dependency.getDeclaredName());
                    return version == null ? dependency.getTree() : dependency.upgradeDeclaredVersion(version).getTree();
                }).visitNonNull(doc, upgrades, cursor.getParentOrThrow());
        if (result != doc) {
            PythonResolutionResult updatedMarker = PythonDependencyFile.updateResolvedVersions(marker, upgrades);
            result = result.withMarkers(result.getMarkers().setByType(updatedMarker));
            return new PipfileFile(new Cursor(cursor.getParentOrThrow(), result), updatedMarker);
        }
        return this;
    }

    @Override
    public PipfileFile withAddedDependencies(Map<String, String> additions, @Nullable String scope, @Nullable String groupName) {
        String tableName = resolveTableName(scope);
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document original = doc;
        for (Map.Entry<String, String> entry : additions.entrySet()) {
            String normalizedName = PythonResolutionResult.normalizeName(entry.getKey());
            if (!hasDependencyInTable(doc, tableName, normalizedName)) {
                doc = addToTable(doc, tableName, entry.getKey(), entry.getValue());
            }
        }
        if (doc != original) {
            PythonResolutionResult updatedMarker = PythonDependencyFile.updateResolvedVersions(marker, additions);
            doc = doc.withMarkers(doc.getMarkers().setByType(updatedMarker));
            return new PipfileFile(new Cursor(cursor.getParentOrThrow(), doc), updatedMarker);
        }
        return this;
    }

    @Override
    public PipfileFile withRemovedDependencies(Set<String> packageNames, @Nullable String scope, @Nullable String groupName) {
        Set<String> normalizedNames = new HashSet<>();
        for (String name : packageNames) {
            normalizedNames.add(PythonResolutionResult.normalizeName(name));
        }
        Toml.Document doc = (Toml.Document) getTree();
        PythonDependency.Matcher declaration = new PythonDependency.Matcher().scope(tableScope(scope));
        Toml.Document result = (Toml.Document) new TomlIsoVisitor<Set<String>>() {
            @Override
            public Toml.Table visitTable(Toml.Table table, Set<String> names) {
                Toml.Table t = super.visitTable(table, names);
                return t.withValues(map(t.getValues(), value -> declaration.get(value, getCursor())
                        .filter(d -> names.contains(PythonResolutionResult.normalizeName(d.getDeclaredName())))
                        .isPresent() ? null : value));
            }
        }.visitNonNull(doc, normalizedNames, cursor.getParentOrThrow());
        if (result != doc) {
            return new PipfileFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    @Override
    public PipfileFile withChangedDependency(String oldPackageName, String newPackageName, @Nullable String newVersion, @Nullable String scope, @Nullable String groupName) {
        if (newVersion != null && PyProjectHelper.normalizeVersionConstraint(newVersion) == null) {
            return this;
        }
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document result = (Toml.Document) new PythonDependency.Matcher().scope(tableScope(scope)).packageName(oldPackageName)
                .<Integer>asVisitor(dependency -> {
                    PythonDependency changed = dependency.withDeclaredName(newPackageName);
                    return (newVersion == null ? changed : changed.withDeclaredVersion(newVersion)).getTree();
                }).visitNonNull(doc, 0, cursor.getParentOrThrow());
        if (result != doc) {
            return new PipfileFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    @Override
    public PipfileFile withPinnedTransitiveDependencies(Map<String, String> pins, @Nullable String scope, @Nullable String groupName) {
        // Pipfile has no constraint mechanism — add to target scope or default to [packages]
        return withAddedDependencies(pins, scope != null ? scope : "packages", null);
    }

    @Override
    public PipfileFile withDependencySearchMarkers(Map<String, String> packageMessages, @Nullable String scope, @Nullable String groupName, ExecutionContext ctx) {
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document result = (Toml.Document) new PythonDependency.Matcher().scope(tableScope(scope))
                .<Map<String, String>>asVisitor((dependency, msgs) -> {
                    String message = PythonDependencyFile.getByNormalizedName(msgs, dependency.getDeclaredName());
                    return message == null ? dependency.getTree() : SearchResult.found(dependency.getTree(), message);
                }).visitNonNull(doc, packageMessages, cursor.getParentOrThrow());
        if (result != doc) {
            return new PipfileFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    // region Helpers

    /**
     * Resolve the target table name from the scope parameter.
     * {@code null} defaults to "packages".
     */
    private static String resolveTableName(@Nullable String scope) {
        if (scope == null || scope.isEmpty() || "packages".equals(scope)) {
            return "packages";
        }
        return scope;
    }

    /**
     * The scope to match, where null matches both "packages" and "dev-packages".
     */
    private static @Nullable String tableScope(@Nullable String scope) {
        return scope == null ? null : resolveTableName(scope);
    }

    private static boolean hasDependencyInTable(Toml.Document doc, String tableName, String normalizedName) {
        for (Toml value : doc.getValues()) {
            if (value instanceof Toml.Table) {
                Toml.Table table = (Toml.Table) value;
                if (table.getName() != null && tableName.equals(table.getName().getName())) {
                    for (Toml entry : table.getValues()) {
                        if (entry instanceof Toml.KeyValue) {
                            String keyName = PyProjectHelper.extractKeyName((Toml.KeyValue) entry);
                            if (keyName != null &&
                                    PythonResolutionResult.normalizeName(keyName).equals(normalizedName)) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    /**
     * The constraint as a Pipfile writes it, where {@code *} says there is none.
     */
    static @Nullable String constraint(String version) {
        return "*".equals(version.trim()) ? "*" : PyProjectHelper.normalizeVersionConstraint(version);
    }

    private static Toml.Document addToTable(Toml.Document doc, String tableName, String packageName, String version) {
        String normalizedVersion = constraint(version);
        if (normalizedVersion == null) {
            return doc;
        }
        return (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Table visitTable(Toml.Table table, Integer p) {
                Toml.Table t = super.visitTable(table, p);
                if (t.getName() == null || !tableName.equals(t.getName().getName())) {
                    return t;
                }

                Toml.Identifier key = new Toml.Identifier(
                        Tree.randomId(), Space.EMPTY, Markers.EMPTY, packageName, packageName);
                Toml.Literal value = new Toml.Literal(
                        Tree.randomId(), Space.SINGLE_SPACE, Markers.EMPTY,
                        TomlType.Primitive.String, "\"" + normalizedVersion + "\"", normalizedVersion);
                Toml.KeyValue newKv = new Toml.KeyValue(
                        Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        new TomlRightPadded<>(key, Space.SINGLE_SPACE, Markers.EMPTY),
                        value);

                List<Toml> values = t.getValues();
                Space entryPrefix = !values.isEmpty()
                        ? values.get(values.size() - 1).getPrefix()
                        : Space.format("\n");
                newKv = newKv.withPrefix(entryPrefix);

                return t.withValues(concat(values, newKv));
            }
        }.visitNonNull(doc, 0);
    }

    // endregion

    public static class Matcher extends SimpleTraitMatcher<PipfileFile> {
        @Override
        protected @Nullable PipfileFile test(Cursor cursor) {
            Object value = cursor.getValue();
            if (value instanceof Toml.Document) {
                Toml.Document doc = (Toml.Document) value;
                if (doc.getSourcePath().endsWith("Pipfile")) {
                    PythonResolutionResult marker = doc.getMarkers()
                            .findFirst(PythonResolutionResult.class).orElse(null);
                    if (marker != null) {
                        return new PipfileFile(cursor, marker);
                    }
                }
            }
            return null;
        }
    }
}
