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
import org.openrewrite.javascript.semver.NodeSemver;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/deps.path src/index.ts (pnpm 11.2.2): the grammar of a dependency path, {@code name@version}
 * followed by an optional {@code (patch_hash=...)} and the peer suffix {@code (peer@1.0.0)(other@2.0.0)}.
 */
final class DepPath {

    private static final String PACKAGE_ROOT_LINK_PREFIX = "link:<root>/";
    private static final Pattern RUNTIME_DEP_PATH_RE = Pattern.compile("^(?:node|bun|deno)@runtime:");
    private static final Pattern FILENAME_UNSAFE = Pattern.compile("[\\\\/:*?\"<>|#]");

    private DepPath() {
    }

    /**
     * Where the patch hash and the peer suffix start, -1 for each that is absent.
     */
    @Value
    static class SuffixIndex {
        int peersIndex;
        int patchHashIndex;
    }

    /**
     * {@code parse}'s result.
     */
    @Value
    static class DependencyPath {
        @Nullable
        String name;

        @Nullable
        String peerDepGraphHash;

        @Nullable
        String version;

        @Nullable
        String nonSemverVersion;

        @Nullable
        String patchHash;

        /**
         * The named registry of a registry-qualified dependency path ({@code name@registryName:version}), whose
         * {@code version} is then the semver after it.
         */
        @Nullable
        String registryName;

        DependencyPath(@Nullable String name, @Nullable String peerDepGraphHash, @Nullable String version,
                       @Nullable String nonSemverVersion, @Nullable String patchHash) {
            this(name, peerDepGraphHash, version, nonSemverVersion, patchHash, null);
        }

        DependencyPath(@Nullable String name, @Nullable String peerDepGraphHash, @Nullable String version,
                       @Nullable String nonSemverVersion, @Nullable String patchHash, @Nullable String registryName) {
            this.name = name;
            this.peerDepGraphHash = peerDepGraphHash;
            this.version = version;
            this.nonSemverVersion = nonSemverVersion;
            this.patchHash = patchHash;
            this.registryName = registryName;
        }
    }

    /**
     * {@code RESERVED_VERSION_PREFIXES} (11.20.0): the version-slot prefixes a named registry may not be called.
     */
    static final Set<String> RESERVED_VERSION_PREFIXES = new HashSet<>(Arrays.asList("bitbucket", "catalog", "custom",
            "file", "git", "github", "gitlab", "http", "https", "jsr", "link", "npm", "runtime", "ssh", "workspace"));

