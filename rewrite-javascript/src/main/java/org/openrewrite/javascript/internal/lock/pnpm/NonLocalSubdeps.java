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
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolutionContext;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.ResolveDependencyOptions;
import org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.WantedDependency;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.openrewrite.javascript.internal.lock.pnpm.ResolveDependencies.asMap;

/**
 * Port of @pnpm/installing.deps-resolver src/nonLocalSubdeps.ts (pnpm 11.29.0): a package that is not local, one of a
 * registry, a repository or a tarball URL, may not depend on a place of the file system pnpm runs on, unless the
 * project's own configuration makes it.
 */
final class NonLocalSubdeps {

    private static final String[] CHILD_SPEC_GROUPS = {"dependencies", "optionalDependencies"};

    private static final Pattern GIT_FILE_PROTOCOL = Pattern.compile("^git\\+file:", Pattern.CASE_INSENSITIVE);
    private static final Pattern FILE_PROTOCOL = Pattern.compile("^file:", Pattern.CASE_INSENSITIVE);
    private static final Pattern NPM_PROTOCOL = Pattern.compile("^npm:", Pattern.CASE_INSENSITIVE);

    private NonLocalSubdeps() {
    }

    @Value
    static class ParentIdentity {
        @Nullable
        String name;

        @Nullable
        String version;

        static ParentIdentity of(Map<String, @Nullable Object> manifest) {
            return new ParentIdentity(stringOrNull(manifest.get("name")), stringOrNull(manifest.get("version")));
        }
    }

    /**
     * Whether the response is a local directory, a local tarball or a workspace package, whose own manifest may name
     * places of the file system.
     */
    static boolean isLocalPackageResponse(PackageRequester.PackageResponse pkgResponse) {
        if (pkgResponse.isLocal()) {
            return true;
        }
        String rawId = pkgResponse.getId();
        if (DepPath.packageRootLinkTarget(rawId) != null) {
            return false;
        }
        String resolvedVia = pkgResponse.getResolvedVia();
        return "directory".equals(pkgResponse.getResolution().get("type")) || "local-filesystem".equals(resolvedVia) ||
               isWorkspace(resolvedVia) || rawId.startsWith("file:") || rawId.startsWith("link:");
    }

    static boolean isWorkspace(@Nullable String resolvedVia) {
        return "workspace".equals(resolvedVia) ||
               PackageRequester.RESOLVED_VIA_WORKSPACE_PATH.equals(resolvedVia);
    }

    /**
     * Rejects a package that is not local for a dependency on the file system the hooks did not put there, and records
     * what it and its peers may resolve to; {@code preHook} is its manifest as the hooks were given it.
     */
    static void validateAndRecordNonLocalManifest(ResolutionContext ctx, PackageRequester.PackageResponse pkgResponse,
                                                  Map<String, @Nullable Object> preHook,
                                                  Map<String, @Nullable Object> hookedManifest) {
        if (isLocalPackageResponse(pkgResponse)) {
            NonLocalPeerTracking.recordLocalPackagePeerSpecs(ctx, pkgResponse.getId(), hookedManifest);
            return;
        }
        for (String field : CHILD_SPEC_GROUPS) {
            rejectRetainedFieldSpecs(ctx, pkgResponse, preHook, hookedManifest, field);
        }
        recordHookAuthorizedChildren(ctx, pkgResponse.getId(), preHook, hookedManifest);
        NonLocalPeerTracking.recordNonLocalPeerSpecs(ctx, pkgResponse, preHook, hookedManifest);
    }

