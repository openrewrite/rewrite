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
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.DependenciesTreeNode;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.NodeId;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PkgAddress;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolutionContext;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.WantedDependency;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/installing.deps-resolver src/resolveDependencyTree.ts, src/toResolveImporter.ts,
 * src/getWantedDependencies.ts and src/validatePeerDependencies.ts (pnpm 11.2.2).
 */
final class ResolveDependencyTree {

    /**
     * The catalog lookup resolveDependencyTree attaches to a direct dependency saved to {@code saveCatalogName}: its
     * {@code userSpecifiedBareSpecifier}, or null where the default catalog already holds the alias or there is none.
     */
    static @Nullable String catalogLookup(String alias, @Nullable String saveCatalogName,
                                          @Nullable Map<String, @Nullable Object> defaultCatalog) {
        if (saveCatalogName == null || defaultCatalog != null && defaultCatalog.get(alias) != null) {
            return null;
        }
        return "catalog:" + ("default".equals(saveCatalogName) ? "" : saveCatalogName);
    }

    private ResolveDependencyTree() {
    }

    /**
     * One project to resolve: its importer id, directory and manifest, and the dependencies the install wants.
     */
    @Getter
    static final class Importer {
        private final String id;
        private final String rootDir;
        private final Map<String, @Nullable Object> manifest;
        private final List<WantedDependency> wantedDependencies;

        Importer(String id, String rootDir, Map<String, @Nullable Object> manifest,
                 List<WantedDependency> wantedDependencies) {
            this.id = id;
            this.rootDir = rootDir;
            this.manifest = manifest;
            this.wantedDependencies = wantedDependencies;
        }
    }

    /**
     * {@code ResolvedDirectDependency}, or a {@code LinkedDependency} when {@link PkgAddress#isLinkedDependency}.
     */
    @Value
    static class ResolvedDirectDependency {
        String alias;
        boolean optional;
        boolean dev;
        Map<String, @Nullable Object> resolution;
        String pkgId;

        @Nullable
        String version;

        @Nullable
        String name;

        ResolveDependencies.@Nullable CatalogLookup catalogLookup;

        @Nullable
        String normalizedBareSpecifier;

        boolean linkedDependency;
    }

    @Value
    static class ResolvedImporter {
        List<ResolvedDirectDependency> directDependencies;
        Map<String, NodeId> directNodeIdsByAlias;
        List<ResolvedDirectDependency> linkedDependencies;

        /**
         * From 11.11.0: the nodes of the direct dependencies that are peer providers attached for reuse.
         */
        Set<NodeId> hoistedPeerProviderNodeIds;

        /**
         * From 11.28.12: the optional peers left unbound because their candidate was rejected.
         */
        Set<String> rejectedOptionalPeers;
    }

    @Value
    static class Result {
        Map<NodeId, DependenciesTreeNode> dependenciesTree;
        Map<String, ResolvedImporter> resolvedImporters;

        @Nullable
        Map<String, String> time;

        Set<String> allPeerDepNames;
        List<ResolveDependencies.PolicyViolation> resolutionPolicyViolations;
    }

    /**
     * getWantedDependencies.ts: the manifest's dependency fields (peers first under auto-install), each with its
     * group.
     */
    static List<WantedDependency> getWantedDependencies(Map<String, @Nullable Object> pkg, boolean autoInstallPeers) {
        return getWantedDependencies(pkg, autoInstallPeers, PnpmRelease.PORTED);
    }

    /**
     * {@link #getWantedDependencies(Map, boolean)} as {@code release} reads the project: from 11.4.0 a dependency
     * name no npm package can have is an error ({@link PnpmRelease#rejectsAnInvalidDependencyName}).
     */
    static List<WantedDependency> getWantedDependencies(Map<String, @Nullable Object> pkg, boolean autoInstallPeers,
                                                        PnpmRelease release) {
        return getWantedDependencies(pkg, autoInstallPeers, null, release);
    }

