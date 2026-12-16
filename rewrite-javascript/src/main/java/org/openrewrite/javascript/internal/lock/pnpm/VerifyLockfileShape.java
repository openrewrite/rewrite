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
import org.openrewrite.javascript.internal.lock.PosixPath;
import org.openrewrite.javascript.internal.lock.UriComponent;
import org.openrewrite.javascript.internal.lock.WhatwgUrl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/installing.deps-installer src/install/verifyLockfileShape.ts (pnpm 11.29.0): whether the resolution of
 * a lock's package is one its dependency path can have, and which resolutions name a place of the file system.
 */
final class VerifyLockfileShape {

    private static final Set<String> REMOTE_GIT_SCHEMES = new HashSet<>(Arrays.asList("http", "https", "ssh", "git",
            "rsync", "ftp", "ftps"));

    private static final Pattern ENCODED_SLASH = Pattern.compile("%2f", Pattern.CASE_INSENSITIVE);

    private VerifyLockfileShape() {
    }

    static boolean hasLocalFilesystemResolution(@Nullable Object resolution) {
        List<@Nullable Object> variants = variantResolutions(resolution);
        if (variants != null) {
            return variants.stream().anyMatch(VerifyLockfileShape::hasLocalFilesystemResolution);
        }
        return isLocalDirectoryOrTarball(resolution);
    }

    static boolean isPurelyLocalFilesystemResolution(@Nullable Object resolution) {
        List<@Nullable Object> variants = variantResolutions(resolution);
        if (variants != null) {
            return !variants.isEmpty() &&
                   variants.stream().allMatch(VerifyLockfileShape::isPurelyLocalFilesystemResolution);
        }
        return isLocalDirectoryOrTarball(resolution);
    }

    private static boolean isLocalDirectoryOrTarball(@Nullable Object resolution) {
        if (!(resolution instanceof Map)) {
            return false;
        }
        Object tarball = ((Map<?, ?>) resolution).get("tarball");
        return "directory".equals(((Map<?, ?>) resolution).get("type")) ||
               tarball instanceof String && stripFileUrlPrefix((String) tarball) != null;
    }

    static boolean hasLocalGitResolution(@Nullable Object resolution) {
        if (!(resolution instanceof Map)) {
            return false;
        }
        Object repo = ((Map<?, ?>) resolution).get("repo");
        if ("git".equals(((Map<?, ?>) resolution).get("type")) && repo instanceof String) {
            return isLocalGitRepo((String) repo);
        }
        List<@Nullable Object> variants = variantResolutions(resolution);
        return variants != null && variants.stream().anyMatch(VerifyLockfileShape::hasLocalGitResolution);
    }

    static boolean isLocalGitPackage(@Nullable String nonSemverVersion, @Nullable Object resolution) {
        return localGitKeyRawPath(nonSemverVersion) != null || hasLocalGitResolution(resolution);
    }

    /**
     * The resolutions of a {@code variations} resolution's variants, null for any other resolution.
     */
    static @Nullable List<@Nullable Object> variantResolutions(@Nullable Object resolution) {
        if (!(resolution instanceof Map) || !"variations".equals(((Map<?, ?>) resolution).get("type")) ||
            !(((Map<?, ?>) resolution).get("variants") instanceof List)) {
            return null;
        }
        List<@Nullable Object> resolutions = new ArrayList<>();
        for (Object variant : (List<?>) ((Map<?, ?>) resolution).get("variants")) {
            resolutions.add(variant instanceof Map ? ((Map<?, ?>) variant).get("resolution") : null);
        }
        return resolutions;
    }

    static @Nullable String stripFileUrlPrefix(String url) {
        return url.regionMatches(true, 0, "file:", 0, 5) ? url.substring(5) : null;
    }

    static boolean isLocalGitRepo(String repo) {
        String rest = stripGitPlusPrefix(Js.trim(repo));
        if (rest.isEmpty()) {
            return false;
        }
        if (stripFileUrlPrefix(rest) != null) {
            return true;
        }
        int schemeIdx = rest.indexOf("://");
        if (schemeIdx >= 0) {
            return !REMOTE_GIT_SCHEMES.contains(rest.substring(0, schemeIdx).toLowerCase(Locale.ROOT));
        }
        if (PackageRequester.isDriveLetterPrefix(rest)) {
            return true;
        }
        int colonIdx = rest.indexOf(':');
        if (colonIdx < 2) {
            return true;
        }
        String head = rest.substring(0, colonIdx);
        return head.contains("/") || head.contains("\\");
    }