    // /^[A-Z][\w.-]*$/i, which folds no character beyond ASCII into these classes
    private static final Pattern REGISTRY_NAME_RE = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]*");

    /**
     * {@code isWellFormedRegistryName} (11.20.0).
     */
    static boolean isWellFormedRegistryName(String name) {
        return REGISTRY_NAME_RE.matcher(name).matches();
    }

    /**
     * {@code parseRegistryQualifiedVersion} (11.20.0): the named registry and semver of a version slot
     * {@code registryName:version}, null for every other form.
     */
    static @Nullable RegistryQualifiedVersion parseRegistryQualifiedVersion(String version) {
        int colonIndex = version.indexOf(':');
        if (colonIndex < 1) {
            return null;
        }
        String registryName = version.substring(0, colonIndex);
        if (RESERVED_VERSION_PREFIXES.contains(registryName) || !isWellFormedRegistryName(registryName)) {
            return null;
        }
        String qualifiedVersion = version.substring(colonIndex + 1);
        if (NodeSemver.valid(qualifiedVersion, NodeSemver.Options.DEFAULT) == null) {
            return null;
        }
        return new RegistryQualifiedVersion(registryName, qualifiedVersion);
    }

    @Value
    static class RegistryQualifiedVersion {
        String registryName;
        String version;
    }

    /**
     * {@code createPeerDepGraphHash}'s peer id: a {@code name@version} pair, or an already rendered dependency path.
     */
    @Value
    static class PeerId {
        @Nullable
        String name;

        @Nullable
        String version;

        @Nullable
        String depPath;

        static PeerId of(String name, String version) {
            return new PeerId(name, version, null);
        }

        static PeerId of(String depPath) {
            return new PeerId(null, null, depPath);
        }
    }

    static boolean isAbsolute(String dependencyPath) {
        return dependencyPath.isEmpty() || dependencyPath.charAt(0) != '/';
    }

    static SuffixIndex indexOfDepPathSuffix(String depPath) {
        if (!depPath.endsWith(")")) {
            return new SuffixIndex(-1, -1);
        }
        int open = 1;
        for (int i = depPath.length() - 2; i >= 0; i--) {
            char c = depPath.charAt(i);
            if (c == '(') {
                open--;
            } else if (c == ')') {
                open++;
            } else if (open == 0) {
                if (depPath.substring(i + 1).startsWith("(patch_hash=")) {
                    return new SuffixIndex(depPath.indexOf('(', i + 2), i + 1);
                }
                return new SuffixIndex(i + 1, -1);
            }
        }
        return new SuffixIndex(-1, -1);
    }

    /**
     * deps.path's {@code removePeersSuffix}: the dep path without its peers suffix, its patch hash kept.
     */
    static String removePeersSuffix(String relDepPath) {
        SuffixIndex index = indexOfDepPathSuffix(relDepPath);
        return index.getPeersIndex() != -1 ? relDepPath.substring(0, index.getPeersIndex()) : relDepPath;
    }

    /**
     * deps.path's {@code parsePeerBindings} (11.28.7): the peer providers a dep path's suffix records, its segments
     * (a provider's dep path or a {@code patch_hash=} marker) or the hash written past peersSuffixMaxLength;
     * null without a suffix or where it is no flat run of balanced groups.
     */
    static @Nullable PeerBindings parsePeerBindings(String depPath) {
        String peerDepGraphHash = parse(depPath).getPeerDepGraphHash();
        if (peerDepGraphHash == null || peerDepGraphHash.isEmpty()) {
            return null;
        }
        List<String> segments = splitPeerSuffixSegments(peerDepGraphHash);
        if (segments == null) {
            return null;
        }
        List<String> providerSegments = new ArrayList<>();
        for (String segment : segments) {
            if (!segment.startsWith("patch_hash=")) {
                providerSegments.add(segment);
            }
        }
        if (providerSegments.size() == 1 && isPeerSuffixHash(providerSegments.get(0))) {
            return new PeerBindings(providerSegments.get(0), Collections.emptyList());
        }
        return new PeerBindings(null, segments);
    }

    @Value
    static class PeerBindings {
        @Nullable
        String hash;

        List<String> segments;

        boolean isHashed() {
            return hash != null;
        }

        /**
         * {@code getPeerBindingProviders}: the providers' dep paths among the segments, in suffix order.
         */
        List<String> providers() {
            List<String> providers = new ArrayList<>();
            for (String segment : segments) {
                if (parse(segment).getName() != null) {
                    providers.add(segment);
                }
            }
            return providers;
        }

        /**
         * {@code getBoundPeerProviders}: the providers without their own peers, null for a hashed suffix, which names
         * none.
         */
        @Nullable
        Set<String> boundProviders() {
            if (isHashed()) {
                return null;
            }
            Set<String> bound = new LinkedHashSet<>();
            for (String provider : providers()) {
                bound.add(removePeersSuffix(provider));
            }
            return bound;
        }
    }

    private static @Nullable List<String> splitPeerSuffixSegments(String suffix) {
        List<String> segments = new ArrayList<>();
        int depth = 0;
        int start = -1;
        for (int i = 0; i < suffix.length(); i++) {
            char c = suffix.charAt(i);
            if (c == '(') {
                if (depth == 0) {
                    start = i + 1;
                }
                depth++;
            } else if (c != ')') {
                if (depth <= 0) {
                    return null;
                }
            } else {
                depth--;
                if (depth == 0) {
                    segments.add(suffix.substring(start, i));
                }
                if (depth < 0) {
                    return null;
                }
            }
        }
        return depth == 0 ? segments : null;
    }

    private static boolean isPeerSuffixHash(String segment) {
        if (segment.length() != 32) {
            return false;
        }
        for (int i = 0; i < segment.length(); i++) {
            if ("0123456789abcdef".indexOf(segment.charAt(i)) == -1) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code packageRootLinkTarget} (11.28.1): the path a {@code link:<root>/} reference names inside the package that
     * declares it, null for any other reference.
     */
    static @Nullable String packageRootLinkTarget(String reference) {
        if (!reference.startsWith(PACKAGE_ROOT_LINK_PREFIX)) {
            return null;
        }
        String target = reference.substring(PACKAGE_ROOT_LINK_PREFIX.length());
        for (String segment : target.split("/", -1)) {
            if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment) || segment.contains("\\") ||
                segment.contains(":")) {
                return null;
            }
        }
        return target;
    }

    static String removeSuffix(String relDepPath) {
        SuffixIndex index = indexOfDepPathSuffix(relDepPath);
        if (index.getPatchHashIndex() != -1) {
            return relDepPath.substring(0, index.getPatchHashIndex());
        }
        if (index.getPeersIndex() != -1) {
            return relDepPath.substring(0, index.getPeersIndex());
        }
        return relDepPath;
    }

    static String getPkgIdWithPatchHash(String depPath) {
        int sepIndex = indexOfDepPathSuffix(depPath).getPeersIndex();
        return sepIndex != -1 ? depPath.substring(0, sepIndex) : depPath;
    }

    static String tryGetPackageId(String relDepPath) {
        String pkgId = relDepPath;
        SuffixIndex index = indexOfDepPathSuffix(pkgId);
        int sepIndex = index.getPatchHashIndex() == -1 ? index.getPeersIndex() : index.getPatchHashIndex();
        if (sepIndex != -1) {
            pkgId = pkgId.substring(0, sepIndex);
        }
        if (pkgId.contains(":")) {
            String newPkgId = pkgId.substring(pkgId.indexOf('@', 1) + 1);
            if (!newPkgId.startsWith("runtime:")) {
                pkgId = newPkgId;
            }
        }
        return pkgId;
    }

    static String getRegistryByPackageName(Map<String, String> registries, String packageName) {
        if (packageName.isEmpty() || packageName.charAt(0) != '@') {
            return registries.get("default");
        }
        String scope = packageName.substring(0, Math.max(0, packageName.indexOf('/')));
        String registry = registries.get(scope);
        return registry != null && !registry.isEmpty() ? registry : registries.get("default");
    }

    static @Nullable String refToRelative(String reference, String pkgName) {
        if (reference.startsWith("link:")) {
            return null;
        }
        if (!reference.isEmpty() && reference.charAt(0) == '@') {
            return reference;
        }
        int atIndex = reference.indexOf('@');
        if (atIndex == -1) {
            return pkgName + "@" + reference;
        }
        int colonIndex = reference.indexOf(':');
        int bracketIndex = reference.indexOf('(');
        if ((colonIndex == -1 || atIndex < colonIndex) && (bracketIndex == -1 || atIndex < bracketIndex)) {
            return reference;
        }
        return pkgName + "@" + reference;
    }

    static DependencyPath parse(@Nullable Object dependencyPath) {
        return parse(dependencyPath, PnpmRelease.PORTED);
    }

    /**
     * {@link #parse(Object)} as {@code release} parses: from 11.20.0 a registry-qualified version slot is the named
     * registry and its semver ({@link PnpmRelease#keysANamedRegistryPackageByItsRegistry}); before, a non-semver
     * version.
     */
    static DependencyPath parse(@Nullable Object dependencyPath, PnpmRelease release) {
        if (!(dependencyPath instanceof String)) {
            throw new IllegalArgumentException("TypeError: Expected `dependencyPath` to be of type `string`, got `" +
                                               (dependencyPath == null ? "null" : Js.typeOf(dependencyPath)) + "`");
        }
        String path = (String) dependencyPath;
        int sepIndex = path.indexOf('@', 1);
        if (sepIndex == -1) {
            return new DependencyPath(null, null, null, null, null);
        }
        String name = path.substring(0, sepIndex);
        String version = path.substring(sepIndex + 1);
        if (!version.isEmpty()) {
            String peerDepGraphHash = null;
            String patchHash = null;
            SuffixIndex index = indexOfDepPathSuffix(version);
            int peersIndex = index.getPeersIndex();
            int patchHashIndex = index.getPatchHashIndex();
            if (peersIndex != -1 || patchHashIndex != -1) {
                if (peersIndex == -1) {
                    patchHash = version.substring(patchHashIndex);
                    version = version.substring(0, patchHashIndex);
                } else if (patchHashIndex == -1) {
                    peerDepGraphHash = version.substring(peersIndex);
                    version = version.substring(0, peersIndex);
                } else {
                    patchHash = version.substring(patchHashIndex, peersIndex);
                    peerDepGraphHash = version.substring(peersIndex);
                    version = version.substring(0, patchHashIndex);
                }
            }
            if (NodeSemver.valid(version, NodeSemver.Options.DEFAULT) != null) {
                return new DependencyPath(name, peerDepGraphHash, version, null, patchHash);
            }
            RegistryQualifiedVersion registryQualified = parseRegistryQualifiedVersion(version);
            if (registryQualified != null && release.keysANamedRegistryPackageByItsRegistry()) {
                return new DependencyPath(name, peerDepGraphHash, registryQualified.getVersion(), null, patchHash,
                        registryQualified.getRegistryName());
            }
            return new DependencyPath(name, peerDepGraphHash, null, version, patchHash);
        }
        return new DependencyPath(null, null, null, null, null);
    }

    static String depPathToFilename(String depPath, int maxLengthWithoutHash) {
        String filename = FILENAME_UNSAFE.matcher(depPathToFilenameUnescaped(depPath)).replaceAll("+");
        if (filename.contains("(")) {
            filename = filename.replaceFirst("\\)\\z", "").replaceAll("\\)\\(|\\(|\\)", "_");
        }
        if (filename.length() > maxLengthWithoutHash ||
            !filename.equals(filename.toLowerCase(Locale.ROOT)) && !filename.startsWith("file+")) {
            return filename.substring(0, Math.max(0, Math.min(filename.length(), maxLengthWithoutHash - 33))) + "_" +
                   createShortHash(filename);
        }
        return filename;
    }

    private static String depPathToFilenameUnescaped(String depPath) {
        if (!depPath.startsWith("file:")) {
            if (!depPath.isEmpty() && depPath.charAt(0) == '/') {
                depPath = depPath.substring(1);
            }
            int index = depPath.indexOf('@', 1);
            if (index == -1) {
                return depPath;
            }
            return depPath.substring(0, index) + "@" + depPath.substring(index + 1);
        }
        return depPath.replaceFirst(":", "+");
    }

    static String createPeerDepGraphHash(List<PeerId> peerIds, int maxLength, PnpmRelease release) {
        List<String> ids = new ArrayList<>();
        for (PeerId peerId : peerIds) {
            if (peerId.getDepPath() == null) {
                ids.add(peerId.getName() + "@" + peerId.getVersion());
            } else if (!peerId.getDepPath().isEmpty() && peerId.getDepPath().charAt(0) == '/') {
                ids.add(peerId.getDepPath().substring(1));
            } else {
                ids.add(peerId.getDepPath());
            }
        }
        Collections.sort(ids);
        String dirName = String.join(")(", ids);
        if (dirName.length() > maxLength) {
            dirName = release.hashesWithSha256() ? createShortHash(dirName) : createBase32Hash(dirName);
        }
        return "(" + dirName + ")";
    }

    static boolean isRuntimeDepPath(String depPath) {
        return RUNTIME_DEP_PATH_RE.matcher(depPath).find();
    }

    /**
     * @pnpm/crypto.hash {@code createShortHash}: the first 32 hex digits of the sha256 of the UTF-8 text.
     */
    static String createShortHash(String input) {
        return createHexHash(input).substring(0, 32);
    }

    /**
     * pnpm 9's @pnpm/crypto.base32-hash {@code createBase32Hash}: the md5 of the UTF-8 text in rfc4648 base32, its
     * padding dropped, lowercased.
     */
    static String createBase32Hash(String input) {
        byte[] digest = ObjectHasher.digest("MD5", input);
        String alphabet = "abcdefghijklmnopqrstuvwxyz234567";
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte b : digest) {
            buffer = buffer << 8 | b & 0xFF;
            bits += 8;
            while (bits >= 5) {
                out.append(alphabet.charAt(buffer >>> bits - 5 & 31));
                bits -= 5;
            }
        }
        if (bits > 0) {
            out.append(alphabet.charAt(buffer << 5 - bits & 31));
        }
        return out.toString();
    }

    static String createHexHash(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) {
                hex.append(String.format("%02x", b & 0xFF));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * The key of a package in pnpm 8's lockfile v6 (convertToInlineSpecifiersFormat of @pnpm/lockfile-file 8.15.9),
     * of the dep path the port holds: a registry package's {@code /name@version(peers)}; any other, a {@code file:}
     * directory, a git repository or a registry-host-qualified id, as it is.
     */
    static String toLockfileV6DepPath(String depPath) {
        return isRegistryDepPath(depPath) ? "/" + depPath : depPath;
    }

    /**
     * The dep path the port holds of a lockfile v6 key: {@link #toLockfileV6DepPath}'s inverse.
     */
    static String fromLockfileV6DepPath(String v6DepPath) {
        return v6DepPath.startsWith("/") ? v6DepPath.substring(1) : v6DepPath;
    }

    /**
     * A ref as pnpm 8's lockfile v6 writes it: an alias's dep path as its key ({@link #toLockfileV6DepPath}), a
     * version, {@code link:} or {@code file:} ref as it is.
     */
    static String toLockfileV6Ref(String ref) {
        if (ref.startsWith("link:") || ref.startsWith("file:")) {
            return ref;
        }
        int atIndex = ref.indexOf('@');
        int colonIndex = ref.indexOf(':');
        int bracketIndex = ref.indexOf('(');
        boolean depPath = ref.startsWith("@") || atIndex != -1 && (colonIndex == -1 || atIndex < colonIndex) &&
                                                 (bracketIndex == -1 || atIndex < bracketIndex);
        return depPath ? toLockfileV6DepPath(ref) : ref;
    }

    /**
     * The ref the port holds of a lockfile v6 ref: {@link #toLockfileV6Ref}'s inverse.
     */
    static String fromLockfileV6Ref(String v6Ref) {
        return v6Ref.startsWith("/") ? v6Ref.substring(1) : v6Ref;
    }

    // name@version whose name is a package name, one segment or a scope and one
    private static boolean isRegistryDepPath(String depPath) {
        int atIndex = depPath.indexOf('@', 1);
        if (atIndex == -1) {
            return false;
        }
        String name = depPath.substring(0, atIndex);
        if (name.indexOf(':') != -1) {
            return false;
        }
        int slashIndex = name.indexOf('/');
        if (name.charAt(0) == '@') {
            return slashIndex > 1 && name.indexOf('/', slashIndex + 1) == -1;
        }
        return slashIndex == -1;
    }
}
