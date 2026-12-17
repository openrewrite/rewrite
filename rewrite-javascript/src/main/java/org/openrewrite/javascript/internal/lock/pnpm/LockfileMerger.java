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
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;

/**
 * Port of @pnpm/lockfile.merger src/index.ts (pnpm 11.2.2): the two sides of a lock with git merge conflicts
 * merged into one.
 */
final class LockfileMerger {

    private LockfileMerger() {
    }

    static LockfileObject mergeLockfileChanges(LockfileObject ours, LockfileObject theirs) {
        return mergeLockfileChanges(ours, theirs, PnpmRelease.PORTED);
    }

    /**
     * {@link #mergeLockfileChanges(LockfileObject, LockfileObject)} as {@code release} merges: from 11.28.0 the
     * config fields too ({@link PnpmRelease#keepsTheConfigFieldsOfAMergedLock}).
     */
    @SuppressWarnings("unchecked")
    static LockfileObject mergeLockfileChanges(LockfileObject ours, LockfileObject theirs, PnpmRelease release) {
        LockfileObject newLockfile = new LockfileObject();
        Object theirVersion = theirs.getLockfileVersion();
        Object ourVersion = ours.getLockfileVersion();
        newLockfile.set("lockfileVersion", gt(LockfileReader.comverToSemver(versionString(theirVersion)),
                LockfileReader.comverToSemver(versionString(ourVersion))) ? theirVersion : ourVersion);
        boolean keepsConfig = release.keepsTheConfigFieldsOfAMergedLock();
        if (keepsConfig) {
            Map<String, @Nullable Object> settings = mergeSettings(ours.getSettings(), theirs.getSettings());
            if (settings != null) {
                newLockfile.set("settings", settings);
            }
            Map<String, @Nullable Object> catalogs = mergeCatalogs(ours.getCatalogs(), theirs.getCatalogs());
            if (catalogs != null) {
                newLockfile.set("catalogs", catalogs);
            }
            spreadIfAny(newLockfile, "overrides", ours.getOverrides(), theirs.getOverrides());
            Object packageExtensionsChecksum = orElse(ours.getPackageExtensionsChecksum(),
                    theirs.getPackageExtensionsChecksum());
            if (Js.truthy(packageExtensionsChecksum)) {
                newLockfile.set("packageExtensionsChecksum", packageExtensionsChecksum);
            }
        }
        Object pnpmfileChecksum = ours.getPnpmfileChecksum() != null && ours.getPnpmfileChecksum() != Js.UNDEFINED ?
                ours.getPnpmfileChecksum() : theirs.getPnpmfileChecksum();
        if (Js.truthy(pnpmfileChecksum)) {
            newLockfile.set("pnpmfileChecksum", pnpmfileChecksum);
        }
        if (keepsConfig) {
            Object ourHook = nullish(ours.get(UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK));
            Object untracked = Js.strictEquals(ourHook, nullish(theirs.get(UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK))) ?
                    ourHook : Boolean.TRUE;
            if (untracked != null) {
                newLockfile.set(UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK, untracked);
            }
        }
        Set<@Nullable Object> ignored = new LinkedHashSet<>();
        ignored.addAll(iterable(ours.getIgnoredOptionalDependencies()));
        ignored.addAll(iterable(theirs.getIgnoredOptionalDependencies()));
        if (!ignored.isEmpty()) {
            newLockfile.set("ignoredOptionalDependencies", new ArrayList<>(ignored));
        }
        if (keepsConfig) {
            spreadIfAny(newLockfile, "patchedDependencies", ours.getPatchedDependencies(),
                    theirs.getPatchedDependencies());
            for (String key : new String[]{"neverBuiltDependencies", "onlyBuiltDependencies"}) {
                Set<@Nullable Object> names = new LinkedHashSet<>(iterable(ours.get(key)));
                names.addAll(iterable(theirs.get(key)));
                if (!names.isEmpty()) {
                    newLockfile.set(key, new ArrayList<>(names));
                }
            }
            spreadIfAny(newLockfile, "time", ours.getTime(), theirs.getTime());
        }

        Set<String> importerIds = new LinkedHashSet<>(Js.keys(ours.getImporters()));
        importerIds.addAll(Js.keys(theirs.getImporters()));
        for (String importerId : importerIds) {
            ProjectSnapshot importer = new ProjectSnapshot();
            ProjectSnapshot our = ours.getImporters().get(importerId);
            ProjectSnapshot their = theirs.getImporters().get(importerId);
            for (String key : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
                Map<String, @Nullable String> merged = mergeDict(our == null ? null : our.field(key),
                        their == null ? null : their.field(key), LockfileMerger::mergeVersions);
                importer.setField(key, merged.isEmpty() ? null : merged);
            }
            importer.setSpecifiers(mergeDict(our == null ? null : our.getSpecifiers(),
                    their == null ? null : their.getSpecifiers(), LockfileMerger::takeChangedValue));
            newLockfile.getImporters().put(importerId, importer);
        }

        Map<String, PackageSnapshot> packages = new LinkedHashMap<>();
        Set<String> depPaths = new LinkedHashSet<>();
        if (ours.getPackages() != null) {
            depPaths.addAll(Js.keys(ours.getPackages()));
        }
        if (theirs.getPackages() != null) {
            depPaths.addAll(Js.keys(theirs.getPackages()));
        }
        for (String depPath : depPaths) {
            PackageSnapshot ourPkg = ours.getPackages() == null ? null : ours.getPackages().get(depPath);
            PackageSnapshot theirPkg = theirs.getPackages() == null ? null : theirs.getPackages().get(depPath);
            PackageSnapshot pkg = spread(ourPkg, theirPkg);
            Map<String, @Nullable String> dependencies = mergeDict(ourPkg == null ? null : ourPkg.getDependencies(),
                    theirPkg == null ? null : theirPkg.getDependencies(), LockfileMerger::mergeVersions);
            pkg.setDependencies(dependencies.isEmpty() ? null : dependencies);
            Map<String, @Nullable String> optional = mergeDict(ourPkg == null ? null : ourPkg.getOptionalDependencies(),
                    theirPkg == null ? null : theirPkg.getOptionalDependencies(), LockfileMerger::mergeVersions);
            pkg.setOptionalDependencies(optional.isEmpty() ? null : optional);
            packages.put(depPath, pkg);
        }
        newLockfile.setPackages(packages);
        if (keepsConfig) {
            for (String key : Js.keys(theirs.rest())) {
                if (!KNOWN_KEYS.contains(key) && !newLockfile.rest().containsKey(key)) {
                    newLockfile.set(key, theirs.get(key));
                }
            }
            for (String key : Js.keys(ours.rest())) {
                if (!KNOWN_KEYS.contains(key)) {
                    newLockfile.set(key, ours.get(key));
                }
            }
        }
        return newLockfile;
    }

