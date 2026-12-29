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
import org.openrewrite.javascript.internal.lock.pnpm.NonLocalSubdeps.ParentIdentity;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ImporterToResolve;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.MissingPeerInfo;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.PkgAddress;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolutionContext;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.RootDep;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.openrewrite.javascript.internal.lock.pnpm.NonLocalSubdeps.isForbiddenManifestSpec;
import static org.openrewrite.javascript.internal.lock.pnpm.NonLocalSubdeps.overrideAuthorizesSpec;
import static org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.asMap;

/**
 * Port of @pnpm/installing.deps-resolver src/nonLocalPeerTracking.ts (pnpm 11.29.0): whether one importer may have a
 * peer hoisted into it whose specifier names a place of the file system, which a package that is not local may not ask
 * for by itself.
 */
final class NonLocalPeerTracking {

    private final ResolutionContext ctx;
    private final ImporterToResolve importer;
    private final List<RootDep> workspaceRootDeps;
    private final NonLocalPeerClosure reachability;

    NonLocalPeerTracking(ResolutionContext ctx, ImporterToResolve importer, List<PkgAddress> pkgAddresses,
                         List<RootDep> workspaceRootDeps) {
        this.ctx = ctx;
        this.importer = importer;
        this.workspaceRootDeps = workspaceRootDeps;
        this.reachability = new NonLocalPeerClosure(ctx, importer, pkgAddresses);
    }

    /**
     * Rejects a hoisted required peer that names a place of the file system, unless an override, the workspace root, a
     * local package the importer reaches, or the hooks of every package that declares it ask for it too.
     */
    void assertHoistedPeersAllowed(List<Map.Entry<String, MissingPeerInfo>> missingRequiredPeers,
                                   Map<String, String> hoistedDependencies) {
        for (Map.Entry<String, String> hoisted : hoistedDependencies.entrySet()) {
            String alias = hoisted.getKey();
            String spec = hoisted.getValue();
            if (!isForbiddenManifestSpec(ctx, spec)) {
                continue;
            }
            String parent = findUntrustedPeerParent(alias, spec);
            if (parent == null) {
                continue;
            }
            String range = spec;
            for (Map.Entry<String, MissingPeerInfo> missing : missingRequiredPeers) {
                if (missing.getKey().equals(alias)) {
                    range = missing.getValue().getRange();
                    break;
                }
            }
            if (!hoistContextAuthorizesPeer(range, alias, spec) && !isAuthorizedLocalPeerSpec(alias, spec)) {
                NonLocalSubdeps.rejectLocalSubdep(ctx, parent, alias, spec);
            }
        }
    }

    /**
     * {@code createDetachedPeerSpecChecker}: whether a required peer of an optional peer's candidate, which the
     * importer may not reach yet, may be resolved at {@code spec}; every one of {@code declaringParents}, the
     * candidates that declare it, has to be entitled to it.
     */
    boolean isDetachedPeerSpecAllowed(String range, String alias, String spec, List<ParentIdentity> declaringParents) {
        if (!isForbiddenManifestSpec(ctx, spec) || hoistContextAuthorizesPeer(range, alias, spec) ||
            isAuthorizedLocalPeerSpec(alias, spec)) {
            return true;
        }
        if (declaringParents.isEmpty()) {
            return false;
        }
        for (ParentIdentity parent : declaringParents) {
            if (!candidateParentAuthorizesPeer(parent, alias, spec)) {
                return false;
            }
        }
        return true;
    }

    static void recordLocalPackagePeerSpecs(ResolutionContext ctx, String pkgId,
                                            Map<String, @Nullable Object> hooked) {
        recordPkgNameVer(ctx, pkgId, hooked);
        for (Map.Entry<String, @Nullable Object> peer : asMap(hooked.get("peerDependencies")).entrySet()) {
            if (peer.getValue() instanceof String && isForbiddenManifestSpec(ctx, (String) peer.getValue())) {
                ctx.getLocalPkgPeerSpecsByPkgId().computeIfAbsent(pkgId, id -> new HashSet<>())
                        .add(peerSpecKey(peer.getKey(), (String) peer.getValue()));
            }
        }
    }

