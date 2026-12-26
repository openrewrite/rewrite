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
import org.openrewrite.javascript.internal.lock.WhatwgUrl;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static java.util.Objects.requireNonNull;

/**
 * Port of @pnpm/lockfile.utils src/toLockfileResolution.ts and pkgSnapshotToResolution.ts (pnpm 11.2.2) with
 * get-npm-tarball-url 2.1.0; before 11.0.8 toLockfileResolution keeps no tarball URL under
 * {@code lockfileIncludeTarballUrl: false} ({@link PnpmRelease#keepsATarballUrlTheRegistryCannotGive}), and before
 * 11.0.7 no resolution is marked git-hosted ({@link PnpmRelease#marksGitHostedTarballs}).
 */
final class LockfileUtils {

    private LockfileUtils() {
    }

    /**
     * {@link #toLockfileResolution(String, String, Map, String, Boolean, PnpmRelease)} as 11.2.2 runs it.
     */
    static Map<String, @Nullable Object> toLockfileResolution(String name, String version,
                                                              Map<String, @Nullable Object> resolution,
                                                              String registry, boolean lockfileIncludeTarballUrl) {
        return toLockfileResolution(name, version, resolution, registry, lockfileIncludeTarballUrl,
                PnpmRelease.PORTED);
    }

    /**
     * The resolution a lock records: the integrity alone where the tarball URL follows from the registry.
     * {@code lockfileIncludeTarballUrl} is null where the caller passes none (the env installer's), which the
     * releases before 11.0.8 tell from {@code false}.
     */
    static Map<String, @Nullable Object> toLockfileResolution(String name, String version,
                                                              Map<String, @Nullable Object> resolution,
                                                              String registry,
                                                              @Nullable Boolean lockfileIncludeTarballUrl,
                                                              PnpmRelease release) {
        refuseARevision(name + "@" + version, resolution, release);
        Object integrity = resolution.get("integrity");
        boolean typed = resolution.containsKey("type") && resolution.get("type") != Js.UNDEFINED;
        if (!typed && !Js.truthy(integrity) && !release.dropsTheRegistryFromResolutions()) {
            Map<String, @Nullable Object> withRegistry = new LinkedHashMap<>();
            withRegistry.put("integrity", integrity == null ? Js.UNDEFINED : integrity);
            withRegistry.put("registry", registry);
            withRegistry.putAll(resolution);
            return withRegistry;
        }
        if (typed || !Js.truthy(integrity)) {
            // from 11.22.0 a git resolution's integrity is left out (PnpmRelease#dropsTheIntegrityOfAGitResolution)
            if ("git".equals(resolution.get("type")) && resolution.containsKey("integrity") &&
                release.dropsTheIntegrityOfAGitResolution()) {
                Map<String, @Nullable Object> withoutIntegrity = new LinkedHashMap<>(resolution);
                withoutIntegrity.remove("integrity");
                return withoutIntegrity;
            }
            return resolution;
        }
        Map<String, @Nullable Object> lockfileResolution = toLockfileResolution(name, version, resolution, integrity,
                registry, lockfileIncludeTarballUrl, release);
        // from 11.7.0 a resolution that keeps its tarball keeps its path too (a git repository's subdirectory)
        // (PnpmRelease#keepsATarballResolutionsPath)
        Object path = resolution.get("path");
        if (path != null && path != Js.UNDEFINED && lockfileResolution.containsKey("tarball") &&
            release.keepsATarballResolutionsPath()) {
            Map<String, @Nullable Object> withPath = new LinkedHashMap<>(lockfileResolution);
            withPath.put("path", path);
            return withPath;
        }
        return lockfileResolution;
    }

