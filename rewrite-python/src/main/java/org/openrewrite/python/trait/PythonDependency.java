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
package org.openrewrite.python.trait;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.PyprojectData;
import org.openrewrite.python.internal.pipfilelock.PipenvLockEngine;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.ResolvedDependency;
import org.openrewrite.python.internal.poetrylock.PoetryConstraint;
import org.openrewrite.toml.marker.ArrayTable;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.trait.SimpleTraitMatcher;
import org.openrewrite.trait.Trait;

import java.util.*;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;

/**
 * One dependency that a pyproject.toml or Pipfile declares: a PEP 508 requirement in one of pyproject.toml's
 * dependency arrays, or a package's entry in one of Poetry's dependency tables, a Pipfile table or
 * {@code [tool.pdm.overrides]}. Poetry can also give a package a table of its own.
 * Shaped like {@code GradleDependency} and {@code MavenDependency}.
 */
@Value
public class PythonDependency implements Trait<Toml> {
    private static final String PDM_OVERRIDES = "tool.pdm.overrides";
    static final String POETRY_DEPENDENCIES = "tool.poetry.dependencies";
    static final String POETRY_GROUP = "tool.poetry.group";
    private static final List<String> DIRECT_REFERENCES = Arrays.asList("git", "path", "file", "url");
    private static final List<String> POETRY_CONDITIONS = Arrays.asList("python", "platform", "optional");
    private static final Pattern BARE_KEY = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern BARE_VERSION = Pattern.compile("[^<>=!~^]");
    private static final Pattern POETRY_RANGE = Pattern.compile("\\s*(\\^|~(?!=))");
    private static final String POETRY_DEV_DEPENDENCIES = "tool.poetry.dev-dependencies";

    Cursor cursor;

    /**
     * Where the declaration is, as a TOML path such as {@code project.dependencies}, {@code dependency-groups},
     * {@code tool.poetry.group} or {@code dev-packages}. A named group is in {@link #getGroupName()}, not here.
     */
    String scope;

    /**
     * The extra or dependency group that declares it, or null outside one.
     */
    @Nullable
    String groupName;

    /**
     * What the project's lock or environment resolves the package to, or null when it is not known.
     */
    @Nullable
    ResolvedDependency resolvedDependency;

    /**
     * The package name as the manifest writes it.
     */
    public String getDeclaredName() {
        String name = nameOf(getTree());
        return name == null ? "" : name;
    }

    /**
     * The version constraint as the manifest writes it, or null when it has none, or in Poetry one for each Python or
     * platform.
     */
    public @Nullable String getDeclaredVersion() {
        if (!(getTree() instanceof Toml.Literal)) {
            Toml.Literal version = versionLiteral(getTree());
            return version == null ? null : (String) version.getValue();
        }
        String constraint = Pep508Parts.of(requirement()).constraint.trim();
        return constraint.isEmpty() || constraint.startsWith("@") ? null : constraint;
    }

    /**
     * The resolved version, or null when it is not known.
     */
    public @Nullable String getVersion() {
        return resolvedDependency == null ? null : resolvedDependency.getVersion();
    }

    public boolean isResolved() {
        return resolvedDependency != null;
    }

    /**
     * Whether this declares {@code packageName}, comparing names as PEP 503 normalizes them.
     */
    public boolean matches(String packageName) {
        return PythonResolutionResult.normalizeName(getDeclaredName())
                .equals(PythonResolutionResult.normalizeName(packageName));
    }

