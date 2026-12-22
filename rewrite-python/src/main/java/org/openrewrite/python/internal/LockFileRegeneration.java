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
package org.openrewrite.python.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.python.internal.pdmlock.PdmLockEngine;
import org.openrewrite.python.internal.pdmlock.PdmProjection;
import org.openrewrite.python.internal.pipfilelock.PipenvLockEngine;
import org.openrewrite.python.internal.pipfilelock.PipfileProjection;
import org.openrewrite.python.internal.poetrylock.PoetryLockEngine;
import org.openrewrite.python.internal.poetrylock.PoetryProjection;
import org.openrewrite.python.internal.uvlock.UvLockEngine;
import org.openrewrite.python.internal.uvlock.UvProjection;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.Map;

import static java.util.Collections.emptyMap;

/**
 * Regenerates a lock file from an edited dependencies file. Both {@code uv}
 * ({@link #UV}) and {@code pipenv} ({@link #PIPENV}) projects regenerate their lock
 * natively, without executing the package manager: the existing lock is updated in
 * place by consulting the project's package index over the network.
 */
public abstract class LockFileRegeneration {

    public static final LockFileRegeneration UV = new NativeUv();

    public static final LockFileRegeneration PIPENV = new NativePipenv();

    public static final LockFileRegeneration POETRY = new NativePoetry();

    public static final LockFileRegeneration PDM = new NativePdm();

    public static @Nullable LockFileRegeneration forPackageManager(@Nullable PackageManager pm) {
        if (pm == null) {
            return null;
        }
        switch (pm) {
            case Uv:
                return UV;
            case Pipenv:
                return PIPENV;
            case Poetry:
                return POETRY;
            case Pdm:
                return PDM;
            default:
                return null;
        }
    }

    public enum Reason {
        INDEX_UNREACHABLE,
        AUTH_FAILED,
        PACKAGE_NOT_FOUND,
        DYNAMIC_SDIST_METADATA,
        PIN_EXCLUDED_BY_PYTHON,
        UNSUPPORTED_ENTRY_TYPE,
        RESOLUTION_REQUIRED,
        RESOLUTION_CONFLICT,
        HASH_UNAVAILABLE,
        MALFORMED_MANIFEST,
        MALFORMED_LOCK
    }

    /**
     * Whose verdict a failure is. Set where the failure is found, since one {@link Reason} can fall under either:
     * {@code RESOLUTION_REQUIRED} is both an edit this engine can't resolve and a lock that was already stale.
     */
    public enum Kind {
        /**
         * The engine can't reproduce what the package manager would write.
         */
        CANNOT_KNOW,

        /**
         * The package manager's own verdict on the edit or the lock: an error of its own, or a lock it would discard
         * and resolve again, such as one already out of date with its manifest before the edit.
         */
        PM_REJECTS
    }

    @Value
    public static class Failure {
        Kind kind;
        Reason reason;
        @Nullable String packageName;
        @Nullable String indexUrl;
        String detail;
    }

    @Value
    public static class Result {
        boolean success;
        @Nullable String lockFileContent;
        @Nullable String errorMessage;
        @Nullable Failure failure;

        /**
         * Notes accompanying a successful regeneration, e.g. orphaned transitive
         * entries retained after a removal.
         */
        @Nullable String detail;

        public static Result success(String lockFileContent) {
            return new Result(true, lockFileContent, null, null, null);
        }

        public static Result success(String lockFileContent, @Nullable String detail) {
            return new Result(true, lockFileContent, null, null, detail);
        }

        public static Result failure(String errorMessage) {
            return new Result(false, null, errorMessage, null, null);
        }

        public static Result failure(Failure failure) {
            StringBuilder message = new StringBuilder(failure.getReason().toString());
            if (failure.getPackageName() != null) {
                message.append(" [").append(failure.getPackageName()).append(']');
            }
            message.append(": ").append(failure.getDetail());
            return new Result(false, null, message.toString(), failure, null);
        }
    }

    static PythonLockRegenerationFailures.Row failureRow(Path manifest, Failure failure, @Nullable String defaultPackageName) {
        return new PythonLockRegenerationFailures.Row(manifest.toString(),
                failure.getPackageName() != null ? failure.getPackageName() : defaultPackageName,
                failure.getKind().toString(), failure.getReason().toString(), failure.getDetail());
    }

    /**
     * What this engine reads from {@code manifest}.
     */
    abstract LockInputs<?> inputs(Toml.Document manifest);

    /**
     * Regenerate the lock from what {@link #inputs} read from its manifest.
     *
     * @param original the manifest before the edit, so that drift the edit did not cause is left as it is
     */
    abstract Result regenerate(LockInputs<?> edited, LockInputs<?> original, String existingLockContent, ExecutionContext ctx);

    /**
     * Insert a data table row describing a failed regeneration, mapping the
     * structured {@link Failure} when present and falling back to the plain
     * error message (and the recipe's target package) otherwise.
     */
    public static void insertFailureRow(ExecutionContext ctx, PythonLockRegenerationFailures table,
                                        Path depsPath, Result result, @Nullable String defaultPackageName) {
        Failure failure = result.getFailure();
        table.insertRow(ctx, new PythonLockRegenerationFailures.Row(
                depsPath.toString(),
                failure != null && failure.getPackageName() != null ? failure.getPackageName() : defaultPackageName,
                failure != null ? failure.getKind().toString() : null,
                failure != null ? failure.getReason().toString() : null,
                failure != null ? failure.getDetail() : String.valueOf(result.getErrorMessage())));
    }

