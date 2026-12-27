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

import lombok.Builder;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.PatchDigest;
import org.openrewrite.javascript.internal.lock.RootRelativePath;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of @pnpm/lockfile.settings-checker src/getOutdatedLockfileSetting.ts and src/calcPatchHashes.ts
 * (pnpm 11.2.2): which lock-level setting differs from the configuration, forcing a full resolution.
 */
final class SettingsChecker {

    private SettingsChecker() {
    }

    /**
     * What the configuration says for each setting the lock records.
     */
    @Value
    @Builder(toBuilder = true)
    static class Settings {
        Map<String, @Nullable Map<String, @Nullable Object>> catalogs;

        @Nullable
        Map<String, @Nullable Object> overrides;

        @Nullable
        String packageExtensionsChecksum;

        @Nullable
        Map<String, @Nullable Object> patchedDependencies;

        @Nullable
        List<@Nullable Object> ignoredOptionalDependencies;

        @Nullable
        Object autoInstallPeers;

        @Nullable
        Object dedupePeers;

        @Nullable
        Object excludeLinksFromLockfile;

        @Nullable
        Object peersSuffixMaxLength;

        @Nullable
        String pnpmfileChecksum;

        /**
         * Whether {@code pnpmfileChecksum} goes uncompared, for an install {@code ignorePnpmfile} loads no pnpmfile
         * for (11.28.0).
         */
        boolean ignorePnpmfileChecksum;

        @Nullable
        Object injectWorkspacePackages;

        @Nullable
        Object neverBuiltDependencies;

        @Nullable
        Object onlyBuiltDependencies;
    }

    /**
     * {@code getOutdatedLockfileSetting}: the name of the first setting that differs, null when none does.
     */
    static @Nullable String getOutdatedLockfileSetting(LockfileObject lockfile, Settings settings) {
        return getOutdatedLockfileSetting(lockfile, settings, PnpmRelease.PORTED);
    }

    /**
     * {@link #getOutdatedLockfileSetting(LockfileObject, Settings)} as {@code release} compares the catalogs'
     * specifiers ({@link Verification#specifiersAreEqual}).
     */
    static @Nullable String getOutdatedLockfileSetting(LockfileObject lockfile, Settings settings,
                                                       PnpmRelease release) {
        List<String> changed = getOutdatedLockfileSettings(lockfile, settings, release);
        return changed.isEmpty() ? null : changed.get(0);
    }

    /**
     * {@code getOutdatedLockfileSettings} (11.21.0): every setting the lock records that the configuration no longer
     * matches, in {@link #getOutdatedLockfileSetting(LockfileObject, Settings, PnpmRelease)}'s order.
     */
    @SuppressWarnings("unchecked")
    static List<String> getOutdatedLockfileSettings(LockfileObject lockfile, Settings settings,
                                                    PnpmRelease release) {
        if (release.writesBuiltDependencyListsToTheLock()) {
            return getOutdatedLockfileSettingsOfPnpm8(lockfile, settings, release);
        }
        List<String> changed = new ArrayList<>();
        if (!Verification.allCatalogsAreUpToDate(settings.getCatalogs(), lockfile.getCatalogs(), release)) {
            changed.add("catalogs");
        }
        if (!Js.equals(orEmptyObject(lockfile.getOverrides()), orEmptyObject(settings.getOverrides()))) {
            changed.add("overrides");
        }
        if (!Js.strictEquals(undefinedToNull(lockfile.getPackageExtensionsChecksum()),
                settings.getPackageExtensionsChecksum())) {
            changed.add("packageExtensionsChecksum");
        }
        if (!Js.equals(sorted(lockfile.getIgnoredOptionalDependencies()),
                sorted(settings.getIgnoredOptionalDependencies()))) {
            changed.add("ignoredOptionalDependencies");
        }
        if (!Js.equals(orEmptyObject(lockfile.getPatchedDependencies()),
                orEmptyObject(settings.getPatchedDependencies()))) {
            changed.add("patchedDependencies");
        }
        Object lockSettings = lockfile.getSettings();
        Object autoInstallPeers = setting(lockSettings, "autoInstallPeers");
        if (autoInstallPeers != null && !Js.strictEquals(autoInstallPeers, settings.getAutoInstallPeers())) {
            changed.add("settings.autoInstallPeers");
        }
        if (Js.truthy(setting(lockSettings, "dedupePeers")) != Js.truthy(settings.getDedupePeers())) {
            changed.add("settings.dedupePeers");
        }
        Object excludeLinks = setting(lockSettings, "excludeLinksFromLockfile");
        if (excludeLinks != null && !Js.strictEquals(excludeLinks, settings.getExcludeLinksFromLockfile())) {
            changed.add("settings.excludeLinksFromLockfile");
        }
        Object peersSuffixMaxLength = setting(lockSettings, "peersSuffixMaxLength");
        if (peersSuffixMaxLength != null &&
            !Js.strictEquals(peersSuffixMaxLength, settings.getPeersSuffixMaxLength()) ||
            peersSuffixMaxLength == null && !Js.strictEquals(settings.getPeersSuffixMaxLength(), 1000.0)) {
            changed.add("settings.peersSuffixMaxLength");
        }
        if (!settings.isIgnorePnpmfileChecksum() &&
            !Js.strictEquals(undefinedToNull(lockfile.getPnpmfileChecksum()), settings.getPnpmfileChecksum())) {
            changed.add("pnpmfileChecksum");
        }
        if (Js.truthy(setting(lockSettings, "injectWorkspacePackages")) !=
            Js.truthy(settings.getInjectWorkspacePackages())) {
            changed.add("settings.injectWorkspacePackages");
        }
        return changed;
    }