    /**
     * Rejects a dependency of a package that is not local which resolved to the file system all the same.
     */
    static void assertLocalSubdepAllowed(ResolutionContext ctx, ResolveDependencyOptions options,
                                         WantedDependency wantedDependency,
                                         PackageRequester.PackageResponse pkgResponse) {
        String bareSpecifier = wantedDependency.getBareSpecifier();
        if (options.currentDepth <= 0 || DepPath.packageRootLinkTarget(bareSpecifier) != null) {
            return;
        }
        String parentId = options.parentPkg.getPkgId();
        if (isLocalGitPkgId(parentId) && isGitFileSpec(bareSpecifier)) {
            return;
        }
        Set<String> authorized = ctx.getHookAuthorizedLocalChildrenByPkgId().get(parentId);
        String alias = wantedDependency.getAlias() == null ? "" : wantedDependency.getAlias();
        if (authorized == null || authorized.contains(alias) ||
            !isDisallowedChildProvenance(ctx, bareSpecifier, pkgResponse.getResolvedVia(), options.currentDepth)) {
            return;
        }
        rejectLocalSubdep(ctx, parentId, alias, bareSpecifier);
    }

    private static void rejectRetainedFieldSpecs(ResolutionContext ctx, PackageRequester.PackageResponse pkgResponse,
                                                 Map<String, @Nullable Object> preHook,
                                                 Map<String, @Nullable Object> hooked, String field) {
        Map<String, @Nullable Object> entries = asMap(preHook.get(field));
        ParentIdentity parent = ParentIdentity.of(hooked);
        for (String alias : Js.keys(entries)) {
            Object rawSpec = entries.get(alias);
            if (!isDisallowedManifestEntrySpec(ctx, pkgResponse, rawSpec)) {
                continue;
            }
            String spec = (String) rawSpec;
            if (spec.equals(asMap(hooked.get(field)).get(alias)) &&
                !overrideAuthorizesSpec(ctx, parent, alias, spec)) {
                rejectLocalSubdep(ctx, describeNonLocalPackage(pkgResponse.getId(), hooked), alias, spec);
            }
        }
    }

    private static boolean isDisallowedManifestEntrySpec(ResolutionContext ctx,
                                                         PackageRequester.PackageResponse pkgResponse,
                                                         @Nullable Object rawSpec) {
        return rawSpec instanceof String && isForbiddenManifestSpec(ctx, (String) rawSpec) &&
               !(isGitFileSpec((String) rawSpec) && isLocalGitParentResponse(pkgResponse));
    }

    private static boolean isLocalGitParentResponse(PackageRequester.PackageResponse pkgResponse) {
        Object repo = pkgResponse.getResolution().get("repo");
        return "git".equals(pkgResponse.getResolution().get("type")) && repo instanceof String &&
               FILE_PROTOCOL.matcher((String) repo).find() || isLocalGitPkgId(pkgResponse.getId());
    }

    private static boolean isLocalGitPkgId(String pkgId) {
        return isGitFile(DepPath.removeSuffix(pkgId));
    }

    private static boolean isGitFileSpec(String spec) {
        String trimmed = Js.trim(spec);
        return GIT_FILE_PROTOCOL.matcher(trimmed).find() ||
               NPM_PROTOCOL.matcher(trimmed).find() && isGitFile(trimmed.substring(4));
    }

    private static boolean isGitFile(String locator) {
        int atIdx = locator.lastIndexOf('@');
        return GIT_FILE_PROTOCOL.matcher(locator).find() ||
               atIdx >= 1 && GIT_FILE_PROTOCOL.matcher(locator.substring(atIdx + 1)).find();
    }

    static boolean isForbiddenManifestSpec(ResolutionContext ctx, String specifier) {
        return DepPath.packageRootLinkTarget(specifier) == null &&
               HostFilesystem.isNonLocalFilesystemSubdepSpec(specifier,
                       prefix -> ctx.getNamedRegistryPrefixes().contains(prefix + ":"));
    }

