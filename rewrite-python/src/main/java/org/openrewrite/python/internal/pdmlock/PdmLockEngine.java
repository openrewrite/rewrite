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

            if (originalPyproject != null) {
                requireSameGroups(GroupedDeclarations.pdm(originalPyproject),
                        GroupedDeclarations.pdm(pyproject));
            }

            Map<String, @Nullable PythonVersionSpecifierSet> declared = collectDirectDeps(pyproject);
            Map<String, @Nullable PythonVersionSpecifierSet> originalDeclared =
                    originalPyproject == null ? null : collectDirectDeps(originalPyproject);
            Set<String> changedPackages = changedNames(originalDeclared, declared);

            Map<String, Integer> byName = new HashMap<>();
            for (int i = 0; i < packages.size(); i++) {
                byName.putIfAbsent(Pep508Requirement.canonicalize(packages.get(i).getName()), i);
            }

            List<Change> changes = new ArrayList<>();
            for (Map.Entry<String, @Nullable PythonVersionSpecifierSet> dep : declared.entrySet()) {
                // Leave pre-existing drift in a dependency the recipe never touched exactly as-is.
                if (changedPackages != null && !changedPackages.contains(dep.getKey())) {
                    continue;
                }
                Integer idx = byName.get(dep.getKey());
                if (idx == null) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, dep.getKey(),
                            "Declared dependency " + dep.getKey() + " is not in the existing lock; " +
                                    "adding a dependency requires resolution, which the native engine does not support");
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

            // Tolerate orphans that already existed under the original declarations; only fail loud
            // on packages this edit orphaned (a removal or closure-shrinking change).
            Set<String> tolerated = originalDeclared == null ?
                    emptySet() : orphansUnder(originalDeclared.keySet(), byName);
            requireNoOrphans(declared.keySet(), byName, tolerated);

            for (Change change : changes) {
                applyLeafChange(change);
            }

            PdmLock updated = lock.withPackages(packages).withContentHash(newHash);
            return Result.success(PdmLockWriter.write(updated));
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
         * pdm records each package's groups, and the markers it carries for them, from the groups whose declarations
         * reach it. An edit that changes a declaration's extras, marker or source, or which groups reach a locked
         * package, changes entries this engine does not compute.
         */
        private void requireSameGroups(GroupedDeclarations before, GroupedDeclarations after) {
            String reshaped = before.firstReshaped(after);
            if (reshaped != null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, reshaped,
                        "The edit changes more than the version of " + reshaped + "'s declaration (its extras, marker " +
                                "or source), which changes the groups and markers pdm records; that requires resolution");
            }
            Map<String, Set<String>> was = before.reachableGroups(this::dependencyNames);
            Map<String, Set<String>> now = after.reachableGroups(this::dependencyNames);
            for (PdmLockPackage pkg : packages) {
                String name = Pep508Requirement.canonicalize(pkg.getName());
                Set<String> groups = now.get(name);
                if (groups != null && !groups.equals(was.get(name))) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                            "The edit changes the groups that reach " + pkg.getName() + " from " +
                                    (was.containsKey(name) ? was.get(name) : "none") + " to " + groups +
                                    ", which changes the groups and markers pdm records; that requires resolution");
                }
            }
        }

        private Collection<String> dependencyNames(String name) {
            List<String> names = new ArrayList<>();
            for (PdmLockPackage pkg : packages) {
                if (!Pep508Requirement.canonicalize(pkg.getName()).equals(name)) {
                    continue;
                }
                if (pkg.getDependencies() != null) {
                    for (String dependency : pkg.getDependencies()) {
                        Pep508Requirement req = Pep508Requirement.parse(dependency);
                        if (req != null) {
                                names.add(req.getCanonicalName());
                        }
                    }
                }
            }
            return names;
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

        private void requireNoOrphans(Set<String> roots, Map<String, Integer> byName, Set<String> tolerated) {
            Set<String> reachable = reachableFrom(roots, byName);
            for (PdmLockPackage pkg : packages) {
                String canonical = Pep508Requirement.canonicalize(pkg.getName());
                if (!reachable.contains(canonical) && !tolerated.contains(canonical)) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                            "Locked package " + pkg.getName() + " is not reachable from the declared " +
                                    "dependencies; pruning or adding a dependency requires resolution");
                }
            }
        }

        private Set<String> orphansUnder(Set<String> roots, Map<String, Integer> byName) {
            Set<String> reachable = reachableFrom(roots, byName);
            Set<String> orphans = new HashSet<>();
            for (PdmLockPackage pkg : packages) {
                String canonical = Pep508Requirement.canonicalize(pkg.getName());
                if (!reachable.contains(canonical)) {
                    orphans.add(canonical);
                }
            }
            return orphans;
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

        private void applyLeafChange(Change change) {
            PdmLockPackage oldPkg = packages.get(change.packageIndex);
            if (oldPkg.getDependencies() != null || oldPkg.getExtras() != null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        "Changing " + change.canonicalName + ", which has its own dependencies or extras, " +
                                "requires resolution; the native engine only changes leaf packages");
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
            if (!metadata.getRequiresDist().isEmpty() || !metadata.getProvidesExtra().isEmpty()) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        "Version " + target + " of " + change.canonicalName + " declares dependencies or extras; " +
                                "the native engine only regenerates leaf packages");
            }

            List<PdmLockFile> lockFiles = new ArrayList<>();
            for (PackageFile file : files) {
                lockFiles.add(new PdmLockFile(file.getFilename(), null, "sha256:" + sha256(change.canonicalName, file)));
            }
            lockFiles.sort(Comparator.comparing(f -> f.getFile() != null ? f.getFile() : ""));

            String summary = metadata.getSummary() != null ? metadata.getSummary() : oldPkg.getSummary();
            String requiresPython = null;
            for (PackageFile file : files) {
                if (file.getRequiresPython() != null) {
                    requiresPython = file.getRequiresPython();
                    break;
                }
            }

            packages.set(change.packageIndex, oldPkg
                    .withVersion(target.toString())
                    .withRequiresPython(requiresPython)
                    .withSummary(summary)
                    .withFiles(lockFiles));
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
