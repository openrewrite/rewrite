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
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PeerDependency;
import org.openrewrite.javascript.internal.lock.pnpm.ResolvePeers.DependenciesGraphNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Port of @pnpm/installing.deps-resolver src/updateLockfile.ts, src/depPathToRef.ts and src/getCatalogSnapshots.ts,
 * with @pnpm/lockfile.pruner's {@code pruneSharedLockfile} (pnpm 11.2.2); from 11.5.1 a remote tarball keeps the
 * integrity its locked entry has ({@link PnpmRelease#keepsTheIntegrityOfALockedRemoteTarball}).
 */
final class UpdateLockfile {

    private UpdateLockfile() {
    }

    static String depPathToRef(String depPath, String alias, String realName) {
        if (alias.equals(realName) && depPath.startsWith(realName + "@")) {
            return depPath.substring(realName.length() + 1);
        }
        return depPath;
    }

    static LockfileObject updateLockfile(Map<String, DependenciesGraphNode> dependenciesGraph,
                                         LockfileObject lockfile, Map<String, String> registries,
                                         boolean lockfileIncludeTarballUrl) {
        return updateLockfile(dependenciesGraph, lockfile, registries,
                NpmResolver.normalizeNamedRegistries(null), lockfileIncludeTarballUrl, PnpmRelease.PORTED);
    }

    /**
     * {@link #updateLockfile(Map, LockfileObject, Map, boolean)} as {@code release} updates it: from 11.20.0 a
     * registry-qualified dependency path's tarball is canonical for its named registry, and its snapshot has no
     * {@code version} ({@link PnpmRelease#keysANamedRegistryPackageByItsRegistry}).
     */
    static LockfileObject updateLockfile(Map<String, DependenciesGraphNode> dependenciesGraph,
                                         LockfileObject lockfile, Map<String, String> registries,
                                         Map<String, String> namedRegistries, boolean lockfileIncludeTarballUrl,
                                         PnpmRelease release) {
        return updateLockfile(dependenciesGraph, lockfile, registries, namedRegistries, lockfileIncludeTarballUrl,
                null, release);
    }

    /**
     * {@link #updateLockfile(Map, LockfileObject, Map, Map, boolean, PnpmRelease)} under pnpm 8's allowBuild, then
     * its finishLockfileUpdates, which records the packages that require a build
     * ({@link PnpmRelease#writesRequiresBuild}).
     */
    static LockfileObject updateLockfile(Map<String, DependenciesGraphNode> dependenciesGraph,
                                         LockfileObject lockfile, Map<String, String> registries,
                                         Map<String, String> namedRegistries, boolean lockfileIncludeTarballUrl,
                                         @Nullable Function<String, Boolean> allowBuild, PnpmRelease release) {
        List<String> pendingRequiresBuilds = new ArrayList<>();
        if (lockfile.getPackages() == null) {
            lockfile.setPackages(new LinkedHashMap<>());
        }
        for (Map.Entry<String, DependenciesGraphNode> entry : dependenciesGraph.entrySet()) {
            DependenciesGraphNode depNode = entry.getValue();
            Map<String, String> updatedOptionalDeps = new LinkedHashMap<>();
            Map<String, String> updatedDeps = new LinkedHashMap<>();
            for (Map.Entry<String, String> child : depNode.getChildren().entrySet()) {
                PeerDependency peer = depNode.getPeerDependencies().get(child.getKey());
                boolean optional = depNode.getResolvedPackage().getOptionalDependencies().contains(child.getKey()) ||
                                   peer != null && Boolean.TRUE.equals(peer.getOptional()) &&
                                   release.listsAResolvedOptionalPeerUnderOptionalDependencies();
                (optional ? updatedOptionalDeps : updatedDeps).put(child.getKey(), child.getValue());
            }
            String registryName = DepPath.parse(entry.getKey(), release).getRegistryName();
            String namedRegistry = registryName == null ? null :
                    NpmResolver.namedRegistry(namedRegistries, registryName, release);
            String registry = namedRegistry != null ? namedRegistry :
                    DepPath.getRegistryByPackageName(registries, depNode.getResolvedPackage().getName());
            lockfile.getPackages().put(entry.getKey(), toLockfileDependency(depNode, entry.getKey(),
                    lockfile.getPackages().get(entry.getKey()), registry, registryName, updatedDeps,
                    updatedOptionalDeps, dependenciesGraph, lockfileIncludeTarballUrl, pendingRequiresBuilds,
                    release));
        }
        if (!release.writesRequiresBuild()) {
            return pruneSharedLockfile(lockfile, dependenciesGraph, release);
        }
        Map<String, Boolean> optional = new LinkedHashMap<>();
        for (Map.Entry<String, DependenciesGraphNode> entry : dependenciesGraph.entrySet()) {
            optional.put(entry.getKey(), entry.getValue().isOptional());
        }
        LockfileObject newLockfile = pruneSharedLockfile(lockfile, dependenciesGraph, release);
        // the install is a full resolution: every package that may build and is not known to is checked again
        for (Map.Entry<String, DependenciesGraphNode> entry : dependenciesGraph.entrySet()) {
            ResolveDependencies.ResolvedPackage pkg = entry.getValue().getResolvedPackage();
            if (allowBuild != null && !allowBuild.apply(pkg.getName()) ||
                Boolean.TRUE.equals(pkg.getRequiresBuild())) {
                continue;
            }
            pendingRequiresBuilds.add(entry.getKey());
        }
        finishLockfileUpdates(dependenciesGraph, optional, pendingRequiresBuilds, newLockfile);
        return newLockfile;
    }

    // the peers the entry records: from 11.28.7 every one the package declares (PnpmRelease#recordsEveryDeclaredPeer)
    private static Map<String, PeerDependency> recordedPeers(DependenciesGraphNode pkg, PnpmRelease release) {
        return release.recordsEveryDeclaredPeer() ? pkg.getResolvedPackage().getDeclaredPeerDependencies() :
                pkg.getPeerDependencies();
    }

    // @pnpm/resolve-dependencies' finishLockfileUpdates (pnpm 8.15.9): an optional package is taken to require a
    // build, any other one where its tarball has install scripts, which a registry manifest stands in for
    private static void finishLockfileUpdates(Map<String, DependenciesGraphNode> dependenciesGraph,
                                              Map<String, Boolean> optional, List<String> pendingRequiresBuilds,
                                              LockfileObject newLockfile) {
        for (String depPath : pendingRequiresBuilds) {
            DependenciesGraphNode depNode = dependenciesGraph.get(depPath);
            if (depNode == null) {
                continue;
            }
            boolean requiresBuild;
            if (Boolean.TRUE.equals(optional.get(depPath))) {
                requiresBuild = true;
            } else {
                Supplier<Boolean> hasInstallScripts = depNode.getResolvedPackage().getHasInstallScripts();
                if (hasInstallScripts == null) {
                    throw new CannotKnow("whether the tarball of " + depPath + " has install scripts, which pnpm " +
                                         "records as requiresBuild");
                }
                requiresBuild = hasInstallScripts.get();
            }
            PackageSnapshot snapshot = newLockfile.getPackages() == null ? null :
                    newLockfile.getPackages().get(depPath);
            if (requiresBuild && snapshot != null) {
                snapshot.setRequiresBuild(true);
            }
        }
    }

    private static PackageSnapshot toLockfileDependency(DependenciesGraphNode pkg, String depPath,
                                                        @Nullable PackageSnapshot prevSnapshot, String registry,
                                                        @Nullable String registryName,
                                                        Map<String, String> updatedDeps,
                                                        Map<String, String> updatedOptionalDeps,
                                                        Map<String, DependenciesGraphNode> depGraph,
                                                        boolean lockfileIncludeTarballUrl,
                                                        List<String> pendingRequiresBuilds, PnpmRelease release) {
        ResolveDependencies.ResolvedPackage resolved = pkg.getResolvedPackage();
        Map<String, @Nullable Object> lockfileResolution = LockfileUtils.toLockfileResolution(resolved.getName(),
                resolved.getVersion(), resolved.getResolution(), registry, lockfileIncludeTarballUrl, release);
        if (lockfileResolution.containsKey("tarball") && nullish(lockfileResolution.get("integrity")) &&
            undefined(lockfileResolution, "type")) {
            Map<String, @Nullable Object> prevResolution = prevSnapshot == null ? null :
                    prevSnapshot.getResolution();
            if (prevResolution != null && prevResolution.containsKey("tarball") && undefined(prevResolution, "type") &&
                Objects.equals(prevResolution.get("tarball"), lockfileResolution.get("tarball")) &&
                !nullish(prevResolution.get("integrity")) && release.keepsTheIntegrityOfALockedRemoteTarball()) {
                lockfileResolution = new LinkedHashMap<>(lockfileResolution);
                lockfileResolution.put("integrity", prevResolution.get("integrity"));
            }
        }
        Map<String, @Nullable String> newResolvedDeps = updateResolvedDeps(updatedDeps, depGraph);
        Map<String, @Nullable String> newResolvedOptionalDeps = updateResolvedDeps(updatedOptionalDeps, depGraph);
        if (prevSnapshot != null && release.keepsAPackagesPreviousDependencies()) {
            newResolvedDeps = mergeRight(prevSnapshot.getDependencies(), newResolvedDeps);
            newResolvedOptionalDeps = mergeRight(prevSnapshot.getOptionalDependencies(), newResolvedOptionalDeps);
        }
        PackageSnapshot result = new PackageSnapshot();
        result.setResolution(lockfileResolution);
        if (depPath.contains(":") && registryName == null && Js.truthy(resolved.getVersion()) &&
            !"directory".equals(lockfileResolution.get("type"))) {
            result.setVersion(resolved.getVersion());
        }
        if (!newResolvedDeps.isEmpty()) {
            result.setDependencies(newResolvedDeps);
        }
        if (!newResolvedOptionalDeps.isEmpty()) {
            result.setOptionalDependencies(newResolvedOptionalDeps);
        }
        if (release.writesTheDevField()) {
            if (resolved.isDev() && !resolved.isProd()) {
                result.setDev(true);
            } else if (resolved.isProd() && !resolved.isDev()) {
                result.setDev(false);
            }
        }
        if (pkg.isOptional()) {
            result.setOptional(true);
        }
        if (!pkg.getTransitivePeerDependencies().isEmpty()) {
            List<String> transitive = new ArrayList<>(pkg.getTransitivePeerDependencies());
            Collections.sort(transitive);
            result.setTransitivePeerDependencies(transitive);
        }
        if (!release.derivesPeerDependenciesMetaFromThePeers()) {
            if (!pkg.getPeerDependencies().isEmpty()) {
                Map<String, @Nullable Object> peerPkgs = new LinkedHashMap<>();
                for (Map.Entry<String, PeerDependency> peer : pkg.getPeerDependencies().entrySet()) {
                    peerPkgs.put(peer.getKey(), peer.getValue().getVersion());
                }
                result.setPeerDependencies(peerPkgs);
            }
            Object peerDependenciesMeta = pkg.getResolvedPackage().getPeerDependenciesMeta();
            if (present(peerDependenciesMeta)) {
                Map<String, @Nullable Object> meta = new LinkedHashMap<>();
                for (Map.Entry<String, @Nullable Object> peer : Js.entries(peerDependenciesMeta)) {
                    if (peer.getValue() instanceof Map && Js.truthy(((Map<?, ?>) peer.getValue()).get("optional"))) {
                        Map<String, @Nullable Object> optional = new LinkedHashMap<>();
                        optional.put("optional", true);
                        meta.put(peer.getKey(), optional);
                    }
                }
                if (!meta.isEmpty()) {
                    result.setPeerDependenciesMeta(meta);
                }
            }
        } else if (!recordedPeers(pkg, release).isEmpty()) {
            Map<String, @Nullable Object> peerPkgs = new LinkedHashMap<>();
            Map<String, @Nullable Object> meta = new LinkedHashMap<>();
            for (Map.Entry<String, PeerDependency> peer : recordedPeers(pkg, release).entrySet()) {
                peerPkgs.put(peer.getKey(), peer.getValue().getVersion());
                if (Boolean.TRUE.equals(peer.getValue().getOptional())) {
                    Map<String, @Nullable Object> optional = new LinkedHashMap<>();
                    optional.put("optional", true);
                    meta.put(peer.getKey(), optional);
                }
            }
            result.setPeerDependencies(peerPkgs);
            if (!meta.isEmpty()) {
                result.setPeerDependenciesMeta(meta);
            }
        }
        Map<String, @Nullable Object> info = resolved.getAdditionalInfo();
        Object engines = info.get("engines");
        if (engines != null && engines != Js.UNDEFINED) {
            Map<String, @Nullable Object> lockEngines = null;
            for (Map.Entry<String, @Nullable Object> engine : Js.entries(engines)) {
                if ("*".equals(engine.getValue())) {
                    continue;
                }
                if (lockEngines == null) {
                    lockEngines = new LinkedHashMap<>();
                }
                lockEngines.put(engine.getKey(), engine.getValue());
            }
            if (lockEngines != null) {
                result.setEngines(lockEngines);
            }
        }
        if (present(info.get("cpu"))) {
            result.setCpu(info.get("cpu"));
        }
        if (present(info.get("os"))) {
            result.setOs(info.get("os"));
        }
        if (present(info.get("libc"))) {
            result.setLibc(info.get("libc"));
        }
        Object bundled = info.get("bundledDependencies");
        Object bundle = info.get("bundleDependencies");
        if (!release.leavesOutAFalseBundledDependencies()) {
            boolean writes = bundled instanceof List || bundle instanceof List ||
                             release.readsBothBundledDependenciesSpellings() &&
                             (bundled instanceof Boolean || bundle instanceof Boolean);
            if (writes) {
                result.setBundledDependencies(present(bundled) ? bundled : bundle);
            }
        } else if (bundled instanceof List && keepsBundledDependencies((List<?>) bundled, release) ||
            Boolean.TRUE.equals(bundled)) {
            result.setBundledDependencies(bundled);
        } else if (bundle instanceof List && keepsBundledDependencies((List<?>) bundle, release) ||
                   Boolean.TRUE.equals(bundle)) {
            result.setBundledDependencies(bundle);
        }
        if (Js.truthy(info.get("deprecated"))) {
            result.setDeprecated(info.get("deprecated"));
        } else if (prevSnapshot != null && prevSnapshot.getDeprecated() != null &&
                   prevSnapshot.getDeprecated() != Js.UNDEFINED &&
                   Js.equals(prevSnapshot.getResolution(), lockfileResolution) &&
                   release.keepsTheRecordedDeprecationOfAnUnchangedResolution()) {
            result.setDeprecated(prevSnapshot.getDeprecated());
        }
        if (resolved.isHasBin()) {
            result.setHasBin(true);
        }
        if (resolved.getPatch() != null) {
            result.setPatched(true);
        }
        if (release.writesRequiresBuild()) {
            if (resolved.getRequiresBuild() != null) {
                if (resolved.getRequiresBuild()) {
                    result.setRequiresBuild(true);
                }
            } else if (prevSnapshot != null) {
                if (Js.truthy(prevSnapshot.getRequiresBuild())) {
                    result.setRequiresBuild(prevSnapshot.getRequiresBuild());
                }
                if (Js.truthy(prevSnapshot.getPrepare())) {
                    result.setPrepare(prevSnapshot.getPrepare());
                }
            } else if (resolved.isPrepare()) {
                result.setPrepare(true);
                result.setRequiresBuild(true);
            } else {
                pendingRequiresBuilds.add(depPath);
            }
        }
        return result;
    }

    // ramda's mergeRight(prev, next): the previous snapshot's resolutions under the new ones
    private static Map<String, @Nullable String> mergeRight(@Nullable Map<String, @Nullable String> prev,
                                                            Map<String, @Nullable String> next) {
        if (prev == null || prev.isEmpty()) {
            return next;
        }
        Map<String, @Nullable String> merged = new LinkedHashMap<>(prev);
        merged.putAll(next);
        return merged;
    }

    // == null in JavaScript
    private static boolean nullish(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED;
    }

    // map[key] === undefined
    private static boolean undefined(Map<String, @Nullable Object> map, String key) {
        return !map.containsKey(key) || map.get(key) == Js.UNDEFINED;
    }

    private static boolean keepsBundledDependencies(List<?> bundledDependencies, PnpmRelease release) {
        return !bundledDependencies.isEmpty() || !release.omitsEmptyBundledDependencies();
    }

    private static boolean present(@Nullable Object value) {
        return value != null && value != Js.UNDEFINED;
    }

    private static Map<String, @Nullable String> updateResolvedDeps(Map<String, String> updatedDeps,
                                                                    Map<String, DependenciesGraphNode> depGraph) {
        Map<String, @Nullable String> out = new LinkedHashMap<>();
        for (Map.Entry<String, String> dep : updatedDeps.entrySet()) {
            String depPath = dep.getValue();
            if (depPath.startsWith("link:")) {
                out.put(dep.getKey(), depPath);
                continue;
            }
            DependenciesGraphNode depNode = depGraph.get(depPath);
            out.put(dep.getKey(), depPathToRef(depPath, dep.getKey(), depNode.getResolvedPackage().getName()));
        }
        return out;
    }

    /**
     * @pnpm/lockfile.pruner {@code pruneSharedLockfile}: the packages reachable from the importers, each marked
     * optional when reached only through optional edges.
     */
    static LockfileObject pruneSharedLockfile(LockfileObject lockfile,
                                              @Nullable Map<String, DependenciesGraphNode> dependenciesGraph) {
        return pruneSharedLockfile(lockfile, dependenciesGraph, PnpmRelease.PORTED);
    }

    /**
     * {@link #pruneSharedLockfile(LockfileObject, Map)} as {@code release} prunes: pnpm 8's @pnpm/prune-lockfile also
     * marks each package {@code dev: true} where only dev dependencies reach it, {@code dev: false} where only others
     * do, and leaves the graph alone ({@link PnpmRelease#writesTheDevField}).
     */
    static LockfileObject pruneSharedLockfile(LockfileObject lockfile,
                                              @Nullable Map<String, DependenciesGraphNode> dependenciesGraph,
                                              PnpmRelease release) {
        if (release.writesTheDevField()) {
            return pruneSharedLockfileOfPnpm8(lockfile);
        }
        Map<String, PackageSnapshot> copied = new LinkedHashMap<>();
        if (lockfile.getPackages() != null) {
            List<String> devDepPaths = new ArrayList<>();
            List<String> optionalDepPaths = new ArrayList<>();
            List<String> prodDepPaths = new ArrayList<>();
            for (ProjectSnapshot importer : lockfile.getImporters().values()) {
                devDepPaths.addAll(resolvedDepsToDepPaths(importer.getDevDependencies()));
            }
            for (ProjectSnapshot importer : lockfile.getImporters().values()) {
                optionalDepPaths.addAll(resolvedDepsToDepPaths(importer.getOptionalDependencies()));
            }
            for (ProjectSnapshot importer : lockfile.getImporters().values()) {
                prodDepPaths.addAll(resolvedDepsToDepPaths(importer.getDependencies()));
            }
            Set<String> nonOptional = new LinkedHashSet<>();
            Set<String> walked = new LinkedHashSet<>();
            copyDependencySubGraph(copied, nonOptional, lockfile.getPackages(), walked, dependenciesGraph,
                    devDepPaths, false);
            copyDependencySubGraph(copied, nonOptional, lockfile.getPackages(), walked, dependenciesGraph,
                    optionalDepPaths, true);
            copyDependencySubGraph(copied, nonOptional, lockfile.getPackages(), walked, dependenciesGraph,
                    prodDepPaths, false);
        }
        lockfile.setPackages(copied.isEmpty() ? null : copied);
        return lockfile;
    }

    // @pnpm/prune-lockfile's pruneSharedLockfile (pnpm 8.15.9)
    private static LockfileObject pruneSharedLockfileOfPnpm8(LockfileObject lockfile) {
        Map<String, PackageSnapshot> copied = new LinkedHashMap<>();
        if (lockfile.getPackages() != null) {
            List<String> devDepPaths = new ArrayList<>();
            List<String> optionalDepPaths = new ArrayList<>();
            List<String> prodDepPaths = new ArrayList<>();
            for (ProjectSnapshot importer : lockfile.getImporters().values()) {
                devDepPaths.addAll(resolvedDepsToDepPaths(importer.getDevDependencies()));
            }
            for (ProjectSnapshot importer : lockfile.getImporters().values()) {
                optionalDepPaths.addAll(resolvedDepsToDepPaths(importer.getOptionalDependencies()));
            }
            for (ProjectSnapshot importer : lockfile.getImporters().values()) {
                prodDepPaths.addAll(resolvedDepsToDepPaths(importer.getDependencies()));
            }
            Pnpm8Prune ctx = new Pnpm8Prune(copied, lockfile.getPackages());
            ctx.copyDependencySubGraph(devDepPaths, true, false);
            ctx.copyDependencySubGraph(optionalDepPaths, false, true);
            ctx.copyDependencySubGraph(prodDepPaths, false, false);
        }
        lockfile.setPackages(copied.isEmpty() ? null : copied);
        return lockfile;
    }

    private static final class Pnpm8Prune {
        private final Map<String, PackageSnapshot> copiedSnapshots;
        private final Map<String, PackageSnapshot> originalPackages;
        private final Set<String> nonOptional = new HashSet<>();
        private final Set<String> notProdOnly = new HashSet<>();
        private final Set<String> walked = new HashSet<>();

        Pnpm8Prune(Map<String, PackageSnapshot> copiedSnapshots, Map<String, PackageSnapshot> originalPackages) {
            this.copiedSnapshots = copiedSnapshots;
            this.originalPackages = originalPackages;
        }

        void copyDependencySubGraph(List<String> depPaths, boolean dev, boolean optional) {
            for (String depPath : depPaths) {
                if (!walked.add(depPath + ":" + optional + ":" + dev)) {
                    continue;
                }
                PackageSnapshot depLockfile = originalPackages.get(depPath);
                if (depLockfile == null) {
                    continue;
                }
                copiedSnapshots.put(depPath, depLockfile);
                if (optional && !nonOptional.contains(depPath)) {
                    depLockfile.setOptional(true);
                } else {
                    nonOptional.add(depPath);
                    depLockfile.setOptional(null);
                }
                Object current = depLockfile.getDev();
                if (dev) {
                    notProdOnly.add(depPath);
                    depLockfile.setDev(true);
                } else if (Boolean.TRUE.equals(current)) {
                    depLockfile.setDev(null);
                } else if ((current == null || current == Js.UNDEFINED) && !notProdOnly.contains(depPath)) {
                    depLockfile.setDev(false);
                }
                copyDependencySubGraph(resolvedDepsToDepPaths(depLockfile.getDependencies()), dev, optional);
                copyDependencySubGraph(resolvedDepsToDepPaths(depLockfile.getOptionalDependencies()), dev, true);
            }
        }
    }

    private static List<String> resolvedDepsToDepPaths(@Nullable Map<String, @Nullable String> deps) {
        List<String> out = new ArrayList<>();
        if (deps == null) {
            return out;
        }
        for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
            String depPath = dep.getValue() == null ? null : DepPath.refToRelative(dep.getValue(), dep.getKey());
            if (depPath != null) {
                out.add(depPath);
            }
        }
        return out;
    }

    private static void copyDependencySubGraph(Map<String, PackageSnapshot> copied, Set<String> nonOptional,
                                               Map<String, PackageSnapshot> originalPackages, Set<String> walked,
                                               @Nullable Map<String, DependenciesGraphNode> dependenciesGraph,
                                               List<String> depPaths, boolean optional) {
        for (String depPath : depPaths) {
            String key = depPath + ":" + optional;
            if (!walked.add(key)) {
                continue;
            }
            PackageSnapshot depLockfile = originalPackages.get(depPath);
            if (depLockfile == null) {
                continue;
            }
            copied.put(depPath, depLockfile);
            DependenciesGraphNode graphNode = dependenciesGraph == null ? null : dependenciesGraph.get(depPath);
            if (optional && !nonOptional.contains(depPath)) {
                depLockfile.setOptional(true);
                if (graphNode != null) {
                    graphNode.setOptional(true);
                }
            } else {
                nonOptional.add(depPath);
                depLockfile.setOptional(null);
                if (graphNode != null) {
                    graphNode.setOptional(false);
                }
            }
            copyDependencySubGraph(copied, nonOptional, originalPackages, walked, dependenciesGraph,
                    resolvedDepsToDepPaths(depLockfile.getDependencies()), optional);
            copyDependencySubGraph(copied, nonOptional, originalPackages, walked, dependenciesGraph,
                    resolvedDepsToDepPaths(depLockfile.getOptionalDependencies()), true);
        }
    }

    /**
     * getCatalogSnapshots.ts: the catalog entries the importers' direct dependencies resolved through, and those the
     * peers of the graph's directory packages did ({@link PnpmRelease#recordsTheCatalogEntriesOfDirectoryPeers}).
     */
    static Map<String, @Nullable Object> getCatalogSnapshots(
            List<ResolveDependencyTree.ResolvedDirectDependency> resolvedDirectDeps,
            Map<String, DependenciesGraphNode> graph, Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
            PnpmRelease release) {
        Map<String, @Nullable Object> ofDirectDeps = addDirectDependencies(new LinkedHashMap<>(), resolvedDirectDeps);
        Map<String, @Nullable Object> ofPeersToo = addDirectDependencies(directoryPeerCatalogs(graph, catalogs),
                resolvedDirectDeps);
        return ofPeersToo.equals(ofDirectDeps) || !release.recordsTheCatalogEntriesOfDirectoryPeers() ? ofDirectDeps :
                ofPeersToo;
    }

    // of several versions a peer was taken at, the lowest as a string
    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> directoryPeerCatalogs(
            Map<String, DependenciesGraphNode> graph,
            Map<String, @Nullable Map<String, @Nullable Object>> catalogs) {
        Map<String, @Nullable Object> snapshots = new LinkedHashMap<>();
        for (DependenciesGraphNode node : graph.values()) {
            ResolveDependencies.ResolvedPackage pkg = node.getResolvedPackage();
            if (!"directory".equals(pkg.getResolution().get("type"))) {
                continue;
            }
            for (Map.Entry<String, PeerDependency> peer : pkg.getDeclaredPeerDependencies().entrySet()) {
                String alias = peer.getKey();
                String name = Catalogs.parseCatalogProtocol(peer.getValue().getVersion());
                Map<String, @Nullable Object> catalog = name == null ||
                                                        !pkg.getPeerDependencies().containsKey(alias) ? null :
                        catalogs.get(name);
                Object specifier = catalog == null ? null : catalog.get(alias);
                if (specifier == null) {
                    continue;
                }
                DependenciesGraphNode provider = graph.get(node.getChildren().get(alias));
                String version = provider == null ? Js.string(specifier) : provider.getResolvedPackage().getVersion();
                Map<String, @Nullable Object> entries = (Map<String, @Nullable Object>) snapshots.computeIfAbsent(name,
                        k -> new LinkedHashMap<>());
                Map<String, @Nullable Object> previous = (Map<String, @Nullable Object>) entries.get(alias);
                if (previous == null || version.compareTo(Js.string(previous.get("version"))) < 0) {
                    Map<String, @Nullable Object> entry = new LinkedHashMap<>();
                    entry.put("specifier", specifier);
                    entry.put("version", version);
                    entries.put(alias, entry);
                }
            }
        }
        return snapshots;
    }

    private static Map<String, @Nullable Object> addDirectDependencies(
            Map<String, @Nullable Object> catalogSnapshots,
            List<ResolveDependencyTree.ResolvedDirectDependency> resolvedDirectDeps) {
        for (ResolveDependencyTree.ResolvedDirectDependency dep : resolvedDirectDeps) {
            if (dep.getCatalogLookup() == null) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, @Nullable Object> snapshot = (Map<String, @Nullable Object>) catalogSnapshots
                    .computeIfAbsent(dep.getCatalogLookup().getCatalogName(), k -> new LinkedHashMap<>());
            Map<String, @Nullable Object> entry = new LinkedHashMap<>();
            entry.put("specifier", dep.getCatalogLookup().getSpecifier());
            entry.put("version", dep.getVersion() == null ? Js.UNDEFINED : dep.getVersion());
            snapshot.put(dep.getAlias(), entry);
        }
        return catalogSnapshots;
    }
}