    /**
     * Declares another package with the same extras, constraint and marker.
     */
    public PythonDependency withDeclaredName(String name) {
        if (getTree() instanceof Toml.KeyValue) {
            Toml.KeyValue kv = (Toml.KeyValue) getTree();
            Toml.Identifier key = (Toml.Identifier) kv.getKey();
            return name.equals(key.getName()) ? this :
                    withTree(kv.withKey(key.withName(name).withSource(key(name))));
        }
        if (getTree() instanceof Toml.Table) {
            Toml.Table table = (Toml.Table) getTree();
            Toml.Identifier header = requireNonNull(table.getName());
            String parent = POETRY_GROUP.equals(scope) ? scope + "." + key(requireNonNull(groupName)) + ".dependencies." : scope + ".";
            return name.equals(nameOf(table)) ? this :
                    withTree(table.withName(header.withName(parent + name).withSource(parent + key(name))));
        }
        Pep508Parts parts = Pep508Parts.of(requirement());
        return withRequirement(name + parts.extras + parts.constraint.trim() +
                               (parts.marker.isEmpty() ? "" : "; " + parts.marker.substring(1).trim()));
    }

    /**
     * Writes the version constraint, keeping the declaration's extras and marker. A bare version means {@code >=}.
     * Where Poetry's {@code ^} or {@code ~} declares the version now, a lower bound is written with it too.
     * A table entry with no version to replace, such as a git source, is left alone, and so is a declaration
     * whose syntax can't say {@code version}.
     */
    public PythonDependency withDeclaredVersion(String version) {
        if (isPoetry()) {
            return withVersions(declared -> inStyleOf(declared, poetryConstraint(version)));
        }
        boolean inPipfile = !(getTree() instanceof Toml.Literal) && !PDM_OVERRIDES.equals(scope);
        String constraint = inPipfile ? PipfileFile.constraint(version) : PyProjectHelper.normalizeVersionConstraint(version);
        if (constraint == null) {
            return this;
        }
        if (!(getTree() instanceof Toml.Literal)) {
            return withVersions(declared -> constraint);
        }
        return withRequirement(withPep508Version(requirement(), getDeclaredName(), constraint));
    }

    /**
     * Raises the version constraint, or returns this when it already starts at or above {@code version}.
     */
    PythonDependency upgradeDeclaredVersion(String version) {
        if (isPoetry()) {
            PoetryConstraint target = PoetryConstraint.parse(poetryConstraint(version));
            return withVersions(declared -> {
                PoetryConstraint current = PoetryConstraint.parse(declared);
                return current != null && target != null && current.startsAtOrAbove(target) ? declared :
                        inStyleOf(declared, poetryConstraint(version));
            });
        }
        String declared = getDeclaredVersion();
        if (declared != null && getTree() instanceof Toml.KeyValue && !PDM_OVERRIDES.equals(scope)) {
            declared = PipfileFile.withOperator(declared);
        }
        return declared != null && PyProjectHelper.startsAtOrAbove(declared, version) ? this : withDeclaredVersion(version);
    }

    boolean isPoetry() {
        return scope.startsWith("tool.poetry.");
    }

    boolean isInTableOf(PythonDependency other) {
        return scope.equals(other.scope) && Objects.equals(groupName, other.groupName);
    }

    /**
     * Whether Poetry gets the package from a repository, a file or a URL, which names that package and no other.
     */
    boolean isDirectReference() {
        return isPoetry() && tablesOf(getTree()).stream().flatMap(table -> table.getValues().stream())
                .anyMatch(value -> value instanceof Toml.KeyValue &&
                                   DIRECT_REFERENCES.contains(PyProjectHelper.extractKeyName((Toml.KeyValue) value)));
    }

    /**
     * The constraint a recipe asks for, which in Poetry can also be a caret, a wildcard or a union.
     */
    static String poetryConstraint(String version) {
        String trimmed = version.trim();
        boolean bare = BARE_VERSION.matcher(trimmed).lookingAt() && trimmed.indexOf('*') < 0 && trimmed.indexOf('|') < 0;
        return bare ? ">=" + trimmed : trimmed;
    }

    /**
     * {@code constraint}, with a lower bound that is all of it written as the range that {@code declared} is.
     */
    static String inStyleOf(String declared, String constraint) {
        java.util.regex.Matcher bound = PythonDependencyFile.SINGLE_CLAUSE.matcher(constraint);
        java.util.regex.Matcher style = POETRY_RANGE.matcher(declared);
        return bound.matches() && ">=".equals(bound.group(1)) && bound.group(2).indexOf(',') < 0 && style.lookingAt() ? style.group(1) + bound.group(2) : constraint;
    }

