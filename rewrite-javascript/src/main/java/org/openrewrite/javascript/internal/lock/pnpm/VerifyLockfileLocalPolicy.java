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

import lombok.Builder;
import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.RootRelativePath;
import org.openrewrite.javascript.internal.lock.UriComponent;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.asMap;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.canonicalSlashPath;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.decodeFileUrlOrSlashPath;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.isNonRelativeTarget;
import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileShape.normalizeRelDir;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileLocalPolicy.ts, verifyLockfileLocalPolicyParse.ts
 * and verifyLockfileLocalHooks.ts' localPolicyForInstallOptions (pnpm 11.29.0): which places of the file system the
 * project's overrides and package extensions let a lock's packages depend on. A pnpmfile's hooks, which the engine does
 * not run, and {@code pnpm deploy}'s lock have no part in it.
 */
final class VerifyLockfileLocalPolicy {

    /**
     * An override or extension that makes a dependency local. {@code target} is relative to the lock's directory, or
     * absolute.
     */
    @Value
    private static class AuthorizedLocalEdge {
        @Nullable
        String parentName;

        @Nullable
        String parentRange;

        String childAlias;

        @Nullable
        String childRange;

        String target;
    }

    /**
     * {@code IndexedSnapshot}'s parent of a dependency.
     */
    @Value
    static class Parent {
        String baseKey;
        String name;

        @Nullable
        String version;
    }

    private final String lockfileDir;
    private final int workspaceDepthAboveLockfile;
    private final Map<String, @Nullable Map<String, @Nullable Object>> catalogs;

    @Getter
    private final PnpmRelease release;

    /**
     * The directories of the projects and their publish directories, relative to the lock's; null without a project.
     */
    @Getter
    private final @Nullable Set<String> liveWorkspaceDirs;

    /**
     * The importers whose packages are checked, every one where null.
     */
    @Getter
    private final @Nullable Set<String> selectedImporterIds;

    private final List<AuthorizedLocalEdge> authorizedEdges = new ArrayList<>();

    private @Nullable VerifyLockfilePristineManifests pristineManifests;

    /**
     * What an edge would authorize, could the inputs tell, null where they do.
     */
    @Getter
    private @Nullable String unknown;

    @Builder
    private VerifyLockfileLocalPolicy(
            @Nullable String lockfileDir, @Nullable String overridesRootDir, @Nullable Map<String, String> overrides,
            @Nullable Object packageExtensions,
            @Nullable Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
            @Nullable Set<String> liveWorkspaceDirs, @Nullable Set<String> selectedImporterIds,
            @Nullable PnpmRelease release) {
        this.lockfileDir = lockfileDir == null ? "" : lockfileDir;
        this.workspaceDepthAboveLockfile = this.lockfileDir.isEmpty() ? 0 : this.lockfileDir.split("/").length;
        this.catalogs = catalogs == null ? Collections.emptyMap() : catalogs;
        this.liveWorkspaceDirs = liveWorkspaceDirs;
        this.selectedImporterIds = selectedImporterIds;
        this.release = release == null ? PnpmRelease.PORTED : release;
        collectAuthorizedEdges(overrides == null ? Collections.emptyMap() : overrides,
                overridesRootDir == null ? this.lockfileDir : overridesRootDir, asMap(packageExtensions));
    }

    /**
     * {@code localPolicyForInstallOptions} under {@code withContextLocalPolicyOptions}.
     */
    static VerifyLockfileLocalPolicy of(String lockfileDir, String overridesRootDir, Map<String, String> overrides,
                                        PnpmOptions options, List<Verification.Project> projects,
                                        Map<String, Map<String, Verification.Project>> workspacePackages) {
        Set<String> selectedImporterIds = new LinkedHashSet<>();
        Set<String> liveWorkspaceDirs = new LinkedHashSet<>();
        for (Verification.Project project : projects) {
            selectedImporterIds.add(normalizeRelDir(project.getId()));
            addLiveProjectDirs(lockfileDir, project, liveWorkspaceDirs);
        }
        for (Map<String, Verification.Project> versions : workspacePackages.values()) {
            for (Verification.Project project : versions.values()) {
                addLiveProjectDirs(lockfileDir, project, liveWorkspaceDirs);
            }
        }
        return builder().lockfileDir(lockfileDir).overridesRootDir(overridesRootDir).overrides(overrides)
                .packageExtensions(options.get("packageExtensions")).catalogs(options.getCatalogs())
                .liveWorkspaceDirs(liveWorkspaceDirs.isEmpty() ? null : liveWorkspaceDirs)
                .selectedImporterIds(selectedImporterIds).release(options.getRelease()).build();
    }

