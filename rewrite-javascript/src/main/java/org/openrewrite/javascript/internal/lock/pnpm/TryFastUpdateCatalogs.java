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
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateCatalogs.ts (pnpm 11.18.0): a catalog entry whose
 * locked version its changed specifier still admits is written beside that version, and one no longer in the
 * catalogs nor referenced is dropped, without resolving.
 */
final class TryFastUpdateCatalogs {

    private TryFastUpdateCatalogs() {
    }

    @SuppressWarnings("unchecked")
    static boolean tryFastUpdateCatalogs(LockfileObject lockfile,
                                         Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
                                         Map<String, String> overrides, PnpmRelease release) {
        for (String specifier : overrides.values()) {
            if (Catalogs.parseCatalogProtocol(specifier) != null) {
                return false;
            }
        }
        if (!catalogReferencesHaveSnapshots(lockfile, catalogs)) {
            return false;
        }
        Map<String, @Nullable Object> lockfileCatalogs = lockfile.getCatalogs() instanceof Map ?
                (Map<String, @Nullable Object>) lockfile.getCatalogs() : null;

        boolean changed = false;
        Map<String, @Nullable Object> updated = new LinkedHashMap<>();
        if (lockfileCatalogs != null) {
            for (Map.Entry<String, @Nullable Object> catalog : lockfileCatalogs.entrySet()) {
                Map<String, @Nullable Object> entries = new LinkedHashMap<>();
                if (catalog.getValue() instanceof Map) {
                    for (Map.Entry<String, @Nullable Object> lockEntry :
                            ((Map<String, @Nullable Object>) catalog.getValue()).entrySet()) {
                        String alias = lockEntry.getKey();
                        Object entry = lockEntry.getValue();
                        Object specifier = catalogEntry(catalogs.get(catalog.getKey()), alias);
                        if (specifier == null) {
                            if (catalogEntryIsReferenced(lockfile, catalog.getKey(), alias, release) ||
                                directoryPeerReferencesCatalog(lockfile, catalog.getKey(), alias, release)) {
                                entries.put(alias, entry);
                                continue;
                            }
                            changed = true;
                            continue;
                        }
                        Object lockedSpecifier = entry instanceof Map ? ((Map<String, @Nullable Object>) entry)
                                .get("specifier") : null;
                        if (Js.strictEquals(specifier, lockedSpecifier)) {
                            entries.put(alias, entry);
                            continue;
                        }
                        Object version = entry instanceof Map ? ((Map<String, @Nullable Object>) entry)
                                .get("version") : null;
                        if (!(version instanceof String) || !(specifier instanceof String) ||
                            NodeSemver.valid((String) version, NodeSemver.Options.DEFAULT) == null ||
                            release.underSemver(semver -> NodeSemver.validRange((String) specifier,
                                    NodeSemver.Options.DEFAULT.release(semver))) == null ||
                            !release.underSemver(semver -> NodeSemver.satisfies((String) version,
                                    (String) specifier, NodeSemver.Options.DEFAULT.release(semver))) ||
                            directoryPeerReferencesCatalog(lockfile, catalog.getKey(), alias, release)) {
                            entries.put(alias, entry);
                            continue;
                        }
                        changed = true;
                        Map<String, @Nullable Object> rewritten = new LinkedHashMap<>();
                        rewritten.put("specifier", specifier);
                        rewritten.put("version", version);
                        entries.put(alias, rewritten);
                    }
                }
                if (!entries.isEmpty()) {
                    updated.put(catalog.getKey(), entries);
                }
            }
        }

        if (!changed) {
            return false;
        }
        lockfile.set("catalogs", updated.isEmpty() ? Js.UNDEFINED : updated);
        return true;
    }

    private static @Nullable Object catalogEntry(@Nullable Object catalog, String alias) {
        return catalog instanceof Map ? ((Map<?, ?>) catalog).get(alias) : null;
    }