    private static Map<String, @Nullable Object> toLockfileResolution(String name, String version,
                                                                      Map<String, @Nullable Object> resolution,
                                                                      Object integrity, String registry,
                                                                      @Nullable Boolean lockfileIncludeTarballUrl,
                                                                      PnpmRelease release) {
        Object tarball = resolution.get("tarball");
        // the release is asked where its resolution differs from those of the releases around it
        Outcome comparing = Outcome.of(() -> comparingATarballUrl(name, version, integrity, tarball, registry,
                lockfileIncludeTarballUrl));
        Outcome current = Outcome.of(() -> keepingATarballUrl(name, version, resolution, integrity, tarball,
                release, registry, lockfileIncludeTarballUrl));
        Outcome markingGitHosted = Outcome.of(() -> keepingNoTarballUrl(name, version, resolution, integrity,
                tarball, release, registry, lockfileIncludeTarballUrl, true));
        Outcome first = Outcome.of(() -> keepingNoTarballUrl(name, version, resolution, integrity, tarball, release,
                registry, lockfileIncludeTarballUrl, false));
        if (!comparing.same(first) && !release.keepsALocalOrGitHostedTarballUrl()) {
            return comparing.get();
        }
        if (first.same(markingGitHosted) && markingGitHosted.same(current)) {
            return current.get();
        }
        if (markingGitHosted.same(current)) {
            return (release.marksGitHostedTarballs() ? current : first).get();
        }
        if (release.keepsATarballUrlTheRegistryCannotGive()) {
            return current.get();
        }
        return (first.same(markingGitHosted) || release.marksGitHostedTarballs() ? markingGitHosted : first).get();
    }

    // toLockfileResolution of 11.0.8 on, the tarball URL the registry cannot give kept (pnpm/pnpm#11276)
    private static Map<String, @Nullable Object> keepingATarballUrl(String name, String version,
                                                                    Map<String, @Nullable Object> resolution,
                                                                    Object integrity, @Nullable Object tarball,
                                                                    PnpmRelease release,
                                                                    String registry,
                                                                    @Nullable Boolean lockfileIncludeTarballUrl) {
        if (tarball == null || tarball == Js.UNDEFINED) {
            Map<String, @Nullable Object> out = new LinkedHashMap<>();
            out.put("integrity", integrity);
            return out;
        }
        String url = tarballUrl(tarball);
        boolean gitHosted = Boolean.TRUE.equals(resolution.get("gitHosted")) || isGitHostedTarballOnWrite(url, release);
        if (Boolean.TRUE.equals(lockfileIncludeTarballUrl) || url.startsWith("file:") || gitHosted) {
            return preservingGitHosted(integrity, url, gitHosted);
        }
        String expectedTarball = getNpmTarballUrl(name, version, registry);
        String actualTarball = url.replace("%2f", "/");
        boolean canonical = Objects.equals(removeProtocol(expectedTarball), removeProtocol(actualTarball));
        // from 11.9.0 (tarball-url's isCanonicalRegistryTarballUrl) a %2f in any case is unescaped and only an
        // http(s) protocol is removed (PnpmRelease#unescapesAnyCaseSlashInATarballUrl)
        boolean canonicalInAnyCase = removeHttpProtocol(expectedTarball).equals(
                removeHttpProtocol(ANY_CASE_ESCAPED_SLASH.matcher(url).replaceAll("/")));
        if (canonical != canonicalInAnyCase && release.unescapesAnyCaseSlashInATarballUrl()) {
            canonical = canonicalInAnyCase;
        }
        // from 11.23.0 the %2f is unescaped for registry.npmjs.org alone
        // (PnpmRelease#keepsAnEncodedSlashOfAnotherRegistrysTarballUrl)
        boolean canonicalOnTheNpmRegistry = removeHttpProtocol(expectedTarball).equals(removeHttpProtocol(url)) ||
                                            isPublicNpmRegistry(registry) && canonicalInAnyCase;
        if (canonical != canonicalOnTheNpmRegistry && release.keepsAnEncodedSlashOfAnotherRegistrysTarballUrl()) {
            canonical = canonicalOnTheNpmRegistry;
        }
        if (!canonical) {
            return preservingGitHosted(integrity, url, gitHosted);
        }
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        out.put("integrity", integrity);
        return out;
    }

