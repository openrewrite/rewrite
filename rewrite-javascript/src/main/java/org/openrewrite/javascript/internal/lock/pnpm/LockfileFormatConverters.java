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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Port of @pnpm/lockfile.fs src/lockfileFormatConverters.ts (pnpm 11.2.2); a value of a type
 * pnpm does not write is cannot-know. For pnpm 8 ({@link PnpmRelease#writesALockfileV6}), of @pnpm/lockfile-file
 * src/experiments/inlineSpecifiersLockfileConverters.ts, read.ts' convertFromLockfileFileMutable and write.ts'
 * normalizeLockfile (pnpm 8.15.9): the lockfile v6 to and from the port's lockfile v9 form, whose keys and alias refs
 * lack the leading {@code /} of a registry package's ({@link DepPath#toLockfileV6DepPath}).
 */
final class LockfileFormatConverters {

    private static final Pattern LOCAL_TARBALL_RE = Pattern.compile("\\.(?:tgz|tar\\.gz|tar)\\z",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern BZIP2_TARBALL_RE = Pattern.compile("\\.(?:tar\\.bz2|tbz2|tbz)\\z",
            Pattern.CASE_INSENSITIVE);

    private static final List<String> SNAPSHOT_KEYS = Arrays.asList("dependencies", "optionalDependencies",
            "transitivePeerDependencies", "optional", "id");

    private static final List<String> PACKAGE_KEYS = Arrays.asList("bundledDependencies", "cpu",
            "deprecated", "engines", "hasBin", "libc", "name", "os", "peerDependencies", "peerDependenciesMeta",
            "resolution", "version");

    private LockfileFormatConverters() {
    }

    /**
     * A JavaScript {@code TypeError} pnpm's code raises over a malformed lock; the reader reports it as the
     * lock pnpm calls broken.
     */
    static final class TypeError extends RuntimeException {
        TypeError(String message) {
            super(message);
        }
    }

    private static final Pattern PEERS_SUFFIXES_AT_END = Pattern.compile("(\\([^)]+\\))+\\z");

    /**
     * The file form {@code release} writes of the lock: pnpm 8's lockfile v6 without importers for a single project
     * unless {@code forceSharedFormat} ({@link PnpmRelease#writesASingleProjectLockWithoutImporters}), else
     * {@link #convertToLockfileFile(LockfileObject, PnpmRelease)}.
     */
    static Map<String, @Nullable Object> convertToLockfileFile(LockfileObject lockfile, PnpmRelease release,
                                                               boolean forceSharedFormat) {
        if (release.writesALockfileV6()) {
            return normalizeLockfileV6(convertToInlineSpecifiersFormat(lockfile),
                    forceSharedFormat || !release.writesASingleProjectLockWithoutImporters());
        }
        return convertToLockfileFile(lockfile, release);
    }

    // pnpm 8's convertToInlineSpecifiersFormat of a lock whose lockfileVersion is 6.x
    private static Map<String, @Nullable Object> convertToInlineSpecifiersFormat(LockfileObject lockfile) {
        Map<String, @Nullable Object> packages = new LinkedHashMap<>();
        if (lockfile.getPackages() != null) {
            for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
                packages.put(DepPath.toLockfileV6DepPath(entry.getKey()), toLockfileV6Entry(entry.getValue()));
            }
        }
        Map<String, @Nullable Object> newLockfile = new LinkedHashMap<>(lockfile.getRest());
        Object catalogs = newLockfile.remove("catalogs");
        if (!isNullish(catalogs) && !isEmpty(catalogs)) {
            throw new CannotKnow("the lockfile v6 of catalogs, which pnpm 8 has none of");
        }
        newLockfile.put("packages", packages);
        Object version = lockfile.getLockfileVersion();
        if (version == null || version == Js.UNDEFINED) {
            throw new TypeError("Cannot read properties of " + (version == null ? "null" : "undefined") +
                                " (reading 'toString')");
        }
        newLockfile.put("lockfileVersion", Js.string(version));
        Map<String, @Nullable Object> importers = new LinkedHashMap<>();
        for (Map.Entry<String, ProjectSnapshot> importer : lockfile.getImporters().entrySet()) {
            ProjectSnapshot projectSnapshot = importer.getValue();
            Map<String, @Nullable Object> rest = new LinkedHashMap<>();
            if (projectSnapshot.getDependenciesMeta() != null) {
                rest.put("dependenciesMeta", projectSnapshot.getDependenciesMeta());
            }
            if (projectSnapshot.getPublishDirectory() != null) {
                rest.put("publishDirectory", projectSnapshot.getPublishDirectory());
            }
            Map<String, @Nullable String> specifiers = projectSnapshot.getSpecifiers();
            rest.put("dependencies", inlineV6(projectSnapshot.getDependencies(), specifiers));
            rest.put("optionalDependencies", inlineV6(projectSnapshot.getOptionalDependencies(), specifiers));
            rest.put("devDependencies", inlineV6(projectSnapshot.getDevDependencies(), specifiers));
            importers.put(importer.getKey(), rest);
        }
        newLockfile.put("importers", importers);
        Object time = newLockfile.get("time");
        if (Js.truthy(time) && time instanceof Map) {
            Map<String, @Nullable Object> rekeyed = new LinkedHashMap<>();
            for (Map.Entry<String, @Nullable Object> entry : Js.entries(time)) {
                rekeyed.put(DepPath.toLockfileV6DepPath(entry.getKey()), entry.getValue());
            }
            newLockfile.put("time", rekeyed);
        }
        return newLockfile;
    }

    private static @Nullable Object inlineV6(@Nullable Map<String, @Nullable String> resolvedDependencies,
                                             Map<String, @Nullable String> specifiers) {
        if (resolvedDependencies == null) {
            return Js.UNDEFINED;
        }
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        for (String depName : Js.keys(resolvedDependencies)) {
            Map<String, @Nullable Object> ref = new LinkedHashMap<>();
            ref.put("specifier", specifiers.containsKey(depName) ? specifiers.get(depName) : Js.UNDEFINED);
            String version = resolvedDependencies.get(depName);
            ref.put("version", version == null ? Js.UNDEFINED : DepPath.toLockfileV6Ref(version));
            out.put(depName, ref);
        }
        return out;
    }

    // pnpm 8's normalizeLockfile under includeEmptySpecifiersField false, as for a lockfile v6
    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> normalizeLockfileV6(Map<String, @Nullable Object> lockfile,
                                                                     boolean forceSharedFormat) {
        Map<String, @Nullable Object> fileImporters = (Map<String, @Nullable Object>) lockfile.get("importers");
        Map<String, @Nullable Object> lockfileToSave = new LinkedHashMap<>(lockfile);
        if (!forceSharedFormat && Js.keys(fileImporters).equals(Collections.singletonList("."))) {
            lockfileToSave.putAll((Map<String, @Nullable Object>) fileImporters.get("."));
            lockfileToSave.remove("importers");
            for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                if (isEmpty(lockfileToSave.get(depType))) {
                    lockfileToSave.remove(depType);
                }
            }
        } else {
            Map<String, @Nullable Object> importers = new LinkedHashMap<>();
            for (String importerId : Js.keys(fileImporters)) {
                Map<String, @Nullable Object> importer = (Map<String, @Nullable Object>) fileImporters.get(importerId);
                Map<String, @Nullable Object> normalized = new LinkedHashMap<>();
                Object dependenciesMeta = importer.get("dependenciesMeta");
                if (!isNullish(dependenciesMeta) && !isEmpty(dependenciesMeta)) {
                    normalized.put("dependenciesMeta", dependenciesMeta);
                }
                for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                    Object deps = importer.get(depType);
                    if (!isEmpty(isNullish(deps) ? new LinkedHashMap<>() : deps)) {
                        normalized.put(depType, deps);
                    }
                }
                if (Js.truthy(importer.get("publishDirectory"))) {
                    normalized.put("publishDirectory", importer.get("publishDirectory"));
                }
                importers.put(importerId, normalized);
            }
            lockfileToSave.put("importers", importers);
        }
        Object packages = lockfileToSave.get("packages");
        if (isEmpty(packages) || isNullish(packages)) {
            lockfileToSave.remove("packages");
        }
        if (Js.truthy(lockfileToSave.get("time"))) {
            lockfileToSave.put("time", pruneTimeInLockfileV6(lockfileToSave.get("time"), fileImporters));
        }
        for (String key : new String[]{"overrides", "patchedDependencies"}) {
            Object value = lockfileToSave.get(key);
            if (!isNullish(value) && isEmpty(value)) {
                lockfileToSave.remove(key);
            }
        }
        Object neverBuilt = lockfileToSave.get("neverBuiltDependencies");
        if (!isNullish(neverBuilt)) {
            if (isEmpty(neverBuilt)) {
                lockfileToSave.remove("neverBuiltDependencies");
            } else {
                lockfileToSave.put("neverBuiltDependencies", sorted(neverBuilt));
            }
        }
        Object onlyBuilt = lockfileToSave.get("onlyBuiltDependencies");
        if (!isNullish(onlyBuilt)) {
            lockfileToSave.put("onlyBuiltDependencies", sorted(onlyBuilt));
        }
        if (!Js.truthy(undefinedToNull(lockfileToSave.get("packageExtensionsChecksum")))) {
            lockfileToSave.remove("packageExtensionsChecksum");
        }
        return lockfileToSave;
    }

    // Array.prototype.sort without a comparator: by the values' strings, undefined last
    private static Object sorted(Object list) {
        if (!(list instanceof List)) {
            throw new CannotKnow("what pnpm sorts of a built-dependency list that is " + describe(list));
        }
        List<@Nullable Object> copy = new ArrayList<>((List<?>) list);
        copy.sort((a, b) -> a == Js.UNDEFINED ? (b == Js.UNDEFINED ? 0 : 1) : b == Js.UNDEFINED ? -1 :
                Js.string(a).compareTo(Js.string(b)));
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> pruneTimeInLockfileV6(@Nullable Object time,
                                                                       Map<String, @Nullable Object> importers) {
        Set<String> rootDepPaths = new HashSet<>();
        for (Object importer : importers.values()) {
            for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                Object deps = ((Map<String, @Nullable Object>) importer).get(depType);
                if (!(deps instanceof Map)) {
                    continue;
                }
                for (Map.Entry<String, @Nullable Object> dep : ((Map<String, @Nullable Object>) deps).entrySet()) {
                    Object ref = dep.getValue();
                    if (ref instanceof Map && Js.truthy(((Map<String, @Nullable Object>) ref).get("version"))) {
                        ref = ((Map<String, @Nullable Object>) ref).get("version");
                    }
                    if (!(ref instanceof String)) {
                        throw new TypeError("ref.indexOf is not a function");
                    }
                    String reference = (String) ref;
                    int suffixStart = reference.indexOf('(');
                    String refWithoutPeerSuffix = suffixStart == -1 ? reference : reference.substring(0, suffixStart);
                    String depPath = refToRelativeV6(refWithoutPeerSuffix, dep.getKey());
                    if (depPath == null) {
                        continue;
                    }
                    rootDepPaths.add(depPath);
                }
            }
        }
        Map<String, @Nullable Object> pruned = new LinkedHashMap<>();
        if (time instanceof Map) {
            for (String depPath : Js.keys((Map<String, @Nullable Object>) time)) {
                if (rootDepPaths.contains(depPath)) {
                    pruned.put(depPath, ((Map<String, @Nullable Object>) time).get(depPath));
                }
            }
        }
        return pruned;
    }

    // write.ts' own refToRelative
    private static @Nullable String refToRelativeV6(String reference, String pkgName) {
        if (reference.startsWith("link:")) {
            return null;
        }
        if (reference.startsWith("file:")) {
            return reference;
        }
        if (!reference.contains("/") || !PEERS_SUFFIXES_AT_END.matcher(reference).replaceFirst("").contains("/")) {
            return "/" + pkgName + "@" + reference;
        }
        return reference;
    }

    private static boolean isNullish(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED;
    }

    private static Map<String, @Nullable Object> toLockfileV6Entry(PackageSnapshot pkg) {
        Map<String, @Nullable Object> out = toFileEntry(pkg);
        if (pkg.getDependencies() != null) {
            out.put("dependencies", lockfileV6Refs(pkg.getDependencies()));
        }
        if (pkg.getOptionalDependencies() != null) {
            out.put("optionalDependencies", lockfileV6Refs(pkg.getOptionalDependencies()));
        }
        putIfPresent(out, "prepare", pkg.getPrepare());
        putIfPresent(out, "requiresBuild", pkg.getRequiresBuild());
        putIfPresent(out, "dev", pkg.getDev());
        putIfPresent(out, "patched", pkg.getPatched());
        return out;
    }

    private static Map<String, @Nullable Object> lockfileV6Refs(Map<String, @Nullable String> refs) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable String> ref : refs.entrySet()) {
            out.put(ref.getKey(), ref.getValue() == null ? Js.UNDEFINED : DepPath.toLockfileV6Ref(ref.getValue()));
        }
        return out;
    }

    static Map<String, @Nullable Object> convertToLockfileFile(LockfileObject lockfile) {
        return convertToLockfileFile(lockfile, PnpmRelease.PORTED);
    }

    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> convertToLockfileFile(LockfileObject lockfile, PnpmRelease release) {
        Map<String, @Nullable Object> packages = new LinkedHashMap<>();
        Map<String, @Nullable Object> snapshots = new LinkedHashMap<>();
        if (lockfile.getPackages() != null) {
            for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
                String depPath = entry.getKey();
                Map<String, @Nullable Object> pkg = toFileEntry(entry.getValue());
                snapshots.put(depPath, pick(SNAPSHOT_KEYS, pkg));
                String pkgId = DepPath.removeSuffix(depPath);
                if (!Js.truthy(packages.get(pkgId))) {
                    packages.put(pkgId, pick(PACKAGE_KEYS, pkg));
                }
            }
        }
        Map<String, @Nullable Object> newLockfile = new LinkedHashMap<>(lockfile.getRest());
        newLockfile.put("snapshots", snapshots);
        newLockfile.put("packages", packages);
        newLockfile.put("lockfileVersion", LockfileObject.LOCKFILE_VERSION);
        Map<String, @Nullable Object> importers = new LinkedHashMap<>();
        for (Map.Entry<String, ProjectSnapshot> importer : lockfile.getImporters().entrySet()) {
            importers.put(importer.getKey(), convertProjectSnapshotToInlineSpecifiersFormat(importer.getValue()));
        }
        newLockfile.put("importers", importers);
        Object settings = newLockfile.get("settings");
        if (settings instanceof Map) {
            Map<String, @Nullable Object> s = (Map<String, @Nullable Object>) settings;
            if (Js.strictEquals(s.get("peersSuffixMaxLength"), 1000.0)) {
                Map<String, @Nullable Object> omitted = new LinkedHashMap<>(s);
                omitted.remove("peersSuffixMaxLength");
                newLockfile.put("settings", omitted);
                s = omitted;
            }
            if (Boolean.FALSE.equals(s.get("injectWorkspacePackages"))) {
                s.remove("injectWorkspacePackages");
            }
        }
        return normalizeLockfile(newLockfile, release);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> normalizeLockfile(Map<String, @Nullable Object> lockfile,
                                                                   PnpmRelease release) {
        Map<String, @Nullable Object> importers = new LinkedHashMap<>();
        Object fileImporters = lockfile.get("importers");
        for (String importerId : Js.keys((Map<String, @Nullable Object>) fileImporters)) {
            Map<String, @Nullable Object> importer =
                    (Map<String, @Nullable Object>) ((Map<String, @Nullable Object>) fileImporters).get(importerId);
            Map<String, @Nullable Object> normalized = new LinkedHashMap<>();
            Object dependenciesMeta = importer.get("dependenciesMeta");
            if (dependenciesMeta != null && !isEmpty(dependenciesMeta)) {
                normalized.put("dependenciesMeta", dependenciesMeta);
            }
            for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                Object deps = importer.get(depType);
                if (!isEmpty(deps == null ? new LinkedHashMap<>() : deps)) {
                    normalized.put(depType, deps);
                }
            }
            if (Js.truthy(importer.get("publishDirectory"))) {
                normalized.put("publishDirectory", importer.get("publishDirectory"));
            }
            // from 11.26.0 (PnpmRelease#recordsALinkDirectory)
            if (Boolean.FALSE.equals(importer.get("linkDirectory")) && release.recordsALinkDirectory()) {
                normalized.put("linkDirectory", false);
            }
            importers.put(importerId, normalized);
        }
        Map<String, @Nullable Object> lockfileToSave = new LinkedHashMap<>(lockfile);
        lockfileToSave.put("importers", importers);
        Object packages = lockfileToSave.get("packages");
        if (packages == null || isEmpty(packages)) {
            lockfileToSave.remove("packages");
        }
        Object snapshots = lockfileToSave.get("snapshots");
        if (snapshots == null || isEmpty(snapshots)) {
            lockfileToSave.remove("snapshots");
        }
        if (Js.truthy(lockfileToSave.get("time"))) {
            lockfileToSave.put("time", pruneTimeInLockfile(lockfileToSave.get("time"), importers));
        }
        for (String key : new String[]{"catalogs", "overrides", "patchedDependencies"}) {
            Object value = lockfileToSave.get(key);
            if (value != null && value != Js.UNDEFINED && isEmpty(value)) {
                lockfileToSave.remove(key);
            }
        }
        if (!Js.truthy(undefinedToNull(lockfileToSave.get("packageExtensionsChecksum")))) {
            lockfileToSave.remove("packageExtensionsChecksum");
        }
        Object ignored = lockfileToSave.get("ignoredOptionalDependencies");
        if (!Js.truthy(length(ignored))) {
            lockfileToSave.remove("ignoredOptionalDependencies");
        }
        if (!Js.truthy(undefinedToNull(lockfileToSave.get("pnpmfileChecksum")))) {
            lockfileToSave.remove("pnpmfileChecksum");
        }
        return lockfileToSave;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> pruneTimeInLockfile(@Nullable Object time,
                                                                     Map<String, @Nullable Object> importers) {
        Set<String> rootDepPaths = new HashSet<>();
        for (Object importer : importers.values()) {
            for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                Object deps = ((Map<String, @Nullable Object>) importer).get(depType);
                if (!(deps instanceof Map)) {
                    continue;
                }
                for (Map.Entry<String, @Nullable Object> dep : ((Map<String, @Nullable Object>) deps).entrySet()) {
                    Object version = ((Map<String, @Nullable Object>) dep.getValue()).get("version");
                    if (!(version instanceof String)) {
                        throw new TypeError("Cannot read properties of undefined (reading 'indexOf')");
                    }
                    String ref = (String) version;
                    int suffixStart = ref.indexOf('(');
                    String refWithoutPeerDepGraphHash = suffixStart == -1 ? ref : ref.substring(0, suffixStart);
                    String depPath = DepPath.refToRelative(refWithoutPeerDepGraphHash, dep.getKey());
                    if (depPath == null) {
                        continue;
                    }
                    rootDepPaths.add(depPath);
                }
            }
        }
        Map<String, @Nullable Object> pruned = new LinkedHashMap<>();
        if (time instanceof Map) {
            for (String depPath : Js.keys((Map<String, @Nullable Object>) time)) {
                if (rootDepPaths.contains(depPath)) {
                    pruned.put(depPath, ((Map<String, @Nullable Object>) time).get(depPath));
                }
            }
        }
        return pruned;
    }

    /**
     * {@code convertToLockfileObject} of the value js-yaml read.
     */
    static LockfileObject convertToLockfileObject(@Nullable Object file) {
        return convertToLockfileObject(file, PnpmRelease.PORTED);
    }

    /**
     * {@code convertToLockfileObject} as {@code release} reads the lock: a {@code file:} directory's resolution from
     * its dep path from 11.2.0 ({@link PnpmRelease#readsADirectoryResolutionFromItsDepPath}), the git-hosted flag from
     * 11.0.7 ({@link PnpmRelease#marksGitHostedTarballs}).
     */
    @SuppressWarnings("unchecked")
    static LockfileObject convertToLockfileObject(@Nullable Object file, PnpmRelease release) {
        if (!release.readsALockfileV9()) {
            return convertFromLockfileV6(file, release);
        }
        if (file == null || file == Js.UNDEFINED) {
            throw new TypeError("Cannot destructure property 'importers' of 'lockfile' as it is " +
                                (file == null ? "null" : "undefined") + ".");
        }
        LockfileObject lockfile = new LockfileObject();
        if (!(file instanceof Map)) {
            // a primitive or an array destructures to no importers and no lockfileVersion
            return lockfile;
        }
        Map<String, @Nullable Object> map = (Map<String, @Nullable Object>) file;
        Map<String, PackageSnapshot> packages = new LinkedHashMap<>();
        Object snapshots = map.get("snapshots");
        Object filePackages = map.get("packages");
        if (snapshots != null && snapshots != Js.UNDEFINED) {
            for (Map.Entry<String, @Nullable Object> entry : entries(snapshots, "snapshots")) {
                String depPath = entry.getKey();
                Object pkg = entry.getValue();
                if (pkg == null) {
                    throw new TypeError("Cannot convert undefined or null to object");
                }
                String pkgId = DepPath.removeSuffix(depPath);
                Object info = filePackages instanceof Map ?
                        ((Map<String, @Nullable Object>) filePackages).get(pkgId) : null;
                PackageSnapshot snapshot = new PackageSnapshot();
                assign(snapshot, objectAt(pkg, "snapshots." + depPath), "snapshots." + depPath);
                if (info != null) {
                    assign(snapshot, objectAt(info, "packages." + pkgId), "packages." + pkgId);
                }
                if (snapshot.getResolution() == null) {
                    String ref = DepPath.parse(depPath).getNonSemverVersion();
                    if (ref != null && ref.startsWith("file:") && !(LOCAL_TARBALL_RE.matcher(ref).find() ||
                        BZIP2_TARBALL_RE.matcher(ref).find() && release.readsABzip2TarballAsALocalTarball()) &&
                        release.readsADirectoryResolutionFromItsDepPath()) {
                        Map<String, @Nullable Object> resolution = new LinkedHashMap<>();
                        resolution.put("directory", ref.substring("file:".length()));
                        resolution.put("type", "directory");
                        snapshot.setResolution(resolution);
                    }
                }
                packages.put(depPath, snapshot);
                enrichGitHostedFlag(snapshot.getResolution(), release);
            }
        }
        for (String key : Js.keys(map)) {
            if (!"snapshots".equals(key) && !"importers".equals(key)) {
                lockfile.set(key, map.get(key));
            }
        }
        Object patchedDependencies = migratePatchedDependencies(map.get("patchedDependencies"));
        if (patchedDependencies == Js.UNDEFINED) {
            lockfile.getRest().remove("patchedDependencies");
        } else {
            lockfile.set("patchedDependencies", patchedDependencies);
        }
        lockfile.getRest().remove("packages");
        lockfile.setPackages(packages);
        Object importers = map.get("importers");
        if (importers != null && importers != Js.UNDEFINED) {
            for (Map.Entry<String, @Nullable Object> importer : entries(importers, "importers")) {
                lockfile.getImporters().put(importer.getKey(), revertProjectSnapshot(importer.getValue(),
                        "importers." + importer.getKey()));
            }
        }
        return lockfile;
    }

    /**
     * pnpm 8's {@code revertFromInlineSpecifiersFormatIfNecessary(convertFromLockfileFileMutable(file))}, to the
     * port's form. A lock of another version is left with its lockfileVersion alone, which readWantedLockfile then
     * compares: pnpm 8 ignores one of another major, and reads a lockfile v5 in its own form, which the port does
     * not.
     */
    @SuppressWarnings("unchecked")
    private static LockfileObject convertFromLockfileV6(@Nullable Object file, PnpmRelease release) {
        if (file == null || file == Js.UNDEFINED) {
            throw new TypeError("Cannot set properties of " + (file == null ? "null" : "undefined") +
                                " (setting 'importers')");
        }
        if (!(file instanceof Map) && !(file instanceof List)) {
            throw new TypeError("Cannot create property 'importers' on " + Js.typeOf(file) + " '" +
                                Js.string(file) + "'");
        }
        Map<String, @Nullable Object> map = file instanceof Map ? (Map<String, @Nullable Object>) file :
                new LinkedHashMap<>();
        Object lockfileVersion = map.get("lockfileVersion");
        if (isNullish(lockfileVersion)) {
            throw new TypeError("Cannot read properties of " + (lockfileVersion == null && map.containsKey(
                    "lockfileVersion") ? "null" : "undefined") + " (reading 'toString')");
        }
        LockfileObject lockfile = new LockfileObject();
        boolean inlineSpecifiers = Js.string(lockfileVersion).startsWith("6.") ||
                                   lockfileVersion instanceof String &&
                                   ((String) lockfileVersion).endsWith("-inlineSpecifiers");
        if (!inlineSpecifiers) {
            lockfile.set("lockfileVersion", lockfileVersion);
            return lockfile;
        }
        if (!(lockfileVersion instanceof String)) {
            throw new TypeError("lockfileVersion.replace is not a function");
        }
        String version = (String) lockfileVersion;
        if (!version.startsWith("6.")) {
            throw new CannotKnow("what pnpm " + release + " makes of a lockfile " + version + ", which it reads " +
                                 "in its own lockfile v5 form");
        }
        if (Double.isNaN(Js.toNumber(version))) {
            throw new TypeError("Unable to revert lockfile from inline specifiers format. Invalid version parsed: " +
                                version);
        }
        if (Js.toNumber(version) != 6 && !release.revertsTheDepPathsOfALockfileV61()) {
            throw new CannotKnow("what pnpm " + release + " makes of a lockfile " + version + ", whose keys and " +
                                 "refs it keeps in the lockfile v6 form");
        }
        boolean singleProject = !map.containsKey("importers") || map.get("importers") == Js.UNDEFINED;
        Map<String, @Nullable Object> fileImporters = new LinkedHashMap<>();
        if (singleProject) {
            Map<String, @Nullable Object> importer = new LinkedHashMap<>();
            for (String field : new String[]{"dependenciesMeta", "publishDirectory"}) {
                if (map.containsKey(field)) {
                    importer.put(field, map.get(field));
                }
            }
            for (String depType : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                if (!isNullish(map.get(depType))) {
                    importer.put(depType, map.get(depType));
                }
            }
            fileImporters.put(".", importer);
        } else {
            Object importers = map.get("importers");
            if (importers == null) {
                throw new TypeError("Cannot convert undefined or null to object");
            }
            for (Map.Entry<String, @Nullable Object> importer : entries(importers, "importers")) {
                fileImporters.put(importer.getKey(), importer.getValue());
            }
        }
        for (String key : Js.keys(map)) {
            if ("importers".equals(key) || "packages".equals(key) || "lockfileVersion".equals(key) ||
                singleProject && ("specifiers".equals(key) || "dependencies".equals(key) ||
                                  "optionalDependencies".equals(key) || "devDependencies".equals(key))) {
                continue;
            }
            lockfile.set(key, map.get(key));
        }
        lockfile.set("lockfileVersion", version);
        for (Map.Entry<String, @Nullable Object> importer : fileImporters.entrySet()) {
            String path = singleProject ? "" : "importers." + importer.getKey();
            ProjectSnapshot snapshot = revertProjectSnapshot(importer.getValue(), path);
            snapshot.setDependencies(fromLockfileV6Refs(snapshot.getDependencies()));
            snapshot.setOptionalDependencies(fromLockfileV6Refs(snapshot.getOptionalDependencies()));
            snapshot.setDevDependencies(fromLockfileV6Refs(snapshot.getDevDependencies()));
            lockfile.getImporters().put(importer.getKey(), snapshot);
        }
        Map<String, PackageSnapshot> packages = new LinkedHashMap<>();
        Object filePackages = map.get("packages");
        if (!isNullish(filePackages)) {
            for (Map.Entry<String, @Nullable Object> entry : entries(filePackages, "packages")) {
                String at = "packages." + entry.getKey();
                PackageSnapshot snapshot = new PackageSnapshot();
                assign(snapshot, objectAt(nullToAbsent(entry.getValue(), at), at), at, true);
                snapshot.setDependencies(fromLockfileV6Refs(snapshot.getDependencies()));
                snapshot.setOptionalDependencies(fromLockfileV6Refs(snapshot.getOptionalDependencies()));
                packages.put(DepPath.fromLockfileV6DepPath(entry.getKey()), snapshot);
            }
        }
        lockfile.setPackages(packages);
        Object time = lockfile.getTime();
        if (Js.truthy(time)) {
            Map<String, @Nullable Object> rekeyed = new LinkedHashMap<>();
            for (Map.Entry<String, @Nullable Object> entry : entries(time, "time")) {
                rekeyed.put(DepPath.fromLockfileV6DepPath(entry.getKey()), entry.getValue());
            }
            lockfile.set("time", rekeyed);
        }
        return lockfile;
    }

    private static @Nullable Map<String, @Nullable String> fromLockfileV6Refs(
            @Nullable Map<String, @Nullable String> refs) {
        if (refs == null) {
            return null;
        }
        Map<String, @Nullable String> out = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable String> ref : refs.entrySet()) {
            if (ref.getValue() == null) {
                throw new TypeError("Cannot read properties of undefined (reading 'startsWith')");
            }
            out.put(ref.getKey(), DepPath.fromLockfileV6Ref(ref.getValue()));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    // enrichGitHostedFlag, which a release makes from 11.0.7 on (PnpmRelease#marksGitHostedTarballs)
    private static void enrichGitHostedFlag(@Nullable Map<String, @Nullable Object> resolution, PnpmRelease release) {
        if (resolution == null) {
            return;
        }
        if (resolution.containsKey("type") && resolution.get("type") != Js.UNDEFINED) {
            return;
        }
        if (resolution.get("gitHosted") != null) {
            return;
        }
        Object tarball = resolution.get("tarball");
        if (tarball != null) {
            if (!(tarball instanceof String)) {
                // from 11.9.0 a tarball that is no string is no git-hosted one
                // (PnpmRelease#recognizesOnlyCommitArchivesAsGitHosted)
                if (release.marksGitHostedTarballs() && !release.recognizesOnlyCommitArchivesAsGitHosted()) {
                    throw new TypeError(release.matchesGitHostedTarballUrlsInAnyCase() ?
                            "url.toLowerCase is not a function" : "url.startsWith is not a function");
                }
                return;
            }
            if (LockfileUtils.isGitHostedTarball((String) tarball, release) && release.marksGitHostedTarballs()) {
                resolution.put("gitHosted", true);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Object migratePatchedDependencies(@Nullable Object patchedDependencies) {
        if (!Js.truthy(undefinedToNull(patchedDependencies))) {
            return Js.UNDEFINED;
        }
        Map<String, @Nullable Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : entries(patchedDependencies, "patchedDependencies")) {
            Object value = entry.getValue();
            if (value instanceof String) {
                result.put(entry.getKey(), value);
            } else if (value == null) {
                throw new TypeError("Cannot read properties of null (reading 'hash')");
            } else {
                Object hash = value instanceof Map ? ((Map<String, @Nullable Object>) value).get("hash") : null;
                result.put(entry.getKey(), hash == null ? Js.UNDEFINED : hash);
            }
        }
        return result;
    }

    private static Map<String, @Nullable Object> convertProjectSnapshotToInlineSpecifiersFormat(
            ProjectSnapshot projectSnapshot) {
        Map<String, @Nullable Object> rest = new LinkedHashMap<>();
        if (projectSnapshot.getDependenciesMeta() != null) {
            rest.put("dependenciesMeta", projectSnapshot.getDependenciesMeta());
        }
        if (projectSnapshot.getPublishDirectory() != null) {
            rest.put("publishDirectory", projectSnapshot.getPublishDirectory());
        }
        if (projectSnapshot.getLinkDirectory() != null) {
            rest.put("linkDirectory", projectSnapshot.getLinkDirectory());
        }
        Map<String, @Nullable String> specifiers = projectSnapshot.getSpecifiers();
        rest.put("dependencies", inline(projectSnapshot.getDependencies(), specifiers));
        rest.put("optionalDependencies", inline(projectSnapshot.getOptionalDependencies(), specifiers));
        rest.put("devDependencies", inline(projectSnapshot.getDevDependencies(), specifiers));
        return rest;
    }

    private static Map<String, @Nullable Object> inline(@Nullable Map<String, @Nullable String> resolvedDependencies,
                                                        Map<String, @Nullable String> specifiers) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        if (resolvedDependencies == null) {
            return out;
        }
        for (String depName : Js.keys(resolvedDependencies)) {
            Map<String, @Nullable Object> ref = new LinkedHashMap<>();
            ref.put("specifier", specifiers.containsKey(depName) ? specifiers.get(depName) : Js.UNDEFINED);
            String version = resolvedDependencies.get(depName);
            ref.put("version", version == null ? Js.UNDEFINED : version);
            out.put(depName, ref);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static ProjectSnapshot revertProjectSnapshot(@Nullable Object from, String path) {
        if (from == null) {
            throw new TypeError("Cannot read properties of null (reading 'dependencies')");
        }
        Map<String, @Nullable Object> map = objectAt(from, path);
        ProjectSnapshot snapshot = new ProjectSnapshot();
        Map<String, @Nullable String> specifiers = snapshot.getSpecifiers();
        snapshot.setDependencies(moveSpecifiers(map.get("dependencies"), specifiers, at(path, "dependencies")));
        snapshot.setDevDependencies(moveSpecifiers(map.get("devDependencies"), specifiers,
                at(path, "devDependencies")));
        snapshot.setOptionalDependencies(moveSpecifiers(map.get("optionalDependencies"), specifiers,
                at(path, "optionalDependencies")));
        if (map.containsKey("dependenciesMeta")) {
            snapshot.setDependenciesMeta(nullToAbsent(map.get("dependenciesMeta"), at(path, "dependenciesMeta")));
        }
        if (map.containsKey("publishDirectory")) {
            snapshot.setPublishDirectory(nullToAbsent(map.get("publishDirectory"), at(path, "publishDirectory")));
        }
        if (map.containsKey("linkDirectory")) {
            snapshot.setLinkDirectory(nullToAbsent(map.get("linkDirectory"), at(path, "linkDirectory")));
        }
        return snapshot;
    }

    // the path of a field of the importer at path, the root's for none
    private static String at(String path, String field) {
        return path.isEmpty() ? field : path + "." + field;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, @Nullable String> moveSpecifiers(@Nullable Object from,
                                                                          Map<String, @Nullable String> specifiers,
                                                                          String path) {
        if (from == null || from == Js.UNDEFINED) {
            return null;
        }
        Map<String, @Nullable String> resolvedDependencies = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> entry : entries(from, path)) {
            String depName = entry.getKey();
            Object value = entry.getValue();
            if (value == null) {
                throw new TypeError("Cannot destructure property 'specifier' of 'object null' as it is null.");
            }
            Map<String, @Nullable Object> ref = objectAt(value, path + "." + depName);
            String specifier = string(ref.get("specifier"), path + "." + depName + ".specifier");
            String version = string(ref.get("version"), path + "." + depName + ".version");
            String existingValue = specifiers.get(depName);
            if (existingValue != null && !existingValue.equals(specifier)) {
                throw new TypeError("Project snapshot lists the same dependency more than once with conflicting " +
                                    "versions: " + depName);
            }
            specifiers.put(depName, specifier);
            resolvedDependencies.put(depName, version);
        }
        return resolvedDependencies;
    }

    private static void assign(PackageSnapshot snapshot, Map<String, @Nullable Object> source, String path) {
        assign(snapshot, source, path, false);
    }

    // a lockfile v6 entry also holds pnpm 8's dev, requiresBuild, prepare and patched
    @SuppressWarnings("unchecked")
    private static void assign(PackageSnapshot snapshot, Map<String, @Nullable Object> source, String path,
                               boolean lockfileV6) {
        for (String key : Js.keys(source)) {
            Object value = source.get(key);
            String at = path + "." + key;
            switch (key) {
                case "id":
                    snapshot.setId(string(value, at));
                    break;
                case "name":
                    snapshot.setName(string(value, at));
                    break;
                case "version":
                    snapshot.setVersion(string(value, at));
                    break;
                case "resolution":
                    snapshot.setResolution(objectAt(nullToAbsent(value, at), at));
                    break;
                case "engines":
                    snapshot.setEngines(nullToAbsent(value, at));
                    break;
                case "cpu":
                    snapshot.setCpu(nullToAbsent(value, at));
                    break;
                case "os":
                    snapshot.setOs(nullToAbsent(value, at));
                    break;
                case "libc":
                    snapshot.setLibc(nullToAbsent(value, at));
                    break;
                case "deprecated":
                    snapshot.setDeprecated(nullToAbsent(value, at));
                    break;
                case "hasBin":
                    snapshot.setHasBin(nullToAbsent(value, at));
                    break;
                case "bundledDependencies":
                    snapshot.setBundledDependencies(nullToAbsent(value, at));
                    break;
                case "peerDependencies":
                    snapshot.setPeerDependencies(nullToAbsent(value, at));
                    break;
                case "peerDependenciesMeta":
                    snapshot.setPeerDependenciesMeta(nullToAbsent(value, at));
                    break;
                case "dependencies":
                    snapshot.setDependencies(stringMap(value, at));
                    break;
                case "optionalDependencies":
                    snapshot.setOptionalDependencies(stringMap(value, at));
                    break;
                case "transitivePeerDependencies":
                    snapshot.setTransitivePeerDependencies(stringList(value, at));
                    break;
                case "optional":
                    snapshot.setOptional(nullToAbsent(value, at));
                    break;
                case "dev":
                    if (lockfileV6) {
                        snapshot.setDev(nullToAbsent(value, at));
                    }
                    break;
                case "requiresBuild":
                    if (lockfileV6) {
                        snapshot.setRequiresBuild(nullToAbsent(value, at));
                    }
                    break;
                case "prepare":
                    if (lockfileV6) {
                        snapshot.setPrepare(nullToAbsent(value, at));
                    }
                    break;
                case "patched":
                    if (lockfileV6) {
                        if (!(value instanceof Boolean)) {
                            throw new CannotKnow("what pnpm makes of " + at + " (" + describe(value) +
                                                 ", where pnpm writes true)");
                        }
                        snapshot.setPatched((Boolean) value);
                    }
                    break;
                default:
                    // keys pnpm 11 neither reads in a lock-only install nor writes (dev, requiresBuild, prepare, ...)
                    break;
            }
        }
    }

    private static Map<String, @Nullable Object> toFileEntry(PackageSnapshot pkg) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        putIfPresent(out, "id", pkg.getId());
        putIfPresent(out, "name", pkg.getName());
        putIfPresent(out, "version", pkg.getVersion());
        putIfPresent(out, "resolution", pkg.getResolution());
        putIfPresent(out, "engines", pkg.getEngines());
        putIfPresent(out, "cpu", pkg.getCpu());
        putIfPresent(out, "os", pkg.getOs());
        putIfPresent(out, "libc", pkg.getLibc());
        putIfPresent(out, "deprecated", pkg.getDeprecated());
        putIfPresent(out, "hasBin", pkg.getHasBin());
        putIfPresent(out, "bundledDependencies", pkg.getBundledDependencies());
        putIfPresent(out, "peerDependencies", pkg.getPeerDependencies());
        putIfPresent(out, "peerDependenciesMeta", pkg.getPeerDependenciesMeta());
        if (pkg.getDependencies() != null) {
            out.put("dependencies", stringValues(pkg.getDependencies()));
        }
        if (pkg.getOptionalDependencies() != null) {
            out.put("optionalDependencies", stringValues(pkg.getOptionalDependencies()));
        }
        if (pkg.getTransitivePeerDependencies() != null) {
            out.put("transitivePeerDependencies", new ArrayList<Object>(pkg.getTransitivePeerDependencies()));
        }
        putIfPresent(out, "optional", pkg.getOptional());
        return out;
    }

    private static Map<String, @Nullable Object> stringValues(Map<String, @Nullable String> refs) {
        Map<String, @Nullable Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable String> ref : refs.entrySet()) {
            out.put(ref.getKey(), ref.getValue() == null ? Js.UNDEFINED : ref.getValue());
        }
        return out;
    }

    private static void putIfPresent(Map<String, @Nullable Object> out, String key, @Nullable Object value) {
        if (value != null) {
            out.put(key, value);
        }
    }

    // ramda's pick: the names the object has, in the order of the list
    private static Map<String, @Nullable Object> pick(List<String> names, Map<String, @Nullable Object> obj) {
        Map<String, @Nullable Object> result = new LinkedHashMap<>();
        for (String name : names) {
            if (obj.containsKey(name)) {
                result.put(name, obj.get(name));
            }
        }
        return result;
    }

    /**
     * Ramda's {@code isEmpty}: an empty object, array or string.
     */
    @SuppressWarnings("unchecked")
    static boolean isEmpty(@Nullable Object value) {
        if (value instanceof Map) {
            return ((Map<String, Object>) value).isEmpty();
        }
        if (value instanceof List) {
            return ((List<Object>) value).isEmpty();
        }
        if (value instanceof String) {
            return ((String) value).isEmpty();
        }
        return false;
    }

    private static @Nullable Object length(@Nullable Object value) {
        if (value instanceof List) {
            return (double) ((List<?>) value).size();
        }
        if (value instanceof String) {
            return (double) ((String) value).length();
        }
        return null;
    }

    private static @Nullable Object undefinedToNull(@Nullable Object value) {
        return value == Js.UNDEFINED ? null : value;
    }

    private static List<Map.Entry<String, @Nullable Object>> entries(Object value, String path) {
        return Js.entries(objectAt(value, path));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, @Nullable Object> objectAt(Object value, String path) {
        if (value instanceof Map) {
            return (Map<String, @Nullable Object>) value;
        }
        throw new CannotKnow("what pnpm makes of " + path + " (" + describe(value) +
                             ", where pnpm writes an object)");
    }

    private static @Nullable String string(@Nullable Object value, String path) {
        if (value == null || value == Js.UNDEFINED) {
            return null;
        }
        if (value instanceof String) {
            return (String) value;
        }
        throw new CannotKnow("what pnpm makes of " + path + " (" + describe(value) + ", where pnpm writes a string)");
    }

    private static @Nullable Map<String, @Nullable String> stringMap(@Nullable Object value, String path) {
        if (value == null) {
            throw new CannotKnow("what pnpm makes of " + path + " (null, which pnpm does not write)");
        }
        Map<String, @Nullable Object> map = objectAt(value, path);
        Map<String, @Nullable String> out = new LinkedHashMap<>();
        for (String key : Js.keys(map)) {
            Object ref = map.get(key);
            if (ref == null) {
                throw new CannotKnow("what pnpm makes of " + path + "." + key + " (null, which pnpm does not write)");
            }
            out.put(key, string(ref, path + "." + key));
        }
        return out;
    }

    private static List<String> stringList(@Nullable Object value, String path) {
        if (!(value instanceof List)) {
            throw new CannotKnow("what pnpm makes of " + path + " (" + describe(value) +
                                 ", where pnpm writes an array)");
        }
        List<String> out = new ArrayList<>();
        for (Object item : (List<?>) value) {
            if (!(item instanceof String)) {
                throw new CannotKnow("what pnpm makes of " + path + " (" + describe(item) +
                                     " in it, where pnpm writes a string)");
            }
            out.add((String) item);
        }
        return out;
    }

    private static @Nullable Object nullToAbsent(@Nullable Object value, String path) {
        if (value == null) {
            throw new CannotKnow("what pnpm makes of " + path + " (null, which pnpm does not write)");
        }
        return value;
    }

    private static String describe(@Nullable Object value) {
        if (value == null) {
            return "null";
        }
        if (value instanceof List) {
            return "an array";
        }
        if (value instanceof Map) {
            return "an object";
        }
        return "a " + Js.typeOf(value);
    }
}
