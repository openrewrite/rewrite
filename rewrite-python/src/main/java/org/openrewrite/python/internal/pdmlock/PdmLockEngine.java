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
package org.openrewrite.python.internal.pdmlock;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.python.PythonPackageIndex;
import org.openrewrite.python.internal.GroupedDeclarations;
import org.openrewrite.python.internal.LockedGraph;
import org.openrewrite.python.internal.Hashing;
import org.openrewrite.python.internal.LockFileRegeneration.Failure;
import org.openrewrite.python.internal.LockFileRegeneration.Kind;
import org.openrewrite.python.internal.LockFileRegeneration.Reason;
import org.openrewrite.python.internal.LockFileRegeneration.Result;
import org.openrewrite.python.internal.LockInputs;
import org.openrewrite.python.internal.ManifestValue;
import org.openrewrite.python.internal.SupportedPythons;
import org.openrewrite.python.internal.index.*;
import org.openrewrite.python.internal.metadata.CoreMetadata;
import org.openrewrite.python.internal.metadata.LazyWheelMetadataReader;
import org.openrewrite.python.internal.metadata.Pep658MetadataFetcher;
import org.openrewrite.python.internal.metadata.SdistMetadataReader;
import org.openrewrite.python.internal.pep440.PythonVersion;
import org.openrewrite.python.internal.pep440.PythonVersionSpecifierSet;
import org.openrewrite.python.internal.pep508.Pep508Requirement;
import org.openrewrite.toml.TomlParser;
import org.openrewrite.toml.tree.Toml;

import java.util.*;

import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static java.util.Collections.emptySet;

/**
 * Regenerates pdm.lock natively from an edited pyproject.toml. Scope (v1) mirrors the poetry engine:
 * an in-place version change of one or more direct dependencies that resolve to a leaf package (no
 * dependency edges and no extras), where the closure is provably unchanged. Everything else fails
 * loud with {@link Reason#RESOLUTION_REQUIRED} so a real relock never disagrees.
 */
public final class PdmLockEngine {

    private PdmLockEngine() {
    }

    public static Result regenerate(String pyprojectContent, @Nullable String oldLockContent, ExecutionContext ctx) {
        return regenerate(pyprojectContent, null, oldLockContent, ctx);
    }

    public static Result regenerate(String pyprojectContent, @Nullable String originalPyprojectContent,
                                    @Nullable String oldLockContent, ExecutionContext ctx) {
        Toml.Document pyproject = parseToml(pyprojectContent);
        // Best-effort: a null or unparseable original falls back to whole-pyproject reconciliation.
        Toml.Document originalPyproject = originalPyprojectContent == null ? null : parseToml(originalPyprojectContent);
        return regenerate(pyproject == null ?
                        LockInputs.unreadable("Edited pyproject.toml could not be parsed as TOML") : inputs(pyproject),
                originalPyproject == null ? null : inputs(originalPyproject), oldLockContent, ctx);
    }

    public static LockInputs<PdmProjection> inputs(Toml.Document pyproject) {
        try {
            return LockInputs.of(PdmProjection.of(pyproject));
        } catch (IllegalArgumentException e) {
            return LockInputs.unreadable("pyproject.toml is not what pdm reads: " + e.getMessage());
        }
    }