    // toLockfileResolution of 11.0.3 to 11.0.7: a file: or git-hosted tarball is kept, which 11.0.7 marks, and any
    // other as before
    private static Map<String, @Nullable Object> keepingNoTarballUrl(String name, String version,
                                                                     Map<String, @Nullable Object> resolution,
                                                                     Object integrity, @Nullable Object tarball,
                                                                     PnpmRelease release,
                                                                     String registry,
                                                                     @Nullable Boolean lockfileIncludeTarballUrl,
                                                                     boolean marksGitHosted) {
        boolean hasTarball = tarball != null && tarball != Js.UNDEFINED;
        String url = hasTarball ? tarballUrl(tarball) : null;
        boolean gitHostedUrl = url != null && isGitHostedTarballUrlOnWrite(url, release);
        boolean gitHosted = marksGitHosted ? Boolean.TRUE.equals(resolution.get("gitHosted")) || gitHostedUrl :
                gitHostedUrl;
        if (Boolean.TRUE.equals(lockfileIncludeTarballUrl) ||
            url != null && (url.startsWith("file:") || gitHosted)) {
            return preservingGitHosted(integrity, url, marksGitHosted && gitHosted);
        }
        return comparingATarballUrl(name, version, integrity, tarball, registry, lockfileIncludeTarballUrl);
    }

    // toLockfileResolution before 11.0.3: false keeps the integrity alone, and only a caller that passes no
    // lockfileIncludeTarballUrl compares the tarball with the registry's URL
    private static Map<String, @Nullable Object> comparingATarballUrl(String name, String version, Object integrity,
                                                                      @Nullable Object tarball, String registry,
                                                                      @Nullable Boolean lockfileIncludeTarballUrl) {
        String url = tarball != null && tarball != Js.UNDEFINED ? tarballUrl(tarball) : null;
        if (Boolean.TRUE.equals(lockfileIncludeTarballUrl)) {
            return preservingGitHosted(integrity, url, false);
        }
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        out.put("integrity", integrity);
        if (Boolean.FALSE.equals(lockfileIncludeTarballUrl)) {
            return out;
        }
        if (url == null) {
            throw new JsError(JsError.TYPE_ERROR, "Cannot read properties of undefined (reading 'replaceAll')");
        }
        String expectedTarball = getNpmTarballUrl(name, version, registry);
        if (!Objects.equals(removeProtocol(expectedTarball), removeProtocol(url.replace("%2f", "/")))) {
            return preservingGitHosted(integrity, url, false);
        }
        return out;
    }

    /**
     * A resolution, or what computing it throws.
     */
    private static final class Outcome {
        private final @Nullable Map<String, @Nullable Object> resolution;
        private final @Nullable RuntimeException error;

        private Outcome(@Nullable Map<String, @Nullable Object> resolution, @Nullable RuntimeException error) {
            this.resolution = resolution;
            this.error = error;
        }

        static Outcome of(Supplier<Map<String, @Nullable Object>> compute) {
            try {
                return new Outcome(compute.get(), null);
            } catch (RuntimeException e) {
                return new Outcome(null, e);
            }
        }

        // the same entries in the same order, or the same error
        boolean same(Outcome other) {
            if (error != null || other.error != null) {
                return error != null && other.error != null && error.getClass() == other.error.getClass() &&
                       Objects.equals(error.getMessage(), other.error.getMessage());
            }
            return new ArrayList<>(requireNonNull(resolution).entrySet())
                    .equals(new ArrayList<>(requireNonNull(other.resolution).entrySet()));
        }

        Map<String, @Nullable Object> get() {
            if (error != null) {
                throw error;
            }
            return requireNonNull(resolution);
        }
    }

    private static String tarballUrl(Object tarball) {
        if (!(tarball instanceof String)) {
            throw new CannotKnow("what pnpm makes of the tarball " + Js.string(tarball) + " (" + Js.typeOf(tarball) +
                                 ", where pnpm reads a string)");
        }
        return (String) tarball;
    }