    public final Result regenerate(String dependenciesContent, @Nullable String existingLockContent, ExecutionContext ctx) {
        return regenerate(dependenciesContent, null, existingLockContent, emptyMap(), ctx);
    }

    public final Result regenerate(String dependenciesContent, @Nullable String originalDependenciesContent,
                                   @Nullable String existingLockContent, ExecutionContext ctx) {
        return regenerate(dependenciesContent, originalDependenciesContent, existingLockContent,
                emptyMap(), ctx);
    }

    /**
     * Regenerate the lock file from the given dependencies content.
     * When an existing lock file is provided a minimal update is performed
     * rather than re-resolving every dependency from scratch.
     *
     * @param dependenciesContent         the dependencies-file content to lock
     * @param originalDependenciesContent the pre-edit dependencies-file content, or {@code null}.
     *                                    When provided, engines that support it reconcile only the
     *                                    packages the edit actually changed, leaving pre-existing
     *                                    drift in untouched packages as-is instead of aborting
     * @param existingLockContent         the current lock file content, or {@code null}
     * @param environment                 ignored; retained for API compatibility with the
     *                                    former shell-out implementation. Environment-style
     *                                    proxy/index configuration has no effect on the
     *                                    native engines; use {@code ctx} instead
     * @param ctx                         supplies the HTTP transport (proxy included) via
     *                                    {@link org.openrewrite.HttpSenderExecutionContextView}
     *                                    and host-configured package indexes/credentials via
     *                                    {@link org.openrewrite.python.PythonExecutionContextView}
     * @return a result containing the new lock file content, or a failure
     */
    public abstract Result regenerate(String dependenciesContent, @Nullable String originalDependenciesContent,
                                      @Nullable String existingLockContent, Map<String, String> environment,
                                      ExecutionContext ctx);

    private static final class NativePipenv extends LockFileRegeneration {
        @Override
        LockInputs<?> inputs(Toml.Document manifest) {
            return PipenvLockEngine.inputs(manifest);
        }

        @Override
        @SuppressWarnings("unchecked")
        Result regenerate(LockInputs<?> edited, LockInputs<?> original, String existingLockContent, ExecutionContext ctx) {
            return PipenvLockEngine.regenerate((LockInputs<PipfileProjection>) edited, (LockInputs<PipfileProjection>) original, existingLockContent, ctx);
        }

        @Override
        public Result regenerate(String dependenciesContent, @Nullable String originalDependenciesContent,
                                 @Nullable String existingLockContent, Map<String, String> environment,
                                 ExecutionContext ctx) {
            return PipenvLockEngine.regenerate(dependenciesContent, originalDependenciesContent,
                    existingLockContent, ctx);
        }
    }

    private static final class NativeUv extends LockFileRegeneration {
        @Override
        LockInputs<?> inputs(Toml.Document manifest) {
            return UvLockEngine.inputs(manifest);
        }

        @Override
        @SuppressWarnings("unchecked")
        Result regenerate(LockInputs<?> edited, LockInputs<?> original, String existingLockContent, ExecutionContext ctx) {
            return UvLockEngine.regenerate((LockInputs<UvProjection>) edited, (LockInputs<UvProjection>) original, existingLockContent, ctx);
        }

        @Override
        public Result regenerate(String dependenciesContent, @Nullable String originalDependenciesContent,
                                 @Nullable String existingLockContent, Map<String, String> environment,
                                 ExecutionContext ctx) {
            // no original: the text alone doesn't tell a lock stale before the run from one an earlier recipe outdated
            return UvLockEngine.regenerate(dependenciesContent, existingLockContent, ctx);
        }
    }

    private static final class NativePoetry extends LockFileRegeneration {
        @Override
        LockInputs<?> inputs(Toml.Document manifest) {
            return PoetryLockEngine.inputs(manifest);
        }

        @Override
        @SuppressWarnings("unchecked")
        Result regenerate(LockInputs<?> edited, LockInputs<?> original, String existingLockContent, ExecutionContext ctx) {
            return PoetryLockEngine.regenerate((LockInputs<PoetryProjection>) edited, (LockInputs<PoetryProjection>) original, existingLockContent, ctx);
        }

        @Override
        public Result regenerate(String dependenciesContent, @Nullable String originalDependenciesContent,
                                 @Nullable String existingLockContent, Map<String, String> environment,
                                 ExecutionContext ctx) {
            return PoetryLockEngine.regenerate(dependenciesContent, originalDependenciesContent,
                    existingLockContent, ctx);
        }
    }

    private static final class NativePdm extends LockFileRegeneration {
        @Override
        LockInputs<?> inputs(Toml.Document manifest) {
            return PdmLockEngine.inputs(manifest);
        }

        @Override
        @SuppressWarnings("unchecked")
        Result regenerate(LockInputs<?> edited, LockInputs<?> original, String existingLockContent, ExecutionContext ctx) {
            return PdmLockEngine.regenerate((LockInputs<PdmProjection>) edited, (LockInputs<PdmProjection>) original, existingLockContent, ctx);
        }

        @Override
        public Result regenerate(String dependenciesContent, @Nullable String originalDependenciesContent,
                                 @Nullable String existingLockContent, Map<String, String> environment,
                                 ExecutionContext ctx) {
            return PdmLockEngine.regenerate(dependenciesContent, originalDependenciesContent,
                    existingLockContent, ctx);
        }
    }
}