    public static Result regenerate(LockInputs<PdmProjection> edited, @Nullable LockInputs<PdmProjection> original,
                                    @Nullable String oldLockContent, ExecutionContext ctx) {
        if (oldLockContent == null) {
            return Result.failure(new Failure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, null, null,
                    "No existing pdm.lock; locking from scratch requires full dependency resolution, " +
                            "which the native engine does not support"));
        }
        PdmLock lock;
        try {
            lock = PdmLockReader.parse(oldLockContent);
        } catch (PdmLockFormatException e) {
            // the reader also refuses keys that a newer PDM writes and reads
            return Result.failure(new Failure(Kind.CANNOT_KNOW, Reason.MALFORMED_LOCK, null, null,
                    "Existing pdm.lock could not be parsed: " + e.getMessage()));
        }
        if (edited.getProjection() == null) {
            return Result.failure(requireNonNull(edited.getFailure()));
        }
        if (original != null && original.getProjection() == null) {
            return Result.failure(requireNonNull(original.getFailure()));
        }
        try {
            return new Run(edited.getProjection(), original == null ? null : original.getProjection(), lock, ctx).regenerate();
        } catch (PythonIndexException e) {
            return Result.failure(indexFailure(null, e));
        } catch (PdmLockFormatException e) {
            return Result.failure(new Failure(Kind.CANNOT_KNOW, Reason.MALFORMED_LOCK, null, null,
                    "Regenerated lock could not be emitted in pdm's format: " + e.getMessage()));
        }
    }

    private static Toml.@Nullable Document parseToml(String content) {
        SourceFile parsed = new TomlParser()
                .parse(new InMemoryExecutionContext(), content)
                .findFirst()
                .orElse(null);
        return parsed instanceof Toml.Document ? (Toml.Document) parsed : null;
    }

    private static Failure indexFailure(@Nullable String packageName, PythonIndexException e) {
        Reason reason;
        switch (e.getReason()) {
            case AUTH_FAILED:
                reason = Reason.AUTH_FAILED;
                break;
            case NOT_FOUND:
                reason = Reason.PACKAGE_NOT_FOUND;
                break;
            default:
                reason = Reason.INDEX_UNREACHABLE;
        }
        return new Failure(reason == Reason.PACKAGE_NOT_FOUND ? Kind.PM_REJECTS : Kind.CANNOT_KNOW,
                reason, packageName, e.getIndexUrl(), e.getMessage());
    }

    private static final class Change {
        final int packageIndex;
        final String canonicalName;
        final PythonVersionSpecifierSet constraint;

        Change(int packageIndex, String canonicalName, PythonVersionSpecifierSet constraint) {
            this.packageIndex = packageIndex;
            this.canonicalName = canonicalName;
            this.constraint = constraint;
        }
    }

    private static final class EngineFailure extends RuntimeException {
        final Failure failure;

        EngineFailure(Kind kind, Reason reason, @Nullable String packageName, String detail) {
            super(detail);
            this.failure = new Failure(kind, reason, packageName, null, detail);
        }
    }

    private static final class Run {
        private final PdmProjection pyproject;
        private final @Nullable PdmProjection originalPyproject;
        private final PdmLock lock;
        private final HttpSender http;
        private final SimpleIndexClient simpleClient;
        private final List<PythonPackageIndex> indexes;
        private final SupportedPythons pythons;

        private List<PdmLockPackage> packages;

        Run(PdmProjection pyproject, @Nullable PdmProjection originalPyproject, PdmLock lock, ExecutionContext ctx) {
            this.pyproject = pyproject;
            this.originalPyproject = originalPyproject;
            this.lock = lock;
            this.http = HttpSenderExecutionContextView.view(ctx).getHttpSender();
            this.simpleClient = new SimpleIndexClient(http);
            this.indexes = IndexDiscovery.discover(ctx, null, null, Environment.SYSTEM);
            this.pythons = supportedPythons(lock);
        }

        Result regenerate() {
            try {
                return run();
            } catch (EngineFailure e) {
                return Result.failure(e.failure);
            }
        }

        private Result run() {
            packages = new ArrayList<>(lock.getPackages());
            String newHash = PdmContentHash.hash(pyproject);
            // a lock whose hash records another manifest than the one before the edit was already out of date, and
            // pdm relocks that drift too, which the engine does not reproduce; refreshing the hash over it would
            // also make a stale lock pass `pdm lock --check`
            if (originalPyproject != null && !PdmContentHash.hash(originalPyproject).equals(lock.getContentHash())) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.RESOLUTION_REQUIRED, null,
                        "pdm.lock is out of date with pyproject.toml before the edit (its content_hash records " +
                                "another manifest); pdm would relock that drift, which the native engine does not reproduce");
            }

            requireSamePython();

            LockedGraph graph = graph();
            GroupedDeclarations declarations = GroupedDeclarations.pdm(pyproject);
            for (String group : lock.getGroups()) {
                String undeclared = declarations.getUndeclaredIncludes().get(Pep508Requirement.canonicalize(group));
                if (undeclared != null) {
                    throw new EngineFailure(Kind.PM_REJECTS, Reason.MALFORMED_MANIFEST, null,
                            "pdm refuses pyproject.toml: " + undeclared);
                }
            }
            if (originalPyproject != null) {
                regroup(graph, GroupedDeclarations.pdm(originalPyproject), declarations);
            }

            Map<String, @Nullable PythonVersionSpecifierSet> declared = collectDirectDeps(pyproject);
            Map<String, @Nullable PythonVersionSpecifierSet> originalDeclared =
                    originalPyproject == null ? null : collectDirectDeps(originalPyproject);
            Set<String> changedPackages = changedNames(originalDeclared, declared);

            Map<String, Integer> byName = new HashMap<>();
            for (int i = 0; i < packages.size(); i++) {
                byName.putIfAbsent(Pep508Requirement.canonicalize(packages.get(i).getName()), i);
            }

            List<PdmLockPackage> added = new ArrayList<>();
            List<Change> changes = new ArrayList<>();
            for (Map.Entry<String, @Nullable PythonVersionSpecifierSet> dep : declared.entrySet()) {
                // Leave pre-existing drift in a dependency the recipe never touched exactly as-is.
                if (changedPackages != null && !changedPackages.contains(dep.getKey())) {
                    continue;
                }
                Integer idx = byName.get(dep.getKey());
                if (idx == null) {
                    if (originalPyproject == null) {
                        throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, dep.getKey(),
                                "Declared dependency " + dep.getKey() + " is not in the existing lock; without the " +
                                        "manifest before the edit, whether the lock was already out of date is unknown");
                    }
                    added.add(addLeaf(dep.getKey(), dep.getValue(), graph.reach(declarations).get(dep.getKey())));
                    continue;
                }
                PythonVersionSpecifierSet constraint = dep.getValue();
                if (constraint == null) {
                    continue;
                }
                PythonVersion locked = PythonVersion.parse(packages.get(idx).getVersion());
                if (locked == null || !constraint.contains(locked, true)) {
                    changes.add(new Change(idx, dep.getKey(), constraint));
                }
            }

            if (originalPyproject == null) {
                requireNoOrphans(declared.keySet(), byName);
            }

            for (Change change : changes) {
                applyChange(change);
            }
            for (PdmLockPackage pkg : added) {
                insert(pkg);
            }

            PdmLock updated = lock.withPackages(packages).withGroups(remainingGroups()).withContentHash(newHash);
            return Result.success(PdmLockWriter.write(updated));
        }

        /**
         * pdm drops a deleted group from the groups it locks, and keeps one that is only left empty.
         */
        private List<String> remainingGroups() {
            if (originalPyproject == null) {
                return lock.getGroups();
            }
            Set<String> deleted = groupNames(originalPyproject);
            deleted.removeAll(groupNames(pyproject));
            List<String> remaining = new ArrayList<>(lock.getGroups());
            remaining.removeIf(group -> deleted.contains(Pep508Requirement.canonicalize(group)));
            return remaining;
        }

        private static Set<String> groupNames(PdmProjection pyproject) {
            Set<String> names = new HashSet<>(pyproject.mergedDevGroups().keySet());
            if (pyproject.getOptionalDependencies() != null) {
                for (String extra : pyproject.getOptionalDependencies().keySet()) {
                    names.add(Pep508Requirement.canonicalize(extra));
                }
            }
            return names;
        }

        /**
         * pdm records requires-python in the lock's targets and narrows package markers by it, neither of which the
         * engine recomputes. Without the manifest before the edit, the lock's target stands in for it.
         */
        private void requireSamePython() {
            String now = requiresPython(pyproject);
            boolean changed;
            if (originalPyproject != null) {
                changed = !Objects.equals(now, requiresPython(originalPyproject));
            } else {
                String locked = targetRequiresPython(lock);
                changed = now != null && locked != null && !samePython(now, locked);
            }
            if (changed) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, null,
                        "The edit changes the project's requires-python, which pdm records in the lock's targets " +
                                "and in package markers; that requires resolution");
            }
        }

        private static @Nullable String requiresPython(PdmProjection pyproject) {
            String value = pyproject.getRequiresPython();
            return value == null ? null : value.trim();
        }

        private static boolean samePython(String declared, String locked) {
            if (declared.equals(locked.trim())) {
                return true;
            }
            PythonVersionSpecifierSet a = PythonVersionSpecifierSet.parse(declared);
            return a != null && a.equals(PythonVersionSpecifierSet.parse(locked));
        }

        /**
         * pdm records each package's groups, and the markers it carries for them, from the declarations that reach it.
         * Drop the packages an edit leaves unreached and rewrite the groups of those it reaches otherwise. An edit that
         * gives a package a marker it does not already carry is refused, since pdm writes a marker of its own making.
         */
        private void regroup(LockedGraph graph, GroupedDeclarations before, GroupedDeclarations after) {
            String reshaped = before.firstReshaped(after);
            if (reshaped != null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, reshaped,
                        "The edit changes more than the version of " + reshaped + "'s declaration (its extras, marker " +
                                "or source), which changes the groups and markers pdm records; that requires resolution");
            }
            Set<String> affected = graph.affected(before, after);
            if (affected.isEmpty()) {
                return;
            }
            Map<String, LockedGraph.Reach> was = graph.reach(before);
            Map<String, LockedGraph.Reach> now = graph.reach(after);
            Map<String, Integer> entries = new HashMap<>();
            for (PdmLockPackage pkg : packages) {
                entries.merge(LockedGraph.key(pkg.getName(), pkg.getExtras()), 1, Integer::sum);
            }
            Set<String> declared = collectDirectDeps(pyproject).keySet();
            for (String name : affected) {
                if (now.containsKey(name) && !was.containsKey(name) && !entries.containsKey(name) && !declared.contains(name)) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                            "The edit needs " + name + ", which is not in the existing lock; that requires resolution");
                }
            }

            List<PdmLockPackage> kept = new ArrayList<>(packages.size());
            for (PdmLockPackage pkg : packages) {
                String name = LockedGraph.key(pkg.getName(), pkg.getExtras());
                LockedGraph.Reach reach = now.get(name);
                if (!affected.contains(name)) {
                    kept.add(pkg);
                } else if (reach != null) {
                    LockedGraph.Reach previous = was.get(name);
                    kept.add(previous != null && reach.sameAs(previous) ? pkg :
                            regrouped(pkg, previous, reach, entries.get(name) > 1));
                }
            }
            if (kept.size() < packages.size()) {
                for (PdmLockPackage pkg : packages) {
                    if (!was.containsKey(LockedGraph.key(pkg.getName(), pkg.getExtras()))) {
                        throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                                "What needs the locked package " + pkg.getName() + " can't be told from the lock, so " +
                                        "neither can what a removal leaves unused; that requires resolution");
                    }
                }
            }
            packages = kept;
        }

        private PdmLockPackage regrouped(PdmLockPackage pkg, LockedGraph.@Nullable Reach was, LockedGraph.Reach now,
                                         boolean forked) {
            boolean grouped = pkg.getGroups() != null;
            if (forked || was == null || grouped && !was.getGroups().equals(LockedGraph.canonical(pkg.getGroups())) ||
                !now.isAlways() && !now.sameMarker(was)) {
                throw unknownGroups(pkg, now);
            }
            return pkg.withGroups(grouped ? sorted(now.getGroups()) : null)
                    .withMarker(now.isAlways() ? null : pkg.getMarker());
        }

        private static List<String> sorted(Set<String> groups) {
            List<String> sorted = new ArrayList<>(groups);
            sorted.sort(Comparator.comparing((String group) -> !"default".equals(group)).thenComparing(group -> group));
            return sorted;
        }

        private EngineFailure unknownGroups(PdmLockPackage pkg, LockedGraph.Reach now) {
            return new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                    "The edit changes how " + pkg.getName() + " is reached, now from " + now.getGroups() +
                            ", which changes the groups or markers pdm records; that requires resolution");
        }

        private LockedGraph graph() {
            LockedGraph graph = new LockedGraph();
            for (PdmLockPackage pkg : packages) {
                if (pkg.getDependencies() == null) {
                    continue;
                }
                for (String dependency : pkg.getDependencies()) {
                    Pep508Requirement req = Pep508Requirement.parse(dependency);
                    if (req != null) {
                        graph.add(pkg.getName(), pkg.getExtras() == null ? emptySet() : pkg.getExtras(), req.getName(),
                                req.getExtras(), req.getMarker() == null ? null : req.getMarker().toString());
                    }
                }
            }
            return graph;
        }

        private static @Nullable Set<String> changedNames(
                @Nullable Map<String, @Nullable PythonVersionSpecifierSet> original,
                Map<String, @Nullable PythonVersionSpecifierSet> edited) {
            if (original == null) {
                return null;
            }
            Set<String> changed = new HashSet<>();
            Set<String> names = new HashSet<>(original.keySet());
            names.addAll(edited.keySet());
            for (String name : names) {
                if (!Objects.equals(original.get(name), edited.get(name))) {
                    changed.add(name);
                }
            }
            return changed;
        }

        private void requireNoOrphans(Set<String> roots, Map<String, Integer> byName) {
            Set<String> reachable = reachableFrom(roots, byName);
            for (PdmLockPackage pkg : packages) {
                String canonical = Pep508Requirement.canonicalize(pkg.getName());
                if (!reachable.contains(canonical)) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                            "Locked package " + pkg.getName() + " is not reachable from the declared " +
                                    "dependencies; pruning or adding a dependency requires resolution");
                }
            }
        }

        private Set<String> reachableFrom(Set<String> roots, Map<String, Integer> byName) {
            Set<String> reachable = new HashSet<>();
            Deque<String> queue = new ArrayDeque<>();
            for (String root : roots) {
                if (byName.containsKey(root) && reachable.add(root)) {
                    queue.add(root);
                }
            }
            while (!queue.isEmpty()) {
                PdmLockPackage pkg = packages.get(byName.get(queue.poll()));
                if (pkg.getDependencies() == null) {
                    continue;
                }
                for (String edge : pkg.getDependencies()) {
                    Pep508Requirement req = Pep508Requirement.parse(edge);
                    if (req != null && byName.containsKey(req.getCanonicalName()) && reachable.add(req.getCanonicalName())) {
                        queue.add(req.getCanonicalName());
                    }
                }
            }
            return reachable;
        }

        private void applyChange(Change change) {
            PdmLockPackage oldPkg = packages.get(change.packageIndex);
            if (packages.stream().filter(pkg -> Pep508Requirement.canonicalize(pkg.getName()).equals(change.canonicalName)).count() > 1) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        "Changing " + change.canonicalName + ", which the lock holds more than once, requires resolution");
            }
            if (oldPkg.getVcs() != null || oldPkg.getUrl() != null || oldPkg.getPath() != null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        "Changing the non-registry (source) package " + change.canonicalName + " is not supported");
            }

            Listing listing = fetchListing(change.canonicalName);
            Map<PythonVersion, List<PackageFile>> byVersion = groupByVersion(listing.listing, change.canonicalName);
            PythonVersion target = selectVersion(byVersion, change.constraint, pythons);
            if ((oldPkg.getMarker() != null || lock.getTargets().size() > 1) &&
                !Objects.equals(target, selectVersion(byVersion, change.constraint, SupportedPythons.ANY))) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        change.canonicalName + " is locked under a marker or for several targets, so pdm need not choose one " +
                                "version that supports every Python the project does; that requires resolution");
            }
            if (target == null) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.RESOLUTION_CONFLICT, change.canonicalName,
                        "No version of " + change.canonicalName + " matching the declared constraint is " +
                                "available at " + listing.index.getUrl());
            }

            List<PackageFile> files = byVersion.get(target);
            CoreMetadata metadata = fetchMetadata(change.canonicalName, files);
            boolean leaf = metadata.getRequiresDist().isEmpty() && metadata.getProvidesExtra().isEmpty() &&
                           oldPkg.getDependencies() == null && oldPkg.getExtras() == null;
            if (!leaf) {
                List<PackageFile> oldFiles = byVersion.get(PythonVersion.parse(oldPkg.getVersion()));
                CoreMetadata old = oldFiles == null ? null : fetchMetadata(change.canonicalName, oldFiles);
                if (old == null || !old.sameRequirements(metadata)) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                            "Version " + target + " of " + change.canonicalName + " declares other dependencies or " +
                                    "extras than the locked " + oldPkg.getVersion() + "; that requires resolution");
                }
            }
            requireDependentsAdmit(change.canonicalName, target);

            String summary = metadata.getSummary() != null ? metadata.getSummary() : oldPkg.getSummary();
            packages.set(change.packageIndex, oldPkg
                    .withVersion(target.toString())
                    .withRequiresPython(requiresPython(files))
                    .withSummary(summary)
                    .withFiles(lockFiles(change.canonicalName, files)));
        }

        private static @Nullable String requiresPython(List<PackageFile> files) {
            for (PackageFile file : files) {
                if (file.getRequiresPython() != null) {
                    return file.getRequiresPython();
                }
            }
            return null;
        }

        private List<PdmLockFile> lockFiles(String name, List<PackageFile> files) {
            List<PdmLockFile> lockFiles = new ArrayList<>();
            for (PackageFile file : files) {
                lockFiles.add(new PdmLockFile(file.getFilename(), null, "sha256:" + sha256(name, file)));
            }
            lockFiles.sort(Comparator.comparing(f -> f.getFile() != null ? f.getFile() : ""));
            return lockFiles;
        }

        /**
         * pdm keeps what other packages ask of one the edit changes, or revises those packages too.
         */
        private void requireDependentsAdmit(String name, PythonVersion target) {
            for (PdmLockPackage pkg : packages) {
                if (pkg.getDependencies() == null) {
                    continue;
                }
                for (String dependency : pkg.getDependencies()) {
                    Pep508Requirement req = Pep508Requirement.parse(dependency);
                    if (req != null && req.getCanonicalName().equals(name) && req.getSpecifiers() != null &&
                        !req.getSpecifiers().contains(target, true)) {
                        throw rejected(pkg.getName(), name, String.valueOf(req.getSpecifiers()), target);
                    }
                }
            }
        }

        private static EngineFailure rejected(String dependent, String name, @Nullable String asked, PythonVersion target) {
            return new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                    "The locked " + dependent + " requires " + name + " " + asked + ", which " + target +
                            " does not satisfy; pdm would choose another version or revise " + dependent);
        }

        private PdmLockPackage addLeaf(String name, @Nullable PythonVersionSpecifierSet constraint, LockedGraph.@Nullable Reach reach) {
            if (reach == null || constraint == null || !reach.getGroups().stream().allMatch(reach::isAlways)) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "Adding " + name + ", which is not in the existing lock, under a marker, in an extra or with no " +
                                "plain version constraint requires resolution");
            }
            if (!LockedGraph.canonical(lock.getGroups()).containsAll(reach.getGroups())) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "Adding " + name + " to a group pdm.lock does not lock, which pdm leaves unlocked until it is " +
                                "asked for, requires resolution");
            }
            Listing listing = fetchListing(name);
            Map<PythonVersion, List<PackageFile>> byVersion = groupByVersion(listing.listing, name);
            PythonVersion target = selectVersion(byVersion, constraint, pythons);
            if (lock.getTargets().size() > 1 && !Objects.equals(target, selectVersion(byVersion, constraint, SupportedPythons.ANY))) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "Adding " + name + " to a lock for several targets, each of which may need another version, " +
                                "requires resolution");
            }
            if (target == null) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.RESOLUTION_CONFLICT, name,
                        "No version of " + name + " matching the declared constraint is available at " +
                                listing.index.getUrl());
            }
            List<PackageFile> files = byVersion.get(target);
            CoreMetadata metadata = fetchMetadata(name, files);
            // pdm.lock lists an extra's requirements only once something asks for the extra
            if (!metadata.requiresOnlyInExtras()) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "Adding " + name + ", which has dependencies of its own, requires resolution");
            }
            return new PdmLockPackage(name, target.toString(), null, requiresPython(files), null, null, null, null, null,
                    null, null, null, metadata.getSummary() == null ? "" : metadata.getSummary(),
                    lock.getStrategy().contains("inherit_metadata") ? sorted(reach.getGroups()) : null, null, null,
                    lockFiles(name, files));
        }

        private void insert(PdmLockPackage added) {
            int at = 0;
            while (at < packages.size() &&
                   Pep508Requirement.canonicalize(packages.get(at).getName()).compareTo(added.getName()) < 0) {
                at++;
            }
            packages.add(at, added);
        }

        // ---- index access ----

        private static final class Listing {
            final PythonPackageIndex index;
            final PackageListing listing;

            Listing(PythonPackageIndex index, PackageListing listing) {
                this.index = index;
                this.listing = listing;
            }
        }

        private Listing fetchListing(String canonicalName) {
            PythonIndexException notFound = null;
            for (PythonPackageIndex index : indexes) {
                try {
                    PackageListing listing = simpleClient.listFiles(index, canonicalName);
                    if (!listing.getFiles().isEmpty()) {
                        return new Listing(index, listing);
                    }
                } catch (PythonIndexException e) {
                    if (e.getReason() != PythonIndexException.Reason.NOT_FOUND) {
                        throw e;
                    }
                    notFound = e;
                }
            }
            if (notFound != null) {
                throw notFound;
            }
            throw new EngineFailure(Kind.PM_REJECTS, Reason.PACKAGE_NOT_FOUND, canonicalName, "No configured index lists " + canonicalName);
        }

        private Map<PythonVersion, List<PackageFile>> groupByVersion(PackageListing listing, String pkg) {
            Map<PythonVersion, List<PackageFile>> byVersion = new LinkedHashMap<>();
            for (PackageFile file : listing.getFiles()) {
                if (file.isYanked()) {
                    continue;
                }
                DistFilename dist = DistFilename.parse(file.getFilename());
                if (dist == null || dist.getType() == DistFilename.Type.OTHER ||
                        !pkg.equals(Pep508Requirement.canonicalize(dist.getDistribution()))) {
                    continue;
                }
                PythonVersion version = PythonVersion.parse(dist.getVersion());
                if (version != null) {
                    byVersion.computeIfAbsent(version, k -> new ArrayList<>()).add(file);
                }
            }
            return byVersion;
        }

        private @Nullable PythonVersion selectVersion(Map<PythonVersion, List<PackageFile>> byVersion,
                                                      PythonVersionSpecifierSet constraint, SupportedPythons pythons) {
            PythonVersion best = null;
            for (Map.Entry<PythonVersion, List<PackageFile>> candidate : byVersion.entrySet()) {
                PythonVersion version = candidate.getKey();
                if (!constraint.contains(version, true) || candidate.getValue().stream().noneMatch(file -> pythons.allIn(file.getRequiresPython()))) {
                    continue;
                }
                if (best == null || version.compareTo(best) > 0) {
                    best = version;
                }
            }
            return best;
        }

        private CoreMetadata fetchMetadata(String pkg, List<PackageFile> files) {
            PackageFile wheel = null;
            PackageFile sdist = null;
            for (PackageFile file : files) {
                DistFilename dist = DistFilename.parse(file.getFilename());
                if (dist == null) {
                    continue;
                }
                if (dist.getType() == DistFilename.Type.WHEEL) {
                    if (wheel == null || (!Boolean.TRUE.equals(wheel.getCoreMetadataAvailable()) &&
                            Boolean.TRUE.equals(file.getCoreMetadataAvailable()))) {
                        wheel = file;
                    }
                } else if (dist.getType() == DistFilename.Type.SDIST && sdist == null) {
                    sdist = file;
                }
            }
            if (wheel != null) {
                CoreMetadata metadata = Pep658MetadataFetcher.fetch(http, wheel.getUrl());
                if (metadata == null) {
                    metadata = LazyWheelMetadataReader.read(http, wheel.getUrl());
                }
                if (metadata != null) {
                    return metadata;
                }
            }
            if (sdist == null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.INDEX_UNREACHABLE, pkg,
                        "Could not fetch dependency metadata for " + pkg);
            }
            CoreMetadata metadata = SdistMetadataReader.read(http, sdist.getUrl());
            if (metadata == null || !metadata.hasStaticRequiresDist()) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.DYNAMIC_SDIST_METADATA, pkg,
                        "Sdist metadata of " + sdist.getFilename() + " does not declare static Requires-Dist (PEP 643)");
            }
            return metadata;
        }

        private String sha256(String pkg, PackageFile file) {
            if (file.getSha256() != null) {
                return file.getSha256();
            }
            try (HttpSender.Response response = http.send(http.get(file.getUrl()).build())) {
                if (response.isSuccessful()) {
                    return Hashing.sha256Hex(response.getBodyAsBytes());
                }
            } catch (Exception ignored) {
                // fall through to the failure below
            }
            throw new EngineFailure(Kind.CANNOT_KNOW, Reason.HASH_UNAVAILABLE, pkg,
                    "The index lists " + file.getFilename() + " without a sha256 digest, and it could not be downloaded to hash");
        }

        // ---- manifest reading ----

        private Map<String, @Nullable PythonVersionSpecifierSet> collectDirectDeps(PdmProjection pyproject) {
            Map<String, @Nullable PythonVersionSpecifierSet> deps = new LinkedHashMap<>();
            addPep508List(deps, pyproject.getDependencies());
            if (pyproject.getOptionalDependencies() != null) {
                for (List<ManifestValue> extra : pyproject.getOptionalDependencies().values()) {
                    addPep508List(deps, extra);
                }
            }
            for (List<ManifestValue> group : pyproject.getDependencyGroups().values()) {
                addPep508List(deps, group);
            }
            for (List<ManifestValue> group : pyproject.getDevDependencies().values()) {
                addPep508List(deps, group);
            }
            return deps;
        }

        private void addPep508List(Map<String, @Nullable PythonVersionSpecifierSet> deps, @Nullable List<ManifestValue> list) {
            if (list == null) {
                return;
            }
            for (ManifestValue item : list) {
                if (item.asString() == null) {
                    continue;
                }
                Pep508Requirement req = Pep508Requirement.parse(item.asString());
                if (req != null) {
                    deps.put(req.getCanonicalName(), req.getSpecifiers());
                }
            }
        }
    }

    private static @Nullable String targetRequiresPython(PdmLock lock) {
        for (Map<String, String> target : lock.getTargets()) {
            String requires = target.get("requires_python");
            if (requires != null) {
                return requires;
            }
        }
        return null;
    }

    private static SupportedPythons supportedPythons(PdmLock lock) {
        List<PythonVersionSpecifierSet> ranges = new ArrayList<>();
        for (Map<String, String> target : lock.getTargets()) {
            PythonVersionSpecifierSet range = PythonVersionSpecifierSet.parse(target.get("requires_python"));
            if (range != null) {
                ranges.add(range);
            }
        }
        return SupportedPythons.of(ranges, true);
    }
}
