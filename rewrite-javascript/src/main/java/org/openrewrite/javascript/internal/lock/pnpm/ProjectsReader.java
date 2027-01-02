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
package org.openrewrite.javascript.internal.lock.pnpm;

import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.Host;
import org.openrewrite.javascript.internal.lock.RootRelativePath;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * Port of @pnpm/workspace.projects-reader src/index.ts (pnpm 11.28.13): the check of each workspace project's engines
 * that {@code findWorkspaceProjects} makes, and the Node.js version it makes it against.
 */
@RequiredArgsConstructor
final class ProjectsReader {
    private final PnpmOptions options;
    private final Host host;

    /**
     * The directory of the lock the install writes, and the lock file of a directory, null without one.
     */
    private final String lockDir;
    private final Function<String, EnvLockfile.@Nullable OnDisk> lockFileOf;

    private final Map<String, @Nullable LockfileObject> lockfiles = new HashMap<>();

    void projectsAreInstallable(List<Verification.Project> projects) {
        Verification.Project root = null;
        for (Verification.Project project : projects) {
            if (project.getRootDir().equals(Main.WORKSPACE_DIR)) {
                root = project;
            }
        }
        for (Verification.Project project : projects) {
            PnpmError error = projectError(project, root);
            if (error != null) {
                throw error;
            }
        }
    }

    private @Nullable PnpmError projectError(Verification.Project project, Verification.@Nullable Project root) {
        PnpmRelease release = options.getRelease();
        Object nodeVersion = options.getNodeVersion();
        PnpmError error = projectError(project, nodeVersion);
        if (nodeVersion != null && !options.isNodeVersionFromEnginesRuntime() ||
            !Js.truthy(ResolveDependencies.asMap(project.getManifest().get("engines")).get("node"))) {
            return error;
        }
        String own = NodeVersionFromEnginesRuntime.getDownloadedNodeVersionFromEnginesRuntime(project.getManifest(),
                runtimeOnFail(), release);
        PnpmError ownError = own == null ? error : projectError(project, own);
        if (!same(error, ownError) && release.checksAProjectAgainstItsOwnRuntime()) {
            error = ownError;
        }
        Object linked = linkedNodeVersion(project, root);
        PnpmError linkedError = projectError(project, linked == null ? nodeVersion : linked);
        return same(error, linkedError) || !release.checksAProjectAgainstItsLockedRuntime() ? error : linkedError;
    }

    private @Nullable PnpmError projectError(Verification.Project project, @Nullable Object nodeVersion) {
        try {
            PackageIsInstallable.projectIsInstallable(project.getId(), project.getManifest(),
                    options.isTrue("engineStrict"), nodeVersion, null, host, options.getRelease());
            return null;
        } catch (PnpmError e) {
            return e;
        }
    }

    private static boolean same(@Nullable PnpmError error, @Nullable PnpmError other) {
        return error == null || other == null ? error == other : Objects.equals(error.getMessage(), other.getMessage());
    }

    private @Nullable Object runtimeOnFail() {
        Object runtimeOnFail = options.get("runtimeOnFail");
        return Js.truthy(runtimeOnFail) ? runtimeOnFail : null;
    }

    // getProjectNodeVersion (11.28.13), null for the config's
    private @Nullable String linkedNodeVersion(Verification.Project project, Verification.@Nullable Project root) {
        String locked = lockedNodeVersion(project);
        if (locked != null) {
            return locked;
        }
        NodeVersionFromEnginesRuntime.DownloadedNodeRuntime declared =
                NodeVersionFromEnginesRuntime.findDownloadedNodeRuntime(project.getManifest(), runtimeOnFail(),
                        options.getRelease());
        return declared != null ? declared.getVersion() : root == null ? null : lockedNodeVersion(root);
    }

    // readLockedNodeVersions (11.28.13) of one project: the version the lock records for the runtime it declares
    private @Nullable String lockedNodeVersion(Verification.Project project) {
        NodeVersionFromEnginesRuntime.DownloadedNodeRuntime declared = Boolean.FALSE.equals(options.get("lockfile")) ?
                null : NodeVersionFromEnginesRuntime.findDownloadedNodeRuntime(project.getManifest(), runtimeOnFail(),
                options.getRelease());
        if (declared == null) {
            return null;
        }
        String installDir = options.getLockfileDir(lockDir);
        String lockfileDir = installDir == null ? project.getRootDir() : installDir;
        if (!lockfiles.containsKey(lockfileDir)) {
            lockfiles.put(lockfileDir, readNodeRuntimeLockfile(lockfileDir));
        }
        LockfileObject lockfile = lockfiles.get(lockfileDir);
        String[] runtime = lockfile == null ? null : ResolveDependencyTree.findLockedNodeRuntime(lockfile,
                FindPackages.getLockfileImporterId(RootRelativePath.relative(lockfileDir, project.getRootDir())));
        return runtime != null && declared.getSpecifier().equals(runtime[0]) ? runtime[1] : null;
    }

    private @Nullable LockfileObject readNodeRuntimeLockfile(String lockfileDir) {
        EnvLockfile.OnDisk lockFile = lockFileOf.apply(lockfileDir);
        if (lockFile == null) {
            return null;
        }
        String text = lockFile.text();
        if (text == null) {
            if (lockfileDir.equals(lockDir)) {
                return null;
            }
            throw CannotKnow.unread(RootRelativePath.join(lockfileDir, LockfileReader.WANTED_LOCKFILE));
        }
        try {
            LockfileReader.ReadResult read = LockfileReader.read(text, options.getRelease());
            return read.isHadConflicts() ? null : read.getLockfile();
        } catch (LockfileReader.IgnoredLockfile e) {
            return null;
        }
    }
}
