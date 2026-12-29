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
import org.openrewrite.javascript.internal.lock.EcmaScript;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/engine.runtime.node-resolver (pnpm 11.2.2): a {@code node} dependency of
 * {@code runtime:} resolved from the Node.js release index and each release's SHASUMS256.txt.
 */
final class NodeRuntimeResolver {

    static final String DEFAULT_NODE_MIRROR_BASE_URL = "https://nodejs.org/download/release/";
    static final String UNOFFICIAL_NODE_MIRROR_BASE_URL = "https://unofficial-builds.nodejs.org/download/release/";

    private static final List<String> RELEASE_CHANNELS = Arrays.asList("nightly", "rc", "test", "v8-canary",
            "release");
    private static final Pattern STABLE = Pattern.compile("^\\d+\\.\\d+\\.\\d+$");
    private static final Pattern PRERELEASE_CHANNEL =
            Pattern.compile("^\\d+\\.\\d+\\.\\d+-(nightly|rc|test|v8-canary)");

    private NodeRuntimeResolver() {
    }

    /**
     * {@code resolveNodeRuntime}: null for any dependency but a {@code node} of {@code runtime:}.
     */
    static NpmResolver.@Nullable ResolveResult resolveNodeRuntime(RegistryMetadata fetch,
                                                                 ResolveDependencies.WantedDependency wantedDependency,
                                                                 ResolveDependencies.@Nullable InfoFromLockfile current,
                                                                 @Nullable String update,
                                                                 @Nullable Map<String, @Nullable Object> mirrors,
                                                                 @Nullable String hostOs, PnpmRelease release) {
        String bareSpecifier = wantedDependency.getBareSpecifier();
        if (!"node".equals(wantedDependency.getAlias()) || bareSpecifier == null ||
            !bareSpecifier.startsWith("runtime:")) {
            return null;
        }
        NpmResolver.ResolveResult result = new NpmResolver.ResolveResult();
        result.resolvedVia = "nodejs.org";
        if (current != null && current.getResolution() != null && update == null &&
            (lockedOnReleaseChannel(current.getVersion(), bareSpecifier, release) ||
             !release.keepsALockedRuntimeInItsRange())) {
            result.id = current.getPkgId();
            result.resolution = current.getResolution();
            return result;
        }
        String versionSpec = runtimeSpec(bareSpecifier.substring("runtime:".length()), release);
        String[] parsed = parseNodeSpecifier(versionSpec, release);
        String nodeMirrorBaseUrl = getNodeMirror(mirrors, parsed[0]);
        String version = resolveNodeVersion(fetch, parsed[1], nodeMirrorBaseUrl, release);
        if (version == null) {
            throw new PnpmError("NODEJS_VERSION_NOT_FOUND", "Could not find a Node.js version that satisfies " +
                                                            versionSpec);
        }
        List<Object> variants = readNodeAssets(fetch, nodeMirrorBaseUrl, version,
                "release".equals(parsed[0]) && release.verifiesTheNodeShasumsSignature(), release);
        // from 11.8.0 the saved range keeps the ^ or ~ of the specifier it replaces, else pins the version
        // (PnpmRelease#keepsARuntimeSpecifiersRangeOperator); before, ^ unless the specifier was the version
        String caret = version.equals(versionSpec) ? version : "^" + version;
        String kept = createNodeRuntimeVersionSpec(versionSpec, version, wantedDependency.getPrevSpecifier(),
                release);
        String range = caret.equals(kept) || !release.keepsARuntimeSpecifiersRangeOperator() ? caret : kept;
        result.id = "node@runtime:" + version;
        result.normalizedBareSpecifier = "runtime:" + range;
        Map<String, @Nullable Object> manifest = new LinkedHashMap<>();
        manifest.put("name", "node");
        manifest.put("version", version);
        manifest.put("bin", nodeBins(hostOs));
        result.manifest = manifest;
        result.resolution.put("type", "variations");
        result.resolution.put("variants", variants);
        return result;
    }

    // lockedOnReleaseChannel (11.28.12)
    private static boolean lockedOnReleaseChannel(@Nullable String lockedVersion, String bareSpecifier,
                                                  PnpmRelease release) {
        if (lockedVersion == null) {
            return true;
        }
        String lockedChannel = parseNodeSpecifier(lockedVersion, release)[0];
        return "release".equals(lockedChannel) || lockedChannel.equals(parseNodeSpecifier(runtimeSpec(
                bareSpecifier.substring("runtime:".length()), release), release)[0]);
    }