    /**
     * Whether this asks for whatever {@code other} does, apart from the package and its version: it applies wherever
     * {@code other} applies, and has its extras.
     */
    boolean covers(PythonDependency other) {
        if (!isPoetry()) {
            return Conditions.of(getTree()).cover(Conditions.of(other.getTree()));
        }
        // Poetry can have an entry for each Python or platform
        return conditions(other.getTree()).stream().allMatch(replaced ->
                conditions(getTree()).stream().anyMatch(existing -> existing.cover(replaced)));
    }

    private static List<Conditions> conditions(Toml poetryEntry) {
        List<Toml.Table> tables = tablesOf(poetryEntry);
        return tables.isEmpty() ? singletonList(Conditions.of(emptyList(), POETRY_CONDITIONS)) :
                tables.stream().map(table -> Conditions.of(table.getValues(), POETRY_CONDITIONS)).collect(toList());
    }

    /**
     * This where it now also stands for a declaration that a recipe gives {@code version}.
     */
    PythonDependency raisedTo(@Nullable String version) {
        if (version == null || "*".equals(version.trim())) {
            return this;
        }
        return getTree() instanceof Toml.Literal ? withRequirement(raise(requirement(), version)) : upgradeDeclaredVersion(version);
    }

    static String raise(String requirement, String version) {
        String constraint = Pep508Parts.of(requirement).constraint.trim();
        String name = PyProjectHelper.extractPackageName(requirement);
        String raised = PyProjectHelper.normalizeVersionConstraint(version);
        if (name == null || raised == null || constraint.startsWith("@")) {
            return requirement;
        }
        return PyProjectHelper.startsAtOrAbove(constraint, version) ? requirement : withPep508Version(requirement, name, raised);
    }

    private String requirement() {
        return (String) ((Toml.Literal) getTree()).getValue();
    }

    private PythonDependency withRequirement(String requirement) {
        Toml.Literal literal = (Toml.Literal) getTree();
        return requirement.equals(literal.getValue()) ? this :
                withTree(literal.withSource(quote(requirement)).withValue(requirement));
    }

    private PythonDependency withTree(Toml tree) {
        return new PythonDependency(new Cursor(cursor.getParent(), tree), scope, groupName, resolvedDependency);
    }

    /**
     * A TOML string. A marker can hold double quotes, which only a literal string takes as they are.
     */
    static String quote(String value) {
        if (value.indexOf('"') < 0) {
            return "\"" + value + "\"";
        }
        return value.indexOf('\'') < 0 ? "'" + value + "'" : "\"" + value.replace("\"", "\\\"") + "\"";
    }

    /**
     * {@link #quote(String)}, with single quotes where {@code source} has them.
     */
    static String quoteLike(String source, String value) {
        return source.startsWith("'") && value.indexOf('\'') < 0 ? "'" + value + "'" : quote(value);
    }

    /**
     * A TOML key, quoted where it can't be bare.
     */
    static String key(String name) {
        return BARE_KEY.matcher(name).matches() ? name : quote(name);
    }

    /**
     * Whether an entry's key says which environments the package is for, in a Poetry table or a Pipfile.
     */
    static boolean isCondition(@Nullable String key) {
        return "markers".equals(key) || POETRY_CONDITIONS.contains(key) || PipenvLockEngine.MARKER_KEYS.contains(key);
    }

    static int constraintStart(String spec, String packageName) {
        int nameEnd = packageName.length();
        // Skip extras like [security], which PEP 508 allows a space before
        int extrasStart = nameEnd;
        while (extrasStart < spec.length() && Character.isWhitespace(spec.charAt(extrasStart))) {
            extrasStart++;
        }
        if (extrasStart < spec.length() && spec.charAt(extrasStart) == '[') {
            int extrasEnd = spec.indexOf(']', extrasStart);
            if (extrasEnd >= 0) {
                return extrasEnd + 1;
            }
        }
        return nameEnd;
    }

