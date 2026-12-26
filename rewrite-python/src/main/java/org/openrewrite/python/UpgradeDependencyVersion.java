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
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Markup;
import org.openrewrite.python.internal.LockFileRegeneration;
import org.openrewrite.python.internal.PyProjectHelper;
import org.openrewrite.python.internal.SetuptoolsRequirements;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifierSet;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.python.trait.PythonDependencyFile;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static java.util.Collections.singletonMap;

/**
 * Upgrade the version constraint for a dependency. Supports {@code pyproject.toml}
 * (with scope and group targeting), {@code requirements.txt}, {@code Pipfile}, and the
 * requirement lists of {@code setup.cfg} and {@code setup.py} (see {@link SetuptoolsRequirements}).
 * The lock file is regenerated to reflect the change: uv.lock by invoking {@code uv}
 * when available, Pipfile.lock natively via the project's package index.
 */
@EqualsAndHashCode(callSuper = false)
@Value
public class UpgradeDependencyVersion extends ScanningRecipe<UpgradeDependencyVersion.Accumulator> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);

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
            description = "The group name, required when scope is `project.optional-dependencies` or `dependency-groups`.",
            example = "dev",
            required = false)
    @Nullable
    String groupName;

    @Override
    public Validated<Object> validate() {
        Validated<Object> v = super.validate();
        if ("project.optional-dependencies".equals(scope) || "dependency-groups".equals(scope)) {
            v = v.and(Validated.required("groupName", groupName));
        }
        return v.and(Validated.test("newVersion",
                "must be a PEP 440 version or version specifier", newVersion,
                nv -> nv != null && !nv.trim().isEmpty() &&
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
                "(with scope/group targeting), `requirements.txt`, `Pipfile`, and the `install_requires`, " +
                "`extras_require`, `setup_requires` and `tests_require` lists of `setup.cfg` and of " +
                "the `setup()` call in `setup.py`. " +
                "A constraint whose lowest admitted version is already at or above the new one is left unchanged. " +
                "For `pyproject.toml`, `uv.lock`, `poetry.lock`, and `pdm.lock` are regenerated natively without executing the package manager. " +
                "For `Pipfile`, `Pipfile.lock` is regenerated natively by consulting the project's " +
                "package index over the network. " +
                "Not safe to use as a precondition: consults the package index over the network and " +
                "publishes per-project state shared with other dependency recipes.";
    }

    static class Accumulator {
        final Map<Path, ProjectState> projects = new HashMap<>();
        final Map<Path, Path> lockToDeps = new HashMap<>();
    }

    static class ProjectState {
        /**
         * The edit of the deps file as scanned, used when its lock file is visited first.
         */
        PyProjectHelper.@Nullable DepsEdit capturedEdit;
        @Nullable String capturedLockContent;
        boolean computed;
        LockFileRegeneration.@Nullable Result regenResult;
        boolean failureRecorded;
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            final PythonDependencyFile.Matcher matcher = new PythonDependencyFile.Matcher();

            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Path sourcePath = sourceFile.getSourcePath();

                if (tree instanceof Toml.Document && sourcePath.endsWith("uv.lock")) {
                    Path depsPath = PyProjectHelper.correspondingPyprojectPath(sourcePath);
                    ProjectState ps = acc.projects.computeIfAbsent(depsPath, k -> new ProjectState());
                    ps.capturedLockContent = ((Toml.Document) tree).printAll();
                    acc.lockToDeps.put(sourcePath, depsPath);
                    return tree;
                }
                if (tree instanceof Toml.Document && sourcePath.endsWith("poetry.lock")) {
                    Path depsPath = PyProjectHelper.correspondingPyprojectPath(sourcePath);
                    ProjectState ps = acc.projects.computeIfAbsent(depsPath, k -> new ProjectState());
                    ps.capturedLockContent = ((Toml.Document) tree).printAll();
                    acc.lockToDeps.put(sourcePath, depsPath);
                    return tree;
                }
                if (tree instanceof Toml.Document && sourcePath.endsWith("pdm.lock")) {
                    Path depsPath = PyProjectHelper.correspondingPyprojectPath(sourcePath);
                    ProjectState ps = acc.projects.computeIfAbsent(depsPath, k -> new ProjectState());
                    ps.capturedLockContent = ((Toml.Document) tree).printAll();
                    acc.lockToDeps.put(sourcePath, depsPath);
                    return tree;
                }
                if (tree instanceof Json.Document && sourcePath.endsWith("Pipfile.lock")) {
                    Path depsPath = PyProjectHelper.correspondingPipfilePath(sourcePath);
                    ProjectState ps = acc.projects.computeIfAbsent(depsPath, k -> new ProjectState());
                    ps.capturedLockContent = ((Json.Document) tree).printAll();
                    acc.lockToDeps.put(sourcePath, depsPath);
                    return tree;
                }

                PythonDependencyFile trait = matcher.get(getCursor()).orElse(null);
                if (trait != null) {
                    ProjectState ps = acc.projects.computeIfAbsent(sourcePath, k -> new ProjectState());
                    ps.capturedEdit = matchesUpgrade(trait) ?
                            PyProjectHelper.DepsEdit.of(trait, upgrade()) : null;
                }
                return tree;
            }
        };
    }

    private boolean matchesUpgrade(PythonDependencyFile trait) {
        PythonResolutionResult.Dependency dep = PyProjectHelper.findDependencyInScope(
                trait.getMarker(), packageName, scope, groupName);
        return dep != null && !PyProjectHelper.normalizeVersionConstraint(newVersion)
                .equals(dep.getVersionConstraint());
    }

    private Function<PythonDependencyFile, PythonDependencyFile> upgrade() {
        Map<String, String> upgrades = singletonMap(
                PythonResolutionResult.normalizeName(packageName), newVersion);
        return t -> t.withUpgradedVersions(upgrades, scope, groupName);
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            final PythonDependencyFile.Matcher matcher = new PythonDependencyFile.Matcher();

            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Path sourcePath = sourceFile.getSourcePath();

                if (SetuptoolsRequirements.isSetupCfg(sourceFile) || SetuptoolsRequirements.isSetupPy(sourceFile)) {
                    // setuptools metadata has no lock file to regenerate
                    return SetuptoolsRequirements.withUpgradedVersions(sourceFile,
                            singletonMap(PythonResolutionResult.normalizeName(packageName), newVersion), scope, groupName,
                            getCursor().getParentOrThrow(), ctx);
                }

                ProjectState ps = acc.projects.get(sourcePath);
                if (ps != null) {
                    PythonDependencyFile trait = matcher.get(getCursor()).orElse(null);
                    SourceFile modified = trait != null && (ps.computed || matchesUpgrade(trait)) ?
                            edit(ps, trait, ctx) : null;
                    if (modified != null) {
                        SourceFile out = modified;
                        if (ps.regenResult != null && !ps.regenResult.isSuccess()) {
                            recordFailure(ctx, ps, sourcePath);
                            out = Markup.warn(out, new RuntimeException(
                                    "lock regeneration failed: " + ps.regenResult.getErrorMessage()));
                        }
                        PyProjectHelper.putLiveDeps(ctx, sourcePath, modified.printAll(), ps.regenResult);
                        return out;
                    }
                }

                Path depsPath = acc.lockToDeps.get(sourcePath);
                if (depsPath == null) {
                    return tree;
                }
                ProjectState lockPs = acc.projects.get(depsPath);
                if (lockPs == null) {
                    return tree;
                }
                if (!lockPs.computed) {
                    PyProjectHelper.DepsEdit depsEdit = lockPs.capturedEdit;
                    SourceFile depsTree = PyProjectHelper.getLiveDepsTree(ctx, depsPath);
                    if (depsTree != null) {
                        Cursor synth = new Cursor(new Cursor(null, Cursor.ROOT_VALUE), depsTree);
                        PythonDependencyFile trait = matcher.get(synth).orElse(null);
                        depsEdit = trait != null && matchesUpgrade(trait) ?
                                PyProjectHelper.DepsEdit.of(trait, upgrade()) : null;
                    }
                    if (depsEdit != null) {
                        lockPs.computed = true;
                        lockPs.regenResult = depsEdit.regenerate(lockPs.capturedLockContent, ctx);
                        PyProjectHelper.putLiveDeps(ctx, depsPath, depsEdit.getModifiedContent(), lockPs.regenResult);
                    }
                }
                if (lockPs.regenResult != null) {
                    if (lockPs.regenResult.isSuccess()) {
                        String lockContent = lockPs.regenResult.getLockFileContent();
                        if (tree instanceof Toml.Document) {
                            return PyProjectHelper.reparseToml((Toml.Document) tree, lockContent);
                        }
                        if (tree instanceof Json.Document) {
                            return PyProjectHelper.reparseJson((Json.Document) tree, lockContent);
                        }
                    } else {
                        recordFailure(ctx, lockPs, depsPath);
                        return Markup.warn(sourceFile, new RuntimeException(
                                "lock regeneration failed: " + lockPs.regenResult.getErrorMessage()));
                    }
                }
                return tree;
            }

            private @Nullable SourceFile edit(ProjectState ps, PythonDependencyFile trait, ExecutionContext ctx) {
                if (ps.computed) {
                    return PyProjectHelper.edit(trait, upgrade(), ps.regenResult);
                }
                PyProjectHelper.EditAndRegenerateResult r =
                        PyProjectHelper.editAndRegenerate(trait, upgrade(), ps.capturedLockContent, ctx);
                if (r.isChanged()) {
                    ps.computed = true;
                    ps.regenResult = r.getRegenResult();
                }
                return r.getModifiedDepsFile();
            }
        };
    }

    private void recordFailure(ExecutionContext ctx, ProjectState ps, Path depsPath) {
        if (ps.failureRecorded || ps.regenResult == null) {
            return;
        }
        ps.failureRecorded = true;
        LockFileRegeneration.insertFailureRow(ctx, lockRegenerationFailures, depsPath, ps.regenResult, packageName);
    }

}
