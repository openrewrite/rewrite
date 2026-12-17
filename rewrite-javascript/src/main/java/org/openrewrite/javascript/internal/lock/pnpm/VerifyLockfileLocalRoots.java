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

import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileResolutions.ResolutionPolicyViolation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.isNonRelativeTarget;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.normalizeRelDir;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileLocalRoots.ts and verifyLockfileImporterSeed.ts
 * (pnpm 11.29.0): the packages each importer of a lock reaches, and the local packages and links its own dependencies
 * vouch for.
 */
final class VerifyLockfileLocalRoots {

    static final String LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE = "LOCAL_SUBDEP_NOT_ALLOWED";

    /**
     * A package of the lock a reference names, its snapshot the one of another peer suffix where the lock lacks its
     * own, null where it has none.
     */
    @Value
    static class Package {
        String depPath;
        String baseKey;

        @Nullable
        String name;

        @Nullable
        String version;

        @Nullable
        String nonSemverVersion;

        @Nullable
        PackageSnapshot snapshot;

        @Nullable
        Map<String, @Nullable Object> resolution() {
            return snapshot == null ? null : snapshot.getResolution();
        }

        /**
         * {@code isSnapshotBackedByLocalResolution}.
         */
        boolean isBackedByLocalResolution() {
            if (nonSemverVersion == null || !nonSemverVersion.startsWith("file:")) {
                return false;
            }
            Map<String, @Nullable Object> resolution = resolution();
            return resolution == null || VerifyLockfileShape.isPurelyLocalFilesystemResolution(resolution) ||
                   PackageRequester.isTarballFilename(nonSemverVersion.substring(5), true, PnpmRelease.PORTED) &&
                   resolution.get("type") == null && resolution.get("tarball") == null;
        }

        boolean isLocalGit() {
            return VerifyLockfileShape.isLocalGitPackage(nonSemverVersion, resolution());
        }
    }

    /**
     * What one importer reaches.
     */
    static final class ImporterScope {
        final Set<String> reachableSnapshots = new LinkedHashSet<>();
        final Set<String> reachableBaseKeys = new LinkedHashSet<>();
        final Set<String> localPackages = new HashSet<>();
        final Set<String> localGitPackages = new HashSet<>();
        final Set<String> linksByAlias = new HashSet<>();
        final List<ResolutionPolicyViolation> violations = new ArrayList<>();
    }

    private final VerifyLockfileLocalPolicy policy;
    private final LockfileObject lockfile;

    /**
     * The lock's packages by dependency path.
     */
    @Getter
    private final Map<String, Package> packages = new LinkedHashMap<>();

    private final Map<String, List<Package>> snapshotsByBase = new LinkedHashMap<>();

    @Getter
    private final Set<String> workspaceDirs;

    /**
     * Every importer's directory, the importers of projects this run does not install too.
     */
    private final Set<String> lockfileImporterDirs = new HashSet<>();

    @Getter
    private final List<ImporterScope> importers = new ArrayList<>();

    /**
     * {@code collectAuthorizedLocalRoots}.
     */
    VerifyLockfileLocalRoots(LockfileObject lockfile, VerifyLockfileLocalPolicy policy) {
        this.policy = policy;
        this.lockfile = lockfile;
        for (String importerId : lockfile.getImporters().keySet()) {
            if (!isNonRelativeTarget(importerId)) {
                lockfileImporterDirs.add(normalizeRelDir(importerId));
            }
        }
        workspaceDirs = policy.getLiveWorkspaceDirs() != null ? policy.getLiveWorkspaceDirs() :
                collectWorkspaceImporterDirs();
        if (lockfile.getPackages() != null) {
            for (String depPath : Js.keys(lockfile.getPackages())) {
                Package pkg = parse(depPath, lockfile.getPackages().get(depPath));
                packages.put(depPath, pkg);
                snapshotsByBase.computeIfAbsent(pkg.getBaseKey(), key -> new ArrayList<>()).add(pkg);
            }
        }
        for (String importerId : Js.keys(lockfile.getImporters())) {
            String normalizedId = normalizeRelDir(importerId);
            if (policy.getSelectedImporterIds() != null ? policy.getSelectedImporterIds().contains(normalizedId) :
                    policy.getLiveWorkspaceDirs() == null || workspaceDirs.contains(normalizedId)) {
                importers.add(buildImporterScope(normalizedId, lockfile.getImporters().get(importerId)));
            }
        }
    }

