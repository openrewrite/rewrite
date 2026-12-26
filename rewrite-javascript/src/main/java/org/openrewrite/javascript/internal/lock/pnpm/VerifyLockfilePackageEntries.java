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
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileLocalRoots.ImporterScope;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileLocalRoots.Package;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileResolutions.ResolutionPolicyViolation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.asMap;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfilePackageEntries.ts (pnpm 11.29.0): the local
 * packages of a lock that lie outside the workspace, and the local peers its packages take, with nothing of the
 * project's configuration to make them.
 */
final class VerifyLockfilePackageEntries {

    private static final Pattern GIT_FILE_PROTOCOL = Pattern.compile("^git\\+file:", Pattern.CASE_INSENSITIVE);

    private final VerifyLockfileLocalPolicy policy;
    private final VerifyLockfileLocalRoots roots;
    private final Set<String> authorizedPackages;

    private @Nullable List<Set<String>> authorizedPeerDeclarations;

    VerifyLockfilePackageEntries(VerifyLockfileLocalPolicy policy, VerifyLockfileLocalRoots roots,
                                 Set<String> authorizedPackages) {
        this.policy = policy;
        this.roots = roots;
        this.authorizedPackages = authorizedPackages;
    }

    void collectPackageEntryViolations(List<ResolutionPolicyViolation> violations) {
        boolean everyImporter = policy.getSelectedImporterIds() == null;
        Set<String> reachableBaseKeys = new HashSet<>();
        Set<String> reachableSnapshots = new HashSet<>();
        for (ImporterScope importer : roots.getImporters()) {
            reachableBaseKeys.addAll(importer.reachableBaseKeys);
            reachableSnapshots.addAll(importer.reachableSnapshots);
        }
        for (Package pkg : roots.getPackages().values()) {
            if (everyImporter || reachableBaseKeys.contains(pkg.getBaseKey())) {
                if (everyImporter || reachableSnapshots.contains(pkg.getDepPath())) {
                    checkSnapshotPeerSpecs(pkg, violations);
                }
                inspectPackageEntry(pkg, violations);
            }
        }
    }

    private void inspectPackageEntry(Package pkg, List<ResolutionPolicyViolation> violations) {
        String nonSemverVersion = pkg.getNonSemverVersion();
        if (nonSemverVersion == null) {
            return;
        }
        if (nonSemverVersion.startsWith("file:")) {
            if (VerifyLockfileShape.fileKeyMismatchesLocalTarget(nonSemverVersion, pkg.resolution())) {
                violations.add(violation(pkg, nonSemverVersion, "RESOLUTION_SHAPE_MISMATCH",
                        VerifyLockfileShape.FILE_KEY_MISMATCH));
            } else if (!isAuthorizedLocalPackage(pkg) && resolutionEscapesWorkspace(pkg.resolution())) {
                violations.add(violation(pkg, nonSemverVersion,
                        VerifyLockfileLocalRoots.LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE,
                        "a local filesystem package entry escapes outside the workspace without authorization"));
            }
            return;
        }
        String gitKeyPath = VerifyLockfileShape.localGitKeyRawPath(nonSemverVersion);
        if (gitKeyPath == null) {
            return;
        }
        if (VerifyLockfileShape.localGitKeyMismatchesTarget(gitKeyPath, pkg.resolution())) {
            violations.add(violation(pkg, nonSemverVersion, "RESOLUTION_SHAPE_MISMATCH",
                    VerifyLockfileShape.GIT_KEY_MISMATCH));
        } else if (!authorizedPackages.contains(pkg.getBaseKey()) && resolutionEscapesWorkspace(pkg.resolution())) {
            violations.add(violation(pkg, nonSemverVersion,
                    VerifyLockfileLocalRoots.LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE,
                    "a local git package entry escapes outside the workspace without authorization"));
        }
    }

    private static ResolutionPolicyViolation violation(Package pkg, String version, String code, String reason) {
        return new ResolutionPolicyViolation(VerifyLockfileLocalResolutions.parent(pkg).getName(), version,
                pkg.resolution(), code, reason);
    }

    private boolean isAuthorizedLocalPackage(Package pkg) {
        return authorizedPackages.contains(pkg.getBaseKey()) ||
               VerifyLockfileLocalResolutions.isWorkspaceImporterDirectory(roots.getWorkspaceDirs(), pkg);
    }