    /**
     * A runtime's version specifier as {@code release} takes it: from 11.9.0 trimmed, a blank one {@code latest}
     * (normalizeRuntimeSpec, of which the node, bun and deno resolvers each hold a copy,
     * {@link PnpmRelease#trimsRuntimeVersions}); before, as written, asked where the two differ.
     */
    static String runtimeSpec(String versionSpec, PnpmRelease release) {
        String trimmed = EcmaScript.trim(versionSpec);
        String normalized = trimmed.isEmpty() ? "latest" : trimmed;
        return normalized.equals(versionSpec) || !release.trimsRuntimeVersions() ? versionSpec : normalized;
    }

    // createNodeRuntimeVersionSpec (11.8.0)
    private static String createNodeRuntimeVersionSpec(String versionSpec, String resolvedVersion,
                                                       @Nullable String prevSpecifier, PnpmRelease release) {
        List<Object> prerelease = NodeSemver.valid(resolvedVersion, NodeSemver.Options.DEFAULT) == null ? null :
                NodeSemver.prerelease(resolvedVersion, NodeSemver.Options.DEFAULT);
        if (resolvedVersion.equals(versionSpec) || prerelease != null && !prerelease.isEmpty()) {
            return resolvedVersion;
        }
        String source = prevSpecifier != null && prevSpecifier.startsWith("runtime:") ?
                prevSpecifier.substring("runtime:".length()) : versionSpec;
        String spec = source.contains("/") ? source.split("/", -1)[1] : source;
        if ((spec.startsWith("^") || spec.startsWith("~")) && resolvedVersion.equals(stripLeadingV(versionSpec)) &&
            release.stripsTheLeadingVOfANodeVersion()) {
            return resolvedVersion;
        }
        if (spec.startsWith("^")) {
            return "^" + resolvedVersion;
        }
        if (spec.startsWith("~")) {
            return "~" + resolvedVersion;
        }
        return resolvedVersion;
    }

    private static List<Object> readNodeAssets(RegistryMetadata fetch, String nodeMirrorBaseUrl, String version,
                                               boolean verifySignature, PnpmRelease release) {
        if (verifySignature && !DEFAULT_NODE_MIRROR_BASE_URL.equals(nodeMirrorBaseUrl)) {
            // fetchVerifiedNodeShasums: SHASUMS256.txt and its .sig at once, a failed fetch named by its HTTP status,
            // and the signature checked against the Node.js release keys pnpm holds. The release's own SHASUMS256.txt
            // on nodejs.org is signed by one of them; what another mirror serves, the inputs do not say
            throw new CannotKnow("whether " + nodeMirrorBaseUrl + "v" + version + "/SHASUMS256.txt.sig is the " +
                                 "signature of a Node.js release key");
        }
        String shasumsUrl = nodeMirrorBaseUrl + "v" + version + "/SHASUMS256.txt";
        if (verifySignature && fetch.document(shasumsUrl) == null) {
            throw new CannotKnow("the HTTP status " + shasumsUrl + " answers with, which pnpm names where it cannot " +
                                 "verify the Node.js download");
        }
        List<Object> assets = readNodeAssetsFromMirror(fetch, nodeMirrorBaseUrl, version, false, release);
        if (DEFAULT_NODE_MIRROR_BASE_URL.equals(nodeMirrorBaseUrl)) {
            String muslShasumsUrl = UNOFFICIAL_NODE_MIRROR_BASE_URL + "v" + version + "/SHASUMS256.txt";
            if (release.leavesOutMuslAssetsOnlyOnA404() && fetch.document(muslShasumsUrl) == null) {
                throw new CannotKnow("the HTTP status " + muslShasumsUrl + " answers with, which leaves the musl " +
                                     "assets out only where it is 404");
            }
            try {
                assets.addAll(readNodeAssetsFromMirror(fetch, UNOFFICIAL_NODE_MIRROR_BASE_URL, version, true,
                        release));
            } catch (PnpmError e) {
                // musl builds are missing for some releases
            }
        }
        return assets;
    }