    private static String stripGitPlusPrefix(String input) {
        return input.regionMatches(true, 0, "git+", 0, 4) ? input.substring(4) : input;
    }

    static @Nullable String extractLocalGitTarget(String raw) {
        if (!isLocalGitRepo(raw)) {
            return null;
        }
        String beforeFragment = beforeHash(stripGitPlusPrefix(Js.trim(raw)));
        String path = stripFileUrlPrefix(beforeFragment);
        String rawPath = path == null ? beforeFragment : path;
        return rawPath.startsWith("//") ? decodeFileUrlOrSlashPath(rawPath) : canonicalSlashPath(rawPath);
    }

    /**
     * The path of a {@code git+file:} version of a dependency path, null for any other.
     */
    static @Nullable String localGitKeyRawPath(@Nullable String nonSemverVersion) {
        return nonSemverVersion != null && nonSemverVersion.regionMatches(true, 0, "git+file:", 0, 9) ?
                beforeHash(nonSemverVersion.substring(9)) : null;
    }

    static String beforeHash(String value) {
        int hash = value.indexOf('#');
        return hash == -1 ? value : value.substring(0, hash);
    }

    static String decodeFileUrlOrSlashPath(String keyPath) {
        if (!keyPath.startsWith("//")) {
            return canonicalSlashPath(keyPath);
        }
        String decoded;
        try {
            decoded = UriComponent.decodeURIComponent(keyPath);
        } catch (IllegalArgumentException e) {
            return canonicalSlashPath(keyPath);
        }
        String localhost = "//localhost/";
        String hostPath = decoded.startsWith("///") ? decoded.substring(3) :
                decoded.regionMatches(true, 0, localhost, 0, localhost.length()) ?
                        decoded.substring(localhost.length()) : null;
        return hostPath == null ? canonicalSlashPath(decoded) :
                canonicalSlashPath(PackageRequester.isDriveLetterPrefix(hostPath) ? hostPath : "/" + hostPath);
    }

    static String canonicalSlashPath(String raw) {
        String slash = raw.replace('\\', '/');
        if (PackageRequester.isDriveLetterPrefix(slash)) {
            String drive = slash.substring(0, 1).toUpperCase(Locale.ROOT);
            String afterDrive = slash.substring(2);
            // C:dir is relative to the drive's current directory, not C:/dir
            if (!afterDrive.startsWith("/")) {
                return drive + ":" + normalizeRelDir(afterDrive);
            }
            String rest = normalizeRelDir(afterDrive.replaceFirst("^/+", ""));
            return ".".equals(rest) ? drive + ":/" : drive + ":/" + rest;
        }
        return slash.startsWith("//") && !slash.startsWith("///") ? "//" + normalizeRelDir(slash.substring(2)) :
                normalizeRelDir(slash);
    }

    static String normalizeRelDir(String dir) {
        String normalized = PosixPath.normalize(dir.isEmpty() ? "." : dir);
        int end = normalized.length();
        while (end > 1 && normalized.charAt(end - 1) == '/') {
            end--;
        }
        return normalized.substring(0, end);
    }

    static boolean isNonRelativeTarget(String target) {
        return target.startsWith("/") || target.contains("\\") || "~".equals(target) || target.startsWith("~/") ||
               PackageRequester.isDriveLetterPrefix(target);
    }