    // a revision resolution, or a tarball URL addressed by its integrity, which from 11.25.0 a lock records as
    // {integrity, revision} and resolves back to that URL (PnpmRelease#handlesRegistryRevisions)
    private static void refuseARevision(String pkg, Map<String, @Nullable Object> resolution, PnpmRelease release) {
        Object tarball = resolution.get("tarball");
        boolean revision = !isNullish(resolution.get("revision"));
        // from 11.28.7 a revision fails and an integrity-addressed URL is a plain tarball
        // (PnpmRelease#rejectsRegistryRevisions)
        if (release.rejectsRegistryRevisions()) {
            if (revision) {
                throw new PnpmError("REGISTRY_REVISIONS_UNSUPPORTED", "Cannot install package \"" + pkg + "\": its " +
                                                                      "lockfile entry pins a registry revision.",
                        PickPackageFromMeta.REGISTRY_REVISIONS_HINT);
            }
            return;
        }
        if ((revision || tarball instanceof String && ((String) tarball).contains("/-/tarballs/sha512/")) &&
            release.handlesRegistryRevisions()) {
            throw new CannotKnow("what pnpm records for " + (revision ? "the revision resolution" :
                    "the integrity-addressed tarball") + " of " + pkg + " (pnpm handles registry revisions from " +
                                 "11.25.0)");
        }
    }

    /**
     * {@link #pkgSnapshotToResolution(String, PackageSnapshot, Map, PnpmRelease)} as 11.2.2 runs it.
     */
    static Map<String, @Nullable Object> pkgSnapshotToResolution(String depPath, PackageSnapshot pkgSnapshot,
                                                                 Map<String, String> registries) {
        return pkgSnapshotToResolution(depPath, pkgSnapshot, registries, PnpmRelease.PORTED);
    }

    static Map<String, @Nullable Object> pkgSnapshotToResolution(String depPath, PackageSnapshot pkgSnapshot,
                                                                 Map<String, String> registries, PnpmRelease release) {
        return pkgSnapshotToResolution(depPath, pkgSnapshot, registries, NpmResolver.normalizeNamedRegistries(null),
                release);
    }