    /**
     * {@code spec} with {@code newConstraint}, whatever its present one admits.
     */
    static String withPep508Version(String spec, String packageName, String newConstraint) {
        int nameEnd = constraintStart(spec, packageName);
        int semiIdx = spec.indexOf(';', nameEnd);
        int constraintEnd = semiIdx >= 0 ? semiIdx : spec.length();
        String prefix = spec.substring(0, nameEnd);
        String constraint = spec.substring(nameEnd, constraintEnd);
        String marker = semiIdx >= 0 ? spec.substring(semiIdx) : "";

        // No change when the version is already the target, ignoring whitespace.
        if (constraint.replaceAll("\\s+", "").equals(newConstraint)) {
            return spec;
        }

        // Same operator, single clause: swap only the version, keeping all whitespace.
        // java.util.regex.Matcher is qualified to avoid the trait's own nested Matcher.
        java.util.regex.Matcher current = PythonDependencyFile.SINGLE_CLAUSE.matcher(constraint.trim());
        java.util.regex.Matcher target = PythonDependencyFile.SINGLE_CLAUSE.matcher(newConstraint);
        if (current.matches() && target.matches() && current.group(1).equals(target.group(1))) {
            int versionStart = constraint.indexOf(current.group(1)) + current.group(1).length();
            while (versionStart < constraint.length() && Character.isWhitespace(constraint.charAt(versionStart))) {
                versionStart++;
            }
            return prefix + constraint.substring(0, versionStart) + target.group(2) + marker;
        }

        // Otherwise keep the leading whitespace before the constraint and emit the new one.
        int lead = 0;
        while (!newConstraint.isEmpty() && lead < constraint.length() && Character.isWhitespace(constraint.charAt(lead))) {
            lead++;
        }
        return prefix + constraint.substring(0, lead) + newConstraint + marker;
    }

    private static @Nullable String nameOf(Toml tree) {
        if (tree instanceof Toml.KeyValue) {
            return PyProjectHelper.extractKeyName((Toml.KeyValue) tree);
        }
        if (tree instanceof Toml.Table) {
            List<String> path = tablePath((Toml.Table) tree);
            return path.isEmpty() ? null : path.get(path.size() - 1);
        }
        Object value = tree instanceof Toml.Literal ? ((Toml.Literal) tree).getValue() : null;
        return value instanceof String ? PyProjectHelper.extractPackageName((String) value) : null;
    }

    /**
     * The entry's constraint: its value, or its table's {@code version}.
     */
    private static Toml.@Nullable Literal versionLiteral(Toml tree) {
        Toml value = tree instanceof Toml.KeyValue ? ((Toml.KeyValue) tree).getValue() : tree;
        if (value instanceof Toml.Literal) {
            Toml.Literal literal = (Toml.Literal) value;
            return literal.getValue() instanceof String ? literal : null;
        }
        if (value instanceof Toml.Table) {
            for (Toml inner : ((Toml.Table) value).getValues()) {
                if (isVersion(inner)) {
                    return (Toml.Literal) ((Toml.KeyValue) inner).getValue();
                }
            }
        }
        return null;
    }

    /**
     * The tables that say more than a version: the entry's own, or one for each Python or platform.
     */
    private static List<Toml.Table> tablesOf(Toml tree) {
        Toml value = tree instanceof Toml.KeyValue ? ((Toml.KeyValue) tree).getValue() : tree;
        List<Toml.Table> tables = new ArrayList<>();
        for (Toml element : value instanceof Toml.Array ? ((Toml.Array) value).getValues() : singletonList(value)) {
            if (element instanceof Toml.Table) {
                tables.add((Toml.Table) element);
            }
        }
        return tables;
    }

