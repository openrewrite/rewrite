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
import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.python.internal.PythonDependencyEdits;
import org.openrewrite.python.table.PythonLockRegenerationFailures;

@EqualsAndHashCode(callSuper = false)
@Value
public class RegenerateLockFiles extends ScanningRecipe<PythonDependencyEdits> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);

    @Override
    public String getDisplayName() {
        return "Regenerate Python lock files";
    }

    @Override
    public String getDescription() {
        return "Regenerate the `uv.lock`, `poetry.lock`, `pdm.lock` or `Pipfile.lock` of each `pyproject.toml` or " +
                "`Pipfile` that an earlier recipe changed without regenerating it, natively and without executing the " +
                "package manager. A manifest counts as changed when what its package manager locks from it, such as its " +
                "dependencies and `requires-python`, differs from the start of the run; an edit of its formatting alone " +
                "is no change. Run it after recipes that edit a manifest directly. A lock that cannot be regenerated is " +
                "left as it is, with a warning and a row in the lock regeneration failures table. Not safe to use as a " +
                "precondition: consults the package index over the network and publishes per-project state shared with " +
                "other dependency recipes.";
    }

    @Override
    public PythonDependencyEdits getInitialValue(ExecutionContext ctx) {
        return PythonDependencyEdits.ofEarlierRecipes(this, lockRegenerationFailures);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(PythonDependencyEdits edits) {
        return edits.scanner();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(PythonDependencyEdits edits) {
        return edits.visitor();
    }

    @Override
    public boolean causesAnotherCycle() {
        return PythonDependencyEdits.deferredThisCycle();
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        PythonDependencyEdits.reportUnresolvedDeferrals(ctx);
    }
}
