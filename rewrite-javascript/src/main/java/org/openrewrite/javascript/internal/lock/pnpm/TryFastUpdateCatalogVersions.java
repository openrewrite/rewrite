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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateCatalogVersions.ts (pnpm 11.21.0): a catalog entry
 * moved to an exact version its locked one does not satisfy, which nothing but the importers referencing it reaches,
 * rewritten as an exact override would be, without resolving.
 */
final class TryFastUpdateCatalogVersions {

    private TryFastUpdateCatalogVersions() {
    }

    enum CatalogVersionRewrite {
        /**
         * Every entry that moved was rewritten.
         */
        APPLIED,

        /**
         * No entry moved to a version the locked one cannot satisfy.
         */
        NOTHING_TO_MOVE,

        /**
         * An entry moved but the rewrite cannot express it; the resolver must run.
         */
        UNSUPPORTED
    }

    @SuppressWarnings("unchecked")
    static CatalogVersionRewrite tryFastUpdateCatalogVersions(
            LockfileObject lockfile, Map<String, @Nullable Map<String, @Nullable Object>> catalogs,
            TryFastUpdateOverrides.Options opts) {
        if (!TryFastUpdateCatalogs.catalogReferencesHaveSnapshots(lockfile, catalogs)) {
            return CatalogVersionRewrite.UNSUPPORTED;
        }
        if (!(lockfile.getCatalogs() instanceof Map)) {
            return CatalogVersionRewrite.NOTHING_TO_MOVE;
        }
        PnpmRelease release = opts.getRelease();
        List<TryFastUpdateOverrides.FastOverride> fastOverrides = new ArrayList<>();
        Map<String, @Nullable Object> rewritten = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> catalog :
                ((Map<String, @Nullable Object>) lockfile.getCatalogs()).entrySet()) {
            String catalogName = catalog.getKey();
            Map<String, @Nullable Object> entries = new LinkedHashMap<>();
            rewritten.put(catalogName, entries);
            if (!(catalog.getValue() instanceof Map)) {
                continue;
            }
            for (Map.Entry<String, @Nullable Object> lockEntry :
                    ((Map<String, @Nullable Object>) catalog.getValue()).entrySet()) {
                String alias = lockEntry.getKey();
                Map<String, @Nullable Object> entry = lockEntry.getValue() instanceof Map ?
                        (Map<String, @Nullable Object>) lockEntry.getValue() : Collections.emptyMap();
                Map<String, @Nullable Object> configured = catalogs.get(catalogName);
                Object specifier = configured == null ? null : configured.get(alias);
                if (specifier == null || specifier == Js.UNDEFINED) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                if (Js.strictEquals(specifier, entry.get("specifier"))) {
                    entries.put(alias, lockEntry.getValue());
                    continue;
                }
                if (TryFastUpdateCatalogs.directoryPeerReferencesCatalog(lockfile, catalogName, alias, release)) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                Object version = entry.get("version");
                if (!(version instanceof String) ||
                    NodeSemver.valid((String) version, NodeSemver.Options.DEFAULT) == null) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                if (!(specifier instanceof String)) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                String range = (String) specifier;
                if (release.underSemver(semver -> NodeSemver.validRange(range,
                        NodeSemver.Options.DEFAULT.release(semver))) != null &&
                    release.underSemver(semver -> NodeSemver.satisfies((String) version, range,
                            NodeSemver.Options.DEFAULT.release(semver)))) {
                    entries.put(alias, catalogEntry(range, (String) version));
                    continue;
                }
                String wanted = NodeSemver.valid(range, NodeSemver.Options.DEFAULT);
                if (wanted == null) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                if (!catalogEntryIsSoleReference(lockfile, catalogName, alias)) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                // 11.22.0: an override of the alias, not one of a parent's edge, has the last word on its version
                if (opts.isComposes() && isOverridden(alias, opts.getParsedOverrides())) {
                    return CatalogVersionRewrite.UNSUPPORTED;
                }
                fastOverrides.add(new TryFastUpdateOverrides.FastOverride(alias, wanted, (String) version, null));
                entries.put(alias, catalogEntry(range, wanted));
            }
        }
        if (fastOverrides.isEmpty()) {
            return CatalogVersionRewrite.NOTHING_TO_MOVE;
        }
        return TryFastUpdateOverrides.applyFastRewrite(lockfile, fastOverrides, opts,
                Collections.<String, @Nullable Object>singletonMap("catalogs", rewritten)) ?
                CatalogVersionRewrite.APPLIED : CatalogVersionRewrite.UNSUPPORTED;
    }

    private static boolean isOverridden(String alias, List<ParseOverrides.VersionOverride> parsedOverrides) {
        for (ParseOverrides.VersionOverride override : parsedOverrides) {
            if (override.getParentPkg() == null && override.getTargetPkg().getName().equals(alias)) {
                return true;
            }
        }
        return false;
    }

        private static Map<String, @Nullable Object> catalogEntry(String specifier, String version) {
        Map<String, @Nullable Object> entry = new LinkedHashMap<>();
        entry.put("specifier", specifier);
        entry.put("version", version);
        return entry;
    }

    // whether the catalog entry is the only thing in the lock that reaches alias
    private static boolean catalogEntryIsSoleReference(LockfileObject lockfile, String catalogName, String alias) {
        for (ProjectSnapshot importer : lockfile.getImporters().values()) {
            for (String depField : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
                Map<String, @Nullable String> refs = importer.field(depField);
                if (refs == null || refs.get(alias) == null) {
                    continue;
                }
                String specifier = importer.getSpecifiers().get(alias);
                if (!catalogName.equals(Catalogs.parseCatalogProtocol(specifier == null ? "" : specifier))) {
                    return false;
                }
            }
        }
        if (lockfile.getPackages() != null) {
            for (PackageSnapshot snapshot : lockfile.getPackages().values()) {
                if (snapshot.getDependencies() != null && snapshot.getDependencies().get(alias) != null ||
                    snapshot.getOptionalDependencies() != null &&
                    snapshot.getOptionalDependencies().get(alias) != null) {
                    return false;
                }
            }
        }
        return true;
    }
}