    private Package parse(String depPath, @Nullable PackageSnapshot snapshot) {
        DepPath.DependencyPath parsed = DepPath.parse(depPath, policy.getRelease());
        return new Package(depPath, DepPath.removeSuffix(depPath), parsed.getName(), parsed.getVersion(),
                parsed.getNonSemverVersion(), snapshot);
    }

    List<Package> snapshotsOf(String baseKey) {
        return snapshotsByBase.getOrDefault(baseKey, Collections.emptyList());
    }

    /**
     * The package the reference {@code ref} of the dependency {@code alias} names, null for a link.
     */
    @Nullable
    Package resolve(String alias, String ref) {
        String depPath = DepPath.refToRelative(ref, alias);
        if (depPath == null) {
            return null;
        }
        Package pkg = packages.get(depPath);
        if (pkg != null) {
            return pkg;
        }
        Package bare = parse(depPath, null);
        List<Package> siblings = snapshotsOf(bare.getBaseKey());
        return siblings.isEmpty() ? bare : parse(depPath, packages.getOrDefault(bare.getBaseKey(),
                siblings.get(0)).getSnapshot());
    }

    static String aliasLinkKey(String alias, String normalizedTarget) {
        return alias + "\0" + normalizedTarget;
    }

    static List<Map<String, @Nullable String>> childDependencies(PackageSnapshot snapshot) {
        return nonNull(snapshot.getDependencies(), snapshot.getOptionalDependencies());
    }

    @SafeVarargs
    private static List<Map<String, @Nullable String>> nonNull(@Nullable Map<String, @Nullable String>... fields) {
        List<Map<String, @Nullable String>> present = new ArrayList<>(Arrays.asList(fields));
        present.removeAll(Collections.singleton(null));
        return present;
    }

    private Set<String> collectWorkspaceImporterDirs() {
        Set<String> dirs = new HashSet<>();
        for (Map.Entry<String, ProjectSnapshot> importer : lockfile.getImporters().entrySet()) {
            String importerId = importer.getKey();
            if (isNonRelativeTarget(importerId) || policy.targetEscapesWorkspace(importerId)) {
                continue;
            }
            String normalizedId = normalizeRelDir(importerId);
            dirs.add(normalizedId);
            Object publishDirectory = importer.getValue().getPublishDirectory();
            if (publishDirectory instanceof String && !((String) publishDirectory).isEmpty()) {
                String combined = policy.anchorImporterLink(normalizedId, (String) publishDirectory);
                if (!isNonRelativeTarget(combined) && !policy.targetEscapesWorkspace(combined)) {
                    dirs.add(combined);
                }
            }
        }
        return dirs;
    }

    private ImporterScope buildImporterScope(String importerId, ProjectSnapshot importer) {
        ImporterScope scope = new ImporterScope();
        Set<Package> localSeed = new LinkedHashSet<>();
        for (Map<String, @Nullable String> deps : nonNull(importer.getDependencies(), importer.getDevDependencies(),
                importer.getOptionalDependencies())) {
            for (String alias : Js.keys(deps)) {
                seedImporterDep(scope, importerId, alias, deps.get(alias), importer.getSpecifiers().get(alias),
                        localSeed);
            }
        }
        walkFullSnapshotClosure(scope);
        expandLocalClosure(localSeed, scope);
        return scope;
    }

    private void seedImporterDep(ImporterScope scope, String importerId, String alias, String ref,
                                 @Nullable String rawSpec, Collection<Package> localSeed) {
        if (ref.startsWith("link:")) {
            String anchored = policy.anchorImporterLink(importerId, ref.substring(5));
            if (rawSpec != null && policy.importerSpecifierDeclaresLocal(alias, rawSpec) ||
                workspaceDirs.contains(anchored) || lockfileImporterDirs.contains(anchored) ||
                rawSpec != null && policy.authorizesImporterDep(alias, rawSpec, anchored)) {
                scope.linksByAlias.add(aliasLinkKey(alias, anchored));
            } else {
                scope.violations.add(new ResolutionPolicyViolation(alias, rawSpec == null ? ref : rawSpec, null,
                        LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE, "an importer dependency declares a non-local " +
                        "specifier but links to an unauthorized local path"));
            }
            return;
        }
        Package pkg = resolve(alias, ref);
        if (pkg == null) {
            return;
        }
        scope.reachableBaseKeys.add(pkg.getBaseKey());
        scope.reachableSnapshots.add(pkg.getDepPath());
        boolean isLocalFs = pkg.isBackedByLocalResolution();
        if (!isLocalFs && !pkg.isLocalGit()) {
            return;
        }
        if (!importerPackageIsTrusted(alias, rawSpec, pkg)) {
            scope.violations.add(new ResolutionPolicyViolation(displayName(pkg, alias),
                    pkg.getNonSemverVersion() != null ? pkg.getNonSemverVersion() :
                            pkg.getVersion() != null ? pkg.getVersion() : "0.0.0", pkg.resolution(),
                    LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE, "an importer dependency declares a non-local specifier " +
                    "but resolves to an unauthorized local package"));
            return;
        }
        (isLocalFs ? scope.localPackages : scope.localGitPackages).add(pkg.getBaseKey());
        localSeed.add(pkg);
    }

