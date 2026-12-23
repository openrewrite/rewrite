/*
 * Copyright 2026 the original author or authors.
 *
 * Moderne Proprietary. Only for use by Moderne customers under the terms of a commercial contract.
 */
package org.openrewrite.python.trait;

import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.PythonResolutionLinker;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.trait.SimpleTraitMatcher;
import org.openrewrite.trait.Trait;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Trait for Python dependency files (pyproject.toml, requirements.txt, etc.).
 * Use {@link org.openrewrite.python.internal.PyProjectHelper#extractPackageName(String)}
 * for PEP 508 package name extraction.
 */

public interface PythonDependencyFile extends Trait<SourceFile> {

    PythonResolutionResult getMarker();

    /**
     * Whether the file declares {@code packageName} where a {@code with...} method given the same scope edits it.
     *
     * @param scope     the scope to look in, or {@code null} for all of them
     * @param groupName required for a scope that has groups
     */
    default boolean declares(String packageName, @Nullable String scope, @Nullable String groupName) {
        return PyProjectHelper.findDependencyInScope(getMarker(), packageName, scope, groupName) != null;
    }

    /**
     * Why the file's declaration of {@code packageName} can't be edited, or {@code null} when it can or there is none.
     */
    default @Nullable String whyNotEdited(String packageName, @Nullable String scope, @Nullable String groupName) {
        return null;
    }

    /**
     * Why the file can't declare {@code packageName}, or {@code null} when it can.
     *
     * @param insteadOf the package whose declaration it would replace, or {@code null} for an addition
     * @param scope     the scope to declare it in, or {@code null} for every one that declares {@code insteadOf}
     */
    default @Nullable String whyNotDeclared(String packageName, @Nullable String insteadOf, @Nullable String scope) {
        return null;
    }

    /**
     * Why {@link #withAddedDependencies} leaves the file as it is.
     */
    default String whyNotAdded(@Nullable String scope, @Nullable String groupName) {
        return "it declares no " + (scope == null ? "project.dependencies" : scope) + (groupName == null ? "" : "." + groupName) + " to add to";
    }

    /**
     * Whether a dependency added in the default scope goes to {@code [tool.poetry.dependencies]}.
     */
    default boolean addsToPoetryTable() {
        return false;
    }

    /**
     * Why the file can't raise {@code packageName} to {@code newVersion}, or {@code null} when it can or needn't.
     */
    default @Nullable String whyNotUpgraded(String packageName, String newVersion, @Nullable String scope) {
        return null;
    }

    /**
     * Upgrade version constraints for dependencies in the specified scope.
     *
     * @param upgrades  package name → new version
     * @param scope     the scope to upgrade in, or {@code null} to upgrade in all scopes
     * @param groupName required for {@code "project.optional-dependencies"} or {@code "dependency-groups"}
     */
    PythonDependencyFile withUpgradedVersions(Map<String, String> upgrades, @Nullable String scope, @Nullable String groupName);

    /**
     * Add dependencies to the specified scope.
     *
     * @param additions package name → version constraint (e.g. {@code "2.0"} or {@code ">=2.0"})
     * @param scope     the TOML scope (e.g. {@code "project.optional-dependencies"},
     *                  {@code "dependency-groups"}), or {@code null} for the default
     *                  ({@code [project].dependencies}, or {@code [tool.poetry.dependencies]} where Poetry
     *                  takes the main dependencies from there)
     * @param groupName required when scope is {@code "project.optional-dependencies"},
     *                  {@code "dependency-groups"} or {@code "tool.poetry.group"}, otherwise {@code null}
     */
    PythonDependencyFile withAddedDependencies(Map<String, String> additions, @Nullable String scope, @Nullable String groupName);

    /**
     * Pin transitive dependencies using the strategy appropriate for this file's
     * package manager. For pyproject.toml: uv uses {@code [tool.uv].constraint-dependencies},
     * PDM uses {@code [tool.pdm.overrides]}, and other managers add a direct dependency.
     * For requirements.txt: appends the dependency.
     *
     * @param pins      package name → version constraint
     * @param scope     the scope to look for transitive dependencies in, or {@code null} to search all scopes
     * @param groupName required for {@code "project.optional-dependencies"} or {@code "dependency-groups"}
     */
    PythonDependencyFile withPinnedTransitiveDependencies(Map<String, String> pins, @Nullable String scope, @Nullable String groupName);

    /**
     * Remove dependencies from the specified scope.
     *
     * @param packageNames package names to remove
     * @param scope        the scope to remove from, or {@code null} to remove from all scopes
     * @param groupName    required for {@code "project.optional-dependencies"} or {@code "dependency-groups"}
     */
    PythonDependencyFile withRemovedDependencies(Set<String> packageNames, @Nullable String scope, @Nullable String groupName);

    /**
     * Change a dependency to a different package. Where the new one is already declared beside it, that declaration
     * stays, raised to {@code newVersion} when it starts lower, and the old one goes.
     *
     * @param oldPackageName the current package name
     * @param newPackageName the new package name
     * @param newVersion     optional new version constraint, or {@code null} to preserve the original
     * @param scope          the scope to change in, or {@code null} to change in all scopes
     * @param groupName      required for {@code "project.optional-dependencies"} or {@code "dependency-groups"}
     */
    PythonDependencyFile withChangedDependency(String oldPackageName, String newPackageName, @Nullable String newVersion, @Nullable String scope, @Nullable String groupName);

    /**
     * Whether a requirement that {@link #withReplacedDependency} edits is of {@code packageName}.
     */
    boolean lists(String packageName);

    /**
     * Declare another package wherever this one is declared, with the markers of each declaration but not its extras.
     * A list or table that declares the new package already only drops the old one. A requirements file exported from
     * a whole environment gets the new package beside the old, which another package it lists may need.
     *
     * @param newPackageName null to remove the package
     * @param newVersion     null for any version
     * @param belowPython    declare the new package only for Pythons before this one, such as {@code 3.11}
     */
    default PythonDependencyFile withReplacedDependency(String packageName, @Nullable String newPackageName,
                                                        @Nullable String newVersion, @Nullable String belowPython) {
        return withRequirementEdit(RequirementEdit.replace(packageName, newPackageName, newVersion, belowPython));
    }

    /**
     * Declare another package beside each declaration of this one, for a project that still uses both.
     *
     * @param newVersion  null for any version
     * @param belowPython declare the new package only for Pythons before this one, such as {@code 3.11}
     */
    default PythonDependencyFile withDependencyBeside(String packageName, String newPackageName,
                                                      @Nullable String newVersion, @Nullable String belowPython) {
        return withRequirementEdit(RequirementEdit.addBeside(packageName, newPackageName, newVersion, belowPython));
    }

    /**
     * Limit each declaration of a package to Pythons before {@code belowPython}, such as {@code 3.11}.
     */
    default PythonDependencyFile withPythonBelow(String packageName, String belowPython) {
        return withRequirementEdit(RequirementEdit.limit(packageName, belowPython));
    }

    /**
     * Make an edit from {@link #withReplacedDependency}, {@link #withDependencyBeside} or {@link #withPythonBelow}.
     */
    PythonDependencyFile withRequirementEdit(RequirementEdit edit);

    /**
     * Add search result markers for vulnerable dependencies.
     *
     * @param packageMessages package name → vulnerability description message
     * @param scope           the scope to search in, or {@code null} to search all scopes
     * @param groupName       required for {@code "project.optional-dependencies"} or {@code "dependency-groups"}
     */
    PythonDependencyFile withDependencySearchMarkers(Map<String, String> packageMessages, @Nullable String scope, @Nullable String groupName, ExecutionContext ctx);

    /**
     * Rewrite a PEP 508 dependency spec with a new version constraint.
     * Changes only the version token, preserving the requirement's original
     * whitespace, extras, and environment marker; returns {@code spec} unchanged
     * when the version is already the target (ignoring formatting), so no edit is
     * made for a whitespace-only difference, or when the current constraint already
     * starts at or above it (see {@link PyProjectHelper#startsAtOrAbove}), so an
     * upgrade never lowers the minimum version. The version is normalized via
     * {@link PyProjectHelper#normalizeVersionConstraint(String)}, so both
     * {@code "2.31.0"} and {@code ">=2.31.0"} are accepted. One that it can't
     * normalize leaves {@code spec} unchanged.
     */
    static String rewritePep508Spec(String spec, String packageName, String newVersion) {
        int constraintStart = PythonDependency.constraintStart(spec, packageName);
        int semiIdx = spec.indexOf(';', constraintStart);
        String constraint = spec.substring(constraintStart, semiIdx >= 0 ? semiIdx : spec.length());
        String newConstraint = PyProjectHelper.normalizeVersionConstraint(newVersion);
        return newConstraint == null || PyProjectHelper.startsAtOrAbove(constraint, newVersion) ? spec :
                PythonDependency.withPep508Version(spec, packageName, newConstraint);
    }

    Pattern SINGLE_CLAUSE = Pattern.compile("(===|==|>=|<=|!=|~=|>|<)\\s*(\\S+)");

    /**
     * Look up a value in a map by normalizing the lookup key per PEP 503.
     * This allows callers to pass non-normalized package names.
     */
    static @Nullable String getByNormalizedName(Map<String, String> map, String name) {
        String normalized = PythonResolutionResult.normalizeName(name);
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (PythonResolutionResult.normalizeName(entry.getKey()).equals(normalized)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /**
     * Update the resolved dependency versions in a marker; see
     * {@link PythonResolutionLinker#updateResolvedVersions} for the contract.
     */
    static PythonResolutionResult updateResolvedVersions(
            PythonResolutionResult marker, Map<String, String> versionUpdates) {
        return PythonResolutionLinker.updateResolvedVersions(marker, versionUpdates);
    }

    class Matcher extends SimpleTraitMatcher<PythonDependencyFile> {
        private final RequirementsFile.Matcher reqMatcher = new RequirementsFile.Matcher();
        private final PyProjectFile.Matcher pyprojectMatcher = new PyProjectFile.Matcher();
        private final PipfileFile.Matcher pipfileMatcher = new PipfileFile.Matcher();
        private final SetupPyFile.Matcher setupPyMatcher = new SetupPyFile.Matcher();
        private final SetupCfgFile.Matcher setupCfgMatcher = new SetupCfgFile.Matcher();
        private final ToxIniFile.Matcher toxIniMatcher = new ToxIniFile.Matcher();
        private boolean everyFile;

        /**
         * Match every file that lists requirements, whether or not the parser resolved them, and those of setuptools
         * and tox too.
         */
        public Matcher everyFile() {
            everyFile = true;
            reqMatcher.unresolved();
            pyprojectMatcher.unresolved();
            pipfileMatcher.unresolved();
            return this;
        }

        @Override
        protected @Nullable PythonDependencyFile test(Cursor cursor) {
            PythonDependencyFile r = reqMatcher.test(cursor);
            if (r != null) {
                return r;
            }
            r = pyprojectMatcher.test(cursor);
            if (r != null) {
                return r;
            }
            r = pipfileMatcher.test(cursor);
            if (r != null || !everyFile) {
                return r;
            }
            r = setupPyMatcher.test(cursor);
            if (r != null) {
                return r;
            }
            r = setupCfgMatcher.test(cursor);
            return r != null ? r : toxIniMatcher.test(cursor);
        }
    }
}
