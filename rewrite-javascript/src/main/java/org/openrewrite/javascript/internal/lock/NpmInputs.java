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
package org.openrewrite.javascript.internal.lock;

import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.LockFileRegeneration.InstallRoot;
import org.openrewrite.javascript.internal.LockFileRegeneration.Result;
import org.openrewrite.javascript.internal.lock.npm.NpmLockPrinter;
import org.openrewrite.javascript.internal.lock.npm.NpmLockRegenerator;
import org.openrewrite.javascript.internal.lock.npm.NpmLockRegenerator.Inputs;
import org.openrewrite.javascript.internal.lock.npm.NpmManifestRules;
import org.openrewrite.javascript.internal.lock.npm.NpmRelease;
import org.openrewrite.javascript.internal.lock.npm.NpmReleases;
import org.openrewrite.javascript.internal.lock.npm.Shrinkwrap;
import org.openrewrite.javascript.internal.lock.npm.YarnLock;
import org.openrewrite.javascript.internal.registry.NpmRegistryClient;
import org.openrewrite.javascript.internal.registry.RegistryTransport;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * npm's port: the host's registries as the user's config, the lock's directory's own .npmrc and the paths held there,
 * and the package.json files under each directory above the one npm runs in.
 */
final class NpmInputs implements Port {

    static final NpmInputs PORT = new NpmInputs();

    private NpmInputs() {
    }

    @Override
    public String lockFile() {
        return "package-lock.json";
    }

    @Override
    public boolean reads(String fileName) {
        return readsOnlyBesideLock(fileName);
    }

    @Override
    public boolean readsOnlyBesideLock(String fileName) {
        return ".npmrc".equals(fileName);
    }

    @Override
    public boolean writesBesideLock(String fileName) {
        return Shrinkwrap.writesBesideLock(fileName::equals);
    }

    @Override
    public @Nullable Object readBeside(String fileName, String text) {
        // Shrinkwrap#load keeps only the entries it parses
        return "yarn.lock".equals(fileName) ? YarnLock.Read.of(text) : null;
    }

    @Override
    public List<LockPrinter> printers(String written) {
        return Collections.singletonList(NpmLockPrinter.of(written));
    }

    @Override
    public Result regenerate(LockDirectory dir, HostInputs host, NpmRegistryClient client) {
        return regenerate(dir, host, client, false);
    }

    Result regenerate(LockDirectory dir, HostInputs host, NpmRegistryClient client,
                      boolean reconcileNpmPeerDependencies) {
        Inputs inputs;
        try {
            inputs = from(dir, host);
        } catch (CannotKnow e) {
            return Result.failure(LockOnlyInstall.cannotKnow(e));
        }
        NpmLockRegenerator regeneration = new NpmLockRegenerator(inputs,
                new NpmRegistryPackuments(host.transport(), client, RegistryTransport.environment(host.getSystem(),
                        "https_proxy", "http_proxy", "proxy", "no_proxy", "npm_config_https_proxy", "npm_config_proxy",
                        "npm_config_noproxy", "npm_config_ca", "npm_config_cafile", "npm_config_cert", "npm_config_key",
                        "npm_config_local_address", "npm_config_strict_ssl", "npm_config_offline",
                        "npm_config_fetch_timeout")));
        return reconcileNpmPeerDependencies ? regeneration.regenerateForUpdate() : regeneration.regenerate();
    }

    /**
     * As the npm release that built the LST, 11.17.0 where the host recorded none. With the host's registries as
     * npm's user config, its global and user npmrc; the marker's project npmrc (the repository root's) npm reads only
     * as the .npmrc where it installs there.
     *
     * @throws CannotKnow where the npm that built the LST is a release the engine does not reproduce
     */
    static Inputs from(LockDirectory dir, HostInputs host) {
        return Inputs.builder()
                .release(NpmReleases.installedAs(host.packageManagerVersion(PackageManager.Npm)))
                .lock(dir.getLock())
                .yarnLock(dir.file("yarn.lock"))
                .yarnLockRead((YarnLock.Read) dir.read("yarn.lock"))
                .npmrc(dir.file(".npmrc"))
                .userNpmrc(host.userNpmrcWithNetwork(HostInputs.GLOBAL_AND_USER))
                .paths(dir.getPaths())
                .directory(dir.getPaths() == null ? null : dir.getPath())
                .host(host.getHost())
                .now(host.getNow())
                .directoryName(dir.name())
                .manifests(manifests(dir))
                .runsIn(dir.getRunsIn())
                .parentTrees(parentTrees(dir))
                .build();
    }

