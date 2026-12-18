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

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of @pnpm/lockfile.fs src/sortLockfileKeys.ts (pnpm 11.2.2), over the lock in its file form; and of
 * @pnpm/lockfile-file src/sortLockfileKeys.ts (pnpm 8.15.9) over the lockfile v6 pnpm 8 writes.
 */
final class SortLockfileKeys {

    private static final List<String> ORDERED = Arrays.asList("resolution", "id", "name", "version", "engines", "cpu",
            "os", "libc", "deprecated", "hasBin", "prepare", "requiresBuild", "bundleDependencies", "peerDependencies",
            "peerDependenciesMeta", "dependencies", "optionalDependencies", "transitivePeerDependencies", "dev",
            "optional");

    private static final List<String> ROOT_KEYS = Arrays.asList("lockfileVersion", "settings", "catalogs",
            "overrides", "packageExtensionsChecksum", "pnpmfileChecksum", "patchedDependencies", "importers",
            "packages");

    // pnpm 9's, with the lockfile v6 root's dependency fields (PnpmRelease#sortsImporterDependencyFieldsAsOtherKeys)
    private static final List<String> ROOT_KEYS_9 = Arrays.asList("lockfileVersion", "settings", "catalogs",
            "overrides", "packageExtensionsChecksum", "pnpmfileChecksum", "patchedDependencies", "dependencies",
            "optionalDependencies", "devDependencies", "dependenciesMeta", "importers", "packages");

    // pnpm 8's ROOT_KEYS_ORDER, whose built-dependency lists share a priority
    private static final Map<String, Integer> ROOT_KEYS_ORDER_8 = new HashMap<>();

    static final Map<String, Integer> ORDERED_KEYS = new HashMap<>();
    static final Map<String, Integer> ROOT_KEYS_ORDER = new HashMap<>();
    private static final Map<String, Integer> ROOT_KEYS_ORDER_9 = new HashMap<>();

    static {
        for (int i = 0; i < ORDERED.size(); i++) {
            ORDERED_KEYS.put(ORDERED.get(i), i + 1);
        }
        for (int i = 0; i < ROOT_KEYS.size(); i++) {
            ROOT_KEYS_ORDER.put(ROOT_KEYS.get(i), i);
        }
        for (int i = 0; i < ROOT_KEYS_9.size(); i++) {
            ROOT_KEYS_ORDER_9.put(ROOT_KEYS_9.get(i), i);
        }
        ROOT_KEYS_ORDER_8.put("lockfileVersion", 1);
        ROOT_KEYS_ORDER_8.put("settings", 2);
        ROOT_KEYS_ORDER_8.put("neverBuiltDependencies", 3);
        ROOT_KEYS_ORDER_8.put("onlyBuiltDependencies", 3);
        ROOT_KEYS_ORDER_8.put("overrides", 4);
        ROOT_KEYS_ORDER_8.put("packageExtensionsChecksum", 5);
        ROOT_KEYS_ORDER_8.put("patchedDependencies", 6);
        ROOT_KEYS_ORDER_8.put("specifiers", 10);
        ROOT_KEYS_ORDER_8.put("dependencies", 11);
        ROOT_KEYS_ORDER_8.put("optionalDependencies", 12);
        ROOT_KEYS_ORDER_8.put("devDependencies", 13);
        ROOT_KEYS_ORDER_8.put("dependenciesMeta", 14);
        ROOT_KEYS_ORDER_8.put("importers", 15);
        ROOT_KEYS_ORDER_8.put("packages", 16);
    }

    private SortLockfileKeys() {
    }