    /**
     * Writes each constraint the entry declares, which Poetry can have one of for each Python or platform.
     */
    private PythonDependency withVersions(UnaryOperator<String> constraint) {
        Toml tree = getTree();
        Toml changed = tree instanceof Toml.KeyValue ?
                ((Toml.KeyValue) tree).withValue(withVersions(((Toml.KeyValue) tree).getValue(), constraint, isPoetry())) :
                withVersions(tree, constraint, isPoetry());
        return changed == tree ? this : withTree(changed);
    }

    private static Toml withVersions(Toml value, UnaryOperator<String> constraint, boolean keepQuotes) {
        if (value instanceof Toml.Array) {
            Toml.Array array = (Toml.Array) value;
            return array.withValues(ListUtils.map(array.getValues(), element -> withVersions(element, constraint, keepQuotes)));
        }
        if (value instanceof Toml.Table) {
            Toml.Table table = (Toml.Table) value;
            return table.withValues(ListUtils.map(table.getValues(), inner -> isVersion(inner) ?
                    ((Toml.KeyValue) inner).withValue(withVersions(((Toml.KeyValue) inner).getValue(), constraint, keepQuotes)) : inner));
        }
        if (!(value instanceof Toml.Literal) || !(((Toml.Literal) value).getValue() instanceof String)) {
            return value;
        }
        Toml.Literal literal = (Toml.Literal) value;
        String declared = (String) literal.getValue();
        String changed = constraint.apply(declared);
        return changed.equals(declared) ? value :
                literal.withSource(keepQuotes ? quoteLike(literal.getSource(), changed) : quote(changed)).withValue(changed);
    }

    private static boolean isVersion(Toml entry) {
        if (!(entry instanceof Toml.KeyValue) || !(((Toml.KeyValue) entry).getValue() instanceof Toml.Literal)) {
            return false;
        }
        Toml.KeyValue kv = (Toml.KeyValue) entry;
        return "version".equals(PyProjectHelper.extractKeyName(kv)) &&
               ((Toml.Literal) kv.getValue()).getValue() instanceof String;
    }

    private static List<String> tablePath(Toml.Table table) {
        return table.getName() == null ? emptyList() : PyprojectData.splitKey(table.getName().getSource());
    }

    /**
     * What a declaration says besides its package and version.
     */
    @Value
    static class Conditions {
        Set<String> extras;

        /**
         * Without whitespace, and empty when the declaration always applies.
         */
        String marker;

        boolean cover(Conditions other) {
            return extras.containsAll(other.extras) && (marker.isEmpty() || marker.equals(other.marker));
        }

        static Conditions of(String requirement) {
            Pep508Parts parts = Pep508Parts.of(requirement);
            Set<String> extras = new HashSet<>();
            for (String extra : parts.extras.replaceAll("[\\[\\]\\s]", "").split(",")) {
                if (!extra.isEmpty()) {
                    extras.add(PythonResolutionResult.normalizeName(extra));
                }
            }
            return new Conditions(extras, parts.marker.isEmpty() ? "" : parts.marker.substring(1).replaceAll("\\s+", ""));
        }

        static Conditions of(Toml declaration) {
            if (declaration instanceof Toml.Literal) {
                return of((String) ((Toml.Literal) declaration).getValue());
            }
            Toml value = ((Toml.KeyValue) declaration).getValue();
            return of(value instanceof Toml.Table ? ((Toml.Table) value).getValues() : emptyList(), PipenvLockEngine.MARKER_KEYS);
        }

        static Conditions of(List<Toml> entries, Collection<String> markerKeys) {
            Set<String> extras = new HashSet<>();
            Set<String> markers = new TreeSet<>();
            for (Toml entry : entries) {
                if (!(entry instanceof Toml.KeyValue)) {
                    continue;
                }
                String key = PyProjectHelper.extractKeyName((Toml.KeyValue) entry);
                Toml of = ((Toml.KeyValue) entry).getValue();
                if ("extras".equals(key) && of instanceof Toml.Array) {
                    for (Toml extra : ((Toml.Array) of).getValues()) {
                        if (extra instanceof Toml.Literal) {
                            extras.add(PythonResolutionResult.normalizeName(String.valueOf(((Toml.Literal) extra).getValue())));
                        }
                    }
                } else if (("markers".equals(key) || markerKeys.contains(key)) && of instanceof Toml.Literal &&
                           !Boolean.FALSE.equals(((Toml.Literal) of).getValue())) {
                    markers.add(key + String.valueOf(((Toml.Literal) of).getValue()).replaceAll("\\s+", ""));
                }
            }
            return new Conditions(extras, String.join(";", markers));
        }
    }

