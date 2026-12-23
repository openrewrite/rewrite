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
import org.openrewrite.javascript.internal.lock.JsYaml;
import org.openrewrite.javascript.internal.lock.Spec;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Locale;
import java.util.Set;

/**
 * The bounded pnpm 10 profile: registry dependencies, linked workspaces and catalogs. The 10.x modules predate
 * the port's patch format, runtime and config dependency handling, and parts of workspace resolution. Those inputs
 * remain cannot-know until their own upstream paths have been ported and recorded. The pnpm 9 releases share it, and
 * also leave out what pnpm 9 reads otherwise: the package manager settings, NODE_ENV and COREPACK_ENABLE_STRICT,
 * a lockfile v6 and a lock of injected workspace packages. Before 9.5.0 it leaves out catalogs, and before 9.3.0
 * peers-suffix-max-length, which those releases do not read. pnpm 8 reads its own lockfile v6, and the profile leaves
 * out the locks and dependencies whose v6 form the port does not hold: a lockfile v5, a {@code '6.1'} lock before
 * 8.6.0, a key that is no registry package's or with a {@code _} or nested peer suffix, merge conflicts, injected
 * dependencies, and an {@code npm:} alias under a scope with its own registry.
 */
final class Pnpm10Profile {
    private Pnpm10Profile() {
    }

    static void requireSupported(PnpmLockRegenerator.Inputs inputs, PnpmRelease release) {
        String unsupported = unsupported(inputs, release);
        if (unsupported != null) {
            throw new CannotKnow(unsupported);
        }
    }