    private static final String UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK = "untrackedPnpmfileReadPackageHook";

    private static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(Arrays.asList("catalogs",
            "ignoredOptionalDependencies", "importers", "lockfileVersion", "neverBuiltDependencies",
            "onlyBuiltDependencies", "overrides", "packageExtensionsChecksum", "packages", "patchedDependencies",
            "pnpmfileChecksum", "settings", "snapshots", "time", UNTRACKED_PNPMFILE_READ_PACKAGE_HOOK));

    private static @Nullable Object nullish(@Nullable Object value) {
        return value == Js.UNDEFINED ? null : value;
    }

    // a ?? b
    private static @Nullable Object orElse(@Nullable Object a, @Nullable Object b) {
        return nullish(a) != null ? a : b;
    }

    // if (ours.key || theirs.key) { {...ours.key, ...theirs.key}, set where not empty }
    @SuppressWarnings("unchecked")
    private static void spreadIfAny(LockfileObject newLockfile, String key, @Nullable Object ours,
                                    @Nullable Object theirs) {
        if (!Js.truthy(ours) && !Js.truthy(theirs)) {
            return;
        }
        Map<String, @Nullable Object> spread = new LinkedHashMap<>();
        for (Object side : new Object[]{ours, theirs}) {
            if (side instanceof Map) {
                for (String k : Js.keys((Map<String, @Nullable Object>) side)) {
                    spread.put(k, ((Map<String, @Nullable Object>) side).get(k));
                }
            } else if (Js.truthy(side)) {
                throw new CannotKnow("what pnpm makes of a merged lock's " + key + " (" + Js.typeOf(side) +
                                     ", where pnpm spreads an object)");
            }
        }
        if (!spread.isEmpty()) {
            newLockfile.set(key, spread);
        }
    }