    /**
     * Whether a {@code file:} dependency path names another place than its resolution.
     */
    static boolean fileKeyMismatchesLocalTarget(String nonSemverVersion, @Nullable Object resolution) {
        if (!(resolution instanceof Map)) {
            return false;
        }
        String keyPath = nonSemverVersion.substring(5);
        Object type = ((Map<?, ?>) resolution).get("type");
        Object directory = ((Map<?, ?>) resolution).get("directory");
        if ("directory".equals(type) && directory instanceof String) {
            return !keyNamesTarget(keyPath, (String) directory);
        }
        List<@Nullable Object> variants = variantResolutions(resolution);
        if (variants != null) {
            return variants.stream().anyMatch(variant -> fileKeyMismatchesLocalTarget(nonSemverVersion, variant));
        }
        if ("git".equals(type)) {
            return true;
        }
        Object tarball = ((Map<?, ?>) resolution).get("tarball");
        if (!(tarball instanceof String)) {
            return false;
        }
        String tarPath = stripFileUrlPrefix((String) tarball);
        return tarPath == null || !keyNamesTarget(keyPath, tarPath);
    }

    /**
     * Whether a {@code git+file:} dependency path of {@code keyPath} names another repository than its resolution.
     */
    static boolean localGitKeyMismatchesTarget(String keyPath, @Nullable Object resolution) {
        if (!(resolution instanceof Map)) {
            return true;
        }
        Object repo = ((Map<?, ?>) resolution).get("repo");
        if ("git".equals(((Map<?, ?>) resolution).get("type")) && repo instanceof String) {
            String repoTarget = extractLocalGitTarget((String) repo);
            return repoTarget == null || !keyNamesTarget(keyPath, repoTarget);
        }
        List<@Nullable Object> variants = variantResolutions(resolution);
        return variants == null ||
               variants.stream().anyMatch(variant -> localGitKeyMismatchesTarget(keyPath, variant));
    }

    private static boolean keyNamesTarget(String keyPath, String target) {
        return keyPath.startsWith("//") ? fileUrlMatchesTarget(keyPath, target) :
                normalizeRelDir(keyPath).equals(normalizeRelDir(target));
    }

    // resolvedFileUrlMatchesTarget, over a lock's directory whose own absolute path no input gives
    private static boolean fileUrlMatchesTarget(String keyPath, String target) {
        String fromUrl = fileUrlToPath(keyPath);
        if (fromUrl == null) {
            return decodeFileUrlOrSlashPath(keyPath).equals(canonicalSlashPath(target));
        }
        if (PosixPath.resolve(fromUrl).equals(PosixPath.isAbsolute(target) ? PosixPath.resolve(target) : null)) {
            return true;
        }
        throw new CannotKnow("whether file:" + keyPath + " is " + target +
                             " (a path from the root of the file system)");
    }

    // url.fileURLToPath on POSIX, null where it throws
    private static @Nullable String fileUrlToPath(String keyPath) {
        WhatwgUrl url = WhatwgUrl.tryParse("file:" + keyPath);
        if (url == null || !url.getHostname().isEmpty() || ENCODED_SLASH.matcher(url.getPathname()).find()) {
            return null;
        }
        try {
            return UriComponent.decodeURIComponent(url.getPathname());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Why the resolution is none {@code nonSemverVersion}'s dependency path can have, null where it is one.
     */
    static @Nullable String shapeMismatchReason(@Nullable Object resolution, @Nullable String nonSemverVersion,
                                                Predicate<@Nullable Object> isRegistryShapedResolution) {
        if (nonSemverVersion == null && !isRegistryShapedResolution.test(resolution)) {
            return "a registry-style dependency path is backed by a non-registry resolution";
        }
        boolean isFileKey = nonSemverVersion != null && nonSemverVersion.startsWith("file:");
        if (!isFileKey && hasLocalFilesystemResolution(resolution)) {
            return "a non-file dependency path is backed by a local filesystem resolution";
        }
        if (isFileKey && fileKeyMismatchesLocalTarget(nonSemverVersion, resolution)) {
            return FILE_KEY_MISMATCH;
        }
        String gitKeyPath = localGitKeyRawPath(nonSemverVersion);
        if (gitKeyPath == null && hasLocalGitResolution(resolution)) {
            return "a non-local-git dependency path is backed by a local git resolution";
        }
        return gitKeyPath != null && localGitKeyMismatchesTarget(gitKeyPath, resolution) ? GIT_KEY_MISMATCH : null;
    }

    static final String FILE_KEY_MISMATCH = "a file dependency path does not match its local resolution target";
    static final String GIT_KEY_MISMATCH = "a local git dependency path does not match its git repository target";
}