    static @Nullable String unsupported(PnpmLockRegenerator.Inputs inputs, PnpmRelease release) {
        try {
            return classify(inputs, release);
        } catch (PnpmError | JsYaml.YamlException invalid) {
            // Invalid input is left to the upstream reader's own failure, not classified as a supported feature.
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static @Nullable String classify(PnpmLockRegenerator.Inputs inputs, PnpmRelease release) {
        if (release.atLeast(11, 0, 0)) {
            return null;
        }
        if (inputs.getEnv() != null) {
            for (Map.Entry<String, String> env : inputs.getEnv().entrySet()) {
                String key = env.getKey().toLowerCase(Locale.ROOT);
                if ((key.startsWith("npm_config_") || key.startsWith("pnpm_config_")) &&
                    !key.endsWith("userconfig") && !key.endsWith("npmrc_auth_file") &&
                    !(key.equals("pnpm_config_minimum_release_age") && "0".equals(env.getValue()))) {
                    return reason(release, "environment configuration " + env.getKey());
                }
                // npm-conf 2 defaults production from NODE_ENV, and package-manager-strict from COREPACK_ENABLE_STRICT
                if (!release.managesPackageManagerVersionsByDefault() &&
                    ("COREPACK_ENABLE_STRICT".equals(env.getKey()) ||
                     "NODE_ENV".equals(env.getKey()) && "production".equals(env.getValue()))) {
                    return reason(release, "environment configuration " + env.getKey());
                }
            }
        }
        for (Map.Entry<String, String> entry : inputs.getManifests().entrySet()) {
            Map<String, @Nullable Object> manifest = Manifests.parse(entry.getValue(), entry.getKey());
            for (String field : Arrays.asList("engines", "devEngines")) {
                Object engines = manifest.get(field);
                if (engines instanceof Map && (((Map<?, ?>) engines).containsKey("runtime") ||
                    "devEngines".equals(field) && ((Map<?, ?>) engines).containsKey("packageManager"))) {
                    return reason(release, field + " runtime or package manager fields");
                }
            }
            if (entry.getKey().isEmpty()) {
                String switching = packageManagerSwitch(manifest.get("packageManager"), release);
                if (switching != null) {
                    return switching;
                }
            }
            // before 9.7.0 reading each project's manifest splits its packageManager, which fails on no string
            Object packageManager = manifest.get("packageManager");
            if (!release.parsesThePackageManagerInGetConfig() && Js.truthy(packageManager) &&
                !(packageManager instanceof String)) {
                return reason(release, "a packageManager that is no string");
            }
            // before 9.2.0 reading a workspace project's manifest splits a packageManager of pnpm without a version,
            // which fails (PnpmRelease#comparesThePinnedPnpmVersionOnlyUnderStrictVersion); Main reads the root's
            if (!release.comparesThePinnedPnpmVersionOnlyUnderStrictVersion() && !entry.getKey().isEmpty() &&
                "pnpm".equals(packageManager)) {
                return reason(release, "a workspace project's packageManager of pnpm without a version");
            }
            Object pnpm = manifest.get("pnpm");
            if (pnpm instanceof Map) {
                if (Js.jsonStringify(pnpm).contains("${")) {
                    return reason(release, "environment placeholders in manifest settings");
                }
                Object overrides = ((Map<?, ?>) pnpm).get("overrides");
                if (!release.resolvesCatalogsInOverrides() && overrides instanceof Map) {
                    for (Object value : ((Map<?, ?>) overrides).values()) {
                        if (value instanceof String && ((String) value).startsWith("catalog:")) {
                            return reason(release, "an override to a catalog, which pnpm " + release +
                                                   " takes to the npm resolver");
                        }
                    }
                }
                String unsupported = settings((Map<String, @Nullable Object>) pnpm, release);
                if (unsupported != null) {
                    return unsupported;
                }
            }
            for (String field : Arrays.asList("dependencies", "devDependencies", "optionalDependencies",
                    "peerDependencies")) {
                Object deps = manifest.get(field);
                if (deps instanceof Map) {
                    for (Object spec : ((Map<?, ?>) deps).values()) {
                        if (!release.readsCatalogs() && spec instanceof String &&
                            ((String) spec).startsWith("catalog:")) {
                            return reason(release, "a catalog: dependency, which pnpm " + release +
                                                   " takes to the resolvers");
                        }
                        if (spec instanceof String && unsupportedSpecifier((String) spec)) {
                            return reason(release, "dependency protocol " + spec);
                        }
                    }
                }
            }
        }
        for (Map.Entry<String, String> file : inputs.getFiles().entrySet()) {
            if (file.getKey().endsWith("pnpm-workspace.yaml")) {
                if (file.getValue().contains("${")) {
                    return reason(release, "environment placeholders in workspace settings");
                }
                Object workspace = JsYaml.load(file.getValue());
                if (workspace instanceof Map) {
                    String unsupported = settings((Map<String, @Nullable Object>) workspace, release);
                    if (unsupported == null) {
                        unsupported = policy(((Map<?, ?>) workspace).get("minimumReleaseAge"),
                                ((Map<?, ?>) workspace).get("trustPolicy"), release);
                    }
                    if (unsupported != null) {
                        return unsupported;
                    }
                    if (!release.readsCatalogs() && (((Map<?, ?>) workspace).containsKey("catalog") ||
                                                     ((Map<?, ?>) workspace).containsKey("catalogs"))) {
                        return reason(release, "workspace catalogs, which pnpm " + release + " does not read");
                    }
                    Object packages = ((Map<?, ?>) workspace).get("packages");
                    if (packages instanceof Iterable) {
                        for (Object pattern : (Iterable<?>) packages) {
                            if (pattern instanceof String) {
                                String glob = (String) pattern;
                                for (char c : new char[]{'{', '}', '(', ')', '[', ']'}) {
                                    if (glob.indexOf(c) >= 0) {
                                        return reason(release, "workspace patterns with braces, brackets or extglobs");
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (file.getKey().endsWith(".npmrc")) {
                if (file.getValue().contains("${")) {
                    return reason(release, "environment placeholders in .npmrc");
                }
                // Advanced .npmrc settings use npm-conf/nopt in pnpm 10, rather than pnpm 11's schema parser.
                for (String line : file.getValue().split("\n")) {
                    String[] pair = line.trim().split("=", 2);
                    String key = pair[0].trim();
                    String unsupported = pair.length < 2 ? null : policy(
                            "minimum-release-age".equals(key) ? pair[1].trim() : null,
                            "trust-policy".equals(key) ? pair[1].trim() : null, release);
                    if (unsupported != null) {
                        return unsupported;
                    }
                    if (Arrays.asList("shared-workspace-lockfile", "global", "pnpmfile", "pnpmfiles",
                            "use-node-version", "node-version", "resolution-mode", "inject-workspace-packages",
                            "dedupe-peers").contains(key)) {
                        return reason(release, "advanced .npmrc setting " + key);
                    }
                    // the file npm-conf then loads as the user's or global config is no input
                    // (PnpmRelease#loadsTheUserAndGlobalConfigFromTrustedSettings)
                    if (!release.managesPackageManagerVersionsByDefault() &&
                        Arrays.asList("manage-package-manager-versions", "package-manager-strict",
                                "package-manager-strict-version").contains(key)) {
                        return reason(release, "advanced .npmrc setting " + key);
                    }
                    if ("peers-suffix-max-length".equals(key) &&
                        !release.shortensAPeersSuffixLongerThanItsMaxLength()) {
                        return reason(release, "peers-suffix-max-length, a setting pnpm " + release + " does not have");
                    }
                    if (Arrays.asList("userconfig", "globalconfig", "prefix").contains(key) &&
                        !release.loadsTheUserAndGlobalConfigFromTrustedSettings()) {
                        String loaded = "userconfig".equals(key) ? "user's" : "global";
                        return reason(release, "a project .npmrc naming " + key + ", which names the file loaded " +
                                               "as the " + loaded + " config");
                    }
                }
            }
        }
        String pnpmfile = pnpmfile(inputs, release);
        if (pnpmfile != null) {
            return pnpmfile;
        }
        if (!release.readsALockfileV9()) {
            String unsupported = lockfileV6Dependencies(inputs, release);
            if (unsupported != null) {
                return unsupported;
            }
        }
        String lock = inputs.getLock();
        if (lock != null) {
            if (lock.contains("\n---\n") || lock.startsWith("---\n")) {
                return reason(release, "environment lock documents");
            }
            if (!release.readsALockfileV9() && LockfileReader.isDiff(lock)) {
                return reason(release, "a lock with merge conflicts, whose sides pnpm " + release + " merges in " +
                                       "its own lockfile v5 form");
            }
            Object raw = JsYaml.load(lock);
            if (raw instanceof Map) {
                Map<?, ?> object = (Map<?, ?>) raw;
                if (object.containsKey("patchedDependencies") || object.containsKey("configDependencies")) {
                    return reason(release, "patches or config dependencies in the lock");
                }
                if (!release.readsALockfileV9()) {
                    String unsupported = lockfileV6(object, release);
                    if (unsupported != null) {
                        return unsupported;
                    }
                } else if (release.convertsALockfileV6() &&
                           (String.valueOf(object.get("lockfileVersion")).startsWith("6") ||
                            !object.containsKey("importers"))) {
                    return reason(release, "a lockfile v6 or a lock without importers, which pnpm " + release +
                                           " converts");
                }
                if (!release.readsCatalogs() && object.containsKey("catalogs")) {
                    return reason(release, "a lock of catalogs, which pnpm " + release + " does not read");
                }
                Object settings = object.get("settings");
                if (!release.shortensAPeersSuffixLongerThanItsMaxLength() && settings instanceof Map &&
                    ((Map<?, ?>) settings).containsKey("peersSuffixMaxLength")) {
                    return reason(release, "a lock of peersSuffixMaxLength, a setting pnpm " + release +
                                           " does not have");
                }
                if (!release.checksTheLockInjectWorkspacePackagesSetting() && settings instanceof Map &&
                    Js.truthy(((Map<?, ?>) settings).get("injectWorkspacePackages"))) {
                    return reason(release, "a lock of injected workspace packages, a setting pnpm " + release +
                                           " does not have");
                }
                Object packages = object.get("packages");
                if (packages instanceof Map) {
                    for (Object pkg : ((Map<?, ?>) packages).values()) {
                        if (pkg instanceof Map) {
                            Object resolution = ((Map<?, ?>) pkg).get("resolution");
                            if (resolution instanceof Map && (((Map<?, ?>) resolution).containsKey("type") ||
                                ((Map<?, ?>) resolution).containsKey("repo") ||
                                ((Map<?, ?>) resolution).containsKey("commit"))) {
                                return reason(release, "non-registry locked packages");
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    // a lock pnpm 8 reads in a form the port does not hold; a lockfile v9 it ignores
    private static @Nullable String lockfileV6(Map<?, ?> lock, PnpmRelease release) {
        Object lockfileVersion = lock.get("lockfileVersion");
        if (lockfileVersion == null) {
            return null;
        }
        String version = Js.string(lockfileVersion);
        if (version.startsWith("5.") || version.endsWith("-inlineSpecifiers")) {
            return reason(release, "a lockfile v5, which pnpm " + release + " reads in its own form");
        }
        if (!(lockfileVersion instanceof String)) {
            return reason(release, "a lockfileVersion that is no string");
        }
        if (!version.startsWith("6.")) {
            return null;
        }
        if (Js.toNumber(version) != 6 && !release.revertsTheDepPathsOfALockfileV61()) {
            return reason(release, "a lockfile " + version + ", whose dep paths pnpm " + release + " keeps in the " +
                                   "lockfile v6 form");
        }
        Object packages = lock.get("packages");
        if (packages instanceof Map) {
            for (Object key : ((Map<?, ?>) packages).keySet()) {
                String depPath = String.valueOf(key);
                if (!depPath.startsWith("/")) {
                    return reason(release, "a lockfile v6 key that is no registry package's (" + depPath + ")");
                }
                int versionAt = depPath.indexOf('@', 2);
                if (versionAt != -1 && depPath.lastIndexOf('(', versionAt) != -1 &&
                    !release.readsAParenthesisInALockedPackageName()) {
                    return reason(release, "a lockfile v6 key whose package name has a parenthesis, which pnpm " +
                                           release + " takes for an invalid dependency path (" + depPath + ")");
                }
                int suffixAt = versionAt == -1 ? -1 : depPath.indexOf('(', versionAt);
                String pkgVersion = versionAt == -1 ? "" :
                        depPath.substring(versionAt, suffixAt == -1 ? depPath.length() : suffixAt);
                if (pkgVersion.indexOf('_') != -1 || depPath.contains("))")) {
                    return reason(release, "a lockfile v6 key of a peer suffix pnpm " + release + " does not " +
                                           "write (" + depPath + ")");
                }
            }
        }
        return null;
    }

    // the dependencies whose lockfile v6 keys pnpm 8 writes otherwise than by their name and version
    private static @Nullable String lockfileV6Dependencies(PnpmLockRegenerator.Inputs inputs, PnpmRelease release) {
        Set<String> scopesWithARegistry = new HashSet<>();
        String npmrc = inputs.getFiles().get(".npmrc");
        if (npmrc != null) {
            for (String line : npmrc.split("\n")) {
                String key = line.trim().split("=", 2)[0].trim();
                if (key.startsWith("@") && key.endsWith(":registry")) {
                    scopesWithARegistry.add(key.substring(0, key.length() - ":registry".length()));
                }
            }
        }
        for (Map.Entry<String, String> entry : inputs.getManifests().entrySet()) {
            Map<String, @Nullable Object> manifest = Manifests.parse(entry.getValue(), entry.getKey());
            Object dependenciesMeta = manifest.get("dependenciesMeta");
            if (dependenciesMeta instanceof Map) {
                for (Object meta : ((Map<?, ?>) dependenciesMeta).values()) {
                    if (meta instanceof Map && Js.truthy(((Map<?, ?>) meta).get("injected"))) {
                        return reason(release, "injected dependencies, whose lockfile v6 snapshots pnpm " + release +
                                               " keys by their directory");
                    }
                }
            }
            for (String field : Arrays.asList("dependencies", "devDependencies", "optionalDependencies")) {
                Object deps = manifest.get(field);
                if (!(deps instanceof Map)) {
                    continue;
                }
                for (Map.Entry<?, ?> dep : ((Map<?, ?>) deps).entrySet()) {
                    String alias = String.valueOf(dep.getKey());
                    if (!(dep.getValue() instanceof String) || !((String) dep.getValue()).startsWith("npm:") ||
                        !alias.startsWith("@") || alias.indexOf('/') == -1) {
                        continue;
                    }
                    String scope = alias.substring(0, alias.indexOf('/'));
                    if (scopesWithARegistry.contains(scope) &&
                        !((String) dep.getValue()).startsWith("npm:" + scope + "/")) {
                        return reason(release, "an npm: alias under a scope with its own registry, whose package " +
                                               "pnpm " + release + " keys by that registry's host");
                    }
                }
            }
        }
        return null;
    }

    // the release age and trust rules pnpm 10.16.0 to 10.32.x change (PnpmRelease#readsAReleaseAgeThePortDoesNot,
    // PnpmRelease#readsATrustPolicyThePortDoesNot)
    private static @Nullable String policy(@Nullable Object minimumReleaseAge, @Nullable Object trustPolicy,
                                           PnpmRelease release) {
        if (minimumReleaseAge != null && Js.toNumber(minimumReleaseAge) != 0 &&
            release.readsAReleaseAgeThePortDoesNot()) {
            return reason(release, "minimumReleaseAge, whose rules changed six times from 10.16.0 to 10.32.x");
        }
        if ("no-downgrade".equals(trustPolicy) && release.readsATrustPolicyThePortDoesNot()) {
            return reason(release, "trustPolicy no-downgrade, whose rules changed five times from 10.21.0 to 10.32.x");
        }
        return null;
    }

    private static @Nullable String settings(Map<String, @Nullable Object> settings, PnpmRelease release) {
        for (String field : Arrays.asList("patchedDependencies", "configDependencies", "packageConfigs",
                "useNodeVersion", "nodeVersion", "runtimeOnFail", "pnpmfile", "pnpmfiles", "globalPnpmfile",
                "resolutionMode", "virtualStoreOnly")) {
            if (settings.containsKey(field)) {
                return reason(release, "setting " + field);
            }
        }
        for (String field : Arrays.asList("sharedWorkspaceLockfile", "enableModulesDir")) {
            if (Boolean.FALSE.equals(settings.get(field))) {
                return reason(release, "setting " + field + "=false");
            }
        }
        for (String field : Arrays.asList("injectWorkspacePackages", "dedupePeers", "global")) {
            if (Js.truthy(settings.get(field))) {
                return reason(release, "setting " + field);
            }
        }
        if (release.writesRequiresBuild() && settings.containsKey("onlyBuiltDependenciesFile")) {
            return reason(release, "setting onlyBuiltDependenciesFile, which lets pnpm " + release + " build " +
                                   "every package it records");
        }
        return null;
    }

    static boolean unsupportedSpecifier(String specifier) {
        if (specifier.startsWith("workspace:") || specifier.startsWith("catalog:") || specifier.startsWith("link:")) {
            return false;
        }
        try {
            // npm-package-arg also recognizes protocol-less hosted git and filesystem specs. Registry aliases
            // must be parsed rather than rejected by their slash (npm:@scope/package@range).
            return !Spec.resolve("dependency", specifier, "/", Spec.Release.PNPM_2_0_0).isRegistry();
        } catch (IllegalArgumentException invalid) {
            return true;
        }
    }

    // the default pnpmfile, whose hooks pnpm runs but where ignorePnpmfile is set where the release reads it:
    // .npmrc, or pnpm-workspace.yaml from 10.6.0 (PnpmRelease#readsEverySettingFromTheWorkspaceManifest)
    private static @Nullable String pnpmfile(PnpmLockRegenerator.Inputs inputs, PnpmRelease release) {
        String found = null;
        for (String name : new String[]{".pnpmfile.cjs", ".pnpmfile.mjs"}) {
            if (inputs.getFiles().containsKey(name)) {
                found = name;
                break;
            }
        }
        if (found == null) {
            return null;
        }
        String npmrc = inputs.getFiles().get(".npmrc");
        if (npmrc != null) {
            for (String line : npmrc.split("\n")) {
                String[] pair = line.trim().split("=", 2);
                if (pair.length == 2 && "ignore-pnpmfile".equals(pair[0].trim()) && "true".equals(pair[1].trim())) {
                    return null;
                }
            }
        }
        String workspaceManifest = inputs.getFiles().get("pnpm-workspace.yaml");
        if (workspaceManifest != null && release.readsEverySettingFromTheWorkspaceManifest()) {
            Object workspace = JsYaml.load(workspaceManifest);
            if (workspace instanceof Map && Boolean.TRUE.equals(((Map<?, ?>) workspace).get("ignorePnpmfile"))) {
                return null;
            }
        }
        return reason(release, "the hooks of " + found);
    }

    // switchCliVersion switches to a version that is not clean, as semver.valid cleans it from 10.2.1
    // (pnpm/pnpm#9049), which the engine does not follow; from 10.4.0 the running release installs
    private static @Nullable String packageManagerSwitch(@Nullable Object packageManager, PnpmRelease release) {
        if (!(packageManager instanceof String) || !((String) packageManager).startsWith("pnpm@") ||
            !release.managesPackageManagerVersionsByDefault() ||
            release.keepsTheRunningReleaseForAPackageManagerVersionThatIsNotClean()) {
            return null;
        }
        String version = ((String) packageManager).substring("pnpm@".length()).split("\\+", 2)[0];
        String clean = release.underSemver(semver -> NodeSemver.valid(version,
                NodeSemver.Options.DEFAULT.release(semver)));
        if (clean == null || clean.equals(version) ||
            release.atLeast(10, 2, 1) && clean.equals(release.toString())) {
            return null;
        }
        return reason(release, "packageManager " + packageManager + ", which pnpm " + release + " switches to");
    }

    static String reason(PnpmRelease release, String feature) {
        return "the pnpm " + (release.atLeast(10, 0, 0) ? 10 : release.atLeast(9, 0, 0) ? 9 : 8) +
               " native profile for " + feature +
               " (only registry dependencies, linked workspaces and catalogs have been reproduced)";
    }
}