    /**
     * {@code pkgSnapshotToResolution}: the resolution a snapshot records, its tarball URL filled in for a registry
     * package, from 11.20.0 that of a registry-qualified dependency path from its named registry, which must be
     * configured ({@link PnpmRelease#keysANamedRegistryPackageByItsRegistry}).
     */
    static Map<String, @Nullable Object> pkgSnapshotToResolution(String depPath, PackageSnapshot pkgSnapshot,
                                                                 Map<String, String> registries,
                                                                 Map<String, String> namedRegistries,
                                                                 PnpmRelease release) {
        // pnpm 10 checks a registry dep path's resolution here from 10.34.2
        // (PnpmRelease#rejectsARegistryDepPathWithANonRegistryResolutionOnRead)
        if (!isRegistryShapedResolutionOf(depPath, pkgSnapshot.getResolution()) &&
            release.rejectsARegistryDepPathWithANonRegistryResolutionOnRead()) {
            throw new PnpmError("RESOLUTION_SHAPE_MISMATCH", "Cannot use the lockfile entry of \"" + depPath + "\": " +
                                "its registry-style dependency path is backed by a non-registry resolution.",
                    "The lockfile may be corrupted or have been tampered with. Restore it from a trusted source, or " +
                    "delete it and re-run installation without --frozen-lockfile to regenerate.");
        }
        Map<String, @Nullable Object> resolution = pkgSnapshot.getResolution();
        if (resolution == null) {
            resolution = new LinkedHashMap<>();
        }
        refuseARevision(depPath, resolution, release);
        Object tarball = resolution.get("tarball");
        // from 11.9.0 a tarball that is no string fails here, and a missing integrity is the lock's verification's to
        // find (PnpmRelease#verifiesALockedTarballsIntegrity)
        if (!isNullish(tarball) && !(tarball instanceof String) && release.verifiesALockedTarballsIntegrity()) {
            throw new PnpmError("INVALID_TARBALL_RESOLUTION", "Cannot install package \"" + depPath + "\": its " +
                                "lockfile entry has a non-string \"tarball\" field.");
        }
        boolean fileTarball = tarball instanceof String && ((String) tarball).startsWith("file:");
        if (isNullish(resolution.get("type")) && isNullish(resolution.get("integrity")) && !fileTarball &&
            !(Boolean.TRUE.equals(resolution.get("gitHosted")) ||
              tarball instanceof String && isGitHostedTarballUrlWithoutAnIntegrity((String) tarball, release)) &&
            release.requiresALockedTarballsIntegrity() && !release.verifiesALockedTarballsIntegrity()) {
            throw new PnpmError("MISSING_TARBALL_INTEGRITY", "Cannot install package \"" + depPath + "\": its " +
                                "lockfile entry has no \"integrity\" field, so pnpm cannot verify the downloaded " +
                                "tarball.", "The lockfile may be corrupted or have been tampered with. Restore it " +
                                "from a trusted source, or delete it and re-run installation without " +
                                "--frozen-lockfile to regenerate.");
        }
        // from 11.0.7 the gitHosted flag tells a git-hosted tarball; before, its URL does
        boolean flagged = Boolean.TRUE.equals(resolution.get("gitHosted"));
        boolean gitHostedUrl = tarball instanceof String && isGitHostedTarballUrl((String) tarball, release);
        boolean gitHosted = flagged == gitHostedUrl || release.marksGitHostedTarballs() ? flagged : gitHostedUrl;
        if (Js.truthy(resolution.get("type")) || fileTarball || gitHosted) {
            return resolution;
        }
        DepPath.DependencyPath parsed = DepPath.parse(depPath, release);
        String nonSemverVersion = parsed.getNonSemverVersion();
        if (nonSemverVersion != null && nonSemverVersion.startsWith("file:") &&
            release.recoversALocalTarballFromItsDepPath()) {
            Map<String, @Nullable Object> out = new LinkedHashMap<>(resolution);
            out.put("tarball", nonSemverVersion);
            return out;
        }
        String name = parsed.getName();
        String version = pkgSnapshot.getVersion() != null ? pkgSnapshot.getVersion() : parsed.getVersion();
        String registry = "";
        String registryName = parsed.getRegistryName();
        if (registryName != null) {
            String named = NpmResolver.namedRegistry(namedRegistries, registryName, release);
            if (!Js.truthy(named)) {
                throw new PnpmError("MISSING_NAMED_REGISTRY", "Cannot install package \"" + depPath + "\": it " +
                                    "was resolved from the named registry '" + registryName + ":', which is not " +
                                    "present in the namedRegistries setting.",
                        "Add '" + registryName + "' to the namedRegistries setting in pnpm-workspace.yaml.");
            }
            registry = named;
        } else if (name != null && !name.isEmpty() && name.charAt(0) == '@') {
            String scoped = registries.get(name.split("/", -1)[0]);
            registry = scoped == null ? "" : scoped;
        }
        if (registry.isEmpty()) {
            registry = registries.get("default");
        }
        String url;
        if (!Js.truthy(tarball)) {
            if (name == null || version == null) {
                throw new JsError(JsError.ERROR, "Couldn't get tarball URL from dependency path " + depPath);
            }
            url = getNpmTarballUrl(name, version, registry);
        } else {
            WhatwgUrl parsedUrl = WhatwgUrl.tryParse(Js.string(tarball), registry.endsWith("/") ? registry :
                    registry + "/");
            if (parsedUrl == null) {
                throw new JsError(JsError.TYPE_ERROR, "Invalid URL");
            }
            url = parsedUrl.toString();
        }
        Map<String, @Nullable Object> out = new LinkedHashMap<>(resolution);
        out.put("tarball", url);
        return out;
    }

