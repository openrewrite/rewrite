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
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.Host;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.PosixPath;
import org.openrewrite.javascript.internal.lock.RootRelativePath;
import org.openrewrite.javascript.internal.lock.WhatwgUrl;
import org.openrewrite.javascript.semver.NodeSemver;

import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/installing.package-requester's {@code resolveAndFetch} (pnpm 11.2.2) over
 * @pnpm/resolving.default-resolver's chain.
 */
final class PackageRequester {

    /**
     * {@code resolvedVia} of a {@code workspace:} path, which is {@code workspace} from 11.28.9 and
     * {@code local-filesystem} before ({@link PnpmRelease#resolvesAWorkspacePathAsAWorkspacePackage}).
     */
    static final String RESOLVED_VIA_WORKSPACE_PATH = "workspace-path";

    /**
     * The workspace root, opening a path that an override anchors there: the absolute path pnpm writes is one the
     * engine, whose directories are relative to that root, does not have.
     */
    static final String WORKSPACE_ANCHOR = "/\0/";

    private static final Set<String> GIT_PROTOCOLS = new LinkedHashSet<>(Arrays.asList("git", "git+http",
            "git+https", "git+rsync", "git+ftp", "git+file", "git+ssh", "ssh"));
    private static final Pattern HTTP_URL = Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);
    private static final Pattern HOSTED_SHORTCUT = Pattern.compile("^(github|gitlab|bitbucket|gist):.+");
    private static final Pattern GITHUB_SHORTHAND = Pattern.compile("^[^@:/\\s.][^@:/\\s]*/[^@:/\\s]+(#.*)?$");
    private static final Pattern GIT_URL_SUFFIX = Pattern.compile("\\.git(?:#|$)");
    private static final Pattern IS_FILENAME = Pattern.compile("\\.(?:tgz|tar.gz|tar)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern TARBALL_FILENAME = Pattern.compile("\\.(?:tgz|tar\\.gz|tar)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BZIP2_TARBALL_FILENAME = Pattern.compile("\\.(?:tar\\.bz2|tbz2|tbz)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DRIVE_LETTER_PREFIX = Pattern.compile("^[a-z]:", Pattern.CASE_INSENSITIVE);
    private static final Pattern IS_FILESPEC = Pattern.compile("^(?:[./]|~/|[a-z]:)", Pattern.CASE_INSENSITIVE);

    private final NpmResolver npmResolver;

    /**
     * The project's files by path from the lock's directory: every manifest given and the package-manager files.
     */
    private final Map<String, String> files;

    private final Host host;
    private final boolean engineStrict;
    private final boolean force;

    /**
     * The {@code nodeVersion} setting as pnpm read it; null for the host's.
     */
    private final @Nullable Object nodeVersion;

    private final @Nullable Map<String, @Nullable Object> supportedArchitectures;
    private final RegistryMetadata fetch;
    private final @Nullable Map<String, @Nullable Object> nodeDownloadMirrors;

    PackageRequester(NpmResolver npmResolver, Map<String, String> files, Host host, boolean engineStrict,
                     boolean force, @Nullable Object nodeVersion,
                     @Nullable Map<String, @Nullable Object> supportedArchitectures, RegistryMetadata fetch,
                     @Nullable Map<String, @Nullable Object> nodeDownloadMirrors) {
        this.npmResolver = npmResolver;
        this.files = files;
        this.host = host;
        this.engineStrict = engineStrict;
        this.force = force;
        this.nodeVersion = nodeVersion;
        this.supportedArchitectures = supportedArchitectures;
        this.fetch = fetch;
        this.nodeDownloadMirrors = nodeDownloadMirrors;
    }

    /**
     * {@code RequestPackageOptions}.
     */
    static final class RequestPackageOptions {
        boolean alwaysTryWorkspacePackages;
        ResolveDependencies.@Nullable InfoFromLockfile currentPkg;
        @Nullable String currentPkgPublishedAt;
        @Nullable String defaultTag;
        @Nullable Instant publishedBy;
        @Nullable Instant fallbackPublishedBy;
        @Nullable Function<String, @Nullable Object> publishedByExclude;
        boolean pickLowestVersion;
        @Nullable String lockfileDir;
        PreferredVersions.@Nullable ByName preferredVersions;
        boolean preferWorkspacePackages;
        @Nullable String projectDir;
        @Nullable String trustPolicy;
        @Nullable Function<String, Object> trustPolicyExclude;
        @Nullable Double trustPolicyIgnoreAfter;
        @Nullable String update;
        @Nullable Map<String, Map<String, Verification.Project>> workspacePackages;
        boolean injectWorkspacePackages;
        boolean calcSpecifier;
        @Nullable String pinnedVersion;

        /**
         * The Node.js version the package's engines are checked against (11.28.0), the store's where null.
         */
        @Nullable String nodeVersion;

        /**
         * {@code deferEnginesCheck} (11.28.1): a manifest whose engines are checked after a patch applies to it.
         */
        @Nullable Predicate<Map<String, @Nullable Object>> deferEnginesCheck;
    }

    /**
     * {@code PackageResponse.body}.
     */
    @Getter
    static final class PackageResponse {
        private final String id;
        private final boolean isLocal;
        private final @Nullable Boolean isInstallable;
        private final @Nullable Map<String, @Nullable Object> manifest;
        private final @Nullable String normalizedBareSpecifier;
        private final Map<String, @Nullable Object> resolution;
        private final @Nullable String resolvedVia;
        private final boolean updated;
        private final @Nullable String publishedAt;
        private final @Nullable String alias;
        private final ResolveDependencies.@Nullable PolicyViolation policyViolation;

        /**
         * Why the package's manifest is unknown: fetching it would read a tarball or repository the engine is not
         * given.
         */
        private @Nullable CannotKnow unknownManifest;

        /**
         * Whether the manifest is what the lock records of a package whose tarball or repository pnpm reads, its peers
         * as the hooks left them.
         */
        boolean manifestOfTheLock;

        /**
         * pnpm 8's read of the fetched tarball for install scripts, which the lock records as requiresBuild
         * ({@link PnpmRelease#writesRequiresBuild}): the registry's manifest of the version stands in for it.
         */
        private @Nullable Supplier<Boolean> hasInstallScripts;

        PackageResponse(NpmResolver.ResolveResult result, boolean isLocal, @Nullable Boolean isInstallable,
                        @Nullable Map<String, @Nullable Object> manifest, boolean updated) {
            this.id = result.id;
            this.isLocal = isLocal;
            this.isInstallable = isInstallable;
            this.manifest = manifest;
            this.normalizedBareSpecifier = result.normalizedBareSpecifier;
            this.resolution = result.resolution;
            this.resolvedVia = result.resolvedVia;
            this.updated = updated;
            this.publishedAt = result.publishedAt;
            this.alias = result.alias;
            this.policyViolation = result.policyViolation;
        }
    }

    PackageResponse requestPackage(ResolveDependencies.WantedDependency wantedDependency,
                                   RequestPackageOptions options) {
        if (!npmResolver.getRelease().atLeast(11, 0, 0) &&
            Pnpm10Profile.unsupportedSpecifier(wantedDependency.getBareSpecifier())) {
            throw new CannotKnow(Pnpm10Profile.reason(npmResolver.getRelease(),
                    "dependency protocol " + wantedDependency.getBareSpecifier()));
        }
        ResolveDependencies.InfoFromLockfile currentPkg = options.currentPkg;
        Map<String, @Nullable Object> resolution = currentPkg == null ? null : currentPkg.getResolution();
        String pkgId = currentPkg == null ? null : currentPkg.getPkgId();
        PreferredVersions.ByName preferredVersions = options.preferredVersions;
        if (resolution != null && options.update == null && currentPkg.getName() != null &&
            npmResolver.getRelease().prefersTheCurrentPackageVersion() &&
            currentPkg.getVersion() != null) {
            Map<String, Map<String, PreferredVersions.Selector>> own = preferredVersions == null ?
                    new LinkedHashMap<>() : preferredVersions.spreadOwn();
            Map<String, PreferredVersions.Selector> selectors = new LinkedHashMap<>();
            selectors.put(currentPkg.getVersion(), PreferredVersions.Selector.of("version"));
            own.put(currentPkg.getName(), selectors);
            preferredVersions = PreferredVersions.ByName.of(own);
        }
        if (resolution != null && options.update == null && pkgId != null && !pkgId.startsWith("file:") &&
            !wantedDependency.isOptional() && !npmResolver.getRelease().resolvesALockedPackageFromTheRegistry()) {
            return lockedPackage(wantedDependency, currentPkg);
        }
        boolean withCurrent = pkgId != null && resolution != null;
        NpmResolver.ResolveResult resolveResult = resolve(wantedDependency, options, preferredVersions,
                withCurrent ? currentPkg : null);

        Map<String, @Nullable Object> manifest = resolveResult.manifest;
        Object previousIntegrity = resolution == null ? null : resolution.get("integrity");
        Object newIntegrity = resolveResult.resolution.get("integrity");
        boolean integrityChanged = previousIntegrity != null && newIntegrity != null &&
                                   !previousIntegrity.equals(newIntegrity);
        boolean updated = !resolveResult.id.equals(pkgId) || resolution == null || integrityChanged;
        // 11.5.0 (pnpm/pnpm#12001): a resolution without an integrity takes the locked one
        if (!updated && previousIntegrity instanceof String && !Js.truthy(resolveResult.resolution.get("type")) &&
            !Js.truthy(resolveResult.resolution.get("integrity")) &&
            npmResolver.getRelease().keepsALockedIntegrityTheResolverDoesNotGive()) {
            resolveResult.resolution.put("integrity", previousIntegrity);
        }
        String id = resolveResult.id;
        // from 11.9.0 a remote tarball without an integrity is downloaded to fill it, under --lockfile-only too
        // (resolutionNeedsFetch, PnpmRelease#fetchesATarballToFillAMissingIntegrity); no input holds the tarball.
        // classifyResolution tells a git-hosted tarball by its URL alone, a commit's archive
        // (PnpmRelease#recognizesOnlyCommitArchivesAsGitHosted)
        Object tarball = resolveResult.resolution.get("tarball");
        Object integrity = resolveResult.resolution.get("integrity");
        if (!Js.truthy(resolveResult.resolution.get("type")) && tarball instanceof String &&
            HTTP_URL.matcher((String) tarball).find() && !LockfileUtils.isGitHostedCommitArchive(tarball) &&
            !(integrity instanceof String && !((String) integrity).isEmpty()) &&
            npmResolver.getRelease().fetchesATarballToFillAMissingIntegrity()) {
            throw new CannotKnow("the integrity of " + tarball + ", which pnpm downloads to write it");
        }

        if ("directory".equals(resolveResult.resolution.get("type")) && !id.startsWith("file:")) {
            if (manifest == null) {
                throw new JsError(JsError.ERROR, "Couldn't read package.json of local dependency " +
                                  (Js.truthy(wantedDependency.getAlias()) ? wantedDependency.getAlias() + "@" : "") +
                                  wantedDependency.getBareSpecifier());
            }
            return new PackageResponse(resolveResult, true, null, manifest, updated);
        }
        CannotKnow unknown = null;
        if (manifest == null) {
            // from 11.0.7 the git-hosted tarball pnpm fetches for the manifest gives a resolution without an integrity
            // the one it was fetched with, under --lockfile-only too, a store that holds the tarball none
            // (gitHostedTarballFetcher, PnpmRelease#pinsTheIntegrityOfAFetchedGitHostedTarball); no input holds either
            if (!Js.truthy(resolveResult.resolution.get("type")) && tarball instanceof String &&
                !((String) tarball).isEmpty() && !((String) tarball).startsWith("file:") &&
                (Boolean.TRUE.equals(resolveResult.resolution.get("gitHosted")) ||
                 isGitHostedPkgUrl((String) tarball)) &&
                !Js.truthy(integrity) && npmResolver.getRelease().pinsTheIntegrityOfAFetchedGitHostedTarball()) {
                throw new CannotKnow("the integrity of the git-hosted tarball " + tarball + ", which pnpm fetches " +
                                     "for its manifest and writes");
            }
            try {
                manifest = manifestFromFetch(wantedDependency, resolveResult, currentPkg);
            } catch (CannotKnow e) {
                unknown = e;
            }
        }
        if (manifest != null && npmResolver.getRelease().linksAFileDependencyInsideItsPackage()) {
            refuseAFileDependencyInsideThePackage(id, manifest);
        }
        Boolean isInstallable = manifest == null ? null : packageIsInstallable(id,
                manifestForEngineCheck(manifest, options), wantedDependency.isOptional(),
                options.nodeVersion != null ? options.nodeVersion : nodeVersion);
        PackageResponse response = new PackageResponse(resolveResult, false, isInstallable, manifest, updated);
        response.unknownManifest = unknown;
        response.manifestOfTheLock = resolveResult.manifest == null &&
                                     !"directory".equals(resolveResult.resolution.get("type"));
        if (npmResolver.getRelease().writesRequiresBuild()) {
            response.hasInstallScripts = hasInstallScripts(wantedDependency, resolveResult);
        }
        return response;
    }

    // resolveAndFetch of pnpm 8 for a locked package it does not update, which it does not resolve: the locked id
    // and resolution, the manifest of the tarball it fetches, which the registry's manifest of the version stands in
    // for, and no installability, which only a resolved manifest is checked for
    // (PnpmRelease#resolvesALockedPackageFromTheRegistry)
    private PackageResponse lockedPackage(ResolveDependencies.WantedDependency wantedDependency,
                                          ResolveDependencies.InfoFromLockfile currentPkg) {
        if (currentPkg.getName() == null || currentPkg.getVersion() == null) {
            throw new CannotKnow("the tarball of " + currentPkg.getPkgId() + ", whose name and version the lock " +
                                 "does not tell");
        }
        String registryUrl = npmResolver.registryOf(wantedDependency);
        String name = currentPkg.getName();
        String version = currentPkg.getVersion();
        Map<String, @Nullable Object> versionManifest = npmResolver.versionManifest(registryUrl, name, version);
        NpmResolver.ResolveResult locked = new NpmResolver.ResolveResult();
        locked.id = currentPkg.getPkgId();
        locked.resolution = new LinkedHashMap<>(currentPkg.getResolution());
        locked.resolvedVia = null;
        PackageResponse response = new PackageResponse(locked, false, null,
                normalizeBundledManifest(versionManifest), false);
        if (npmResolver.getRelease().writesRequiresBuild()) {
            response.hasInstallScripts = () -> npmResolver.hasInstallScripts(registryUrl, name, version,
                    versionManifest);
        }
        return response;
    }

    private static final List<String> BUNDLED_MANIFEST_FIELDS = Arrays.asList("bin", "bundledDependencies",
            "bundleDependencies", "dependencies", "directories", "engines", "name", "optionalDependencies", "os",
            "peerDependencies", "peerDependenciesMeta", "scripts", "version");

    // package-requester's normalizeBundledManifest (pnpm 8.15.9): the fields pnpm reads of a tarball's package.json
    private Map<String, @Nullable Object> normalizeBundledManifest(Map<String, @Nullable Object> manifest) {
        Map<String, @Nullable Object> picked = new LinkedHashMap<>();
        for (String field : BUNDLED_MANIFEST_FIELDS) {
            if (manifest.containsKey(field)) {
                picked.put(field, manifest.get(field));
            }
        }
        Object version = manifest.get("version");
        String raw = version == null || version == Js.UNDEFINED ? "0.0.0" : Js.string(version);
        String clean = npmResolver.getRelease().underSemver(semver -> NodeSemver.clean(raw,
                NodeSemver.Options.LOOSE.release(semver)));
        picked.put("version", clean != null ? clean : version);
        return picked;
    }

    // what the fetched tarball tells pnpm 8 of its install scripts, a registry package's manifest standing in for it
    private @Nullable Supplier<Boolean> hasInstallScripts(ResolveDependencies.WantedDependency wantedDependency,
                                                          NpmResolver.ResolveResult resolveResult) {
        Map<String, @Nullable Object> manifest = resolveResult.manifest;
        if (!"npm-registry".equals(resolveResult.resolvedVia) || manifest == null) {
            return () -> {
                throw new CannotKnow("whether the tarball of " + resolveResult.id + " has install scripts, which " +
                                     "pnpm records as requiresBuild");
            };
        }
        String registryUrl = npmResolver.registryOf(wantedDependency);
        String name = Js.string(manifest.get("name"));
        String version = Js.string(manifest.get("version"));
        return () -> npmResolver.hasInstallScripts(registryUrl, name, version, manifest);
    }

    // what fetching the package would read: the directory's package.json, else the lock's own record of a package
    // whose tarball it carries, which pnpm does not fetch (nor take the integrity of, but from 11.5.0 on, above),
    // else nothing the engine is given
    private Map<String, @Nullable Object> manifestFromFetch(ResolveDependencies.WantedDependency wantedDependency,
                                                            NpmResolver.ResolveResult resolveResult,
                                                            ResolveDependencies.@Nullable InfoFromLockfile currentPkg) {
        Map<String, @Nullable Object> resolution = resolveResult.resolution;
        if ("directory".equals(resolution.get("type"))) {
            String dir = RootRelativePath.normalize(Js.string(resolution.get("directory")));
            Map<String, @Nullable Object> manifest = readManifest(dir);
            if (manifest == null) {
                throw new CannotKnow("the package.json of " + (dir.isEmpty() ? "." : dir) + " (" +
                                     wantedDependency.getBareSpecifier() + ")");
            }
            return manifest;
        }
        PackageSnapshot snapshot = currentPkg == null ? null : currentPkg.getDependencyLockfile();
        if (snapshot != null && resolveResult.id.equals(currentPkg.getPkgId())) {
            if (snapshot.getDependencies() != null && !snapshot.getDependencies().isEmpty() ||
                snapshot.getOptionalDependencies() != null && !snapshot.getOptionalDependencies().isEmpty()) {
                throw new CannotKnow("the manifest of " + resolveResult.id + " (pnpm reads its dependencies from " +
                                     "the package's tarball)");
            }
            Map<String, @Nullable Object> manifest = new LinkedHashMap<>();
            manifest.put("name", currentPkg.getName());
            manifest.put("version", currentPkg.getVersion());
            putIfPresent(manifest, "engines", snapshot.getEngines());
            putIfPresent(manifest, "cpu", snapshot.getCpu());
            putIfPresent(manifest, "os", snapshot.getOs());
            // Older pnpm's normalizeBundledManifest omits libc. A locked optional package is re-resolved
            // against abbreviated metadata before 10.28.2, so its old libc is not carried into the new snapshot.
            if (npmResolver.getRelease().fetchesFullMetadataForOptionalDependencies()) {
                putIfPresent(manifest, "libc", snapshot.getLibc());
            }
            putIfPresent(manifest, "deprecated", snapshot.getDeprecated());
            putIfPresent(manifest, "bundledDependencies", snapshot.getBundledDependencies());
            putIfPresent(manifest, "peerDependencies", snapshot.getPeerDependencies());
            putIfPresent(manifest, "peerDependenciesMeta", snapshot.getPeerDependenciesMeta());
            return manifest;
        }
        if ("git-repository".equals(resolveResult.resolvedVia)) {
            throw new CannotKnow("git commit and manifest of " + wantedDependency.getBareSpecifier());
        }
        throw new CannotKnow("tarball " + Js.string(resolution.get("tarball")) + " (its integrity needs the tarball)");
    }

    private static void putIfPresent(Map<String, @Nullable Object> manifest, String key, @Nullable Object value) {
        if (value != null && value != Js.UNDEFINED) {
            manifest.put(key, value);
        }
    }

    // pick-fetcher's isGitHostedPkgUrl, which picks the git-hosted tarball fetcher for a resolution without the
    // gitHosted flag
    private static boolean isGitHostedPkgUrl(String url) {
        return (url.startsWith("https://codeload.github.com/") || url.startsWith("https://bitbucket.org/") ||
                url.startsWith("https://gitlab.com/")) && url.contains("tar.gz");
    }

    private NpmResolver.ResolveResult resolve(ResolveDependencies.WantedDependency wantedDependency,
                                              RequestPackageOptions options,
                                              PreferredVersions.@Nullable ByName preferredVersions,
                                              ResolveDependencies.@Nullable InfoFromLockfile currentPkg) {
        NpmResolver.ResolveResult result = npmResolver.resolveNpm(wantedDependency, options, preferredVersions);
        if (result != null) {
            return result;
        }
        result = npmResolver.resolveJsr(wantedDependency, options, preferredVersions);
        if (result != null) {
            return result;
        }
        String bareSpecifier = wantedDependency.getBareSpecifier();
        PnpmRelease release = npmResolver.getRelease();
        if (bareSpecifier != null && !bareSpecifier.isEmpty()) {
            result = resolveFromGit(bareSpecifier, options, currentPkg);
            if (result == null) {
                result = resolveFromTarball(bareSpecifier);
            }
            if (result == null) {
                result = resolveFromLocalScheme(wantedDependency, options, currentPkg);
            }
            // before 11.1.1 the local resolver claims its path shapes here, ahead of the runtimes and named registries
            if (result == null && !release.resolvesNamedRegistrySpecsBeforeLocalPaths()) {
                result = resolveFromLocalPath(wantedDependency, options, currentPkg);
            }
            if (result != null) {
                return result;
            }
        }
        result = NodeRuntimeResolver.resolveNodeRuntime(fetch, wantedDependency, currentPkg, options.update,
                nodeDownloadMirrors, host.getOs(), release);
        if (result != null) {
            return result;
        }
        result = DenoRuntimeResolver.resolveDenoRuntime(fetch, npmResolver, wantedDependency, currentPkg,
                options.update, host.getOs());
        if (result != null) {
            return result;
        }
        result = BunRuntimeResolver.resolveBunRuntime(fetch, npmResolver, wantedDependency, currentPkg,
                options.update, host.getOs());
        if (result != null) {
            return result;
        }
        // named registries from 11.1.0
        if (release.readsNamedRegistries()) {
            result = npmResolver.resolveFromNamedRegistry(wantedDependency, options, preferredVersions);
            if (result != null) {
                return result;
            }
        }
        if (bareSpecifier != null && !bareSpecifier.isEmpty() && release.resolvesNamedRegistrySpecsBeforeLocalPaths()) {
            result = resolveFromLocalPath(wantedDependency, options, currentPkg);
            if (result != null) {
                return result;
            }
        }
        String specifier = (Js.truthy(wantedDependency.getAlias()) ? wantedDependency.getAlias() + "@" : "") +
                           (bareSpecifier == null ? "" : bareSpecifier);
        throw new PnpmError("SPEC_NOT_SUPPORTED_BY_ANY_RESOLVER", (specifier.isEmpty() ? "" : "\"" + specifier + "\"") +
                                                                  " isn't supported by any available resolver.");
    }

    // the git resolver: a locked package is carried as the lock records it; a new one needs the repository
    private static NpmResolver.@Nullable ResolveResult resolveFromGit(
            String bareSpecifier, RequestPackageOptions options,
            ResolveDependencies.@Nullable InfoFromLockfile currentPkg) {
        if (!isGitSpec(bareSpecifier)) {
            return null;
        }
        if (currentPkg != null && options.update == null && currentPkg.getResolution() != null) {
            Map<String, @Nullable Object> current = currentPkg.getResolution();
            if ("git".equals(current.get("type")) || Js.truthy(current.get("tarball"))) {
                NpmResolver.ResolveResult result = new NpmResolver.ResolveResult();
                result.id = currentPkg.getPkgId();
                result.resolution = current;
                result.resolvedVia = "git-repository";
                return result;
            }
        }
        throw new CannotKnow("git commit and manifest of " + bareSpecifier);
    }

    private static boolean isGitSpec(String bareSpecifier) {
        if (HOSTED_SHORTCUT.matcher(bareSpecifier).matches() || GITHUB_SHORTHAND.matcher(bareSpecifier).matches()) {
            return true;
        }
        int colon = bareSpecifier.indexOf(':');
        if (colon == -1) {
            return false;
        }
        String protocol = bareSpecifier.substring(0, colon);
        if (GIT_PROTOCOLS.contains(protocol.toLowerCase())) {
            return true;
        }
        if (("http".equals(protocol) || "https".equals(protocol)) &&
            GIT_URL_SUFFIX.matcher(bareSpecifier).find()) {
            return true;
        }
        WhatwgUrl url = WhatwgUrl.tryParse(bareSpecifier);
        return url != null && ("https:".equals(url.getProtocol()) || "http:".equals(url.getProtocol())) &&
               Arrays.asList("github.com", "gitlab.com", "bitbucket.org", "gist.github.com").contains(url.getHost()) &&
               !IS_FILENAME.matcher(url.getPathname()).find();
    }

    // the tarball resolver: the URL is the id; its integrity is known only from a lock that carries it
    private static NpmResolver.@Nullable ResolveResult resolveFromTarball(String bareSpecifier) {
        if (!bareSpecifier.startsWith("http:") && !bareSpecifier.startsWith("https:")) {
            return null;
        }
        WhatwgUrl url = WhatwgUrl.tryParse(bareSpecifier);
        if (url == null) {
            throw new JsError(JsError.TYPE_ERROR, "Invalid URL");
        }
        NpmResolver.ResolveResult result = new NpmResolver.ResolveResult();
        result.id = url.toString();
        result.normalizedBareSpecifier = url.toString();
        result.resolution.put("tarball", url.toString());
        result.resolvedVia = "url";
        return result;
    }

    private NpmResolver.@Nullable ResolveResult resolveFromLocalScheme(
            ResolveDependencies.WantedDependency wd, RequestPackageOptions options,
            ResolveDependencies.@Nullable InfoFromLockfile currentPkg) {
        String bareSpecifier = wd.getBareSpecifier();
        String type;
        if (bareSpecifier.startsWith("link:") || bareSpecifier.startsWith("workspace:")) {
            type = "directory";
        } else if (bareSpecifier.startsWith("file:")) {
            type = isTarballFilename(bareSpecifier) ? "file" : "directory";
        } else if (bareSpecifier.startsWith("path:")) {
            // before 11.1.1 a path: specifier of a path's shape (a /, a tarball name) is taken as a local path
            // first (PnpmRelease#resolvesNamedRegistrySpecsBeforeLocalPaths)
            if (!npmResolver.getRelease().resolvesNamedRegistrySpecsBeforeLocalPaths()) {
                NpmResolver.ResolveResult asPath = resolveFromLocalPath(wd, options, currentPkg);
                if (asPath != null) {
                    return asPath;
                }
            }
            throw new PnpmError("PATH_IS_UNSUPPORTED_PROTOCOL", "Local dependencies via `path:` protocol are not " +
                                                                "supported. Use the `link:` protocol for folder " +
                                                                "dependencies and `file:` for local tarballs");
        } else {
            return null;
        }
        return resolveLocal(wd, options, currentPkg, type, false);
    }

    private NpmResolver.@Nullable ResolveResult resolveFromLocalPath(
            ResolveDependencies.WantedDependency wd, RequestPackageOptions options,
            ResolveDependencies.@Nullable InfoFromLockfile currentPkg) {
        String bareSpecifier = wd.getBareSpecifier();
        boolean pathShaped = bareSpecifier.contains("/") || isFilespec(bareSpecifier);
        boolean admitted = pathShaped || bareSpecifier.endsWith(".tgz") || bareSpecifier.endsWith(".tar.gz") ||
                           bareSpecifier.endsWith(".tar");
        boolean admittedAsTarball = pathShaped || isTarballFilename(bareSpecifier, true,
                npmResolver.getRelease());
        if (admitted == admittedAsTarball || !npmResolver.getRelease().readsATarballSuffixLiterallyInAnyCase() ?
                admitted : admittedAsTarball) {
            return resolveLocal(wd, options, currentPkg, isTarballFilename(bareSpecifier) ? "file" : "directory",
                    true);
        }
        return null;
    }

    // throwIfUnsupportedProtocol (11.28.5): a scheme of two or more characters, a letter then letters, digits, +, -
    // and .
    private static void throwIfUnsupportedProtocol(String specifier) {
        int protocolEnd = specifier.indexOf(':');
        if (protocolEnd < 2) {
            return;
        }
        String scheme = specifier.substring(0, protocolEnd);
        if (!isAsciiLetter(scheme.charAt(0))) {
            return;
        }
        for (int i = 0; i < scheme.length(); i++) {
            char c = scheme.charAt(i);
            if (!isAsciiLetter(c) && !(c >= '0' && c <= '9') && c != '+' && c != '-' && c != '.') {
                return;
            }
        }
        throw new PnpmError("UNSUPPORTED_PROTOCOL", "Unsupported protocol \"" + scheme + ":\" in the dependency " +
                                                    "specifier \"" + specifier + "\"", "If a published package " +
                                                    "declares this dependency, replace its specifier with the " +
                                                    "\"overrides\" setting.");
    }

    private static boolean isAsciiLetter(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
    }

    private boolean isTarballFilename(String bareSpecifier) {
        return isTarballFilename(bareSpecifier, false, npmResolver.getRelease());
    }

    /**
     * local-resolver's tarball name: from 11.27.1 {@code .tar.gz} read literally
     * ({@link PnpmRelease#readsATarballSuffixLiterallyInAnyCase}), from 11.28.0 a bzip2 one too
     * ({@link PnpmRelease#readsABzip2TarballAsALocalTarball}), each asked where its readings differ; {@code literal}
     * where the release before 11.27.1 read it literally too.
     */
    static boolean isTarballFilename(String bareSpecifier, boolean literal, PnpmRelease release) {
        boolean wildcard = IS_FILENAME.matcher(bareSpecifier).find();
        boolean literally = TARBALL_FILENAME.matcher(bareSpecifier).find();
        boolean before1128 = literal || wildcard == literally || !release.readsATarballSuffixLiterallyInAnyCase() ?
                literal ? literally : wildcard : literally;
        boolean from1128 = literally || BZIP2_TARBALL_FILENAME.matcher(bareSpecifier).find();
        return before1128 == from1128 || !release.readsABzip2TarballAsALocalTarball() ? before1128 : from1128;
    }

    /**
     * local-resolver's {@code isFilespec}.
     */
    static boolean isFilespec(String bareSpecifier) {
        return IS_FILESPEC.matcher(bareSpecifier).find();
    }

    /**
     * local-resolver's {@code normalizeBareSpec}: the path of a local specifier, without its protocol.
     */
    static String normalizeBareSpec(String bareSpecifier) {
        return bareSpecifier.replace('\\', '/')
                .replaceFirst("^(?i:file|link|workspace):/*([A-Za-z]:)", "$1")
                .replaceFirst("^(?:file|link|workspace):(?:/*([~./]))?", "$1");
    }

    /**
     * local-resolver's {@code isLocalFilesystemSpecifier} (11.28.12): whether a specifier's shape can only mean a local
     * file or directory.
     */
    static boolean isLocalFilesystemSpecifier(String bareSpecifier, PnpmRelease release) {
        if (bareSpecifier.startsWith("link:") || bareSpecifier.startsWith("file:") ||
            isFilespec(bareSpecifier)) {
            return true;
        }
        return !bareSpecifier.contains(":") && !bareSpecifier.contains("#") &&
               isTarballFilename(bareSpecifier, true, release);
    }

    /**
     * local-resolver's {@code barePathIsUnambiguous}: whether a specifier without a protocol can only be a path.
     */
    static boolean barePathIsUnambiguous(String bareSpecifier) {
        return !isDriveLetterPrefix(bareSpecifier) && isFilespec(bareSpecifier);
    }

    /**
     * local-resolver's {@code isDriveLetterPrefix}: a drive's letter, or a named registry's of one letter.
     */
    static boolean isDriveLetterPrefix(String bareSpecifier) {
        return DRIVE_LETTER_PREFIX.matcher(bareSpecifier).find();
    }

    // local-resolver fromLocal and resolveSpec, the project's directories relative to the lock's
    private NpmResolver.ResolveResult resolveLocal(ResolveDependencies.WantedDependency wd,
                                                   RequestPackageOptions options,
                                                   ResolveDependencies.@Nullable InfoFromLockfile currentPkg,
                                                   String type, boolean pathShaped) {
        String bareSpecifier = wd.getBareSpecifier();
        String spec = normalizeBareSpec(bareSpecifier);
        String protocol;
        if (bareSpecifier.startsWith("file:")) {
            protocol = "file:";
        } else if (bareSpecifier.startsWith("link:")) {
            protocol = "link:";
        } else {
            // from 11.28.1 a workspace: path is injected under injectWorkspacePackages
            // (PnpmRelease#injectsAWorkspacePathUnderInjectWorkspacePackages)
            boolean isInjected = Boolean.TRUE.equals(wd.getInjected()) ||
                                 bareSpecifier.startsWith("workspace:") && options.injectWorkspacePackages &&
                                 npmResolver.getRelease().injectsAWorkspacePathUnderInjectWorkspacePackages();
            protocol = "directory".equals(type) && !isInjected ? "link:" : "file:";
        }
        boolean anchored = spec.startsWith(WORKSPACE_ANCHOR);
        if (!anchored && (spec.startsWith("~/") || spec.startsWith("/") || spec.matches("^[A-Za-z]:.*"))) {
            throw new CannotKnow("the directory " + bareSpecifier + " names (a path outside the project)");
        }
        String projectDir = options.projectDir == null ? "" : options.projectDir;
        String lockfileDir = options.lockfileDir == null ? "" : options.lockfileDir;
        String fetchSpec = anchored ? RootRelativePath.normalize(spec.substring(WORKSPACE_ANCHOR.length())) :
                RootRelativePath.join(projectDir, spec);
        String normalizedBareSpecifier = protocol + RootRelativePath.relative(projectDir, fetchSpec);
        boolean injected = "file:".equals(protocol);
        String dependencyPath = injected ? RootRelativePath.relative(lockfileDir, fetchSpec) : fetchSpec;
        String id = !injected && ("directory".equals(type) || projectDir.equals(lockfileDir)) ?
                protocol + RootRelativePath.relative(projectDir, fetchSpec) :
                protocol + RootRelativePath.relative(lockfileDir, fetchSpec);
        NpmResolver.ResolveResult result = new NpmResolver.ResolveResult();
        result.resolvedVia = bareSpecifier.startsWith("workspace:") ? RESOLVED_VIA_WORKSPACE_PATH :
                "local-filesystem";
        if ("file".equals(type)) {
            if (readManifest(fetchSpec) != null) {
                throw new JsError(JsError.ERROR, npmResolver.getRelease().expectsALocalTarballToBeAFile() ?
                        "expected a file" : "EISDIR: illegal operation on a directory, read");
            }
            throw new CannotKnow("tarball " + id + " (pnpm re-hashes it on every install)");
        }
        if (currentPkg != null && currentPkg.getResolution() != null && options.update == null) {
            result.id = currentPkg.getPkgId();
            result.resolution = currentPkg.getResolution();
            return result;
        }
        Map<String, @Nullable Object> manifest = readManifest(fetchSpec);
        if (manifest == null) {
            // from 11.28.5 a path-shaped specifier opening with a scheme names a protocol no resolver supports
            // (PnpmRelease#rejectsAnUnsupportedProtocolOfAMissingDirectory)
            if (pathShaped && npmResolver.getRelease().rejectsAnUnsupportedProtocolOfAMissingDirectory()) {
                throwIfUnsupportedProtocol(bareSpecifier);
            }
            throw new CannotKnow("the package.json of " + (fetchSpec.isEmpty() ? "." : fetchSpec) + " (" +
                                 bareSpecifier.replace(WORKSPACE_ANCHOR, "") + ")");
        }
        result.id = id;
        result.manifest = manifest;
        result.normalizedBareSpecifier = normalizedBareSpecifier;
        result.resolution.put("directory", dependencyPath);
        result.resolution.put("type", "directory");
        return result;
    }

    /**
     * The package.json of a local directory the inputs hold, null where they hold none; {@code isFile} where they
     * hold a file at the path itself, a tarball, which has no package.json to read.
     */
    @Nullable
    Map<String, @Nullable Object> readLocalManifest(String dir) {
        return readManifest(dir);
    }

    boolean isFile(String path) {
        return files.containsKey(path);
    }

    private @Nullable Map<String, @Nullable Object> readManifest(String dir) {
        String path = dir.isEmpty() ? "package.json" : dir + "/package.json";
        String text = files.get(path);
        return text == null ? null : Manifests.normalizedForTheWriter(Manifests.readProjectManifest(text, path,
                npmResolver.getRelease()), npmResolver.getRelease());
    }

    // linkFileDepsInsidePackage (11.28.1): a package's relative file: dependency inside it, a link:<root>/... edge
    // the port does not make
    @SuppressWarnings("unchecked")
    private static void refuseAFileDependencyInsideThePackage(String id, Map<String, @Nullable Object> manifest) {
        for (String depsField : new String[]{"dependencies", "optionalDependencies"}) {
            Object deps = manifest.get(depsField);
            if (!(deps instanceof Map)) {
                continue;
            }
            for (String alias : Js.keys((Map<String, @Nullable Object>) deps)) {
                Object bareSpecifier = ((Map<String, @Nullable Object>) deps).get(alias);
                if (bareSpecifier instanceof String && fileSpecToPackageRootLink((String) bareSpecifier) != null) {
                    throw new CannotKnow("the link:<root>/ edge pnpm records for " + alias + "@" + bareSpecifier +
                                         " of " + id + ", a directory inside that package");
                }
            }
        }
    }

    // fileSpecToPackageRootLink (11.28.1): link:<root>/<path> for a relative file: path inside the package
    static @Nullable String fileSpecToPackageRootLink(String bareSpecifier) {
        if (!bareSpecifier.startsWith("file:")) {
            return null;
        }
        String target = bareSpecifier.substring("file:".length()).replace('\\', '/');
        if (target.isEmpty() || target.startsWith("/") || target.startsWith("~") ||
            target.matches("(?i)^[a-z]:.*") || TARBALL_FILENAME.matcher(target).find() ||
            BZIP2_TARBALL_FILENAME.matcher(target).find()) {
            return null;
        }
        String normalized = PosixPath.normalize(target).replaceFirst("/$", "");
        if (".".equals(normalized) || "..".equals(normalized) || normalized.startsWith("../")) {
            return null;
        }
        String link = "link:<root>/" + normalized;
        return DepPath.packageRootLinkTarget(link) == null ? null : link;
    }

    // manifestForEngineCheck (11.28.1): under engineStrict, a manifest without engines where the check is deferred
    private Map<String, @Nullable Object> manifestForEngineCheck(Map<String, @Nullable Object> manifest,
                                                              RequestPackageOptions options) {
        if (!engineStrict || options.deferEnginesCheck == null || !options.deferEnginesCheck.test(manifest)) {
            return manifest;
        }
        Map<String, @Nullable Object> withoutEngines = new LinkedHashMap<>(manifest);
        withoutEngines.put("engines", Js.UNDEFINED);
        return withoutEngines;
    }

    private @Nullable Boolean packageIsInstallable(String pkgId, Map<String, @Nullable Object> manifest,
                                                   boolean optional, @Nullable Object nodeVersion) {
        return force ? Boolean.TRUE : PackageIsInstallable.packageIsInstallable(pkgId, manifest, engineStrict,
                nodeVersion, optional, supportedArchitectures, host, npmResolver.getRelease());
    }
}