    /**
     * {@link #getWantedDependencies(Map, boolean, PnpmRelease)} of the project {@code projectDir}, which from 11.28.10
     * the error names ({@link PnpmRelease#namesTheProjectOfAnInvalidDependencyName}).
     */
    static List<WantedDependency> getWantedDependencies(Map<String, @Nullable Object> pkg, boolean autoInstallPeers,
                                                        @Nullable String projectDir, PnpmRelease release) {
        for (String field : new String[]{"dependencies", "devDependencies", "optionalDependencies",
                "peerDependencies"}) {
            try {
                ResolveDependencies.assertValidDependencyAliases(pkg.get(field), "The current package", release);
            } catch (PnpmError e) {
                if (projectDir != null && release.namesTheProjectOfAnInvalidDependencyName()) {
                    ResolveDependencies.assertValidDependencyAliases(pkg.get(field), "The project at \"" + projectDir +
                                                                                     "\"", release);
                }
                throw e;
            }
        }
        Map<String, @Nullable Object> dependencies = ResolveDependencies.asMap(pkg.get("dependencies"));
        Map<String, @Nullable Object> devDependencies = ResolveDependencies.asMap(pkg.get("devDependencies"));
        Map<String, @Nullable Object> optionalDependencies =
                ResolveDependencies.asMap(pkg.get("optionalDependencies"));
        Map<String, @Nullable Object> peerDependencies = ResolveDependencies.asMap(pkg.get("peerDependencies"));
        Map<String, @Nullable Object> dependenciesMeta = ResolveDependencies.asMap(pkg.get("dependenciesMeta"));
        Map<String, @Nullable Object> depsToInstall = new LinkedHashMap<>();
        depsToInstall.putAll(devDependencies);
        depsToInstall.putAll(dependencies);
        depsToInstall.putAll(optionalDependencies);
        depsToInstall = Js.ordered(depsToInstall);
        if (autoInstallPeers) {
            Map<String, @Nullable Object> withPeers = new LinkedHashMap<>(peerDependencies);
            withPeers.putAll(depsToInstall);
            depsToInstall = Js.ordered(withPeers);
        }
        List<WantedDependency> wanted = new ArrayList<>();
        for (String alias : Js.keys(depsToInstall)) {
            String depType;
            if (optionalDependencies.get(alias) != null) {
                depType = "optional";
            } else if (dependencies.get(alias) != null) {
                depType = "prod";
            } else if (devDependencies.get(alias) != null) {
                depType = "dev";
            } else if (peerDependencies.get(alias) != null) {
                depType = "prod";
            } else {
                depType = null;
            }
            String bareSpecifier = Js.string(depsToInstall.get(alias));
            WantedDependency dependency = new WantedDependency(alias, bareSpecifier, "dev".equals(depType),
                    "optional".equals(depType));
            Object meta = dependenciesMeta.get(alias);
            if (meta instanceof Map && ((Map<?, ?>) meta).get("injected") instanceof Boolean) {
                dependency.setInjected((Boolean) ((Map<?, ?>) meta).get("injected"));
            }
            dependency.setPrevSpecifier(bareSpecifier);
            wanted.add(dependency);
        }
        return wanted;
    }

    /**
     * validatePeerDependencies.ts: each of a project's peer ranges is a semver range, a workspace: or a catalog: spec.
     */
    static void validatePeerDependencies(String rootDir, Map<String, @Nullable Object> manifest) {
        validatePeerDependencies(rootDir, manifest, PnpmRelease.PORTED);
    }