    static void recordNonLocalPeerSpecs(ResolutionContext ctx, PackageRequester.PackageResponse pkgResponse,
                                        Map<String, @Nullable Object> preHook, Map<String, @Nullable Object> hooked) {
        String pkgId = pkgResponse.getId();
        recordPkgNameVer(ctx, pkgId, hooked);
        ParentIdentity parent = ParentIdentity.of(hooked);
        for (Map.Entry<String, @Nullable Object> peer : asMap(hooked.get("peerDependencies")).entrySet()) {
            String alias = peer.getKey();
            if (!(peer.getValue() instanceof String) || !isForbiddenManifestSpec(ctx, (String) peer.getValue())) {
                continue;
            }
            String postSpec = (String) peer.getValue();
            if (!postSpec.equals(asMap(preHook.get("peerDependencies")).get(alias)) ||
                overrideAuthorizesSpec(ctx, parent, alias, postSpec)) {
                ctx.getAuthorizedNonLocalPeerSpecsByPkgId().computeIfAbsent(pkgId, id -> new HashSet<>())
                        .add(peerSpecKey(alias, postSpec));
                continue;
            }
            if (pkgResponse.isManifestOfTheLock() && ctx.getRelease().rejectsALocalDependencyOfANonLocalPackage()) {
                throw new CannotKnow("whether the package.json of " + pkgId + " declares the peer " + alias + "@" +
                                     postSpec + " the lock records or a hook adds it");
            }
            ctx.getUntrustedLocalPeerParentsByPkgId().computeIfAbsent(pkgId, id -> new LinkedHashMap<>())
                    .put(peerSpecKey(alias, postSpec), NonLocalSubdeps.describeNonLocalPackage(pkgId, hooked));
        }
    }

    private static void recordPkgNameVer(ResolutionContext ctx, String pkgId, Map<String, @Nullable Object> manifest) {
        ParentIdentity identity = ParentIdentity.of(manifest);
        if (Js.truthy(identity.getName()) && Js.truthy(identity.getVersion())) {
            ctx.getPkgNameVerByPkgId().put(pkgId, identity);
            return;
        }
        String head = DepPath.removeSuffix(pkgId);
        int atIndex = head.lastIndexOf('@');
        if (atIndex >= 1 && atIndex + 1 < head.length()) {
            ctx.getPkgNameVerByPkgId().put(pkgId, new ParentIdentity(head.substring(0, atIndex),
                    head.substring(atIndex + 1)));
        }
    }

    private static String peerSpecKey(String alias, String spec) {
        return alias + "\0" + spec;
    }

    private boolean isAuthorizedLocalPeerSpec(String alias, String spec) {
        return reachableLocalPkgDeclaresPeer(alias, spec) || overrideAuthorizesSpec(ctx, null, alias, spec) ||
               lockfileLocalPkgDeclaresPeer(null, alias, spec);
    }

    private boolean reachableLocalPkgDeclaresPeer(String alias, String spec) {
        String key = peerSpecKey(alias, spec);
        for (String pkgId : reachability.getReachablePkgIds()) {
            if (has(ctx.getLocalPkgPeerSpecsByPkgId().get(pkgId), key)) {
                return true;
            }
        }
        return false;
    }

    private static boolean has(@Nullable Set<String> specs, String key) {
        return specs != null && specs.contains(key);
    }

    private boolean candidateParentAuthorizesPeer(ParentIdentity parent, String alias, String spec) {
        return overrideAuthorizesSpec(ctx, parent, alias, spec) ||
               inMemoryParentAuthorizesPeer(parent, peerSpecKey(alias, spec)) ||
               lockfileLocalPkgDeclaresPeer(parent, alias, spec);
    }

