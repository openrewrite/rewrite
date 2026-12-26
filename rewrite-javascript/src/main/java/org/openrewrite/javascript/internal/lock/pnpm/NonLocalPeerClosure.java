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

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ImporterToResolve;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PkgAddress;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolutionContext;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolvedPackage;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.WantedDependency;

import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Port of @pnpm/installing.deps-resolver src/nonLocalPeerClosure.ts (pnpm 11.29.0): the packages one importer reaches,
 * as the install resolves them and as the lock records them, each collected when first asked for.
 */
final class NonLocalPeerClosure {

    private final ResolutionContext ctx;
    private final ImporterToResolve importer;
    private final List<PkgAddress> pkgAddresses;
    private final String importerId;

    private @Nullable Set<String> reachablePkgIds;
    private @Nullable Set<String> lockfileLocal;
    private @Nullable Set<String> lockfileAll;

    NonLocalPeerClosure(ResolutionContext ctx, ImporterToResolve importer, List<PkgAddress> pkgAddresses) {
        this.ctx = ctx;
        this.importer = importer;
        this.pkgAddresses = pkgAddresses;
        this.importerId = importer.getOptions().getParentIds().get(0);
    }

    Set<String> getReachablePkgIds() {
        if (reachablePkgIds == null) {
            reachablePkgIds = collectImporterReachablePkgIds();
        }
        return reachablePkgIds;
    }

    /**
     * The packages of the lock the importer's present dependencies reach, without their suffixes; {@code localOnly}
     * those reached through local directories and tarballs alone.
     */
    Set<String> getLockfileReachable(boolean localOnly) {
        if (localOnly) {
            if (lockfileLocal == null) {
                lockfileLocal = collectImporterLockfileBaseKeys(collectCurrentLocalDirectAliases(), true);
            }
            return lockfileLocal;
        }
        if (lockfileAll == null) {
            lockfileAll = collectImporterLockfileBaseKeys(collectCurrentDirectAliases(), false);
        }
        return lockfileAll;
    }

    private Set<String> collectCurrentDirectAliases() {
        Set<String> aliases = new HashSet<>();
        for (PkgAddress address : pkgAddresses) {
            aliases.add(address.getAlias());
        }
        for (WantedDependency wanted : importer.getWantedDependencies()) {
            aliases.add(wanted.getAlias());
        }
        return aliases;
    }

    private Set<String> collectCurrentLocalDirectAliases() {
        Set<String> localAliases = new HashSet<>();
        Set<String> seenResolved = new HashSet<>();
        for (PkgAddress address : pkgAddresses) {
            seenResolved.add(address.getAlias());
            if (isLocalDirectDep(address, ctx.getResolvedPkgsById().get(address.getPkgId()))) {
                localAliases.add(address.getAlias());
            }
        }
        for (WantedDependency wanted : importer.getWantedDependencies()) {
            if (!seenResolved.contains(wanted.getAlias()) && isLocalOrWorkspaceBareSpec(wanted.getBareSpecifier())) {
                localAliases.add(wanted.getAlias());
            }
        }
        return localAliases;
    }

    private static boolean isLocalDirectDep(PkgAddress address, @Nullable ResolvedPackage resolved) {
        if (address.isLinkedDependency() || address.isDepIsLinked()) {
            return true;
        }
        String rawId = address.getPkgId();
        if (DepPath.packageRootLinkTarget(rawId) != null) {
            return false;
        }
        if (rawId.startsWith("file:") || rawId.startsWith("link:") || rawId.contains("@file:") ||
            rawId.contains("@link:")) {
            return true;
        }
        String via = address.getResolvedVia() != null ? address.getResolvedVia() :
                resolved == null ? null : resolved.getResolvedVia();
        return "local-filesystem".equals(via) || NonLocalSubdeps.isWorkspace(via) ||
               resolved != null && "directory".equals(resolved.getResolution().get("type"));
    }

    private static boolean isLocalOrWorkspaceBareSpec(@Nullable String bareSpecifier) {
        if (!Js.truthy(bareSpecifier)) {
            return false;
        }
        String trimmed = Js.trim(bareSpecifier);
        return trimmed.toLowerCase(Locale.ROOT).startsWith("workspace:") ||
               HostFilesystem.isNonLocalFilesystemSubdepSpec(trimmed, prefix -> false) ||
               HostFilesystem.isHostFilesystemSpecifier(trimmed, ".", prefix -> false);
    }

    private Set<String> collectImporterReachablePkgIds() {
        Set<String> visited = new LinkedHashSet<>();
        Deque<String> pending = new ArrayDeque<>();
        for (PkgAddress root : pkgAddresses) {
            pending.add(root.getPkgId());
        }
        while (!pending.isEmpty()) {
            String pkgId = pending.removeLast();
            if (visited.add(pkgId)) {
                for (ResolveDependencies.ChildId child : ctx.getChildrenByParentId()
                        .getOrDefault(pkgId, Collections.emptyList())) {
                    pending.add(child.getId());
                }
            }
        }
        return visited;
    }

    private Set<String> collectImporterLockfileBaseKeys(Set<String> currentDirectAliases, boolean localOnly) {
        LockfileObject lockfile = ctx.getWantedLockfile();
        Set<String> visited = new HashSet<>();
        ProjectSnapshot snapshotOfImporter = lockfile.getImporters().get(importerId);
        if (snapshotOfImporter != null) {
            for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                enqueueDeps(snapshotOfImporter.field(depField), currentDirectAliases, localOnly, visited, null);
            }
        }
        Map<String, PackageSnapshot> packages = lockfile.getPackages();
        if (packages != null) {
            seedImporterSelfDirectoryKey(packages, visited);
            Deque<String> queue = new ArrayDeque<>(visited);
            while (!queue.isEmpty()) {
                PackageSnapshot snapshot = packages.get(queue.removeLast());
                if (snapshot != null) {
                    enqueueDeps(snapshot.getDependencies(), null, localOnly, visited, queue);
                    enqueueDeps(snapshot.getOptionalDependencies(), null, localOnly, visited, queue);
                }
            }
        }
        Set<String> baseKeys = new HashSet<>();
        for (String depPath : visited) {
            baseKeys.add(DepPath.removeSuffix(depPath));
        }
        return baseKeys;
    }

    private void seedImporterSelfDirectoryKey(Map<String, PackageSnapshot> packages, Set<String> visited) {
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            if (importerId.equals(ResolveDependencies.asMap(entry.getValue().getResolution()).get("directory")) &&
                isFileDepPath(entry.getKey())) {
                visited.add(entry.getKey());
            }
        }
    }

    private void enqueueDeps(@Nullable Map<String, @Nullable String> deps, @Nullable Set<String> aliases,
                             boolean localOnly, Set<String> visited, @Nullable Collection<String> queue) {
        if (deps == null) {
            return;
        }
        for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
            if (dep.getValue() == null || aliases != null && !aliases.contains(dep.getKey())) {
                continue;
            }
            String childPath = DepPath.refToRelative(dep.getValue(), dep.getKey());
            if (childPath != null && (!localOnly || isFileDepPath(childPath)) && visited.add(childPath) &&
                queue != null) {
                queue.add(childPath);
            }
        }
    }

    private boolean isFileDepPath(String depPath) {
        return isFile(DepPath.parse(depPath, ctx.getRelease()));
    }

    static boolean isFile(DepPath.DependencyPath parsed) {
        return parsed.getNonSemverVersion() != null && parsed.getNonSemverVersion().startsWith("file:");
    }
}