    // mergeSettings (11.28.0)
    private static @Nullable Map<String, @Nullable Object> mergeSettings(@Nullable Object ours,
                                                                       @Nullable Object theirs) {
        if (!Js.truthy(ours) && !Js.truthy(theirs)) {
            return null;
        }
        Map<String, @Nullable Object> settings = new LinkedHashMap<>();
        for (String key : new String[]{"autoInstallPeers", "excludeLinksFromLockfile", "dedupePeers",
                "injectWorkspacePackages", "peersSuffixMaxLength"}) {
            Object our = nullish(property(ours, key));
            Object their = nullish(property(theirs, key));
            if (our == null && their == null) {
                continue;
            }
            if ("dedupePeers".equals(key) || "peersSuffixMaxLength".equals(key)) {
                settings.put(key, our != null ? our : their);
            } else {
                Object a = our != null ? our : Boolean.FALSE;
                settings.put(key, Js.truthy(a) ? a : their != null ? their : Boolean.FALSE);
            }
        }
        return settings.isEmpty() ? null : settings;
    }

    // mergeCatalogs (11.28.0)
    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, @Nullable Object> mergeCatalogs(@Nullable Object ours,
                                                                       @Nullable Object theirs) {
        if (!Js.truthy(ours) && !Js.truthy(theirs)) {
            return null;
        }
        Map<String, @Nullable Object> merged = new LinkedHashMap<>();
        Set<String> catalogNames = new LinkedHashSet<>(keysOf(ours));
        catalogNames.addAll(keysOf(theirs));
        for (String catalogName : catalogNames) {
            Object ourCatalog = orElse(property(ours, catalogName), Collections.emptyMap());
            Object theirCatalog = orElse(property(theirs, catalogName), Collections.emptyMap());
            Map<String, @Nullable Object> mergedCatalog = new LinkedHashMap<>();
            Set<String> depNames = new LinkedHashSet<>(keysOf(ourCatalog));
            depNames.addAll(keysOf(theirCatalog));
            for (String depName : depNames) {
                Object ourEntry = property(ourCatalog, depName);
                Object theirEntry = property(theirCatalog, depName);
                if (Js.truthy(ourEntry) && Js.truthy(theirEntry)) {
                    Object ourSpecifier = property(ourEntry, "specifier");
                    Object theirSpecifier = property(theirEntry, "specifier");
                    Object ourVersion = property(ourEntry, "version");
                    Object theirVersion = property(theirEntry, "version");
                    if (!(isStringOrAbsent(ourSpecifier) && isStringOrAbsent(theirSpecifier) &&
                          isStringOrAbsent(ourVersion) && isStringOrAbsent(theirVersion))) {
                        throw new CannotKnow("what pnpm makes of the catalog entries of " + depName + " on both " +
                                             "sides of a merge conflict that are no strings");
                    }
                    Map<String, @Nullable Object> entry = new LinkedHashMap<>();
                    entry.put("specifier", takeChangedValue((String) nullish(ourSpecifier),
                            (String) nullish(theirSpecifier)));
                    entry.put("version", mergeVersions((String) nullish(ourVersion), (String) nullish(theirVersion)));
                    mergedCatalog.put(depName, entry);
                } else {
                    mergedCatalog.put(depName, nullish(ourEntry) != null ? ourEntry : theirEntry);
                }
            }
            merged.put(catalogName, mergedCatalog);
        }
        return merged.isEmpty() ? null : merged;
    }

