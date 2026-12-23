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
import org.openrewrite.internal.ListUtils;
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
import java.util.function.Predicate;
import java.util.stream.Stream;

import static java.util.Collections.singleton;
import static java.util.Collections.singletonMap;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.internal.ListUtils.concat;
import static org.openrewrite.python.trait.PythonDependency.POETRY_DEPENDENCIES;

@Value
public class PyProjectFile implements PythonDependencyFile {

    Cursor cursor;
    PythonResolutionResult marker;

    @Override
    public boolean declares(String packageName, @Nullable String scope, @Nullable String groupName) {
        return PythonDependencyFile.super.declares(packageName, scope, groupName) ||
               poetryDeclarations(packageName, scope, groupName).findFirst().isPresent();
    }

    /**
     * The marker leaves Poetry's own tables out, so these come from the document.
     */
    private Stream<PythonDependency> poetryDeclarations(String packageName, @Nullable String scope, @Nullable String groupName) {
        return new PythonDependency.Matcher().packageName(packageName).scope(scope).groupName(groupName)
                .lower(cursor).filter(PythonDependency::isPoetry);
    }

    @Override
    public @Nullable String whyNotEdited(String packageName, @Nullable String scope, @Nullable String groupName) {
        return !new PoetryTables((Toml.Document) getTree()).declare(packageName, scope, groupName) ||
               poetryDeclarations(packageName, scope, groupName).findFirst().isPresent() ? null :
                "it declares " + packageName + " in [tool.poetry] with dotted keys or an inline table, which is not edited";
    }

    @Override
    public String whyNotAdded(@Nullable String scope, @Nullable String groupName) {
        PoetryTables poetry = new PoetryTables((Toml.Document) getTree());
        String table = (scope == null ? POETRY_DEPENDENCIES : scope) + (groupName == null ? "" : "." + groupName + ".dependencies");
        return poetry.takeAdditions(scope) && poetry.hasTable(scope, groupName) ?
                "it writes [" + table + "] with a table for each package, dotted keys or an inline table, which is not added to" :
                PythonDependencyFile.super.whyNotAdded(scope, groupName);
    }

    @Override
    public boolean addsToPoetryTable() {
        return new PoetryTables((Toml.Document) getTree()).holdMainDependencies();
    }

    @Override
    public PyProjectFile withUpgradedVersions(Map<String, String> upgrades, @Nullable String scope, @Nullable String groupName) {
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document result = (Toml.Document) new PythonDependency.Matcher().scope(scope).groupName(groupName)
                .<Map<String, String>>asVisitor((dependency, u) -> {
                    String version = PythonDependencyFile.getByNormalizedName(u, dependency.getDeclaredName());
                    return version == null ? dependency.getTree() : dependency.upgradeDeclaredVersion(version).getTree();
                }).visitNonNull(doc, upgrades, cursor.getParentOrThrow());
        if (result != doc) {
            PythonResolutionResult updatedMarker = PythonDependencyFile.updateResolvedVersions(marker, upgrades);
            result = result.withMarkers(result.getMarkers().setByType(updatedMarker));
            return new PyProjectFile(new Cursor(cursor.getParentOrThrow(), result), updatedMarker);
        }
        return this;
    }

    @Override
    public PyProjectFile withAddedDependencies(Map<String, String> additions, @Nullable String scope, @Nullable String groupName) {
        return withAddedDependencies(additions, scope, groupName, true);
    }

    private PyProjectFile withAddedDependencies(Map<String, String> additions, @Nullable String scope, @Nullable String groupName,
                                                boolean caret) {
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document original = doc;
        for (Map.Entry<String, String> entry : additions.entrySet()) {
            if (!declares(entry.getKey(), scope, groupName)) {
                PoetryTables poetry = new PoetryTables(doc);
                if (poetry.takeAdditions(scope)) {
                    doc = poetry.add(entry.getKey(), PythonDependency.poetryConstraint(entry.getValue()),
                            scope == null ? POETRY_DEPENDENCIES : scope, groupName, caret);
                    continue;
                }
                String constraint = PyProjectHelper.normalizeVersionConstraint(entry.getValue());
                doc = constraint == null ? doc : addDependencyToArray(doc, entry.getKey() + constraint, scope, groupName);
            }
        }
        if (doc != original) {
            PythonResolutionResult updatedMarker = PythonDependencyFile.updateResolvedVersions(marker, additions);
            doc = doc.withMarkers(doc.getMarkers().setByType(updatedMarker));
            return new PyProjectFile(new Cursor(cursor.getParentOrThrow(), doc), updatedMarker);
        }
        return this;
    }

