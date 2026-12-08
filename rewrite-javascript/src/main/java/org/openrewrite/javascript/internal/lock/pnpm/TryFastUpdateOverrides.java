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

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateOverrides.ts (pnpm 11.18.0): a changed override
 * of an exact version, or one removing a dependency, rewrites the locked packages it names in place, each new version's
 * dependencies taken from the locked ones they still fit, without resolving anything else.
 */
final class TryFastUpdateOverrides {

    private TryFastUpdateOverrides() {
    }

    /**
     * {@code opts.requestPackage} of the override's name at its version, from the registry and without fetching.
     */
    interface Requester {
        PackageRequester.PackageResponse requestPackage(String alias, String bareSpecifier);
    }

    @Value
    static class Options {
        boolean lockfileIncludeTarballUrl;
        Map<String, @Nullable Object> overrides;
        List<ParseOverrides.VersionOverride> parsedOverrides;
        Predicate<LockfileObject> isLockfileUpToDate;
        @Nullable ReadPackageHook readPackageHook;
        Map<String, String> registries;
        Requester requester;
        PnpmRelease release;

        /**
         * Whether the rewrite is 11.22.0's, composed with the other handlers
         * ({@link PnpmRelease#composesTheLockUpdatesWithoutResolving}): an override of a range moves to the highest
         * locked version it admits, a {@code parent>child} one moves only that parent's edges, and a cataloged package
         * is left to the catalogs.
         */
        boolean composes;
    }

    @Value
    static class FastOverride {
        String name;
        @Nullable String newVersion;
        @Nullable String oldVersion;
        ParseOverrides.@Nullable PackageSelector parent;
    }

    @Value
    private static class RewriteContext {
        Set<String> changedNames;
        Set<String> peerNames;
        List<FastOverride> removals;
        Map<String, String> replacements;
        List<FastOverride> moves;
        boolean scopesMovesToTheirParents;
    }

    @Value
    private static class NewManifest {
        Map<String, @Nullable Object> manifest;
        Map<String, @Nullable Object> resolution;
    }

    static boolean tryFastUpdateOverrides(LockfileObject lockfile, Options opts) {
        List<FastOverride> fastOverrides = getFastOverrides(lockfile, lockfile.getOverrides(), opts.getOverrides(),
                opts.getParsedOverrides(), opts.isComposes(), opts.getRelease());
        if (fastOverrides == null || opts.isComposes() && movesACatalogedPackage(lockfile, fastOverrides)) {
            return false;
        }
        return applyFastRewrite(lockfile, fastOverrides, opts,
                Collections.<String, @Nullable Object>singletonMap("overrides", opts.getOverrides()));
    }

