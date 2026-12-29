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
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileLocalRoots.ImporterScope;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileLocalRoots.Package;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileResolutions.ResolutionPolicyViolation;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.asMap;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.isNonRelativeTarget;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.normalizeRelDir;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileLocalResolutions.ts and verifyLockfileFastScan.ts
 * (pnpm 11.29.0): the packages of a lock that are not local, yet depend on a place of the file system the project's
 * configuration does not make them depend on.
 */
final class VerifyLockfileLocalResolutions {

    private static final String[] CHILD_DEP_FIELDS = {"dependencies", "optionalDependencies"};

    private final VerifyLockfileLocalPolicy policy;
    private final VerifyLockfileLocalRoots roots;

    private ImporterScope importer = new ImporterScope();
    private Set<String> linksByAlias = new HashSet<>();
    private Set<String> policyPackages = new HashSet<>();

    private VerifyLockfileLocalResolutions(VerifyLockfileLocalPolicy policy, VerifyLockfileLocalRoots roots) {
        this.policy = policy;
        this.roots = roots;
    }

    static List<ResolutionPolicyViolation> collectLocalResolutionViolations(LockfileObject lockfile,
                                                                            VerifyLockfileLocalPolicy policy) {
        if (!lockfileHasAnyLocalSurface(lockfile, policy.getRelease())) {
            return new ArrayList<>();
        }
        policy.forgetUnknown();
        VerifyLockfileLocalRoots roots = new VerifyLockfileLocalRoots(lockfile, policy);
        VerifyLockfileLocalResolutions scan = new VerifyLockfileLocalResolutions(policy, roots);
        List<ResolutionPolicyViolation> violations = new ArrayList<>();
        Set<String> visitedSnapshots = new HashSet<>();
        Set<String> authorizedPackages = new HashSet<>();
        for (ImporterScope importer : roots.getImporters()) {
            violations.addAll(importer.violations);
            scan.scanImporterScope(importer, violations);
            visitedSnapshots.addAll(importer.reachableSnapshots);
            authorizedPackages.addAll(importer.localPackages);
            authorizedPackages.addAll(importer.localGitPackages);
            authorizedPackages.addAll(scan.policyPackages);
        }
        if (policy.getSelectedImporterIds() == null) {
            scan.enter(new ImporterScope());
            for (Package pkg : roots.getPackages().values()) {
                if (!visitedSnapshots.contains(pkg.getDepPath())) {
                    scan.inspectSnapshotEntry(pkg, violations);
                }
            }
        }
        new VerifyLockfilePackageEntries(policy, roots, authorizedPackages).collectPackageEntryViolations(violations);
        List<ResolutionPolicyViolation> deduped = dedupeViolations(violations);
        if (!deduped.isEmpty() && policy.getUnknown() != null) {
            throw new CannotKnow(policy.getUnknown());
        }
        return deduped;
    }