    private boolean inMemoryParentAuthorizesPeer(ParentIdentity parent, String key) {
        boolean foundAuthorized = false;
        for (Map.Entry<String, ParentIdentity> pkg : ctx.getPkgNameVerByPkgId().entrySet()) {
            if (!pkg.getValue().equals(parent)) {
                continue;
            }
            Map<String, String> untrusted = ctx.getUntrustedLocalPeerParentsByPkgId().get(pkg.getKey());
            if (untrusted != null && untrusted.containsKey(key)) {
                return false;
            }
            foundAuthorized |= has(ctx.getAuthorizedNonLocalPeerSpecsByPkgId().get(pkg.getKey()), key) ||
                               has(ctx.getLocalPkgPeerSpecsByPkgId().get(pkg.getKey()), key);
        }
        return foundAuthorized;
    }

    /**
     * {@code lockfileLocalPkgDeclaresPeer}, and for a {@code parent} {@code lockfileLocalParentDeclaresPeer}: whether
     * a local package of the lock the importer reaches declares the peer.
     */
    private boolean lockfileLocalPkgDeclaresPeer(@Nullable ParentIdentity parent, String alias, String spec) {
        Map<String, PackageSnapshot> packages = ctx.getWantedLockfile().getPackages();
        if (packages == null) {
            return false;
        }
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            if (spec.equals(asMap(entry.getValue().getPeerDependencies()).get(alias)) &&
                reachability.getLockfileReachable(true).contains(DepPath.removeSuffix(entry.getKey())) &&
                (parent == null || parent.equals(identityOf(DepPath.parse(entry.getKey(), ctx.getRelease()),
                        entry.getValue())))) {
                return true;
            }
        }
        return false;
    }

    private static ParentIdentity identityOf(DepPath.DependencyPath parsed, PackageSnapshot snapshot) {
        return new ParentIdentity(parsed.getName() != null ? parsed.getName() : snapshot.getName(),
                parsed.getVersion() != null ? parsed.getVersion() : snapshot.getVersion());
    }

    private @Nullable String findUntrustedPeerParent(String alias, String spec) {
        String key = peerSpecKey(alias, spec);
        for (String pkgId : reachability.getReachablePkgIds()) {
            Map<String, String> untrusted = ctx.getUntrustedLocalPeerParentsByPkgId().get(pkgId);
            if (untrusted != null && untrusted.containsKey(key)) {
                return untrusted.get(key);
            }
        }
        return findLockfileUntrustedPeerParent(alias, spec);
    }

    private @Nullable String findLockfileUntrustedPeerParent(String alias, String spec) {
        Map<String, PackageSnapshot> packages = ctx.getWantedLockfile().getPackages();
        if (packages == null) {
            return null;
        }
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            if (!spec.equals(asMap(entry.getValue().getPeerDependencies()).get(alias))) {
                continue;
            }
            DepPath.DependencyPath parsed = DepPath.parse(entry.getKey(), ctx.getRelease());
            String baseKey = DepPath.removeSuffix(entry.getKey());
            if (!NonLocalPeerClosure.isFile(parsed) && reachability.getLockfileReachable(false).contains(baseKey) &&
                !isAuthorizedLockfileNonLocalParent(baseKey, parsed, entry.getValue(), alias, spec)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private boolean isAuthorizedLockfileNonLocalParent(String baseKey, DepPath.DependencyPath parsed,
                                                       PackageSnapshot snapshot, String alias, String spec) {
        String key = peerSpecKey(alias, spec);
        Map<String, Set<String>> authorized = ctx.getAuthorizedNonLocalPeerSpecsByPkgId();
        return has(authorized.get(baseKey), key) ||
               parsed.getVersion() == null && has(authorized.get(parsed.getNonSemverVersion()), key) ||
               overrideAuthorizesSpec(ctx, identityOf(parsed, snapshot), alias, spec);
    }

    private boolean hoistContextAuthorizesPeer(String range, String alias, String spec) {
        for (RootDep dep : workspaceRootDeps) {
            if ((alias.equals(dep.getAlias()) || alias.equals(dep.getPkgName())) &&
                spec.equals(dep.getNormalizedBareSpecifier())) {
                return true;
            }
        }
        ReadPackageHook.DependencyOverrider overrider = ctx.getOverrideBareSpecifier();
        return overrider != null &&
               spec.equals(overrider.overrideBareSpecifier(alias, range, importer.getOptions().getPrefix()));
    }
}