    // the git-hosted tarball that pkgSnapshotToResolution lets go without an integrity: in pnpm 10.34.1 any URL of a
    // git host, as written (PnpmRelease#exemptsAnyGitHostUrlFromTheLockedIntegrity)
    private static boolean isGitHostedTarballUrlWithoutAnIntegrity(String url, PnpmRelease release) {
        boolean gitHostedUrl = isGitHostedTarballUrl(url, release);
        boolean gitHostUrl = hasAGitHostsPrefix(url);
        return gitHostedUrl == gitHostUrl || !release.exemptsAnyGitHostUrlFromTheLockedIntegrity() ? gitHostedUrl :
                gitHostUrl;
    }

    private static boolean hasAGitHostsPrefix(String url) {
        return url.startsWith("https://codeload.github.com/") || url.startsWith("https://bitbucket.org/") ||
               url.startsWith("https://gitlab.com/");
    }

    private static final Pattern URL_SCHEME = Pattern.compile("^[a-z][a-z0-9+.-]*:", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_URL = Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    /**
     * assertRegistryShapedResolution.ts' test of pnpm 10.34.2: whether a dep path that is a registry version
     * ({@code name@version}) has a resolution a registry gives, any other dep path passing.
     */
    static boolean isRegistryShapedResolutionOf(String depPath, @Nullable Object resolution) {
        DepPath.DependencyPath parsed = DepPath.parse(depPath);
        if (parsed.getName() == null || parsed.getVersion() == null || parsed.getNonSemverVersion() != null) {
            return true;
        }
        return isRegistryShapedResolution(resolution);
    }

    @SuppressWarnings("unchecked")
    private static boolean isRegistryShapedResolution(@Nullable Object resolution) {
        if (isNullish(resolution)) {
            return true;
        }
        if (!(resolution instanceof Map)) {
            return false;
        }
        Map<String, @Nullable Object> r = (Map<String, @Nullable Object>) resolution;
        Object type = r.get("type");
        if ("variations".equals(type)) {
            Object variants = r.get("variants");
            if (!(variants instanceof List)) {
                return false;
            }
            for (Object variant : (List<Object>) variants) {
                if (!isRegistryShapedResolution(variant instanceof Map ?
                        ((Map<String, @Nullable Object>) variant).get("resolution") : null)) {
                    return false;
                }
            }
            return true;
        }
        if (!isNullish(type)) {
            return false;
        }
        Object gitHosted = r.get("gitHosted");
        if (!isNullish(gitHosted) && (!(gitHosted instanceof Boolean) || (Boolean) gitHosted)) {
            return false;
        }
        Object tarball = r.get("tarball");
        if (tarball instanceof String && !((String) tarball).isEmpty()) {
            String url = (String) tarball;
            if (URL_SCHEME.matcher(url).find()) {
                return HTTP_URL.matcher(url).find() && !isGitHostedTarballUrlInAnyCase(url);
            }
            return !url.startsWith("/") && !url.startsWith("\\");
        }
        return true;
    }

    /**
     * get-npm-tarball-url: the registry's URL of a version's tarball, build metadata dropped.
     */
    static String getNpmTarballUrl(String pkgName, String pkgVersion, @Nullable String registry) {
        String base = registry != null && !registry.isEmpty() ?
                registry.endsWith("/") ? registry : registry + "/" :
                "https://registry.npmjs.org/";
        int plus = pkgVersion.indexOf('+');
        String version = plus == -1 ? pkgVersion : pkgVersion.substring(0, plus);
        String scopelessName = !pkgName.isEmpty() && pkgName.charAt(0) == '@' ? scopelessName(pkgName) : pkgName;
        return base + pkgName + "/-/" + scopelessName + "-" + version + ".tgz";
    }

    // name.split('/')[1]
    private static String scopelessName(String name) {
        String[] parts = name.split("/", -1);
        return parts.length > 1 ? parts[1] : "undefined";
    }

    // == null in JavaScript: null or undefined
    private static boolean isNullish(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED;
    }

    // {integrity, tarball}, an undefined tarball left out as the lock's writer leaves it out
    private static Map<String, @Nullable Object> preservingGitHosted(Object integrity, @Nullable String tarball,
                                                                     boolean gitHosted) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        out.put("integrity", integrity);
        if (tarball != null) {
            out.put("tarball", tarball);
        }
        if (gitHosted) {
            out.put("gitHosted", true);
        }
        return out;
    }

