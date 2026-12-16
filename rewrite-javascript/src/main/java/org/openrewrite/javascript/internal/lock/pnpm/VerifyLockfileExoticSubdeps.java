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
import org.openrewrite.javascript.internal.lock.WhatwgUrl;
import org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileResolutions.ResolutionPolicyViolation;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.openrewrite.javascript.internal.lock.pnpm.VerifyLockfileExoticSubdepsScope.lookupPackageSnapshot;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileExoticSubdeps.ts (pnpm 11.29.0): the lock's
 * dependencies that {@code blockExoticSubdeps} rejects, a git repository's or a tarball URL's under a package that is
 * no project.
 */
final class VerifyLockfileExoticSubdeps {

    static final String EXOTIC_SUBDEP_VIOLATION_CODE = "EXOTIC_SUBDEP";

    private static final List<String> DEFAULT_NODE_PREFIXES = Arrays.asList("https://nodejs.org/download/",
            "https://nodejs.org/dist/", "https://unofficial-builds.nodejs.org/download/release/");

    private static final Pattern ENCODED_PATH_ESCAPE_RE = Pattern.compile("%(?:2e|2f|5c)", Pattern.CASE_INSENSITIVE);

    private static final Pattern GIT_LOCATOR_RE = Pattern.compile("^(?:git\\+|github:|gitlab:|bitbucket:)");

    private static final Pattern HTTP_URL = Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    private final Map<String, PackageSnapshot> packages;
    private final VerifyLockfileExoticSubdepsScope scope;
    private final PnpmRelease release;
    private final VerifyLockfileExoticSubdepsPeers peers;
    private final Map<String, ResolutionPolicyViolation> violations = new LinkedHashMap<>();

    private VerifyLockfileExoticSubdeps(LockfileObject lockfile, Map<String, PackageSnapshot> packages,
                                        VerifyLockfileExoticSubdepsScope scope, PnpmRelease release) {
        this.packages = packages;
        this.scope = scope;
        this.release = release;
        this.peers = new VerifyLockfileExoticSubdepsPeers(packages, scope.collectAllowedPeerProviders(lockfile),
                Boolean.TRUE.equals(ResolveDependencies.asMap(lockfile.get("settings")).get("dedupePeers")), release);
    }

    /**
     * {@code collectExoticSubdepViolations}, none before {@link PnpmRelease#blocksTheExoticSubdepsOfTheLock}.
     */
    static List<ResolutionPolicyViolation> collectExoticSubdepViolations(
            LockfileObject lockfile, VerifyLockfileExoticSubdepsScope scope, PnpmRelease release) {
        Map<String, PackageSnapshot> packages = lockfile.getPackages();
        if (packages == null) {
            return Collections.emptyList();
        }
        VerifyLockfileExoticSubdeps scan = new VerifyLockfileExoticSubdeps(lockfile, packages, scope, release);
        for (Map.Entry<String, PackageSnapshot> parent : packages.entrySet()) {
            scan.scanParentSnapshot(parent.getKey(), parent.getValue());
        }
        if (scan.violations.isEmpty() || !release.blocksTheExoticSubdepsOfTheLock()) {
            return Collections.emptyList();
        }
        if (scope.isNamesADirectoryOutsideTheRoot()) {
            throw new CannotKnow("whether an exotic dependency the lock records is one of a directory outside the " +
                                 "project");
        }
        return new ArrayList<>(scan.violations.values());
    }

    private void scanParentSnapshot(String parentDepPath, PackageSnapshot parentSnapshot) {
        if (scope.isWorkspaceSnapshot(parentSnapshot)) {
            return;
        }
        VerifyLockfileExoticSubdepsPeers.ParentPeerState parentState =
                new VerifyLockfileExoticSubdepsPeers.ParentPeerState(parentDepPath, parentSnapshot);
        scanDependencyMap(parentState, parentSnapshot.getDependencies());
        scanDependencyMap(parentState, parentSnapshot.getOptionalDependencies());
    }

    private void scanDependencyMap(VerifyLockfileExoticSubdepsPeers.ParentPeerState parent,
                                   @Nullable Map<String, @Nullable String> deps) {
        if (deps == null) {
            return;
        }
        for (Map.Entry<String, @Nullable String> dep : deps.entrySet()) {
            if (dep.getValue() != null) {
                scanDependencyEdge(parent, dep.getKey(), dep.getValue());
            }
        }
    }

    private void scanDependencyEdge(VerifyLockfileExoticSubdepsPeers.ParentPeerState parent, String alias,
                                    String ref) {
        String childDepPath = DepPath.refToRelative(ref, alias);
        if (childDepPath == null) {
            return;
        }
        PackageSnapshot childSnapshot = lookupPackageSnapshot(packages, childDepPath);
        String resolvedVia = exoticResolvedVia(alias, childDepPath, childSnapshot);
        if (resolvedVia != null && !peers.isPeerSatisfactionEdge(alias, childDepPath, childSnapshot, parent)) {
            insertExoticViolation(alias, ref, childDepPath, childSnapshot, resolvedVia);
        }
    }

