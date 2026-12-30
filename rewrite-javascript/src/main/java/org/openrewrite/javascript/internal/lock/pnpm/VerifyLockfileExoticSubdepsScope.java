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

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.PosixPath;
import org.openrewrite.javascript.internal.lock.RootRelativePath;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileExoticSubdepsScope.ts and
 * verifyLockfileExoticSubdepsPaths.ts (pnpm 11.29.0): whose exotic dependencies the lock's scan leaves alone, those of
 * the projects the install knows, of their publish directories and of the directories they name by a
 * {@code workspace:} path.
 */
@Value
final class VerifyLockfileExoticSubdepsScope {

    /**
     * {@code knownImporterIds}: every project's importer id; another importer of the lock vouches for nothing.
     */
    Set<String> knownImporterIds;

    /**
     * {@code extraWorkspaceDirs}, relative to the lock's directory.
     */
    Set<String> extraWorkspaceDirs;

    /**
     * {@code nodeMirrors}: the URL prefixes of {@code nodeDownloadMirrors}.
     */
    List<String> nodeMirrors;

    /**
     * Whether a {@code workspace:} path leaves the project's root, a directory the port does not see.
     */
    boolean namesADirectoryOutsideTheRoot;

    /**
     * {@code buildExoticSubdepsScopeFromContext}.
     */
    static VerifyLockfileExoticSubdepsScope of(String lockfileDir, List<Verification.Project> projects,
                                               Map<String, Map<String, Verification.Project>> workspacePackages,
                                               Map<String, String> files,
                                               @Nullable Map<String, @Nullable Object> nodeDownloadMirrors) {
        Traversal traversal = new Traversal(lockfileDir, files);
        Set<String> knownImporterIds = new LinkedHashSet<>();
        for (Verification.Project project : projects) {
            knownImporterIds.add(project.getId());
            traversal.addVerifiedManifestDirs(project);
        }
        for (Map<String, Verification.Project> versions : workspacePackages.values()) {
            for (Verification.Project project : versions.values()) {
                knownImporterIds.add(importerId(lockfileDir, project.getRootDir()));
                traversal.addVerifiedManifestDirs(project);
            }
        }
        List<String> nodeMirrors = new ArrayList<>();
        if (nodeDownloadMirrors != null) {
            for (Object mirror : nodeDownloadMirrors.values()) {
                String prefix = mirror instanceof String ? normalizeMirrorPrefix((String) mirror) : null;
                if (prefix != null) {
                    nodeMirrors.add(prefix);
                }
            }
        }
        return new VerifyLockfileExoticSubdepsScope(knownImporterIds, traversal.dirs, nodeMirrors, traversal.outside);
    }

    private static String importerId(String lockfileDir, String rootDir) {
        String relative = RootRelativePath.relative(lockfileDir, rootDir);
        return relative.isEmpty() ? "." : relative;
    }

    private static @Nullable String normalizeMirrorPrefix(String raw) {
        String trimmed = Js.trim(raw);
        if (!trimmed.regionMatches(true, 0, "http://", 0, 7) && !trimmed.regionMatches(true, 0, "https://", 0, 8)) {
            return null;
        }
        return trimmed.endsWith("/") ? trimmed : trimmed + "/";
    }

    private static final class Traversal {
        private final String lockfileDir;
        private final Map<String, String> files;
        private final Set<String> dirs = new LinkedHashSet<>();
        private final Set<String> visitedTargets = new HashSet<>();
        private boolean outside;

        private Traversal(String lockfileDir, Map<String, String> files) {
            this.lockfileDir = lockfileDir;
            this.files = files;
        }

        private void addVerifiedManifestDirs(Verification.Project project) {
            recordWorkspaceRootAndPublishDir(project.getRootDir(), project.getManifest());
            Deque<Verification.Project> queue = new ArrayDeque<>();
            collectDirectWorkspaceTargets(queue, project, "dependencies", "devDependencies", "optionalDependencies");
            while (!queue.isEmpty()) {
                collectDirectWorkspaceTargets(queue, queue.remove(), "dependencies", "optionalDependencies");
            }
        }

        private void collectDirectWorkspaceTargets(Deque<Verification.Project> queue, Verification.Project parent,
                                                   String... fields) {
            for (String field : fields) {
                for (Object rawSpec : ResolveDependencies.asMap(parent.getManifest().get(field)).values()) {
                    String dir = rawSpec instanceof String ?
                            workspacePathSpecTarget(parent.getRootDir(), Js.trim((String) rawSpec)) : null;
                    if (dir == null || visitedTargets.contains(dir)) {
                        continue;
                    }
                    Map<String, @Nullable Object> manifest = readManifestIfExists(dir);
                    if (manifest != null) {
                        visitedTargets.add(dir);
                        recordWorkspaceRootAndPublishDir(dir, manifest);
                        queue.add(new Verification.Project(dir, importerId(lockfileDir, dir), manifest));
                    }
                }
            }
        }