    private static boolean isStringOrAbsent(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED || value instanceof String;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object property(@Nullable Object value, String key) {
        return value instanceof Map ? ((Map<String, @Nullable Object>) value).get(key) : null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> keysOf(@Nullable Object value) {
        return value instanceof Map ? Js.keys((Map<String, @Nullable Object>) value) : Collections.emptyList();
    }

    // {...ourPkg, ...theirPkg}
    private static PackageSnapshot spread(@Nullable PackageSnapshot ours, @Nullable PackageSnapshot theirs) {
        PackageSnapshot pkg = ours == null ? new PackageSnapshot() : ours.copy();
        if (theirs == null) {
            return pkg;
        }
        if (theirs.getId() != null) {
            pkg.setId(theirs.getId());
        }
        if (theirs.getName() != null) {
            pkg.setName(theirs.getName());
        }
        if (theirs.getVersion() != null) {
            pkg.setVersion(theirs.getVersion());
        }
        if (theirs.getResolution() != null) {
            pkg.setResolution(theirs.getResolution());
        }
        if (theirs.getEngines() != null) {
            pkg.setEngines(theirs.getEngines());
        }
        if (theirs.getCpu() != null) {
            pkg.setCpu(theirs.getCpu());
        }
        if (theirs.getOs() != null) {
            pkg.setOs(theirs.getOs());
        }
        if (theirs.getLibc() != null) {
            pkg.setLibc(theirs.getLibc());
        }
        if (theirs.getDeprecated() != null) {
            pkg.setDeprecated(theirs.getDeprecated());
        }
        if (theirs.getHasBin() != null) {
            pkg.setHasBin(theirs.getHasBin());
        }
        if (theirs.getBundledDependencies() != null) {
            pkg.setBundledDependencies(theirs.getBundledDependencies());
        }
        if (theirs.getPeerDependencies() != null) {
            pkg.setPeerDependencies(theirs.getPeerDependencies());
        }
        if (theirs.getPeerDependenciesMeta() != null) {
            pkg.setPeerDependenciesMeta(theirs.getPeerDependenciesMeta());
        }
        if (theirs.getTransitivePeerDependencies() != null) {
            pkg.setTransitivePeerDependencies(theirs.getTransitivePeerDependencies());
        }
        if (theirs.getOptional() != null) {
            pkg.setOptional(theirs.getOptional());
        }
        return pkg;
    }

    private static Map<String, @Nullable String> mergeDict(@Nullable Map<String, @Nullable String> ourDict,
                                                           @Nullable Map<String, @Nullable String> theirDict,
                                                           BinaryOperator<@Nullable String> valueMerger) {
        Map<String, @Nullable String> ours = ourDict == null ? new LinkedHashMap<>() : ourDict;
        Map<String, @Nullable String> theirs = theirDict == null ? new LinkedHashMap<>() : theirDict;
        Map<String, @Nullable String> newDict = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(Js.keys(ours));
        keys.addAll(Js.keys(theirs));
        for (String key : keys) {
            String changedValue = valueMerger.apply(ours.get(key), theirs.get(key));
            if (changedValue != null && !changedValue.isEmpty()) {
                newDict.put(key, changedValue);
            }
        }
        return newDict;
    }

    private static @Nullable String takeChangedValue(@Nullable String ourValue, @Nullable String theirValue) {
        if (Js.strictEquals(ourValue, theirValue) || theirValue == null) {
            return ourValue;
        }
        return theirValue;
    }

    private static @Nullable String mergeVersions(@Nullable String ourValue, @Nullable String theirValue) {
        if (Js.strictEquals(ourValue, theirValue) || theirValue == null || theirValue.isEmpty()) {
            return ourValue;
        }
        if (ourValue == null || ourValue.isEmpty()) {
            return theirValue;
        }
        String ourVersion = ourValue.split("\\(", -1)[0];
        String theirVersion = theirValue.split("\\(", -1)[0];
        String validOurVersion = NodeSemver.valid(ourVersion, NodeSemver.Options.DEFAULT);
        String validTheirVersion = NodeSemver.valid(theirVersion, NodeSemver.Options.DEFAULT);
        if (validOurVersion != null && validTheirVersion != null) {
            return gt(ourVersion, theirVersion) ? ourValue : theirValue;
        }
        return theirValue;
    }

    private static boolean gt(String a, String b) {
        return NodeSemver.compare(a, b, NodeSemver.Options.DEFAULT) > 0;
    }

    // lockfileVersion.toString(): undefined throws, as JavaScript does reading a property of it
    private static String versionString(@Nullable Object version) {
        if (version == null || version == Js.UNDEFINED) {
            throw new LockfileFormatConverters.TypeError("Cannot read properties of " + Js.string(version) +
                                                         " (reading 'toString')");
        }
        return Js.string(version);
    }

    private static List<@Nullable Object> iterable(@Nullable Object value) {
        List<@Nullable Object> out = new ArrayList<>();
        if (value == null || value == Js.UNDEFINED) {
            return out;
        }
        if (value instanceof List) {
            out.addAll((List<?>) value);
            return out;
        }
        if (value instanceof String) {
            for (char c : ((String) value).toCharArray()) {
                out.add(String.valueOf(c));
            }
            return out;
        }
        throw new LockfileFormatConverters.TypeError(Js.string(value) + " is not iterable");
    }
}