    static Map<String, @Nullable Object> sortLockfileKeys(Map<String, @Nullable Object> lockfile) {
        return sortLockfileKeys(lockfile, PnpmRelease.PORTED);
    }

    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> sortLockfileKeys(Map<String, @Nullable Object> lockfile, PnpmRelease release) {
        if (release.writesALockfileV6()) {
            return sortLockfileV6Keys(lockfile, release);
        }
        Map<String, Integer> rootKeysOrder = release.sortsImporterDependencyFieldsAsOtherKeys() ?
                ROOT_KEYS_ORDER : ROOT_KEYS_ORDER_9;
        Object importers = lockfile.get("importers");
        if (importers instanceof Map) {
            Map<String, @Nullable Object> sorted = KeySorting.sortDirectKeys((Map<String, @Nullable Object>) importers);
            for (String importerId : Js.keys(sorted)) {
                sorted.put(importerId, sortByPriority(rootKeysOrder, sorted.get(importerId)));
            }
            lockfile.put("importers", sorted);
        }
        for (String section : new String[]{"packages", "snapshots"}) {
            Object entries = lockfile.get(section);
            if (entries instanceof Map) {
                Map<String, @Nullable Object> sorted =
                        KeySorting.sortDirectKeys((Map<String, @Nullable Object>) entries);
                for (String pkgId : Js.keys(sorted)) {
                    sorted.put(pkgId, sortByPriority(ORDERED_KEYS, sorted.get(pkgId)));
                }
                lockfile.put(section, sorted);
            }
        }
        Object catalogs = lockfile.get("catalogs");
        if (lockfile.containsKey("catalogs") && catalogs instanceof Map) {
            Map<String, @Nullable Object> sorted = KeySorting.sortDirectKeys((Map<String, @Nullable Object>) catalogs);
            for (String catalogName : Js.keys(sorted)) {
                Object catalog = sorted.get(catalogName);
                sorted.put(catalogName, catalog instanceof Map ?
                        KeySorting.sortDeepKeys((Map<String, @Nullable Object>) catalog) : catalog);
            }
            lockfile.put("catalogs", sorted);
        }
        for (String key : new String[]{"time", "patchedDependencies"}) {
            Object value = lockfile.get(key);
            if (lockfile.containsKey(key) && value instanceof Map) {
                lockfile.put(key, KeySorting.sortDirectKeys((Map<String, @Nullable Object>) value));
            }
        }
        return KeySorting.sortKeysByPriority(rootKeysOrder, false, lockfile);
    }

    /**
     * pnpm 8's sortLockfileKeys: the root's own dependency fields sorted as plain maps and its dependenciesMeta not
     * at all, the settings without a priority before 8.6.0 ({@link PnpmRelease#writesTheLockfileSettings}).
     */
    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> sortLockfileV6Keys(Map<String, @Nullable Object> lockfile,
                                                                    PnpmRelease release) {
        Map<String, Integer> rootKeysOrder = ROOT_KEYS_ORDER_8;
        if (!release.writesTheLockfileSettings()) {
            rootKeysOrder = new HashMap<>(ROOT_KEYS_ORDER_8);
            rootKeysOrder.remove("settings");
        }
        Object importers = lockfile.get("importers");
        if (importers instanceof Map) {
            Map<String, @Nullable Object> sorted = KeySorting.sortDirectKeys((Map<String, @Nullable Object>) importers);
            for (String importerId : Js.keys(sorted)) {
                sorted.put(importerId, sortByPriority(rootKeysOrder, sorted.get(importerId)));
            }
            lockfile.put("importers", sorted);
        }
        Object packages = lockfile.get("packages");
        if (packages instanceof Map) {
            Map<String, @Nullable Object> sorted = KeySorting.sortDirectKeys((Map<String, @Nullable Object>) packages);
            for (String pkgId : Js.keys(sorted)) {
                sorted.put(pkgId, sortByPriority(ORDERED_KEYS, sorted.get(pkgId)));
            }
            lockfile.put("packages", sorted);
        }
        for (String key : new String[]{"specifiers", "dependencies", "devDependencies", "optionalDependencies",
                "time", "patchedDependencies"}) {
            Object value = lockfile.get(key);
            if (Js.truthy(value) && value instanceof Map) {
                lockfile.put(key, KeySorting.sortDirectKeys((Map<String, @Nullable Object>) value));
            }
        }
        return KeySorting.sortKeysByPriority(rootKeysOrder, false, lockfile);
    }

    // the file form holds an object for every importer and entry
    @SuppressWarnings("unchecked")
    private static Object sortByPriority(Map<String, Integer> priority, @Nullable Object value) {
        return KeySorting.sortKeysByPriority(priority, true, (Map<String, @Nullable Object>) value);
    }
}