    /**
     * {@link #validatePeerDependencies(String, Map)} as {@code release} validates them: from 11.14.0 a dependency
     * specifier passes too, and the hint names it ({@link PnpmRelease#readsAPeerRangeOutOfItsSpecifier}).
     */
    static void validatePeerDependencies(String rootDir, Map<String, @Nullable Object> manifest,
                                         PnpmRelease release) {
        if (!release.validatesProjectPeerSpecifiers()) {
            return;
        }
        Map<String, @Nullable Object> peerDependencies = ResolveDependencies.asMap(manifest.get("peerDependencies"));
        Object name = manifest.get("name");
        String projectId = name != null ? Js.string(name) : rootDir;
        for (String depName : Js.keys(peerDependencies)) {
            String version = Js.string(peerDependencies.get(depName));
            if (release.acceptsAWorkspaceOrCatalogPeerWithinARange() ?
                    ReadPackageHook.isValidPeerRange(version, release) :
                    ResolveDependencies.validRange(version, release) != null ||
                    version.startsWith("workspace:") || version.startsWith("catalog:")) {
                continue;
            }
            boolean acceptable = ReadPackageHook.isAcceptablePeerSpec(version, release);
            boolean readsSpecifiers = release.readsAPeerRangeOutOfItsSpecifier();
            if (acceptable && readsSpecifiers) {
                continue;
            }
            throw new PnpmError("INVALID_PEER_DEPENDENCY_SPECIFICATION", "The peerDependencies field named '" +
                    depName + "' of package '" + projectId + "' has an invalid value: '" + version + "'",
                    readsSpecifiers ? "The values in peerDependencies should be a valid semver range, a " +
                                      "`workspace:`/`catalog:` spec, or a dependency specifier such as a " +
                                      "named-registry (`<registry>:<version>`), `npm:`, `file:`, or git/URL spec" :
                            "The values in peerDependencies should be either a valid semver range, a `workspace:` " +
                            "spec, or a `catalog:` spec");
        }
    }

    /**
     * {@code resolveRootRuntimeNodeVersion} (11.28.0): the Node.js version the root project's {@code node} runtime
     * dependency resolves to, ahead of the other dependencies, whose engines are checked as each is requested. The
     * port's install never requests an update of it.
     */
    private static @Nullable String resolveRootRuntimeNodeVersion(List<Importer> importers, ResolutionContext ctx) {
        String[] locked = findLockedNodeRuntime(ctx.getWantedLockfile(), ".");
        Importer rootImporter = null;
        for (Importer importer : importers) {
            if (".".equals(importer.getId())) {
                rootImporter = importer;
                break;
            }
        }
        if (rootImporter == null) {
            return locked == null ? null : locked[1];
        }
        WantedDependency wantedNode = null;
        for (WantedDependency dep : rootImporter.getWantedDependencies()) {
            if ("node".equals(dep.getAlias()) && dep.getBareSpecifier().startsWith("runtime:")) {
                wantedNode = dep;
                break;
            }
        }
        if (wantedNode == null) {
            return null;
        }
        if (locked != null && wantedNode.getBareSpecifier().equals(locked[0])) {
            return locked[1];
        }
        PackageRequester.RequestPackageOptions request = new PackageRequester.RequestPackageOptions();
        request.lockfileDir = ctx.getLockfileDir();
        request.preferredVersions = PreferredVersions.ByName.of(new LinkedHashMap<>());
        request.projectDir = rootImporter.getRootDir();
        Map<String, @Nullable Object> manifest = ctx.getStoreController().requestPackage(wantedNode, request)
                .getManifest();
        Object version = manifest == null ? null : manifest.get("version");
        return version instanceof String ? (String) version : null;
    }

    // prefIsLocalTarball: a file: spec of a .tgz, from 11.28.0 of any local tarball name in any case
    // (PnpmRelease#readsABzip2TarballAsALocalTarball), asked where the two differ
    private static boolean prefIsLocalTarball(String bareSpecifier, PnpmRelease release) {
        boolean before1128 = bareSpecifier.startsWith("file:") && bareSpecifier.endsWith(".tgz");
        boolean from1128 = bareSpecifier.startsWith("file:") && LOCAL_TARBALL_PATTERN.matcher(bareSpecifier).find();
        return before1128 == from1128 || !release.readsABzip2TarballAsALocalTarball() ? before1128 : from1128;
    }

