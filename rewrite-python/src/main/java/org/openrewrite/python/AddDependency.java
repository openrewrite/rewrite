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
import org.openrewrite.python.search.UsesImport;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.python.trait.PythonDependencyFile;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashSet;
import java.util.Set;

import static java.util.Collections.singletonMap;

/**
 * Add a dependency to a Python project. Supports {@code pyproject.toml}
 * (with scope and group targeting), {@code requirements.txt}, and {@code Pipfile}.
 * The lock file is regenerated to reflect the change: uv.lock by invoking {@code uv}
 * when available, Pipfile.lock natively via the project's package index.
 */
@EqualsAndHashCode(callSuper = false)
@Value
public class AddDependency extends ScanningRecipe<AddDependency.Accumulator> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);
    transient PythonDependencyEditsDeclined editsDeclined = new PythonDependencyEditsDeclined(this);

    @Option(displayName = "Package name",
            description = "The PyPI package name to add.",
            example = "requests")
    String packageName;

    @Option(displayName = "Version",
            description = "The PEP 508 version constraint (e.g., `>=2.28.0`).",
            example = ">=2.28.0",
            required = false)
    @Nullable
    String version;

    @Option(displayName = "Scope",
            description = "The dependency scope to add to. For pyproject.toml this targets a specific TOML section. " +
                    "For requirements files, `null` matches all files, empty string matches only `requirements.txt`, " +
                    "and a value like `dev` matches `requirements-dev.txt`. Defaults to `project.dependencies`, or to " +
                    "`tool.poetry.dependencies` in a project that Poetry takes them from.",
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

    @Option(displayName = "Only if using",
            description = "Only add the dependency to a project when one of its Python source files imports " +
                    "this module, matched the way `org.openrewrite.python.search.UsesImport` matches it. " +
                    "A file belongs to the project of its nearest enclosing dependency file. " +
                    "Imports are read as they stand at the start of the recipe run, so in a migration name the " +
                    "module being migrated away from. Leave unset to add the dependency unconditionally.",
            example = "tenacity",
            required = false)
    @Nullable
    String onlyIfUsing;

    @Override
    public Validated<Object> validate() {
        Validated<Object> v = super.validate();
        if ("project.optional-dependencies".equals(scope) || "dependency-groups".equals(scope) || "tool.poetry.group".equals(scope)) {
            v = v.and(Validated.required("groupName", groupName));
        }
        return v;
    }

    @Override
    public String getDisplayName() {
        return "Add Python dependency";
    }

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s`", packageName);
    }

    @Override
    public String getDescription() {
        return "Add a dependency to a Python project. Supports `pyproject.toml` " +
                "(with scope/group targeting), `requirements.txt`, and `Pipfile`. " +
                "When `onlyIfUsing` is set, the dependency is added only to projects with a Python file " +
                "that imports that module. " +
                "For `pyproject.toml`, `uv.lock`, `poetry.lock`, and `pdm.lock` are regenerated natively without executing the package manager. " +
                "For `Pipfile`, `Pipfile.lock` is regenerated natively by consulting the project's " +
                "package index over the network. " +
                "Not safe to use as a precondition: consults the package index over the network and " +
                "publishes per-project state shared with other dependency recipes.";
    }

    static class Accumulator {
        final PythonDependencyEdits edits;
        final Set<Path> projectDirs = new HashSet<>();
        final Set<Path> filesUsing = new HashSet<>();
        @Nullable Set<Path> projectDirsUsing;

        Accumulator(PythonDependencyEdits edits) {
            this.edits = edits;
        }

        /**
         * Directories of the dependency files whose projects import {@link AddDependency#onlyIfUsing}.
         * Resolved after scanning, since dependency files and sources arrive in no particular order.
         */
        Set<Path> projectDirsUsing() {
            if (projectDirsUsing == null) {
                projectDirsUsing = new HashSet<>();
                for (Path file : filesUsing) {
                    for (Path dir = dirOf(file); ; dir = dirOf(dir)) {
                        if (projectDirs.contains(dir)) {
                            projectDirsUsing.add(dir);
                            break;
                        }
                        if (dir.toString().isEmpty()) {
                            break;
                        }
                    }
                }
            }
            return projectDirsUsing;
        }
    }

    private static Path dirOf(Path file) {
        Path parent = file.getParent();
        return parent == null ? Paths.get("") : parent;
    }

    @Override
    public Accumulator getInitialValue(ExecutionContext ctx) {
        return new Accumulator(new PythonDependencyEdits(this,
                PythonDependencyEdits.rows(lockRegenerationFailures, editsDeclined, packageName), this::decide));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Accumulator acc) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            final PythonDependencyFile.Matcher matcher = new PythonDependencyFile.Matcher();
            final TreeVisitor<?, ExecutionContext> usesImport =
                    onlyIfUsing == null ? null : new UsesImport(onlyIfUsing).getVisitor();

            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Path sourcePath = sourceFile.getSourcePath();

                // `UsesImport` marks the file it matches, so a returned copy is the sighting.
                if (usesImport != null && usesImport.isAcceptable(sourceFile, ctx) && usesImport.visit(tree, ctx) != tree) {
                    acc.filesUsing.add(sourcePath);
                }

                acc.edits.scan(getCursor(), ctx);
                PythonDependencyFile file = matcher.get(getCursor()).orElse(null);
                if (file != null) {
                    acc.projectDirs.add(dirOf(sourcePath));
                }
                return tree;
            }
        };
    }

    private boolean isUsing(Accumulator acc, Path depsPath) {
        return onlyIfUsing == null || acc.projectDirsUsing().contains(dirOf(depsPath)) || acc.edits.leftEarlier(depsPath);
    }

    private void decide(PythonDependencyEdits.Decision decision) {
        if (!decision.getManifest().declares(packageName, scope, groupName) &&
            decision.getManifest().whyNotEdited(packageName, scope, groupName) == null) {
            String why = decision.getManifest().whyNotDeclared(packageName, null, scope);
            decision.editManifest(version != null ? version : "",
                    (m, constraint) -> m.withAddedDependencies(singletonMap(packageName, constraint), scope, groupName),
                    why != null ? why : decision.getManifest().whyNotAdded(scope, groupName));
        }
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return acc.edits.visitor(manifest -> isUsing(acc, manifest));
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