    private static void addLiveProjectDirs(String lockfileDir, Verification.Project project, Set<String> out) {
        out.add(normalizeRelDir(RootRelativePath.relative(lockfileDir, project.getRootDir())));
        Object directory = asMap(project.getManifest().get("publishConfig")).get("directory");
        if (directory instanceof String && !((String) directory).isEmpty() && !((String) directory).startsWith("/")) {
            out.add(normalizeRelDir(RootRelativePath.relative(lockfileDir,
                    RootRelativePath.join(project.getRootDir(), (String) directory))));
        }
    }

    private void collectAuthorizedEdges(Map<String, String> overrides, String overridesBase,
                                        Map<String, @Nullable Object> packageExtensions) {
        for (String selector : Js.keys(overrides)) {
            String target = buildSpecTarget(derefCatalogSpec(selector, overrides.get(selector)), overridesBase);
            if (target == null) {
                continue;
            }
            if ("*".equals(selector)) {
                authorizedEdges.add(new AuthorizedLocalEdge(null, null, "*", null, target));
                continue;
            }
            ParseOverrides.PackageSelector[] parsed = parseSelector(selector);
            if (parsed != null) {
                authorizedEdges.add(new AuthorizedLocalEdge(parsed[0] == null ? null : parsed[0].getName(),
                        parsed[0] == null ? null : parsed[0].getBareSpecifier(), parsed[1].getName(),
                        parsed[1].getBareSpecifier(), target));
            }
        }
        for (String parentSelector : Js.keys(packageExtensions)) {
            Map<String, @Nullable Object> extension = asMap(packageExtensions.get(parentSelector));
            for (String field : new String[]{"dependencies", "optionalDependencies", "peerDependencies"}) {
                for (Map.Entry<String, @Nullable Object> dep : asMap(extension.get(field)).entrySet()) {
                    String target = dep.getValue() instanceof String ?
                            buildSpecTarget(derefCatalogSpec(dep.getKey(), (String) dep.getValue()), lockfileDir) :
                            null;
                    if (target != null && "*".equals(parentSelector)) {
                        authorizedEdges.add(new AuthorizedLocalEdge(null, null, dep.getKey(), null, target));
                        continue;
                    }
                    ParseOverrides.PackageSelector[] parsed = target == null ? null : parseSelector(parentSelector);
                    if (parsed != null) {
                        authorizedEdges.add(new AuthorizedLocalEdge(parsed[1].getName(), parsed[1].getBareSpecifier(),
                                dep.getKey(), null, target));
                    }
                }
            }
        }
    }

    private ParseOverrides.PackageSelector @Nullable [] parseSelector(String selector) {
        try {
            return ParseOverrides.parsePkgAndParentSelector(selector, release);
        } catch (PnpmError e) {
            return null;
        }
    }

    private String derefCatalogSpec(String selectorOrAlias, String spec) {
        if (!spec.startsWith("catalog:")) {
            return spec;
        }
        String catalogName = spec.substring("catalog:".length());
        ParseOverrides.PackageSelector[] parsed = parseSelector(selectorOrAlias);
        Object entry = asMap(catalogs.get(catalogName.isEmpty() ? "default" : catalogName))
                .get(parsed == null ? selectorOrAlias : parsed[1].getName());
        return entry instanceof String ? (String) entry : spec;
    }

