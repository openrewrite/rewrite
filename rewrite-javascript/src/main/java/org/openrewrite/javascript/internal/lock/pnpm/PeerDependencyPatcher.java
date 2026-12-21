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
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * Port of @pnpm/hooks.read-package-hook src/createPeerDependencyPatcher.ts and src/isSubRange.ts (pnpm 8.15.9): the
 * readPackage hook pnpm 8 makes of peerDependencyRules, which rewrites the peers of every manifest it reads
 * ({@link PnpmRelease#patchesPeerDependenciesByTheRules}).
 */
final class PeerDependencyPatcher {

    private PeerDependencyPatcher() {
    }

    /**
     * createReadPackageHook's last hook: the patcher of {@code rules}, where pnpm makes one.
     */
    static @Nullable ReadPackageHook appendTo(@Nullable ReadPackageHook hook,
                                              ReportPeerDependencyIssues.@Nullable PeerDependencyRules rules,
                                              PnpmRelease release) {
        if (rules == null) {
            return hook;
        }
        UnaryOperator<Map<String, @Nullable Object>> patcher = createPeerDependencyPatcher(rules, release);
        return hook == null ? ReadPackageHook.of(patcher) : hook.then(patcher);
    }

    @SuppressWarnings("unchecked")
    static UnaryOperator<Map<String, @Nullable Object>> createPeerDependencyPatcher(
            ReportPeerDependencyIssues.PeerDependencyRules rules, PnpmRelease release) {
        Predicate<String> ignoreMissingMatcher = Matcher.createMatcher(rules.getIgnoreMissing() == null ?
                Collections.emptyList() : rules.getIgnoreMissing(), release);
        Predicate<String> allowAnyMatcher = Matcher.createMatcher(rules.getAllowAny() == null ?
                Collections.emptyList() : rules.getAllowAny(), release);
        Map<String, List<String>> allowedVersionsMatchAll = new LinkedHashMap<>();
        Map<String, List<AllowedVersionsOfParent>> allowedVersionsByParentPkgName = new LinkedHashMap<>();
        parseAllowedVersions(rules.getAllowedVersions() == null ? Collections.emptyMap() :
                rules.getAllowedVersions(), allowedVersionsMatchAll, allowedVersionsByParentPkgName, release);
        return pkg -> {
            Object peerDependencies = pkg.get("peerDependencies");
            if (isEmpty(peerDependencies)) {
                return pkg;
            }
            Map<String, List<String>> allowedVersions = new LinkedHashMap<>(allowedVersionsMatchAll);
            allowedVersions.putAll(getAllowedVersionsByParentPkg(allowedVersionsByParentPkgName, pkg, release));
            if (!(peerDependencies instanceof Map)) {
                return pkg;
            }
            Map<String, @Nullable Object> peers = (Map<String, @Nullable Object>) peerDependencies;
            for (String peerName : new ArrayList<>(Js.keys(peers))) {
                Object peerVersion = peers.get(peerName);
                if (ignoreMissingMatcher.test(peerName) && !optional(pkg.get("peerDependenciesMeta"), peerName)) {
                    Object meta = pkg.get("peerDependenciesMeta");
                    if (meta == null || meta == Js.UNDEFINED) {
                        meta = new LinkedHashMap<String, @Nullable Object>();
                        pkg.put("peerDependenciesMeta", meta);
                    }
                    if (!(meta instanceof Map)) {
                        throw new CannotKnow("what pnpm makes of peerDependenciesMeta (" + Js.typeOf(meta) +
                                             ", where pnpm writes a property)");
                    }
                    Map<String, @Nullable Object> optional = new LinkedHashMap<>();
                    optional.put("optional", true);
                    ((Map<String, @Nullable Object>) meta).put(peerName, optional);
                }
                if (allowAnyMatcher.test(peerName)) {
                    peers.put(peerName, "*");
                    continue;
                }
                List<String> allowed = allowedVersions.get(peerName);
                if (allowed == null || "*".equals(peerVersion)) {
                    continue;
                }
                if (allowed.contains("*")) {
                    peers.put(peerName, "*");
                    continue;
                }
                if (!(peerVersion instanceof String)) {
                    throw new CannotKnow("what pnpm makes of the peer range " + peerName + " (" +
                                         Js.typeOf(peerVersion) + ", where pnpm splits a string)");
                }
                List<String> currentVersions = parseVersions((String) peerVersion);
                for (String allowedVersion : allowed) {
                    if (!currentVersions.contains(allowedVersion)) {
                        currentVersions.add(allowedVersion);
                    }
                }
                peers.put(peerName, String.join(" || ", currentVersions));
            }
            return pkg;
        };
    }

    private static final class AllowedVersionsOfParent {
        final ParseOverrides.PackageSelector parentPkg;
        final ParseOverrides.PackageSelector targetPkg;
        final List<String> ranges;

        AllowedVersionsOfParent(ParseOverrides.PackageSelector parentPkg, ParseOverrides.PackageSelector targetPkg,
                                List<String> ranges) {
            this.parentPkg = parentPkg;
            this.targetPkg = targetPkg;
            this.ranges = ranges;
        }
    }

    private static void parseAllowedVersions(Map<String, String> allowedVersions,
                                             Map<String, List<String>> allowedVersionsMatchAll,
                                             Map<String, List<AllowedVersionsOfParent>> byParentPkgName,
                                             PnpmRelease release) {
        List<ParseOverrides.VersionOverride> overrides;
        try {
            overrides = ParseOverrides.parseOverrides(allowedVersions, Collections.emptyMap(), release);
        } catch (PnpmError e) {
            throw new PnpmError("INVALID_ALLOWED_VERSION_SELECTOR", e.getMessage() +
                                                                    " in pnpm.peerDependencyRules.allowedVersions");
        }
        for (ParseOverrides.VersionOverride override : overrides) {
            List<String> ranges = parseVersions(override.getNewBareSpecifier());
            if (override.getParentPkg() == null) {
                allowedVersionsMatchAll.put(override.getTargetPkg().getName(), ranges);
                continue;
            }
            byParentPkgName.computeIfAbsent(override.getParentPkg().getName(), n -> new ArrayList<>())
                    .add(new AllowedVersionsOfParent(override.getParentPkg(), override.getTargetPkg(), ranges));
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> getAllowedVersionsByParentPkg(
            Map<String, List<AllowedVersionsOfParent>> byParentPkgName, Map<String, @Nullable Object> pkg,
            PnpmRelease release) {
        Object name = pkg.get("name");
        if (!Js.truthy(name) || byParentPkgName.get(Js.string(name)) == null) {
            return Collections.emptyMap();
        }
        Map<String, List<String>> acc = new LinkedHashMap<>();
        Object peerDependencies = pkg.get("peerDependencies");
        for (AllowedVersionsOfParent allowed : byParentPkgName.get(Js.string(name))) {
            if (peerDependencies == null || peerDependencies == Js.UNDEFINED) {
                throw new JsError(JsError.TYPE_ERROR, "Cannot read properties of " + Js.string(peerDependencies) +
                                                      " (reading '" + allowed.targetPkg.getName() + "')");
            }
            if (!(peerDependencies instanceof Map) ||
                !Js.truthy(((Map<String, @Nullable Object>) peerDependencies).get(allowed.targetPkg.getName()))) {
                continue;
            }
            String parentRange = allowed.parentPkg.getBareSpecifier();
            Object version = pkg.get("version");
            if (!Js.truthy(parentRange) || Js.truthy(version) &&
                                           (isSubRange(parentRange, Js.string(version), release) ||
                                            satisfies(Js.string(version), parentRange, release))) {
                acc.put(allowed.targetPkg.getName(), allowed.ranges);
            }
        }
        return acc;
    }

    // ramda's isEmpty: an empty object, array or string, never null or undefined
    private static boolean isEmpty(@Nullable Object value) {
        if (value instanceof Map) {
            return ((Map<?, ?>) value).isEmpty();
        }
        if (value instanceof List) {
            return ((List<?>) value).isEmpty();
        }
        return value instanceof String && ((String) value).isEmpty();
    }

    private static boolean optional(@Nullable Object peerDependenciesMeta, String peerName) {
        if (!(peerDependenciesMeta instanceof Map)) {
            return false;
        }
        Object meta = ((Map<?, ?>) peerDependenciesMeta).get(peerName);
        return meta instanceof Map && Js.truthy(((Map<?, ?>) meta).get("optional"));
    }

    private static List<String> parseVersions(String versions) {
        List<String> out = new ArrayList<>();
        for (String version : versions.split("\\|\\|", -1)) {
            out.add(version.trim());
        }
        return out;
    }

    private static boolean isSubRange(@Nullable String superRange, String subRange, PnpmRelease release) {
        return !Js.truthy(superRange) || subRange.equals(superRange) ||
               ResolveDependencies.validRange(subRange, release) != null &&
               ResolveDependencies.validRange(superRange, release) != null &&
               release.underSemver(semver -> NodeSemver.subset(subRange,
                       superRange, NodeSemver.Options.DEFAULT.release(semver)));
    }

    private static boolean satisfies(String version, String range, PnpmRelease release) {
        try {
            return release.underSemver(semver -> NodeSemver.satisfies(version,
                    range, NodeSemver.Options.DEFAULT.release(semver)));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