    private void insertExoticViolation(String alias, String ref, String childDepPath,
                                       @Nullable PackageSnapshot childSnapshot, String resolvedVia) {
        DepPath.DependencyPath childInfo = DepPath.parse(childDepPath, release);
        String name = Js.truthy(childInfo.getName()) ? childInfo.getName() : alias;
        String version = childSnapshot != null && childSnapshot.getVersion() != null ? childSnapshot.getVersion() :
                childInfo.getVersion();
        if (!Js.truthy(version)) {
            version = Js.truthy(childInfo.getNonSemverVersion()) ? childInfo.getNonSemverVersion() : ref;
        }
        Map<String, @Nullable Object> resolution = childSnapshot == null ? null : childSnapshot.getResolution();
        if (resolution == null) {
            resolution = Collections.singletonMap("tarball",
                    childInfo.getNonSemverVersion() != null ? childInfo.getNonSemverVersion() : ref);
        }
        violations.putIfAbsent(name + "@" + version + "@" + Js.jsonStringify(resolution),
                new ResolutionPolicyViolation(name, version, resolution, EXOTIC_SUBDEP_VIOLATION_CODE,
                        "(resolved via " + resolvedVia + ") is not allowed in subdependencies when " +
                        "blockExoticSubdeps is enabled"));
    }

    @Value
    private static class KeyShape {
        String name;

        @Nullable
        String nonSemverVersion;

        @Nullable
        String runtimeVersion;

        boolean isRegistryKey() {
            return nonSemverVersion == null;
        }

        boolean isFileKey() {
            return nonSemverVersion != null && nonSemverVersion.startsWith("file:");
        }
    }

    private @Nullable String exoticResolvedVia(String alias, String childDepPath,
                                               @Nullable PackageSnapshot snapshot) {
        DepPath.DependencyPath parsed = DepPath.parse(DepPath.removeSuffix(childDepPath), release);
        String name = parsed.getName();
        String nonSemverVersion = parsed.getNonSemverVersion();
        if (name == null || name.isEmpty()) {
            return null;
        }
        KeyShape keyShape = new KeyShape(name, nonSemverVersion,
                extractRuntimeVersion(alias, name, nonSemverVersion, snapshot));
        if (snapshot == null || snapshot.getResolution() == null) {
            if (nonSemverVersion != null && nonSemverVersion.startsWith("runtime:")) {
                return "url";
            }
            return nonSemverVersion != null && !keyShape.isFileKey() ? classifyNonSemverLocator(nonSemverVersion) :
                    null;
        }
        return resolutionExoticResolvedVia(snapshot.getResolution(), keyShape);
    }

    private static @Nullable String extractRuntimeVersion(String alias, String name, @Nullable String nonSemverVersion,
                                                          @Nullable PackageSnapshot snapshot) {
        if (!alias.equals(name) || !"node".equals(name) && !"deno".equals(name) && !"bun".equals(name) ||
            nonSemverVersion == null || !nonSemverVersion.startsWith("runtime:")) {
            return null;
        }
        String lockedVersion = nonSemverVersion.substring("runtime:".length());
        if (!lockedVersion.equals(NodeSemver.valid(lockedVersion, NodeSemver.Options.DEFAULT)) ||
            snapshot != null && snapshot.getVersion() != null && !snapshot.getVersion().equals(lockedVersion)) {
            return null;
        }
        return lockedVersion;
    }

    private @Nullable String resolutionExoticResolvedVia(@Nullable Object resolution, KeyShape keyShape) {
        if (!(resolution instanceof Map)) {
            return keyShape.isRegistryKey() ? null : classifyNonSemverLocator(keyShape.nonSemverVersion);
        }
        Map<?, ?> fields = (Map<?, ?>) resolution;
        Object type = fields.get("type");
        if (type instanceof String) {
            return typedResolutionExoticVia((String) type, fields, keyShape);
        }
        if (isSet(type)) {
            return "url";
        }
        return tarballOrRegistryExoticResolvedVia(fields.get("gitHosted"), fields.get("tarball"), keyShape);
    }

    private static boolean isSet(@Nullable Object value) {
        return value != null && value != Js.UNDEFINED;
    }

    private @Nullable String typedResolutionExoticVia(String type, Map<?, ?> fields, KeyShape keyShape) {
        if ("git".equals(type)) {
            return "git-repository";
        }
        if ("directory".equals(type) || type.startsWith("custom:")) {
            return null;
        }
        if ("binary".equals(type)) {
            return keyShape.runtimeVersion != null && fields.get("url") instanceof String &&
                   isAllowedRuntimeBinaryUrl(keyShape.name, keyShape.runtimeVersion, (String) fields.get("url")) ?
                    null : "url";
        }
        if ("variations".equals(type)) {
            return variationsExoticResolvedVia(fields.get("variants"), keyShape);
        }
        return "url";
    }