    // buildSpecTargets: the one target, whose path from the lock's directory no input gives where it is absolute
    private @Nullable String buildSpecTarget(String spec, String baseDir) {
        String rawPath = isLocalAuthSpec(spec) ? extractSpecLocalPath(spec) : null;
        if (rawPath == null) {
            return null;
        }
        String decoded = rawPath.startsWith("//") ? decodeFileUrlOrSlashPath(rawPath) : rawPath.replace('\\', '/');
        if (decoded.startsWith("/") || PackageRequester.isDriveLetterPrefix(decoded)) {
            return canonicalSlashPath(decoded);
        }
        return normalizeRelDir(isNonRelativeTarget(decoded) || baseDir.equals(lockfileDir) ? decoded :
                RootRelativePath.relative(lockfileDir, RootRelativePath.join(baseDir, decoded)));
    }

    private static boolean isLocalAuthSpec(String spec) {
        return HostFilesystem.isNonLocalFilesystemSubdepSpec(spec, prefix -> false) ||
               HostFilesystem.isHostFilesystemSpecifier(spec, ".", prefix -> false);
    }

    private static @Nullable String extractSpecLocalPath(String rawSpec) {
        String peeled = peelNpmSpecifiers(rawSpec);
        if (peeled == null) {
            return null;
        }
        String keyLocalSpec = HostFilesystem.stripPackageNameFromLocalSpec(peeled);
        if (keyLocalSpec != null) {
            String localPath = extractProtocolLocalPath(keyLocalSpec);
            return localPath != null && localPath.startsWith("//") && localPath.endsWith(")") ?
                    localPath.substring(0, localPath.indexOf('(') == -1 ? localPath.length() : localPath.indexOf('(')) :
                    localPath;
        }
        String unwrapped = unwrapWorkspaceSpec(peeled);
        String localPath = extractProtocolLocalPath(unwrapped);
        if (localPath != null) {
            return localPath;
        }
        if (PackageRequester.isDriveLetterPrefix(unwrapped) &&
            (unwrapped.startsWith("/", 2) || unwrapped.startsWith("\\", 2))) {
            return unwrapped;
        }
        return unwrapped.contains(":") ? null : unwrapped;
    }

    private static @Nullable String extractProtocolLocalPath(String spec) {
        String gitPath = VerifyLockfileShape.localGitKeyRawPath(spec);
        if (gitPath != null) {
            return gitPath;
        }
        return spec.regionMatches(true, 0, "file:", 0, 5) || spec.regionMatches(true, 0, "link:", 0, 5) ?
                spec.substring(5) : null;
    }

    private static @Nullable String peelNpmSpecifiers(String rawSpec) {
        String spec = rawSpec;
        for (int depth = 0; depth < 8 && spec.regionMatches(true, 0, "npm:", 0, 4); depth++) {
            String rest = spec.substring(4);
            int atIdx = rest.lastIndexOf('@');
            if (atIdx < 1) {
                return null;
            }
            spec = rest.substring(atIdx + 1);
        }
        return spec;
    }

    private static String unwrapWorkspaceSpec(String spec) {
        if (!isWorkspaceSpec(spec)) {
            return spec;
        }
        String rest = spec.substring("workspace:".length());
        int atIdx = rest.startsWith(".") ? -1 : rest.lastIndexOf('@');
        return atIdx < 1 ? rest : rest.substring(atIdx + 1);
    }

    private static boolean isWorkspaceSpec(String spec) {
        return spec.regionMatches(true, 0, "workspace:", 0, "workspace:".length());
    }

    boolean hasAuthorizationSource() {
        return !authorizedEdges.isEmpty();
    }