    static String displayName(Package pkg, String otherwise) {
        if (pkg.getName() != null) {
            return pkg.getName();
        }
        return pkg.getSnapshot() != null && pkg.getSnapshot().getName() != null ? pkg.getSnapshot().getName() :
                otherwise;
    }

    private boolean importerPackageIsTrusted(String alias, @Nullable String rawSpec, Package pkg) {
        if (rawSpec != null && policy.importerSpecifierDeclaresLocal(alias, rawSpec)) {
            return true;
        }
        Map<String, @Nullable Object> resolution = pkg.resolution();
        Object directory = resolution == null || !"directory".equals(resolution.get("type")) ? null :
                resolution.get("directory");
        if (directory instanceof String && !isNonRelativeTarget((String) directory) &&
            workspaceDirs.contains(normalizeRelDir((String) directory))) {
            return true;
        }
        String target = VerifyLockfileLocalPolicy.extractLocalPackageTarget(pkg.getNonSemverVersion(),
                pkg.getSnapshot());
        return target != null && rawSpec != null && policy.authorizesImporterDep(alias, rawSpec, target);
    }

    private void walkFullSnapshotClosure(ImporterScope scope) {
        Deque<String> queue = new ArrayDeque<>();
        scope.reachableSnapshots.forEach(queue::push);
        while (!queue.isEmpty()) {
            Package current = packages.get(queue.pop());
            if (current == null) {
                continue;
            }
            for (Map<String, @Nullable String> deps : childDependencies(current.getSnapshot())) {
                for (String alias : Js.keys(deps)) {
                    String child = DepPath.refToRelative(deps.get(alias), alias);
                    if (child == null) {
                        continue;
                    }
                    scope.reachableBaseKeys.add(DepPath.removeSuffix(child));
                    if (scope.reachableSnapshots.add(child)) {
                        queue.push(child);
                    }
                }
            }
        }
    }

    // expandLocalSnapshotClosure: a local directory vouches for what it depends on, a local repository only for other
    // local repositories
    private void expandLocalClosure(Collection<Package> localSeed, ImporterScope scope) {
        Deque<Package> queue = new ArrayDeque<>(localSeed);
        Set<String> visited = new HashSet<>();
        localSeed.forEach(pkg -> visited.add(pkg.getDepPath()));
        while (!queue.isEmpty()) {
            Package current = queue.pop();
            Package locked = packages.get(current.getDepPath());
            if (locked == null) {
                continue;
            }
            for (Package child : localChildren(current, scope.linksByAlias)) {
                (child.isBackedByLocalResolution() ? scope.localPackages : scope.localGitPackages)
                        .add(child.getBaseKey());
                if (visited.add(child.getDepPath())) {
                    queue.push(child);
                }
            }
        }
    }

    /**
     * The local packages {@code parent}, a local package itself, vouches for, its links added to {@code links}.
     */
    List<Package> localChildren(Package parent, Set<String> links) {
        boolean isLocalFs = parent.isBackedByLocalResolution();
        List<Package> children = new ArrayList<>();
        for (Map<String, @Nullable String> deps : childDependencies(parent.getSnapshot())) {
            for (String alias : Js.keys(deps)) {
                String ref = deps.get(alias);
                if (ref.startsWith("link:")) {
                    if (isLocalFs) {
                        links.add(aliasLinkKey(alias, normalizeRelDir(ref.substring(5))));
                    }
                    continue;
                }
                Package child = resolve(alias, ref);
                if (child != null && (isLocalFs && child.isBackedByLocalResolution() || child.isLocalGit())) {
                    children.add(child);
                }
            }
        }
        return children;
    }
}