    private static final Pattern LOCAL_TARBALL_PATTERN = Pattern.compile("\\.(?:tgz|tar\\.gz|tar|tar\\.bz2|tbz2|tbz)$",
            Pattern.CASE_INSENSITIVE);

    /**
     * {@code DirectDependencySpecs}: by alias, the semver ranges the projects declare and, from 11.28.12, the versions
     * the lock resolves those of them that are no exact version to, where a project has the alias as a peer alone.
     */
    @Value
    private static class DirectDependencySpecs {
        Map<String, Set<String>> ranges = new LinkedHashMap<>();
        Map<String, Set<String>> rangePins = new LinkedHashMap<>();
    }

    // collectDirectDependencySpecs (11.28.0): each package's distinct semver ranges in the importers' dependencies,
    // devDependencies and optionalDependencies, a catalog: one as its entry
    @SuppressWarnings("unchecked")
    private static DirectDependencySpecs collectDirectDependencySpecs(List<Importer> importers,
                                                                      ResolutionContext ctx) {
        Set<String> peerAliases = new HashSet<>();
        for (Importer importer : importers) {
            Object peers = importer.getManifest().get("peerDependencies");
            if (peers instanceof Map) {
                for (String alias : Js.keys((Map<String, @Nullable Object>) peers)) {
                    if (!declaresAsDependency(importer.getManifest(), alias)) {
                        peerAliases.add(alias);
                    }
                }
            }
        }
        DirectDependencySpecs specs = new DirectDependencySpecs();
        for (Importer importer : importers) {
            ProjectSnapshot snapshot = ctx.getWantedLockfile().getImporters().get(importer.getId());
            for (String field : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
                Object deps = importer.getManifest().get(field);
                if (!(deps instanceof Map)) {
                    continue;
                }
                for (String alias : Js.keys((Map<String, @Nullable Object>) deps)) {
                    String bareSpecifier = Js.string(((Map<String, @Nullable Object>) deps).get(alias));
                    Catalogs.Resolution catalogLookup = Catalogs.resolveFromCatalog(ctx.getCatalogs(), alias,
                            bareSpecifier, ctx.getRelease());
                    String spec = "found".equals(catalogLookup.getType()) && catalogLookup.getSpecifier() != null ?
                            catalogLookup.getSpecifier() : bareSpecifier;
                    if (ctx.getRelease().underSemver(semver -> NodeSemver.validRange(spec,
                            NodeSemver.Options.DEFAULT.release(semver))) == null) {
                        continue;
                    }
                    if (snapshot != null && peerAliases.contains(alias)) {
                        recordRangePin(specs.getRangePins(), alias, spec, snapshot, ctx);
                    }
                    specs.getRanges().computeIfAbsent(alias, a -> new LinkedHashSet<>()).add(spec);
                }
            }
        }
        return specs;
    }

    private static void recordRangePin(Map<String, Set<String>> rangePins, String alias, String spec,
                                       ProjectSnapshot snapshot, ResolutionContext ctx) {
        PnpmRelease release = ctx.getRelease();
        String reference = null;
        for (Map<String, @Nullable String> deps : Arrays.asList(snapshot.getOptionalDependencies(),
                snapshot.getDevDependencies(), snapshot.getDependencies())) {
            if (reference == null && deps != null) {
                reference = deps.get(alias);
            }
        }
        if (!Js.truthy(reference) || cleanVersion(spec, release) != null) {
            return;
        }
        String[] pinned = ResolveDependencies.getPinnedNameVer(ctx.getWantedLockfile(), reference, alias, release);
        if (pinned != null && satisfiesLoosely(pinned[1], spec, release)) {
            rangePins.computeIfAbsent(alias, a -> new LinkedHashSet<>()).add(pinned[1]);
        }
    }