    /**
     * A requirement split at its extras and marker, each part with its own delimiters.
     */
    private static class Pep508Parts {
        final String extras;
        final String constraint;
        final String marker;

        private Pep508Parts(String extras, String constraint, String marker) {
            this.extras = extras;
            this.constraint = constraint;
            this.marker = marker;
        }

        static Pep508Parts of(String requirement) {
            String name = PyProjectHelper.extractPackageName(requirement);
            String rest = requirement.trim().substring(name == null ? 0 : name.length());
            int semicolon = rest.indexOf(';');
            String marker = semicolon < 0 ? "" : rest.substring(semicolon);
            String beforeMarker = (semicolon < 0 ? rest : rest.substring(0, semicolon)).trim();
            int extrasEnd = beforeMarker.startsWith("[") ? beforeMarker.indexOf(']') + 1 : 0;
            return new Pep508Parts(beforeMarker.substring(0, extrasEnd), beforeMarker.substring(extrasEnd), marker);
        }
    }

    public static class Matcher extends SimpleTraitMatcher<PythonDependency> {
        @Nullable
        private String packageName;

        @Nullable
        private String scope;

        @Nullable
        private String groupName;

        public Matcher packageName(@Nullable String packageName) {
            this.packageName = packageName;
            return this;
        }

        /**
         * Only match in this scope, such as {@code project.dependencies}. {@code [tool.pdm.overrides]} matches only
         * when asked for here, because an override declares no dependency.
         */
        public Matcher scope(@Nullable String scope) {
            this.scope = scope;
            return this;
        }

        /**
         * Only match in this extra or dependency group. Needed for a scope that has groups.
         */
        public Matcher groupName(@Nullable String groupName) {
            this.groupName = groupName;
            return this;
        }

        @Override
        protected @Nullable PythonDependency test(Cursor cursor) {
            Object value = cursor.getValue();
            if (!(value instanceof Toml.Literal || value instanceof Toml.KeyValue || value instanceof Toml.Table)) {
                return null;
            }
            String name = nameOf((Toml) value);
            if (name == null || packageName != null && !PythonResolutionResult.normalizeName(name)
                    .equals(PythonResolutionResult.normalizeName(packageName))) {
                return null;
            }
            Toml.Document doc = cursor.firstEnclosing(Toml.Document.class);
            if (doc == null) {
                return null;
            }
            PythonDependency dependency = value instanceof Toml.Literal ? inArray(cursor, doc, name) :
                    value instanceof Toml.Table ? ofOwnTable(cursor, doc, name) : inTable(cursor, doc, name);
            return dependency == null || scope != null && !(scope.equals(dependency.scope) &&
                    (groupName == null ? dependency.groupName == null : groupName.equals(dependency.groupName))) ?
                    null : dependency;
        }

        /**
         * Tools keep PEP 508 requirements in arrays named for them, such as {@code dependencies}, or in groups under
         * one, such as {@code optional-dependencies}. Other arrays can hold bare package names that declare nothing.
         */
        private static @Nullable PythonDependency inArray(Cursor cursor, Toml.Document doc, String name) {
            if (!doc.getSourcePath().endsWith("pyproject.toml") ||
                !(cursor.getParentTreeCursor().getValue() instanceof Toml.Array)) {
                return null;
            }
            List<String> path = path(cursor);
            if (path.isEmpty()) {
                return null;
            }
            String last = path.get(path.size() - 1);
            String parent = path.size() < 2 ? "" : path.get(path.size() - 2);
            if (parent.endsWith("-dependencies") || "dependency-groups".equals(parent)) {
                return declared(cursor, doc, name, String.join(".", path.subList(0, path.size() - 1)), last);
            }
            return "requires".equals(last) || "dependencies".equals(last) || last.endsWith("-dependencies") ?
                    declared(cursor, doc, name, String.join(".", path), null) : null;
        }

