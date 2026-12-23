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
package org.openrewrite.python.internal.poetrylock;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;

/**
 * Regenerates poetry.lock natively from an edited pyproject.toml. Scope (v1): an in-place version
 * change of one or more direct dependencies that resolve to a leaf package (no dependency edges and
 * no extras), where the closure is provably unchanged. Everything else — adding or removing a
 * dependency, changing a dependency with its own edges/extras, non-registry sources, or a Python
 * bound change — fails loud with {@link Reason#RESOLUTION_REQUIRED} so a real relock never disagrees.
 */
public final class PoetryLockEngine {

    private static final Pattern GENERATED_BY = Pattern.compile("Poetry (\\S+)");

    private PoetryLockEngine() {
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

    public static LockInputs<PoetryProjection> inputs(Toml.Document pyproject) {
        try {
            return LockInputs.of(PoetryProjection.of(pyproject));
        } catch (IllegalArgumentException e) {
            return LockInputs.unreadable("pyproject.toml is not what poetry reads: " + e.getMessage());
        }
    }

    public static Result regenerate(LockInputs<PoetryProjection> edited, @Nullable LockInputs<PoetryProjection> original,
                                    @Nullable String oldLockContent, ExecutionContext ctx) {
        if (oldLockContent == null) {
            return Result.failure(new Failure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, null, null,
                    "No existing poetry.lock; locking from scratch requires full dependency resolution, " +
                            "which the native engine does not support"));
        }
        PoetryLock lock;
        try {
            lock = PoetryLockReader.parse(oldLockContent);
        } catch (PoetryLockFormatException e) {
            // the reader also refuses keys that a newer Poetry writes and reads
            return Result.failure(new Failure(Kind.CANNOT_KNOW, Reason.MALFORMED_LOCK, null, null,
                    "Existing poetry.lock could not be parsed: " + e.getMessage()));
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
        } catch (PoetryLockFormatException e) {
            return Result.failure(new Failure(Kind.CANNOT_KNOW, Reason.MALFORMED_LOCK, null, null,
                    "Regenerated lock could not be emitted in poetry's format: " + e.getMessage()));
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
        private final PoetryProjection pyproject;
        private final @Nullable PoetryProjection originalPyproject;
        private final PoetryLock lock;
        private final HttpSender http;
        private final SimpleIndexClient simpleClient;
        private final FlatIndexClient flatClient;
        private final List<PythonPackageIndex> indexes;
        private final SupportedPythons pythons;

        private List<PoetryLockPackage> packages;

        Run(PoetryProjection pyproject, @Nullable PoetryProjection originalPyproject, PoetryLock lock, ExecutionContext ctx) {
            this.pyproject = pyproject;
            this.originalPyproject = originalPyproject;
            this.lock = lock;
            this.http = HttpSenderExecutionContextView.view(ctx).getHttpSender();
            this.simpleClient = new SimpleIndexClient(http);
            this.flatClient = new FlatIndexClient(http);
            this.indexes = IndexDiscovery.discover(ctx, null, null, Environment.SYSTEM);
            this.pythons = supportedPythons(lock.getPythonVersions());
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
            boolean hashesGroups = hashesDependencyGroups();
            String newHash = PoetryContentHash.hash(pyproject, hashesGroups);
            // a lock whose hash records another manifest than the one before the edit was already out of date, and
            // poetry relocks that drift too, which the engine does not reproduce; refreshing the hash over it would
            // also make a stale lock pass `poetry check --lock`
            if (originalPyproject != null && !PoetryContentHash.hash(originalPyproject, hashesGroups).equals(lock.getContentHash())) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.RESOLUTION_REQUIRED, null,
                        "poetry.lock is out of date with pyproject.toml before the edit (its content-hash records " +
                                "another manifest); poetry would relock that drift, which the native engine does not reproduce");
            }

            requireSamePython();
            if (originalPyproject != null && writtenBefore("2.2") &&
                !pyproject.getDependencyGroups().equals(originalPyproject.getDependencyGroups())) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, null,
                        "The edit changes [dependency-groups], which the Poetry that wrote poetry.lock does not read; " +
                                "a newer one would lock every group, which requires resolution");
            }

            LockedGraph graph = graph();
            GroupedDeclarations declarations = GroupedDeclarations.poetry(pyproject);
            if (!declarations.getUndeclaredIncludes().isEmpty()) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.MALFORMED_MANIFEST, null,
                        "poetry refuses pyproject.toml: " + declarations.getUndeclaredIncludes().values().iterator().next());
            }
            if (originalPyproject != null) {
                regroup(graph, GroupedDeclarations.poetry(originalPyproject), declarations);
            }

            Map<String, @Nullable PythonVersionSpecifierSet> declared = collectDirectDeps(pyproject);
            Map<String, @Nullable PythonVersionSpecifierSet> originalDeclared =
                    originalPyproject == null ? null : collectDirectDeps(originalPyproject);
            Set<String> changedPackages = changedNames(originalDeclared, declared);

            Map<String, Integer> byName = new HashMap<>();
            for (int i = 0; i < packages.size(); i++) {
                byName.put(Pep508Requirement.canonicalize(packages.get(i).getName()), i);
            }

            List<PoetryLockPackage> added = new ArrayList<>();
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
            for (PoetryLockPackage pkg : added) {
                insert(pkg);
            }

            PoetryLock updated = lock.withPackages(packages).withContentHash(newHash);
            return Result.success(PoetryLockWriter.write(updated));
        }

        /**
         * Poetry before 2.3 leaves [dependency-groups] out of the hash, and later ones accept that from a lock whose
         * header names such a version.
         */
        private boolean hashesDependencyGroups() {
            return !writtenBefore("2.3") || originalPyproject != null &&
                    !PoetryContentHash.hash(originalPyproject, false).equals(lock.getContentHash());
        }

        private boolean writtenBefore(String version) {
            Matcher generatedBy = GENERATED_BY.matcher(lock.getHeader());
            PythonVersion wrote = generatedBy.find() ? PythonVersion.parse(generatedBy.group(1)) : null;
            return wrote != null && wrote.compareTo(requireNonNull(PythonVersion.parse(version))) < 0;
        }

        /**
         * poetry records the project's Python constraint as the lock's python-versions and narrows package markers by
         * it, neither of which the engine recomputes. Without the manifest before the edit, the lock's python-versions
         * stands in for it.
         */
        private void requireSamePython() {
            List<String> now = pythonConstraints(pyproject);
            boolean changed;
            if (originalPyproject != null) {
                changed = !now.equals(pythonConstraints(originalPyproject));
            } else {
                String locked = lock.getPythonVersions();
                changed = locked != null && !now.isEmpty() && now.stream().noneMatch(c -> samePython(c, locked));
            }
            if (changed) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, null,
                        "The edit changes the project's Python constraint, which poetry records as the lock's " +
                                "python-versions and in package markers; that requires resolution");
            }
        }

        private static List<String> pythonConstraints(PoetryProjection pyproject) {
            List<String> constraints = new ArrayList<>(2);
            if (pyproject.getRequiresPython() != null) {
                constraints.add(pyproject.getRequiresPython().trim());
            }
            ManifestValue python = pyproject.getPoetryDependencies() == null ? null :
                    pyproject.getPoetryDependencies().get("python");
            if (python != null) {
                constraints.add(String.valueOf(python.toJava()).trim());
            }
            return constraints;
        }

        private static boolean samePython(String declared, String locked) {
            if (declared.equals(locked.trim())) {
                return true;
            }
            PythonVersionSpecifierSet a = PoetryConstraint.toSpecifierSet(declared);
            return a != null && a.equals(PoetryConstraint.toSpecifierSet(locked));
        }

        /**
         * poetry records each package's groups, and the markers it carries for them, from the declarations that reach it.
         * Drop the packages an edit leaves unreached and rewrite the groups of those it reaches otherwise. An edit that
         * gives a package a marker it does not already carry is refused, since poetry writes a marker of its own making.
         */
        private void regroup(LockedGraph graph, GroupedDeclarations before, GroupedDeclarations after) {
            String reshaped = before.firstReshaped(after);
            if (reshaped != null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, reshaped,
                        "The edit changes more than the version of " + reshaped + "'s declaration (its extras, marker " +
                                "or source), which changes the groups and markers poetry records; that requires resolution");
            }
            Set<String> affected = graph.affected(before, after);
            if (lock.getRootExtras() != null) {
                for (List<String> extra : lock.getRootExtras().values()) {
                    for (String name : extra) {
                        if (affected.contains(Pep508Requirement.canonicalize(name))) {
                            throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                                    "The edit changes how " + name + ", which the lock's [extras] list, is reached; " +
                                            "that requires resolution");
                        }
                    }
                }
            }
            if (affected.isEmpty()) {
                return;
            }
            Map<String, LockedGraph.Reach> was = graph.reach(before);
            Map<String, LockedGraph.Reach> now = graph.reach(after);
            Map<String, Integer> entries = new HashMap<>();
            for (PoetryLockPackage pkg : packages) {
                entries.merge(Pep508Requirement.canonicalize(pkg.getName()), 1, Integer::sum);
            }
            Set<String> declared = collectDirectDeps(pyproject).keySet();
            for (String name : affected) {
                if (now.containsKey(name) && !was.containsKey(name) && !entries.containsKey(name) && !declared.contains(name)) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                            "The edit needs " + name + ", which is not in the existing lock; that requires resolution");
                }
            }

            List<PoetryLockPackage> kept = new ArrayList<>(packages.size());
            for (PoetryLockPackage pkg : packages) {
                String name = Pep508Requirement.canonicalize(pkg.getName());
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
                for (PoetryLockPackage pkg : packages) {
                    if (!was.containsKey(Pep508Requirement.canonicalize(pkg.getName()))) {
                        throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                                "What needs the locked package " + pkg.getName() + " can't be told from the lock, so " +
                                        "neither can what a removal leaves unused; that requires resolution");
                    }
                }
                requireNoSplitUndone(entries, now);
            }
            packages = kept;
        }

        /**
         * A package that lists one dependency several times, by Python version, makes poetry resolve each version range
         * apart, which can lock other packages at a version for each. Once it is gone poetry merges those again.
         */
        private void requireNoSplitUndone(Map<String, Integer> entries, Map<String, LockedGraph.Reach> now) {
            String split = null;
            for (Map.Entry<String, Integer> entry : entries.entrySet()) {
                if (entry.getValue() > 1 && now.containsKey(entry.getKey())) {
                    split = entry.getKey();
                }
            }
            if (split == null) {
                return;
            }
            for (PoetryLockPackage pkg : packages) {
                String name = Pep508Requirement.canonicalize(pkg.getName());
                if (!now.containsKey(name) && (entries.get(name) > 1 || listsADependencyTwice(pkg))) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                            "Without " + pkg.getName() + ", which poetry resolves apart for each Python version, poetry may " +
                                    "lock " + split + " at one version rather than several; that requires resolution");
                }
            }
        }

        private static boolean listsADependencyTwice(PoetryLockPackage pkg) {
            return pkg.getDependencies() != null &&
                   pkg.getDependencies().stream().anyMatch(dependency -> dependency.getConstraints().size() > 1);
        }

        private PoetryLockPackage regrouped(PoetryLockPackage pkg, LockedGraph.@Nullable Reach was, LockedGraph.Reach now,
                                            boolean forked) {
            if (forked || was == null || pkg.isOptional() != was.isOptional() ||
                !was.getGroups().equals(LockedGraph.canonical(pkg.getGroups()))) {
                throw unknownGroups(pkg, now);
            }
            Map<String, String> markers = new LinkedHashMap<>();
            for (String group : sorted(now.getGroups())) {
                if (now.isAlways(group)) {
                    continue;
                }
                if (!was.getGroups().contains(group) || !now.sameMarker(group, was)) {
                    throw unknownGroups(pkg, now);
                }
                String marker = pkg.getGroupMarkers() == null ? pkg.getMarker() : pkg.getGroupMarkers().get(group);
                if (marker != null) {
                    markers.put(group, marker);
                }
            }
            boolean one = markers.size() == now.getGroups().size() && new HashSet<>(markers.values()).size() == 1;
            return pkg.withGroups(sorted(now.getGroups()))
                    .withOptional(now.isOptional())
                    .withMarker(one ? markers.values().iterator().next() : null)
                    .withGroupMarkers(one || markers.isEmpty() ? null : markers);
        }

        private static List<String> sorted(Set<String> groups) {
            List<String> sorted = new ArrayList<>(groups);
            sorted.sort(Comparator.comparing((String group) -> !"main".equals(group)).thenComparing(group -> group));
            return sorted;
        }

        private EngineFailure unknownGroups(PoetryLockPackage pkg, LockedGraph.Reach now) {
            return new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, pkg.getName(),
                    "The edit changes how " + pkg.getName() + " is reached, now from " + now.getGroups() +
                            ", which changes the groups or markers poetry records; that requires resolution");
        }

        private LockedGraph graph() {
            LockedGraph graph = new LockedGraph();
            for (PoetryLockPackage pkg : packages) {
                if (pkg.getDependencies() == null) {
                    continue;
                }
                for (PoetryLockDependency dependency : pkg.getDependencies()) {
                    for (PoetryLockConstraint constraint : dependency.getConstraints()) {
                        Collection<String> asks = constraint.getExtras() == null ? emptySet() : constraint.getExtras();
                        if (!Boolean.TRUE.equals(constraint.getOptional())) {
                            graph.add(pkg.getName(), emptySet(), dependency.getName(), asks, constraint.getMarkers());
                        } else if (pkg.getExtras() != null) {
                            for (Map.Entry<String, List<String>> extra : pkg.getExtras().entrySet()) {
                                if (extra.getValue().stream().anyMatch(spec -> names(spec, dependency.getName()))) {
                                    graph.add(pkg.getName(), singleton(extra.getKey()), dependency.getName(), asks,
                                            constraint.getMarkers());
                                }
                            }
                        }
                    }
                }
            }
            return graph;
        }

        private static boolean names(String spec, String dependency) {
            Pep508Requirement req = Pep508Requirement.parse(spec);
            return req != null && req.getCanonicalName().equals(Pep508Requirement.canonicalize(dependency));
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

        /**
         * Without the manifest before the edit, a package no declaration reaches may be one the edit removed or one the
         * lock already kept out of date, so it defers to a real relock.
         */
        private void requireNoOrphans(Set<String> roots, Map<String, Integer> byName) {
            Set<String> reachable = reachableFrom(roots, byName);
            for (PoetryLockPackage pkg : packages) {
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
                PoetryLockPackage pkg = packages.get(byName.get(queue.poll()));
                if (pkg.getDependencies() == null) {
                    continue;
                }
                for (PoetryLockDependency edge : pkg.getDependencies()) {
                    String canonical = Pep508Requirement.canonicalize(edge.getName());
                    if (byName.containsKey(canonical) && reachable.add(canonical)) {
                        queue.add(canonical);
                    }
                }
            }
            return reachable;
        }

        private void applyChange(Change change) {
            PoetryLockPackage oldPkg = packages.get(change.packageIndex);
            if (packages.stream().filter(pkg -> Pep508Requirement.canonicalize(pkg.getName()).equals(change.canonicalName)).count() > 1) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        "Changing " + change.canonicalName + ", which the lock holds more than once, requires resolution");
            }
            if (oldPkg.getSource() != null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        "Changing the non-registry (source) package " + change.canonicalName + " is not supported");
            }

            Listing listing = fetchListing(change.canonicalName);
            Map<PythonVersion, List<PackageFile>> byVersion = groupByVersion(listing.listing, change.canonicalName);
            PythonVersion target = selectVersion(byVersion, change.constraint, pythons);
            if ((oldPkg.getMarker() != null || oldPkg.getGroupMarkers() != null) &&
                !Objects.equals(target, selectVersion(byVersion, change.constraint, SupportedPythons.ANY))) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                        change.canonicalName + " is locked under a marker, so poetry need not choose a version that supports " +
                                "every Python the project does; that requires resolution");
            }
            if (target == null) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.RESOLUTION_CONFLICT, change.canonicalName,
                        "No version of " + change.canonicalName + " matching the declared constraint is " +
                                "available at " + listing.index.getUrl());
            }

            List<PackageFile> files = byVersion.get(target);
            CoreMetadata metadata = fetchMetadata(change.canonicalName, listing.index, files);
            boolean leaf = metadata.getRequiresDist().isEmpty() && metadata.getProvidesExtra().isEmpty() &&
                           oldPkg.getDependencies() == null && oldPkg.getExtras() == null;
            if (!leaf) {
                List<PackageFile> oldFiles = byVersion.get(PythonVersion.parse(oldPkg.getVersion()));
                CoreMetadata old = oldFiles == null ? null : fetchMetadata(change.canonicalName, listing.index, oldFiles);
                if (old == null || !old.sameRequirements(metadata)) {
                    throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, change.canonicalName,
                            "Version " + target + " of " + change.canonicalName + " declares other dependencies or " +
                                    "extras than the locked " + oldPkg.getVersion() + "; that requires resolution");
                }
            }
            requireDependentsAdmit(change.canonicalName, target);

            String description = metadata.getSummary() != null ? metadata.getSummary() : oldPkg.getDescription();
            packages.set(change.packageIndex, oldPkg
                    .withVersion(target.toString())
                    .withDescription(description)
                    .withPythonVersions(pythonVersions(files))
                    .withFiles(lockFiles(change.canonicalName, listing.index, files)));
        }

        // poetry records python-versions verbatim from the index's per-file requires-python
        private static String pythonVersions(List<PackageFile> files) {
            for (PackageFile file : files) {
                if (file.getRequiresPython() != null) {
                    return file.getRequiresPython();
                }
            }
            return "*";
        }

        private List<PoetryLockFile> lockFiles(String name, PythonPackageIndex index, List<PackageFile> files) {
            List<PoetryLockFile> lockFiles = new ArrayList<>();
            for (PackageFile file : files) {
                lockFiles.add(new PoetryLockFile(file.getFilename(), "sha256:" + sha256(name, index, file)));
            }
            lockFiles.sort(Comparator.comparing(PoetryLockFile::getFile));
            return lockFiles;
        }

        /**
         * poetry keeps what other packages ask of one the edit changes, or revises those packages too.
         */
        private void requireDependentsAdmit(String name, PythonVersion target) {
            for (PoetryLockPackage pkg : packages) {
                if (pkg.getDependencies() == null) {
                    continue;
                }
                for (PoetryLockDependency dependency : pkg.getDependencies()) {
                    if (!Pep508Requirement.canonicalize(dependency.getName()).equals(name)) {
                        continue;
                    }
                    for (PoetryLockConstraint constraint : dependency.getConstraints()) {
                        String asked = constraint.getVersion();
                        PythonVersionSpecifierSet admits = asked == null ? null : PoetryConstraint.toSpecifierSet(asked);
                        if ("*".equals(asked) || admits != null && admits.contains(target, true)) {
                            continue;
                        }
                        throw rejected(pkg.getName(), name, asked, target);
                    }
                }
            }
        }

        private static EngineFailure rejected(String dependent, String name, @Nullable String asked, PythonVersion target) {
            return new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                    "The locked " + dependent + " requires " + name + " " + asked + ", which " + target +
                            " does not satisfy; poetry would choose another version or revise " + dependent);
        }

        private PoetryLockPackage addLeaf(String name, @Nullable PythonVersionSpecifierSet constraint, LockedGraph.@Nullable Reach reach) {
            if (reach == null || constraint == null || !reach.getGroups().stream().allMatch(reach::isAlways)) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "Adding " + name + ", which is not in the existing lock, under a marker, in an extra or with no " +
                                "plain version constraint requires resolution");
            }
            Listing listing = fetchListing(name);
            Map<PythonVersion, List<PackageFile>> byVersion = groupByVersion(listing.listing, name);
            PythonVersion target = selectVersion(byVersion, constraint, pythons);
            if (target == null) {
                throw new EngineFailure(Kind.PM_REJECTS, Reason.RESOLUTION_CONFLICT, name,
                        "No version of " + name + " matching the declared constraint is available at " +
                                listing.index.getUrl());
            }
            List<PackageFile> files = byVersion.get(target);
            CoreMetadata metadata = fetchMetadata(name, listing.index, files);
            if (!metadata.requiresOnlyInExtras()) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "Adding " + name + ", which has dependencies of its own, requires resolution");
            }
            Map<String, List<String>> extras = PoetryExtras.of(metadata.getRequiresDist());
            if (extras == null) {
                throw new EngineFailure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, name,
                        "An extra of " + name + " has a requirement that poetry may record in other words");
            }
            return PoetryLockPackage.builder()
                    .name(name)
                    .version(target.toString())
                    .description(metadata.getSummary() == null ? "" : metadata.getSummary())
                    .optional(false)
                    .pythonVersions(pythonVersions(files))
                    .groups(sorted(reach.getGroups()))
                    .files(lockFiles(name, listing.index, files))
                    .extras(extras.isEmpty() ? null : extras)
                    .build();
        }

        private void insert(PoetryLockPackage added) {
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

        private CoreMetadata fetchMetadata(String pkg, PythonPackageIndex index, List<PackageFile> files) {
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

        private String sha256(String pkg, PythonPackageIndex index, PackageFile file) {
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

        @SuppressWarnings("unchecked")
        private Map<String, @Nullable PythonVersionSpecifierSet> collectDirectDeps(PoetryProjection pyproject) {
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
            addPoetryDeps(deps, pyproject.getPoetryDependencies());
            addPoetryDeps(deps, pyproject.getDevDependencies());
            if (pyproject.getGroups() != null) {
                for (PoetryProjection.Group group : pyproject.getGroups().values()) {
                    addPoetryDeps(deps, group.getDependencies());
                }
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

        private void addPoetryDeps(Map<String, @Nullable PythonVersionSpecifierSet> deps,
                                   @Nullable Map<String, ManifestValue> table) {
            if (table == null) {
                return;
            }
            for (Map.Entry<String, ManifestValue> e : table.entrySet()) {
                if ("python".equals(e.getKey())) {
                    continue;
                }
                String canonical = Pep508Requirement.canonicalize(e.getKey());
                String constraint = poetryConstraintString(e.getValue());
                deps.put(canonical, constraint == null ? null : PoetryConstraint.toSpecifierSet(constraint));
            }
        }

        private @Nullable String poetryConstraintString(ManifestValue value) {
            if (value instanceof ManifestValue.Table) {
                ManifestValue version = ((ManifestValue.Table) value).get("version");
                return version == null ? null : version.asString();
            }
            return value.asString();
        }
    }

    private static SupportedPythons supportedPythons(@Nullable String pythonVersions) {
        if (pythonVersions == null) {
            return SupportedPythons.ANY;
        }
        List<PythonVersionSpecifierSet> ranges = new ArrayList<>();
        for (String alternative : pythonVersions.split("\\|\\|?")) {
            String range = "*".equals(alternative.trim()) ? "" : PoetryConstraint.toPep440(alternative);
            PythonVersionSpecifierSet parsed = PythonVersionSpecifierSet.parse(range);
            if (parsed != null) {
                ranges.add(parsed);
            }
        }
        return SupportedPythons.of(ranges, false);
    }
}
