/*
 * Copyright 2027 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.gradle.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.scheduling.RecipeRunCycle;

import java.nio.file.Path;
import java.util.Set;
import java.util.function.Supplier;

import static java.util.Collections.emptySet;

/**
 * Updates lockfiles through the run's {@link DependencyPlan}, for recipes that change dependencies. The plan comes from
 * the host, which can be older than the recipe. Such a host leaves lockfiles alone.
 */
public final class Lockfiles {
    private static final boolean SUPPORTED = isSupported();

    private Lockfiles() {
    }

    private static boolean isSupported() {
        try {
            // Released together with what the plan does for lockfiles
            RecipeRunCycle.class.getMethod("getSourceFile", Path.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static @Nullable DependencyPlan plan(ExecutionContext ctx) {
        return SUPPORTED ? DependencyPlan.current(ctx) : null;
    }

    public static boolean isLockfile(Path path) {
        return SUPPORTED && DependencyPlan.isLockfile(path);
    }

    /**
     * @param scanner What the recipe scans files with.
     * @param editor  What the recipe edits files with. Must not hold on to a file or the scanner.
     * @return A scanner that also takes note of lockfiles and the builds they are part of.
     */
    public static TreeVisitor<?, ExecutionContext> scanner(TreeVisitor<?, ExecutionContext> scanner,
                                                           Supplier<TreeVisitor<?, ExecutionContext>> editor) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    SourceFile file = (SourceFile) tree;
                    DependencyPlan plan = plan(ctx);
                    if (plan != null) {
                        plan.scanLocking(file, editor);
                    }
                    if (!isLockfile(file.getSourcePath()) && scanner.isAcceptable(file, ctx)) {
                        scanner.visit(file, ctx);
                    }
                }
                return tree;
            }
        };
    }

    /**
     * Call this from {@code generate}.
     */
    public static void update(ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        if (plan != null) {
            plan.updateLockfiles(ctx);
        }
    }

    /**
     * Say that the recipe can't tell what its edit does to the dependencies of a project, so that no lockfile can follow it.
     */
    public static void unknown(Throwable why, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        if (plan != null) {
            plan.unknown(why);
        }
    }

    /**
     * Say the same of the classpath of a build or settings script.
     */
    public static void unknownClasspath(Throwable why, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        if (plan != null) {
            plan.unknownClasspath(why);
        }
    }

    /**
     * @return Whether the classpath of a build or settings script has a lockfile.
     */
    public static boolean isClasspathLocked(SourceFile script, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan != null && plan.isClasspathLocked(script.getSourcePath());
    }

    /**
     * @return Whether it matters now if an edit's effect on the dependencies is {@link #unknown}.
     */
    public static boolean isWorkingOut(ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan != null && plan.isWorkingOut();
    }

    /**
     * @return Whether a file of the build writes the name of a dependency. If not, it comes from a plugin.
     */
    public static boolean isWritten(String artifactId, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan == null || plan.isWritten(artifactId);
    }

    /**
     * @return The versions that the build sets for the tool that an artifact is part of, such as with {@code toolVersion}.
     * One that isn't written as text is empty.
     */
    public static Set<String> toolVersions(String artifactId, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan == null ? emptySet() : plan.getToolVersions(artifactId);
    }

    /**
     * @return Whether the build fails for a configuration that it locks but that the lockfile doesn't have.
     */
    public static boolean isStrict(ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan != null && plan.isLockingStrict();
    }

    /**
     * @param editor What the recipe edits files with.
     * @return A visitor that also updates lockfiles, and leaves builds alone whose lockfiles can't be updated.
     */
    public static TreeVisitor<?, ExecutionContext> editor(TreeVisitor<?, ExecutionContext> editor) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile file, ExecutionContext ctx) {
                return isLockfile(file.getSourcePath()) || editor.isAcceptable(file, ctx);
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                DependencyPlan plan = tree instanceof SourceFile ? plan(ctx) : null;
                return plan == null ? editor.visit(tree, ctx) : plan.edit((SourceFile) tree, editor, ctx);
            }
        };
    }
}