    private void checkSnapshotPeerSpecs(Package pkg, List<ResolutionPolicyViolation> violations) {
        Map<String, @Nullable Object> peers = asMap(pkg.getSnapshot().getPeerDependencies());
        if (peers.isEmpty() || pkg.isBackedByLocalResolution() && isAuthorizedLocalPackage(pkg)) {
            return;
        }
        boolean isAuthorizedGit = pkg.isLocalGit() && authorizedPackages.contains(pkg.getBaseKey());
        for (String alias : Js.keys(peers)) {
            Object spec = peers.get(alias);
            if (!isLocalPeerSpec(spec) || !isPeerResolved(pkg, alias) ||
                isAuthorizedGit && GIT_FILE_PROTOCOL.matcher(Js.trim((String) spec)).find() ||
                authorizedLocalPackageDeclaresPeer(pkg.getDepPath(), alias, (String) spec) ||
                policy.authorizesPeerSpec(VerifyLockfileLocalResolutions.parent(pkg), alias, (String) spec)) {
                continue;
            }
            violations.add(violation(pkg, VerifyLockfileLocalResolutions.displayVersion(pkg),
                    VerifyLockfileLocalRoots.LOCAL_SUBDEP_NOT_ALLOWED_VIOLATION_CODE,
                    "a package entry declares an unauthorized local filesystem peer dependency"));
        }
    }

    static boolean isLocalPeerSpec(@Nullable Object spec) {
        return spec instanceof String && DepPath.packageRootLinkTarget((String) spec) == null &&
               HostFilesystem.isNonLocalFilesystemSubdepSpec((String) spec, prefix -> false);
    }

    // a peer that is not resolved reaches nothing; a hashed suffix names none, so any may be
    private static boolean isPeerResolved(Package pkg, String alias) {
        DepPath.PeerBindings bindings = DepPath.parsePeerBindings(pkg.getDepPath());
        return bindings != null && VerifyLockfileLocalRoots.childDependencies(pkg.getSnapshot()).stream()
                .anyMatch(deps -> deps.containsKey(alias)) &&
               (bindings.isHashed() ||
                bindings.getSegments().stream().anyMatch(segment -> segment.startsWith(alias + "@")));
    }

    // auto-install-peers gives an importer's packages the peer a local package of that importer declares
    private boolean authorizedLocalPackageDeclaresPeer(String depPath, String alias, String spec) {
        if (authorizedPeerDeclarations == null) {
            authorizedPeerDeclarations = indexAuthorizedPeerDeclarations();
        }
        for (int i = 0; i < roots.getImporters().size(); i++) {
            if (roots.getImporters().get(i).reachableSnapshots.contains(depPath) &&
                authorizedPeerDeclarations.get(i).contains(alias + "\0" + spec)) {
                return true;
            }
        }
        return false;
    }

    private List<Set<String>> indexAuthorizedPeerDeclarations() {
        Map<String, Map<String, @Nullable Object>> peersByBaseKey = new HashMap<>();
        for (Package pkg : roots.getPackages().values()) {
            if (authorizedPackages.contains(pkg.getBaseKey())) {
                peersByBaseKey.put(pkg.getBaseKey(), asMap(pkg.getSnapshot().getPeerDependencies()));
            }
        }
        List<Set<String>> byImporter = new ArrayList<>();
        for (ImporterScope importer : roots.getImporters()) {
            Set<String> declarations = new HashSet<>();
            for (String baseKey : importer.reachableBaseKeys) {
                asMap(peersByBaseKey.get(baseKey)).forEach((alias, spec) -> declarations.add(alias + "\0" + spec));
            }
            byImporter.add(declarations);
        }
        return byImporter;
    }

    private boolean resolutionEscapesWorkspace(@Nullable Object resolution) {
        if (!(resolution instanceof Map)) {
            return false;
        }
        List<@Nullable Object> variants = VerifyLockfileShape.variantResolutions(resolution);
        if (variants != null) {
            return variants.stream().anyMatch(this::resolutionEscapesWorkspace);
        }
        Object type = ((Map<?, ?>) resolution).get("type");
        Object directory = ((Map<?, ?>) resolution).get("directory");
        Object repo = ((Map<?, ?>) resolution).get("repo");
        Object tarball = ((Map<?, ?>) resolution).get("tarball");
        String target = "directory".equals(type) && directory instanceof String ? (String) directory :
                "git".equals(type) && repo instanceof String ?
                        VerifyLockfileShape.extractLocalGitTarget((String) repo) :
                        tarball instanceof String ? VerifyLockfileShape.stripFileUrlPrefix((String) tarball) : null;
        return target != null && policy.targetEscapesWorkspace(target);
    }
}
