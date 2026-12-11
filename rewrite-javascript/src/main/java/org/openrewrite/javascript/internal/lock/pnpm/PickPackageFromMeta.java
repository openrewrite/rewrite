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
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.EcmaScript;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.UriComponent;
import org.openrewrite.javascript.internal.lock.V8Date;
import org.openrewrite.javascript.internal.lock.ValidateNpmPackageName;
import org.openrewrite.javascript.internal.lock.WhatwgUrl;
import org.openrewrite.javascript.semver.NodeSemver;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/resolving.npm-resolver src/pickPackageFromMeta.ts and src/parseBareSpecifier.ts (pnpm 11.2.2), with
 * @pnpm/resolving.registry.pkg-metadata-filter and parse-npm-tarball-url 5.0.0.
 */
final class PickPackageFromMeta {

    private PickPackageFromMeta() {
    }

    /**
     * {@code RegistryPackageSpec}: a {@code tag}, {@code version} or {@code range} of a package name.
     */
    @Value
    static class RegistryPackageSpec {
        String type;
        String name;
        String fetchSpec;

        @Nullable
        String normalizedBareSpecifier;
    }

    /**
     * {@code pickVersionByVersionRange}'s and {@code pickLowestVersionByVersionRange}'s arguments.
     */
    @Value
    static class VersionRangeOptions {
        Map<String, @Nullable Object> meta;
        String versionRange;

        @Nullable
        Map<String, PreferredVersions.Selector> preferredVersionSelectors;

        /**
         * The release whose node-semver reads the range.
         */
        PnpmRelease release;

        // semver's range functions under the release's node-semver, the loose options npm-resolver passes
        boolean satisfies(String version) {
            return release.underSemver(semver -> NodeSemver.satisfies(version, versionRange,
                    NodeSemver.Options.LOOSE.release(semver)));
        }

        @Nullable
        String maxSatisfying(List<String> versions) {
            return release.underSemver(semver -> NodeSemver.maxSatisfying(versions, versionRange,
                    NodeSemver.Options.LOOSE.release(semver)));
        }

        @Nullable
        String minSatisfying(List<String> versions) {
            return release.underSemver(semver -> NodeSemver.minSatisfying(versions, versionRange,
                    NodeSemver.Options.LOOSE.release(semver)));
        }
    }