    /**
     * {@code isGitHostedTarballUrl}, which lockfile.fs shares from 11.5.3: the URL as written, and from 11.5.3 in any
     * case (PnpmRelease#matchesGitHostedTarballUrlsInAnyCase).
     */
    static boolean isGitHostedTarballUrl(String url, PnpmRelease release) {
        return isGitHostedTarballUrl(url) ||
               isGitHostedTarballUrlInAnyCase(url) && release.matchesGitHostedTarballUrlsInAnyCase();
    }

    static boolean isGitHostedTarballUrlInAnyCase(String url) {
        return isGitHostedTarballUrl(url.toLowerCase(Locale.ROOT));
    }

    /**
     * {@code isGitHostedTarballUrl} as {@code release} asks it of a tarball from 11.0.7 on: from 11.9.0 only a
     * commit's archive ({@link #isGitHostedCommitArchive}); before, as
     * {@link #isGitHostedTarballUrl(String, PnpmRelease)} (PnpmRelease#recognizesOnlyCommitArchivesAsGitHosted),
     * asked where the two differ.
     */
    static boolean isGitHostedTarball(String url, PnpmRelease release) {
        boolean commitArchive = isGitHostedCommitArchive(url);
        // the releases from 11.5.3 to 11.9.0 answer as in any case
        if (isGitHostedTarballUrlInAnyCase(url) != commitArchive &&
            release.recognizesOnlyCommitArchivesAsGitHosted()) {
            return commitArchive;
        }
        return isGitHostedTarballUrl(url, release);
    }

    // isGitHostedTarball as toLockfileResolution asks it, which pnpm 10 asks of the URL as written
    // (PnpmRelease#writesGitHostedTarballUrlsInAnyCase)
    private static boolean isGitHostedTarballOnWrite(String url, PnpmRelease release) {
        boolean commitArchive = isGitHostedCommitArchive(url);
        if (isGitHostedTarballUrlInAnyCase(url) != commitArchive &&
            release.recognizesOnlyCommitArchivesAsGitHosted()) {
            return commitArchive;
        }
        return isGitHostedTarballUrlOnWrite(url, release);
    }

    private static boolean isGitHostedTarballUrlOnWrite(String url, PnpmRelease release) {
        return isGitHostedTarballUrl(url) ||
               isGitHostedTarballUrlInAnyCase(url) && release.writesGitHostedTarballUrlsInAnyCase();
    }

    private static final Pattern GIT_COMMIT_SHA = Pattern.compile("[0-9a-f]{40}", Pattern.CASE_INSENSITIVE);