    private static void recordHookAuthorizedChildren(ResolutionContext ctx, String pkgId,
                                                     Map<String, @Nullable Object> preHook,
                                                     Map<String, @Nullable Object> hooked) {
        Set<String> authorized = ctx.getHookAuthorizedLocalChildrenByPkgId()
                .computeIfAbsent(pkgId, id -> new HashSet<>());
        ParentIdentity parent = ParentIdentity.of(hooked);
        for (String field : CHILD_SPEC_GROUPS) {
            for (Map.Entry<String, @Nullable Object> entry : asMap(hooked.get(field)).entrySet()) {
                Object postSpec = entry.getValue();
                if (postSpec instanceof String && (!postSpec.equals(asMap(preHook.get(field)).get(entry.getKey())) ||
                                                   overrideAuthorizesSpec(ctx, parent, entry.getKey(),
                                                           (String) postSpec))) {
                    authorized.add(entry.getKey());
                }
            }
        }
    }

    private static boolean isDisallowedChildProvenance(ResolutionContext ctx, String bareSpecifier,
                                                       @Nullable String resolvedVia, int currentDepth) {
        if (isForbiddenManifestSpec(ctx, bareSpecifier)) {
            return true;
        }
        if (bareSpecifier.toLowerCase(Locale.ROOT).startsWith("workspace:")) {
            return false;
        }
        return "local-filesystem".equals(resolvedVia) ||
               isWorkspace(resolvedVia) && currentDepth > ctx.getLinkWorkspacePackagesDepth();
    }

    /**
     * Whether an override of the project gives the dependency or peer {@code alias} this very specifier; one scoped to
     * a parent only for that {@code parent}.
     */
    static boolean overrideAuthorizesSpec(ResolutionContext ctx, @Nullable ParentIdentity parent, String alias,
                                          String specifier) {
        for (ParseOverrides.VersionOverride override : ctx.getParsedOverrides()) {
            if (overrideEntryMatches(override, parent, alias, specifier, ctx.getRelease())) {
                return true;
            }
        }
        return false;
    }

    private static boolean overrideEntryMatches(ParseOverrides.VersionOverride entry, @Nullable ParentIdentity parent,
                                                String alias, String specifier, PnpmRelease release) {
        if (!alias.equals(entry.getTargetPkg().getName()) || !specifier.equals(entry.getNewBareSpecifier())) {
            return false;
        }
        String targetRange = entry.getTargetPkg().getBareSpecifier();
        if (targetRange != null && !"*".equals(targetRange) && !targetRange.equals(specifier)) {
            return false;
        }
        ParseOverrides.PackageSelector parentPkg = entry.getParentPkg();
        if (parentPkg == null) {
            return true;
        }
        if (parent == null || !parentPkg.getName().equals(parent.getName())) {
            return false;
        }
        return !Js.truthy(parentPkg.getBareSpecifier()) || parent.getVersion() != null &&
               release.underSemver(semver -> NodeSemver.satisfies(parent.getVersion(), parentPkg.getBareSpecifier(),
                       NodeSemver.Options.DEFAULT.release(semver)));
    }

    static String describeNonLocalPackage(String pkgId, Map<String, @Nullable Object> manifest) {
        if (!Js.truthy(manifest.get("name"))) {
            return pkgId;
        }
        String name = Js.string(manifest.get("name"));
        return Js.truthy(manifest.get("version")) ? name + "@" + Js.string(manifest.get("version")) : name;
    }

    /**
     * {@code createLocalSubdepError}, thrown where the release does.
     */
    static void rejectLocalSubdep(ResolutionContext ctx, String parent, String alias, String specifier) {
        if (ctx.getRelease().rejectsALocalDependencyOfANonLocalPackage()) {
            throw new PnpmError("LOCAL_SUBDEP_NOT_ALLOWED", "Cannot resolve local filesystem dependency \"" +
                                                            specifier + "\" for \"" + alias +
                                                            "\" declared by non-local package \"" + parent + "\"");
        }
    }

    private static @Nullable String stringOrNull(@Nullable Object value) {
        return value instanceof String ? (String) value : null;
    }
}
