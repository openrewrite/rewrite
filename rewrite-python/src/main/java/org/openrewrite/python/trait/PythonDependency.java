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
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.trait.SimpleTraitMatcher;
import org.openrewrite.trait.Trait;

import java.util.*;

/**
 * One dependency that a pyproject.toml or Pipfile declares: a PEP 508 requirement in one of pyproject.toml's
 * dependency arrays, or a package's entry in a Pipfile table or {@code [tool.pdm.overrides]}.
 * Shaped like {@code GradleDependency} and {@code MavenDependency}.
 */
@Value
public class PythonDependency implements Trait<Toml> {
    private static final String PDM_OVERRIDES = "tool.pdm.overrides";

    Cursor cursor;

    /**
     * Where the declaration is, as a TOML path such as {@code project.dependencies}, {@code dependency-groups} or
     * {@code dev-packages}. A named group is in {@link #getGroupName()}, not here.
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
     * The version constraint as the manifest writes it, or null when it has none.
     */
    public @Nullable String getDeclaredVersion() {
        if (getTree() instanceof Toml.KeyValue) {
            Toml.Literal version = versionLiteral((Toml.KeyValue) getTree());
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
                    withTree(kv.withKey(key.withName(name).withSource(name)));
        }
        Pep508Parts parts = Pep508Parts.of(requirement());
        return withRequirement(name + parts.extras + parts.constraint.trim() +
                               (parts.marker.isEmpty() ? "" : "; " + parts.marker.substring(1).trim()));
    }

    /**
     * Writes the version constraint, keeping the declaration's extras and marker. A bare version means {@code >=}.
     * A Pipfile entry with no version to replace, such as a git source, is left alone, and so is a declaration
     * whose syntax can't say {@code version}.
     */
    public PythonDependency withDeclaredVersion(String version) {
        String constraint = getTree() instanceof Toml.KeyValue && !PDM_OVERRIDES.equals(scope) ?
                PipfileFile.constraint(version) : PyProjectHelper.normalizeVersionConstraint(version);
        if (constraint == null) {
            return this;
        }
        if (getTree() instanceof Toml.KeyValue) {
            Toml.KeyValue kv = (Toml.KeyValue) getTree();
            Toml.Literal literal = versionLiteral(kv);
            return literal == null || constraint.equals(literal.getValue()) ? this :
                    withTree(withVersionLiteral(kv, literal.withSource(quote(constraint)).withValue(constraint)));
        }
        return withRequirement(withPep508Version(requirement(), getDeclaredName(), constraint));
    }

    /**
     * Raises the version constraint, or returns this when it already starts at or above {@code version}.
     */
    PythonDependency upgradeDeclaredVersion(String version) {
        String declared = getDeclaredVersion();
        if (declared != null && getTree() instanceof Toml.KeyValue && !PDM_OVERRIDES.equals(scope)) {
            declared = PipfileFile.withOperator(declared);
        }
        return declared != null && PyProjectHelper.startsAtOrAbove(declared, version) ? this : withDeclaredVersion(version);
    }

    /**
     * Whether this asks for whatever {@code other} does, apart from the package and its version: it applies wherever
     * {@code other} applies, and has its extras.
     */
    boolean covers(PythonDependency other) {
        return Conditions.of(getTree()).cover(Conditions.of(other.getTree()));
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
        Object value = tree instanceof Toml.Literal ? ((Toml.Literal) tree).getValue() : null;
        return value instanceof String ? PyProjectHelper.extractPackageName((String) value) : null;
    }

    /**
     * The entry's constraint: its value, or its inline table's {@code version}.
     */
    private static Toml.@Nullable Literal versionLiteral(Toml.KeyValue kv) {
        if (kv.getValue() instanceof Toml.Literal) {
            Toml.Literal literal = (Toml.Literal) kv.getValue();
            return literal.getValue() instanceof String ? literal : null;
        }
        if (kv.getValue() instanceof Toml.Table) {
            for (Toml inner : ((Toml.Table) kv.getValue()).getValues()) {
                if (isVersion(inner)) {
                    return (Toml.Literal) ((Toml.KeyValue) inner).getValue();
                }
            }
        }
        return null;
    }

    private static Toml.KeyValue withVersionLiteral(Toml.KeyValue kv, Toml.Literal version) {
        if (kv.getValue() instanceof Toml.Literal) {
            return kv.withValue(version);
        }
        Toml.Table table = (Toml.Table) kv.getValue();
        return kv.withValue(table.withValues(ListUtils.map(table.getValues(), inner ->
                isVersion(inner) ? ((Toml.KeyValue) inner).withValue(version) : inner)));
    }

    private static boolean isVersion(Toml entry) {
        if (!(entry instanceof Toml.KeyValue) || !(((Toml.KeyValue) entry).getValue() instanceof Toml.Literal)) {
            return false;
        }
        Toml.KeyValue kv = (Toml.KeyValue) entry;
        return "version".equals(PyProjectHelper.extractKeyName(kv)) &&
               ((Toml.Literal) kv.getValue()).getValue() instanceof String;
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
            Set<String> extras = new HashSet<>();
            Set<String> markers = new TreeSet<>();
            Toml value = ((Toml.KeyValue) declaration).getValue();
            for (Toml entry : value instanceof Toml.Table ? ((Toml.Table) value).getValues() : Collections.<Toml>emptyList()) {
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
                } else if (("markers".equals(key) || PipenvLockEngine.MARKER_KEYS.contains(key)) && of instanceof Toml.Literal) {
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
            if (!(value instanceof Toml.Literal || value instanceof Toml.KeyValue)) {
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
            PythonDependency dependency = value instanceof Toml.Literal ?
                    inArray(cursor, doc, name) : inTable(cursor, doc, name);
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
            List<String> path = new ArrayList<>();
            for (Iterator<Object> it = cursor.getPath(); it.hasNext(); ) {
                Object tree = it.next();
                if (tree instanceof Toml.KeyValue) {
                    String key = PyProjectHelper.extractKeyName((Toml.KeyValue) tree);
                    if (key == null) {
                        return null;
                    }
                    path.addAll(0, PyprojectData.splitKey(key));
                } else if (tree instanceof Toml.Table && ((Toml.Table) tree).getName() != null) {
                    path.addAll(0, PyprojectData.splitKey(((Toml.Table) tree).getName().getName()));
                }
            }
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

        private @Nullable PythonDependency inTable(Cursor cursor, Toml.Document doc, String name) {
            Object parent = cursor.getParentTreeCursor().getValue();
            if (!(parent instanceof Toml.Table) || ((Toml.Table) parent).getName() == null) {
                return null;
            }
            String table = ((Toml.Table) parent).getName().getName();
            boolean declares = doc.getSourcePath().endsWith("Pipfile") ?
                    "packages".equals(table) || "dev-packages".equals(table) || table.equals(scope) :
                    PDM_OVERRIDES.equals(table) && PDM_OVERRIDES.equals(scope);
            return declares ? declared(cursor, doc, name, table, null) : null;
        }

        private static PythonDependency declared(Cursor cursor, Toml.Document doc, String name, String scope,
                                                 @Nullable String groupName) {
            return new PythonDependency(cursor, scope, groupName,
                    doc.getMarkers().findFirst(PythonResolutionResult.class)
                            .map(marker -> marker.getResolvedDependency(name)).orElse(null));
        }
    }
}