    private boolean isAllowedRuntimeBinaryUrl(String runtimeName, String lockedVersion, String url) {
        if (url.indexOf('\\') != -1 || hasUnsafeUrlPathSegments(url)) {
            return false;
        }
        WhatwgUrl parsed = parseHttpUrlWithoutCredentials(url);
        if (parsed == null) {
            return false;
        }
        List<String> prefixes;
        if ("node".equals(runtimeName)) {
            prefixes = new ArrayList<>(DEFAULT_NODE_PREFIXES);
            prefixes.addAll(scope.getNodeMirrors());
        } else {
            prefixes = Collections.singletonList("deno".equals(runtimeName) ?
                    "https://github.com/denoland/deno/releases/download/" :
                    "https://github.com/oven-sh/bun/releases/download/");
        }
        for (String prefix : prefixes) {
            if (urlMatchesRuntimePrefix(runtimeName, lockedVersion, parsed, prefix)) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable WhatwgUrl parseHttpUrlWithoutCredentials(String rawUrl) {
        WhatwgUrl parsed = WhatwgUrl.tryParse(rawUrl);
        return parsed != null && ("http:".equals(parsed.getProtocol()) || "https:".equals(parsed.getProtocol())) &&
               parsed.getUsername().isEmpty() && parsed.getPassword().isEmpty() ? parsed : null;
    }

    private static boolean urlMatchesRuntimePrefix(String runtimeName, String lockedVersion, WhatwgUrl parsed,
                                                   String rawPrefix) {
        WhatwgUrl prefix = parseHttpUrlWithoutCredentials(rawPrefix);
        if (prefix == null || !prefix.getPathname().endsWith("/") ||
            !parsed.getProtocol().equals(prefix.getProtocol()) ||
            !parsed.getHostname().equals(prefix.getHostname()) || !parsed.getPort().equals(prefix.getPort()) ||
            !parsed.getPathname().startsWith(prefix.getPathname())) {
            return false;
        }
        List<String> segments = Arrays.asList(
                parsed.getPathname().substring(prefix.getPathname().length()).split("/", -1));
        if (segments.contains("")) {
            return false;
        }
        if ("node".equals(runtimeName)) {
            List<String> tail = segments.size() == 3 ? segments.subList(1, 3) : segments;
            return tail.size() == 2 && tail.get(0).equals("v" + lockedVersion) &&
                   tail.get(1).startsWith("node-v" + lockedVersion + "-") &&
                   (tail.get(1).endsWith(".tar.gz") || tail.get(1).endsWith(".zip"));
        }
        return segments.size() == 2 && segments.get(1).endsWith(".zip") &&
               segments.get(0).equals(("deno".equals(runtimeName) ? "v" : "bun-v") + lockedVersion) &&
               segments.get(1).startsWith(runtimeName + "-");
    }

    private static boolean hasUnsafeUrlPathSegments(String url) {
        int schemeIdx = url.indexOf("://");
        if (schemeIdx == -1) {
            return true;
        }
        int slashIdx = url.indexOf('/', schemeIdx + 3);
        if (slashIdx == -1) {
            return false;
        }
        String rawPath = url.substring(slashIdx).split("[?#]", 2)[0];
        List<String> segments = Arrays.asList(rawPath.split("/", -1));
        return ENCODED_PATH_ESCAPE_RE.matcher(rawPath).find() || segments.contains(".") || segments.contains("..");
    }

    private @Nullable String variationsExoticResolvedVia(@Nullable Object variants, KeyShape keyShape) {
        if (!(variants instanceof List) || ((List<?>) variants).isEmpty()) {
            return "url";
        }
        for (Object variant : (List<?>) variants) {
            Object inner = variant instanceof Map ? ((Map<?, ?>) variant).get("resolution") : null;
            String exoticVia = isSet(inner) ? resolutionExoticResolvedVia(inner, keyShape) : "url";
            if (exoticVia != null) {
                return exoticVia;
            }
        }
        return null;
    }

    private static @Nullable String tarballOrRegistryExoticResolvedVia(
            @Nullable Object gitHosted, @Nullable Object tarball, KeyShape keyShape) {
        if (isSet(gitHosted) && !Boolean.FALSE.equals(gitHosted) ||
            LockfileUtils.isGitHostedCommitArchive(tarball)) {
            return "git-repository";
        }
        if (!(tarball instanceof String) || ((String) tarball).isEmpty()) {
            return keyShape.isRegistryKey() ? null : classifyNonSemverLocator(keyShape.nonSemverVersion);
        }
        return keyShape.isRegistryKey() && HTTP_URL.matcher((String) tarball).find() ||
               keyShape.isFileKey() && ((String) tarball).startsWith("file:") ? null : "url";
    }

    private static String classifyNonSemverLocator(String raw) {
        return GIT_LOCATOR_RE.matcher(raw).find() || LockfileUtils.isGitHostedCommitArchive(raw) ? "git-repository" :
                "url";
    }
}