    private static List<Object> readNodeAssetsFromMirror(RegistryMetadata fetch, String nodeMirrorBaseUrl,
                                                         String version, boolean muslOnly, PnpmRelease release) {
        String integritiesFileUrl = nodeMirrorBaseUrl + "v" + version + "/SHASUMS256.txt";
        Pattern pattern = Pattern.compile("^node-v" + Pattern.quote(version) +
                                          "-([^-.]+)-([^.-]+)(-musl)?\\.(?:tar\\.gz|zip)$");
        List<Object> assets = new ArrayList<>();
        for (ShasumsFile.Item item : ShasumsFile.fetchShasumsFile(fetch, integritiesFileUrl)) {
            String fileName = item.getFileName() == null ? "undefined" : item.getFileName();
            Matcher match = pattern.matcher(fileName);
            if (!match.matches()) {
                continue;
            }
            String platform = match.group(1);
            String arch = match.group(2);
            if ("win".equals(platform)) {
                platform = "win32";
            }
            boolean isMusl = match.group(3) != null;
            if (muslOnly && !isMusl) {
                continue;
            }
            boolean windows = "win32".equals(platform);
            String basename = "node-v" + version + "-" + (windows ? "win" : platform) + "-" +
                              getNormalizedArch(platform, arch, version, release) + (isMusl ? "-musl" : "");
            String extname = windows ? ".zip" : ".tar.gz";
            Map<String, @Nullable Object> resolution = new LinkedHashMap<>();
            resolution.put("type", "binary");
            resolution.put("archive", ".zip".equals(extname) ? "zip" : "tarball");
            resolution.put("bin", nodeBins(platform));
            resolution.put("integrity", item.getIntegrity());
            resolution.put("url", nodeMirrorBaseUrl + "v" + version + "/" + basename + extname);
            if (".zip".equals(extname)) {
                resolution.put("prefix", basename);
            }
            Map<String, @Nullable Object> target = new LinkedHashMap<>();
            target.put("os", platform);
            target.put("cpu", arch);
            if (isMusl) {
                target.put("libc", "musl");
            }
            List<Object> targets = new ArrayList<>();
            targets.add(target);
            if (release.targetsArm64WithAnOlderX64NodeAsset() && "x64".equals(arch)) {
                int nodeMajorVersion = nodeMajorVersion(version);
                if ("darwin".equals(platform) && nodeMajorVersion < 16 ||
                    "win32".equals(platform) && nodeMajorVersion < 20) {
                    Map<String, @Nullable Object> arm64 = new LinkedHashMap<>();
                    arm64.put("os", platform);
                    arm64.put("cpu", "arm64");
                    targets.add(arm64);
                }
            }
            Map<String, @Nullable Object> asset = new LinkedHashMap<>();
            asset.put("targets", targets);
            asset.put("resolution", resolution);
            assets.add(asset);
        }
        return assets;
    }

    private static @Nullable String resolveNodeVersion(RegistryMetadata fetch, String versionSpec,
                                                       String nodeMirrorBaseUrl, PnpmRelease release) {
        String url = nodeMirrorBaseUrl + "index.json";
        String index = fetch.document(url);
        Object parsed = index == null ? null : Manifests.parseValue(index, url);
        if (!(parsed instanceof List)) {
            throw new JsError(JsError.ERROR, "the Node.js release index " + url + " is not a JSON array");
        }
        List<String> all = new ArrayList<>();
        List<Object> lts = new ArrayList<>();
        for (Object entry : (List<?>) parsed) {
            Map<String, @Nullable Object> indexEntry = ResolveDependencies.asMap(entry);
            all.add(Js.string(indexEntry.get("version")).substring(1));
            lts.add(indexEntry.get("lts"));
        }
        // from 11.9.0 the specifier after a release channel is trimmed too
        versionSpec = runtimeSpec(versionSpec, release);
        if ("latest".equals(versionSpec)) {
            return latestVersion(all, release);
        }
        List<String> versions = new ArrayList<>();
        String versionRange = versionSpec;
        String selector = Verification.versionSelectorType(versionSpec, release);
        if ("lts".equals(versionSpec) || "tag".equals(selector)) {
            for (int i = 0; i < all.size(); i++) {
                Object l = lts.get(i);
                boolean wanted = "lts".equals(versionSpec) ? !Boolean.FALSE.equals(l) :
                        l instanceof String && ((String) l).toLowerCase().equals(versionSpec.toLowerCase());
                if (wanted) {
                    versions.add(all.get(i));
                }
            }
            versionRange = "*";
        } else {
            versions.addAll(all);
        }
        return maxSatisfyingVersion(versions, versionRange, release);
    }

    private static @Nullable String latestVersion(List<String> versions, PnpmRelease release) {
        String first = versions.isEmpty() ? null : versions.get(0);
        String stable = first;
        for (String version : versions) {
            if (NodeSemver.valid(version, NodeSemver.Options.DEFAULT) != null &&
                NodeSemver.prerelease(version, NodeSemver.Options.DEFAULT) == null) {
                stable = version;
                break;
            }
        }
        return Objects.equals(first, stable) || release.takesTheFirstStableNodeReleaseAsTheLatest() ? stable : first;
    }