    /**
     * {@code applyFastRewrite} (11.21.0): each package {@code fastOverrides} names moved to its new version, its entry
     * rebuilt from the new version's manifest and everything that referenced the old one redirected, recorded with
     * {@code settings}, the lock's fields that drove the rewrite; false where the move cannot be proven safe.
     */
    static boolean applyFastRewrite(LockfileObject lockfile, List<FastOverride> fastOverrides, Options opts,
                                    Map<String, @Nullable Object> settings) {
        List<FastOverride> removals = new ArrayList<>();
        for (FastOverride override : fastOverrides) {
            if (override.getNewVersion() == null) {
                removals.add(override);
            }
        }
        Set<String> peerNames = getPeerNames(lockfile);
        for (FastOverride removal : removals) {
            if (peerNames.contains(removal.getName())) {
                return false;
            }
        }

        Map<String, String> replacements = collectReplacements(lockfile, fastOverrides, opts.getRelease());
        if (replacements == null) {
            return false;
        }

        Set<String> changedNames = new LinkedHashSet<>();
        for (FastOverride override : fastOverrides) {
            if (override.getNewVersion() != null) {
                changedNames.add(override.getName());
            }
        }
        List<FastOverride> moves = new ArrayList<>();
        for (FastOverride override : fastOverrides) {
            if (override.getNewVersion() != null) {
                moves.add(override);
            }
        }
        RewriteContext rewriteContext = new RewriteContext(changedNames, peerNames, removals, replacements, moves,
                opts.isComposes());
        Map<String, NewManifest> manifests = resolveNewManifests(fastOverrides, replacements, opts);
        if (manifests == null) {
            return false;
        }

        Map<String, PackageSnapshot> packages = rewritePackages(lockfile.getPackages() == null ?
                new LinkedHashMap<>() : lockfile.getPackages(), manifests, rewriteContext, opts);
        if (packages == null) {
            return false;
        }

        Map<String, ProjectSnapshot> importers = new LinkedHashMap<>();
        for (Map.Entry<String, ProjectSnapshot> entry : lockfile.getImporters().entrySet()) {
            ProjectSnapshot importer = entry.getValue().copy();
            importer.setDependencies(rewriteResolvedDependencies(entry.getValue().getDependencies(), rewriteContext,
                    null, opts.getRelease()));
            importer.setDevDependencies(rewriteResolvedDependencies(entry.getValue().getDevDependencies(),
                    rewriteContext, null, opts.getRelease()));
            importer.setOptionalDependencies(rewriteResolvedDependencies(entry.getValue().getOptionalDependencies(),
                    rewriteContext, null, opts.getRelease()));
            importers.put(entry.getKey(), importer);
        }

        LockfileObject updatedLockfile = new LockfileObject();
        updatedLockfile.setRest(new LinkedHashMap<>(lockfile.getRest()));
        updatedLockfile.setImporters(importers);
        updatedLockfile.setPackages(pruneUnreachablePackages(importers, packages));
        settings.forEach(updatedLockfile::set);
        if (!opts.getIsLockfileUpToDate().test(updatedLockfile)) {
            return false;
        }
        lockfile.setImporters(updatedLockfile.getImporters());
        lockfile.setPackages(updatedLockfile.getPackages());
        settings.forEach(lockfile::set);
        return true;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable List<FastOverride> getFastOverrides(LockfileObject lockfile,
                                                                 @Nullable Object lockfileOverrides,
                                                                 Map<String, @Nullable Object> newOverrides,
                                                                 List<ParseOverrides.VersionOverride> parsedOverrides,
                                                                 boolean composes, PnpmRelease release) {
        Map<String, @Nullable Object> oldOverrides = lockfileOverrides instanceof Map ?
                (Map<String, @Nullable Object>) lockfileOverrides : Collections.emptyMap();
        for (String selector : oldOverrides.keySet()) {
            if (!present(newOverrides.get(selector))) {
                return null;
            }
        }

        List<String> changedSelectors = new ArrayList<>();
        for (String selector : newOverrides.keySet()) {
            if (!Js.strictEquals(orUndefined(oldOverrides.get(selector)), orUndefined(newOverrides.get(selector)))) {
                changedSelectors.add(selector);
            }
        }
        if (changedSelectors.isEmpty()) {
            return null;
        }

        Map<String, ParseOverrides.VersionOverride> parsedBySelector = new LinkedHashMap<>();
        for (ParseOverrides.VersionOverride override : parsedOverrides) {
            parsedBySelector.put(override.getSelector(), override);
        }
        Set<String> changedNames = new LinkedHashSet<>();
        List<FastOverride> result = new ArrayList<>();
        for (String selector : changedSelectors) {
            ParseOverrides.VersionOverride override = parsedBySelector.get(selector);
            Object newValue = newOverrides.get(selector);
            Object oldVersion = oldOverrides.get(selector);
            boolean removesDependency = "-".equals(newValue);
            String moveTo = removesDependency || override == null || !composes ? null :
                    overriddenVersion(lockfile, override.getTargetPkg().getName(), Js.string(newValue), release);
            if (override == null ||
                override.getTargetPkg().getBareSpecifier() != null ||
                override.isConverge() ||
                !removesDependency && (
                        (composes ? moveTo == null : override.getParentPkg() != null || !isValidVersion(newValue)) ||
                        present(oldVersion) && !isValidVersion(oldVersion)) ||
                changedNames.contains(override.getTargetPkg().getName()) ||
                hasAnotherOverrideOf(parsedOverrides, selector, override.getTargetPkg().getName())) {
                return null;
            }
            changedNames.add(override.getTargetPkg().getName());
            result.add(new FastOverride(override.getTargetPkg().getName(),
                    removesDependency ? null : composes ? moveTo : (String) newValue,
                    removesDependency || !present(oldVersion) ? null : (String) oldVersion,
                    override.getParentPkg()));
        }
        return result;
    }

    /**
     * {@code overriddenVersion} (11.22.0): the version an override moves its target to, a range naming the highest
     * locked version that satisfies it; null where it is neither, or the target is locked under a registry-qualified or
     * peer-suffixed key.
     */
    private static @Nullable String overriddenVersion(LockfileObject lockfile, String name, String value,
                                                      PnpmRelease release) {
        if (NodeSemver.valid(value, NodeSemver.Options.DEFAULT) != null) {
            return value;
        }
        if (release.underSemver(semver -> NodeSemver.validRange(value,
                NodeSemver.Options.DEFAULT.release(semver))) == null) {
            return null;
        }
        List<String> versions = new ArrayList<>();
        if (lockfile.getPackages() != null) {
            for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
                String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(entry.getKey(), entry.getValue(),
                        release);
                if (!name.equals(nameVer[0]) || nameVer[2] != null) {
                    continue;
                }
                if (nameVer[3] != null || DepPath.indexOfDepPathSuffix(entry.getKey()).getPeersIndex() != -1) {
                    return null;
                }
                String version = nameVer[1];
                if (version != null && NodeSemver.valid(version, NodeSemver.Options.DEFAULT) != null &&
                    release.underSemver(semver -> NodeSemver.satisfies(version, value,
                            NodeSemver.Options.DEFAULT.release(semver)))) {
                    versions.add(version);
                }
            }
        }
        versions.sort((a, b) -> NodeSemver.compare(b, a, NodeSemver.Options.DEFAULT));
        return versions.isEmpty() ? null : versions.get(0);
    }