    @Override
    public PyProjectFile withRemovedDependencies(Set<String> packageNames, @Nullable String scope, @Nullable String groupName) {
        Set<String> normalizedNames = new HashSet<>();
        for (String name : packageNames) {
            normalizedNames.add(PythonResolutionResult.normalizeName(name));
        }
        Toml.Document doc = (Toml.Document) getTree();
        PythonDependency.Matcher declaration = new PythonDependency.Matcher().scope(scope).groupName(groupName);
        Toml.Document fromTables = new PoetryTables(doc).remove(declaration,
                dependency -> normalizedNames.contains(PythonResolutionResult.normalizeName(dependency.getDeclaredName())));
        Set<String> leftMain = namesLeavingPoetryMain(packageNames, doc, fromTables);
        Toml.Document result = (Toml.Document) new TomlIsoVisitor<Set<String>>() {
            @Override
            public Toml.Array visitArray(Toml.Array array, Set<String> names) {
                return without(super.visitArray(array, names), element -> declaration.get(element, getCursor())
                        .filter(d -> names.contains(PythonResolutionResult.normalizeName(d.getDeclaredName())))
                        .isPresent() || isExtraOf(leftMain, new Cursor(getCursor(), element)));
            }
        }.visitNonNull(fromTables, normalizedNames, cursor.getParentOrThrow());
        if (result != doc) {
            return new PyProjectFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    /**
     * Those of {@code packageNames} that {@code [tool.poetry.dependencies]} no longer declares. Poetry refuses an extra
     * that lists one.
     */
    private static Set<String> namesLeavingPoetryMain(Set<String> packageNames, Toml.Document before, Toml.Document after) {
        Set<String> names = new HashSet<>();
        for (String name : before == after ? Collections.<String>emptySet() : packageNames) {
            if (new PoetryTables(before).declare(name, POETRY_DEPENDENCIES, null) &&
                !new PoetryTables(after).declare(name, POETRY_DEPENDENCIES, null)) {
                names.add(PythonResolutionResult.normalizeName(name));
            }
        }
        return names;
    }

    private static boolean isExtraOf(Set<String> names, Cursor element) {
        return !names.isEmpty() && PoetryTables.isInExtra(element) &&
               names.contains(PythonResolutionResult.normalizeName((String) ((Toml.Literal) element.getValue()).getValue()));
    }

    private static Toml.Array without(Toml.Array a, Predicate<Toml> removed) {
        List<TomlRightPadded<Toml>> existingPadded = a.getPadding().getValues();
        List<TomlRightPadded<Toml>> newPadded = new ArrayList<>();
        boolean found = false;
        int removedIdx = -1;

        for (int i = 0; i < existingPadded.size(); i++) {
            TomlRightPadded<Toml> padded = existingPadded.get(i);
            if (removed.test(padded.getElement())) {
                if (!found) {
                    removedIdx = i;
                }
                found = true;
                continue;
            }
            newPadded.add(padded);
        }

        if (!found) {
            return a;
        }

        if (removedIdx == 0 && !newPadded.isEmpty()) {
            TomlRightPadded<Toml> first = newPadded.get(0);
            if (!(first.getElement() instanceof Toml.Empty)) {
                Space originalPrefix = existingPadded.get(removedIdx).getElement().getPrefix();
                newPadded.set(0, first.map(el -> el.withPrefix(originalPrefix)));
            }
        }

        return a.getPadding().withValues(newPadded);
    }

    /**
     * Drops each old declaration that one of the new package in the same array covers, and raises that one. Others are
     * left to be renamed, as an array can hold a package once for each marker.
     */
    private static Toml.Array merge(Toml.Array array, Cursor cursor, PythonDependency.Matcher oldDeclaration,
                                    PythonDependency.Matcher newDeclaration, @Nullable String newVersion) {
        Set<Toml> dropped = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Toml> covering = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Toml element : array.getValues()) {
            PythonDependency old = oldDeclaration.get(element, cursor).orElse(null);
            for (Toml other : old == null ? Collections.<Toml>emptyList() : array.getValues()) {
                if (other != element && newDeclaration.get(other, cursor).filter(existing -> existing.covers(old)).isPresent()) {
                    dropped.add(element);
                    covering.add(other);
                }
            }
        }
        if (dropped.isEmpty()) {
            return array;
        }
        Toml.Array raised = array.withValues(ListUtils.map(array.getValues(), element -> covering.contains(element) ?
                newDeclaration.get(element, cursor).map(existing -> existing.raisedTo(newVersion).getTree()).orElse(element) : element));
        return without(raised, dropped::contains);
    }

    @Override
    public PyProjectFile withChangedDependency(String oldPackageName, String newPackageName, @Nullable String newVersion, @Nullable String scope, @Nullable String groupName) {
        PythonDependency.Matcher declaration = new PythonDependency.Matcher().packageName(oldPackageName)
                .scope(scope).groupName(groupName);
        if (newVersion != null && PyProjectHelper.normalizeVersionConstraint(newVersion) == null &&
            declaration.lower(cursor).anyMatch(dependency -> !dependency.isPoetry())) {
            return this;
        }
        if (whyNotMerged(newPackageName, oldPackageName, scope, groupName) != null) {
            return this;
        }
        Toml.Document doc = (Toml.Document) getTree();
        PythonDependency.Matcher newDeclaration = new PythonDependency.Matcher().packageName(newPackageName).scope(scope).groupName(groupName);
        // a table can't hold the new name twice
        List<PythonDependency> replaced = declaredBeside(newPackageName, oldPackageName, scope, groupName);
        Toml.Document unique = replaced.isEmpty() ? doc : (Toml.Document) newDeclaration
                .<Integer>asVisitor(existing -> replaced.stream().anyMatch(existing::isInTableOf) ? existing.raisedTo(newVersion).getTree() : existing.getTree())
                .visitNonNull(new PoetryTables(doc).remove(declaration, old -> !old.isDirectReference() && replaced.stream().anyMatch(old::isInTableOf)),
                        0, cursor.getParentOrThrow());
        boolean sameName = PythonResolutionResult.normalizeName(oldPackageName).equals(PythonResolutionResult.normalizeName(newPackageName));
        Toml.Document merged = sameName ? unique : (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Array visitArray(Toml.Array array, Integer p) {
                return merge(super.visitArray(array, p), getCursor(), declaration, newDeclaration, newVersion);
            }
        }.visitNonNull(unique, 0, cursor.getParentOrThrow());
        Toml.Document result = (Toml.Document) declaration
                .<Integer>asVisitor(dependency -> {
                    if (dependency.isDirectReference()) {
                        return dependency.getTree();
                    }
                    PythonDependency changed = dependency.withDeclaredName(newPackageName);
                    return (newVersion == null ? changed : changed.withDeclaredVersion(newVersion)).getTree();
                }).visitNonNull(merged, 0, cursor.getParentOrThrow());
        Set<String> leftMain = namesLeavingPoetryMain(singleton(oldPackageName), doc, result);
        result = withExtraRenamed(result, leftMain, newPackageName);
        if (result != doc) {
            return new PyProjectFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    private Toml.Document withExtraRenamed(Toml.Document doc, Set<String> leftMain, String newPackageName) {
        return leftMain.isEmpty() ? doc : (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Literal visitLiteral(Toml.Literal literal, Integer p) {
                return isExtraOf(leftMain, getCursor()) ?
                        literal.withSource(PythonDependency.quoteLike(literal.getSource(), newPackageName)).withValue(newPackageName) : literal;
            }
        }.visitNonNull(doc, 0, cursor.getParentOrThrow());
    }

    @Override
    public boolean lists(String packageName) {
        return TomlRequirements.list((Toml.Document) getTree(), packageName);
    }

    @Override
    public PyProjectFile withRequirementEdit(RequirementEdit edit) {
        Toml.Document doc = (Toml.Document) getTree();
        PoetryTables poetry = new PoetryTables(doc);
        // a table can't hold the new name twice
        Toml.Document unique = !edit.isRemoval() && !edit.isReplacement() ? doc : poetry.remove(
                new PythonDependency.Matcher().packageName(edit.getPackageName()),
                old -> edit.isRemoval() || poetry.declare(edit.getNewPackageName(), old.getScope(), old.getGroupName()));
        Toml.Document tables = edit.isRemoval() ? unique :
                TomlRequirements.inTables(unique, edit, "python", "<" + edit.getBelowPython());
        Set<String> leftMain = namesLeavingPoetryMain(singleton(edit.getPackageName()), doc, tables);
        Toml.Document extras = edit.isReplacement() ? withExtraRenamed(tables, leftMain, edit.getNewPackageName()) :
                withoutExtras(tables, leftMain);
        Toml.Document result = TomlRequirements.inArrays(extras, edit);
        return result == doc ? this : new PyProjectFile(new Cursor(cursor.getParentOrThrow(), result), marker);
    }

    private Toml.Document withoutExtras(Toml.Document doc, Set<String> leftMain) {
        return leftMain.isEmpty() ? doc : (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Array visitArray(Toml.Array array, Integer p) {
                return without(super.visitArray(array, p), element -> isExtraOf(leftMain, new Cursor(getCursor(), element)));
            }
        }.visitNonNull(doc, 0, cursor.getParentOrThrow());
    }

    /**
     * The declarations of {@code oldPackageName} in a Poetry table that also declares {@code newPackageName}.
     */
    private List<PythonDependency> declaredBeside(String newPackageName, String oldPackageName, @Nullable String scope, @Nullable String groupName) {
        PoetryTables poetry = new PoetryTables((Toml.Document) getTree());
        return poetryDeclarations(oldPackageName, scope, groupName)
                .filter(old -> !old.isDirectReference() && !old.matches(newPackageName) &&
                               poetry.declare(newPackageName, old.getScope(), old.getGroupName()))
                .collect(toList());
    }

    @Override
    public @Nullable String whyNotDeclared(String packageName, @Nullable String insteadOf, @Nullable String scope) {
        return insteadOf == null ? null : whyNotMerged(packageName, insteadOf, scope, null);
    }

    private @Nullable String whyNotMerged(String newPackageName, String oldPackageName, @Nullable String scope, @Nullable String groupName) {
        for (PythonDependency old : declaredBeside(newPackageName, oldPackageName, scope, groupName)) {
            PythonDependency existing = poetryDeclarations(newPackageName, old.getScope(), old.getGroupName()).findFirst().orElse(null);
            if (existing == null) {
                return whyNotEdited(newPackageName, old.getScope(), old.getGroupName());
            }
            if (!existing.covers(old)) {
                return "it already declares " + newPackageName + ", for fewer environments or extras than " + oldPackageName +
                       ", and a table of [tool.poetry] can't hold it twice";
            }
        }
        return null;
    }

    @Override
    public PyProjectFile withPinnedTransitiveDependencies(Map<String, String> pins, @Nullable String scope, @Nullable String groupName) {
        PythonResolutionResult.PackageManager pm = marker.getPackageManager();
        if (pm == PythonResolutionResult.PackageManager.Uv) {
            return pinViaArrayScope(pins, "tool.uv.constraint-dependencies");
        } else if (pm == PythonResolutionResult.PackageManager.Pdm) {
            return pinViaPdmOverrides(pins);
        } else {
            // Fallback: add as direct dependency. What needs the package now may need a later major than a caret allows.
            return withAddedDependencies(pins, scope, groupName, false);
        }
    }

    private PyProjectFile pinViaArrayScope(Map<String, String> pins, String scope) {
        PyProjectFile current = this;
        for (Map.Entry<String, String> entry : pins.entrySet()) {
            PythonResolutionResult.Dependency existing = PyProjectHelper.findDependencyInScope(
                    current.marker, entry.getKey(), scope, null);
            if (existing == null) {
                current = current.withAddedDependencies(
                        singletonMap(entry.getKey(), entry.getValue()), scope, null);
            } else {
                current = current.withUpgradedVersions(
                        singletonMap(entry.getKey(), entry.getValue()), scope, null);
            }
        }
        return current;
    }

    private PyProjectFile pinViaPdmOverrides(Map<String, String> pins) {
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document updated = doc;
        for (Map.Entry<String, String> entry : pins.entrySet()) {
            PythonResolutionResult.Dependency existing = PyProjectHelper.findDependencyInScope(
                    marker, entry.getKey(), "tool.pdm.overrides", null);
            if (existing == null) {
                updated = addPdmOverride(updated, entry.getKey(), entry.getValue());
            } else {
                updated = upgradePdmOverride(updated, entry.getKey(), entry.getValue());
            }
        }
        if (updated != doc) {
            return new PyProjectFile(new Cursor(cursor.getParentOrThrow(), updated), marker);
        }
        return this;
    }

    private static Toml.Document addPdmOverride(Toml.Document doc, String packageName, String version) {
        String normalizedVersion = PyProjectHelper.normalizeVersionConstraint(version);
        if (normalizedVersion == null) {
            return doc;
        }
        return (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Table visitTable(Toml.Table table, Integer p) {
                Toml.Table t = super.visitTable(table, p);
                if (t.getName() == null || !"tool.pdm.overrides".equals(t.getName().getName())) {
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

    private static Toml.Document upgradePdmOverride(Toml.Document doc, String packageName, String version) {
        return (Toml.Document) new PythonDependency.Matcher().packageName(packageName).scope("tool.pdm.overrides")
                .<Integer>asVisitor(override -> override.upgradeDeclaredVersion(version).getTree())
                .visitNonNull(doc, 0);
    }

    private static Toml.Document addDependencyToArray(Toml.Document d, String pep508,
                                                       @Nullable String scope, @Nullable String groupName) {
        return (Toml.Document) new TomlIsoVisitor<Integer>() {
            @Override
            public Toml.Array visitArray(Toml.Array array, Integer p) {
                Toml.Array a = super.visitArray(array, p);
                if (!PyProjectHelper.isInsideDependencyArray(getCursor(), scope, groupName)) {
                    return a;
                }

                Toml.Literal newLiteral = new Toml.Literal(
                        Tree.randomId(), Space.EMPTY, Markers.EMPTY,
                        TomlType.Primitive.String, "\"" + pep508 + "\"", pep508);

                List<TomlRightPadded<Toml>> existingPadded = a.getPadding().getValues();
                List<TomlRightPadded<Toml>> newPadded = new ArrayList<>();

                boolean isEmpty = existingPadded.size() == 1 &&
                        existingPadded.get(0).getElement() instanceof Toml.Empty;
                if (existingPadded.isEmpty() || isEmpty) {
                    newPadded.add(new TomlRightPadded<>(newLiteral, Space.EMPTY, Markers.EMPTY));
                } else {
                    TomlRightPadded<Toml> lastPadded = existingPadded.get(existingPadded.size() - 1);
                    boolean hasTrailingComma = lastPadded.getElement() instanceof Toml.Empty;

                    if (hasTrailingComma) {
                        int lastRealIdx = existingPadded.size() - 2;
                        Toml lastRealElement = existingPadded.get(lastRealIdx).getElement();
                        Toml.Literal formatted = newLiteral.withPrefix(lastRealElement.getPrefix());
                        for (int i = 0; i <= lastRealIdx; i++) {
                            newPadded.add(existingPadded.get(i));
                        }
                        newPadded.add(new TomlRightPadded<>(formatted, Space.EMPTY, Markers.EMPTY));
                        newPadded.add(lastPadded);
                    } else {
                        Toml lastElement = lastPadded.getElement();
                        Space newPrefix = lastElement.getPrefix().getWhitespace().contains("\n") ?
                                lastElement.getPrefix() :
                                Space.SINGLE_SPACE;
                        Toml.Literal formatted = newLiteral.withPrefix(newPrefix);
                        for (int i = 0; i < existingPadded.size() - 1; i++) {
                            newPadded.add(existingPadded.get(i));
                        }
                        newPadded.add(lastPadded.withAfter(Space.EMPTY));
                        newPadded.add(new TomlRightPadded<>(formatted, lastPadded.getAfter(), Markers.EMPTY));
                    }
                }

                return a.getPadding().withValues(newPadded);
            }
        }.visitNonNull(d, 0);
    }

    @Override
    public PyProjectFile withDependencySearchMarkers(Map<String, String> packageMessages, @Nullable String scope, @Nullable String groupName, ExecutionContext ctx) {
        Toml.Document doc = (Toml.Document) getTree();
        Toml.Document result = (Toml.Document) new PythonDependency.Matcher().scope(scope).groupName(groupName)
                .<Map<String, String>>asVisitor((dependency, msgs) -> {
                    String message = msgs.get(PythonResolutionResult.normalizeName(dependency.getDeclaredName()));
                    return message == null ? dependency.getTree() : SearchResult.found(dependency.getTree(), message);
                }).visitNonNull(doc, packageMessages, cursor.getParentOrThrow());
        if (result != doc) {
            return new PyProjectFile(new Cursor(cursor.getParentOrThrow(), result), marker);
        }
        return this;
    }

    public static class Matcher extends SimpleTraitMatcher<PyProjectFile> {
        private boolean unresolved;

        /**
         * Match a file that the parser left without a marker too. The trait's marker then has what the file declares.
         */
        public Matcher unresolved() {
            unresolved = true;
            return this;
        }

        @Override
        protected @Nullable PyProjectFile test(Cursor cursor) {
            Object value = cursor.getValue();
            if (value instanceof Toml.Document) {
                Toml.Document doc = (Toml.Document) value;
                if (doc.getSourcePath().endsWith("pyproject.toml")) {
                    PythonResolutionResult marker = doc.getMarkers()
                            .findFirst(PythonResolutionResult.class)
                            .orElseGet(() -> unresolved ? PyProjectHelper.createMarker(doc) : null);
                    if (marker == null && unresolved) {
                        // it has no [project], but maybe a [build-system] or the environments of a tool
                        marker = RequirementLists.markerOf(doc);
                    }
                    if (marker != null) {
                        return new PyProjectFile(cursor, marker);
                    }
                }
            }
            return null;
        }
    }
}