    private static @Nullable String maxSatisfyingVersion(List<String> versions, String range, PnpmRelease release) {
        String highest = maxSatisfying(versions, range, release);
        if (highest == null || prereleaseOf(highest) == null) {
            return highest;
        }
        List<String> stableVersions = new ArrayList<>();
        for (String version : versions) {
            if (prereleaseOf(version) == null) {
                stableVersions.add(version);
            }
        }
        String stable = maxSatisfying(stableVersions, range, release);
        return stable != null && release.prefersAStableNodeReleaseInARange() ? stable : highest;
    }

    private static @Nullable String maxSatisfying(List<String> versions, String range, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.maxSatisfying(versions, range,
                NodeSemver.Options.LOOSE_INCLUDE_PRERELEASE.release(semver)));
    }

    private static @Nullable List<Object> prereleaseOf(String version) {
        return NodeSemver.prerelease(version, NodeSemver.Options.LOOSE_INCLUDE_PRERELEASE);
    }

    private static final Pattern LEADING_V = Pattern.compile("^[vV](?=\\d)");

    static String stripLeadingV(String value) {
        return value.toLowerCase(Locale.ROOT).startsWith("v8-canary") ? value :
                LEADING_V.matcher(value).replaceFirst("");
    }

    static String[] parseNodeSpecifier(String specifier) {
        return parseNodeSpecifier(specifier, PnpmRelease.PORTED);
    }

    /**
     * parseNodeSpecifier.ts: the release channel and the version specifier; from 11.28.13 of a version without its
     * leading {@code v} ({@link PnpmRelease#stripsTheLeadingVOfANodeVersion}).
     */
    static String[] parseNodeSpecifier(String specifier, PnpmRelease release) {
        int slash = specifier.indexOf('/') + 1;
        String stripped = specifier.substring(0, slash) + stripLeadingV(specifier.substring(slash));
        if (!stripped.equals(specifier) && release.stripsTheLeadingVOfANodeVersion()) {
            specifier = stripped;
        }
        if (specifier.contains("/")) {
            String[] parts = specifier.split("/", -1);
            if (!RELEASE_CHANNELS.contains(parts[0])) {
                throw new PnpmError("INVALID_NODE_RELEASE_CHANNEL", "\"" + parts[0] +
                                                                    "\" is not a valid Node.js release channel");
            }
            return new String[]{parts[0], parts[1]};
        }
        Matcher prerelease = PRERELEASE_CHANNEL.matcher(specifier);
        if (prerelease.find()) {
            return new String[]{prerelease.group(1), specifier};
        }
        if (STABLE.matcher(specifier).matches()) {
            return new String[]{"release", specifier};
        }
        if (RELEASE_CHANNELS.contains(specifier)) {
            return new String[]{specifier, "latest"};
        }
        if ("lts".equals(specifier) || "latest".equals(specifier)) {
            return new String[]{"release", specifier};
        }
        return new String[]{"release", specifier};
    }

    static String getNodeMirror(@Nullable Map<String, @Nullable Object> mirrors, String releaseChannel) {
        Object mirror = mirrors == null ? null : mirrors.get(releaseChannel);
        String nodeMirror = mirror != null ? Js.string(mirror) : "https://nodejs.org/download/" + releaseChannel + "/";
        return nodeMirror.endsWith("/") ? nodeMirror : nodeMirror + "/";
    }

    static String getNormalizedArch(String platform, String arch, String nodeVersion, PnpmRelease release) {
        String major = nodeVersion.split("\\.", -1)[0];
        if ("arm64".equals(arch) && major.matches("\\d+") &&
            ("darwin".equals(platform) && Integer.parseInt(major) < 16 ||
             "win32".equals(platform) && Integer.parseInt(major) < 20 &&
             release.targetsArm64WithAnOlderX64NodeAsset())) {
            return "x64";
        }
        if ("win32".equals(platform) && "ia32".equals(arch)) {
            return "x86";
        }
        if ("arm".equals(arch)) {
            return "armv7l";
        }
        return arch;
    }

    // +version.split('.')[0], NaN failing every comparison
    private static int nodeMajorVersion(String version) {
        String major = version.split("\\.", -1)[0];
        return major.matches("\\d+") ? Integer.parseInt(major) : Integer.MAX_VALUE;
    }

    private static Map<String, @Nullable Object> nodeBins(@Nullable String platform) {
        Map<String, @Nullable Object> bins = new LinkedHashMap<>();
        bins.put("node", "win32".equals(platform) ? "node.exe" : "bin/node");
        return bins;
    }
}