        private void recordWorkspaceRootAndPublishDir(String rootDir, Map<String, @Nullable Object> manifest) {
            dirs.add(importerId(lockfileDir, rootDir));
            Map<String, @Nullable Object> publishConfig = ResolveDependencies.asMap(manifest.get("publishConfig"));
            Object directory = publishConfig.get("directory");
            if (Boolean.FALSE.equals(publishConfig.get("linkDirectory")) || !(directory instanceof String) ||
                PosixPath.isAbsolute((String) directory)) {
                return;
            }
            String publishDir = RootRelativePath.join(rootDir, (String) directory);
            String confined = RootRelativePath.relative(rootDir, publishDir);
            if (!confined.isEmpty() && !RootRelativePath.climbsAboveRoot(confined) && !hasNodeModules(confined)) {
                dirs.add(importerId(lockfileDir, publishDir));
            }
        }

        // resolveWorkspacePathSpec, without the manifest
        private @Nullable String workspacePathSpecTarget(String projectRoot, String spec) {
            if (!spec.startsWith("workspace:") ||
                !PackageRequester.isFilespec(spec.substring("workspace:".length()))) {
                return null;
            }
            String path = PackageRequester.normalizeBareSpec(spec);
            // an absolute path, a home directory's or a drive's otherwise
            String candidate = path.startsWith(".") ? RootRelativePath.join(projectRoot, path) : "..";
            if (RootRelativePath.climbsAboveRoot(candidate)) {
                outside = true;
                return null;
            }
            return hasNodeModules(RootRelativePath.relative(projectRoot, candidate)) ? null : candidate;
        }

        private static boolean hasNodeModules(String path) {
            for (String segment : path.split("/")) {
                if ("node_modules".equalsIgnoreCase(segment)) {
                    return true;
                }
            }
            return false;
        }

        // the first of the manifest files there is, none where it does not parse
        private @Nullable Map<String, @Nullable Object> readManifestIfExists(String dir) {
            String prefix = dir.isEmpty() ? "" : dir + "/";
            try {
                String text = files.get(prefix + "package.json");
                if (text != null) {
                    return Manifests.parse(text, prefix + "package.json");
                }
                text = files.get(prefix + "package.json5");
                if (text != null) {
                    return Manifests.readJson5(text, prefix + "package.json5");
                }
                text = files.get(prefix + "package.yaml");
                return text == null ? null : Manifests.readPackageYaml(text, prefix + "package.yaml");
            } catch (PnpmError e) {
                return null;
            }
        }
    }

    private static String normalizePosixRelPath(String rawPath) {
        String normalized = PosixPath.normalize(rawPath.replace('\\', '/'));
        int end = normalized.length();
        while (end > 1 && normalized.charAt(end - 1) == '/') {
            end--;
        }
        return normalized.substring(0, end);
    }

    /**
     * {@code trustedImporterEntries}.
     */
    private List<ProjectSnapshot> trustedImporters(LockfileObject lockfile) {
        List<ProjectSnapshot> trusted = new ArrayList<>();
        for (Map.Entry<String, ProjectSnapshot> importer : lockfile.getImporters().entrySet()) {
            if (knownImporterIds.contains(importer.getKey())) {
                trusted.add(importer.getValue());
            }
        }
        return trusted;
    }

    /**
     * {@code isWorkspaceSnapshot}: whether {@code snapshot} is an injected directory the install vouches for.
     */
    boolean isWorkspaceSnapshot(PackageSnapshot snapshot) {
        Map<String, @Nullable Object> resolution = snapshot.getResolution();
        if (resolution == null || !"directory".equals(resolution.get("type")) ||
            !(resolution.get("directory") instanceof String)) {
            return false;
        }
        String directory = (String) resolution.get("directory");
        return directory.indexOf('\\') == -1 && extraWorkspaceDirs.contains(normalizePosixRelPath(directory));
    }

    /**
     * {@code collectAllowedPeerProviders}: what the trusted importers and workspace packages depend on.
     */
    Set<String> collectAllowedPeerProviders(LockfileObject lockfile) {
        Set<String> providers = new HashSet<>();
        for (ProjectSnapshot importer : trustedImporters(lockfile)) {
            addProvidersFromDeps(providers, importer.getDependencies());
            addProvidersFromDeps(providers, importer.getDevDependencies());
            addProvidersFromDeps(providers, importer.getOptionalDependencies());
        }
        if (lockfile.getPackages() != null) {
            for (PackageSnapshot snapshot : lockfile.getPackages().values()) {
                if (isWorkspaceSnapshot(snapshot)) {
                    addProvidersFromDeps(providers, snapshot.getDependencies());
                    addProvidersFromDeps(providers, snapshot.getOptionalDependencies());
                }
            }
        }
        return providers;
    }

    private static void addProvidersFromDeps(Set<String> providers, @Nullable Map<String, @Nullable String> deps) {
        if (deps == null) {
            return;
        }
        for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
            String depPath = dep.getValue() == null ? null : DepPath.refToRelative(dep.getValue(), dep.getKey());
            if (depPath != null) {
                providers.add(depPath);
            }
        }
    }

    /**
     * {@code lookupPackageSnapshot}.
     */
    static @Nullable PackageSnapshot lookupPackageSnapshot(Map<String, PackageSnapshot> packages, String depPath) {
        PackageSnapshot snapshot = packages.get(depPath);
        return snapshot != null ? snapshot : packages.get(DepPath.removeSuffix(depPath));
    }
}