    // semver.validRange(range) under the release's node-semver
    private static boolean validRange(String range, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.validRange(range,
                NodeSemver.Options.DEFAULT.release(semver))) != null;
    }

    /**
     * {@code parseBareSpecifier} of the npm resolver for a registry spec ({@code npm:} aliases, versions, ranges,
     * tags, a tarball URL on the registry); null for any other specifier.
     */
    static @Nullable RegistryPackageSpec parseBareSpecifier(String bareSpecifier, @Nullable String alias,
                                                            String defaultTag, String registry) {
        return parseBareSpecifier(bareSpecifier, alias, defaultTag, registry, PnpmRelease.PORTED);
    }

    /**
     * {@link #parseBareSpecifier(String, String, String, String)} over the node-semver {@code release} bundles.
     */
    static @Nullable RegistryPackageSpec parseBareSpecifier(String bareSpecifier, @Nullable String alias,
                                                            String defaultTag, String registry,
                                                            PnpmRelease release) {
        String name = alias;
        if (bareSpecifier.startsWith("npm:")) {
            bareSpecifier = bareSpecifier.substring(4);
            // before 11.1.0 (pnpm/pnpm#11324) a range after npm: is taken for a package name, as anything without an
            // @ past its first character (PnpmRelease#takesTheAliasAsTheNameOfAnNpmRange); the two read every such
            // range otherwise
            if (alias != null && !alias.isEmpty() &&
                validRange(bareSpecifier, release) && release.takesTheAliasAsTheNameOfAnNpmRange()) {
                name = alias;
            } else {
                int index = bareSpecifier.lastIndexOf('@');
                if (index < 1) {
                    name = bareSpecifier;
                    bareSpecifier = defaultTag;
                } else {
                    name = bareSpecifier.substring(0, index);
                    bareSpecifier = bareSpecifier.substring(index + 1);
                }
            }
        }
        if (name != null && !name.isEmpty() &&
            !(firstMemberHasColon(bareSpecifier) && release.leavesAProtocolUnionToItsResolver())) {
            RegistryPackageSpec spec = selectorSpec(name, bareSpecifier, release);
            if (spec != null) {
                return spec;
            }
        }
        if (bareSpecifier.startsWith(registry)) {
            String[] pkg = release.readsATarballNameAfterTheRegistryPath() ?
                    parseNpmTarballUrl(bareSpecifier, registry) : parseNpmTarballUrl(bareSpecifier);
            if (pkg != null) {
                return new RegistryPackageSpec("version", pkg[0], pkg[1], bareSpecifier);
            }
        }
        return null;
    }

    // firstMemberHasColon (11.28.0): no npm version, range or tag holds a colon before its first space or |
    private static boolean firstMemberHasColon(String selector) {
        int colon = selector.indexOf(':');
        if (colon == -1) {
            return false;
        }
        for (int i = 0; i < colon; i++) {
            char c = selector.charAt(i);
            if (c == '|' || EcmaScript.isWhiteSpace(c)) {
                return false;
            }
        }
        return true;
    }

    // createRegistryRevisionsUnsupportedError's hint (11.28.7, PnpmRelease#rejectsRegistryRevisions)
    static final String REGISTRY_REVISIONS_HINT = "Registry revisions are supported by pnpm v12 and later.";

    // version-selector-type's {type, normalized} for a package name
    private static @Nullable RegistryPackageSpec selectorSpec(String name, String selector, PnpmRelease release) {
        String type = Verification.versionSelectorType(selector, release);
        if (type == null) {
            return null;
        }
        if ("version".equals(type) && isRevisionSelector(selector) && release.rejectsRegistryRevisions()) {
            throw new PnpmError("REGISTRY_REVISIONS_UNSUPPORTED", "Cannot resolve version specifier \"" + selector +
                                                                  "\": it selects a registry revision.",
                    REGISTRY_REVISIONS_HINT);
        }
        if ("version".equals(type) && isRevisionSelector(selector) && release.handlesRegistryRevisions()) {
            throw new CannotKnow("which revision of " + name + " the selector " + selector + " picks (pnpm selects " +
                                 "registry revisions from 11.25.0)");
        }
        String normalized = "version".equals(type) ? NodeSemver.valid(selector, NodeSemver.Options.LOOSE) :
                "range".equals(type) ? release.underSemver(semver -> NodeSemver.validRange(selector,
                        NodeSemver.Options.LOOSE.release(semver))) : selector;
        return new RegistryPackageSpec(type, name, normalized, null);
    }

    // parseRevisionSelector of 11.25.0: a build of r and digits alone
    private static boolean isRevisionSelector(String selector) {
        String trimmed = selector.trim();
        int buildIndex = trimmed.indexOf('+');
        return buildIndex != -1 && REVISION_BUILD.matcher(trimmed.substring(buildIndex + 1)).matches();
    }

    private static final Pattern REVISION_BUILD = Pattern.compile("r[0-9]+");

    static final Map<String, String> BUILTIN_NAMED_REGISTRIES =
            Collections.singletonMap("gh", "https://npm.pkg.github.com/");

    /**
     * The URL of the built-in {@code npmjs} named registry of 11.20.0.
     */
    static final String NPMJS_REGISTRY = "https://registry.npmjs.org/";

    @Value
    static class JsrRegistryPackageSpec {
        RegistryPackageSpec spec;
        String jsrPkgName;
    }

    @Value
    static class NamedRegistryPackageSpec {
        RegistryPackageSpec spec;
        String registryName;
    }

    static @Nullable JsrRegistryPackageSpec parseJsrSpecifierToRegistryPackageSpec(String rawSpecifier,
                                                                                   @Nullable String alias,
                                                                                   String defaultTag,
                                                                                   PnpmRelease release) {
        JsrSpecifierParser.JsrSpec spec = JsrSpecifierParser.parseJsrSpecifier(rawSpecifier, alias, release);
        if (spec == null || !Js.truthy(spec.getNpmPkgName())) {
            return null;
        }
        RegistryPackageSpec selector = selectorSpec(spec.getNpmPkgName(),
                spec.getVersionSelector() != null ? spec.getVersionSelector() : defaultTag, release);
        return selector == null ? null : new JsrRegistryPackageSpec(selector, spec.getJsrPkgName());
    }

    static @Nullable NamedRegistryPackageSpec parseNamedRegistrySpecifierToRegistryPackageSpec(
            String rawSpecifier, Set<String> knownRegistryNames, @Nullable String packageAlias, String defaultTag,
            PnpmRelease release) {
        int colon = rawSpecifier.indexOf(':');
        if (colon <= 0) {
            return null;
        }
        String registryName = rawSpecifier.substring(0, colon);
        if (!knownRegistryNames.contains(registryName)) {
            return null;
        }
        String body = rawSpecifier.substring(colon + 1);
        String pkgName;
        String versionSelector = null;
        boolean scopeWithoutName = false;
        if (ResolveDependencies.validRange(body, release) != null) {
            if (!Js.truthy(packageAlias)) {
                return null;
            }
            pkgName = packageAlias;
            versionSelector = body;
        } else if (!body.isEmpty() && body.charAt(0) == '@') {
            int index = body.lastIndexOf('@');
            if (index == 0) {
                pkgName = body;
            } else {
                pkgName = body.substring(0, index);
                versionSelector = body.substring(index + 1);
            }
            scopeWithoutName = pkgName.indexOf('/') == -1 || pkgName.endsWith("/");
        } else if (packageAlias != null && packageAlias.startsWith("@")) {
            pkgName = packageAlias;
            versionSelector = body;
        } else {
            int index = body.lastIndexOf('@');
            if (index < 1) {
                pkgName = body;
            } else {
                pkgName = body.substring(0, index);
                versionSelector = body.substring(index + 1);
            }
            if (pkgName.isEmpty()) {
                return null;
            }
        }
        // from 11.10.0 any form's name validate-npm-package-name 7.0.2 rejects is invalid; before, only a scope's
        // without a name (PnpmRelease#validatesANamedRegistryPackageName), asked where the two differ
        boolean invalidName = !ValidateNpmPackageName.validForOldPackages(pkgName,
                ValidateNpmPackageName.Release.V7_0_2);
        if (invalidName == scopeWithoutName ? invalidName :
                release.validatesANamedRegistryPackageName() ? invalidName : scopeWithoutName) {
            throw new PnpmError("INVALID_NAMED_REGISTRY_PACKAGE_NAME", "The package name '" + pkgName +
                    "' in named registry '" + registryName + ":' is invalid");
        }
        RegistryPackageSpec selector = selectorSpec(pkgName, versionSelector != null ? versionSelector : defaultTag,
                release);
        return selector == null ? null : new NamedRegistryPackageSpec(selector, registryName);
    }

    // parse-npm-tarball-url 5.0.0: the name and version a registry tarball URL names, null for another URL
    // parseBareSpecifier.ts' parseNpmTarballUrl (11.28.7): the name after the registry's path, the file name opening
    // with its scopeless name and a dash, null for a URL that does not parse or a malformed escape
    static String @Nullable [] parseNpmTarballUrl(String url, String registry) {
        WhatwgUrl parsed = WhatwgUrl.tryParse(url);
        WhatwgUrl registryUrl = WhatwgUrl.tryParse(registry);
        if (parsed == null || parsed.getHost().isEmpty() || registryUrl == null) {
            return null;
        }
        String registryPath = registryUrl.getPathname().replaceFirst("/+$", "");
        if (!parsed.getPathname().startsWith(registryPath)) {
            return null;
        }
        String[] parts = parsed.getPathname().substring(registryPath.length()).split("/-/", -1);
        if (parts.length != 2 || !parts[0].startsWith("/")) {
            return null;
        }
        String name;
        try {
            name = UriComponent.decodeURIComponent(parts[0].substring(1));
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (name.isEmpty()) {
            return null;
        }
        String scopelessNamePrefix = name.substring(name.lastIndexOf('/') + 1) + "-";
        String fileName = parts[1].replaceFirst("\\.tgz$", "");
        if (!fileName.startsWith(scopelessNamePrefix)) {
            return null;
        }
        String version = fileName.substring(scopelessNamePrefix.length());
        return NodeSemver.valid(version, NodeSemver.Options.LOOSE) == null ? null : new String[]{name, version};
    }

    private static String @Nullable [] parseNpmTarballUrl(String url) {
        WhatwgUrl parsed = WhatwgUrl.tryParse(url);
        if (parsed == null) {
            throw new JsError(JsError.TYPE_ERROR, "Invalid URL");
        }
        String path = parsed.getPathname();
        if (path.isEmpty() || parsed.getHost().isEmpty()) {
            return null;
        }
        String[] parts = path.split("/-/", -1);
        if (parts.length != 2) {
            return null;
        }
        String name;
        try {
            name = parts[0].isEmpty() ? "" : UriComponent.decodeURIComponent(parts[0].substring(1));
        } catch (IllegalArgumentException e) {
            throw new JsError(JsError.URI_ERROR, "URI malformed");
        }
        if (name.isEmpty()) {
            return null;
        }
        String pathWithNoExtension = parts[1].replaceFirst("\\.tgz$", "");
        int scopelessNameLength = name.length() - (name.indexOf('/') + 1);
        String version = scopelessNameLength + 1 <= pathWithNoExtension.length() ?
                pathWithNoExtension.substring(scopelessNameLength + 1) : "";
        if (NodeSemver.valid(version, NodeSemver.Options.LOOSE) == null) {
            return null;
        }
        return new String[]{name, version};
    }

    /**
     * {@code pickPackageFromMeta}: the version manifest the spec selects, null when none does;
     * {@code publishedByExclude} answers true, the versions it trusts, or null.
     */
    static @Nullable Map<String, @Nullable Object> pickPackageFromMeta(
            Function<VersionRangeOptions, @Nullable String> pickVersionByVersionRange,
            @Nullable Map<String, PreferredVersions.Selector> preferredVersionSelectors,
            @Nullable Instant publishedBy, @Nullable Function<String, @Nullable Object> publishedByExclude,
            Map<String, @Nullable Object> meta, RegistryPackageSpec spec) {
        return pickPackageFromMeta(pickVersionByVersionRange, preferredVersionSelectors, publishedBy,
                publishedByExclude, meta, spec, PnpmRelease.PORTED);
    }

    /**
     * {@link #pickPackageFromMeta(Function, Map, Instant, Function, Map, RegistryPackageSpec)} as {@code release}
     * runs it: before 11.2.0 a packument without times modified at the cutoff has none
     * ({@link PnpmRelease#takesAPackumentModifiedAtTheCutoffAsMature}).
     */
    @SuppressWarnings("unchecked")
    static @Nullable Map<String, @Nullable Object> pickPackageFromMeta(
            Function<VersionRangeOptions, @Nullable String> pickVersionByVersionRange,
            @Nullable Map<String, PreferredVersions.Selector> preferredVersionSelectors,
            @Nullable Instant publishedBy, @Nullable Function<String, @Nullable Object> publishedByExclude,
            Map<String, @Nullable Object> meta, RegistryPackageSpec spec, PnpmRelease release) {
        // from 11.28.7 the registry may confirm the requested name but not change it
        // (PnpmRelease#keepsTheRequestedNameOfAPackument)
        boolean keepsTheRequestedName = release.keepsTheRequestedNameOfAPackument();
        if (keepsTheRequestedName && Js.truthy(meta.get("name")) && !spec.getName().equals(meta.get("name"))) {
            throw new PnpmError("REGISTRY_NAME_MISMATCH", "The registry returned metadata for \"" +
                                                          Js.string(meta.get("name")) + "\" when \"" +
                                                          spec.getName() + "\" was requested");
        }
        if (publishedBy != null) {
            Object excludeResult = publishedByExclude == null ? null :
                    publishedByExclude.apply(Js.string(meta.get("name")));
            if (!Boolean.TRUE.equals(excludeResult)) {
                if (meta.get("time") != null) {
                    assertMetaHasTime(meta);
                    meta = filterPkgMetadataByPublishDate(meta, publishedBy,
                            excludeResult instanceof List ? (List<String>) excludeResult : null, release);
                } else {
                    Instant modifiedDate = parseModifiedDate(meta.get("modified"));
                    // pnpm 10 reads no modified (PnpmRelease#readsTheModifiedDateOfAnAbbreviatedPackument)
                    if (modifiedDate == null || modifiedDate.isAfter(publishedBy) ||
                        modifiedDate.equals(publishedBy) && !release.takesAPackumentModifiedAtTheCutoffAsMature() ||
                        !release.readsTheModifiedDateOfAnAbbreviatedPackument()) {
                        assertMetaHasTime(meta);
                    }
                }
            }
        }
        Object versions = meta.get("versions");
        if ((!(versions instanceof Map) || ((Map<?, ?>) versions).isEmpty()) && publishedBy == null) {
            Object time = meta.get("time");
            Object unpublished = time instanceof Map ? ((Map<String, Object>) time).get("unpublished") : null;
            Object unpublishedVersions = unpublished instanceof Map ?
                    ((Map<String, Object>) unpublished).get("versions") : null;
            if (unpublishedVersions instanceof List && !((List<?>) unpublishedVersions).isEmpty()) {
                throw new PnpmError("UNPUBLISHED_PKG", "No versions available for " + spec.getName() +
                                                       " because it was unpublished");
            }
            throw new PnpmError("NO_VERSIONS", "No versions available for " + spec.getName() +
                                               ". The package may be unpublished.");
        }
        try {
            String version;
            switch (spec.getType()) {
                case "version":
                    version = spec.getFetchSpec();
                    break;
                case "tag": {
                    Object tag = ((Map<String, Object>) meta.get("dist-tags")).get(spec.getFetchSpec());
                    version = tag == null ? null : Js.string(tag);
                    break;
                }
                default:
                    version = pickVersionByVersionRange.apply(new VersionRangeOptions(meta, spec.getFetchSpec(),
                            preferredVersionSelectors, release));
            }
            if (version == null || version.isEmpty()) {
                return null;
            }
            Object manifest = ((Map<String, Object>) meta.get("versions")).get(version);
            if (keepsTheRequestedName) {
                if (manifest instanceof Map && !spec.getName().equals(((Map<String, Object>) manifest).get("name"))) {
                    manifest = new LinkedHashMap<>((Map<String, Object>) manifest);
                    ((Map<String, Object>) manifest).put("name", spec.getName());
                }
            } else if (manifest instanceof Map && Js.truthy(meta.get("name"))) {
                ((Map<String, Object>) manifest).put("name", meta.get("name"));
            }
            return (Map<String, @Nullable Object>) manifest;
        } catch (PnpmError | CannotKnow e) {
            throw e;
        } catch (RuntimeException e) {
            throw new PnpmError("MALFORMED_METADATA", "Received malformed metadata for \"" + spec.getName() + "\"",
                    "This might mean that the package was unpublished from the registry");
        }
    }

    static void assertMetaHasTime(Map<String, @Nullable Object> meta) {
        if (meta.get("time") == null) {
            throw new PnpmError("MISSING_TIME", "The metadata of " + Js.string(meta.get("name")) +
                                                " is missing the \"time\" field");
        }
    }

    private static @Nullable Instant parseModifiedDate(@Nullable Object modified) {
        if (!Js.truthy(modified)) {
            return null;
        }
        double time = V8Date.dateParse(Js.string(modified));
        return Double.isNaN(time) ? null : Instant.ofEpochMilli((long) time);
    }

    private static boolean semverSatisfiesLoose(@Nullable String version, String range, PnpmRelease release) {
        if (version == null) {
            return false;
        }
        try {
            return release.underSemver(semver -> NodeSemver.satisfies(version, range,
                    NodeSemver.Options.LOOSE.release(semver)));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> versionKeys(Map<String, @Nullable Object> meta) {
        Object versions = meta.get("versions");
        return versions instanceof Map ? new ArrayList<>(Js.keys((Map<String, Object>) versions)) : new ArrayList<>();
    }

    static @Nullable String pickLowestVersionByVersionRange(VersionRangeOptions options) {
        Map<String, PreferredVersions.Selector> selectors = options.getPreferredVersionSelectors();
        if (selectors != null && !selectors.isEmpty()) {
            for (List<String> preferredVersions : prioritizePreferredVersions(options.getMeta(),
                    options.getVersionRange(), selectors, options.getRelease())) {
                String preferredVersion = options.minSatisfying(preferredVersions);
                if (preferredVersion != null) {
                    return preferredVersion;
                }
            }
        }
        List<String> versions = versionKeys(options.getMeta());
        if ("*".equals(options.getVersionRange())) {
            // semver.compare is consistent, so any stable sort gives V8's order
            versions.sort((a, b) -> NodeSemver.compare(a, b, NodeSemver.Options.DEFAULT));
            return versions.isEmpty() ? null : versions.get(0);
        }
        return options.minSatisfying(versions);
    }

    @SuppressWarnings("unchecked")
    static @Nullable String pickVersionByVersionRange(VersionRangeOptions options) {
        Map<String, @Nullable Object> meta = options.getMeta();
        String versionRange = options.getVersionRange();
        Object latestValue = ((Map<String, Object>) meta.get("dist-tags")).get("latest");
        String latest = latestValue == null ? null : Js.string(latestValue);
        Map<String, PreferredVersions.Selector> selectors = options.getPreferredVersionSelectors();
        if (selectors != null && !selectors.isEmpty()) {
            for (List<String> preferredVersions : prioritizePreferredVersions(meta, versionRange, selectors,
                    options.getRelease())) {
                boolean latestPreferred = latest != null && preferredVersions.contains(latest) &&
                                          semverSatisfiesLoose(latest, versionRange, options.getRelease());
                if (latestPreferred && !options.getRelease().skipsDeprecatedVersionsOnEveryRangePick()) {
                    return latest;
                }
                String preferredVersion = latestPreferred ? latest : options.maxSatisfying(preferredVersions);
                if (preferredVersion != null) {
                    if (options.getRelease().skipsDeprecatedVersionsOnEveryRangePick()) {
                        String nonDeprecated = nonDeprecatedPick(options, preferredVersions, preferredVersion);
                        return nonDeprecated == null ? preferredVersion : nonDeprecated;
                    }
                    return preferredVersion;
                }
            }
        }
        List<String> versions = versionKeys(meta);
        Map<String, Object> versionManifests = (Map<String, Object>) meta.get("versions");
        if (Js.truthy(latest) && ("*".equals(versionRange) ||
                                  semverSatisfiesLoose(latest, versionRange, options.getRelease()))) {
            if (options.getRelease().skipsDeprecatedVersionsOnEveryRangePick() &&
                Js.truthy(deprecated(versionManifests.get(latest)))) {
                String nonDeprecated = nonDeprecatedPick(options, versions, latest);
                return nonDeprecated == null ? latest : nonDeprecated;
            }
            return latest;
        }
        String maxVersion = options.maxSatisfying(versions);
        if (maxVersion != null && Js.truthy(deprecated(versionManifests.get(maxVersion))) && versions.size() > 1) {
            List<String> nonDeprecatedVersions = new ArrayList<>();
            for (String version : versions) {
                Object versionMeta = versionManifests.get(version);
                if (!Js.truthy(deprecated(versionMeta))) {
                    Object v = versionMeta instanceof Map ? ((Map<String, Object>) versionMeta).get("version") : null;
                    nonDeprecatedVersions.add(Js.string(v == null ? Js.UNDEFINED : v));
                }
            }
            String maxNonDeprecatedVersion = options.maxSatisfying(nonDeprecatedVersions);
            if (maxNonDeprecatedVersion != null) {
                return maxNonDeprecatedVersion;
            }
        }
        return maxVersion;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable String nonDeprecatedPick(VersionRangeOptions options, List<String> candidates,
                                                      String picked) {
        Map<String, Object> versionManifests = (Map<String, Object>) options.getMeta().get("versions");
        if (!Js.truthy(deprecated(versionManifests.get(picked))) || candidates.size() <= 1) {
            return null;
        }
        List<String> nonDeprecatedVersions = new ArrayList<>();
        for (String version : candidates) {
            if (!Js.truthy(deprecated(versionManifests.get(version)))) {
                nonDeprecatedVersions.add(version);
            }
        }
        String versionRange = options.getVersionRange();
        PnpmRelease release = options.getRelease();
        if ("*".equals(versionRange) && !semverSatisfiesLoose(picked, versionRange, release)) {
            String pickedRelease = releaseOf(picked, release);
            if (pickedRelease != null) {
                String sameRelease = null;
                for (String version : nonDeprecatedVersions) {
                    String best = sameRelease;
                    if (pickedRelease.equals(releaseOf(version, release)) && (best == null ||
                            release.underSemver(semver -> NodeSemver.compare(version, best,
                                    NodeSemver.Options.LOOSE.release(semver))) > 0)) {
                        sameRelease = version;
                    }
                }
                if (sameRelease != null) {
                    return sameRelease;
                }
            }
        }
        return options.maxSatisfying(nonDeprecatedVersions);
    }

    private static @Nullable String releaseOf(String version, PnpmRelease release) {
        String valid = release.underSemver(semver -> NodeSemver.valid(version,
                NodeSemver.Options.LOOSE.release(semver)));
        if (valid == null) {
            return null;
        }
        int prerelease = valid.indexOf('-');
        return prerelease < 0 ? valid : valid.substring(0, prerelease);
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object deprecated(@Nullable Object versionMeta) {
        return versionMeta instanceof Map ? ((Map<String, Object>) versionMeta).get("deprecated") : null;
    }

    @SuppressWarnings("unchecked")
    static List<List<String>> prioritizePreferredVersions(
            Map<String, @Nullable Object> meta, String versionRange,
            Map<String, PreferredVersions.Selector> preferredVerSelectors, PnpmRelease release) {
        Map<String, Long> versionsPrioritizer = new LinkedHashMap<>();
        for (String version : versionKeys(meta)) {
            if (semverSatisfiesLoose(version, versionRange, release)) {
                add(versionsPrioritizer, version, 0);
            }
        }
        for (String preferredSelector : Js.keys(preferredVerSelectors)) {
            PreferredVersions.Selector selector = preferredVerSelectors.get(preferredSelector);
            long weight = selector.getWeight() == null ? PreferredVersions.resolvedVersionSelectorWeight(release) :
                    selector.getWeight();
            if (preferredSelector.equals(versionRange)) {
                continue;
            }
            switch (selector.getSelectorType()) {
                case "tag": {
                    Object version = ((Map<String, Object>) meta.get("dist-tags")).get(preferredSelector);
                    add(versionsPrioritizer, version == null ? "undefined" : Js.string(version), weight);
                    break;
                }
                case "range":
                    for (String version : versionKeys(meta)) {
                        if (semverSatisfiesLoose(version, preferredSelector, release)) {
                            add(versionsPrioritizer, version, weight);
                        }
                    }
                    break;
                case "version": {
                    Object versions = meta.get("versions");
                    if (versions instanceof Map && Js.truthy(((Map<String, Object>) versions).get(preferredSelector))) {
                        add(versionsPrioritizer, preferredSelector, weight);
                    }
                    break;
                }
                default:
                    break;
            }
        }
        Map<Long, List<String>> versionsByWeight = new LinkedHashMap<>();
        for (String version : Js.keys(versionsPrioritizer)) {
            versionsByWeight.computeIfAbsent(versionsPrioritizer.get(version), w -> new ArrayList<>()).add(version);
        }
        List<Long> weights = new ArrayList<>(versionsByWeight.keySet());
        weights.sort((a, b) -> Long.compare(b, a));
        List<List<String>> byPriority = new ArrayList<>();
        for (Long weight : weights) {
            byPriority.add(versionsByWeight.get(weight));
        }
        return byPriority;
    }

    // PreferredVersionsPrioritizer.add: a falsy (zero) weight is replaced, not added to
    private static void add(Map<String, Long> preferredVersions, String version, long weight) {
        Long existing = preferredVersions.get(version);
        if (existing == null || existing == 0) {
            preferredVersions.put(version, weight);
        } else {
            preferredVersions.put(version, existing + weight);
        }
    }

    /**
     * @pnpm/resolving.registry.pkg-metadata-filter {@code filterPkgMetadataByPublishDate}: the versions published at
     * or before the cutoff (or trusted), each dist-tag kept or moved to the best version left.
     */
    static Map<String, @Nullable Object> filterPkgMetadataByPublishDate(Map<String, @Nullable Object> pkgDoc,
                                                                       Instant publishedBy,
                                                                       @Nullable List<String> trustedVersions) {
        return filterPkgMetadataByPublishDate(pkgDoc, publishedBy, trustedVersions, PnpmRelease.PORTED);
    }

    /**
     * {@link #filterPkgMetadataByPublishDate(Map, Instant, List)} as {@code release} filters: from 11.19.0 a
     * {@code latest} tag moves to no version above its own ({@link PnpmRelease#boundsTheLatestFallbackByItsTarget}),
     * from 11.21.0 any tag ({@link PnpmRelease#boundsEveryTagsFallbackByItsTarget}).
     */
    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> filterPkgMetadataByPublishDate(Map<String, @Nullable Object> pkgDoc,
                                                                       Instant publishedBy,
                                                                       @Nullable List<String> trustedVersions,
                                                                       PnpmRelease release) {
        Map<String, Object> time = (Map<String, Object>) pkgDoc.get("time");
        return filterPkgMetadataVersions(pkgDoc, version -> {
            Object timeStr = time.get(version);
            boolean withinDate = Js.truthy(timeStr) && !Double.isNaN(V8Date.dateParse(Js.string(timeStr))) &&
                                 V8Date.dateParse(Js.string(timeStr)) <= publishedBy.toEpochMilli();
            return withinDate || trustedVersions != null && trustedVersions.contains(version);
        }, release);
    }

    /**
     * {@code filterPkgMetadataVersions} (11.28.0, the filter of {@link #filterPkgMetadataByPublishDate(Map, Instant,
     * List, PnpmRelease)} before): the versions {@code keep} accepts, each dist-tag kept or moved to the best version
     * left.
     */
    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> filterPkgMetadataVersions(Map<String, @Nullable Object> pkgDoc,
                                                                  Predicate<String> keep, PnpmRelease release) {
        Map<String, Object> versions = pkgDoc.get("versions") instanceof Map ?
                (Map<String, Object>) pkgDoc.get("versions") : new LinkedHashMap<>();
        Map<String, @Nullable Object> versionsWithinDate = new LinkedHashMap<>();
        for (String version : Js.keys(versions)) {
            if (keep.test(version)) {
                versionsWithinDate.put(version, versions.get(version));
            }
        }
        Map<String, @Nullable Object> distTagsWithinDate = new LinkedHashMap<>();
        Map<String, Object> allDistTags = pkgDoc.get("dist-tags") instanceof Map ?
                (Map<String, Object>) pkgDoc.get("dist-tags") : new LinkedHashMap<>();
        for (String tag : Js.keys(allDistTags)) {
            String distTagVersion = Js.string(allDistTags.get(tag));
            if (Js.truthy(versionsWithinDate.get(distTagVersion))) {
                distTagsWithinDate.put(tag, distTagVersion);
                continue;
            }
            String original = NodeSemver.valid(distTagVersion, NodeSemver.Options.LOOSE);
            if (original == null) {
                continue;
            }
            boolean originalIsPrerelease = original.contains("-");
            long originalMajor = Long.parseLong(original.substring(0, original.indexOf('.')));
            boolean ranksByTier = release.ranksADistTagFallbackByTier();
            String bestVersion = null;
            int bestTier = -1;
            for (String candidate : Js.keys(versionsWithinDate)) {
                String parsed = NodeSemver.valid(candidate, NodeSemver.Options.LOOSE);
                int tier = -1;
                if (ranksByTier) {
                    if (parsed == null || NodeSemver.compare(parsed, original, NodeSemver.Options.LOOSE) > 0) {
                        continue;
                    }
                    tier = getTagCandidateTier(tag, original, parsed);
                    if (tier < 0) {
                        continue;
                    }
                } else if (parsed == null ||
                           NodeSemver.compare(parsed, original, NodeSemver.Options.LOOSE) > 0 &&
                           ("latest".equals(tag) ? release.boundsTheLatestFallbackByItsTarget() :
                                   release.boundsEveryTagsFallbackByItsTarget()) ||
                           !"latest".equals(tag) &&
                           Long.parseLong(parsed.substring(0, parsed.indexOf('.'))) != originalMajor ||
                           parsed.contains("-") != originalIsPrerelease) {
                    continue;
                }
                if (bestVersion == null) {
                    bestVersion = candidate;
                    bestTier = tier;
                } else {
                    boolean candidateIsDeprecated = deprecated(versions.get(candidate)) != null;
                    boolean bestVersionIsDeprecated = deprecated(versions.get(bestVersion)) != null;
                    boolean candidateRanksHigher = tier != bestTier ? tier > bestTier :
                            NodeSemver.compare(candidate, bestVersion, NodeSemver.Options.LOOSE) > 0;
                    if (candidateRanksHigher && bestVersionIsDeprecated == candidateIsDeprecated ||
                        bestVersionIsDeprecated && !candidateIsDeprecated) {
                        bestVersion = candidate;
                        bestTier = tier;
                    }
                }
            }
            if (bestVersion != null) {
                distTagsWithinDate.put(tag, bestVersion);
            }
        }
        Map<String, @Nullable Object> filtered = new LinkedHashMap<>(pkgDoc);
        filtered.put("versions", versionsWithinDate);
        filtered.put("dist-tags", distTagsWithinDate);
        return filtered;
    }

    private static final int LOWER_MAJOR = 0;
    private static final int PRERELEASE_OF_MAJOR = 1;
    private static final int SAME_LANE = 2;

    // getTagCandidateTier (11.28.3, PnpmRelease#ranksADistTagFallbackByTier): how well a kept version stands in for
    // the tag's target, -1 where it does not; a prerelease of a stable target's major ranks above a lower major
    private static int getTagCandidateTier(String tag, String original, String candidate) {
        boolean originalIsPrerelease = original.contains("-");
        boolean candidateIsPrerelease = candidate.contains("-");
        long originalMajor = Long.parseLong(original.substring(0, original.indexOf('.')));
        long candidateMajor = Long.parseLong(candidate.substring(0, candidate.indexOf('.')));
        if (candidateIsPrerelease == originalIsPrerelease) {
            if (candidateMajor == originalMajor) {
                return SAME_LANE;
            }
            return "latest".equals(tag) ? LOWER_MAJOR : -1;
        }
        if (candidateIsPrerelease && candidateMajor == originalMajor &&
            NodeSemver.compare(candidate, original, NodeSemver.Options.LOOSE) < 0) {
            return PRERELEASE_OF_MAJOR;
        }
        return -1;
    }
}
