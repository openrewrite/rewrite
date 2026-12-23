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
import org.openrewrite.python.internal.PyprojectData;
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
            if (!hasDependencyInTable(doc, tableName, normalizedName) && !isDeclaredWithSubkeys(doc, tableName, entry.getKey())) {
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
    public boolean lists(String packageName) {
        return TomlRequirements.list((Toml.Document) getTree(), packageName);
    }

    @Override
    public PipfileFile withRequirementEdit(RequirementEdit edit) {
        Toml.Document doc = (Toml.Document) getTree();
        PythonDependency.Matcher declaration = new PythonDependency.Matcher().packageName(edit.getPackageName());
        PythonDependency.Matcher newDeclaration = new PythonDependency.Matcher().packageName(edit.getNewPackageName());
        Toml.Document unique = !edit.isRemoval() && !edit.isReplacement() ? doc : (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Table visitTable(Toml.Table table, Integer p) {
                // a table can't hold the new name twice
                boolean drops = edit.isRemoval() ||
                                table.getValues().stream().anyMatch(value -> newDeclaration.get(value, getCursor()).isPresent());
                return !drops ? table : table.withValues(map(table.getValues(), value ->
                        declaration.get(value, getCursor()).isPresent() ? null : value));
            }
        }.visitNonNull(doc, 0, cursor.getParentOrThrow());
        Toml.Document result = edit.isRemoval() ? unique :
                TomlRequirements.inTables(unique, edit, "markers", "python_version < '" + edit.getBelowPython() + "'");
        return result == doc ? this : new PipfileFile(new Cursor(cursor.getParentOrThrow(), result), marker);
    }

    @Override
    public PipfileFile withChangedDependency(String oldPackageName, String newPackageName, @Nullable String newVersion, @Nullable String scope, @Nullable String groupName) {
        if (newVersion != null && PyProjectHelper.normalizeVersionConstraint(newVersion) == null ||
            whyNotDeclared(newPackageName, oldPackageName, scope) != null) {
            return this;
        }
        Toml.Document doc = (Toml.Document) getTree();
        PythonDependency.Matcher oldDeclaration = new PythonDependency.Matcher().scope(tableScope(scope)).packageName(oldPackageName);
        PythonDependency.Matcher newDeclaration = new PythonDependency.Matcher().scope(tableScope(scope)).packageName(newPackageName);
        Toml.Document merged = (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Table visitTable(Toml.Table table, Integer p) {
                Toml.Table t = super.visitTable(table, p);
                // a table can't hold the new name twice
                return !isDeclaredBeside(t, getCursor(), oldDeclaration, newDeclaration) ? t : t.withValues(map(t.getValues(), value -> {
                    PythonDependency existing = newDeclaration.get(value, getCursor()).orElse(null);
                    return existing != null ? existing.raisedTo(newVersion).getTree() :
                            oldDeclaration.get(value, getCursor()).isPresent() ? null : value;
                }));
            }
        }.visitNonNull(doc, 0, cursor.getParentOrThrow());
        Toml.Document result = (Toml.Document) oldDeclaration
                .<Integer>asVisitor(dependency -> {
                    PythonDependency changed = dependency.withDeclaredName(newPackageName);
                    return (newVersion == null ? changed : changed.withDeclaredVersion(newVersion)).getTree();
                }).visitNonNull(merged, 0, cursor.getParentOrThrow());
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

    private static boolean isDeclaredBeside(Toml.Table table, Cursor cursor, PythonDependency.Matcher oldDeclaration,
                                            PythonDependency.Matcher newDeclaration) {
        boolean both = false;
        for (Toml value : table.getValues()) {
            both |= newDeclaration.get(value, cursor).isPresent();
        }
        return both && table.getValues().stream().anyMatch(value ->
                oldDeclaration.get(value, cursor).isPresent() && !newDeclaration.get(value, cursor).isPresent());
    }

    @Override
    public @Nullable String whyNotDeclared(String packageName, @Nullable String insteadOf, @Nullable String scope) {
        Toml.Document doc = (Toml.Document) getTree();
        PythonDependency.Matcher declaration = new PythonDependency.Matcher();
        for (Toml value : doc.getValues()) {
            if (!(value instanceof Toml.Table) || ((Toml.Table) value).getName() == null) {
                continue;
            }
            Toml.Table table = (Toml.Table) value;
            String name = table.getName().getName();
            if (insteadOf == null || scope != null ? !name.equals(resolveTableName(scope)) :
                    !"packages".equals(name) && !"dev-packages".equals(name)) {
                continue;
            }
            PythonDependency existing = null;
            PythonDependency replaced = null;
            for (Toml entry : table.getValues()) {
                PythonDependency dependency = declaration.scope(name).get(entry, new Cursor(cursor, table)).orElse(null);
                if (dependency != null && dependency.matches(packageName)) {
                    existing = dependency;
                } else if (dependency != null && insteadOf != null && dependency.matches(insteadOf)) {
                    replaced = dependency;
                }
            }
            if ((insteadOf == null || replaced != null) && isDeclaredWithSubkeys(doc, name, packageName)) {
                return "it declares " + packageName + " with dotted keys or a table of its own, which is not edited";
            }
            if (existing != null && replaced != null && !existing.covers(replaced)) {
                return "it already declares " + packageName + ", for fewer environments or extras than " + insteadOf +
                       ", and [" + name + "] can't hold it twice";
            }
        }
        return null;
    }

    /**
     * Whether {@code [packages.httpx]} or {@code httpx.version} under {@code [packages]} declares the package.
     */
    private static boolean isDeclaredWithSubkeys(Toml.Document doc, String tableName, String packageName) {
        String normalizedName = PythonResolutionResult.normalizeName(packageName);
        for (Toml value : doc.getValues()) {
            if (!(value instanceof Toml.Table) || ((Toml.Table) value).getName() == null) {
                continue;
            }
            Toml.Table table = (Toml.Table) value;
            List<String> header = PyprojectData.splitKey(table.getName().getSource());
            if (header.size() > 1 && tableName.equals(header.get(0)) &&
                PythonResolutionResult.normalizeName(header.get(1)).equals(normalizedName)) {
                return true;
            }
            for (Toml entry : tableName.equals(table.getName().getName()) ? table.getValues() : Collections.<Toml>emptyList()) {
                if (entry instanceof Toml.KeyValue && ((Toml.KeyValue) entry).getKey() instanceof Toml.Identifier) {
                    List<String> key = PyprojectData.splitKey(((Toml.Identifier) ((Toml.KeyValue) entry).getKey()).getSource());
                    if (key.size() > 1 && PythonResolutionResult.normalizeName(key.get(0)).equals(normalizedName)) {
                        return true;
                    }
                }
            }
        }
        return false;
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

    /**
     * A declared version as Pipenv reads it, where one without an operator is exact.
     */
    static String withOperator(String declared) {
        String trimmed = declared.trim();
        return !trimmed.isEmpty() && Character.isDigit(trimmed.charAt(0)) ? "==" + trimmed : declared;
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
        private boolean unresolved;

        /**
         * Match a file that the parser left without a marker too. The trait's marker then has what the file declares.
         */
        public Matcher unresolved() {
            unresolved = true;
            return this;
        }

        @Override
        protected @Nullable PipfileFile test(Cursor cursor) {
            Object value = cursor.getValue();
            if (value instanceof Toml.Document) {
                Toml.Document doc = (Toml.Document) value;
                if (doc.getSourcePath().endsWith("Pipfile")) {
                    PythonResolutionResult marker = doc.getMarkers()
                            .findFirst(PythonResolutionResult.class)
                            .orElseGet(() -> unresolved ? PyProjectHelper.createMarker(doc) : null);
                    if (marker != null) {
                        return new PipfileFile(cursor, marker);
                    }
                }
            }
            return null;
        }
    }
}
