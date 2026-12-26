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

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.python.search.UsesImport;
import org.openrewrite.python.internal.PythonDependencyEdits;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.python.trait.PythonDependencyFile;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static java.util.Collections.singleton;

/**
 * Remove a dependency from a Python project. Supports {@code pyproject.toml}
 * (with scope and group targeting), {@code requirements.txt}, and {@code Pipfile}.
 * The lock file is regenerated to reflect the change: uv.lock by invoking {@code uv}
 * when available, Pipfile.lock natively via the project's package index.
 */
@EqualsAndHashCode(callSuper = false)
@Value
public class RemoveDependency extends ScanningRecipe<RemoveDependency.Accumulator> {

    transient PythonLockRegenerationFailures lockRegenerationFailures = new PythonLockRegenerationFailures(this);
    transient PythonDependencyEditsDeclined editsDeclined = new PythonDependencyEditsDeclined(this);

    @Option(displayName = "Package name",
            description = "The PyPI package name to remove.",
            example = "requests")
    String packageName;

    @Option(displayName = "Scope",
            description = "The dependency scope to remove from. All scopes are searched by default.",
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

    @Option(displayName = "Unless importing",
            description = "Keep the dependency in a project where a Python source file still imports one of these " +
                    "modules, matched the way `org.openrewrite.python.search.UsesImport` matches it, so a submodule " +
                    "counts too. A file is attributed to the nearest dependency file above it that declares the " +
                    "package. Imports are read as they stand at the start of each cycle, so in a migration the " +
                    "dependency goes in the cycle after the last import of it is migrated. Name the modules the " +
                    "package provides, such as `async_timeout` for `async-timeout`. Leave unset to remove the " +
                    "dependency unconditionally.",
            example = "async_timeout",
            required = false)
    @Nullable
    List<String> unlessImporting;

    public RemoveDependency(String packageName, @Nullable String scope, @Nullable String groupName) {
        this(packageName, scope, groupName, null);
    }

    @JsonCreator
    public RemoveDependency(String packageName, @Nullable String scope, @Nullable String groupName,
                            @Nullable List<String> unlessImporting) {
        this.packageName = packageName;
        this.scope = scope;
        this.groupName = groupName;
        this.unlessImporting = unlessImporting;
    }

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
        return "Remove Python dependency";
    }

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s`", packageName);
    }

    @Override
    public String getDescription() {
        return "Remove a dependency from a Python project. Supports `pyproject.toml` " +
                "(with scope/group targeting), `requirements.txt`, and `Pipfile`. " +
                "When `unlessImporting` is set, a project whose Python sources still import one of those modules " +
                "keeps the dependency. " +
                "For `pyproject.toml`, `uv.lock`, `poetry.lock`, and `pdm.lock` are regenerated natively without executing the package manager. " +
                "For `Pipfile`, `Pipfile.lock` is regenerated natively by consulting the project's " +
                "package index over the network. " +
                "Not safe to use as a precondition: consults the package index over the network and " +
                "publishes per-project state shared with other dependency recipes.";
    }

    static class Accumulator {
        final PythonDependencyEdits edits;

        /**
         * The Python sources, as scanned, that import one of {@link RemoveDependency#unlessImporting}.
         */
        final Set<Path> filesImporting = new HashSet<>();

        /**
         * The directories of the dependency files that declare the package, and the subset of them kept for an
         * importing source. Resolved after scanning, since dependency files and sources arrive in no particular order.
         */
        final Set<Path> declaringDirs = new HashSet<>();
        @Nullable Set<Path> keptDirs;

        Accumulator(PythonDependencyEdits edits) {
            this.edits = edits;
        }

        Set<Path> keptDirs() {
            if (keptDirs == null) {
                keptDirs = new HashSet<>();
                for (Path file : filesImporting) {
                    for (Path dir = dirOf(file); ; dir = dirOf(dir)) {
                        if (declaringDirs.contains(dir)) {
                            keptDirs.add(dir);
                            break;
                        }
                        if (dir.toString().isEmpty()) {
                            break;
                        }
                    }
                }
            }
            return keptDirs;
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
            final List<TreeVisitor<?, ExecutionContext>> importing = importingVisitors();

            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sourceFile = (SourceFile) tree;
                Path sourcePath = sourceFile.getSourcePath();

                // `UsesImport` marks the file it matches, so a returned copy is the sighting.
                for (TreeVisitor<?, ExecutionContext> usesImport : importing) {
                    if (usesImport.isAcceptable(sourceFile, ctx) && usesImport.visit(tree, ctx) != tree) {
                        acc.filesImporting.add(sourcePath);
                        break;
                    }
                }

                acc.edits.scan(getCursor(), ctx);
                PythonDependencyFile file = matcher.get(getCursor()).orElse(null);
                if (file != null && declares(file)) {
                    acc.declaringDirs.add(dirOf(sourcePath));
                }
                return tree;
            }
        };
    }

    private List<TreeVisitor<?, ExecutionContext>> importingVisitors() {
        if (unlessImporting == null) {
            return Collections.emptyList();
        }
        List<TreeVisitor<?, ExecutionContext>> visitors = new ArrayList<>(unlessImporting.size());
        for (String module : unlessImporting) {
            if (!module.trim().isEmpty()) {
                visitors.add(new UsesImport(module.trim()).getVisitor());
            }
        }
        return visitors;
    }

    private boolean isKept(Accumulator acc, Path depsPath) {
        return !acc.filesImporting.isEmpty() && acc.keptDirs().contains(dirOf(depsPath));
    }

    private boolean declares(PythonDependencyFile file) {
        return file.declares(packageName, scope, groupName);
    }

    private void decide(PythonDependencyEdits.Decision decision) {
        if (declares(decision.getManifest())) {
            decision.editManifest(m -> m.withRemovedDependencies(singleton(packageName), scope, groupName));
        } else {
            decision.decline(decision.getManifest().whyNotEdited(packageName, scope, groupName));
        }
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Accumulator acc) {
        return acc.edits.visitor(manifest -> !isKept(acc, manifest));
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
