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
import org.openrewrite.*;
import org.openrewrite.python.internal.PythonDependencyEdits;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.python.trait.PythonDependencyFile;

import java.util.function.BiFunction;


import static java.util.Collections.singletonMap;

/**
 * Pin a transitive dependency version using the strategy appropriate for the file type
 * and package manager. For {@code pyproject.toml}: uv uses
 * {@code [tool.uv].constraint-dependencies}, PDM uses {@code [tool.pdm.overrides]},
 * and other managers add a direct dependency. For {@code requirements.txt} and
 * {@code Pipfile}: appends the dependency. The lock file is regenerated to reflect the
 * change: uv.lock by invoking {@code uv} when available, Pipfile.lock natively via the
 * project's package index.
 */
@EqualsAndHashCode(callSuper = false)
@Value
public class UpgradeTransitiveDependencyVersion extends ScanningRecipe<PythonDependencyEdits> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);
    transient PythonDependencyEditsDeclined editsDeclined = new PythonDependencyEditsDeclined(this);

    @Option(displayName = "Package name",
            description = "The PyPI package name of the transitive dependency to pin.",
            example = "certifi")
    String packageName;

    @Option(displayName = "Version",
            description = "The PEP 508 version constraint (e.g., `>=2023.7.22`).",
            example = ">=2023.7.22")
    String version;

    @Override
    public String getDisplayName() {
        return "Upgrade transitive Python dependency version";
    }

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s` to `%s`", packageName, version);
    }

    @Override
    public String getDescription() {
        return "Pin a transitive dependency version using the strategy appropriate for the file type " +
                "and package manager. For `pyproject.toml`: uv uses `[tool.uv].constraint-dependencies`, " +
                "PDM uses `[tool.pdm.overrides]`, and other managers add a direct dependency. " +
                "For `requirements.txt` and `Pipfile`: appends the dependency. " +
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
        PythonResolutionResult marker = decision.getManifest().getMarker();
        if (marker.findDependency(packageName) != null) {
            return;
        }
        BiFunction<PythonDependencyFile, String, PythonDependencyFile> pin = (m, constraint) -> m.withPinnedTransitiveDependencies(
                singletonMap(PythonResolutionResult.normalizeName(packageName), constraint), null, null);
        // Poetry has no table for such pins, so the package becomes a dependency, which it must be needed for
        boolean inPoetryTable = decision.getManifest().addsToPoetryTable();
        if (marker.getResolvedDependency(packageName) != null ||
            marker.getPackageManager() != PythonResolutionResult.PackageManager.Uv && !inPoetryTable) {
            decision.editManifest(version, pin, decision.getManifest().whyNotDeclared(packageName, null, null));
        } else if (inPoetryTable && marker.getResolvedDependencies().isEmpty()) {
            decision.editManifestIfLocked(packageName, m -> pin.apply(m, version));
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