    private static @Nullable String cleanVersion(String spec, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.clean(spec, NodeSemver.Options.DEFAULT.release(semver)));
    }

    private static boolean satisfiesLoosely(String version, String range, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.satisfies(version, range,
                NodeSemver.Options.LOOSE.release(semver)));
    }

    // findStalePeerPins (11.28.0): by alias, the locked versions of the importer's auto-installed peers that no
    // project's specifier of the package accepts, where one of them meets the peer range; from 11.28.7 that one of
    // those specifiers rejects (PnpmRelease#releasesAPeerPinAnyOverlappingSpecifierRejects)
    @SuppressWarnings("unchecked")
    private static Map<String, String> findStalePeerPins(Map<String, @Nullable String> resolvedDependencies,
                                                         DirectDependencySpecs directDependencySpecs,
                                                         Map<String, @Nullable Object> manifest,
                                                         ResolutionContext ctx) {
        Map<String, String> stale = new LinkedHashMap<>();
        Object peerDependencies = manifest.get("peerDependencies");
        if (!(peerDependencies instanceof Map)) {
            return stale;
        }
        PnpmRelease release = ctx.getRelease();
        for (String alias : Js.keys((Map<String, @Nullable Object>) peerDependencies)) {
            String peerRange = Js.string(((Map<String, @Nullable Object>) peerDependencies).get(alias));
            if (!resolvedDependencies.containsKey(alias) || declaresAsDependency(manifest, alias) ||
                release.underSemver(semver -> NodeSemver.validRange(peerRange,
                        NodeSemver.Options.DEFAULT.release(semver))) == null) {
                continue;
            }
            Set<String> directSpecs = directDependencySpecs.getRanges().get(alias);
            if (directSpecs == null) {
                continue;
            }
            List<String> overlappingSpecs = new ArrayList<>();
            for (String spec : directSpecs) {
                if (release.underSemver(semver -> NodeSemver.intersects(spec, peerRange,
                        NodeSemver.Options.DEFAULT.release(semver)))) {
                    overlappingSpecs.add(spec);
                }
            }
            if (overlappingSpecs.isEmpty()) {
                continue;
            }
            String reference = resolvedDependencies.get(alias);
            String[] pinned = reference == null ? null :
                    ResolveDependencies.getPinnedNameVer(ctx.getWantedLockfile(), reference, alias, release);
            if (pinned == null) {
                continue;
            }
            boolean accepted = false;
            boolean rejected = false;
            for (String spec : overlappingSpecs) {
                boolean satisfies = satisfiesLoosely(pinned[1], spec, release);
                accepted |= satisfies;
                rejected |= !satisfies;
            }
            if ((release.releasesAPeerPinAnyOverlappingSpecifierRejects() ? rejected : !accepted) &&
                !isCurrentRangePin(pinned[1], alias, peerRange, overlappingSpecs, directDependencySpecs, release)) {
                stale.put(alias, pinned[1]);
            }
        }
        return stale;
    }

    // isStalePeerPin's range pins (11.28.12): whether a project's range still records the pin, which then stays unless
    // a specifier names another version the peer range takes (PnpmRelease#keepsAPeerPinAProjectsRangeRecords)
    private static boolean isCurrentRangePin(String version, String alias, String peerRange,
                                             List<String> overlappingSpecs, DirectDependencySpecs directSpecs,
                                             PnpmRelease release) {
        if (!directSpecs.getRangePins().getOrDefault(alias, Collections.emptySet()).contains(version)) {
            return false;
        }
        for (String spec : overlappingSpecs) {
            String exact = cleanVersion(spec, release);
            if (exact != null && !exact.equals(version) && satisfiesLoosely(exact, peerRange, release)) {
                return false;
            }
        }
        return release.keepsAPeerPinAProjectsRangeRecords();
    }

    private static boolean declaresAsDependency(Map<String, @Nullable Object> manifest, String alias) {
        return declares(manifest, "dependencies", alias) || declares(manifest, "devDependencies", alias) ||
               declares(manifest, "optionalDependencies", alias);
    }

    @SuppressWarnings("unchecked")
    private static boolean declares(Map<String, @Nullable Object> manifest, String field, String alias) {
        Object deps = manifest.get(field);
        Object spec = deps instanceof Map ? ((Map<String, @Nullable Object>) deps).get(alias) : null;
        return spec != null && spec != Js.UNDEFINED;
    }

    // releaseStalePeerPins (11.28.0): the peers dropped from the importer's locked dependencies, and the lock's weight
    // from their locked versions in a copy of the preferred versions; from 11.28.7 from the versions a project's
    // specifier names exactly too (PnpmRelease#releasesAPeerPinAnyOverlappingSpecifierRejects)
    static PreferredVersions.ByName releaseStalePeerPins(Map<String, String> stalePeerPins,
                                                         Map<String, Set<String>> directSpecsByName,
                                                         PreferredVersions.ByName preferredVersions,
                                                         Map<String, @Nullable String> resolvedDependencies,
                                                         PnpmRelease release) {
        PreferredVersions.ByName released = PreferredVersions.ByName.of(preferredVersions.spreadOwn());
        for (Map.Entry<String, String> pin : stalePeerPins.entrySet()) {
            String alias = pin.getKey();
            resolvedDependencies.remove(alias);
            Map<String, PreferredVersions.Selector> existing = preferredVersions.get(alias);
            if (existing == null) {
                continue;
            }
            List<String> versions = new ArrayList<>(Collections.singletonList(pin.getValue()));
            if (release.releasesAPeerPinAnyOverlappingSpecifierRejects()) {
                for (String spec : directSpecsByName.getOrDefault(alias, Collections.emptySet())) {
                    String version = cleanVersion(spec, release);
                    if (version != null) {
                        versions.add(version);
                    }
                }
            }
            Map<String, PreferredVersions.Selector> selectors = new LinkedHashMap<>(existing);
            for (String version : versions) {
                removeLockfileWeight(selectors, version, release);
            }
            released.put(alias, selectors);
        }
        return released;
    }

    private static void removeLockfileWeight(Map<String, PreferredVersions.Selector> selectors, String version,
                                             PnpmRelease release) {
        PreferredVersions.Selector selector = selectors.get(version);
        if (selector == null || selector.getWeight() == null || !"version".equals(selector.getSelectorType()) ||
            !PreferredVersions.pinnedByLockfile(selector.getWeight(), release)) {
            return;
        }
        long manifestWeight = selector.getWeight() - PreferredVersions.existingVersionSelectorWeight(release);
        if (manifestWeight > 0) {
            selectors.put(version, PreferredVersions.Selector.of("version", manifestWeight));
        } else {
            selectors.remove(version);
        }
    }

    /**
     * findLockedRootNodeRuntime.ts {@code findLockedNodeRuntime}: {specifier, version} of an importer's node runtime
     * dependency.
     */
    static String @Nullable [] findLockedNodeRuntime(LockfileObject lockfile, String projectId) {
        ProjectSnapshot importer = lockfile.getImporters().get(projectId);
        if (importer == null) {
            return null;
        }
        for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> deps = importer.field(depType);
            String ref = deps == null ? null : deps.get("node");
            if (ref != null && ref.startsWith("runtime:")) {
                return new String[]{importer.getSpecifiers().get("node"), ref.substring("runtime:".length())};
            }
        }
        return null;
    }

    static Result resolveDependencyTree(List<Importer> importers, ResolutionContext ctx,
                                        PreferredVersions.ByName preferredVersions) {
        if (ctx.isCheckEnginesAgainstRootRuntime()) {
            ctx.setNodeVersion(resolveRootRuntimeNodeVersion(importers, ctx));
        }
        // 11.7.0's context: each importer's place in the install, by which the claims on a package's children are
        // ordered (PnpmRelease#resolvesSharedChildrenInADeterministicContext)
        for (int index = 0; index < importers.size(); index++) {
            ctx.getImporterResolutionOrder().put(importers.get(index).getId(), index);
        }
        DirectDependencySpecs directSpecs = null;
        if (ctx.isAutoInstallPeers() && ctx.getRelease().releasesStaleAutoInstalledPeerPins()) {
            for (Importer importer : importers) {
                Object peers = importer.getManifest().get("peerDependencies");
                if (peers != null && peers != Js.UNDEFINED) {
                    directSpecs = collectDirectDependencySpecs(importers, ctx);
                    break;
                }
            }
        }
        List<ResolveDependencies.ImporterToResolve> resolveArgs = new ArrayList<>();
        for (Importer importer : importers) {
            validatePeerDependencies(importer.getRootDir(), importer.getManifest(), ctx.getRelease());
            List<WantedDependency> wantedDependencies = new ArrayList<>();
            for (WantedDependency dep : importer.getWantedDependencies()) {
                String spec = dep.getBareSpecifier();
                dep.setUpdateDepth(prefIsLocalTarball(spec, ctx.getRelease()) ? 0 : -1);
                wantedDependencies.add(dep);
            }
            ProjectSnapshot projectSnapshot = ctx.getWantedLockfile().getImporters().get(importer.getId());
            boolean proceed = ".".equals(importer.getId());
            for (WantedDependency dep : wantedDependencies) {
                proceed |= dep.isNew();
            }
            ResolveDependencies.ParentPkg parentPkg = new ResolveDependencies.ParentPkg(NodeId.of(importer.getId()),
                    true, importer.getRootDir(), false, importer.getId(), null);
            ResolveDependencies.ResolvedDependenciesOptions options =
                    new ResolveDependencies.ResolvedDependenciesOptions(parentPkg);
            options.setCurrentDepth(0);
            List<String> parentIds = new ArrayList<>();
            parentIds.add(importer.getId());
            options.setParentIds(parentIds);
            options.setProceed(proceed);
            Map<String, @Nullable String> resolvedDependencies = new LinkedHashMap<>();
            if (projectSnapshot.getDependencies() != null) {
                resolvedDependencies.putAll(projectSnapshot.getDependencies());
            }
            if (projectSnapshot.getDevDependencies() != null) {
                resolvedDependencies.putAll(projectSnapshot.getDevDependencies());
            }
            if (projectSnapshot.getOptionalDependencies() != null) {
                resolvedDependencies.putAll(projectSnapshot.getOptionalDependencies());
            }
            PreferredVersions.ByName importerPreferredVersions = preferredVersions;
            Map<String, String> stalePeerPins = directSpecs == null ? Collections.emptyMap() :
                    findStalePeerPins(resolvedDependencies, directSpecs, importer.getManifest(), ctx);
            if (!stalePeerPins.isEmpty()) {
                importerPreferredVersions = releaseStalePeerPins(stalePeerPins, directSpecs.getRanges(), preferredVersions,
                        resolvedDependencies, ctx.getRelease());
            }
            options.setResolvedDependencies(resolvedDependencies);
            options.setUpdateDepth(-1);
            options.setPrefix(importer.getRootDir());
            ResolveDependencies.ParentPkgAliases parentPkgAliases = new ResolveDependencies.ParentPkgAliases();
            for (WantedDependency dep : wantedDependencies) {
                if (Js.truthy(dep.getAlias())) {
                    parentPkgAliases.put(dep.getAlias(), Boolean.TRUE);
                }
            }
            ResolveDependencies.ImporterToResolve arg = new ResolveDependencies.ImporterToResolve(
                    importerPreferredVersions, parentPkgAliases, wantedDependencies, options);
            arg.setUpdatePackageManifest(false);
            resolveArgs.add(arg);
        }
        ResolveDependencies.RootResult root = ctx.getLoop().await(
                ResolveDependencies.resolveRootDependencies(ctx, resolveArgs));

        for (ResolveDependencies.PendingNode pendingNode : ctx.getPendingNodes()) {
            DependenciesTreeNode node = new DependenciesTreeNode(pendingNode.getResolvedPackage(),
                    pendingNode.getDepth());
            node.setInstallable(pendingNode.isInstallable());
            node.setLockedPeerContext(pendingNode.getLockedPeerContext());
            node.setPreviousDepPath(pendingNode.getPreviousDepPath());
            String id = pendingNode.getResolvedPackage().getId();
            node.setLazyChildren(() -> ResolveDependencies.buildTree(ctx, id, pendingNode.getParentIds(),
                    ctx.getChildrenByParentId().get(id), pendingNode.getDepth() + 1, pendingNode.isInstallable()));
            ctx.getDependenciesTree().put(pendingNode.getNodeId(), node);
        }

        Map<String, ResolvedImporter> resolvedImporters = new LinkedHashMap<>();
        for (int i = 0; i < importers.size(); i++) {
            Importer importer = importers.get(i);
            List<PkgAddress> directDeps = dedupeSameAliasDirectDeps(root.getPkgAddressesByImporters().get(i),
                    importer.getWantedDependencies());
            List<ResolvedDirectDependency> directDependencies = new ArrayList<>();
            List<ResolvedDirectDependency> linkedDependencies = new ArrayList<>();
            Map<String, NodeId> directNodeIdsByAlias = new LinkedHashMap<>();
            Set<NodeId> hoistedPeerProviderNodeIds = new LinkedHashSet<>();
            for (PkgAddress dep : directDeps) {
                if (dep.isLinkedDependency()) {
                    ResolvedDirectDependency linked = new ResolvedDirectDependency(dep.getAlias(), dep.isOptional(),
                            dep.isDev(), dep.getResolution() == null ? new LinkedHashMap<>() : dep.getResolution(),
                            dep.getPkgId(), dep.getVersion(), dep.getName(), dep.getCatalogLookup(),
                            dep.getNormalizedBareSpecifier(), true);
                    directDependencies.add(linked);
                    linkedDependencies.add(linked);
                    continue;
                }
                ResolveDependencies.ResolvedPackage resolvedPackage =
                        ctx.getDependenciesTree().get(dep.getNodeId()).getResolvedPackage();
                directDependencies.add(new ResolvedDirectDependency(dep.getAlias(), resolvedPackage.isOptional(),
                        resolvedPackage.isDev(), resolvedPackage.getResolution(), resolvedPackage.getId(),
                        resolvedPackage.getVersion(), resolvedPackage.getName(), dep.getCatalogLookup(),
                        dep.getNormalizedBareSpecifier(), false));
                directNodeIdsByAlias.put(dep.getAlias(), dep.getNodeId());
                if (dep.isHoistedPeerProvider()) {
                    hoistedPeerProviderNodeIds.add(dep.getNodeId());
                }
            }
            resolvedImporters.put(importer.getId(), new ResolvedImporter(directDependencies, directNodeIdsByAlias,
                    linkedDependencies, hoistedPeerProviderNodeIds,
                    root.getRejectedOptionalPeersByImporters().get(i)));
        }
        return new Result(ctx.getDependenciesTree(), resolvedImporters, root.getTime(), ctx.getAllPeerDepNames(),
                ctx.getResolutionPolicyViolations());
    }

    private static List<PkgAddress> dedupeSameAliasDirectDeps(List<PkgAddress> directDeps,
                                                              List<WantedDependency> wantedDependencies) {
        Map<String, PkgAddress> deps = new LinkedHashMap<>();
        for (PkgAddress directDep : directDeps) {
            String alias = directDep.getAlias();
            if (!deps.containsKey(alias)) {
                deps.put(alias, directDep);
            } else {
                for (WantedDependency wanted : wantedDependencies) {
                    boolean same = Js.truthy(wanted.getAlias()) ? wanted.getAlias().equals(alias) :
                            wanted.getBareSpecifier().equals(directDep.getNormalizedBareSpecifier());
                    if (same) {
                        if (wanted.isNew()) {
                            deps.put(alias, directDep);
                        }
                        break;
                    }
                }
            }
        }
        return new ArrayList<>(deps.values());
    }
}