    boolean hasChildRangedEdges() {
        for (AuthorizedLocalEdge edge : authorizedEdges) {
            if (isRanged(edge)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isRanged(AuthorizedLocalEdge edge) {
        return Js.truthy(edge.getChildRange()) && !"*".equals(edge.getChildRange());
    }

    /**
     * {@code appendPristineDeclaredSpecs}: where the ranges the lock's packages declare are read; before, no override
     * of a range applies to any.
     */
    void readDeclaredSpecs(VerifyLockfilePristineManifests manifests) {
        pristineManifests = manifests;
    }

    void forgetUnknown() {
        unknown = null;
    }

    String anchorImporterLink(String importerId, String target) {
        return normalizeRelDir(".".equals(importerId) || isNonRelativeTarget(target) ? target :
                importerId + "/" + target);
    }

    boolean targetEscapesWorkspace(String relPath) {
        if (!isNonRelativeTarget(relPath)) {
            StringBuilder anchor = new StringBuilder(workspaceDepthAboveLockfile == 0 ? "." : "d");
            for (int i = 1; i < workspaceDepthAboveLockfile; i++) {
                anchor.append("/d");
            }
            return HostFilesystem.escapesWorkspaceRoot(anchor.toString(), relPath);
        }
        if (isAbsolute(relPath.replace('\\', '/'))) {
            unknown = "whether " + relPath + " is inside the workspace (a path from the root of the file system)";
        }
        return true;
    }

    private static boolean isAbsolute(String slashPath) {
        return slashPath.startsWith("/") && (!slashPath.startsWith("//") || slashPath.startsWith("///"));
    }

    boolean importerSpecifierDeclaresLocal(String alias, String rawSpecifier) {
        String trimmed = Js.trim(rawSpecifier);
        if (isWorkspaceSpec(trimmed)) {
            return true;
        }
        String resolved = derefCatalogSpec(alias, trimmed);
        return isWorkspaceSpec(resolved) || isLocalAuthSpec(resolved);
    }

    boolean authorizesImporterDep(String alias, String declaredSpec, String target) {
        String normalized = normalizeTargetForMatch(target);
        for (AuthorizedLocalEdge edge : authorizedEdges) {
            if ((edge.getParentName() == null || "*".equals(edge.getParentName())) &&
                mayHaveTarget(edge, normalized) && matchesWildcard(edge.getChildAlias(), alias) &&
                (!isRanged(edge) || specMatchesRange(derefCatalogSpec(alias, declaredSpec), edge.getChildRange())) &&
                hasTarget(edge, normalized)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code policyAuthorizesLink} and {@code policyAuthorizesPackage}: whether an edge makes {@code parent}'s
     * dependency {@code alias} of {@code field} the place {@code target}.
     */
    boolean authorizes(Parent parent, String field, String alias, String target) {
        return authorizes(parent, field, alias, target, null);
    }

    boolean authorizesPeerSpec(Parent parent, String alias, String rawSpec) {
        String specPath = extractSpecLocalPath(rawSpec);
        return specPath != null &&
               authorizes(parent, "peerDependencies", alias, specPath, derefCatalogSpec(alias, rawSpec));
    }

    private boolean authorizes(Parent parent, String field, String alias, String target,
                               @Nullable String undeclaredSpec) {
        String normalized = normalizeTargetForMatch(target);
        for (AuthorizedLocalEdge edge : authorizedEdges) {
            if (mayHaveTarget(edge, normalized) && matchesWildcard(edge.getChildAlias(), alias) &&
                edgeMatchesParent(edge, parent) &&
                edgeMatchesChildRange(edge, parent, field, alias, undeclaredSpec) &&
                hasTarget(edge, normalized)) {
                return true;
            }
        }
        return false;
    }

    private static boolean mayHaveTarget(AuthorizedLocalEdge edge, String normalized) {
        return edge.getTarget().equals(normalized) || isAbsolute(edge.getTarget()) && !normalized.startsWith("\0") &&
                                                      !isNonRelativeTarget(normalized);
    }

    private boolean hasTarget(AuthorizedLocalEdge edge, String normalized) {
        if (edge.getTarget().equals(normalized)) {
            return true;
        }
        unknown = "whether " + normalized + " is " + edge.getTarget() + " (a path from the root of the file system)";
        return false;
    }

    private boolean edgeMatchesChildRange(AuthorizedLocalEdge edge, Parent parent, String field, String alias,
                                          @Nullable String undeclaredSpec) {
        if (!isRanged(edge)) {
            return true;
        }
        Map<String, @Nullable Object> manifest = pristineManifests == null ? Collections.emptyMap() :
                pristineManifests.load(parent);
        if (manifest == null) {
            unknown = "what " + parent.getBaseKey() + " declares of " + alias + " (pnpm reads its package.json)";
            return false;
        }
        String declared = lookupPristineDeclaredSpec(manifest, field, alias);
        // a resolved peer is among the snapshot's dependencies
        if (declared == null) {
            declared = lookupPristineDeclaredSpec(manifest, "peerDependencies", alias);
        }
        if (declared == null) {
            declared = undeclaredSpec;
        }
        return declared != null && specMatchesRange(declared, edge.getChildRange());
    }

    private @Nullable String lookupPristineDeclaredSpec(Map<String, @Nullable Object> manifest, String field,
                                                        String alias) {
        Object raw = asMap(manifest.get(field)).get(alias);
        return raw instanceof String ? derefCatalogSpec(alias, (String) raw) : null;
    }

    private boolean specMatchesRange(String declaredSpec, String range) {
        return declaredSpec.equals(range) || release.underSemver(semver -> {
            NodeSemver.Options options = NodeSemver.Options.DEFAULT.release(semver);
            return NodeSemver.validRange(range, options) != null &&
                   NodeSemver.validRange(declaredSpec, options) != null &&
                   NodeSemver.intersects(declaredSpec, range, options);
        });
    }

    private boolean edgeMatchesParent(AuthorizedLocalEdge edge, Parent parent) {
        if (edge.getParentName() == null) {
            return true;
        }
        if (!matchesWildcard(edge.getParentName(), parent.getName())) {
            return false;
        }
        String range = edge.getParentRange();
        return !Js.truthy(range) || "*".equals(range) || range.equals(parent.getVersion()) ||
               parent.getVersion() != null && release.underSemver(semver -> NodeSemver.satisfies(parent.getVersion(),
                       range, NodeSemver.Options.DEFAULT.release(semver)));
    }

    private boolean matchesWildcard(String pattern, String value) {
        return "*".equals(pattern) || pattern.equals(value) ||
               pattern.contains("*") && Matcher.createMatcher(pattern, release).test(value);
    }

    // a path that steps back through a directory, which may be a symbolic link, matches no target
    private static String normalizeTargetForMatch(String target) {
        if (target.startsWith("//")) {
            return fileUrlStepsBack(target) ? "\0" + target : decodeFileUrlOrSlashPath(target);
        }
        String slash = target.replace('\\', '/');
        return hasInnerParentSegment(slash) ? "\0" + slash : canonicalSlashPath(slash);
    }

    private static boolean fileUrlStepsBack(String target) {
        try {
            return hasInnerParentSegment(UriComponent.decodeURIComponent(target));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    static boolean hasInnerParentSegment(String target) {
        boolean descended = false;
        for (String segment : target.split("[/\\\\]")) {
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if (!"..".equals(segment)) {
                descended = true;
            } else if (descended) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code extractLocalPackageTarget}: the place of a local package of the lock, null where it has none.
     */
    static @Nullable String extractLocalPackageTarget(@Nullable String nonSemverVersion,
                                                      @Nullable PackageSnapshot snapshot) {
        Map<String, @Nullable Object> resolution = snapshot == null || snapshot.getResolution() == null ?
                Collections.emptyMap() : snapshot.getResolution();
        if ("directory".equals(resolution.get("type")) && resolution.get("directory") instanceof String) {
            return (String) resolution.get("directory");
        }
        if ("git".equals(resolution.get("type")) && resolution.get("repo") instanceof String) {
            return VerifyLockfileShape.extractLocalGitTarget((String) resolution.get("repo"));
        }
        if (resolution.get("tarball") instanceof String) {
            return VerifyLockfileShape.stripFileUrlPrefix((String) resolution.get("tarball"));
        }
        if (nonSemverVersion == null) {
            return null;
        }
        return nonSemverVersion.startsWith("file:") ? nonSemverVersion.substring(5) :
                VerifyLockfileShape.extractLocalGitTarget(nonSemverVersion);
    }
}