    // every package.json the host read, by location from the lock's directory: a link leads to one outside it too
    private static Map<String, String> manifests(LockDirectory dir) {
        Map<String, String> manifests = new LinkedHashMap<>();
        for (Map.Entry<String, String> file : dir.getFiles().entrySet()) {
            String location = manifestLocation(file.getKey());
            if (location != null) {
                manifests.put(location, file.getValue());
            }
        }
        manifests.putAll(dir.getManifests());
        return manifests;
    }

    private static Map<String, Map<String, @Nullable String>> parentTrees(LockDirectory dir) {
        Map<String, Map<String, @Nullable String>> trees = new LinkedHashMap<>();
        Set<String> withManifest = dir.manifestsAbove(dir.getRunsIn()).keySet();
        String runsIn = dir.fromRoot(dir.getRunsIn());
        String[] segments = runsIn.isEmpty() ? new String[0] : runsIn.split("/");
        for (int depth = 1; depth <= segments.length; depth++) {
            String parent = dir.aboveRunsIn(depth);
            String seenFrom = String.join("/", Arrays.asList(segments).subList(segments.length - depth,
                    segments.length));
            if (!withManifest.contains(seenFrom) && !dir.holds(RootRelativePath.join(parent, "package.json"))) {
                continue;
            }
            Map<String, @Nullable String> tree = new LinkedHashMap<>();
            Set<String> held = dir.pathsUnder(parent);
            if (held != null) {
                for (String path : held) {
                    String location = manifestLocation(path);
                    if (location != null) {
                        tree.put(location, null);
                    }
                }
            }
            for (Map.Entry<String, String> file : dir.filesUnder(parent).entrySet()) {
                String location = manifestLocation(file.getKey());
                if (location != null) {
                    tree.put(location, file.getValue());
                }
            }
            tree.putAll(dir.manifestsUnder(parent));
            trees.put(seenFrom, tree);
        }
        return trees;
    }

    private static @Nullable String manifestLocation(String path) {
        if ("package.json".equals(path)) {
            return "";
        }
        return path.endsWith("/package.json") ? path.substring(0, path.length() - "/package.json".length()) : null;
    }

    /**
     * npm's walk from where it runs; it stops where npm writes a file no regeneration writes (Shrinkwrap's rules): its
     * lock as an npm-shrinkwrap.json, or the yarn.lock beside a lock the host does not hold.
     */
    @Override
    public ManifestRules manifestRules() {
        return NpmManifestRules.RULES;
    }

    @Override
    public InstallRoot installRoot(LockDirectory dir) {
        // the release from(...) installs as; the regeneration reports one the engine does not reproduce
        NpmRelease release;
        try {
            release = NpmReleases.installedAs(dir.packageManagerVersion(PackageManager.Npm));
        } catch (CannotKnow e) {
            return InstallRoot.STOPS_HERE;
        }
        InstallRoot walked = NpmLockRegenerator.installRoot(release, dir.getRunsIn(), dir.getManifests(),
                parentTrees(dir));
        String root = dir.aboveRunsIn(walked.getDepth());
        Predicate<String> holds = name -> dir.holds(RootRelativePath.join(root, name));
        boolean another = Shrinkwrap.readsShrinkwrap(release, holds) ||
                          Shrinkwrap.writesBesideLock(holds) && !holds.test("package-lock.json");
        return walked.isStopped() || !another ? walked :
                InstallRoot.stops(walked.getDepth(), InstallRoot.Stop.WRITES_ANOTHER_FILE);
    }
}
