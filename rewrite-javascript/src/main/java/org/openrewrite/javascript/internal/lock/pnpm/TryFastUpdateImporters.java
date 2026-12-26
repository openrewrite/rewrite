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
import org.openrewrite.javascript.internal.lock.PosixPath;
import org.openrewrite.javascript.semver.NodeSemver;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of pnpm11/installing/deps-installer/src/install/tryFastUpdateImporters.ts (pnpm 11.18.0): a project's changed
 * specifier its locked version still satisfies is written beside that version, without resolving.
 */
final class TryFastUpdateImporters {

    private TryFastUpdateImporters() {
    }

    static boolean hasChangedProjectSpecifiers(LockfileObject lockfile, List<Verification.Project> projects) {
        for (Verification.Project project : projects) {
            ProjectSnapshot importer = lockfile.getImporters().get(project.getId());
            if (importer == null) {
                continue;
            }
            Map<String, @Nullable Object> specifiers = getManifestSpecifiers(project.getManifest());
            for (Map.Entry<String, @Nullable Object> specifier : specifiers.entrySet()) {
                if (!Js.strictEquals(importer.getSpecifiers().get(specifier.getKey()), specifier.getValue())) {
                    return true;
                }
            }
            // 11.21.0 also takes a removed dependency, which before leaves the importer path to fail its up-to-date
            // check (PnpmRelease#dropsARemovedDependencyWithoutResolving, asked where the removal succeeds)
            for (String alias : importer.getSpecifiers().keySet()) {
                if (isNullish(specifiers.get(alias))) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean tryFastUpdateImporters(LockfileObject lockfile, List<Verification.Project> projects,
                                          PnpmRelease release) {
        LockfileObject candidate = lockfile.copy();
        Set<String> dropped = new LinkedHashSet<>();
        boolean changed = false;
        for (Verification.Project project : projects) {
            ProjectSnapshot importer = candidate.getImporters().get(project.getId());
            if (importer == null) {
                return false;
            }
            Map<String, @Nullable Object> manifestSpecifiers = getManifestSpecifiers(project.getManifest());
            for (Map.Entry<String, @Nullable Object> entry : manifestSpecifiers.entrySet()) {
                String alias = entry.getKey();
                Object specifier = entry.getValue();
                if (Js.strictEquals(importer.getSpecifiers().get(alias), specifier)) {
                    continue;
                }
                String reference = firstReference(importer, alias);
                String version = reference == null ? null : DepPath.removeSuffix(reference);
                if (!(specifier instanceof String) || release.underSemver(semver -> NodeSemver.validRange(
                        (String) specifier, NodeSemver.Options.DEFAULT.release(semver))) == null ||
                    version == null || NodeSemver.valid(version, NodeSemver.Options.DEFAULT) == null ||
                    !release.underSemver(semver -> NodeSemver.satisfies(version, (String) specifier,
                            NodeSemver.Options.DEFAULT.release(semver)))) {
                    return false;
                }
                importer.getSpecifiers().put(alias, (String) specifier);
                changed = true;
            }
            for (String alias : new ArrayList<>(importer.getSpecifiers().keySet())) {
                if (!isNullish(manifestSpecifiers.get(alias))) {
                    continue;
                }
                dropped.add(alias);
                importer.getSpecifiers().remove(alias);
                for (String depField : new String[]{"dependencies", "devDependencies", "optionalDependencies"}) {
                    Map<String, @Nullable String> refs = importer.field(depField);
                    if (refs != null) {
                        refs.remove(alias);
                        if (refs.isEmpty()) {
                            importer.setField(depField, null);
                        }
                    }
                }
                changed = true;
            }
        }
        if (!changed) {
            return false;
        }
        if (!dropped.isEmpty()) {
            UpdateLockfile.pruneSharedLockfile(candidate, null);
            if (!peerSuffixesAreIndependentOf(candidate, dropped)) {
                return false;
            }
            TryFastUpdateCatalogs.pruneUnreferencedCatalogEntries(candidate, release);
            if (!release.dropsARemovedDependencyWithoutResolving()) {
                return false;
            }
        }
        lockfile.setImporters(candidate.getImporters());
        lockfile.setPackages(candidate.getPackages());
        lockfile.set("catalogs", candidate.getCatalogs() == null ? Js.UNDEFINED : candidate.getCatalogs());
        return true;
    }

    /**
     * {@code peerSuffixesAreIndependentOf} (11.21.0): no remaining package takes one of {@code dropped} as a peer, and
     * no peer suffix is a hash that hides it.
     */
    private static boolean peerSuffixesAreIndependentOf(LockfileObject lockfile, Set<String> dropped) {
        if (lockfile.getPackages() == null) {
            return true;
        }
        for (String depPath : lockfile.getPackages().keySet()) {
            int peersIndex = DepPath.indexOfDepPathSuffix(depPath).getPeersIndex();
            if (peersIndex == -1) {
                continue;
            }
            String peers = depPath.substring(peersIndex);
            String inner = peers.startsWith("(") ? peers.substring(1) : peers;
            inner = inner.endsWith(")") ? inner.substring(0, inner.length() - 1) : inner;
            for (String segment : inner.split("\\)\\(", -1)) {
                if (!segment.contains("@")) {
                    return false;
                }
            }
            for (String alias : dropped) {
                if (peers.contains(alias + "@")) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isNullish(@Nullable Object value) {
        return value == null || value == Js.UNDEFINED;
    }

    // importer.optionalDependencies?.[alias] ?? importer.dependencies?.[alias] ?? importer.devDependencies?.[alias]
    private static @Nullable String firstReference(ProjectSnapshot importer, String alias) {
        for (String depField : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> refs = importer.field(depField);
            if (refs != null && refs.get(alias) != null) {
                return refs.get(alias);
            }
        }
        return null;
    }

    // { ...manifest.devDependencies, ...manifest.dependencies, ...manifest.optionalDependencies }
    @SuppressWarnings("unchecked")
    static Map<String, @Nullable Object> getManifestSpecifiers(Map<String, @Nullable Object> manifest) {
        Map<String, @Nullable Object> specifiers = new LinkedHashMap<>();
        for (String depField : new String[]{"devDependencies", "dependencies", "optionalDependencies"}) {
            Object deps = manifest.get(depField);
            if (deps instanceof Map) {
                specifiers.putAll((Map<String, @Nullable Object>) deps);
            }
        }
        return specifiers;
    }

    // 11.22.0: tryFastUpdateImporters over the composed candidate (PnpmRelease#composesTheLockUpdatesWithoutResolving)

    @Value
    static class FastImportersUpdateOptions {
        List<Verification.Project> projects;
        boolean pruneLockfileImporters;
        @Nullable Map<String, Map<String, Verification.Project>> workspacePackages;
        boolean resolutionPicksLowest;
        PnpmRelease release;
    }

    /**
     * {@code hasChangedProjectSpecifiers} of 11.22.0: an importer no project claims under
     * {@code pruneLockfileImporters}, a project's changed, added or removed dependency, or one moved between groups.
     */
    static boolean hasChangedProjectSpecifiers(LockfileObject lockfile, List<Verification.Project> projects,
                                               boolean pruneLockfileImporters) {
        if (pruneLockfileImporters && !staleImporterIds(lockfile, projects).isEmpty()) {
            return true;
        }
        for (Verification.Project project : projects) {
            Map<String, @Nullable Object> manifestSpecifiers = getManifestSpecifiers(project.getManifest());
            ProjectSnapshot importer = lockfile.getImporters().get(project.getId());
            if (importer == null) {
                if (!manifestSpecifiers.isEmpty()) {
                    return true;
                }
                continue;
            }
            for (Map.Entry<String, @Nullable Object> specifier : manifestSpecifiers.entrySet()) {
                if (!Js.strictEquals(importer.getSpecifiers().get(specifier.getKey()), specifier.getValue()) ||
                    dependencyGroupMoved(importer, project.getManifest(), specifier.getKey())) {
                    return true;
                }
            }
            for (String alias : importer.getSpecifiers().keySet()) {
                if (isNullish(manifestSpecifiers.get(alias))) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * {@code tryFastUpdateImporters} of 11.22.0: stale importers dropped, a new project's importer written from the
     * locked versions, changed ranges moved to the locked version resolution would pick, added dependencies taken from
     * the locked versions, dependencies moved between groups, and removed ones dropped, the severed edges recorded in
     * {@code edits}; the candidate may be left partly rewritten where false.
     */
    static boolean tryFastUpdateImporters(LockfileObject lockfile, FastImportersUpdateOptions opts,
                                          TryComposeFastUpdates.GraphEdits edits) {
        PnpmRelease release = opts.getRelease();
        Set<String> peerSensitive = DroppedEdges.peerSensitivePackages(lockfile);
        boolean changed = false;
        if (opts.isPruneLockfileImporters()) {
            List<String> stale = staleImporterIds(lockfile, opts.getProjects());
            for (String importerId : stale) {
                if (isLinkedFromASurvivor(lockfile, importerId, stale)) {
                    return false;
                }
            }
            for (String importerId : stale) {
                ProjectSnapshot importer = lockfile.getImporters().get(importerId);
                for (String alias : importer.getSpecifiers().keySet()) {
                    recordDroppedImporterEdge(edits.getDropped(), importer, alias, release);
                }
                lockfile.getImporters().remove(importerId);
                changed = true;
            }
        }
        for (Verification.Project project : opts.getProjects()) {
            ProjectSnapshot importer = lockfile.getImporters().get(project.getId());
            Map<String, @Nullable Object> manifestSpecifiers = getManifestSpecifiers(project.getManifest());
            if (recordsNoDependencies(importer) && !manifestSpecifiers.isEmpty()) {
                if (!writeImporterFromLockedVersions(lockfile, project, opts, peerSensitive)) {
                    return false;
                }
                edits.setOptionalFlagsAreStale(true);
                changed = true;
                continue;
            }
            if (importer == null) {
                return false;
            }
            boolean editedGroups = false;
            for (Map.Entry<String, @Nullable Object> entry : manifestSpecifiers.entrySet()) {
                String alias = entry.getKey();
                if (!Js.strictEquals(importer.getSpecifiers().get(alias), entry.getValue())) {
                    if (!(entry.getValue() instanceof String)) {
                        return false;
                    }
                    String specifier = (String) entry.getValue();
                    String recordedIn = recordedDependencyGroup(importer, alias);
                    String reference = recordedIn == null ? null : importer.field(recordedIn).get(alias);
                    if (validRange(specifier, release) == null) {
                        return false;
                    }
                    if (reference == null) {
                        if (!addImporterEdge(lockfile, importer, alias, specifier, project, opts, peerSensitive,
                                edits)) {
                            return false;
                        }
                        changed = true;
                        continue;
                    }
                    String version = DepPath.removeSuffix(reference);
                    if (NodeSemver.valid(version, NodeSemver.Options.DEFAULT) == null) {
                        return false;
                    }
                    String wanted = lockedVersionResolutionWouldPick(lockfile, alias, specifier,
                            opts.isResolutionPicksLowest(), release);
                    if (wanted == null) {
                        return false;
                    }
                    if (!wanted.equals(version)) {
                        if (!reference.equals(version) ||
                            hasPeerContext(peerSensitive, alias, wanted, release)) {
                            return false;
                        }
                        importer.field(recordedIn).put(alias, wanted);
                        DroppedEdges.recordDroppedEdge(edits.getDropped(), alias, reference, release);
                    }
                    importer.getSpecifiers().put(alias, specifier);
                    changed = true;
                }
                String recordedIn = recordedDependencyGroup(importer, alias);
                String targetGroup = effectiveDependencyGroup(project.getManifest(), alias);
                if (recordedIn == null || recordedIn.equals(targetGroup)) {
                    continue;
                }
                Map<String, @Nullable String> target = importer.field(targetGroup);
                if (target == null) {
                    target = new LinkedHashMap<>();
                    importer.setField(targetGroup, target);
                }
                target.put(alias, importer.field(recordedIn).get(alias));
                importer.field(recordedIn).remove(alias);
                if ("optionalDependencies".equals(recordedIn) || "optionalDependencies".equals(targetGroup)) {
                    edits.setOptionalFlagsAreStale(true);
                }
                editedGroups = true;
                changed = true;
            }
            for (String alias : new ArrayList<>(importer.getSpecifiers().keySet())) {
                if (!isNullish(manifestSpecifiers.get(alias))) {
                    continue;
                }
                recordDroppedImporterEdge(edits.getDropped(), importer, alias, release);
                importer.getSpecifiers().remove(alias);
                for (String group : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                    Map<String, @Nullable String> refs = importer.field(group);
                    if (refs != null) {
                        refs.remove(alias);
                    }
                }
                editedGroups = true;
                changed = true;
            }
            if (editedGroups) {
                for (String group : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                    Map<String, @Nullable String> refs = importer.field(group);
                    if (refs != null && refs.isEmpty()) {
                        importer.setField(group, null);
                    }
                }
            }
        }
        return changed;
    }

    // the shape of a project the lock has never seen: no specifiers and no dependencies
    private static boolean recordsNoDependencies(@Nullable ProjectSnapshot importer) {
        if (importer == null) {
            return true;
        }
        if (!importer.getSpecifiers().isEmpty()) {
            return false;
        }
        for (String group : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> refs = importer.field(group);
            if (refs != null && !refs.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static boolean writeImporterFromLockedVersions(LockfileObject lockfile, Verification.Project project,
                                                           FastImportersUpdateOptions opts,
                                                           Set<String> peerSensitive) {
        PnpmRelease release = opts.getRelease();
        ProjectSnapshot importer = new ProjectSnapshot();
        for (Map.Entry<String, @Nullable Object> entry : getManifestSpecifiers(project.getManifest()).entrySet()) {
            String alias = entry.getKey();
            if (!(entry.getValue() instanceof String)) {
                return false;
            }
            String specifier = (String) entry.getValue();
            if (TryFastUpdateSettings.isDirectoryDependency(alias, specifier, opts.getWorkspacePackages()) ||
                validRange(specifier, release) == null) {
                return false;
            }
            String version = lockedVersionResolutionWouldPick(lockfile, alias, specifier,
                    opts.isResolutionPicksLowest(), release);
            if (version == null || hasPeerContext(peerSensitive, alias, version, release)) {
                return false;
            }
            String group = effectiveDependencyGroup(project.getManifest(), alias);
            Map<String, @Nullable String> refs = importer.field(group);
            if (refs == null) {
                refs = new LinkedHashMap<>();
                importer.setField(group, refs);
            }
            refs.put(alias, version);
            importer.getSpecifiers().put(alias, specifier);
        }
        Object dependenciesMeta = project.getManifest().get("dependenciesMeta");
        if (dependenciesMeta != null && dependenciesMeta != Js.UNDEFINED) {
            importer.setDependenciesMeta(dependenciesMeta);
        }
        Object publishConfig = project.getManifest().get("publishConfig");
        Object directory = publishConfig instanceof Map ? ((Map<String, @Nullable Object>) publishConfig)
                .get("directory") : null;
        if (directory != null && directory != Js.UNDEFINED) {
            importer.setPublishDirectory(directory);
            // from 11.26.0 (PnpmRelease#recordsALinkDirectory)
            if (Boolean.FALSE.equals(((Map<String, @Nullable Object>) publishConfig).get("linkDirectory")) &&
                release.recordsALinkDirectory()) {
                importer.setLinkDirectory(false);
            }
        }
        lockfile.getImporters().put(project.getId(), importer);
        return true;
    }

    private static boolean addImporterEdge(LockfileObject lockfile, ProjectSnapshot importer, String alias,
                                           String specifier, Verification.Project project,
                                           FastImportersUpdateOptions opts, Set<String> peerSensitive,
                                           TryComposeFastUpdates.GraphEdits edits) {
        if (importer.getSpecifiers().get(alias) != null ||
            TryFastUpdateSettings.isDirectoryDependency(alias, specifier, opts.getWorkspacePackages())) {
            return false;
        }
        // from 11.28.7 a name the lock records as a peer is the resolver's to bind
        // (PnpmRelease#leavesADirectDependencyUnderAPeerNameToTheResolver)
        if (opts.getRelease().leavesADirectDependencyUnderAPeerNameToTheResolver() &&
            TryFastUpdateOverrides.getPeerNames(lockfile).contains(alias)) {
            return false;
        }
        String wanted = lockedVersionResolutionWouldPick(lockfile, alias, specifier, opts.isResolutionPicksLowest(),
                opts.getRelease());
        if (wanted == null || hasPeerContext(peerSensitive, alias, wanted, opts.getRelease())) {
            return false;
        }
        Object time = lockfile.getTime();
        if (time instanceof Map && ((Map<?, ?>) time).get(alias + "@" + wanted) == null) {
            return false;
        }
        String targetGroup = effectiveDependencyGroup(project.getManifest(), alias);
        Map<String, @Nullable String> target = importer.field(targetGroup);
        if (target == null) {
            target = new LinkedHashMap<>();
            importer.setField(targetGroup, target);
        }
        target.put(alias, wanted);
        importer.getSpecifiers().put(alias, specifier);
        if (!"optionalDependencies".equals(targetGroup)) {
            edits.setOptionalFlagsAreStale(true);
        }
        return true;
    }

    private static boolean hasPeerContext(Set<String> peerSensitive, String alias, String version,
                                          PnpmRelease release) {
        return peerSensitive.contains(alias + "@" + version) && release.resolvesThePeerContextsAFastUpdateChanges();
    }

    /**
     * {@code lockedVersionResolutionWouldPick}: the highest version of the alias the lock holds that satisfies the
     * range, as resolution prefers a version already in the graph; null where nothing satisfies, where more than one
     * does and the resolution picks the lowest, or where the alias is locked under a peer-suffixed or
     * registry-qualified key.
     */
    static @Nullable String lockedVersionResolutionWouldPick(LockfileObject lockfile, String alias, String specifier,
                                                             boolean resolutionPicksLowest, PnpmRelease release) {
        Set<String> versions = new LinkedHashSet<>();
        if (lockfile.getPackages() != null) {
            for (Map.Entry<String, PackageSnapshot> entry : lockfile.getPackages().entrySet()) {
                String[] nameVer = ResolveDependencies.nameVerFromPkgSnapshot(entry.getKey(), entry.getValue(),
                        release);
                if (!alias.equals(nameVer[0]) || nameVer[2] != null) {
                    continue;
                }
                if (nameVer[3] != null || DepPath.indexOfDepPathSuffix(entry.getKey()).getPeersIndex() != -1) {
                    return null;
                }
                String version = nameVer[1];
                if (version != null && NodeSemver.valid(version, NodeSemver.Options.DEFAULT) != null &&
                    release.underSemver(semver -> NodeSemver.satisfies(version, specifier,
                            NodeSemver.Options.DEFAULT.release(semver)))) {
                    // from 11.28.1 a patched version, whose reference must carry its hash, is no plain pick
                    // (PnpmRelease#checksThePatchHashesOfTheLock)
                    if (DepPath.parse(entry.getKey(), release).getPatchHash() != null &&
                        release.checksThePatchHashesOfTheLock()) {
                        return null;
                    }
                    versions.add(version);
                }
            }
        }
        if (versions.isEmpty() || versions.size() > 1 && resolutionPicksLowest) {
            return null;
        }
        List<String> sorted = new ArrayList<>(versions);
        sorted.sort((a, b) -> NodeSemver.compare(b, a, NodeSemver.Options.DEFAULT));
        return sorted.get(0);
    }

    // an importer that survives the prune links to importerId
    private static boolean isLinkedFromASurvivor(LockfileObject lockfile, String importerId, List<String> stale) {
        for (Map.Entry<String, ProjectSnapshot> survivor : lockfile.getImporters().entrySet()) {
            if (stale.contains(survivor.getKey())) {
                continue;
            }
            for (String group : ProjectSnapshot.DEPENDENCIES_FIELDS) {
                Map<String, @Nullable String> refs = survivor.getValue().field(group);
                if (refs == null) {
                    continue;
                }
                for (String reference : refs.values()) {
                    if (reference != null && reference.startsWith("link:") && PosixPath.normalize(
                            PosixPath.join(survivor.getKey(), reference.substring("link:".length())))
                            .equals(importerId)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static List<String> staleImporterIds(LockfileObject lockfile, List<Verification.Project> projects) {
        Set<String> projectIds = new LinkedHashSet<>();
        for (Verification.Project project : projects) {
            projectIds.add(project.getId());
        }
        List<String> stale = new ArrayList<>();
        for (String importerId : lockfile.getImporters().keySet()) {
            if (!projectIds.contains(importerId)) {
                stale.add(importerId);
            }
        }
        return stale;
    }

    private static boolean dependencyGroupMoved(ProjectSnapshot importer, Map<String, @Nullable Object> manifest,
                                                String alias) {
        String recordedIn = recordedDependencyGroup(importer, alias);
        return recordedIn != null && !recordedIn.equals(effectiveDependencyGroup(manifest, alias));
    }

    private static void recordDroppedImporterEdge(Set<String> dropped, ProjectSnapshot importer, String alias,
                                                  PnpmRelease release) {
        String recordedIn = recordedDependencyGroup(importer, alias);
        DroppedEdges.recordDroppedEdge(dropped, alias, recordedIn == null ? null : importer.field(recordedIn)
                .get(alias), release);
    }

    private static @Nullable String recordedDependencyGroup(ProjectSnapshot importer, String alias) {
        for (String group : ProjectSnapshot.DEPENDENCIES_FIELDS) {
            Map<String, @Nullable String> refs = importer.field(group);
            if (refs != null && refs.get(alias) != null) {
                return group;
            }
        }
        return null;
    }

    // the group satisfiesPackageManifest expects a dependency under: optional over prod, prod over dev
    @SuppressWarnings("unchecked")
    private static String effectiveDependencyGroup(Map<String, @Nullable Object> manifest, String alias) {
        Object optional = manifest.get("optionalDependencies");
        if (optional instanceof Map && !isNullish(((Map<String, @Nullable Object>) optional).get(alias))) {
            return "optionalDependencies";
        }
        Object dependencies = manifest.get("dependencies");
        if (dependencies instanceof Map && !isNullish(((Map<String, @Nullable Object>) dependencies).get(alias))) {
            return "dependencies";
        }
        return "devDependencies";
    }

    private static @Nullable String validRange(String specifier, PnpmRelease release) {
        return release.underSemver(semver -> NodeSemver.validRange(specifier,
                NodeSemver.Options.DEFAULT.release(semver)));
    }
}