    /**
     * {@code catalogReferencesHaveSnapshots}: every catalog an importer references has the entry in the catalogs and
     * in the lock.
     */
    @SuppressWarnings("unchecked")
    static boolean catalogReferencesHaveSnapshots(LockfileObject lockfile,
                                                  Map<String, @Nullable Map<String, @Nullable Object>> catalogs) {
        Map<String, @Nullable Object> lockfileCatalogs = lockfile.getCatalogs() instanceof Map ?
                (Map<String, @Nullable Object>) lockfile.getCatalogs() : null;
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            for (Map.Entry<String, @Nullable String> specifier : importer.getSpecifiers().entrySet()) {
                String catalogName = specifier.getValue() == null ? null :
                        Catalogs.parseCatalogProtocol(specifier.getValue());
                if (catalogName != null && (catalogEntry(catalogs.get(catalogName), specifier.getKey()) == null ||
                                            lockfileCatalogs == null ||
                                            catalogEntry(lockfileCatalogs.get(catalogName),
                                                    specifier.getKey()) == null)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * {@code pruneUnreferencedCatalogEntries} (11.21.0): the lock's catalog entries no importer references any more
     * dropped, and a catalog left empty, as a full resolution records them.
     */
    @SuppressWarnings("unchecked")
    static void pruneUnreferencedCatalogEntries(LockfileObject lockfile, PnpmRelease release) {
        if (!(lockfile.getCatalogs() instanceof Map)) {
            return;
        }
        Map<String, @Nullable Object> lockfileCatalogs = (Map<String, @Nullable Object>) lockfile.getCatalogs();
        for (String catalogName : new ArrayList<>(lockfileCatalogs.keySet())) {
            Object catalog = lockfileCatalogs.get(catalogName);
            if (!(catalog instanceof Map)) {
                continue;
            }
            Map<String, @Nullable Object> entries = (Map<String, @Nullable Object>) catalog;
            entries.keySet().removeIf(alias -> !catalogEntryIsReferenced(lockfile, catalogName, alias, release) &&
                                              !directoryPeerReferencesCatalog(lockfile, catalogName, alias, release));
            if (entries.isEmpty()) {
                lockfileCatalogs.remove(catalogName);
            }
        }
        if (lockfileCatalogs.isEmpty()) {
            lockfile.set("catalogs", Js.UNDEFINED);
        }
    }

    // directoryPeerCatalogLookup (PnpmRelease#recordsTheCatalogEntriesOfDirectoryPeers), asked where one does
    static boolean directoryPeerReferencesCatalog(LockfileObject lockfile, String catalogName, String alias,
                                                  PnpmRelease release) {
        if (lockfile.getPackages() != null) {
            for (PackageSnapshot pkg : lockfile.getPackages().values()) {
                if (pkg.getResolution() == null || !"directory".equals(pkg.getResolution().get("type")) ||
                    !(pkg.getPeerDependencies() instanceof Map)) {
                    continue;
                }
                Object specifier = ((Map<?, ?>) pkg.getPeerDependencies()).get(alias);
                if (specifier instanceof String &&
                    catalogName.equals(Catalogs.parseCatalogProtocol((String) specifier))) {
                    return release.recordsTheCatalogEntriesOfDirectoryPeers();
                }
            }
        }
        return false;
    }

    // an importer references the entry: from 11.21.0 by the catalog its specifier parses to, catalog:default too
    // (PnpmRelease#readsCatalogDefaultAsTheDefaultCatalog); before, by the protocol rebuilt from the catalog's name
    private static boolean catalogEntryIsReferenced(LockfileObject lockfile, String catalogName, String alias,
                                                    PnpmRelease release) {
        String protocol = "default".equals(catalogName) ? "catalog:" : "catalog:" + catalogName;
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            String specifier = importer.getSpecifiers().get(alias);
            if (protocol.equals(specifier) ||
                specifier != null && catalogName.equals(Catalogs.parseCatalogProtocol(specifier)) &&
                release.readsCatalogDefaultAsTheDefaultCatalog()) {
                return true;
            }
        }
        return false;
    }
}
