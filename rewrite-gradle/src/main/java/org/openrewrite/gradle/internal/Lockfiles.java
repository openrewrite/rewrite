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
import org.openrewrite.TreeVisitor;
import org.openrewrite.scheduling.RecipeRunCycle;

import java.nio.file.Path;
import java.util.function.Supplier;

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
     * Call this for every file scanned.
     *
     * @param editor What the recipe edits files with.
     */
    public static void scan(SourceFile file, Supplier<TreeVisitor<?, ExecutionContext>> editor, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        if (plan != null) {
            plan.scanLocking(file, editor);
        }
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
     * @return What the recipe leaves of a file that it must not edit, such as a lockfile, or null if it can edit the file.
     */
    public static @Nullable SourceFile leave(SourceFile file, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan == null ? null : plan.leftByLocking(file, ctx);
    }

    /**
     * Call this with every file the recipe has edited.
     */
    public static SourceFile check(SourceFile before, SourceFile after, ExecutionContext ctx) {
        DependencyPlan plan = plan(ctx);
        return plan == null ? after : plan.checkLocking(before, after);
    }
}