    /**
     * resolver-base's {@code isGitHostedTarballUrl} of 11.9.0: an https URL of a commit's archive on GitHub
     * ({@code codeload.github.com/<o>/<r>/tar.gz/<sha>}), Bitbucket ({@code <o>/<r>/get/<sha>.tar.gz}) or GitLab
     * ({@code api/v4/projects/<id>/repository/archive.tar.gz?ref=<sha>}, {@code <o>/<r>/-/archive/<sha>/<n>.tar.gz}),
     * a value that is no string none.
     */
    static boolean isGitHostedCommitArchive(@Nullable Object url) {
        if (!(url instanceof String)) {
            return false;
        }
        WhatwgUrl parsedUrl = WhatwgUrl.tryParse((String) url);
        if (parsedUrl == null || !"https:".equals(parsedUrl.getProtocol())) {
            return false;
        }
        List<String> segments = new ArrayList<>();
        for (String segment : parsedUrl.getPathname().split("/", -1)) {
            if (!segment.isEmpty()) {
                segments.add(segment);
            }
        }
        switch (parsedUrl.getHostname().toLowerCase(Locale.ROOT)) {
            case "codeload.github.com":
                return segments.size() == 4 && "tar.gz".equals(segments.get(2)) &&
                       GIT_COMMIT_SHA.matcher(segments.get(3)).matches();
            case "bitbucket.org":
                if (segments.size() != 4 || !"get".equals(segments.get(2)) || !segments.get(3).endsWith(".tar.gz")) {
                    return false;
                }
                return GIT_COMMIT_SHA.matcher(segments.get(3).substring(0, segments.get(3).length() -
                                                                            ".tar.gz".length())).matches();
            case "gitlab.com":
                return isGitLabArchive(parsedUrl, segments);
            default:
                return false;
        }
    }

    private static boolean isGitLabArchive(WhatwgUrl url, List<String> segments) {
        if (segments.size() == 6 && "api".equals(segments.get(0)) && "v4".equals(segments.get(1)) &&
            "projects".equals(segments.get(2)) && "repository".equals(segments.get(4)) &&
            "archive.tar.gz".equals(segments.get(5))) {
            String ref = searchParam(url.getSearch(), "ref");
            return GIT_COMMIT_SHA.matcher(ref == null ? "" : ref).matches();
        }
        int archiveMarkerIndex = -1;
        for (int i = 0; i < segments.size(); i++) {
            if ("-".equals(segments.get(i)) && i + 1 < segments.size() && "archive".equals(segments.get(i + 1))) {
                archiveMarkerIndex = i;
                break;
            }
        }
        if (archiveMarkerIndex < 2) {
            return false;
        }
        return segments.size() == archiveMarkerIndex + 4 && segments.get(archiveMarkerIndex + 3).endsWith(".tar.gz") &&
               GIT_COMMIT_SHA.matcher(segments.get(archiveMarkerIndex + 2)).matches();
    }

    // url.searchParams.get(name): the first of the query's application/x-www-form-urlencoded pairs of that name
    private static @Nullable String searchParam(String search, String name) {
        String query = search.startsWith("?") ? search.substring(1) : search;
        for (String pair : query.split("&", -1)) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = formDecode(eq == -1 ? pair : pair.substring(0, eq));
            if (key.equals(name)) {
                return formDecode(eq == -1 ? "" : pair.substring(eq + 1));
            }
        }
        return null;
    }

    private static String formDecode(String value) {
        return new String(WhatwgUrl.percentDecode(value.replace('+', ' ')), StandardCharsets.UTF_8);
    }

    private static boolean isGitHostedTarballUrl(String url) {
        return (url.startsWith("https://codeload.github.com/") || url.startsWith("https://bitbucket.org/") ||
                url.startsWith("https://gitlab.com/")) && url.contains("tar.gz");
    }

    // url.split('://')[1]
    private static boolean isPublicNpmRegistry(String registry) {
        return removeHttpProtocol(registry.endsWith("/") ? registry : registry + "/").equals("registry.npmjs.org/");
    }

        private static final Pattern ANY_CASE_ESCAPED_SLASH = Pattern.compile("%2f", Pattern.CASE_INSENSITIVE);
    private static final Pattern HTTP_PROTOCOL = Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE);

    // tarball-url's removeProtocol (11.9.0)
    private static String removeHttpProtocol(String url) {
        return HTTP_PROTOCOL.matcher(url).replaceFirst("");
    }

    private static @Nullable String removeProtocol(String url) {
        int at = url.indexOf("://");
        if (at == -1) {
            return null;
        }
        int next = url.indexOf("://", at + 3);
        return next == -1 ? url.substring(at + 3) : url.substring(at + 3, next);
    }
}