    /**
     * @pnpm/core src/install/index.ts' getOutdatedLockfileSetting of pnpm 8 (8.15.9): overrides, the built-dependency
     * lists, packageExtensionsChecksum and patchedDependencies, then from 8.6.0 the lock's settings
     * ({@link PnpmRelease#comparesTheLockfileSettings}).
     */
    private static List<String> getOutdatedLockfileSettingsOfPnpm8(LockfileObject lockfile, Settings settings,
                                                                    PnpmRelease release) {
        List<String> changed = new ArrayList<>();
        if (!Js.equals(orEmptyObject(lockfile.getOverrides()), orEmptyObject(settings.getOverrides()))) {
            changed.add("overrides");
        }
        if (!Js.equals(sortedList(lockfile.get("neverBuiltDependencies"), "neverBuiltDependencies"),
                sortedList(settings.getNeverBuiltDependencies(), "neverBuiltDependencies"))) {
            changed.add("neverBuiltDependencies");
        }
        Object onlyBuilt = settings.getOnlyBuiltDependencies();
        Object lockOnlyBuilt = undefinedToNull(lockfile.get("onlyBuiltDependencies"));
        if (!Js.equals(onlyBuilt == null || onlyBuilt == Js.UNDEFINED ? null :
                sortedList(onlyBuilt, "onlyBuiltDependencies"), lockOnlyBuilt)) {
            changed.add("onlyBuiltDependencies");
        }
        if (!Js.strictEquals(undefinedToNull(lockfile.getPackageExtensionsChecksum()),
                settings.getPackageExtensionsChecksum())) {
            changed.add("packageExtensionsChecksum");
        }
        if (!Js.equals(orEmptyObject(lockfile.getPatchedDependencies()),
                orEmptyObject(settings.getPatchedDependencies()))) {
            changed.add("patchedDependencies");
        }
        if (!release.comparesTheLockfileSettings()) {
            return changed;
        }
        Object lockSettings = lockfile.getSettings();
        Object autoInstallPeers = setting(lockSettings, "autoInstallPeers");
        if (autoInstallPeers != null && !Js.strictEquals(autoInstallPeers, settings.getAutoInstallPeers())) {
            changed.add("settings.autoInstallPeers");
        }
        Object excludeLinks = setting(lockSettings, "excludeLinksFromLockfile");
        if (excludeLinks != null && !Js.strictEquals(excludeLinks, settings.getExcludeLinksFromLockfile())) {
            changed.add("settings.excludeLinksFromLockfile");
        }
        return changed;
    }

    // (value ?? []).sort(): the array sorted in place by its elements' strings
    @SuppressWarnings("unchecked")
    private static Object sortedList(@Nullable Object value, String name) {
        if (value == null || value == Js.UNDEFINED) {
            return new ArrayList<>();
        }
        if (!(value instanceof List)) {
            throw new CannotKnow("what pnpm makes of " + name + " (" + Js.typeOf(value) +
                                 ", where pnpm reads an array)");
        }
        List<@Nullable Object> list = (List<@Nullable Object>) value;
        list.sort((a, b) -> a == Js.UNDEFINED ? (b == Js.UNDEFINED ? 0 : 1) : b == Js.UNDEFINED ? -1 :
                Js.string(a).compareTo(Js.string(b)));
        return list;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object setting(@Nullable Object settings, String name) {
        if (!(settings instanceof Map)) {
            return null;
        }
        return undefinedToNull(((Map<String, @Nullable Object>) settings).get(name));
    }

    private static Object orEmptyObject(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED ? new LinkedHashMap<String, Object>() : value;
    }

    private static @Nullable Object undefinedToNull(@Nullable Object value) {
        return value == Js.UNDEFINED ? null : value;
    }

    // value?.sort() ?? []: the array sorted in place by its elements' strings
    @SuppressWarnings("unchecked")
    private static Object sorted(@Nullable Object value) {
        if (value == null || value == Js.UNDEFINED) {
            return new ArrayList<>();
        }
        if (!(value instanceof List)) {
            throw new CannotKnow("what pnpm makes of ignoredOptionalDependencies (" + Js.typeOf(value) +
                                 ", where pnpm writes an array)");
        }
        List<@Nullable Object> list = (List<@Nullable Object>) value;
        list.sort((a, b) -> Js.string(a).compareTo(Js.string(b)));
        return list;
    }

    /**
     * {@code calcPatchHashes}: each patch file's sha256 (hex), CRLF read as LF, from the files by path relative to the
     * lock's directory.
     */
    static Map<String, @Nullable Object> calcPatchHashes(Map<String, String> patches, Map<String, String> files) {
        Map<String, @Nullable Object> hashes = new LinkedHashMap<>();
        for (Map.Entry<String, String> patch : patches.entrySet()) {
            String path = RootRelativePath.normalize(patch.getValue());
            String content = RootRelativePath.climbsAboveRoot(path) ? null : files.get(path);
            if (content == null) {
                throw new CannotKnow("the patch file " + patch.getValue() + " (not among the files the host gave)");
            }
            hashes.put(patch.getKey(), PatchDigest.hex(content));
        }
        return hashes;
    }
}