    // movesACatalogedPackage (11.22.0): an override without a parent moves a package a catalog entry records
    @SuppressWarnings("unchecked")
    private static boolean movesACatalogedPackage(LockfileObject lockfile, List<FastOverride> fastOverrides) {
        Set<String> catalogedAliases = new HashSet<>();
        if (lockfile.getCatalogs() instanceof Map) {
            for (Object catalog : ((Map<String, @Nullable Object>) lockfile.getCatalogs()).values()) {
                if (catalog instanceof Map) {
                    catalogedAliases.addAll(((Map<String, @Nullable Object>) catalog).keySet());
                }
            }
        }
        for (FastOverride override : fastOverrides) {
            if (override.getParent() == null && catalogedAliases.contains(override.getName())) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasAnotherOverrideOf(List<ParseOverrides.VersionOverride> parsedOverrides,
                                                String selector, String name) {
        for (ParseOverrides.VersionOverride candidate : parsedOverrides) {
            if (!candidate.getSelector().equals(selector) && candidate.getTargetPkg().getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable Map<String, String> collectReplacements(LockfileObject lockfile,
                                                                     List<FastOverride> overrides,
                                                                     PnpmRelease release) {
        Map<String, FastOverride> overridesByName = new LinkedHashMap<>();
        for (FastOverride override : overrides) {
            overridesByName.put(override.getName(), override);
        }
        Map<String, String> replacements = new LinkedHashMap<>();
        for (Map<String, @Nullable String> dependencies : allResolvedDependencyMaps(lockfile)) {
            for (Map.Entry<String, @Nullable String> entry : dependencies.entrySet()) {
                String alias = entry.getKey();
                FastOverride override = overridesByName.get(alias);
                if (override == null || override.getNewVersion() == null || entry.getValue() == null) {
                    continue;
                }
                String oldDepPath = DepPath.refToRelative(entry.getValue(), alias);
                if (oldDepPath == null) {
                    return null;
                }
                DepPath.DependencyPath parsed = DepPath.parse(oldDepPath, release);
                PackageSnapshot snapshot = lockfile.getPackages() == null ? null :
                        lockfile.getPackages().get(oldDepPath);
                if (!alias.equals(parsed.getName()) ||
                    parsed.getVersion() == null ||
                    parsed.getRegistryName() != null ||
                    parsed.getPeerDepGraphHash() != null ||
                    parsed.getPatchHash() != null ||
                    override.getOldVersion() != null && !parsed.getVersion().equals(override.getOldVersion()) ||
                    snapshot == null ||
                    Boolean.TRUE.equals(snapshot.getOptional()) ||
                    present(snapshot.getPeerDependencies()) ||
                    present(snapshot.getPeerDependenciesMeta()) ||
                    !hasRegistryIntegrity(snapshot.getResolution())) {
                    return null;
                }
                String newDepPath = alias + "@" + override.getNewVersion();
                String previousReplacement = replacements.get(oldDepPath);
                if (previousReplacement != null && !previousReplacement.equals(newDepPath)) {
                    return null;
                }
                replacements.put(oldDepPath, newDepPath);
            }
        }
        for (Map<String, @Nullable String> dependencies : allResolvedDependencyMaps(lockfile)) {
            for (Map.Entry<String, @Nullable String> entry : dependencies.entrySet()) {
                String depPath = entry.getValue() == null ? null :
                        DepPath.refToRelative(entry.getValue(), entry.getKey());
                if (depPath != null && replacements.containsKey(depPath) &&
                    !overridesByName.containsKey(entry.getKey())) {
                    return null;
                }
            }
        }
        return replacements;
    }

    // 'integrity' in resolution && typeof resolution.integrity === 'string' && resolution.type == null
    private static boolean hasRegistryIntegrity(@Nullable Map<String, @Nullable Object> resolution) {
        return resolution != null && resolution.get("integrity") instanceof String &&
               !present(resolution.get("type"));
    }

    @SuppressWarnings("unchecked")
    private static Set<String> getPeerNames(LockfileObject lockfile) {
        Set<String> result = new LinkedHashSet<>();
        if (lockfile.getPackages() == null) {
            return result;
        }
        for (PackageSnapshot snapshot : lockfile.getPackages().values()) {
            if (snapshot.getPeerDependencies() instanceof Map) {
                result.addAll(((Map<String, ?>) snapshot.getPeerDependencies()).keySet());
            }
            if (snapshot.getPeerDependenciesMeta() instanceof Map) {
                result.addAll(((Map<String, ?>) snapshot.getPeerDependenciesMeta()).keySet());
            }
            if (snapshot.getTransitivePeerDependencies() != null) {
                result.addAll(snapshot.getTransitivePeerDependencies());
            }
        }
        return result;
    }

    private static List<Map<String, @Nullable String>> allResolvedDependencyMaps(LockfileObject lockfile) {
        List<Map<String, @Nullable String>> result = new ArrayList<>();
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            addIfPresent(result, importer.getDependencies());
            addIfPresent(result, importer.getDevDependencies());
            addIfPresent(result, importer.getOptionalDependencies());
        }
        if (lockfile.getPackages() != null) {
            for (PackageSnapshot snapshot : lockfile.getPackages().values()) {
                addIfPresent(result, snapshot.getDependencies());
                addIfPresent(result, snapshot.getOptionalDependencies());
            }
        }
        return result;
    }

    private static void addIfPresent(List<Map<String, @Nullable String>> maps,
                                     @Nullable Map<String, @Nullable String> map) {
        if (map != null) {
            maps.add(map);
        }
    }

    // Promise.all of one request per override, any of them unusable failing all
    private static @Nullable Map<String, NewManifest> resolveNewManifests(List<FastOverride> overrides,
                                                                         Map<String, String> replacements,
                                                                         Options opts) {
        Set<String> changedNames = new LinkedHashSet<>();
        for (Map.Entry<String, String> replacement : replacements.entrySet()) {
            if (!replacement.getKey().equals(replacement.getValue())) {
                changedNames.add(DepPath.parse(replacement.getKey()).getName());
            }
        }
        Map<String, NewManifest> manifests = new LinkedHashMap<>();
        boolean unusable = false;
        for (FastOverride override : overrides) {
            String name = override.getName();
            String newVersion = override.getNewVersion();
            if (newVersion == null || !changedNames.contains(name)) {
                continue;
            }
            PackageRequester.PackageResponse response = opts.getRequester().requestPackage(name, newVersion);
            if (response.isLocal() ||
                response.getManifest() == null ||
                response.getPolicyViolation() != null ||
                !"npm-registry".equals(response.getResolvedVia()) ||
                !hasRegistryIntegrity(response.getResolution())) {
                unusable = true;
                continue;
            }
            Map<String, @Nullable Object> rawManifest = response.getManifest();
            if (!isRewritable(rawManifest, name, newVersion)) {
                unusable = true;
                continue;
            }
            Map<String, @Nullable Object> manifest = opts.getReadPackageHook() == null ? rawManifest :
                    opts.getReadPackageHook().apply(ReadPackageHook.deepCopy(rawManifest), null);
            // 11.18.0 checks only the peers after the hook, 11.21.0 all of it again; the engine's hooks change no
            // other field it checks
            if (!isRewritable(manifest, name, newVersion)) {
                unusable = true;
                continue;
            }
            manifests.put(name, new NewManifest(manifest, response.getResolution()));
        }
        return unusable ? null : manifests;
    }

    private static boolean isRewritable(Map<String, @Nullable Object> manifest, String name, String newVersion) {
        return name.equals(manifest.get("name")) &&
               newVersion.equals(manifest.get("version")) &&
               !present(manifest.get("deprecated")) &&
               !hasInvalidManifestMaps(manifest) &&
               !hasPeerDependencies(manifest) &&
               !present(field(manifest.get("engines"), "runtime")) &&
               !present(manifest.get("bundledDependencies")) &&
               !present(manifest.get("bundleDependencies"));
    }

    private static boolean hasInvalidManifestMaps(Map<String, @Nullable Object> manifest) {
        for (String field : new String[]{"dependencies", "optionalDependencies", "peerDependencies",
                "peerDependenciesMeta", "engines"}) {
            Object value = manifest.get(field);
            if (present(value) && !(value instanceof Map)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPeerDependencies(Map<String, @Nullable Object> manifest) {
        return keyCount(manifest.get("peerDependencies")) > 0 || keyCount(manifest.get("peerDependenciesMeta")) > 0;
    }

    // Object.keys(value ?? {}).length
    private static int keyCount(@Nullable Object value) {
        if (value instanceof Map) {
            return ((Map<?, ?>) value).size();
        }
        if (value instanceof String) {
            return ((String) value).length();
        }
        return value instanceof List ? ((List<?>) value).size() : 0;
    }

    private static @Nullable Map<String, PackageSnapshot> rewritePackages(
            Map<String, PackageSnapshot> originalPackages, Map<String, NewManifest> manifests,
            RewriteContext rewriteContext, Options opts) {
        Map<String, PackageSnapshot> packages = new LinkedHashMap<>();
        Set<String> created = new HashSet<>();
        for (Map.Entry<String, PackageSnapshot> entry : originalPackages.entrySet()) {
            PackageSnapshot snapshot = entry.getValue().copy();
            snapshot.setDependencies(rewriteResolvedDependencies(entry.getValue().getDependencies(), rewriteContext,
                    entry.getKey(), opts.getRelease()));
            snapshot.setOptionalDependencies(rewriteResolvedDependencies(entry.getValue().getOptionalDependencies(),
                    rewriteContext, entry.getKey(), opts.getRelease()));
            packages.put(entry.getKey(), snapshot);
        }

        for (Map.Entry<String, String> replacement : rewriteContext.getReplacements().entrySet()) {
            String oldDepPath = replacement.getKey();
            String newDepPath = replacement.getValue();
            if (oldDepPath.equals(newDepPath)) {
                continue;
            }
            PackageSnapshot oldSnapshot = originalPackages.get(oldDepPath);
            String name = DepPath.parse(oldDepPath).getName();
            NewManifest resolved = manifests.get(name);
            if (resolved == null) {
                return null;
            }
            Map<String, @Nullable String> dependencies = validateAndRewriteDependencies(
                    oldSnapshot.getDependencies(), effectiveDependencies(resolved.getManifest()), originalPackages,
                    newDepPath, rewriteContext, opts.getRelease());
            Map<String, @Nullable String> optionalDependencies = validateAndRewriteDependencies(
                    oldSnapshot.getOptionalDependencies(),
                    stringMap(resolved.getManifest().get("optionalDependencies")), originalPackages, newDepPath,
                    rewriteContext, opts.getRelease());
            if (dependencies == null || optionalDependencies == null) {
                return null;
            }

            PackageSnapshot newSnapshot = createPackageSnapshot(oldSnapshot, orNull(dependencies),
                    orNull(optionalDependencies), resolved, opts,
                    DepPath.getRegistryByPackageName(opts.getRegistries(), name));
            PackageSnapshot existingSnapshot = packages.get(newDepPath);
            if (existingSnapshot != null &&
                !jsObject(existingSnapshot, !created.contains(newDepPath)).equals(jsObject(newSnapshot, false))) {
                return null;
            }
            packages.put(newDepPath, newSnapshot);
            created.add(newDepPath);
        }
        return packages;
    }

    // the snapshot as the object ramda's equals compares: its keys, where the rewrite above sets both dependency
    // fields, undefined or not
    private static Map<String, @Nullable Object> jsObject(PackageSnapshot snapshot, boolean rewritten) {
        Map<String, @Nullable Object> object = new LinkedHashMap<>();
        putIfPresent(object, "id", snapshot.getId());
        putIfPresent(object, "name", snapshot.getName());
        putIfPresent(object, "version", snapshot.getVersion());
        putIfPresent(object, "resolution", snapshot.getResolution());
        putIfPresent(object, "engines", snapshot.getEngines());
        putIfPresent(object, "cpu", snapshot.getCpu());
        putIfPresent(object, "os", snapshot.getOs());
        putIfPresent(object, "libc", snapshot.getLibc());
        putIfPresent(object, "deprecated", snapshot.getDeprecated());
        putIfPresent(object, "hasBin", snapshot.getHasBin());
        putIfPresent(object, "bundledDependencies", snapshot.getBundledDependencies());
        putIfPresent(object, "peerDependencies", snapshot.getPeerDependencies());
        putIfPresent(object, "peerDependenciesMeta", snapshot.getPeerDependenciesMeta());
        putIfPresent(object, "transitivePeerDependencies", snapshot.getTransitivePeerDependencies());
        putIfPresent(object, "optional", snapshot.getOptional());
        putIfPresent(object, "patched", snapshot.getPatched());
        if (rewritten) {
            object.put("dependencies", snapshot.getDependencies());
            object.put("optionalDependencies", snapshot.getOptionalDependencies());
        } else {
            putIfPresent(object, "dependencies", snapshot.getDependencies());
            putIfPresent(object, "optionalDependencies", snapshot.getOptionalDependencies());
        }
        return object;
    }

    private static void putIfPresent(Map<String, @Nullable Object> object, String key, @Nullable Object value) {
        if (present(value)) {
            object.put(key, value);
        }
    }

    // the manifest's dependencies but its optional ones
    private static @Nullable Map<String, @Nullable Object> effectiveDependencies(
            Map<String, @Nullable Object> manifest) {
        Map<String, @Nullable Object> dependencies = stringMap(manifest.get("dependencies"));
        if (dependencies == null) {
            return null;
        }
        Map<String, @Nullable Object> optional = stringMap(manifest.get("optionalDependencies"));
        Map<String, @Nullable Object> effective = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> dependency : dependencies.entrySet()) {
            if (optional == null || !optional.containsKey(dependency.getKey())) {
                effective.put(dependency.getKey(), dependency.getValue());
            }
        }
        return effective;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, @Nullable Object> stringMap(@Nullable Object value) {
        return value instanceof Map ? (Map<String, @Nullable Object>) value : null;
    }

    /**
     * {@code validateAndRewriteDependencies}: null where the new version's dependencies cannot be taken from the lock,
     * else the references, empty for none.
     */
    private static @Nullable Map<String, @Nullable String> validateAndRewriteDependencies(
            @Nullable Map<String, @Nullable String> lockedDependencies,
            @Nullable Map<String, @Nullable Object> manifestDependencies,
            Map<String, PackageSnapshot> packages, String parentDepPath, RewriteContext rewriteContext,
            PnpmRelease release) {
        if (lockedDependencies != null) {
            for (String name : lockedDependencies.keySet()) {
                if ((manifestDependencies == null || !present(manifestDependencies.get(name))) &&
                    rewriteContext.getPeerNames().contains(name)) {
                    return null;
                }
            }
        }
        Map<String, @Nullable String> result = new LinkedHashMap<>();
        if (manifestDependencies != null) {
            for (Map.Entry<String, @Nullable Object> entry : manifestDependencies.entrySet()) {
                String name = entry.getKey();
                if (shouldRemoveDependency(name, parentDepPath, rewriteContext.getRemovals(), release)) {
                    continue;
                }
                if (!(entry.getValue() instanceof String) || release.underSemver(semver -> NodeSemver.validRange(
                        (String) entry.getValue(), NodeSemver.Options.DEFAULT.release(semver))) == null) {
                    return null;
                }
                String range = (String) entry.getValue();
                String lockedReference = lockedDependencies == null ? null : lockedDependencies.get(name);
                String reference = lockedReference == null ?
                        findReusableReference(name, packages, range, rewriteContext, release) :
                        rewriteReference(name, lockedReference, rewriteContext, parentDepPath, release);
                if (reference == null) {
                    return null;
                }
                String depPath = DepPath.refToRelative(reference, name);
                String version = depPath == null ? null : DepPath.parse(depPath, release).getVersion();
                if (version == null || !release.underSemver(semver -> NodeSemver.satisfies(version, range,
                        NodeSemver.Options.DEFAULT.release(semver)))) {
                    return null;
                }
                result.put(name, reference);
            }
        }
        return result;
    }

    private static @Nullable Map<String, @Nullable String> orNull(Map<String, @Nullable String> references) {
        return references.isEmpty() ? null : references;
    }

    private static @Nullable String findReusableReference(String name, Map<String, PackageSnapshot> packages,
                                                          String range, RewriteContext rewriteContext,
                                                          PnpmRelease release) {
        if (rewriteContext.getChangedNames().contains(name) || rewriteContext.getPeerNames().contains(name)) {
            return null;
        }
        for (FastOverride removal : rewriteContext.getRemovals()) {
            if (removal.getName().equals(name)) {
                return null;
            }
        }
        List<String> candidates = new ArrayList<>();
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            DepPath.DependencyPath parsed = DepPath.parse(entry.getKey(), release);
            PackageSnapshot snapshot = entry.getValue();
            if (name.equals(parsed.getName()) &&
                parsed.getVersion() != null &&
                parsed.getPeerDepGraphHash() == null &&
                parsed.getPatchHash() == null &&
                release.underSemver(semver -> NodeSemver.satisfies(parsed.getVersion(), range,
                        NodeSemver.Options.DEFAULT.release(semver))) &&
                !Boolean.TRUE.equals(snapshot.getOptional()) &&
                snapshot.getId() == null &&
                !present(snapshot.getPeerDependencies()) &&
                !present(snapshot.getPeerDependenciesMeta()) &&
                snapshot.getTransitivePeerDependencies() == null &&
                hasRegistryIntegrity(snapshot.getResolution())) {
                candidates.add(entry.getKey());
            }
        }
        if (candidates.size() != 1) {
            return null;
        }
        String candidate = candidates.get(0);
        return candidate.startsWith(name + "@") ? candidate.substring(name.length() + 1) : candidate;
    }

    private static PackageSnapshot createPackageSnapshot(PackageSnapshot oldSnapshot,
                                                         @Nullable Map<String, @Nullable String> dependencies,
                                                         @Nullable Map<String, @Nullable String> optionalDependencies,
                                                         NewManifest resolved, Options opts, String registry) {
        Map<String, @Nullable Object> manifest = resolved.getManifest();
        PackageSnapshot snapshot = new PackageSnapshot();
        snapshot.setResolution(LockfileUtils.toLockfileResolution(Js.string(manifest.get("name")),
                Js.string(manifest.get("version")), resolved.getResolution(), registry,
                opts.isLockfileIncludeTarballUrl(), opts.getRelease()));
        snapshot.setDependencies(dependencies);
        snapshot.setOptionalDependencies(optionalDependencies);
        if (Boolean.TRUE.equals(oldSnapshot.getOptional())) {
            snapshot.setOptional(true);
        }
        if (oldSnapshot.getTransitivePeerDependencies() != null) {
            snapshot.setTransitivePeerDependencies(oldSnapshot.getTransitivePeerDependencies());
        }
        Map<String, @Nullable Object> engines = stringMap(manifest.get("engines"));
        if (engines != null) {
            Map<String, @Nullable Object> kept = new LinkedHashMap<>();
            for (Map.Entry<String, @Nullable Object> engine : engines.entrySet()) {
                if (!"*".equals(engine.getValue())) {
                    kept.put(engine.getKey(), engine.getValue());
                }
            }
            if (!kept.isEmpty()) {
                snapshot.setEngines(kept);
            }
        }
        if (present(manifest.get("cpu"))) {
            snapshot.setCpu(manifest.get("cpu"));
        }
        if (present(manifest.get("os"))) {
            snapshot.setOs(manifest.get("os"));
        }
        if (present(manifest.get("libc"))) {
            snapshot.setLibc(manifest.get("libc"));
        }
        if (Js.truthy(manifest.get("deprecated"))) {
            snapshot.setDeprecated(manifest.get("deprecated"));
        }
        Object bin = manifest.get("bin");
        if (Js.truthy(bin) && !("".equals(bin) || keyCount(bin) == 0) ||
            Js.truthy(field(manifest.get("directories"), "bin"))) {
            snapshot.setHasBin(true);
        }
        return snapshot;
    }

    private static @Nullable Map<String, @Nullable String> rewriteResolvedDependencies(
            @Nullable Map<String, @Nullable String> dependencies, RewriteContext rewriteContext,
            @Nullable String parentDepPath, PnpmRelease release) {
        if (dependencies == null) {
            return null;
        }
        Map<String, @Nullable String> rewritten = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable String> entry : dependencies.entrySet()) {
            if (shouldRemoveDependency(entry.getKey(), parentDepPath, rewriteContext.getRemovals(), release)) {
                continue;
            }
            rewritten.put(entry.getKey(), entry.getValue() == null ? null :
                    rewriteReference(entry.getKey(), entry.getValue(), rewriteContext, parentDepPath, release));
        }
        return rewritten.isEmpty() ? null : rewritten;
    }

    private static boolean shouldRemoveDependency(String alias, @Nullable String parentDepPath,
                                                  List<FastOverride> removals, PnpmRelease release) {
        return overrideApplies(alias, parentDepPath, removals, release);
    }

    // overrideApplies: an override of the alias without a parent names every edge, one with a parent the edges out of
    // a package it matches, which an importer never is
    private static boolean overrideApplies(String alias, @Nullable String parentDepPath, List<FastOverride> overrides,
                                           PnpmRelease release) {
        for (FastOverride removal : overrides) {
            if (!removal.getName().equals(alias)) {
                continue;
            }
            if (removal.getParent() == null) {
                return true;
            }
            if (parentDepPath == null) {
                continue;
            }
            DepPath.DependencyPath parent = DepPath.parse(parentDepPath, release);
            String parentRange = removal.getParent().getBareSpecifier();
            if (removal.getParent().getName().equals(parent.getName()) && parent.getVersion() != null &&
                (parentRange == null || release.underSemver(semver -> NodeSemver.satisfies(parent.getVersion(),
                        parentRange, NodeSemver.Options.DEFAULT.release(semver))))) {
                return true;
            }
        }
        return false;
    }

    private static String rewriteReference(String alias, String reference, RewriteContext rewriteContext,
                                           @Nullable String parentDepPath, PnpmRelease release) {
        if (!rewriteContext.getChangedNames().contains(alias)) {
            return reference;
        }
        if (rewriteContext.isScopesMovesToTheirParents() &&
            !overrideApplies(alias, parentDepPath, rewriteContext.getMoves(), release)) {
            return reference;
        }
        String oldDepPath = DepPath.refToRelative(reference, alias);
        if (oldDepPath == null) {
            return reference;
        }
        String newDepPath = rewriteContext.getReplacements().get(oldDepPath);
        if (newDepPath == null) {
            return reference;
        }
        return newDepPath.startsWith(alias + "@") ? newDepPath.substring(alias.length() + 1) : newDepPath;
    }

    private static Map<String, PackageSnapshot> pruneUnreachablePackages(Map<String, ProjectSnapshot> importers,
                                                                         Map<String, PackageSnapshot> packages) {
        Set<String> reachable = new HashSet<>();
        List<String> queue = new ArrayList<>();
        for (ProjectSnapshot importer : importers.values()) {
            enqueueDependencies(importer.getDependencies(), reachable, queue);
            enqueueDependencies(importer.getDevDependencies(), reachable, queue);
            enqueueDependencies(importer.getOptionalDependencies(), reachable, queue);
        }
        for (int index = 0; index < queue.size(); index++) {
            PackageSnapshot snapshot = packages.get(queue.get(index));
            if (snapshot == null) {
                continue;
            }
            enqueueDependencies(snapshot.getDependencies(), reachable, queue);
            enqueueDependencies(snapshot.getOptionalDependencies(), reachable, queue);
        }
        Map<String, PackageSnapshot> pruned = new LinkedHashMap<>();
        for (Map.Entry<String, PackageSnapshot> entry : packages.entrySet()) {
            if (reachable.contains(entry.getKey())) {
                pruned.put(entry.getKey(), entry.getValue());
            }
        }
        return pruned;
    }

    private static void enqueueDependencies(@Nullable Map<String, @Nullable String> dependencies,
                                            Set<String> reachable, List<String> queue) {
        if (dependencies == null) {
            return;
        }
        for (Map.Entry<String, @Nullable String> entry : dependencies.entrySet()) {
            String depPath = entry.getValue() == null ? null : DepPath.refToRelative(entry.getValue(), entry.getKey());
            if (depPath == null || !reachable.add(depPath)) {
                continue;
            }
            queue.add(depPath);
        }
    }

    private static boolean isValidVersion(@Nullable Object version) {
        return version instanceof String && NodeSemver.valid((String) version, NodeSemver.Options.DEFAULT) != null;
    }

    private static @Nullable Object field(@Nullable Object object, String key) {
        return object instanceof Map ? ((Map<?, ?>) object).get(key) : null;
    }

    private static boolean present(@Nullable Object value) {
        return value != null && value != Js.UNDEFINED;
    }

    private static @Nullable Object orUndefined(@Nullable Object value) {
        return value == null ? Js.UNDEFINED : value;
    }
}