        /**
         * The keys that lead to a value, or none where one of them can't be read.
         */
        static List<String> path(Cursor cursor) {
            List<String> path = new ArrayList<>();
            for (Iterator<Object> it = cursor.getPath(); it.hasNext(); ) {
                Object tree = it.next();
                if (tree instanceof Toml.KeyValue) {
                    String key = PyProjectHelper.extractKeyName((Toml.KeyValue) tree);
                    if (key == null) {
                        return emptyList();
                    }
                    path.addAll(0, PyprojectData.splitKey(key));
                } else if (tree instanceof Toml.Table && ((Toml.Table) tree).getName() != null) {
                    path.addAll(0, PyprojectData.splitKey(((Toml.Table) tree).getName().getName()));
                }
            }
            return path;
        }

        private @Nullable PythonDependency inTable(Cursor cursor, Toml.Document doc, String name) {
            Object parent = cursor.getParentTreeCursor().getValue();
            if (!(parent instanceof Toml.Table) || ((Toml.Table) parent).getName() == null) {
                return null;
            }
            if (doc.getSourcePath().endsWith("pyproject.toml") && !"python".equals(name) && !isDotted((Toml.KeyValue) cursor.getValue())) {
                PythonDependency poetry = inPoetryTable(cursor, doc, name, tablePath((Toml.Table) parent));
                if (poetry != null) {
                    return poetry;
                }
            }
            String table = ((Toml.Table) parent).getName().getName();
            boolean declares = doc.getSourcePath().endsWith("Pipfile") ?
                    "packages".equals(table) || "dev-packages".equals(table) || table.equals(scope) :
                    PDM_OVERRIDES.equals(table) && PDM_OVERRIDES.equals(scope);
            return declares ? declared(cursor, doc, name, table, null) : null;
        }

        /**
         * {@code foo.version = "1"} is one of several entries that declare foo between them.
         */
        private static boolean isDotted(Toml.KeyValue kv) {
            return PyprojectData.splitKey(((Toml.Identifier) kv.getKey()).getSource()).size() > 1;
        }

        /**
         * {@code [tool.poetry.dependencies.foo]}.
         */
        private static @Nullable PythonDependency ofOwnTable(Cursor cursor, Toml.Document doc, String name) {
            Toml.Table table = cursor.getValue();
            List<String> path = tablePath(table);
            return !doc.getSourcePath().endsWith("pyproject.toml") || path.isEmpty() || "python".equals(name) ||
                   table.getMarkers().findFirst(ArrayTable.class).isPresent() ? null :
                    inPoetryTable(cursor, doc, name, path.subList(0, path.size() - 1));
        }

        private static @Nullable PythonDependency inPoetryTable(Cursor cursor, Toml.Document doc, String name, List<String> path) {
            String table = String.join(".", path);
            if (POETRY_DEPENDENCIES.equals(table) || POETRY_DEV_DEPENDENCIES.equals(table)) {
                return declared(cursor, doc, name, table, null);
            }
            return path.size() == 5 && "dependencies".equals(path.get(4)) && POETRY_GROUP.equals(String.join(".", path.subList(0, 3))) ?
                    declared(cursor, doc, name, POETRY_GROUP, path.get(3)) : null;
        }

        private static PythonDependency declared(Cursor cursor, Toml.Document doc, String name, String scope,
                                                 @Nullable String groupName) {
            return new PythonDependency(cursor, scope, groupName,
                    doc.getMarkers().findFirst(PythonResolutionResult.class)
                            .map(marker -> marker.getResolvedDependency(name)).orElse(null));
        }
    }
}