    /**
     * {@code lockfileHasAnyLocalSurface}: whether the lock names any place of the file system.
     */
    private static boolean lockfileHasAnyLocalSurface(LockfileObject lockfile, PnpmRelease release) {
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            for (String field : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                if (hasLocalRef(importer.field(field), true, release)) {
                    return true;
                }
            }
        }
        if (lockfile.getPackages() == null) {
            return false;
        }
        for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
            PackageSnapshot snapshot = entry.getValue();
            if (isLocalVersion(entry.getKey(), release) ||
                VerifyLockfileShape.hasLocalFilesystemResolution(snapshot.getResolution()) ||
                VerifyLockfileShape.hasLocalGitResolution(snapshot.getResolution()) ||
                hasLocalRef(snapshot.getDependencies(), false, release) ||
                hasLocalRef(snapshot.getOptionalDependencies(), false, release)) {
                return true;
            }
            for (Object spec : asMap(snapshot.getPeerDependencies()).values()) {
                if (VerifyLockfilePackageEntries.isLocalPeerSpec(spec)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasLocalRef(@Nullable Map<String, @Nullable String> deps, boolean allowInternalLink,
                                       PnpmRelease release) {
        if (deps == null) {
            return false;
        }
        for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
            String depPath = DepPath.refToRelative(dep.getValue(), dep.getKey());
            if (depPath == null ? allowInternalLink || DepPath.packageRootLinkTarget(dep.getValue()) == null :
                    isLocalVersion(depPath, release)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isLocalVersion(String depPath, PnpmRelease release) {
        String nonSemverVersion = DepPath.parse(depPath, release).getNonSemverVersion();
        return nonSemverVersion != null && (nonSemverVersion.startsWith("file:") ||
                                            VerifyLockfileShape.localGitKeyRawPath(nonSemverVersion) != null);
    }

    private void enter(ImporterScope scope) {
        importer = scope;
        linksByAlias = new HashSet<>(scope.linksByAlias);
        policyPackages = new HashSet<>();
    }

    private void scanImporterScope(ImporterScope scope, List<ResolutionPolicyViolation> violations) {
        enter(scope);
        if (policy.hasAuthorizationSource()) {
            for (String depPath : scope.reachableSnapshots) {
                Package pkg = roots.getPackages().get(depPath);
                if (pkg != null) {
                    seedReachablePolicyClosures(pkg);
                }
            }
        }
        for (String depPath : scope.reachableSnapshots) {
            Package pkg = roots.getPackages().get(depPath);
            if (pkg != null) {
                inspectSnapshotEntry(pkg, violations);
            }
        }
    }

    private void seedReachablePolicyClosures(Package parent) {
        for (String field : CHILD_DEP_FIELDS) {
            Map<String, @Nullable String> deps = childDependencies(parent, field);
            for (String alias : Js.keys(deps)) {
                Package child = classifyChildRef(alias, deps.get(alias));
                String target = child == null ? null : VerifyLockfileLocalPolicy.extractLocalPackageTarget(
                        child.getNonSemverVersion(), child.getSnapshot());
                if (target != null && policy.authorizes(parent(parent), field, alias, target)) {
                    recordPolicyPackageClosure(child.getBaseKey());
                }
            }
        }
    }

    // what a package the policy makes local depends on is local too
    private void recordPolicyPackageClosure(String rootKey) {
        Deque<String> queue = new ArrayDeque<>();
        if (policyPackages.add(rootKey)) {
            queue.push(rootKey);
        }
        while (!queue.isEmpty()) {
            for (Package pkg : roots.snapshotsOf(queue.pop())) {
                if (!importer.reachableSnapshots.contains(pkg.getDepPath()) ||
                    !pkg.isBackedByLocalResolution() && !pkg.isLocalGit()) {
                    continue;
                }
                for (Package child : roots.localChildren(pkg, linksByAlias)) {
                    if (importer.reachableSnapshots.contains(child.getDepPath()) &&
                        policyPackages.add(child.getBaseKey())) {
                        queue.push(child.getBaseKey());
                    }
                }
            }
        }
    }

    private static Map<String, @Nullable String> childDependencies(Package pkg, String field) {
        Map<String, @Nullable String> deps = "dependencies".equals(field) ? pkg.getSnapshot().getDependencies() :
                pkg.getSnapshot().getOptionalDependencies();
        return deps == null ? new LinkedHashMap<>() : deps;
    }

    static VerifyLockfileLocalPolicy.Parent parent(Package pkg) {
        return new VerifyLockfileLocalPolicy.Parent(pkg.getBaseKey(),
                VerifyLockfileLocalRoots.displayName(pkg, pkg.getDepPath()),
                pkg.getVersion() != null ? pkg.getVersion() : pkg.getSnapshot().getVersion());
    }

    static String displayVersion(Package pkg) {
        String version = parent(pkg).getVersion();
        return version != null ? version : pkg.getNonSemverVersion() != null ? pkg.getNonSemverVersion() : "0.0.0";
    }

    private void inspectSnapshotEntry(Package pkg, List<ResolutionPolicyViolation> violations) {
        if (pkg.isBackedByLocalResolution() &&
            (isAuthorized(pkg) || isWorkspaceImporterDirectory(roots.getWorkspaceDirs(), pkg))) {
            return;
        }
        boolean isAuthorizedGit = pkg.isLocalGit() && isAuthorized(pkg);
        for (String field : CHILD_DEP_FIELDS) {
            Map<String, @Nullable String> deps = childDependencies(pkg, field);
            for (String alias : Js.keys(deps)) {
                String ref = deps.get(alias);
                if (ref.startsWith("link:")) {
                    if (!isAllowedSnapshotLink(pkg, field, alias, ref)) {
                        violations.add(violation(pkg, "a non-local package snapshot links to an unauthorized host " +
                                                      "filesystem path"));
                    }
                    continue;
                }
                Package child = classifyChildRef(alias, ref);
                if (child != null && !(isAuthorizedGit && isLocalGit(child)) &&
                    !allowNonLocalChildEdge(pkg, field, alias, child)) {
                    violations.add(violation(pkg, "a non-local package snapshot references an unauthorized local " +
                                                  "filesystem dependency"));
                }
            }
        }
    }

    private static ResolutionPolicyViolation violation(Package pkg, String reason) {
        return new ResolutionPolicyViolation(parent(pkg).getName(), displayVersion(pkg), null,
                VerifyLockfileLocalRoots.LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE, reason);
    }

    private boolean isAuthorized(Package pkg) {
        return importer.localPackages.contains(pkg.getBaseKey()) ||
               importer.localGitPackages.contains(pkg.getBaseKey()) || policyPackages.contains(pkg.getBaseKey());
    }

    // the package a reference names where it is a local one, null where it is not
    private @Nullable Package classifyChildRef(String alias, String ref) {
        Package child = roots.resolve(alias, ref);
        return child != null && (isLocalFs(child) || child.isLocalGit()) ? child : null;
    }

    private static boolean isLocalFs(Package pkg) {
        return pkg.getNonSemverVersion() != null && pkg.getNonSemverVersion().startsWith("file:") ||
               VerifyLockfileShape.hasLocalFilesystemResolution(pkg.resolution());
    }

    private static boolean isLocalGit(Package pkg) {
        return !isLocalFs(pkg) && pkg.isLocalGit();
    }

    private boolean isAllowedSnapshotLink(Package parent, String field, String alias, String ref) {
        if (DepPath.packageRootLinkTarget(ref) != null) {
            return true;
        }
        String target = ref.substring(5);
        if (target.startsWith("<root>")) {
            return false;
        }
        return isAllowedWorkspaceTarget(roots.getWorkspaceDirs(), target) ||
               parentDeclaresPeer(parent.getSnapshot(), alias) && linksByAlias.contains(
                       VerifyLockfileLocalRoots.aliasLinkKey(alias, normalizeRelDir(target))) ||
               policy.authorizes(parent(parent), field, alias, target);
    }

    private boolean allowNonLocalChildEdge(Package parent, String field, String alias, Package child) {
        if (isWorkspaceImporterDirectory(roots.getWorkspaceDirs(), child) ||
            parentDeclaresPeer(parent.getSnapshot(), alias) && isAuthorized(child)) {
            return true;
        }
        String target = VerifyLockfileLocalPolicy.extractLocalPackageTarget(child.getNonSemverVersion(),
                child.getSnapshot());
        return target != null && policy.authorizes(parent(parent), field, alias, target);
    }

    private static boolean parentDeclaresPeer(PackageSnapshot snapshot, String alias) {
        return asMap(snapshot.getPeerDependencies()).get(alias) != null ||
               asMap(snapshot.getPeerDependenciesMeta()).get(alias) != null;
    }

    static boolean isAllowedWorkspaceTarget(Set<String> workspaceDirs, String target) {
        return !isNonRelativeTarget(target) && !VerifyLockfileLocalPolicy.hasInnerParentSegment(target) &&
               workspaceDirs.contains(normalizeRelDir(target));
    }

    static boolean isWorkspaceImporterDirectory(Set<String> workspaceDirs, Package pkg) {
        Map<String, @Nullable Object> resolution = pkg.resolution();
        return resolution != null && "directory".equals(resolution.get("type")) &&
               resolution.get("directory") instanceof String &&
               isAllowedWorkspaceTarget(workspaceDirs, (String) resolution.get("directory"));
    }

    private static List<ResolutionPolicyViolation> dedupeViolations(List<ResolutionPolicyViolation> raw) {
        Set<String> seen = new LinkedHashSet<>();
        List<ResolutionPolicyViolation> out = new ArrayList<>();
        for (ResolutionPolicyViolation violation : raw) {
            if (seen.add(violation.getName() + "\0" + violation.getVersion() + "\0" + violation.getCode() + "\0" +
                         violation.getReason())) {
                out.add(violation);
            }
        }
        return out;
    }
}
