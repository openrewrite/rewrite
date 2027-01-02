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
import org.openrewrite.python.internal.PythonDependencyEdits;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;


/**
 * Change a dependency to a different package. Supports {@code pyproject.toml},
 * {@code requirements.txt}, and {@code Pipfile}. Searches all dependency scopes.
 * The lock file is regenerated to reflect the change: uv.lock by invoking {@code uv}
 * when available, Pipfile.lock natively via the project's package index.
 */
@EqualsAndHashCode(callSuper = false)
@Value
public class ChangeDependency extends ScanningRecipe<PythonDependencyEdits> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);
    transient PythonDependencyEditsDeclined editsDeclined = new PythonDependencyEditsDeclined(this);

    @Option(displayName = "Old package name",
            description = "The current PyPI package name to replace.",
            example = "requests")
    String oldPackageName;

    @Option(displayName = "New package name",
            description = "The new PyPI package name.",
            example = "httpx")
    String newPackageName;

    @Option(displayName = "New version",
            description = "Optional new PEP 508 version constraint. If not specified, the original version constraint is preserved.",
            example = ">=0.24.0",
            required = false)
    @Nullable
    String newVersion;

    @Override
    public String getDisplayName() {
        return "Change Python dependency";
    }

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s` to `%s`", oldPackageName, newPackageName);
    }

    @Override
    public String getDescription() {
        return "Change a dependency to a different package. Supports `pyproject.toml`, " +
                "`requirements.txt`, and `Pipfile`. Searches all dependency scopes. " +
                "For `pyproject.toml`, `uv.lock`, `poetry.lock`, and `pdm.lock` are regenerated natively without executing the package manager. " +
                "For `Pipfile`, `Pipfile.lock` is regenerated natively by consulting the project's " +
                "package index over the network. " +
                "Not safe to use as a precondition: consults the package index over the network and " +
                "publishes per-project state shared with other dependency recipes.";
    }

    @Override
    public PythonDependencyEdits getInitialValue(ExecutionContext ctx) {
        return new PythonDependencyEdits(this,
                PythonDependencyEdits.rows(lockRegenerationFailures, editsDeclined, newPackageName), this::decide);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(PythonDependencyEdits edits) {
        return edits.scanner();
    }

    private void decide(PythonDependencyEdits.Decision decision) {
        if (decision.getManifest().declares(oldPackageName, null, null)) {
            String why = decision.getManifest().whyNotDeclared(newPackageName, oldPackageName, null);
            if (why != null) {
                decision.decline(why);
            } else if (newVersion == null) {
                decision.editManifest(m -> m.withChangedDependency(oldPackageName, newPackageName, null, null, null));
            } else {
                decision.editManifest(newVersion,
                        (m, constraint) -> m.withChangedDependency(oldPackageName, newPackageName, constraint, null, null), null);
            }
        } else {
            decision.decline(decision.getManifest().whyNotEdited(oldPackageName, null, null));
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
