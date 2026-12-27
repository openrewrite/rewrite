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
package org.openrewrite.javascript.internal;

import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.DataTable;
import org.openrewrite.DataTableExecutionContextView;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.RecipeScheduler;
import org.openrewrite.Result;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.RecipeRunException;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.HostEnvironment;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.LockOnlyInstall;
import org.openrewrite.javascript.internal.lock.ManifestRules;
import org.openrewrite.javascript.internal.lock.Rejected;
import org.openrewrite.javascript.internal.lock.SpecUtils;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.table.NodeDependencyEditsDeclined;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markup;
import org.openrewrite.scheduling.SourceFileDeadline;
import org.openrewrite.table.SourcesFileResults;
import org.openrewrite.text.PlainText;
import org.openrewrite.yaml.YamlParser;
import org.openrewrite.yaml.tree.Yaml;

import java.lang.ref.Reference;
import java.lang.ref.SoftReference;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.Tree.randomId;

/**
 * The dependency recipes' one engine: the scan, each manifest's decision this cycle (made in generate from the
 * documents as the earlier recipes leave them, and again at a visit that finds one otherwise), and what it writes. It
 * keeps each manifest's {@link PackageJsonFacts} and each other file's {@link ConfigFileFacts}, not their text or trees.
 */
public final class NodeDependencyEdits implements PackageJsonHelper.FileEditor {

    /**
     * Why a manifest the recipe would edit is left as it is when the host parsed it without its marker: the marker
     * records the registries its lock is regenerated from.
     */
    public static final String UNMARKED = "this package.json was parsed without its NodeResolutionResult marker, " +
                                          "so its lock cannot be regenerated and it was not edited";

    public final NodeDependencyScan.Accumulator scan = new NodeDependencyScan.Accumulator();
    private final Rows rows;
    private final @Nullable String resolved;
    private final boolean reconcileNpmPeerDependencies;
    private final Set<Object> inserted = new HashSet<>();
    // the rows written this cycle and the files changed, which a later cycle does not write again
    private final Set<List<Object>> reported = new HashSet<>();
    private final Set<Path> failed = new HashSet<>();
    // the scanned files a package manager reads catalogs from
    private final Set<Path> yamlFiles = new HashSet<>();
    private final Map<Path, @Nullable ManagedFile> managed = new HashMap<>();
    private final Map<Path, @Nullable ManagedFile> managedOf = new HashMap<>();
    private final Map<Path, Rejected> rejected = new HashMap<>();
    private final Map<Path, Decision> decisions = new LinkedHashMap<>();
    private final Map<Path, ConfigFileFacts> visited = new HashMap<>();
    private final Map<Path, NodeDependencyScan.Manifest> visitedManifests = new HashMap<>();
    // a digest of how each visited file was left, which a later decision is compared with
    private final Map<Path, String> left = new LinkedHashMap<>();
    private final Map<Path, Regeneration> regenerations = new HashMap<>();
    // the lock being visited, as the recipes before this one leave it: the only lock text this recipe holds, and only
    // for its visit
    private @Nullable Path inHandPath;
    private @Nullable String inHand;
    // what each result changes of the lock in hand, where a later recipe or cycle makes the change again
    private final Map<LockFileRegeneration.Result, @Nullable LockDelta> deltas = new IdentityHashMap<>();
    // the locks a delta was applied to at this visit, by the delta their importers share
    private final Map<LockDelta, String> applied = new IdentityHashMap<>();
    // the regeneration each importer's lock was written from this cycle, and the importer then, which its manifest is
    // written by while the importer is unchanged
    private final Map<Path, Regeneration> wroteWith = new HashMap<>();
    private final Map<Path, PackageJsonFacts> wroteFrom = new HashMap<>();
    private int wroteIn = -1;
    // the first regeneration of the lock in hand by what the package manager reads, wherever it runs
    private final Map<String, LockFileRegeneration.@Nullable Result> installs = new HashMap<>();
    // the digest each lock was visited with this cycle
    private final Map<Path, String> visitedLocks = new HashMap<>();
    // the locks whose regeneration wrote, this cycle, the files beside them that their package manager rewrites
    private final Set<Path> wroteBeside = new HashSet<>();
    // a lock and the files whose edits it installs are written in one cycle or none of them is: the locks held back,
    // which this cycle tries without writing, those with a file written already, and the manifests held back
    private final Set<Path> awaiting = new HashSet<>();
    private final Set<Path> writing = new HashSet<>();
    private final Set<Path> waiting = new HashSet<>();
    private final Set<Path> waitingFiles = new HashSet<>();
    private final Map<Path, LockFileRegeneration.Failure> rejectedLocks = new HashMap<>();
    private final Map<Path, LockFileRegeneration.Failure> rejectedEdits = new HashMap<>();
    private final Set<Path> warnedStale = new HashSet<>();
    private final Set<Path> generated = new HashSet<>();
    private final Map<Path, Map<PackageJsonFacts, @Nullable PackageJsonFacts>> editedManifests = new HashMap<>();
    private int editedManifestsAt = -1;
    private final List<String> pending = new ArrayList<>();
    private final Map<Path, List<String>> warnedThisCycle = new HashMap<>();
    private @Nullable Decider decider;
    private @Nullable SourceFile visiting;
    private int version;
    // counts the files found at their visit otherwise than expected and the files held back
    private int found;
    // counts the regenerations made, which later recipes read the outcome of
    private int regenerated;
    private boolean linked;
    // what each lock's regenerations read, by its Reads or the array of paths several share
    private final Map<Object, ReadState> readStates = new IdentityHashMap<>();
    private final Map<Path, Set<Path>> installedToo = new HashMap<>();
    // the locks scanned after one whose package manager rewrites them, as it parses them, until the edits are decided
    private final Map<BesideKey, Object> scannedBeside = new HashMap<>();
    private String failedRegenerationWarning = "lock regeneration failed; dependency edits were not made";

    public NodeDependencyEdits(Rows rows) {
        this(rows, null, false);
    }

    public NodeDependencyEdits(Rows rows, boolean reconcileNpmPeerDependencies) {
        this(rows, null, reconcileNpmPeerDependencies);
    }

    /**
     * An engine whose decisions ask whether each manifest's marker resolves {@code resolved}, by
     * {@link Decision#resolves()}.
     */
    public NodeDependencyEdits(Rows rows, @Nullable String resolved) {
        this(rows, resolved, false);
    }

    private NodeDependencyEdits(Rows rows, @Nullable String resolved, boolean reconcileNpmPeerDependencies) {
        this.rows = rows;
        this.resolved = resolved;
        this.reconcileNpmPeerDependencies = reconcileNpmPeerDependencies;
    }

    /**
     * Warn of a failed lock regeneration with {@code warning}, followed by the failure's detail, in place of saying
     * the dependency edits were not made.
     */
    public NodeDependencyEdits warningOnFailedRegeneration(String warning) {
        this.failedRegenerationWarning = warning;
        return this;
    }

    /**
     * The rows a recipe writes: a failed regeneration (named after {@code packageName} when it names no package) and a
     * declined edit.
     */
    public static Rows rows(NodeLockRegenerationFailures failures, NodeDependencyEditsDeclined declines,
                            @Nullable String packageName) {
        return new Rows() {
            @Override
            public void failure(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
                failures.insertRow(ctx, LockFileRegeneration.failureRow(packageJson, failure, packageName));
            }

            @Override
            void failureAtEndOfRun(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
                insertInAnyCycle(ctx, failures, LockFileRegeneration.failureRow(packageJson, failure, packageName));
            }

            @Override
            public void declined(ExecutionContext ctx, Path path, String reason) {
                declines.insertRow(ctx, new NodeDependencyEditsDeclined.Row(path.toString(),
                        packageName == null ? "" : packageName, reason));
            }

            @Override
            void declinedInAnyCycle(ExecutionContext ctx, Path path, String reason) {
                insertInAnyCycle(ctx, declines, new NodeDependencyEditsDeclined.Row(path.toString(),
                        packageName == null ? "" : packageName, reason));
            }

            @Override
            Object table() {
                return failures;
            }
        };
    }

    /**
     * Note what a dependency recipe's scan reads from {@code sf}.
     */
    public void scan(SourceFile sf) {
        linked = false;
        readStates.clear();
        installedToo.clear();
        Path p = sf.getSourcePath();
        String basename = String.valueOf(p.getFileName());
        if (sf instanceof Yaml.Documents && readsCatalogsFrom(basename)) {
            yamlFiles.add(p);
        }
        if (NodeDependencyScan.capturePackageManagerFile(scan, sf)) {
            return;
        }
        if (PackageJsonHelper.isLockFile(basename)) {
            if (sf instanceof Json.Document || sf instanceof Yaml.Documents || sf instanceof PlainText) {
                NodeDependencyScan.captureLock(scan, sf);
                for (LockFileRegeneration regeneration : besideOf(p).values()) {
                    String text = print(sf);
                    Object read = regeneration.readBeside(basename, text);
                    if (read != null) {
                        scannedBeside.put(new BesideKey(p, NodeDependencyScan.digest(text)), read);
                    }
                }
            }
            return;
        }
        // one parsed without its marker too: the package manager reads it, and a recipe that would edit it says so
        if (sf instanceof Json.Document && "package.json".equals(basename)) {
            scan.projects.computeIfAbsent(p, k -> new NodeDependencyScan.ProjectState()).capturedPackageJson =
                    NodeDependencyScan.Manifest.of(sf, resolved);
        }
    }

    private static boolean readsCatalogsFrom(String fileName) {
        for (LockFileRegeneration regeneration : LockFileRegeneration.ALL) {
            if (fileName.equals(regeneration.manifestRules().catalogFile())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Decide every scanned manifest's edit; the package-manager files the decisions create.
     */
    public List<SourceFile> decideAll(ExecutionContext ctx, Decider decider) {
        this.decider = decider;
        forgetEarlierRuns(ctx);
        // a deferred manifest is decided again from this cycle's scan
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals != null && deferrals.cycle < cycle(ctx)) {
            deferrals.pending.clear();
        }
        ctx.pollMessage(TRIED);
        BesideReads reads = ctx.getMessage(BESIDE_READS);
        if (reads != null) {
            reads.byFile.values().removeIf(read -> read.cycle < cycle(ctx) - 1);
        }
        Verdicts verdicts = ctx.getMessage(VERDICTS);
        if (verdicts != null) {
            // a rejection holds no lock and is kept for the run, so a project reading the rejected manifest reads the
            // same in every later cycle
            verdicts.byInputs.values().removeIf(verdict -> verdict.cycle < cycle(ctx) - 1 &&
                                                          (verdict.result == null || verdict.result.isSuccess()));
        }
        PackageJsonHelper.addFileEditor(ctx, this);
        linkWorkspaceMembers();
        for (Path project : new TreeMap<>(scan.projects).keySet()) {
            if (captured(project) != null) {
                decide(ctx, project, null);
            }
        }
        for (Map.Entry<BesideKey, Object> read : scannedBeside.entrySet()) {
            for (Path lock : besideOf(read.getKey().getPath()).keySet()) {
                if (regenerates(ctx, lock)) {
                    keepRead(ctx, read.getKey(), read.getValue());
                }
            }
        }
        scannedBeside.clear();
        if (deferrals != null) {
            // an edit undone in an earlier cycle and made by another recipe since is no longer missing
            deferrals.unmade.keySet().removeIf(owner -> {
                Decision decision = decisions.get(owner.getPath());
                return owner.equals(owner(owner.getPath())) && (decision == null || !decision.edits());
            });
        }
        rejectFailedEdits(ctx);
        List<SourceFile> created = new ArrayList<>();
        for (ManagedFile file : managed.values()) {
            if (file != null && file.created) {
                // created with the lock that installs it, once that lock's visit tried it
                if (waitsForLocks(ctx, file.path)) {
                    waitingFiles.add(file.path);
                    continue;
                }
                NodeCatalogs output = output(file, current(ctx, file));
                if (output != null && !output.print().isEmpty()) {
                    generated.add(file.path);
                    recordChange(ctx, null, output.getDocument());
                    created.add(output.getDocument());
                }
            }
        }
        NodeDependencyScan.decided(scan);
        return created;
    }

    // once per scan: a recipe run asks for a visitor for each source file, and linking maps every workspace
    private void linkWorkspaceMembers() {
        if (!linked) {
            NodeDependencyScan.linkWorkspaceMembers(scan);
            linked = true;
        }
    }

    /**
     * The catalogs the package manager of {@code packageJson} reads for it, as the recipes before this one left
     * them, with this cycle's edits.
     */
    public @Nullable NodeCatalogs of(ExecutionContext ctx, Path packageJson) {
        ManagedFile file = managedOf(packageJson);
        return file == null ? null : current(ctx, file);
    }

    /**
     * {@code packageJson} as the recipes before this one in the cycle leave it, as scanned.
     */
    public @Nullable SourceFile editedBefore(ExecutionContext ctx, Path packageJson) {
        NodeDependencyScan.Manifest captured = captured(packageJson);
        return captured == null ? null : captured.document(editedBeforeFacts(ctx, captured));
    }

    // a manifest's facts as the recipes before this one in the cycle leave them, as scanned
    private PackageJsonFacts editedBeforeFacts(ExecutionContext ctx, NodeDependencyScan.Manifest captured) {
        return PackageJsonHelper.editedBefore(ctx, this, captured.getPath(), captured.getFacts());
    }

    /**
     * Whether the scan holds {@code packageJson} as a manifest the recipes edit.
     */
    public boolean holds(Path packageJson) {
        return captured(packageJson) != null;
    }

    /**
     * A package-manager file with this cycle's edits, and pnpm's cleanup of the catalogs they leave unused.
     */
    @Override
    public ConfigFileFacts edit(ExecutionContext ctx, Path path, ConfigFileFacts facts) {
        ManagedFile managedFile = managed.get(path);
        if (managedFile == null || managedFile.bun) {
            return facts;
        }
        if (!facts.equals(managedFile.editedFrom) || managedFile.editedAt != version) {
            NodeCatalogs out = output(managedFile, managedFile.replay(managedFile.read(facts)));
            managedFile.editedFrom = facts;
            managedFile.editedAt = version;
            managedFile.edited = out == null ? facts : ConfigFileFacts.of(path, out.print());
        }
        ConfigFileFacts edited = requireNonNull(managedFile.edited);
        Map<String, @Nullable Object> pruning = pruning(ctx, managedFile, edited);
        return pruning == null ? edited :
                ConfigFileFacts.of(path, managedFile.read(edited).pruned(pruning).print());
    }

    /**
     * A manifest with this cycle's edits.
     */
    @Override
    public PackageJsonFacts edit(ExecutionContext ctx, Path path, PackageJsonFacts facts) {
        return editedManifest(path, facts);
    }

    @Override
    public boolean waits(Path path) {
        return waiting.contains(path) || waitingFiles.contains(path) || awaiting.contains(path);
    }

    @Override
    public long revision() {
        return (long) version + found + regenerated;
    }

    /**
     * The digest of the lock at {@code path}, or of a file its package manager rewrites beside one, with this recipe's
     * edits installed; null while they are not tried yet.
     */
    @Override
    public @Nullable String lockAfter(ExecutionContext ctx, Path path, String digest) {
        Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, path));
        Regeneration r = importer == null ? null : regeneration(ctx, importer);
        if (r != null && r.needed) {
            return r.unknown ? null : r.lockDigest == null ? digest : r.lockDigest;
        }
        for (Path lock : besideOf(path).keySet()) {
            Path besideImporter = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
            Regeneration beside = besideImporter == null ? null : regeneration(ctx, besideImporter);
            if (beside == null || !beside.needed) {
                continue;
            }
            if (beside.unknown) {
                return null;
            }
            String text = beside.result == null ? null : beside.result.file(String.valueOf(path.getFileName()));
            return text == null ? digest : NodeDependencyScan.digest(text);
        }
        return digest;
    }

