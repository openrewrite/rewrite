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
package org.openrewrite.python;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.PythonDependencyEdits;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifierSet;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;


import static java.util.Collections.singletonMap;
import static java.util.Objects.requireNonNull;

/**
 * Upgrade the version constraint for a dependency. Supports {@code pyproject.toml}
 * (with scope and group targeting), {@code requirements.txt}, and {@code Pipfile}.
 * The lock file is regenerated to reflect the change: uv.lock by invoking {@code uv}
 * when available, Pipfile.lock natively via the project's package index.
 */
@EqualsAndHashCode(callSuper = false)
@Value
public class UpgradeDependencyVersion extends ScanningRecipe<PythonDependencyEdits> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);
    transient PythonDependencyEditsDeclined editsDeclined = new PythonDependencyEditsDeclined(this);

    @Option(displayName = "Package name",
            description = "The PyPI package name to update.",
            example = "requests")
    String packageName;

    @Option(displayName = "New version",
            description = "The new PEP 508 version constraint (e.g., `>=2.31.0`).",
            example = ">=2.31.0")
    String newVersion;

    @Option(displayName = "Scope",
            description = "The dependency scope to update in. All scopes are searched by default.",
            example = "project.dependencies",
            required = false)
    @Nullable
    String scope;

    @Option(displayName = "Group name",
            description = "The group name, required when scope is `project.optional-dependencies`, `dependency-groups` or `tool.poetry.group`.",
            example = "dev",
            required = false)
    @Nullable
    String groupName;

    @Override
    public Validated<Object> validate() {
        Validated<Object> v = super.validate();
        if ("project.optional-dependencies".equals(scope) || "dependency-groups".equals(scope) || "tool.poetry.group".equals(scope)) {
            v = v.and(Validated.required("groupName", groupName));
        }
        return v.and(Validated.test("newVersion",
                "must be a PEP 440 version or version specifier", newVersion,
                nv -> nv != null && !nv.trim().isEmpty() && !"*".equals(nv.trim()) &&
                        PythonVersionSpecifierSet.parse(PyProjectHelper.normalizeVersionConstraint(nv)) != null));
    }

    @Override
    public String getDisplayName() {
        return "Upgrade Python dependency version";
    }

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s` to `%s`", packageName, newVersion);
    }

    @Override
    public String getDescription() {
        return "Upgrade the version constraint for a dependency. Supports `pyproject.toml` " +
                "(with scope/group targeting), `requirements.txt`, and `Pipfile`. " +
                "A constraint whose lowest admitted version is already at or above the new one is left unchanged. " +
                "For `pyproject.toml`, `uv.lock`, `poetry.lock`, and `pdm.lock` are regenerated natively without executing the package manager. " +
                "For `Pipfile`, `Pipfile.lock` is regenerated natively by consulting the project's " +
                "package index over the network. " +
                "Not safe to use as a precondition: consults the package index over the network and " +
                "publishes per-project state shared with other dependency recipes.";
    }

    @Override
    public PythonDependencyEdits getInitialValue(ExecutionContext ctx) {
        return new PythonDependencyEdits(this,
                PythonDependencyEdits.rows(lockRegenerationFailures, editsDeclined, packageName), this::decide);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(PythonDependencyEdits edits) {
        return edits.scanner();
    }

    private void decide(PythonDependencyEdits.Decision decision) {
        PythonResolutionResult.Dependency dep = PyProjectHelper.findDependencyInScope(
                decision.getManifest().getMarker(), packageName, scope, groupName);
        // the marker leaves Poetry's own tables out
        boolean inPoetryTable = decision.getManifest().declares(packageName, dep == null ? scope : "tool.poetry.dependencies",
                dep == null ? groupName : null);
        if (inPoetryTable ||
            dep != null && !requireNonNull(PyProjectHelper.normalizeVersionConstraint(newVersion)).equals(dep.getVersionConstraint())) {
            String why = decision.getManifest().whyNotUpgraded(packageName, newVersion, scope);
            if (why != null) {
                decision.decline(why);
            } else {
                decision.editManifest(m -> m.withUpgradedVersions(
                        singletonMap(PythonResolutionResult.normalizeName(packageName), newVersion), scope, groupName));
            }
        } else {
            decision.decline(decision.getManifest().whyNotEdited(packageName, scope, groupName));
        }
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(PythonDependencyEdits edits) {
        return edits.visitor();
    }

    @Override
    public boolean causesAnotherCycle() {
        return PythonDependencyEdits.needsAnotherCycle();
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        PythonDependencyEdits.reportUnresolvedDeferrals(ctx);
    }
}