    /**
     * The visitor writing this cycle's decisions: package-manager files edited in place, manifests edited or marked
     * declined, and each lock regenerated from its importers as edited.
     */
    public TreeVisitor<Tree, ExecutionContext> visitor(Decider decider) {
        this.decider = decider;
        linkWorkspaceMembers();
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sf = withoutStaleWarning(ctx, withoutDeferralWarning(ctx, (SourceFile) tree));
                Path p = sf.getSourcePath();
                pending.clear();
                SourceFile out;
                visiting = sf;
                try {
                    if (managed.get(p) != null && captured(p) == null) {
                        out = visitManaged(ctx, requireNonNull(managed.get(p)), sf);
                    } else if (captured(p) != null) {
                        out = visitManifest(ctx, sf,
                                getCursor().getRoot().getMessage(KEEP_MARKERS_OF_STALE_LOCKS, false));
                    } else if (scan.lockToPackage.containsKey(p)) {
                        try {
                            out = visitLock(ctx, sf);
                            // the run discards this visit even where the exception was caught within it
                            SourceFileDeadline.check();
                        } catch (RuntimeException e) {
                            abandoned(ctx, p, e);
                            throw e;
                        }
                    } else {
                        ConfigFileFacts scanned = scan.packageManagerFiles.get(p);
                        if (scanned != null) {
                            // a regeneration after this visit reads the file as the recipes before this one left it
                            ConfigFileFacts at = NodeDependencyScan.packageManagerFile(scan, sf);
                            found += at.equals(scanned) ? 0 : 1;
                            visited.put(p, at);
                        }
                        return sf;
                    }
                } finally {
                    visiting = null;
                }
                for (String warning : pending) {
                    out = warn(out, warning);
                }
                recordChange(ctx, (SourceFile) tree, out);
                List<String> added = warningsAdded(sf, out);
                if (!added.isEmpty()) {
                    warnedThisCycle.put(p, added);
                }
                return out;
            }
        };
    }

    private static List<String> warningsAdded(SourceFile before, SourceFile after) {
        Set<String> had = new HashSet<>();
        for (Markup.Warn warn : before.getMarkers().findAll(Markup.Warn.class)) {
            had.add(warn.getMessage());
        }
        List<String> added = new ArrayList<>();
        for (Markup.Warn warn : after.getMarkers().findAll(Markup.Warn.class)) {
            if (!had.contains(warn.getMessage())) {
                added.add(warn.getMessage());
            }
        }
        return added;
    }

    private SourceFile visitManaged(ExecutionContext ctx, ManagedFile file, SourceFile sf) {
        Path p = sf.getSourcePath();
        ConfigFileFacts at = ConfigFileFacts.of(p, print(sf));
        if (!generated.contains(p)) {
            found += at.equals(base(ctx, file)) ? 0 : 1;
            visited.put(p, at);
            for (Path manifest : new ArrayList<>(decisions.keySet())) {
                if (managedOf(manifest) == file) {
                    decide(ctx, manifest, p);
                }
            }
        }
        rejectFailedEdits(ctx);
        if (waitsForLocks(ctx, p)) {
            waitingFiles.add(p);
            left.put(p, digest(at));
            return sf;
        }
        for (Decision decision : decisions.values()) {
            if (!decision.withdrawn && !decision.fileEdits.isEmpty() && managedOf(decision.path) == file) {
                made(ctx, decision.path);
            }
        }
        SourceFile out = managedOut(file, sf);
        Map<String, @Nullable Object> pruning = pruning(ctx, file, out == sf ? at : ConfigFileFacts.of(p, print(out)));
        if (pruning != null) {
            // what the install that writes the lock drops of the file is dropped from the file in hand
            out = file.read(out).pruned(pruning).getDocument();
        }
        left.put(p, digest(out == sf ? at : ConfigFileFacts.of(p, print(out))));
        if (out == sf || print(out).equals(print(sf))) {
            return sf;
        }
        for (Path lock : scan.lockToPackage.keySet()) {
            for (Path importer : NodeDependencyScan.lockImporters(scan, lock)) {
                if (managedOf(importer) == file && !awaiting.contains(lock)) {
                    writing.add(lock);
                    break;
                }
            }
        }
        return out;
    }

    // a package-manager file read as edited by a lock whose regeneration is not tried yet waits for the next cycle with
    // the edits that lock installs
    private boolean waitsForLocks(ExecutionContext ctx, Path file) {
        boolean waits = false;
        for (Path lock : new TreeMap<>(scan.lockToPackage).keySet()) {
            Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
            Regeneration r = importer == null ? null : regeneration(ctx, importer);
            if (r == null || !r.needed || !readsFile(lock, importer, file)) {
                continue;
            }
            if (holdsBack(ctx, lock)) {
                waits = true;
            } else if (r.unknown && visitedLocks.containsKey(lock) && !readByWritten(file)) {
                // written from files a recipe before this one changed since: the next cycle writes it again
                waits = true;
                holdBack(ctx, lock);
            }
        }
        return waits;
    }

    // whether importer's regeneration of lock reads file, or reads it once an edit creates it
    private boolean readsFile(Path lock, Path importer, Path file) {
        ManagedFile catalogs = managedOf(importer);
        return catalogs != null && catalogs.path.equals(file) ||
               NodeDependencyScan.reads(scan, importer, lock).contains(file);
    }

    // whether a manifest written this cycle reads its edit from file, which then cannot wait: the next cycle would find
    // the manifest edited and leave file as it is
    private boolean readByWritten(Path file) {
        ManagedFile managedFile = managed.get(file);
        for (Decision decision : decisions.values()) {
            if (!decision.withdrawn && decision.manifestEdit != null && visitedManifests.containsKey(decision.path) &&
                !waiting.contains(decision.path) && managedOf(decision.path) == managedFile) {
                return true;
            }
        }
        return false;
    }

    // whether lock and every file whose edit it installs are left to the next cycle, which is decided once, before the
    // first of them is written: they are when one of the edits is not tried yet, or an earlier recipe left the lock
    private boolean holdsBack(ExecutionContext ctx, Path lock) {
        if (awaiting.contains(lock) || writing.contains(lock)) {
            return awaiting.contains(lock);
        }
        Set<Path> group = group(lock);
        boolean holds = false;
        for (Path member : group) {
            if (writing.contains(member)) {
                return false;
            }
            holds |= awaiting.contains(member) || !tried(ctx, member);
        }
        if (holds) {
            for (Path member : group) {
                holdBack(ctx, member);
            }
        }
        return holds;
    }

    private void holdBack(ExecutionContext ctx, Path lock) {
        found += awaiting.add(lock) ? 1 : 0;
        for (Path importer : NodeDependencyScan.lockImporters(scan, lock)) {
            Decision decision = decisions.get(importer);
            if (decision != null && !decision.withdrawn && decision.edits()) {
                await(ctx, importer, lock);
            }
        }
    }

    // a lock left as it is leaves its edits too: the next cycle tries them again, with what this one read of the registry
    private void abandoned(ExecutionContext ctx, Path lock, RuntimeException e) {
        Throwable cause = e instanceof RecipeRunException && e.getCause() != null ? e.getCause() : e;
        List<Path> importers = NodeDependencyScan.lockImporters(scan, lock);
        Verdicts verdicts = ctx.getMessage(VERDICTS);
        if (verdicts != null) {
            verdicts.byInputs.keySet().removeIf(key -> key.recipe == rows.table() && importers.contains(key.importer));
        }
        ctx.pollMessage(TRIED);
        writing.remove(lock);
        wroteWith.keySet().removeAll(importers);
        holdBack(ctx, lock);
        for (Path importer : importers) {
            Decision decision = decisions.get(importer);
            if (decision != null && !decision.withdrawn && decision.edits()) {
                unmade(ctx, importer, new LockFileRegeneration.Failure(LockFileRegeneration.Kind.CANNOT_KNOW,
                        LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null,
                        "the visit of " + lock + " did not finish: " + cause.getMessage()));
            }
        }
    }

    // whether each edit lock installs is known to install, from the lock in hand or an earlier cycle's verdict
    private boolean tried(ExecutionContext ctx, Path lock) {
        List<Path> importers = NodeDependencyScan.lockImporters(scan, lock);
        if (!edits(importers)) {
            return true;
        }
        if (PackageJsonHelper.waitedBefore(ctx, this, lock) || rewritesVisited(lock)) {
            return false;
        }
        for (Path importer : importers) {
            Decision decision = decisions.get(importer);
            if (captured(importer) != null && decision != null && !decision.withdrawn && decision.edits() &&
                regeneration(ctx, importer).unknown) {
                return false;
            }
        }
        return true;
    }

    // the lock and those that install an edit of it too: a catalog two locks share, or a workspace member with a lock of
    // its own
    private Set<Path> group(Path lock) {
        Set<Path> group = new LinkedHashSet<>();
        Deque<Path> unfollowed = new ArrayDeque<>(Collections.singleton(lock));
        while (!unfollowed.isEmpty()) {
            Path next = unfollowed.poll();
            if (!group.add(next)) {
                continue;
            }
            unfollowed.addAll(installedTogether(next));
            Set<ManagedFile> edited = editedFilesOf(next);
            for (Path other : edited.isEmpty() ? Collections.<Path>emptySet() : scan.lockToPackage.keySet()) {
                if (!group.contains(other) && !Collections.disjoint(edited, editedFilesOf(other))) {
                    unfollowed.add(other);
                }
            }
        }
        return group;
    }

    // the locks of the edited manifests that lock's install takes too, and those whose install takes an edited manifest
    // of lock
    private Set<Path> installedTogether(Path lock) {
        Set<Path> together = new HashSet<>();
        for (Decision decision : decisions.values()) {
            Path own = decision.withdrawn || !decision.edits() ? null :
                    NodeDependencyScan.lockFor(scan, decision.path);
            if (own == null) {
                continue;
            }
            Set<Path> others = installedToo.computeIfAbsent(decision.path,
                    k -> NodeDependencyScan.installedToo(scan, k, own));
            if (own.equals(lock)) {
                together.addAll(others);
            } else if (others.contains(lock)) {
                together.add(own);
            }
        }
        return together;
    }

    private Set<ManagedFile> editedFilesOf(Path lock) {
        Set<ManagedFile> files = new HashSet<>();
        for (Path importer : NodeDependencyScan.lockImporters(scan, lock)) {
            ManagedFile file = managedOf(importer);
            if (file != null && !file.ops.isEmpty()) {
                files.add(file);
            }
        }
        return files;
    }

    private SourceFile visitManifest(ExecutionContext ctx, SourceFile sf, boolean keepMarkersOfStaleLocks) {
        Path p = sf.getSourcePath();
        NodeDependencyScan.Manifest at = NodeDependencyScan.Manifest.of(sf, resolved);
        // a recipe two others name is one instance, which visits each file again as it left it
        if (visitedManifests.containsKey(p) && digest(at.getFacts()).equals(left.get(p))) {
            return sf;
        }
        found += at.getFacts().equals(before(ctx, p)) ? 0 : 1;
        visitedManifests.put(p, at);
        decide(ctx, p, p);
        rejectFailedEdits(ctx);
        Decision decision = decisions.get(p);
        SourceFile out = sf;
        if (decision != null && !decision.withdrawn && (decision.manifestEdit != null || holdsCatalogEdits(p))) {
            // a lock written earlier this cycle holds this edit, whatever the edits decided since make of its inputs
            Regeneration r = wroteIn == cycle(ctx) && wroteWith.containsKey(p) &&
                             wroteFrom.get(p).equals(before(ctx, p)) ? wroteWith.get(p) : regeneration(ctx, p);
            Path lock = NodeDependencyScan.lockFor(scan, p);
            // an edit decided after its lock was visited has nothing to try it this cycle
            if (lock != null && r.needed && (holdsBack(ctx, lock) || r.unknown && visitedLocks.containsKey(lock))) {
                await(ctx, p, lock);
                left.put(p, digest(at.getFacts()));
                return sf;
            }
            Json.Document edited = sf instanceof Json.Document ? editOf(p).apply((Json.Document) sf) : null;
            if (edited != null && edited != sf && keepMarkersOfStaleLocks && leftStale(p)) {
                // the marker keeps recording what the lock holds, so a later cycle sees the manifest changed
                Json.Document kept = edited.withMarkers(sf.getMarkers());
                out = print(kept).equals(print(sf)) ? sf : kept;
            } else if (edited != null && edited != sf) {
                out = PackageJsonHelper.withResolvedDeps(PackageJsonHelper.refreshMarker(edited), r.resolved);
            }
            if (lock != null && visitedLocks.containsKey(lock)) {
                r.resolved = null;
            }
            if (lock != null && out != sf) {
                writing.add(lock);
            }
            made(ctx, p);
            if (r.result != null && !r.result.isSuccess()) {
                failure(ctx, p, requireNonNull(r.result.getFailure()));
                out = warn(out, "lock regeneration failed: " + r.result.getErrorMessage());
            }
        }
        LockFileRegeneration.Failure rejection = rejectedEdits.get(p);
        // a waiting manifest's rejection is reported with its verdict in the next cycle
        if (rejection != null && !waiting.contains(p)) {
            failure(ctx, p, rejection);
        }
        for (String warning : decision == null ? Collections.<String>emptySet() : decision.warnings) {
            out = warn(out, warning);
        }
        // the facts the decision leaves, which a later decision is compared with
        left.put(p, digest(out == sf ? at.getFacts() : editedManifest(p, at.getFacts())));
        return out;
    }

    /**
     * Keep, in the cycle of the given cursor, the marker of a manifest whose lock is left stale, so that the next
     * cycle sees the manifest changed from what its lock holds. Only for a run that regenerates such locks then.
     */
    public static void keepMarkersOfStaleLocks(Cursor cursor) {
        cursor.getRoot().putMessage(KEEP_MARKERS_OF_STALE_LOCKS, true);
    }

    private boolean leftStale(Path packageJson) {
        Path lock = NodeDependencyScan.lockFor(scan, packageJson);
        return lock != null && warnedStale.contains(lock);
    }

    private SourceFile visitLock(ExecutionContext ctx, SourceFile sf) {
        Path p = sf.getSourcePath();
        String text = print(sf);
        String digest = NodeDependencyScan.digest(text);
        String visitedAs = visitedLocks.get(p);
        if (visitedAs != null && (digest.equals(visitedAs) || digest.equals(lockAfter(ctx, p, visitedAs)))) {
            return sf;
        }
        found += digest.equals(lockDigest(ctx, p)) ? 0 : 1;
        visitedLocks.put(p, digest);
        readBeside(ctx, p, text);
        // an earlier recipe that holds this lock back hands on what it would have written
        boolean heldBefore = PackageJsonHelper.waitedBefore(ctx, this, p);
        Tried tried = heldBefore ? ctx.getMessage(TRIED) : null;
        if (tried != null && !(tried.lock.equals(p) && tried.from.equals(digest))) {
            tried = null;
        }
        inHand = !heldBefore ? text : tried == null ? null : tried.applyTo(text);
        inHandPath = inHand == null ? null : p;
        try {
            decideUnwritten(ctx, p);
            if (holdsBack(ctx, p)) {
                tryAhead(ctx, p, digest, tried);
                left.put(p, digest(lockLeft(ctx, p)));
                return sf;
            }
            if (heldBefore) {
                // this recipe has no edit for the lock, which the earlier one writes in the next cycle, but may read one
                // that another lock takes, whose verdict the recipes after this one wait for
                tryAhead(ctx, p, digest, tried);
                left.put(p, digest(lockLeft(ctx, p)));
                return sf;
            }
            SourceFile out = writeLock(ctx, sf, text);
            if (out != sf) {
                writing.add(p);
                // the lock beside this one, whose regeneration wrote this file
                writing.addAll(besideOf(p).keySet());
            }
            return out;
        } finally {
            inHandPath = null;
            inHand = null;
            installs.clear();
            applied.clear();
            deltas.clear();
            release(ctx, p);
        }
    }

    // the edits of lock's manifests decided again, where nothing is written of them yet, from what the recipes before this
    // one leave now that the lock's visit rejected edits of theirs
    private void decideUnwritten(ExecutionContext ctx, Path lock) {
        for (Path importer : NodeDependencyScan.lockImporters(scan, lock)) {
            // one visited where an earlier recipe's edit left this one nothing to do may have an edit now
            if (decisions.containsKey(importer) && !writing.contains(lock) &&
                (!visitedManifests.containsKey(importer) || waiting.contains(importer) ||
                 PackageJsonHelper.waitedBefore(ctx, this, importer))) {
                decide(ctx, importer, null);
            }
        }
    }

    // a lock visited before every edit it installs: regenerated from the lock in hand, and the edits it rejects undone
    // before their files are visited
    private SourceFile writeLock(ExecutionContext ctx, SourceFile sf, String text) {
        Path p = sf.getSourcePath();
        rejectFailedEdits(ctx);
        LockFileRegeneration.Failure rejected = rejectedLocks.get(p);
        if (rejected != null) {
            // the manifests visited before the rejection was known are reported here, those waiting in the next cycle
            for (Map.Entry<Path, LockFileRegeneration.Failure> edit : rejectedEdits.entrySet()) {
                if (visitedManifests.containsKey(edit.getKey()) && !waiting.contains(edit.getKey())) {
                    failure(ctx, edit.getKey(), writing.contains(p) ? alreadyEdited(edit.getKey(), edit.getValue()) :
                            edit.getValue());
                }
            }
            // one an earlier cycle's visit installed without the edits it rejects is not warned of them again
            SourceFile out = installedWithoutRejected(ctx, p) ? sf :
                    warn(sf, failedRegenerationWarning + ": " + rejected.getDetail());
            left.put(p, digest(lockLeft(ctx, p)));
            return out;
        }
        Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, p));
        LockFileRegeneration.Result result = importer == null ? null : regeneration(ctx, importer).result;
        SourceFile out = sf;
        if (result != null && result.isSuccess()) {
            String content = requireNonNull(result.getLockFileContent());
            out = content.equals(text) ? sf : PackageJsonHelper.reparseLock(sf, content);
            regenerated(ctx, p);
            if (wroteIn != cycle(ctx)) {
                wroteWith.clear();
                wroteFrom.clear();
                wroteIn = cycle(ctx);
            }
            for (Path member : NodeDependencyScan.lockImporters(scan, p)) {
                Regeneration r = regenerations.get(member);
                PackageJsonFacts from = captured(member) == null ? null : before(ctx, member);
                if (r != null && r.needed && r.result != null && r.result.isSuccess() && from != null) {
                    wroteWith.put(member, r);
                    wroteFrom.put(member, from);
                }
            }
        } else if (result != null) {
            failure(ctx, requireNonNull(importer), requireNonNull(result.getFailure()));
            out = warn(sf, "lock regeneration failed: " + result.getErrorMessage());
        } else {
            String beside = writtenBeside(ctx, p);
            out = beside == null || beside.equals(text) ? sf : PackageJsonHelper.reparseLock(sf, beside);
            for (Path member : membersLeavingStale(p)) {
                String why = p + " is left as it is: yarn run at its workspace root installs " + member +
                             " too, whose edit regenerates only the lock beside it";
                failure(ctx, member, new LockFileRegeneration.Failure(LockFileRegeneration.Kind.CANNOT_KNOW,
                        LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null, why));
                out = warn(out, why);
            }
        }
        left.put(p, digest(lockLeft(ctx, p)));
        return out;
    }

    private void installsWithoutRejected(ExecutionContext ctx, Path lock) {
        InstalledWithoutRejected installed = ctx.computeMessageIfAbsent(INSTALLED_WITHOUT_REJECTED,
                k -> new InstalledWithoutRejected(ctx));
        installed.locks.add(owner(lock));
        ctx.putMessage(INSTALLED_WITHOUT_REJECTED, installed);
    }

    private boolean installedWithoutRejected(ExecutionContext ctx, Path lock) {
        InstalledWithoutRejected installed = ctx.getMessage(INSTALLED_WITHOUT_REJECTED);
        return installed != null && ctx.getMessage(DEFERRED) != null && installed.locks.contains(owner(lock));
    }

    // a manifest written by a verdict its lock then does not install, as when a registry changed between the cycles
    private static LockFileRegeneration.Failure alreadyEdited(Path manifest, LockFileRegeneration.Failure failure) {
        return new LockFileRegeneration.Failure(LockFileRegeneration.Kind.CANNOT_KNOW, failure.getReason(),
                failure.getPackageName(), manifest + " was edited before its lock could not be regenerated: " +
                                          failure.getDetail());
    }

    // a lock held back: the regeneration of each edit is tried from the lock in hand, and its verdict kept for the next
    // cycle, which writes the edit and the lock
    private void tryAhead(ExecutionContext ctx, Path lock, String visitedAs, @Nullable Tried earlier) {
        if (inHand == null) {
            return;
        }
        Verdicts verdicts = ctx.computeMessageIfAbsent(VERDICTS, k -> new Verdicts(ctx));
        List<Path> importers = NodeDependencyScan.lockImporters(scan, lock);
        // a verdict is read again only for an edit or the importer the lock takes: each other member of a workspace
        // would cost a regeneration that nothing reads; the lock's own manifest goes first, as the others share its
        // install
        Set<Path> read = new LinkedHashSet<>();
        for (Path importer : importers) {
            Decision decision = decisions.get(importer);
            if (captured(importer) != null && (importer.equals(importers.get(0)) || decision != null &&
                                                                                    !decision.withdrawn && decision.edits())) {
                read.add(importer);
            }
        }
        Path takes = importerOf(ctx, importers);
        if (takes != null) {
            read.add(takes);
        }
        Regeneration failed = null;
        for (Path importer : read) {
            Regeneration r = regeneration(ctx, importer);
            if (!r.needed || r.unknown) {
                continue;
            }
            keep(ctx, verdicts, importer, r);
            if (r.result != null && !r.result.isSuccess() && failed == null) {
                failed = r;
            }
        }
        ctx.putMessage(VERDICTS, verdicts);
        LockDelta delta = null;
        if (failed != null) {
            // the next cycle reports the failure; the recipes after this one try the lock without these edits
            for (Path manifest : cancel(lock)) {
                waiting.add(manifest);
                unmade(ctx, manifest, requireNonNull(requireNonNull(failed.result).getFailure()));
            }
            version++;
            rebuild();
            takes = importerOf(ctx, importers);
        }
        if (takes != null) {
            Regeneration r = regeneration(ctx, takes);
            if (r.unknown) {
                // what the earlier recipes leave of the lock stands until this one's verdict is known
                return;
            }
            if (failed != null && r.needed && r.result != null && !r.result.isSuccess()) {
                // fails without the rejected edits too, for another it reads
                keep(ctx, verdicts, takes, r);
            } else if (r.result != null && r.result.getLockFileContent() != null) {
                delta = delta(r, takes);
                if (delta == null) {
                    // the next recipe has no lock to try its edits from, and waits for the cycle that writes this one
                    ctx.pollMessage(TRIED);
                    return;
                }
                if (failed != null) {
                    // installs without the rejected edits, which the next cycle writes
                    keep(ctx, verdicts, takes, r);
                    installsWithoutRejected(ctx, lock);
                }
            }
        }
        ctx.putMessage(TRIED, Tried.after(earlier, lock, visitedAs, delta));
    }

    private void keep(ExecutionContext ctx, Verdicts verdicts, Path importer, Regeneration r) {
        verdicts.byInputs.put(new VerdictKey(rows.table(), importer, r.inputs), new Verdict(withoutLock(r.result),
                r.resolved, delta(r, importer), r.lockDigest, r.pruning, r.strictInputs, cycle(ctx)));
    }

    // what r changes of the lock in hand
    private @Nullable LockDelta delta(Regeneration r, Path importer) {
        String after = r.result == null ? null : r.result.getLockFileContent();
        LockFileRegeneration installs = LockFileRegeneration.forPackageManager(
                NodeDependencyScan.packageManager(scan, importer));
        if (r.delta == null && after != null && installs != null) {
            if (!deltas.containsKey(r.result)) {
                deltas.put(r.result, LockDelta.between(requireNonNull(inHand), after, installs.printers(after)));
            }
            r.delta = deltas.get(r.result);
        }
        return r.delta;
    }

    // a file beside a lock its package manager rewrites (npm's yarn.lock), kept as it parses it while an edit that
    // regenerates that lock is pending, since the two are never in hand together
    private void readBeside(ExecutionContext ctx, Path beside, String text) {
        for (Map.Entry<Path, LockFileRegeneration> lock : besideOf(beside).entrySet()) {
            if (regenerates(ctx, lock.getKey())) {
                keepRead(ctx, beside, lock.getValue(), text);
            }
        }
    }

    private static void keepRead(ExecutionContext ctx, Path beside, LockFileRegeneration regeneration, String text) {
        BesideReads reads = ctx.getMessage(BESIDE_READS);
        BesideKey key = new BesideKey(beside, NodeDependencyScan.digest(text));
        BesideRead known = reads == null ? null : reads.byFile.get(key);
        Object read = known != null ? known.read : regeneration.readBeside(String.valueOf(beside.getFileName()), text);
        if (read != null) {
            keepRead(ctx, key, read);
        }
    }

    private static void keepRead(ExecutionContext ctx, BesideKey key, Object read) {
        BesideReads reads = ctx.computeMessageIfAbsent(BESIDE_READS, k -> new BesideReads(ctx));
        reads.byFile.put(key, new BesideRead(read, cycle(ctx)));
        ctx.putMessage(BESIDE_READS, reads);
    }

    // the locks in beside's directory whose package manager rewrites a file of its name, with their regeneration
    private Map<Path, LockFileRegeneration> besideOf(Path beside) {
        Map<Path, LockFileRegeneration> locks = new LinkedHashMap<>();
        for (Map.Entry<Path, NodeDependencyScan.LockFacts> lock : scan.locks.entrySet()) {
            if (lock.getKey().equals(beside) || !Objects.equals(lock.getKey().getParent(), beside.getParent())) {
                continue;
            }
            for (PackageManager pm : lock.getValue().getWrittenBy()) {
                LockFileRegeneration regeneration = LockFileRegeneration.forPackageManager(pm);
                if (regeneration != null && regeneration.writesBesideLock(String.valueOf(beside.getFileName()))) {
                    locks.put(lock.getKey(), regeneration);
                }
            }
        }
        return locks;
    }

    private boolean rewritesVisited(Path lock) {
        for (Path beside : visitedLocks.keySet()) {
            if (!beside.equals(lock) && !wroteBeside.contains(lock) && besideOf(beside).containsKey(lock)) {
                return true;
            }
        }
        return false;
    }

    // whether an edit of this cycle regenerates lock: one it installs, or one of another file it is regenerated from
    private boolean regenerates(ExecutionContext ctx, Path lock) {
        List<Path> importers = NodeDependencyScan.lockImporters(scan, lock);
        return edits(importers) || importerOf(ctx, importers) != null;
    }

    private boolean edits(List<Path> importers) {
        for (Path importer : importers) {
            Decision decision = decisions.get(importer);
            if (decision != null && !decision.withdrawn && decision.edits()) {
                return true;
            }
        }
        return false;
    }

    // what the regeneration of lock reads of the files beside it that it rewrites: always their parse, kept at their
    // visit, so that a verdict reads the same whether or not one of them is in hand
    private Map<Path, Object> besideReads(ExecutionContext ctx, Path lock,
                                          @Nullable LockFileRegeneration regeneration, StringBuilder key) {
        BesideReads reads = ctx.getMessage(BESIDE_READS);
        if (regeneration == null || reads == null) {
            return emptyMap();
        }
        Map<Path, Object> besideReads = new LinkedHashMap<>();
        for (LockFileRegeneration other : LockFileRegeneration.ALL) {
            Path beside = lock.resolveSibling(other.getLockFile());
            if (beside.equals(lock) || !regeneration.writesBesideLock(other.getLockFile()) ||
                !scan.locks.containsKey(beside)) {
                continue;
            }
            String digest = lockDigest(ctx, beside);
            // kept for the next cycle too, which knows a rejection by the same files
            BesideRead read = digest == null ? null : reads.byFile.computeIfPresent(new BesideKey(beside, digest),
                    (file, kept) -> new BesideRead(kept.read, cycle(ctx)));
            if (read != null) {
                besideReads.put(beside, read.read);
                key.append('\0').append(beside).append('=').append(digest);
            }
        }
        return besideReads;
    }

    // the lock's text is dropped once its visit is over; what it resolves is kept for the manifests not yet visited
    private void release(ExecutionContext ctx, Path lock) {
        for (Path importer : NodeDependencyScan.lockImporters(scan, lock)) {
            Regeneration r = regenerations.get(importer);
            if (r != null) {
                r.result = withoutLock(r.result);
                r.inHand = false;
                if (visitedManifests.containsKey(importer)) {
                    r.resolved = null;
                }
                if (!awaiting.contains(lock) && !PackageJsonHelper.waitedBefore(ctx, this, lock) && r.result != null && r.result.isSuccess()) {
                    // written, so the verdict it was written by is read no more
                    Verdicts verdicts = ctx.getMessage(VERDICTS);
                    if (verdicts != null) {
                        verdicts.byInputs.remove(new VerdictKey(rows.table(), importer, r.inputs));
                    }
                }
            }
        }
    }

    private static LockFileRegeneration.@Nullable Result withoutLock(LockFileRegeneration.@Nullable Result result) {
        if (result == null || result.getLockFileContent() == null && result.getFiles().isEmpty()) {
            return result;
        }
        // a file held as the value it is printed from keeps only that value, and pnpm-workspace.yaml what was pruned
        return new LockFileRegeneration.Result(null, result.getFailure(), emptyMap(), result.getPrinted());
    }

    // leave path's edit to the next cycle, which writes it with its lock once this cycle's visit of the lock tried it;
    // nothing is written or warned this cycle
    private void await(ExecutionContext ctx, Path path, Path lock) {
        found += (awaiting.add(lock) ? 1 : 0) + (waiting.add(path) ? 1 : 0);
        Deferrals deferrals = deferrals(ctx);
        String why = lock + " is visited after " + path + ", so the regeneration that installs its edit is tried " +
                     "there and both are written in the next cycle";
        Owner owner = owner(path);
        if (deferrals.cycle == cycle(ctx) && deferrals.pending.containsKey(owner)) {
            return;
        }
        // waiting again on the same inputs means the lock's visit did not try them; on new inputs, an earlier recipe
        // changed what the lock installs after its visit
        Regeneration r = regenerations.get(path);
        if (!deferrals.awaited.computeIfAbsent(owner, k -> new HashSet<>()).add(r == null ? "" : r.inputs) &&
            cycle(ctx) > 2) {
            waiting.remove(path);
            // withdrawn, so that the lock is not written with an edit its manifest is left without
            Decision decision = decisions.get(path);
            if (decision != null && !decision.withdrawn) {
                Decision withdrawn = new Decision(this, path, null, decision.facts, decision.base, decision.revision);
                withdrawn.withdrawn = true;
                install(withdrawn);
            }
            leftUnmade(ctx, path, why + ", which did not try it from the same files");
            return;
        }
        deferrals.cycle = cycle(ctx);
        deferrals.pending.put(owner, new Deferral(rows, new LockFileRegeneration.Failure(
                LockFileRegeneration.Kind.CANNOT_KNOW, LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null, why)));
        ctx.putMessage(DEFERRED, deferrals);
    }

    // what the run left for later cycles, made with the rows the recipes of this cycle wrote before
    private static Deferrals deferrals(ExecutionContext ctx) {
        return ctx.computeMessageIfAbsent(DEFERRED, k -> {
            Deferrals deferrals = new Deferrals(ctx);
            for (PackageJsonHelper.FileEditor editor : PackageJsonHelper.fileEditors(ctx)) {
                deferrals.rows.addAll(((NodeDependencyEdits) editor).reported);
                for (Path path : ((NodeDependencyEdits) editor).failed) {
                    deferrals.reported.add(((NodeDependencyEdits) editor).owner(path));
                }
            }
            return deferrals;
        });
    }

    // whether a row is the first of its kind in the run; the engine writes those of a later cycle itself, as a data
    // table drops them
    private boolean firstReport(ExecutionContext ctx, Object... row) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        return reported.add(Arrays.asList(row)) && (deferrals == null || deferrals.rows.add(Arrays.asList(row)));
    }

    // whether an edit of path was left to this cycle, whose rows are then its first
    private boolean waitedFor(ExecutionContext ctx, Path path) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        return cycle(ctx) > 1 && deferrals != null && deferrals.awaited.containsKey(owner(path));
    }

    private static <R> void insertInAnyCycle(ExecutionContext ctx, DataTable<R> table, R row) {
        DataTableExecutionContextView.view(ctx).getDataTableStore().insertRow(table, ctx, row);
    }

    // SourcesFileResults takes rows of the first cycle only, and an edit held back is made in a later one
    private void recordChange(ExecutionContext ctx, @Nullable SourceFile before, SourceFile after) {
        Path path = after.getSourcePath();
        if (before == after || Result.isLocalAndHasNoChanges(before, after) ||
            !firstReport(ctx, owner(path), "changed") || cycle(ctx) == 1 || ctx.getMessage(DEFERRED) == null) {
            return;
        }
        // as the first cycle's rows: the recipe's own, then one for each recipe it is a part of but the run's root
        List<Recipe> stack = recipeStack(ctx);
        int leaf = stack.size() - 1;
        for (int i = leaf; i > 0 || i == 0 && leaf == 0; i--) {
            Duration effort = i == leaf ? stack.get(i).getEstimatedEffortPerOccurrence() : null;
            insertInAnyCycle(ctx, new SourcesFileResults(Recipe.noop()), new SourcesFileResults.Row(
                    before == null ? "" : path.toString(), path.toString(),
                    i == 0 || i == 1 && i < leaf ? "" : stack.get(i - 1).getName(), stack.get(i).getName(),
                    effort == null ? 0L : effort.getSeconds(), cycle(ctx)));
        }
    }

    private static List<Recipe> recipeStack(ExecutionContext ctx) {
        try {
            return ctx.getCycleDetails().getCurrentRecipeStack();
        } catch (NoSuchMethodError e) {
            // a host that brings a core before 8.142.0 names only the recipe itself
            Recipe recipe = ctx.getCycleDetails().getCurrentRecipe();
            return recipe == null ? Collections.emptyList() : Collections.singletonList(recipe);
        }
    }

    private Owner owner(Path path) {
        return new Owner(rows.table(), path);
    }

    // path's edit is written, so its verdict is read no more and nothing of it is left to report
    private void made(ExecutionContext ctx, Path path) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals != null) {
            deferrals.unmade.remove(owner(path));
        }
    }

    // what a lock is left as, told by what its regeneration reads, as its text is not kept
    private String lockLeft(ExecutionContext ctx, Path lock) {
        Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
        if (importer != null && regeneration(ctx, importer).needed) {
            return "regenerated from " + regeneration(ctx, importer).inputs;
        }
        for (Path other : scan.lockToPackage.keySet()) {
            if (!other.equals(lock) && Objects.equals(other.getParent(), lock.getParent())) {
                Path besideImporter = importerOf(ctx, NodeDependencyScan.lockImporters(scan, other));
                if (besideImporter != null && regeneration(ctx, besideImporter).needed) {
                    return "written beside the regeneration from " + regeneration(ctx, besideImporter).inputs;
                }
            }
        }
        return "as it was";
    }

    private List<Path> membersLeavingStale(Path lock) {
        List<Path> members = new ArrayList<>();
        for (Decision decision : decisions.values()) {
            if (!decision.withdrawn && decision.edits() &&
                lock.equals(NodeDependencyScan.workspaceLockLeftStale(scan, decision.path))) {
                members.add(decision.path);
            }
        }
        return members;
    }

    // what the regeneration of the lock beside p writes at p besides that lock: npm's yarn.lock
    private @Nullable String writtenBeside(ExecutionContext ctx, Path p) {
        for (Path lock : scan.lockToPackage.keySet()) {
            if (lock.equals(p) || !Objects.equals(lock.getParent(), p.getParent())) {
                continue;
            }
            // written with the lock beside it, not while that waits for the next cycle
            if (awaiting.contains(lock)) {
                continue;
            }
            Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
            LockFileRegeneration.Result result = importer == null ? null : regeneration(ctx, importer).result;
            String text = result == null ? null : result.file(String.valueOf(p.getFileName()));
            if (result != null && result.isSuccess() && besideOf(p).containsKey(lock)) {
                // npm leaves the yarn.lock of a tree without packages as it is
                wroteBeside.add(lock);
            }
            if (text != null) {
                return text;
            }
        }
        return null;
    }

    // what the install that regenerates a lock below a package-manager file drops from it, where that install read it
    // as edited: pnpm drops from pnpm-workspace.yaml the entries of packages the lock no longer holds
    private @Nullable Map<String, @Nullable Object> pruning(ExecutionContext ctx, ManagedFile file,
                                                            ConfigFileFacts edited) {
        if (!file.rules.mayPruneWorkspaceSettings(requireNonNull(edited.print()))) {
            return null;
        }
        for (Path lock : new TreeMap<>(scan.lockToPackage).keySet()) {
            if (under(file.path.getParent(), lock) == null) {
                continue;
            }
            Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
            Regeneration regeneration = importer == null ? null : regeneration(ctx, importer);
            Pruning pruning = regeneration == null ? null : regeneration.pruning;
            if (pruning != null && pruning.file.equals(file.path) && pruning.from.equals(edited.getDigest())) {
                return pruning.settings;
            }
        }
        return null;
    }

    // the importer whose regeneration the lock takes: the first that edits its own manifest, else the last whose
    // regeneration reads a file this cycle's decisions edit
    private @Nullable Path importerOf(ExecutionContext ctx, List<Path> importers) {
        for (Path importer : importers) {
            Decision decision = decisions.get(importer);
            if (captured(importer) != null && decision != null && !decision.withdrawn &&
                (decision.manifestEdit != null || holdsCatalogEdits(importer))) {
                return importer;
            }
        }
        Path needed = null;
        for (int i = importers.size() - 1; i >= 0; i--) {
            Path importer = importers.get(i);
            Regeneration r = captured(importer) == null ? null : regeneration(ctx, importer);
            if (r != null && r.needed) {
                // one that regenerated nothing from the lock in hand leaves it to another
                if (!r.inHand || r.result != null) {
                    return importer;
                }
                if (needed == null) {
                    needed = importer;
                }
            }
        }
        return needed;
    }

    // decide path's edit from the revisions of its manifest and package-manager file before this recipe; at a visit
    // that finds them otherwise, the new decision stands unless a file written already says otherwise
    private void decide(ExecutionContext ctx, Path path, @Nullable Path changed) {
        PackageJsonFacts facts = before(ctx, path);
        if (facts == null) {
            return;
        }
        ManagedFile file = managedOf(path);
        Object base = file == null ? null : base(ctx, file);
        Decision previous = decisions.get(path);
        if (previous != null && (previous.withdrawn ||
                                 previous.facts.equals(facts) && Objects.equals(previous.base, base))) {
            return;
        }
        Json.Document manifest = document(path, facts);
        if (manifest == null) {
            return;
        }
        Map<Path, Object> previousOutputs = previous == null ? emptyMap() : outputs(ctx, previous);
        Decision decision = new Decision(this, path, manifest, facts, base, requireNonNull(revision(path)));
        install(decision);
        try {
            requireNonNull(decider).decide(decision, ctx);
            if (decision.edits() && !manifest.getMarkers().findFirst(NodeResolutionResult.class).isPresent()) {
                decision.editNothing();
                version++;
                decision.decline(ctx, UNMARKED);
            }
            ManagedFile edited = decision.edits() ? managedOf(path) : null;
            String cleanupDeclined = edited == null ? null : cleanupDeclined(edited);
            if (cleanupDeclined != null) {
                decision.editNothing();
                version++;
                decision.warn(cleanupDeclined);
                decision.decline(ctx, cleanupDeclined);
            }
        } finally {
            decision.manifest = null;
        }
        rebuild();
        if (previous == null || changed == null) {
            return;
        }
        List<Path> otherwise = leftOtherwise(ctx);
        if (otherwise.isEmpty()) {
            return;
        }
        if (previousOutputs.equals(outputs(ctx, decision))) {
            for (Path lock : otherwise) {
                if (scan.lockToPackage.containsKey(lock) && warnedStale.add(lock)) {
                    staleUntilRegenerated(ctx, path, lock, "a recipe before this one changed " + changed +
                                                           " after this recipe wrote the lock from its earlier revision (" + lock + ")");
                }
            }
            return;
        }
        Decision withdrawn = new Decision(this, path, null, facts, base, decision.revision);
        withdrawn.withdrawn = true;
        install(withdrawn);
        rebuild();
        String why = "a recipe before this one changed " + changed + " after files visited earlier were " +
                     "written by this recipe's decision then" + (previous.description == null ? "" : ", " +
                     previous.description + "; it is now " + decision.description);
        if (!deferToNextCycle(ctx, path, why)) {
            leftUnmade(ctx, path, why);
        }
    }

    // report path's edit with the reason its lock rejected it, where one is known, and else, unless an earlier cycle
    // reported it, with why it was left
    private void leftUnmade(ExecutionContext ctx, Path path, String why) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        Deferral unmade = deferrals == null ? null : deferrals.unmade.get(owner(path));
        if (unmade != null) {
            failure(ctx, path, unmade.failure);
        } else if (deferrals == null || !deferrals.reported.contains(owner(path))) {
            cannotKnow(ctx, path, why);
        }
    }

    /**
     * Warn that {@code lock} no longer installs {@code path} as an earlier recipe left it, but report it only if no
     * recipe regenerates the lock before the run ends: a later one in the run, or the same in a later cycle, may.
     */
    private void staleUntilRegenerated(ExecutionContext ctx, Path path, Path lock, String why) {
        pending.add(why);
        Deferrals deferrals = deferrals(ctx);
        deferrals.stale.put(lock, new Stale(new Deferral(rows, new LockFileRegeneration.Failure(
                LockFileRegeneration.Kind.CANNOT_KNOW, LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null, why)),
                path, visiting == null ? null : visiting.getSourcePath(), why, cycle(ctx)));
        // put, as a cycle's context keeps only the messages put in it for the run
        ctx.putMessage(DEFERRED, deferrals);
    }

    private static void regenerated(ExecutionContext ctx, Path lock) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        Stale stale = deferrals == null ? null : deferrals.stale.get(lock);
        if (stale != null) {
            stale.regenerated = true;
        }
    }

    // a lock regenerated since it was warned stale withdraws the warning from the file it was left on
    private static SourceFile withoutStaleWarning(ExecutionContext ctx, SourceFile sf) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals == null) {
            return sf;
        }
        Set<String> withdrawn = new HashSet<>();
        for (Stale stale : deferrals.stale.values()) {
            if (stale.regenerated && sf.getSourcePath().equals(stale.warned)) {
                withdrawn.add(stale.why);
                stale.warned = null;
            }
        }
        if (withdrawn.isEmpty()) {
            return sf;
        }
        List<Marker> kept = new ArrayList<>();
        for (Marker marker : sf.getMarkers().getMarkers()) {
            if (!(marker instanceof Markup.Warn && withdrawn.contains(((Markup.Warn) marker).getMessage()))) {
                kept.add(marker);
            }
        }
        return sf.withMarkers(sf.getMarkers().withMarkers(kept));
    }

    /**
     * Leave {@code path} to the next cycle, whose scan reads it as the recipes before this one leave it, unless it was
     * deferred before in this run. The deferral is a new message, which counts as this recipe's change, so the cycle's
     * end asks {@link #deferredThisCycle()} whether to run another.
     */
    private boolean deferToNextCycle(ExecutionContext ctx, Path path, String why) {
        Deferrals deferrals = deferrals(ctx);
        if (!deferrals.ever.add(path)) {
            return false;
        }
        deferrals.cycle = cycle(ctx);
        deferrals.pending.put(owner(path), new Deferral(rows, new LockFileRegeneration.Failure(
                LockFileRegeneration.Kind.CANNOT_KNOW, LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null, why)));
        // warned as before in case no cycle follows; the next cycle removes the warning, and those the overturned
        // decision left on the files of path's project visited earlier
        pending.add(why);
        if (visiting != null) {
            deferrals.warned.computeIfAbsent(visiting.getSourcePath(), k -> new HashSet<>()).add(why);
        }
        Set<Path> project = new LinkedHashSet<>();
        project.add(path);
        Path lock = NodeDependencyScan.lockFor(scan, path);
        if (lock != null) {
            project.add(lock);
        }
        ManagedFile file = managedOf(path);
        if (file != null) {
            project.add(file.path);
        }
        for (Path visited : project) {
            for (String warning : warnedThisCycle.getOrDefault(visited, Collections.emptyList())) {
                deferrals.warned.computeIfAbsent(visited, k -> new HashSet<>()).add(warning);
            }
        }
        ctx.putMessage(DEFERRED, deferrals);
        return true;
    }

    // a later cycle decides a deferred manifest again, so the warning its deferral left is withdrawn
    private static SourceFile withoutDeferralWarning(ExecutionContext ctx, SourceFile sf) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        Set<String> overturned = deferrals == null || deferrals.cycle >= cycle(ctx) ? null :
                deferrals.warned.remove(sf.getSourcePath());
        if (overturned == null) {
            return sf;
        }
        List<Marker> kept = new ArrayList<>();
        for (Marker marker : sf.getMarkers().getMarkers()) {
            if (!(marker instanceof Markup.Warn && overturned.contains(((Markup.Warn) marker).getMessage()))) {
                kept.add(marker);
            }
        }
        return sf.withMarkers(sf.getMarkers().withMarkers(kept));
    }

    /**
     * Whether a dependency recipe left a manifest to the next cycle in the cycle now running.
     */
    public static boolean deferredThisCycle() {
        ExecutionContext ctx = RecipeScheduler.currentContext();
        Deferrals deferrals = ctx == null ? null : ctx.getMessage(DEFERRED);
        return deferrals != null && !deferrals.pending.isEmpty() && deferrals.cycle == cycle(ctx);
    }

    /**
     * Whether this cycle warned a lock stale that no recipe has regenerated since.
     */
    public static boolean staleThisCycle() {
        ExecutionContext ctx = RecipeScheduler.currentContext();
        Deferrals deferrals = ctx == null ? null : ctx.getMessage(DEFERRED);
        if (deferrals == null) {
            return false;
        }
        for (Stale stale : deferrals.stale.values()) {
            if (!stale.regenerated && stale.cycle == cycle(ctx)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Report the manifests left to a next cycle that the run ended before.
     */
    public static void reportUnresolvedDeferrals(ExecutionContext ctx) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals == null) {
            return;
        }
        ctx.pollMessage(TRIED);
        // an edit's rejection says more than that it waited, and one with a row has been reported
        Map<Owner, Deferral> left = new LinkedHashMap<>(deferrals.pending);
        left.putAll(deferrals.unmade);
        left.keySet().removeAll(deferrals.reported);
        for (Map.Entry<Owner, Deferral> pending : left.entrySet()) {
            pending.getValue().rows.failureAtEndOfRun(ctx, pending.getKey().getPath(), pending.getValue().failure);
        }
        deferrals.unmade.clear();
        deferrals.pending.clear();
        for (Stale stale : deferrals.stale.values()) {
            if (!stale.regenerated) {
                stale.deferral.rows.failureAtEndOfRun(ctx, stale.path, stale.deferral.failure);
            }
        }
        deferrals.stale.clear();
    }

    private static final String DEFERRED = "org.openrewrite.javascript.dependencyEditsDeferred";
    private static final String VERDICTS = "org.openrewrite.javascript.lockVerdicts";
    private static final String BESIDE_READS = "org.openrewrite.javascript.besideReads";
    private static final String INSTALLED_WITHOUT_REJECTED = "org.openrewrite.javascript.locksInstalledWithoutRejected";
    private static final String TRIED = "org.openrewrite.javascript.lockTriedByEarlierRecipe";

    // a visit outside a recipe run, as a test harness makes, is in the first cycle
    private static int cycle(ExecutionContext ctx) {
        return ctx.getMessage(ExecutionContext.CURRENT_CYCLE) == null ? 1 : ctx.getCycle();
    }

    // a run that reuses an execution context starts without the deferrals and verdicts of the runs before it
    private static void forgetEarlierRuns(ExecutionContext ctx) {
        Object cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        if (cycle == null) {
            return;
        }
        for (String key : Arrays.asList(DEFERRED, VERDICTS, BESIDE_READS, INSTALLED_WITHOUT_REJECTED)) {
            RunState state = ctx.getMessage(key);
            if (state != null && state.lastCycle != cycle && cycle(ctx) <= state.lastNumber) {
                ctx.pollMessage(key);
            } else if (state != null) {
                state.at(ctx);
            }
        }
    }

    // what a run keeps in the execution context from one cycle to the next, with the cycle that last read it
    private abstract static class RunState {
        @Nullable Object lastCycle;
        int lastNumber;

        RunState(ExecutionContext ctx) {
            at(ctx);
        }

        final void at(ExecutionContext ctx) {
            lastCycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
            lastNumber = cycle(ctx);
        }
    }

    private static final class BesideReads extends RunState {
        final Map<BesideKey, BesideRead> byFile = new HashMap<>();

        BesideReads(ExecutionContext ctx) {
            super(ctx);
        }
    }

    // the locks regenerated without the edits they rejected
    private static final class InstalledWithoutRejected extends RunState {
        final Set<Owner> locks = new HashSet<>();

        InstalledWithoutRejected(ExecutionContext ctx) {
            super(ctx);
        }
    }

    @Value
    private static class BesideKey {
        Path path;
        String digest;
    }

    @Value
    private static class BesideRead {
        Object read;
        int cycle;
    }

    // by recipe, importer and what its regeneration read, the verdicts a lock's visit made on edits the next cycle
    // writes
    private static final class Verdicts extends RunState {
        final Map<VerdictKey, Verdict> byInputs = new HashMap<>();

        Verdicts(ExecutionContext ctx) {
            super(ctx);
        }
    }

    @Value
    private static class VerdictKey {
        Object recipe;
        Path importer;
        String inputs;
    }

    @Value
    private static class Verdict {
        LockFileRegeneration.@Nullable Result result;
        PackageJsonHelper.@Nullable Resolved resolved;
        @Nullable LockDelta delta;
        @Nullable String lockDigest;
        @Nullable Pruning pruning;
        String strictInputs;
        int cycle;
    }

    // what the recipes before change of a lock held back, which the next one tries its own edits from in the same visit
    @Value
    private static class Tried {
        Path lock;
        String from;
        List<LockDelta> deltas;

        static Tried after(@Nullable Tried earlier, Path lock, String from, @Nullable LockDelta delta) {
            List<LockDelta> deltas = new ArrayList<>(earlier == null ? Collections.emptyList() : earlier.deltas);
            if (delta != null) {
                deltas.add(delta);
            }
            return new Tried(lock, from, deltas);
        }

        String applyTo(String text) {
            String after = text;
            for (LockDelta delta : deltas) {
                after = delta.applyTo(after);
            }
            return after;
        }
    }

    // a file as one recipe edits it, told by the table of the recipe's rows, which outlives a cycle
    @Value
    private static class Owner {
        Object recipe;
        Path path;
    }

    private static final String KEEP_MARKERS_OF_STALE_LOCKS = "org.openrewrite.javascript.keepMarkersOfStaleLocks";

    private static final class Deferrals extends RunState {
        int cycle;
        final Set<Path> ever = new HashSet<>();
        // the manifests left to wait for their lock's verdict, each with the inputs it waited on
        final Map<Owner, Set<String>> awaited = new HashMap<>();
        // the rows written, once each in a run
        final Set<List<Object>> rows = new HashSet<>();
        final Map<Path, Set<String>> warned = new HashMap<>();
        final Map<Owner, Deferral> pending = new LinkedHashMap<>();
        // the edits undone and not reported yet
        final Map<Owner, Deferral> unmade = new LinkedHashMap<>();
        // the manifests with a row for the edit they are left without
        final Set<Owner> reported = new HashSet<>();

        // by lock, those warned stale
        final Map<Path, Stale> stale = new LinkedHashMap<>();

        Deferrals(ExecutionContext ctx) {
            super(ctx);
        }
    }

    private static final class Stale {
        final Deferral deferral;
        final Path path;
        @Nullable Path warned;
        final String why;
        final int cycle;
        boolean regenerated;

        Stale(Deferral deferral, Path path, @Nullable Path warned, String why, int cycle) {
            this.deferral = deferral;
            this.path = path;
            this.warned = warned;
            this.why = why;
            this.cycle = cycle;
        }
    }

    private static final class Deferral {
        final Rows rows;
        final LockFileRegeneration.Failure failure;

        Deferral(Rows rows, LockFileRegeneration.Failure failure) {
            this.rows = rows;
            this.failure = failure;
        }
    }

    private void install(Decision decision) {
        version++;
        decisions.put(decision.path, decision);
        rejectedEdits.remove(decision.path);
        rebuild();
    }

    private void cannotKnow(ExecutionContext ctx, Path path, String why) {
        pending.add(why);
        failure(ctx, path, new LockFileRegeneration.Failure(LockFileRegeneration.Kind.CANNOT_KNOW,
                LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null, why));
    }

    // the decision's own manifest and its package-manager file, as this cycle's decisions leave them now
    private Map<Path, Object> outputs(ExecutionContext ctx, Decision decision) {
        Map<Path, Object> out = new LinkedHashMap<>();
        PackageJsonFacts manifest = before(ctx, decision.path);
        if (manifest != null) {
            out.put(decision.path, editedManifest(decision.path, manifest));
        }
        ManagedFile file = managedOf(decision.path);
        if (file != null) {
            NodeCatalogs output = output(file, current(ctx, file));
            out.put(file.path, output == null ? file.text(base(ctx, file)) : output.print());
        }
        return out;
    }

    // the files visited so far that this cycle's decisions would now leave otherwise than they were left
    private List<Path> leftOtherwise(ExecutionContext ctx) {
        List<Path> otherwise = new ArrayList<>();
        for (Map.Entry<Path, String> file : new ArrayList<>(left.entrySet())) {
            Object expected = leftAs(ctx, file.getKey());
            if (expected != null && !digest(expected).equals(file.getValue())) {
                otherwise.add(file.getKey());
            }
        }
        return otherwise;
    }

    private static String digest(Object file) {
        return file instanceof PackageJsonFacts ? ((PackageJsonFacts) file).digest() :
                file instanceof ConfigFileFacts ? ((ConfigFileFacts) file).getDigest() :
                        NodeDependencyScan.digest((String) file);
    }

    private @Nullable Object leftAs(ExecutionContext ctx, Path path) {
        NodeDependencyScan.Manifest manifest = visitedManifests.get(path);
        if (manifest != null && captured(path) != null) {
            return waiting.contains(path) ? manifest.getFacts() : editedManifest(path, manifest.getFacts());
        }
        if (visitedLocks.containsKey(path)) {
            return lockLeft(ctx, path);
        }
        ConfigFileFacts at = visited.get(path);
        if (at == null) {
            return null;
        }
        ManagedFile file = managed.get(path);
        if (waitingFiles.contains(path)) {
            return at;
        }
        if (file != null && captured(path) == null) {
            return edit(ctx, path, at);
        }
        return null;
    }

    private void rebuild() {
        for (ManagedFile file : managed.values()) {
            if (file != null) {
                file.reset();
            }
        }
        for (Decision decision : decisions.values()) {
            ManagedFile file = decision.fileEdits.isEmpty() ? null : managedOf(decision.path);
            if (file != null) {
                file.ops.addAll(decision.fileEdits);
            }
        }
    }

    // A lock and the manifest/catalog edits it installs are one change. Validate them before creating or writing
    // files, and cancel every decision sharing a failed lock or an edited settings file that it reads.
    private void rejectFailedEdits(ExecutionContext ctx) {
        boolean cancelled;
        do {
            cancelled = false;
            for (Path lock : new TreeMap<>(scan.lockToPackage).keySet()) {
                // a lock tried ahead of the next cycle rejects nothing in this one, which leaves its edits alone
                if (awaiting.contains(lock)) {
                    continue;
                }
                Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
                Regeneration regeneration = importer == null ? null : regeneration(ctx, importer);
                // A successful root install does not validate an edit made from a nested importer. Yarn may
                // reject that directory even though it resolves to the same lock (an unregistered workspace).
                for (Path candidate : NodeDependencyScan.lockImporters(scan, lock)) {
                    Decision decision = decisions.get(candidate);
                    if (captured(candidate) == null || decision == null || decision.withdrawn || !decision.edits()) {
                        continue;
                    }
                    Regeneration candidateResult = regeneration(ctx, candidate);
                    if (candidateResult.result != null && !candidateResult.result.isSuccess()) {
                        regeneration = candidateResult;
                        importer = candidate;
                        break;
                    }
                }
                LockFileRegeneration.Result result = regeneration == null ? null : regeneration.result;
                if (result == null) {
                    continue;
                }
                if (result.isSuccess()) {
                    if (rejectedLocks.remove(lock) != null) {
                        installsWithoutRejected(ctx, lock);
                    }
                    continue;
                }
                LockFileRegeneration.Failure failure = requireNonNull(result.getFailure());
                rejectedLocks.put(lock, failure);
                if (regeneration.inHand) {
                    keepRejection(ctx, requireNonNull(importer), regeneration);
                }
                for (Path manifest : cancel(lock)) {
                    requireNonNull(decisions.get(manifest)).warn(failedRegenerationWarning + ": " + failure.getDetail());
                    rejectedEdits.put(manifest, failure);
                    unmade(ctx, manifest, failure);
                    cancelled = true;
                }
                if (cancelled) {
                    version++;
                    rebuild();
                    break;
                }
            }
        } while (cancelled);
    }

    // undo the edits lock installs or reads; the manifests that lose one
    private List<Path> cancel(Path lock) {
        List<Path> cancelled = new ArrayList<>();
        for (Decision decision : decisions.values()) {
            if (!decision.edits()) {
                continue;
            }
            ManagedFile file = decision.fileEdits.isEmpty() ? null : managedOf(decision.path);
            if (lock.equals(NodeDependencyScan.lockFor(scan, decision.path)) ||
                file != null && readsFile(lock, NodeDependencyScan.lockImporters(scan, lock).get(0), file.path)) {
                decision.editNothing();
                cancelled.add(decision.path);
            }
        }
        return cancelled;
    }

    // a rejection made from the lock in hand, which the next cycle knows before that lock's visit, so that a project
    // reading the rejected manifest waits on what it will then read
    private void keepRejection(ExecutionContext ctx, Path importer, Regeneration regeneration) {
        Verdicts verdicts = ctx.computeMessageIfAbsent(VERDICTS, k -> new Verdicts(ctx));
        verdicts.byInputs.put(new VerdictKey(rows.table(), importer, regeneration.inputs), new Verdict(
                withoutLock(regeneration.result), null, null, null, null, regeneration.strictInputs, cycle(ctx)));
        ctx.putMessage(VERDICTS, verdicts);
    }

    // importer's regeneration from the revisions before this recipe and this cycle's edits, again when they change
    private Regeneration regeneration(ExecutionContext ctx, Path importer) {
        Path lock = NodeDependencyScan.lockFor(scan, importer);
        boolean lockInHand = lock != null && lock.equals(inHandPath);
        Regeneration last = regenerations.get(importer);
        long revision = PackageJsonHelper.revisionBefore(ctx, this) + version + found;
        // every visit asks for every importer's, most of them with nothing changed since the last
        if (last != null && last.revision == revision && (!last.needed || last.inHand || !lockInHand)) {
            return last;
        }
        if (lock == null) {
            return regenerated(importer, new Regeneration("", "", revision, false, false, false));
        }
        PackageJsonFacts pkg = requireNonNull(before(ctx, importer));
        PackageJsonFacts edited = editedManifest(importer, pkg);
        ManagedFile managedFile = managedOf(importer);
        ConfigFileFacts catalogs = managedFile == null || managedFile.bun ? null : editedCatalogs(ctx, managedFile);
        NodeDependencyScan.Reads reads = NodeDependencyScan.reads(scan, importer, lock);
        ReadState read = readState(ctx, reads, revision);
        PackageManager pm = NodeDependencyScan.packageManager(scan, importer);
        LockFileRegeneration installs = LockFileRegeneration.forPackageManager(pm);
        String digest = lockDigest(ctx, lock);
        boolean untried = digest == null;
        // what every importer of the lock reads alike; no other lock, which a regeneration is given only in hand
        StringBuilder key = new StringBuilder().append(digest);
        Map<Path, Object> besideReads = besideReads(ctx, lock, installs, key);
        key.append('\1').append(catalogs == null ? "" : catalogs.getDigest()).append('\0').append(pm).append('\0')
                .append(NodeDependencyScan.runsAtLockRoot(scan, importer)).append('\0')
                .append(requireNonNull(revision(importer)).host());
        String own = "\1" + pkg.digest() + '\0' + edited.digest();
        String strictInputs = NodeDependencyScan.digest(read.strict + '\1' + key + own);
        String inputs = NodeDependencyScan.digest(read.loose + '\1' + key + own);
        // the inputs leave out the manifests of other locks, whose edits may have been undone since
        boolean edits = edited != pkg || catalogs != null || read.edits(importer) || refreshes(importer, pkg);
        if (last != null && last.inputs.equals(inputs) && last.untried == untried && last.edits == edits &&
            (!last.needed || last.inHand || !lockInHand)) {
            last.revision = revision;
            return last;
        }
        Verdict verdict = untried ? null : verdict(ctx, importer, inputs);
        // a lock an earlier cycle regenerated from the same files is still to be written, whatever is edited now
        if (!edits && (verdict == null || verdict.delta == null)) {
            return regenerated(importer, new Regeneration(inputs, strictInputs, revision, false, false, untried));
        }
        Path beside = lockInHand ? unreadBeside(lock, installs, besideReads.keySet()) : null;
        Regeneration r = new Regeneration(inputs, strictInputs, revision, true, untried || !lockInHand &&
                                                                                 verdict == null, untried);
        r.edits = edits;
        if (r.unknown) {
            return regenerated(importer, r);
        }
        if (verdict != null && (!lockInHand || strictInputs.equals(verdict.strictInputs) &&
                                               (verdict.delta != null || verdict.result != null &&
                                                                         !verdict.result.isSuccess()))) {
            // the same files as the verdict was made from: what it changed of the lock is what a regeneration would
            take(r, verdict, lockInHand);
        } else if (beside != null && (!visitedLocks.containsKey(beside) || lockDigest(ctx, beside) == null)) {
            // its visit, later this cycle, keeps what the package manager reads of it for the next
            r.unknown = true;
        } else if (beside != null) {
            r.result = LockFileRegeneration.Result.failure(new LockFileRegeneration.Failure(
                    LockFileRegeneration.Kind.CANNOT_KNOW, LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null,
                    "the package manager reads " + beside + " beside " + lock + ", which is not in hand at its visit"));
        } else {
            regenerate(ctx, r, importer, pkg, besideReads, read.strict + '\1' + key);
            if (r.result != null && !r.result.isSuccess() && writing.contains(lock) && verdict != null &&
                verdict.delta != null) {
                // a manifest is already written by the verdict, whose lock keeps the two in step where, as when a
                // registry stops answering between the cycles, no other can be made
                take(r, verdict, true);
            }
        }
        r.inHand = lockInHand && !r.unknown;
        if (r.result != null) {
            keepWrittenBeside(ctx, lock, r.result);
        }
        return regenerated(importer, r);
    }

    private void take(Regeneration r, Verdict verdict, boolean lockInHand) {
        r.result = !lockInHand || verdict.delta == null ? verdict.result :
                withLock(requireNonNull(verdict.result), applied.computeIfAbsent(verdict.delta,
                        d -> d.applyTo(requireNonNull(inHand))));
        r.delta = verdict.delta;
        r.resolved = verdict.resolved;
        r.lockDigest = verdict.lockDigest;
        r.pruning = verdict.pruning;
    }

    // whether the decision regenerates the lock of a manifest it leaves as it is, whose marker records another
    private boolean refreshes(Path importer, PackageJsonFacts pkg) {
        Decision decision = decisions.get(importer);
        if (decision == null || decision.withdrawn || decision.manifestEdit == null) {
            return false;
        }
        Json.Document before = document(importer, pkg);
        return before != null && editOf(importer).apply(before) != before;
    }

    private Regeneration regenerated(Path importer, Regeneration r) {
        regenerations.put(importer, r);
        regenerated++;
        return r;
    }

    // r's result from the lock in hand
    private void regenerate(ExecutionContext ctx, Regeneration r, Path importer, PackageJsonFacts pkg,
                            Map<Path, Object> besideReads, String key) {
        Json.Document before = document(importer, pkg);
        if (before == null) {
            return;
        }
        SourceFile after = PackageJsonHelper.refreshMarker(editOf(importer).apply(before));
        NodeDependencyScan.ProjectFiles files = NodeDependencyScan.projectFiles(scan, p -> beforeText(ctx, p),
                importer);
        for (Map.Entry<Path, Object> beside : besideReads.entrySet()) {
            files = files.withRead(beside.getKey(), beside.getValue());
        }
        Map<Path, String> changed = PackageJsonHelper.changedFiles(editedFiles(ctx, importer, files), files);
        r.result = install(ctx, after, files, changed, NodeDependencyScan.digest(key));
        Regeneration same = sharing(r.result);
        if (same != null) {
            r.resolved = same.resolved;
            r.lockDigest = same.lockDigest;
            r.pruning = same.pruning;
            return;
        }
        r.resolved = PackageJsonHelper.resolved(after, r.result, files.getPackageManager());
        if (r.result == null || r.result.getLockFileContent() == null) {
            return;
        }
        r.lockDigest = NodeDependencyScan.digest(r.result.getLockFileContent());
        ManagedFile file = managedOf(importer);
        String from = file == null || file.bun ? null : changed.getOrDefault(file.path,
                files.getPackageManagerFiles().get(file.path));
        for (Map.Entry<String, String> written : r.result.getFiles().entrySet()) {
            if (from != null && requireNonNull(inHandPath).resolveSibling(written.getKey()).normalize()
                    .equals(file.path)) {
                r.pruning = new Pruning(file.path, NodeDependencyScan.digest(from),
                        changedSettings(file.rules.workspaceSettings(from),
                                file.rules.workspaceSettings(written.getValue())));
            }
        }
    }

    // the settings after leaves otherwise than before, null for one it removes
    private static Map<String, @Nullable Object> changedSettings(@Nullable Map<String, @Nullable Object> before,
                                                                 @Nullable Map<String, @Nullable Object> after) {
        Map<String, @Nullable Object> changed = new LinkedHashMap<>();
        for (Map.Entry<String, @Nullable Object> setting : before == null ?
                Collections.<String, Object>emptyMap().entrySet() : before.entrySet()) {
            Object left = after == null ? null : after.get(setting.getKey());
            if (!Objects.equals(setting.getValue(), left)) {
                changed.put(setting.getKey(), left);
            }
        }
        return changed;
    }

    // the digests of what the regenerations of one lock read, each file with this cycle's edit, so an edit that lands
    // between cycles leaves them as they were
    private static final class ReadState {
        final long revision;
        final String strict;
        // without the manifests other locks decide, perhaps in a later cycle than this lock's verdict
        final String loose;
        final List<Path> edited;

        ReadState(long revision, String strict, String loose, List<Path> edited) {
            this.revision = revision;
            this.strict = strict;
            this.loose = loose;
            this.edited = edited;
        }

        // whether a manifest other than importer is edited
        boolean edits(Path importer) {
            return edited.size() > 1 || edited.size() == 1 && !edited.get(0).equals(importer);
        }
    }

    private ReadState readState(ExecutionContext ctx, NodeDependencyScan.Reads reads, long revision) {
        ReadState known = readStates.get(reads);
        if (known != null && known.revision == revision) {
            return known;
        }
        ReadState around = readStates.get(reads.around);
        if (around == null || around.revision != revision) {
            List<Path> edited = new ArrayList<>();
            String digest = manifests(ctx, reads.around, edited);
            around = new ReadState(revision, digest, digest, edited);
            readStates.put(reads.around, around);
        }
        List<Path> edited = new ArrayList<>(around.edited);
        StringBuilder in = new StringBuilder(manifests(ctx, reads.own, edited)).append(reads.paths);
        for (Path file : reads.packageManagerFiles) {
            ConfigFileFacts facts = beforeFile(ctx, file);
            in.append('\0').append(file).append('\0').append(facts == null ? null : facts.getDigest());
        }
        String loose = NodeDependencyScan.digest(in.toString());
        ReadState state = new ReadState(revision, loose + around.strict, loose, edited);
        readStates.put(reads, state);
        return state;
    }

    private String manifests(ExecutionContext ctx, Path[] manifests, List<Path> edited) {
        StringBuilder in = new StringBuilder();
        for (Path manifest : manifests) {
            PackageJsonFacts before = before(ctx, manifest);
            PackageJsonFacts after = before == null ? null : editedManifest(manifest, before);
            if (after != before) {
                edited.add(manifest);
            }
            in.append(manifest).append('\0').append(after == null ? null : after.digest()).append('\0');
        }
        return NodeDependencyScan.digest(in.toString());
    }

    // the file with this cycle's catalog edits; null when they leave it as it is
    private @Nullable ConfigFileFacts editedCatalogs(ExecutionContext ctx, ManagedFile file) {
        ConfigFileFacts base = (ConfigFileFacts) base(ctx, file);
        if (file.ops.isEmpty() && !anyEdits(file)) {
            return null;
        }
        if (file.catalogsAt != version || !base.equals(file.catalogsFrom)) {
            NodeCatalogs output = output(file, file.current());
            ConfigFileFacts edited = output == null ? base : ConfigFileFacts.of(file.path, output.print());
            file.catalogs = edited.equals(base) ? null : edited;
            file.catalogsFrom = base;
            file.catalogsAt = version;
        }
        return file.catalogs;
    }

    private boolean anyEdits(ManagedFile file) {
        for (Decision decision : decisions.values()) {
            if (decision.edits() && managedOf(decision.path) == file) {
                return true;
            }
        }
        return false;
    }

    // the regeneration another importer of the lock in hand took the same result from
    private @Nullable Regeneration sharing(LockFileRegeneration.@Nullable Result result) {
        for (Regeneration other : result == null ? Collections.<Regeneration>emptySet() : regenerations.values()) {
            if (other.result == result) {
                return other;
            }
        }
        return null;
    }

    private static LockFileRegeneration.Result withLock(LockFileRegeneration.Result result, String lock) {
        return new LockFileRegeneration.Result(lock, null, result.getFiles(), result.getPrinted());
    }

    // what the regeneration of lock writes beside it is what a later recipe's reads there
    private static void keepWrittenBeside(ExecutionContext ctx, @Nullable Path lock, LockFileRegeneration.Result result) {
        for (String file : lock == null ? Collections.<String>emptySet() : result.getPrinted().keySet()) {
            for (LockFileRegeneration regeneration : LockFileRegeneration.ALL) {
                if (regeneration.getLockFile().equals(String.valueOf(lock.getFileName())) &&
                    regeneration.writesBesideLock(file)) {
                    keepRead(ctx, lock.resolveSibling(file), regeneration, requireNonNull(result.file(file)));
                }
            }
        }
    }

    // the lock in hand regenerated for an importer; another importer whose package manager reads the same files and
    // host takes the first's result when, run where it runs from the first's lock, it writes that lock unchanged
    private LockFileRegeneration.@Nullable Result install(ExecutionContext ctx, SourceFile edited,
                                                         NodeDependencyScan.ProjectFiles files,
                                                         Map<Path, String> changed, String key) {
        LockFileRegeneration.Result first = installs.get(key);
        LockFileRegeneration.Result result = null;
        if (first != null && first.isSuccess()) {
            String firstLock = requireNonNull(first.getLockFileContent());
            LockFileRegeneration.Result again = PackageJsonHelper.regenerateLockContent(edited, firstLock, files,
                    changed, ctx, reconcileNpmPeerDependencies);
            result = again != null && again.isSuccess() && firstLock.equals(again.getLockFileContent()) ? first : null;
        }
        if (result == null) {
            result = PackageJsonHelper.regenerateLockContent(edited, requireNonNull(inHand), files, changed, ctx,
                    reconcileNpmPeerDependencies);
        }
        installs.putIfAbsent(key, result);
        return result;
    }

    // a lock beside the regenerated one that its package manager reads and rewrites (npm's yarn.lock), which is not in
    // hand while the regenerated one is
    private @Nullable Path unreadBeside(Path lock, @Nullable LockFileRegeneration regeneration, Set<Path> read) {
        for (LockFileRegeneration other : regeneration == null ? Collections.<LockFileRegeneration>emptyList() :
                LockFileRegeneration.ALL) {
            Path beside = lock.resolveSibling(other.getLockFile());
            if (!beside.equals(lock) && scan.locks.containsKey(beside) &&
                regeneration.writesBesideLock(other.getLockFile()) && !read.contains(beside)) {
                return beside;
            }
        }
        return null;
    }

    // the digest of a lock as this recipe is given it: in hand at its visit, else as scanned, with the edits of the
    // earlier recipes that are still to be written; null while one of those is not tried yet
    private @Nullable String lockDigest(ExecutionContext ctx, Path lock) {
        String at = visitedLocks.get(lock);
        NodeDependencyScan.LockFacts scanned = scan.locks.get(lock);
        return PackageJsonHelper.lockBefore(ctx, this, lock, at != null ? at : scanned == null ? "" :
                scanned.getDigest(), at != null);
    }

    // the verdict an earlier cycle's visit of the lock made on importer's edit, from the same inputs
    private @Nullable Verdict verdict(ExecutionContext ctx, Path importer, String inputs) {
        Verdicts verdicts = ctx.getMessage(VERDICTS);
        Verdict verdict = verdicts == null ? null : verdicts.byInputs.get(new VerdictKey(rows.table(), importer, inputs));
        return verdict != null && verdict.cycle < cycle(ctx) ? verdict : null;
    }

    // the edit this cycle's decision makes of a manifest, with the catalog edits of Bun's root manifest
    private Function<Json.Document, Json.Document> editOf(Path packageJson) {
        Decision decision = decisions.get(packageJson);
        Function<Json.Document, Json.Document> manifestEdit = decision == null || decision.withdrawn ||
                                                             decision.manifestEdit == null ? Function.identity() :
                decision.manifestEdit;
        return doc -> withCatalogEdits(manifestEdit.apply(doc));
    }

    // what this cycle's decisions change of the files a regeneration for packageJson reads besides it
    private Map<Path, String> editedFiles(ExecutionContext ctx, Path packageJson,
                                          NodeDependencyScan.ProjectFiles files) {
        Map<Path, String> edited = new LinkedHashMap<>();
        Set<Path> manifests = new LinkedHashSet<>(files.getManifests().keySet());
        manifests.addAll(files.getPackageManagerFiles().keySet());
        for (Path manifest : manifests) {
            PackageJsonFacts before = manifest.equals(packageJson) || captured(manifest) == null ? null :
                    before(ctx, manifest);
            PackageJsonFacts facts = before == null ? null : editedManifest(manifest, before);
            if (facts != null && !facts.equals(before)) {
                edited.put(manifest, facts.toJson());
            }
        }
        ManagedFile file = managedOf(packageJson);
        ConfigFileFacts catalogs = file == null || file.bun ? null : editedCatalogs(ctx, file);
        if (catalogs != null) {
            edited.put(file.path, requireNonNull(catalogs.print()));
        }
        return edited;
    }

    // the text before this recipe of a file the recipes edit, for what a regeneration reads; null for the scanned one
    private @Nullable String beforeText(ExecutionContext ctx, Path path) {
        if (captured(path) != null) {
            return requireNonNull(before(ctx, path)).toJson();
        }
        if (path.equals(inHandPath)) {
            return inHand;
        }
        ConfigFileFacts before = beforeFile(ctx, path);
        return before == null ? null : before.print();
    }

    // a package-manager file before this recipe; null when the scan kept none there
    private @Nullable ConfigFileFacts beforeFile(ExecutionContext ctx, Path path) {
        ManagedFile file = managed.get(path);
        if (file != null && !file.bun) {
            return (ConfigFileFacts) base(ctx, file);
        }
        ConfigFileFacts at = visited.get(path);
        ConfigFileFacts scanned = scan.packageManagerFiles.get(path);
        return at != null ? at : scanned == null ? null : PackageJsonHelper.editedBefore(ctx, this, path, scanned);
    }

    // a manifest's facts as this recipe last visited it, else as the recipes before this one leave them
    private @Nullable PackageJsonFacts before(ExecutionContext ctx, Path packageJson) {
        NodeDependencyScan.Manifest at = visitedManifests.get(packageJson);
        if (at != null) {
            return PackageJsonHelper.waitingBefore(ctx, this, packageJson, at.getFacts());
        }
        NodeDependencyScan.Manifest captured = captured(packageJson);
        return captured == null ? null : editedBeforeFacts(ctx, captured);
    }

    // a revision of a manifest, its facts: the document being visited, else, as where an earlier recipe's edit of it
    // waits, the facts parsed again with what was kept of that revision's markers
    private Json.@Nullable Document document(Path packageJson, PackageJsonFacts facts) {
        if (visiting != null && packageJson.equals(visiting.getSourcePath())) {
            NodeDependencyScan.Manifest at = visitedManifests.get(packageJson);
            if (!(visiting instanceof Json.Document) || at == null || at.getFacts().equals(facts)) {
                return visiting instanceof Json.Document ? (Json.Document) visiting : null;
            }
        }
        NodeDependencyScan.Manifest revision = revision(packageJson);
        return revision == null ? null : revision.document(facts);
    }

    // the manifest whose markers a decision reads: as this recipe last visited it, else as scanned
    private NodeDependencyScan.@Nullable Manifest revision(Path packageJson) {
        NodeDependencyScan.Manifest at = visitedManifests.get(packageJson);
        return at != null ? at : captured(packageJson);
    }

    // a package-manager file's text before this recipe's edits: as visited, else as the recipes before this one leave
    // it
    private Object base(ExecutionContext ctx, ManagedFile file) {
        if (file.bun) {
            file.rebase(requireNonNull(before(ctx, file.path)));
        } else {
            ConfigFileFacts at = visited.get(file.path);
            file.rebase(at != null ? PackageJsonHelper.waitingBefore(ctx, this, file.path, at) :
                    PackageJsonHelper.editedBefore(ctx, this, file.path, (ConfigFileFacts) file.scanned));
        }
        return file.base;
    }

    private NodeCatalogs current(ExecutionContext ctx, ManagedFile file) {
        base(ctx, file);
        return file.current();
    }

    // a package-manager file as visited with this cycle's edits, and pnpm's cleanup
    private SourceFile managedOut(ManagedFile file, SourceFile at) {
        NodeCatalogs output = output(file, file.replay(file.read(at)));
        if (output == null) {
            return at;
        }
        return at.getClass() == output.getDocument().getClass() ? output.getDocument() :
                PackageJsonHelper.reparseLock(at, output.print());
    }

    // a manifest's facts with this cycle's edits, the same for the same revision until a decision changes: every
    // regeneration asks for each manifest of its project
    private PackageJsonFacts editedManifest(Path path, PackageJsonFacts facts) {
        if (editedManifestsAt != version) {
            editedManifests.clear();
            editedManifestsAt = version;
        }
        Map<PackageJsonFacts, @Nullable PackageJsonFacts> revisions = editedManifests.computeIfAbsent(path, k -> new HashMap<>());
        PackageJsonFacts known = revisions.get(facts);
        if (known != null || revisions.containsKey(facts)) {
            return known == null ? facts : known;
        }
        Decision decision = decisions.get(path);
        Function<Json.Document, Json.Document> manifestEdit = decision == null || decision.withdrawn ? null :
                decision.manifestEdit;
        ManagedFile file = managed.get(path);
        PackageJsonFacts edited = facts;
        if (manifestEdit != null || file != null && file.bun && !file.ops.isEmpty()) {
            NodeDependencyScan.Manifest revision = revision(path);
            Json.Document doc = revision == null ? null : revision.parse(facts);
            if (doc != null) {
                Json.Document out = withCatalogEdits(manifestEdit == null ? doc : manifestEdit.apply(doc));
                edited = out == doc ? facts : facts.with(out);
            }
        }
        // null for one the edits leave, which is then returned as it was given
        revisions.put(facts, edited == facts ? null : edited);
        return edited;
    }

    private void failure(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
        if (!failed.add(packageJson)) {
            return;
        }
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals != null) {
            deferrals.unmade.remove(owner(packageJson));
            deferrals.reported.add(owner(packageJson));
        }
        if (!firstReport(ctx, owner(packageJson), failure.getDetail())) {
            return;
        }
        if (deferrals != null && cycle(ctx) > 1) {
            rows.failureAtEndOfRun(ctx, packageJson, failure);
        } else {
            rows.failure(ctx, packageJson, failure);
        }
    }

    // an edit undone, reported at the end of the run if no visit of its manifest reports it before
    private void unmade(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals != null && !failed.contains(packageJson)) {
            deferrals.unmade.put(owner(packageJson), new Deferral(rows, failure));
        }
    }

    // pnpm's cleanupUnusedCatalogs, which any install it runs applies, when this cycle edits the workspace; each
    // project as this recipe's decision leaves it
    private @Nullable NodeCatalogs output(ManagedFile file, NodeCatalogs edited) {
        if (!(edited instanceof NodeCatalogs.Pnpm) || !((NodeCatalogs.Pnpm) edited).cleansUp()) {
            return edited;
        }
        boolean touched = false;
        for (Map.Entry<Path, Decision> decision : decisions.entrySet()) {
            touched |= managedOf(decision.getKey()) == file && decision.getValue().edits();
        }
        if (!touched) {
            return edited;
        }
        try {
            return ((NodeCatalogs.Pnpm) edited).withoutUnused(projects(file, new HashMap<>()));
        } catch (CannotKnow | IllegalArgumentException e) {
            return null;
        } catch (JsError e) {
            // the override value it trips on is one pnpm rejects before it cleans up (catalog-cleanup-override-number)
            return edited;
        }
    }

    // why pnpm's cleanupUnusedCatalogs, which an edit of the workspace makes pnpm run, is not written in place
    private @Nullable String cleanupDeclined(ManagedFile file) {
        NodeCatalogs current = file.current();
        if (!(current instanceof NodeCatalogs.Pnpm) || !((NodeCatalogs.Pnpm) current).isCleanupUnusedCatalogs()) {
            return null;
        }
        if (current.declined() != null) {
            return "cleanupUnusedCatalogs makes pnpm rewrite " + file.path + ", and " + current.declined() +
                   ", so this edit was not made";
        }
        if (!((NodeCatalogs.Pnpm) current).cleansUp()) {
            return null;
        }
        Map<String, Path> unread = new HashMap<>();
        try {
            ((NodeCatalogs.Pnpm) current).withoutUnused(projects(file, unread));
            return null;
        } catch (IllegalArgumentException e) {
            return "cleanupUnusedCatalogs would make pnpm rewrite " + file.path + ", and " + e.getMessage() +
                   ", so this edit was not made";
        } catch (CannotKnow e) {
            Path other = unread.isEmpty() ? file.path : unread.values().iterator().next();
            return "cleanupUnusedCatalogs counts the dependencies of " + other + ", which the recipes do not read, " +
                   "so this edit was not made";
        } catch (JsError e) {
            return null;
        }
    }

    // the projects under the workspace's directory by directory from it, each as this cycle's decisions leave it; one
    // whose manifest the recipes do not read (another format than package.json) is null, its file in unread
    private Map<String, @Nullable Map<String, @Nullable Object>> projects(ManagedFile file, Map<String, Path> unread) {
        Path dir = file.path.getParent();
        Map<String, @Nullable Map<String, @Nullable Object>> projects = new LinkedHashMap<>();
        for (Map.Entry<Path, NodeDependencyScan.ProjectState> project : scan.projects.entrySet()) {
            NodeDependencyScan.Manifest captured = project.getValue().capturedPackageJson;
            String at = captured == null ? null : under(dir, project.getKey());
            if (at == null) {
                continue;
            }
            Decision decision = decisions.get(project.getKey());
            Map<String, @Nullable Object> manifest = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> scope : (decision != null ? decision.declared() :
                    captured.getDeclared()).entrySet()) {
                manifest.put(scope.getKey(), new LinkedHashMap<>(scope.getValue()));
            }
            projects.put(at, manifest);
        }
        for (Path held : scan.paths) {
            String at = LockFileRegeneration.PNPM.readsAsManifest(String.valueOf(held.getFileName())) ?
                    under(dir, held) : null;
            if (at != null) {
                projects.put(at, null);
                unread.put(at, held);
            }
        }
        return projects;
    }

    // the directory of a project's manifest relative to dir; null outside it
    private static @Nullable String under(@Nullable Path dir, Path manifest) {
        Path projectDir = manifest.getParent();
        if (dir != null && (projectDir == null || !projectDir.startsWith(dir))) {
            return null;
        }
        Path relative = dir == null ? projectDir : dir.relativize(projectDir);
        return relative == null ? "" : relative.toString().replace('\\', '/');
    }

    // NodeCatalogs.Bun's root manifest with this cycle's catalog edits
    private Json.Document withCatalogEdits(Json.Document doc) {
        ManagedFile file = managed.get(doc.getSourcePath());
        if (file == null || file.ops.isEmpty() || !file.bun) {
            return doc;
        }
        return (Json.Document) file.replay(file.read(doc)).getDocument();
    }

    private boolean holdsCatalogEdits(Path packageJson) {
        ManagedFile file = managedOf(packageJson);
        return file != null && file.path.equals(packageJson) && !file.ops.isEmpty();
    }

    private @Nullable ManagedFile managedOf(Path packageJson) {
        if (!managedOf.containsKey(packageJson)) {
            PackageManager pm;
            try {
                pm = packageManager(packageJson);
            } catch (Rejected e) {
                rejected.put(packageJson, e);
                pm = null;
            }
            Path path = pm == null ? null : file(pm, packageJson);
            managedOf.put(packageJson, pm == null || path == null ? null : managedAt(path, pm));
        }
        return managedOf.get(packageJson);
    }

    private @Nullable ManagedFile managedAt(Path path, PackageManager pm) {
        if (!managed.containsKey(path)) {
            ConfigFileFacts yaml = yamlFiles.contains(path) ? scan.packageManagerFiles.get(path) : null;
            NodeDependencyScan.Manifest root = yaml == null ? captured(path) : null;
            Function<String, @Nullable SourceFile> parse = root != null ? root::parse :
                    text -> PackageJsonHelper.parseYaml(path, text);
            SourceFile document = yaml != null ? parse.apply(requireNonNull(yaml.print())) :
                    root == null ? null : root.parse(root.getFacts());
            PackageJsonFacts rootManifest = rootBeside(path);
            NodeCatalogs catalogs = document == null ? null : NodeCatalogs.read(pm, document,
                    rootManifest == null ? null : rootManifest.toJson());
            managed.put(path, catalogs == null ? null : new ManagedFile(catalogs, yaml != null ? yaml :
                    requireNonNull(root).getFacts(), parse, rootManifest, false));
        }
        return managed.get(path);
    }

    // the package.json beside a package-manager file, as scanned, which names the release that writes the file
    private @Nullable PackageJsonFacts rootBeside(Path file) {
        NodeDependencyScan.Manifest root = captured(file.resolveSibling("package.json"));
        return root == null ? null : root.getFacts();
    }

    // a file beside the manifest the host does not hold, which the decision's edits create
    private @Nullable ManagedFile created(ExecutionContext ctx, Path packageJson, String name) {
        Path path = packageJson.resolveSibling(name);
        ManagedFile file = managed.get(path);
        if (file == null && !scan.paths.contains(path)) {
            SourceFile empty = YamlParser.builder().build().parse(ctx, "").findFirst().orElse(null);
            ManifestRules rules = writes(name);
            PackageJsonFacts rootManifest = rootBeside(path);
            NodeCatalogs catalogs = empty == null || rules == null ? null : NodeCatalogs.read(rules,
                    empty.withSourcePath(path), rootManifest == null ? null : rootManifest.toJson());
            if (catalogs != null) {
                file = new ManagedFile(catalogs, ConfigFileFacts.of(path, catalogs.print()),
                        text -> PackageJsonHelper.parseYaml(path, text), rootManifest, true);
                managed.put(path, file);
                managedOf.clear();
                rejected.clear();
            }
        }
        return file;
    }

    // the rules of the package manager whose workspace settings file is named so
    private static @Nullable ManifestRules writes(String name) {
        for (LockFileRegeneration regeneration : LockFileRegeneration.ALL) {
            if (name.equals(regeneration.manifestRules().workspaceSettingsFile())) {
                return regeneration.manifestRules();
            }
        }
        return null;
    }

    // the package manager that installs the manifest by the scan, its marker's or its workspace's; else the one
    // corepack finds named from the manifest's directory up, else the one whose catalog files it lies under; throws
    // Rejected for a spec corepack rejects
    private @Nullable PackageManager packageManager(Path packageJson) {
        PackageManager installs = NodeDependencyScan.packageManager(scan, packageJson);
        if (installs != null) {
            return installs;
        }
        PackageManager named = named(packageJson.getParent());
        if (named != null) {
            return named;
        }
        if (file(PackageManager.Pnpm, packageJson) != null) {
            return PackageManager.Pnpm;
        }
        if (file(PackageManager.YarnBerry, packageJson) != null) {
            return PackageManager.YarnBerry;
        }
        Path bun = file(PackageManager.Bun, packageJson);
        NodeDependencyScan.Manifest root = bun == null ? null : captured(bun);
        Json.Document document = root == null ? null : root.parse(root.getFacts());
        NodeCatalogs catalogs = document == null ? null : NodeCatalogs.read(PackageManager.Bun, document);
        return catalogs != null && !catalogs.getCatalogs().isEmpty() ? PackageManager.Bun : null;
    }

    // the nearest file at or above the manifest's directory that pm reads catalogs from
    private @Nullable Path file(PackageManager pm, Path packageJson) {
        ManifestRules rules = LockFileRegeneration.manifestRules(pm);
        String name = rules.catalogFile();
        if (name == null) {
            return null;
        }
        for (Path dir = packageJson.getParent(); ; dir = dir.getParent()) {
            Path candidate = dir == null ? Paths.get(name) : dir.resolve(name);
            NodeDependencyScan.Manifest manifest = captured(candidate);
            if (manifest != null ? rules.catalogsAt(manifest.getFacts().toJson()) != null :
                    yamlFiles.contains(candidate) || managed.get(candidate) != null) {
                return candidate;
            }
            if (dir == null) {
                return null;
            }
        }
    }

    private NodeDependencyScan.@Nullable Manifest captured(Path packageJson) {
        NodeDependencyScan.ProjectState ps = scan.projects.get(packageJson);
        return ps == null ? null : ps.capturedPackageJson;
    }

    // corepack's loadSpec from dir up to the repository's root: the spec of the nearest packageManager, else of the
    // topmost manifest's devEngines.packageManager; bun, which corepack does not run, by its name
    private @Nullable PackageManager named(@Nullable Path dir) {
        SpecUtils.Lookup lookup = SpecUtils.loadSpec("", dir == null ? 0 : dir.getNameCount(), up -> {
            Path at = (dir == null ? Paths.get(up) : dir.resolve(up)).normalize();
            NodeDependencyScan.Manifest manifest = captured(at.toString().isEmpty() ? Paths.get("package.json") :
                    at.resolve("package.json"));
            return manifest == null ? null : manifest.getFacts().toJson();
        }, path -> false, HostEnvironment.UNKNOWN);
        Object raw = lookup.getRawPmSpec();
        if ("bun".equals(raw) || raw instanceof String && ((String) raw).startsWith("bun@")) {
            return PackageManager.Bun;
        }
        SpecUtils.Descriptor spec = lookup.getSpec(true);
        if (spec == null) {
            return null;
        }
        if ("yarn".equals(spec.getName())) {
            String version = SpecUtils.installVersion(spec);
            return version != null && version.startsWith("1.") ? PackageManager.YarnClassic : PackageManager.YarnBerry;
        }
        return "pnpm".equals(spec.getName()) ? PackageManager.Pnpm : PackageManager.Npm;
    }

    private static <T extends Tree> T warn(T tree, String message) {
        return Markup.markup(tree, new Markup.Warn(randomId(), message, null));
    }

    private static String print(SourceFile document) {
        return PackageJsonHelper.printed(document);
    }

    /**
     * How a dependency recipe decides one manifest's edit.
     */
    @FunctionalInterface
    public interface Decider {
        void decide(Decision decision, ExecutionContext ctx);
    }

    /**
     * Where a dependency recipe's rows go.
     */
    public abstract static class Rows {
        public abstract void failure(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure);

        /**
         * A failure reported once the run's cycles are over, which a data table admitting rows only from the first
         * cycle would drop.
         */
        void failureAtEndOfRun(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
            failure(ctx, packageJson, failure);
        }

        public abstract void declined(ExecutionContext ctx, Path path, String reason);

        /**
         * A declined edit first decided after the first cycle.
         */
        void declinedInAnyCycle(ExecutionContext ctx, Path path, String reason) {
            declined(ctx, path, reason);
        }

        /**
         * What the rows are written to, which outlives a cycle.
         */
        Object table() {
            return this;
        }
    }

    /**
     * What a recipe decides for one manifest from one revision of it and of its package-manager file: the manifest's
     * edit, the edits of that file, the warnings and the rows.
     */
    public static final class Decision {
        private final NodeDependencyEdits acc;

        @Getter
        private final Path path;

        // the manifest decided from, while the decision is made
        private Json.@Nullable Document manifest;

        // the manifest's and its package-manager file's facts decided from, and what was kept of the manifest's
        // markers
        private final PackageJsonFacts facts;
        private final @Nullable Object base;
        private final NodeDependencyScan.Manifest revision;

        private @Nullable Function<Json.Document, Json.Document> manifestEdit;
        private @Nullable Map<String, Map<String, String>> declared;
        private final List<UnaryOperator<NodeCatalogs>> fileEdits = new ArrayList<>();
        private final Set<String> warnings = new LinkedHashSet<>();
        private @Nullable String description;
        private boolean withdrawn;

        private Decision(NodeDependencyEdits acc, Path path, Json.@Nullable Document manifest,
                         PackageJsonFacts facts, @Nullable Object base, NodeDependencyScan.Manifest revision) {
            this.acc = acc;
            this.path = path;
            this.manifest = manifest;
            this.facts = facts;
            this.base = base;
            this.revision = revision;
        }

        /**
         * The manifest decided from, while the decision is made.
         */
        public Json.Document getManifest() {
            return requireNonNull(manifest);
        }

        /**
         * The manifest's dependency maps, by scope then name, as the scan read them before the cycle's edits.
         */
        public Map<String, Map<String, String>> scannedDeclarations() {
            return requireNonNull(acc.captured(path)).getDeclared();
        }

        /**
         * The nearest manifest, from this one up to the repository's root, that declares {@code name} in any scope, as
         * the scan read it before the cycle's edits: the one Node resolves {@code name} from. Null when none does.
         */
        public NodeDependencyScan.@Nullable Manifest scannedDeclaring(String name) {
            for (Path dir = path.getParent(); ; dir = dir.getParent()) {
                NodeDependencyScan.Manifest manifest = acc.captured(dir == null ? Paths.get("package.json") :
                        dir.resolve("package.json"));
                if (manifest != null) {
                    for (Map<String, String> declared : manifest.getDeclared().values()) {
                        if (declared.containsKey(name)) {
                            return manifest;
                        }
                    }
                }
                if (dir == null) {
                    return null;
                }
            }
        }

        /**
         * Whether {@link #scannedDeclarations()} hold, in any scope, a package matching one of {@code globs}; true
         * when {@code globs} is null.
         */
        public boolean declaresAMatch(@Nullable List<String> globs) {
            if (globs == null) {
                return true;
            }
            for (String glob : globs) {
                Pattern pattern = PackageJsonHelper.compileGlobPattern(glob);
                for (Map<String, String> declared : scannedDeclarations().values()) {
                    for (String name : declared.keySet()) {
                        if (pattern.matcher(name).matches()) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        /**
         * The catalogs the manifest's package manager reads for it, as the recipes before this one left them, with
         * the edits decided so far; throws Rejected, with corepack's message, for a spec corepack rejects.
         */
        public @Nullable NodeCatalogs catalogs() {
            ManagedFile file = acc.managedOf(path);
            Rejected rejected = acc.rejected.get(path);
            if (rejected != null) {
                throw rejected;
            }
            return file == null ? null : file.current();
        }

        /**
         * Another manifest as the recipes before this one leave it, written out from its facts; null when the scan
         * holds none there.
         */
        public @Nullable String manifestOf(ExecutionContext ctx, Path packageJson) {
            NodeDependencyScan.Manifest captured = acc.captured(packageJson);
            return captured == null ? null : acc.editedBeforeFacts(ctx, captured).toJson();
        }

        /**
         * The manifest's package manager: its marker's, else the one corepack finds named, else the one whose files
         * it lies under; throws Rejected, with corepack's message, for a spec corepack rejects.
         */
        public @Nullable PackageManager getPackageManager() {
            return acc.packageManager(path);
        }

        /**
         * Whether the lock the manifest's marker records resolves the package the engine asks about; true when it
         * records no resolutions at all.
         */
        public boolean resolves() {
            return revision.resolves();
        }

        public void editManifest(Function<Json.Document, Json.Document> edit) {
            Function<Json.Document, Json.Document> before = manifestEdit;
            manifestEdit = before == null ? edit : before.andThen(edit);
            declared = null;
            acc.version++;
        }

        /**
         * Edit the catalogs the manifest reads; false, editing nothing, when the edit cannot be made.
         */
        public boolean editCatalogs(Function<NodeCatalogs, @Nullable NodeCatalogs> edit) {
            return edit(acc.managedOf(path), edit);
        }

        /**
         * Edit the file {@code name} beside the manifest, which the package manager reads, creating it when the host
         * holds none there; false, editing nothing, when the edit cannot be made in place.
         */
        public boolean editFileBeside(ExecutionContext ctx, String name,
                                      Function<NodeCatalogs, @Nullable NodeCatalogs> edit) {
            ManagedFile file = acc.managedOf(path);
            if (file == null || !file.path.equals(path.resolveSibling(name))) {
                file = acc.created(ctx, path, name);
            }
            return edit(file, c -> {
                try {
                    return edit.apply(c);
                } catch (IllegalArgumentException e) {
                    return null;
                }
            });
        }

        private boolean edit(@Nullable ManagedFile file, Function<NodeCatalogs, @Nullable NodeCatalogs> edit) {
            NodeCatalogs current = file == null ? null : file.current();
            NodeCatalogs edited = current == null ? null : edit.apply(current);
            if (file == null || edited == null) {
                return false;
            }
            if (edited != current) {
                UnaryOperator<NodeCatalogs> op = c -> {
                    NodeCatalogs e = edit.apply(c);
                    return e == null ? c : e;
                };
                fileEdits.add(op);
                file.append(op, edited);
                acc.version++;
            }
            return true;
        }

        /**
         * Mark the manifest with a warning.
         */
        public void warn(String message) {
            warnings.add(message);
        }

        /**
         * Record an edit not made, or not made as asked, and why, once a cycle.
         */
        public void decline(ExecutionContext ctx, String reason) {
            if (acc.inserted.add(Collections.singletonList(path + "\n" + reason))) {
                if (acc.firstReport(ctx, acc.owner(path), "declined", reason)) {
                    if (acc.waitedFor(ctx, path)) {
                        acc.rows.declinedInAnyCycle(ctx, path, reason);
                    } else {
                        acc.rows.declined(ctx, path, reason);
                    }
                }
            }
        }

        /**
         * Record that the decision depends on what the engine cannot know, as a failure of the manifest's lock.
         */
        public void cannotKnow(ExecutionContext ctx, CannotKnow what) {
            acc.failure(ctx, path, LockOnlyInstall.cannotKnow(what));
        }

        /**
         * What the decision is, for the warning written when a later revision overturns it.
         */
        public void describe(String what) {
            description = what;
        }

        /**
         * Write {@code row} once a cycle.
         */
        public <R> void insertRow(DataTable<R> table, ExecutionContext ctx, R row) {
            if (acc.inserted.add(row) && acc.firstReport(ctx, table, row)) {
                if (acc.waitedFor(ctx, path)) {
                    insertInAnyCycle(ctx, table, row);
                } else {
                    table.insertRow(ctx, row);
                }
            }
        }

        private boolean edits() {
            return manifestEdit != null || !fileEdits.isEmpty();
        }

        // the edits undone, as when they cannot be made
        private void editNothing() {
            manifestEdit = null;
            declared = null;
            fileEdits.clear();
        }

        // the dependencies the manifest declares as the decision leaves it, for pnpm's cleanup of unused catalogs
        private Map<String, Map<String, String>> declared() {
            if (declared == null) {
                Json.Document doc = manifest != null ? manifest : revision.parse(facts);
                if (doc != null && !withdrawn && manifestEdit != null) {
                    doc = manifestEdit.apply(doc);
                }
                declared = doc == null ? new LinkedHashMap<>() : PackageJsonHelper.declaredDependencies(doc);
            }
            return declared;
        }
    }

    // digests of what a regeneration read, and its result
    private static final class Regeneration {
        final String inputs;
        // with the manifests other locks decide too
        final String strictInputs;
        // the revision of the recipe's state it was last found to stand for
        long revision;
        // without the lock's text once its visit is over
        LockFileRegeneration.@Nullable Result result;

        // whether the edits make the lock change; and, when they do, whether no verdict on them is in hand yet
        final boolean needed;
        boolean unknown;
        // whether an earlier recipe's edits of the lock are not tried yet
        final boolean untried;
        // whether anything it reads is edited, a manifest another lock decides included
        boolean edits;
        // whether it was made from the lock in hand
        boolean inHand;
        PackageJsonHelper.@Nullable Resolved resolved;
        @Nullable LockDelta delta;
        @Nullable String lockDigest;
        @Nullable Pruning pruning;

        Regeneration(String inputs, String strictInputs, long revision, boolean needed, boolean unknown,
                     boolean untried) {
            this.inputs = inputs;
            this.strictInputs = strictInputs;
            this.revision = revision;
            this.needed = needed;
            this.unknown = unknown;
            this.untried = untried;
        }
    }

    // what an install drops of a package-manager file it read with the digest: the settings it leaves otherwise, null
    // for one it removes
    @Value
    private static class Pruning {
        Path file;
        String from;
        Map<String, @Nullable Object> settings;
    }

    // a package-manager file the decisions edit (pnpm-workspace.yaml, .yarnrc.yml, or Bun's root manifest), as
    // scanned or created, its revision before this recipe, and the edits decided on it in decision order; the
    // catalogs of a revision hold its tree, so they are kept only while memory allows and read again from its facts
    private static final class ManagedFile {
        final Path path;
        // ConfigFileFacts, or the PackageJsonFacts of Bun's root manifest
        final Object scanned;
        final boolean created;
        final boolean bun;
        final ManifestRules rules;
        final @Nullable PackageJsonFacts rootManifest;
        final List<UnaryOperator<NodeCatalogs>> ops = new ArrayList<>();
        Object base;
        int applied;

        // a revision's text parsed as the host parsed the file
        final Function<String, @Nullable SourceFile> parse;

        Reference<@Nullable NodeCatalogs> scannedCatalogs;
        Reference<@Nullable NodeCatalogs> baseCatalogs;
        Reference<@Nullable NodeCatalogs> current;

        @Nullable
        ConfigFileFacts editedFrom;

        int editedAt = -1;

        @Nullable
        ConfigFileFacts edited;

        // the file with this cycle's edits, as a regeneration reads it, by the revision and version it was made of
        int catalogsAt = -1;

        @Nullable
        ConfigFileFacts catalogsFrom;

        @Nullable
        ConfigFileFacts catalogs;

        ManagedFile(NodeCatalogs catalogs, Object scanned, Function<String, @Nullable SourceFile> parse,
                    @Nullable PackageJsonFacts rootManifest, boolean created) {
            this.path = catalogs.getPath();
            this.scanned = scanned;
            this.created = created;
            this.bun = catalogs instanceof NodeCatalogs.Bun;
            this.rules = catalogs.getRules();
            this.rootManifest = rootManifest;
            this.parse = parse;
            this.base = scanned;
            this.scannedCatalogs = new SoftReference<>(catalogs);
            this.baseCatalogs = scannedCatalogs;
            this.current = scannedCatalogs;
        }

        // the catalogs as scanned or created
        NodeCatalogs scanned() {
            NodeCatalogs catalogs = scannedCatalogs.get();
            if (catalogs == null) {
                catalogs = requireNonNull(NodeCatalogs.read(rules, requireNonNull(parse.apply(text(scanned))),
                        rootManifest == null ? null : rootManifest.toJson()));
                scannedCatalogs = new SoftReference<>(catalogs);
            }
            return catalogs;
        }

        String text(Object revision) {
            return revision instanceof PackageJsonFacts ? ((PackageJsonFacts) revision).toJson() :
                    requireNonNull(((ConfigFileFacts) revision).print());
        }

        // a revision another recipe may have read as plain text
        NodeCatalogs read(SourceFile revision) {
            NodeCatalogs catalogs = scanned();
            return catalogs.reread(revision.getClass() == catalogs.getDocument().getClass() ? revision :
                    PackageJsonHelper.reparseLock(catalogs.getDocument(), PackageJsonHelper.printed(revision)));
        }

        NodeCatalogs read(Object revision) {
            NodeCatalogs at = revision.equals(base) ? baseCatalogs.get() : null;
            if (at != null) {
                return at;
            }
            NodeCatalogs catalogs = scanned();
            if (revision.equals(scanned)) {
                return catalogs;
            }
            SourceFile document = parse.apply(text(revision));
            return catalogs.reread(document == null ? catalogs.getDocument() : document);
        }

        NodeCatalogs current() {
            NodeCatalogs cached = current.get();
            NodeCatalogs at = cached;
            if (at == null) {
                at = base();
                applied = 0;
            }
            while (applied < ops.size()) {
                at = ops.get(applied++).apply(at);
            }
            if (at != cached) {
                current = new SoftReference<>(at);
            }
            return at;
        }

        private NodeCatalogs base() {
            NodeCatalogs at = baseCatalogs.get();
            if (at == null) {
                at = read(base);
                baseCatalogs = new SoftReference<>(at);
            }
            return at;
        }

        void rebase(Object before) {
            if (!before.equals(base)) {
                base = before;
                baseCatalogs = new SoftReference<>(null);
                current = baseCatalogs;
                applied = 0;
            }
        }

        void append(UnaryOperator<NodeCatalogs> op, NodeCatalogs result) {
            current();
            ops.add(op);
            current = new SoftReference<>(result);
            applied = ops.size();
        }

        void reset() {
            ops.clear();
            current = baseCatalogs;
            applied = 0;
        }

        NodeCatalogs replay(NodeCatalogs from) {
            for (UnaryOperator<NodeCatalogs> op : ops) {
                from = op.apply(from);
            }
            return from;
        }
    }
}
