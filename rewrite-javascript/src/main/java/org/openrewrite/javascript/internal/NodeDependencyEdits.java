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
import org.openrewrite.RecipeScheduler;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.javascript.internal.lock.CannotKnow;
import org.openrewrite.javascript.internal.lock.HostEnvironment;
import org.openrewrite.javascript.internal.lock.JsError;
import org.openrewrite.javascript.internal.lock.LockOnlyInstall;
import org.openrewrite.javascript.internal.lock.ManifestRules;
import org.openrewrite.javascript.internal.lock.Rejected;
import org.openrewrite.javascript.internal.lock.SpecUtils;
import org.openrewrite.javascript.marker.NodeResolutionResult;
import org.openrewrite.javascript.marker.NodeResolutionResult.PackageManager;
import org.openrewrite.javascript.marker.NodeRuntime;
import org.openrewrite.javascript.table.NodeDependencyEditsDeclined;
import org.openrewrite.javascript.table.NodeLockRegenerationFailures;
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markup;
import org.openrewrite.text.PlainText;
import org.openrewrite.yaml.YamlParser;
import org.openrewrite.yaml.tree.Yaml;

import java.lang.ref.Reference;
import java.lang.ref.SoftReference;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
 * keeps each manifest's {@link PackageJsonFacts} and the text of each other file it reads, not their trees.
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
    private final Set<Path> failed = new HashSet<>();
    private final Map<Path, String> yamlFiles = new HashMap<>();
    private final Map<Path, @Nullable ManagedFile> managed = new HashMap<>();
    private final Map<Path, @Nullable ManagedFile> managedOf = new HashMap<>();
    private final Map<Path, Rejected> rejected = new HashMap<>();
    private final Map<Path, Decision> decisions = new LinkedHashMap<>();
    private final Map<Path, String> visited = new HashMap<>();
    private final Map<Path, NodeDependencyScan.Manifest> visitedManifests = new HashMap<>();
    // a digest of how each visited file was left, which a later decision is compared with
    private final Map<Path, String> left = new LinkedHashMap<>();
    private final Map<Path, Regeneration> regenerations = new HashMap<>();
    // the lock being visited: the only lock text this recipe holds, and only for its visit
    private @Nullable Path inHandPath;
    private @Nullable String inHand;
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
    // the locks visited after an edit they install, which this cycle tries without writing, and the manifests left
    // for the next cycle to write with them
    private final Set<Path> awaiting = new HashSet<>();
    private final Set<Path> waiting = new HashSet<>();
    // the inputs each waiting manifest waited on
    private final Map<Path, String> waitedOn = new HashMap<>();
    private final Set<Path> waitingFiles = new HashSet<>();
    private final Map<Path, LockFileRegeneration.Failure> rejectedLocks = new HashMap<>();
    private final Map<Path, LockFileRegeneration.Failure> rejectedEdits = new HashMap<>();
    private final Set<Path> warnedStale = new HashSet<>();
    private final Set<Path> generated = new HashSet<>();
    private final Map<Path, Map<PackageJsonFacts, PackageJsonFacts>> editedManifests = new HashMap<>();
    private int editedManifestsAt = -1;
    private final List<String> pending = new ArrayList<>();
    private final Map<Path, List<String>> warnedThisCycle = new HashMap<>();
    private @Nullable Decider decider;
    private @Nullable SourceFile visiting;
    private int version;
    private boolean linked;
    private final Map<Path, Set<Path>> installedByOtherLocks = new HashMap<>();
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
            public void failureAtEndOfRun(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
                DataTableExecutionContextView.view(ctx).getDataTableStore().insertRow(failures, ctx,
                        LockFileRegeneration.failureRow(packageJson, failure, packageName));
            }

            @Override
            public void declined(ExecutionContext ctx, Path path, String reason) {
                declines.insertRow(ctx, new NodeDependencyEditsDeclined.Row(path.toString(),
                        packageName == null ? "" : packageName, reason));
            }

            @Override
            public Object table() {
                return failures;
            }
        };
    }

    /**
     * Note what a dependency recipe's scan reads from {@code sf}.
     */
    public void scan(SourceFile sf) {
        linked = false;
        installedByOtherLocks.clear();
        Path p = sf.getSourcePath();
        String basename = String.valueOf(p.getFileName());
        if (sf instanceof Yaml.Documents && readsCatalogsFrom(basename)) {
            yamlFiles.put(p, print(sf));
        }
        if (NodeDependencyScan.capturePackageManagerFile(scan, sf)) {
            return;
        }
        if (PackageJsonHelper.isLockFile(basename)) {
            if (sf instanceof Json.Document || sf instanceof Yaml.Documents || sf instanceof PlainText) {
                NodeDependencyScan.captureLock(scan, sf);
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
                    created.add(output.getDocument());
                }
            }
        }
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
    public String edit(ExecutionContext ctx, Path path, String text) {
        ManagedFile managedFile = managed.get(path);
        if (managedFile == null || managedFile.bun) {
            return text;
        }
        if (!text.equals(managedFile.editedFrom) || managedFile.editedAt != version) {
            NodeCatalogs out = output(managedFile, managedFile.replay(managedFile.read(text)));
            managedFile.editedFrom = text;
            managedFile.editedAt = version;
            managedFile.edited = out == null ? text : out.print();
        }
        return pruned(ctx, managedFile, requireNonNull(managedFile.edited));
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
                        out = visitLock(ctx, sf);
                    } else {
                        if (scan.packageManagerFiles.containsKey(p)) {
                            // a regeneration after this visit reads the file as the recipes before this one left it
                            visited.put(p, print(sf));
                        }
                        return sf;
                    }
                } finally {
                    visiting = null;
                }
                for (String warning : pending) {
                    out = warn(out, warning);
                }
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
        String text = print(sf);
        if (!generated.contains(p)) {
            visited.put(p, text);
            for (Path manifest : new ArrayList<>(decisions.keySet())) {
                if (managedOf(manifest) == file) {
                    decide(ctx, manifest, p);
                }
            }
        }
        rejectFailedEdits(ctx);
        if (waitsForLocks(ctx, p)) {
            waitingFiles.add(p);
            left.put(p, digest(text));
            return sf;
        }
        SourceFile out = managedOut(file, sf);
        String edited = out == sf ? text : print(out);
        String leftAs = pruned(ctx, file, edited);
        out = leftAs.equals(edited) ? out : PackageJsonHelper.reparseLock(out, leftAs);
        left.put(p, digest(leftAs));
        return leftAs.equals(text) ? sf : out;
    }

    // a package-manager file read as edited by a lock whose regeneration is not tried yet waits for the next cycle with
    // the edits that lock installs
    private boolean waitsForLocks(ExecutionContext ctx, Path file) {
        boolean waits = false;
        for (Path lock : new TreeMap<>(scan.lockToPackage).keySet()) {
            Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
            Regeneration r = importer == null ? null : regeneration(ctx, importer);
            if (r == null || !r.needed || !r.unknown && !awaiting.contains(lock) || !r.readFiles.contains(file)) {
                continue;
            }
            waits = true;
            for (Path member : NodeDependencyScan.lockImporters(scan, lock)) {
                Decision decision = decisions.get(member);
                if (decision != null && !decision.withdrawn && decision.edits()) {
                    await(ctx, member, lock);
                }
            }
        }
        return waits;
    }

    private SourceFile visitManifest(ExecutionContext ctx, SourceFile sf, boolean keepMarkersOfStaleLocks) {
        Path p = sf.getSourcePath();
        NodeDependencyScan.Manifest at = NodeDependencyScan.Manifest.of(sf, resolved);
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
            if (lock != null && r.needed && (r.unknown || awaiting.contains(lock) || waiting.contains(p))) {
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
            forgetVerdict(ctx, p);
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
        inHandPath = p;
        inHand = text;
        visitedLocks.put(p, NodeDependencyScan.digest(text));
        readBeside(ctx, p, text);
        try {
            // a lock an earlier recipe leaves for the next cycle is left by this one too, so the earlier one's verdict
            // still holds then
            // so is one whose package manager rewrites a file visited before it this cycle
            if (awaiting.contains(p) || PackageJsonHelper.waitedBefore(ctx, this, p) ||
                rewritesVisited(p) && edits(NodeDependencyScan.lockImporters(scan, p))) {
                awaiting.add(p);
                tryAhead(ctx, p);
                left.put(p, digest(lockLeft(ctx, p)));
                return sf;
            }
            return writeLock(ctx, sf, text);
        } finally {
            inHandPath = null;
            inHand = null;
            installs.clear();
            release(p);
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
                    failure(ctx, edit.getKey(), edit.getValue());
                }
            }
            SourceFile out = warn(sf, failedRegenerationWarning + ": " + rejected.getDetail());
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

    // a lock visited after an edit it installs, which was left for the next cycle: the regeneration of each edit is
    // tried from the lock in hand, and its verdict kept for the next cycle, which writes the edit and the lock
    private void tryAhead(ExecutionContext ctx, Path lock) {
        Verdicts verdicts = ctx.computeMessageIfAbsent(VERDICTS, k -> new Verdicts(ctx));
        List<Path> importers = NodeDependencyScan.lockImporters(scan, lock);
        // a verdict is read again only for an edit, one that waited, or the importer the lock takes, now or with the
        // lock out of hand: each other member of a workspace would cost a regeneration that nothing reads; the lock's
        // own manifest goes first, as the others share its install
        Set<Path> read = new HashSet<>();
        read.add(importers.isEmpty() ? null : importers.get(0));
        read.add(importerOf(ctx, importers));
        for (int i = importers.size() - 1; i >= 0; i--) {
            if (captured(importers.get(i)) != null && regeneration(ctx, importers.get(i)).needed) {
                read.add(importers.get(i));
                break;
            }
        }
        for (Path importer : importers) {
            Decision decision = decisions.get(importer);
            if (captured(importer) == null || !read.contains(importer) && !waitedOn.containsKey(importer) &&
                                              (decision == null || decision.withdrawn || !decision.edits())) {
                continue;
            }
            Regeneration r = regeneration(ctx, importer);
            String waited = waitedOn.get(importer);
            LockFileRegeneration.Failure rejection = rejectedEdits.get(importer);
            if (waited != null && !r.needed && rejection != null) {
                // an edit withdrawn after it waited: the next cycle reports why rather than waiting again
                verdicts.byInputs.put(importer + "\0" + waited, new Verdict(
                        LockFileRegeneration.Result.failure(rejection), null, cycle(ctx)));
            }
            if (r.needed && !r.unknown) {
                verdicts.byInputs.put(importer + "\0" + r.inputs, new Verdict(withoutLock(r.result), r.resolved,
                        cycle(ctx)));
            }
        }
        ctx.putMessage(VERDICTS, verdicts);
    }

    // a file beside a lock its package manager rewrites (npm's yarn.lock), kept as it parses it while an edit that
    // regenerates that lock is pending, since the two are never in hand together
    private void readBeside(ExecutionContext ctx, Path beside, String text) {
        for (Map.Entry<Path, LockFileRegeneration> lock : besideOf(beside).entrySet()) {
            if (!edits(NodeDependencyScan.lockImporters(scan, lock.getKey()))) {
                continue;
            }
            Object read = lock.getValue().readBeside(String.valueOf(beside.getFileName()), text);
            if (read != null) {
                BesideReads reads = ctx.computeMessageIfAbsent(BESIDE_READS, k -> new BesideReads(ctx));
                reads.byPath.put(beside, new BesideRead(NodeDependencyScan.digest(text), read));
                ctx.putMessage(BESIDE_READS, reads);
            }
        }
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
    private NodeDependencyScan.ProjectFiles withBesideReads(ExecutionContext ctx, Path lock,
                                                           NodeDependencyScan.ProjectFiles files, StringBuilder key) {
        LockFileRegeneration regeneration = LockFileRegeneration.forPackageManager(files.getPackageManager());
        BesideReads reads = ctx.getMessage(BESIDE_READS);
        if (regeneration == null || reads == null) {
            return files;
        }
        for (Map.Entry<Path, BesideRead> read : new TreeMap<>(reads.byPath).entrySet()) {
            Path beside = read.getKey();
            if (Objects.equals(beside.getParent(), lock.getParent()) &&
                regeneration.writesBesideLock(String.valueOf(beside.getFileName())) &&
                read.getValue().digest.equals(lockDigest(beside))) {
                files = files.withRead(beside, read.getValue().read);
                key.append('\0').append(beside).append('=').append(read.getValue().digest);
            }
        }
        return files;
    }

    // the lock's text is dropped once its visit is over; what it resolves is kept for the manifests not yet visited
    private void release(Path lock) {
        for (Path importer : NodeDependencyScan.lockImporters(scan, lock)) {
            Regeneration r = regenerations.get(importer);
            if (r != null) {
                r.result = withoutLock(r.result);
                if (visitedManifests.containsKey(importer)) {
                    r.resolved = null;
                }
            }
        }
    }

    private static LockFileRegeneration.@Nullable Result withoutLock(LockFileRegeneration.@Nullable Result result) {
        if (result == null || result.getLockFileContent() == null && result.getPrinted().isEmpty()) {
            return result;
        }
        // a file held as the value it is printed from keeps only that value
        Map<String, String> files = new LinkedHashMap<>(result.getFiles());
        files.keySet().removeAll(result.getPrinted().keySet());
        return new LockFileRegeneration.Result(null, result.getFailure(), files, result.getPrinted());
    }

    // leave path's edit to the next cycle, which writes it with its lock once this cycle's visit of the lock tried it;
    // nothing is written or warned this cycle
    private void await(ExecutionContext ctx, Path path, Path lock) {
        awaiting.add(lock);
        waiting.add(path);
        Regeneration waited = regenerations.get(path);
        if (waited != null) {
            waitedOn.put(path, waited.inputs);
        }
        Deferrals deferrals = ctx.computeMessageIfAbsent(DEFERRED, k -> new Deferrals(ctx));
        String why = lock + " is visited after " + path + ", so the regeneration that installs its edit is tried " +
                     "there and both are written in the next cycle";
        if (deferrals.cycle == cycle(ctx) && deferrals.pending.containsKey(path)) {
            return;
        }
        // waiting again on the same inputs means the lock's visit did not try them; on new inputs, an earlier recipe
        // changed what the lock installs after its visit
        Regeneration r = regenerations.get(path);
        if (!deferrals.awaited.computeIfAbsent(path, k -> new HashSet<>()).add(r == null ? "" : r.inputs)) {
            waiting.remove(path);
            // withdrawn, so that the lock is not written with an edit its manifest is left without
            Decision decision = decisions.get(path);
            if (decision != null && !decision.withdrawn) {
                Decision withdrawn = new Decision(this, path, null, decision.facts, decision.base, decision.revision);
                withdrawn.withdrawn = true;
                install(withdrawn);
            }
            cannotKnow(ctx, path, why + ", which did not try it from the same files");
            return;
        }
        deferrals.cycle = cycle(ctx);
        deferrals.pending.put(path, new Deferral(rows, new LockFileRegeneration.Failure(
                LockFileRegeneration.Kind.CANNOT_KNOW, LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null, why)));
        ctx.putMessage(DEFERRED, deferrals);
    }

    private static void forgetVerdict(ExecutionContext ctx, Path importer) {
        Verdicts verdicts = ctx.getMessage(VERDICTS);
        if (verdicts != null) {
            verdicts.byInputs.keySet().removeIf(key -> key.startsWith(importer + "\0"));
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
            if (text != null) {
                wroteBeside.add(lock);
                return text;
            }
        }
        return null;
    }

    // a package-manager file as the install that regenerates a lock below it leaves it, where that install read it as
    // edited: pnpm drops from pnpm-workspace.yaml the entries of packages the lock no longer holds
    private String pruned(ExecutionContext ctx, ManagedFile file, String edited) {
        if (!file.rules.mayPruneWorkspaceSettings(edited)) {
            return edited;
        }
        for (Path lock : new TreeMap<>(scan.lockToPackage).keySet()) {
            if (under(file.path.getParent(), lock) == null) {
                continue;
            }
            Path importer = importerOf(ctx, NodeDependencyScan.lockImporters(scan, lock));
            Regeneration regeneration = importer == null ? null : regeneration(ctx, importer);
            if (regeneration == null || regeneration.result == null ||
                !edited.equals(regeneration.packageManagerFiles.get(file.path))) {
                continue;
            }
            for (Map.Entry<String, String> written : regeneration.result.getFiles().entrySet()) {
                if (lock.resolveSibling(written.getKey()).normalize().equals(file.path)) {
                    return written.getValue();
                }
            }
        }
        return edited;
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
        String base = file == null ? null : base(ctx, file);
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
            cannotKnow(ctx, path, why);
        }
    }

    /**
     * Warn that {@code lock} no longer installs {@code path} as an earlier recipe left it, but report it only if no
     * recipe regenerates the lock before the run ends: a later one in the run, or the same in a later cycle, may.
     */
    private void staleUntilRegenerated(ExecutionContext ctx, Path path, Path lock, String why) {
        pending.add(why);
        Deferrals deferrals = ctx.computeMessageIfAbsent(DEFERRED, k -> new Deferrals(ctx));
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
        Deferrals deferrals = ctx.computeMessageIfAbsent(DEFERRED, k -> new Deferrals(ctx));
        if (!deferrals.ever.add(path)) {
            return false;
        }
        deferrals.cycle = cycle(ctx);
        deferrals.pending.put(path, new Deferral(rows, new LockFileRegeneration.Failure(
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
        for (Map.Entry<Path, Deferral> pending : deferrals.pending.entrySet()) {
            pending.getValue().rows.failureAtEndOfRun(ctx, pending.getKey(), pending.getValue().failure);
        }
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

    // by importer and what its regeneration read, the verdicts a lock's visit made on edits the next cycle writes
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
        for (String key : Arrays.asList(DEFERRED, VERDICTS, BESIDE_READS)) {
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
        final Map<Path, BesideRead> byPath = new HashMap<>();

        BesideReads(ExecutionContext ctx) {
            super(ctx);
        }
    }

    @Value
    private static class BesideRead {
        String digest;
        Object read;
    }

    private static final class Verdicts extends RunState {
        final Map<String, Verdict> byInputs = new HashMap<>();

        Verdicts(ExecutionContext ctx) {
            super(ctx);
        }
    }

    @Value
    private static class Verdict {
        LockFileRegeneration.@Nullable Result result;
        PackageJsonHelper.@Nullable Resolved resolved;
        int cycle;
    }
    private static final String KEEP_MARKERS_OF_STALE_LOCKS = "org.openrewrite.javascript.keepMarkersOfStaleLocks";

    private static final class Deferrals extends RunState {
        int cycle;
        final Set<Path> ever = new HashSet<>();
        // the manifests left to wait for their lock's verdict, each with the inputs it waited on
        final Map<Path, Set<String>> awaited = new HashMap<>();
        final Set<Path> reported = new HashSet<>();
        // by the table of the recipe that wrote them
        final Map<Object, Set<String>> rows = new IdentityHashMap<>();
        final Map<Path, Set<String>> warned = new HashMap<>();
        final Map<Path, Deferral> pending = new LinkedHashMap<>();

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
            out.put(file.path, output == null ? base(ctx, file) : output.print());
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
        return NodeDependencyScan.digest(file instanceof PackageJsonFacts ? ((PackageJsonFacts) file).toJson() :
                (String) file);
    }

    private @Nullable Object leftAs(ExecutionContext ctx, Path path) {
        NodeDependencyScan.Manifest manifest = visitedManifests.get(path);
        if (manifest != null && captured(path) != null) {
            return waiting.contains(path) ? manifest.getFacts() : editedManifest(path, manifest.getFacts());
        }
        if (visitedLocks.containsKey(path)) {
            return lockLeft(ctx, path);
        }
        String at = visited.get(path);
        if (at == null) {
            return null;
        }
        ManagedFile file = managed.get(path);
        if (waitingFiles.contains(path)) {
            return at;
        }
        if (file != null && captured(path) == null) {
            NodeCatalogs output = output(file, at.equals(base(ctx, file)) ? file.current() :
                    file.replay(file.read(at)));
            return pruned(ctx, file, output == null ? at : output.print());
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
                    rejectedLocks.remove(lock);
                    continue;
                }
                LockFileRegeneration.Failure failure = requireNonNull(result.getFailure());
                rejectedLocks.put(lock, failure);
                if (regeneration.inHand) {
                    keepRejection(ctx, requireNonNull(importer), regeneration);
                }
                for (Decision decision : decisions.values()) {
                    if (!decision.edits()) {
                        continue;
                    }
                    ManagedFile file = decision.fileEdits.isEmpty() ? null : managedOf(decision.path);
                    if (!lock.equals(NodeDependencyScan.lockFor(scan, decision.path)) &&
                        (file == null || !regeneration.readFiles.contains(file.path))) {
                        continue;
                    }
                    decision.editNothing();
                    decision.warn(failedRegenerationWarning + ": " + failure.getDetail());
                    rejectedEdits.put(decision.path, failure);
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

    // a rejection made from the lock in hand, which the next cycle knows before that lock's visit, so that a project
    // reading the rejected manifest waits on what it will then read
    private static void keepRejection(ExecutionContext ctx, Path importer, Regeneration regeneration) {
        Verdicts verdicts = ctx.computeMessageIfAbsent(VERDICTS, k -> new Verdicts(ctx));
        verdicts.byInputs.put(importer + "\0" + regeneration.inputs, new Verdict(withoutLock(regeneration.result), null,
                cycle(ctx)));
        ctx.putMessage(VERDICTS, verdicts);
    }

    // importer's regeneration from the revisions before this recipe and this cycle's edits, again when they change
    private Regeneration regeneration(ExecutionContext ctx, Path importer) {
        NodeDependencyScan.ProjectState ps = requireNonNull(scan.projects.get(importer));
        PackageJsonFacts pkg = requireNonNull(before(ctx, importer));
        NodeDependencyScan.ProjectFiles files = NodeDependencyScan.projectFiles(scan, p -> beforeText(ctx, p),
                importer);
        Map<Path, String> edited = editedFiles(ctx, importer, files);
        Path lock = NodeDependencyScan.lockFor(scan, importer);
        StringBuilder lockKey = new StringBuilder();
        if (lock != null) {
            lockKey.append(lockDigest(lock));
            LockFileRegeneration installs = LockFileRegeneration.forPackageManager(files.getPackageManager());
            if (installs != null && installs.readsOtherLocks()) {
                // another lock is read only while in hand, so it is known by its digest whether in hand now or not
                for (Path other : new TreeSet<>(scan.locks.keySet())) {
                    if (!other.equals(lock) && installs.getLockFile().equals(String.valueOf(other.getFileName()))) {
                        lockKey.append('\0').append(other).append('\0').append(lockDigest(other));
                    }
                }
            }
            files = withBesideReads(ctx, lock, files, lockKey);
        }
        String inputs = inputs(pkg, editedManifest(importer, pkg), files, edited, lock == null ? null :
                lockKey.toString(), scan.locks.keySet(), lock == null ? Collections.emptySet() : installedByOtherLocks(lock));
        Regeneration last = regenerations.get(importer);
        // the lock in hand is regenerated from itself, not taken from a verdict an earlier visit made
        if (last != null && last.inputs.equals(inputs) &&
            (!last.needed || last.inHand || !requireNonNull(lock).equals(inHandPath))) {
            return last;
        }
        Json.Document before = document(importer, pkg);
        Json.Document after = before == null ? null : editOf(importer).apply(before);
        Map<Path, String> changed = PackageJsonHelper.changedFiles(edited, files);
        boolean needed = after != null && (after != before || !changed.isEmpty()) && lock != null;
        LockFileRegeneration.Result result = null;
        PackageJsonHelper.Resolved resolved = null;
        boolean unknown = false;
        Path beside = needed && lock.equals(inHandPath) ? unreadBeside(lock, files) : null;
        if (beside != null && !visitedLocks.containsKey(beside)) {
            // its visit, later this cycle, keeps what the package manager reads of it for the next
            unknown = true;
        } else if (needed && lock.equals(inHandPath)) {
            result = beside != null ? LockFileRegeneration.Result.failure(new LockFileRegeneration.Failure(
                    LockFileRegeneration.Kind.CANNOT_KNOW, LockFileRegeneration.Reason.RESOLUTION_REQUIRED, null,
                    "the package manager reads " + beside + " beside " + lock + ", which is not in hand at its visit")) :
                    install(ctx, PackageJsonHelper.refreshMarker(after), files, changed, lockKey.toString());
            resolved = resolved(after, result, files.getPackageManager());
        } else if (needed) {
            Verdict verdict = verdict(ctx, importer, inputs);
            if (verdict != null) {
                result = verdict.result;
                resolved = verdict.resolved;
            } else {
                unknown = true;
            }
        }
        Set<Path> readFiles = new HashSet<>(files.getManifests().keySet());
        readFiles.addAll(files.getPackageManagerFiles().keySet());
        readFiles.addAll(edited.keySet());
        Map<Path, String> packageManagerFiles = new HashMap<>();
        for (Map.Entry<Path, String> file : files.getPackageManagerFiles().entrySet()) {
            if (managed.get(file.getKey()) != null) {
                packageManagerFiles.put(file.getKey(), file.getValue());
            }
        }
        for (Map.Entry<Path, String> file : edited.entrySet()) {
            if (managed.get(file.getKey()) != null) {
                packageManagerFiles.put(file.getKey(), file.getValue());
            }
        }
        Regeneration r = new Regeneration(inputs, result, files.getPackageManager(), readFiles, packageManagerFiles,
                needed, unknown, needed && lock.equals(inHandPath) && !unknown, resolved);
        regenerations.put(importer, r);
        return r;
    }

    // the lock in hand regenerated for an importer; another importer whose package manager reads the same files and
    // host takes the first's result when, run where it runs from the first's lock, it writes that lock unchanged: a
    // check that resolves little, since that lock already holds every edit
    private LockFileRegeneration.@Nullable Result install(ExecutionContext ctx, SourceFile edited,
                                                         NodeDependencyScan.ProjectFiles files,
                                                         Map<Path, String> changed, String lock) {
        Map<Path, String> manifests = new TreeMap<>(files.getManifests());
        Map<Path, String> others = new TreeMap<>(files.getPackageManagerFiles());
        for (Map.Entry<Path, String> file : changed.entrySet()) {
            (manifests.containsKey(file.getKey()) ? manifests : others).put(file.getKey(), file.getValue());
        }
        manifests.put(edited.getSourcePath(), PackageJsonHelper.printed(edited));
        StringBuilder in = new StringBuilder(lock).append('\1');
        for (Map<Path, String> texts : Arrays.asList(manifests, others)) {
            for (Map.Entry<Path, String> text : texts.entrySet()) {
                in.append(text.getKey()).append('\0').append(text.getValue()).append('\0');
            }
            in.append('\1');
        }
        if (files.getPaths() != null) {
            Set<Path> paths = new TreeSet<>(files.getPaths());
            paths.addAll(changed.keySet());
            for (Path path : paths) {
                in.append(path).append('\0');
            }
        }
        NodeResolutionResult marker = edited.getMarkers().findFirst(NodeResolutionResult.class).orElse(null);
        NodeRuntime runtime = edited.getMarkers().findFirst(NodeRuntime.class).orElse(null);
        in.append('\1').append(files.getPackageManager()).append('\0').append(files.isRunAtLockRoot())
                .append('\0').append(files.getReads().keySet()).append('\0')
                .append(marker == null ? null : marker.getPackageManager()).append('\0')
                .append(marker == null ? null : marker.getNpmrcConfigs()).append('\0');
        if (runtime != null) {
            in.append(runtime.getNodeVersion()).append('\0').append(runtime.getOs()).append('\0')
                    .append(runtime.getCpu()).append('\0').append(runtime.getLibc()).append('\0')
                    .append(runtime.getPackageManager()).append('\0').append(runtime.getPackageManagerVersion());
        }
        String key = NodeDependencyScan.digest(in.toString());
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

    // the lock's packages a manifest's marker is relinked into, parsed once for all the manifests the lock installs
    private PackageJsonHelper.@Nullable Resolved resolved(Json.Document after,
                                                          LockFileRegeneration.@Nullable Result result,
                                                          @Nullable PackageManager installs) {
        PackageJsonHelper.Resolved resolved = PackageJsonHelper.resolved(PackageJsonHelper.refreshMarker(after),
                result, installs);
        if (resolved == null) {
            return null;
        }
        for (Regeneration other : regenerations.values()) {
            if (other.result == result && other.resolved != null) {
                return other.resolved;
            }
        }
        return resolved;
    }

    // a lock beside the regenerated one that its package manager reads and rewrites (npm's yarn.lock), which is not in
    // hand while the regenerated one is
    private @Nullable Path unreadBeside(Path lock, NodeDependencyScan.ProjectFiles files) {
        LockFileRegeneration regeneration = LockFileRegeneration.forPackageManager(files.getPackageManager());
        if (regeneration == null) {
            return null;
        }
        for (Path other : scan.locks.keySet()) {
            if (!other.equals(lock) && Objects.equals(other.getParent(), lock.getParent()) &&
                regeneration.writesBesideLock(String.valueOf(other.getFileName())) &&
                !files.getPackageManagerFiles().containsKey(other) && !files.getReads().containsKey(other)) {
                return other;
            }
        }
        return null;
    }

    // the lock as in hand at its visit this cycle, else as scanned
    private String lockDigest(Path lock) {
        String at = visitedLocks.get(lock);
        NodeDependencyScan.LockFacts scanned = scan.locks.get(lock);
        return at != null ? at : scanned == null ? "" : scanned.getDigest();
    }

    // the verdict an earlier cycle's visit of the lock made on importer's edit, from the same inputs
    private static @Nullable Verdict verdict(ExecutionContext ctx, Path importer, String inputs) {
        Verdicts verdicts = ctx.getMessage(VERDICTS);
        Verdict verdict = verdicts == null ? null : verdicts.byInputs.get(importer + "\0" + inputs);
        return verdict != null && verdict.cycle < cycle(ctx) ? verdict : null;
    }

    private Set<Path> installedByOtherLocks(Path lock) {
        return installedByOtherLocks.computeIfAbsent(lock, k -> NodeDependencyScan.installedByOtherLocks(scan, k));
    }

    // a digest of what a regeneration reads, which every importer's regeneration is asked for again and again: the
    // texts written out from facts are new strings each time, so keeping them would copy every manifest per importer
    // each file is read with this cycle's edit, so an edit that lands between cycles leaves the digest as it was
    private static String inputs(PackageJsonFacts before, PackageJsonFacts after,
                                 NodeDependencyScan.ProjectFiles files, Map<Path, String> edited,
                                 @Nullable String lock, Set<Path> locks, Set<Path> decidedElsewhere) {
        StringBuilder in = new StringBuilder();
        in.append(before.toJson()).append('\0').append(after.toJson()).append('\0');
        Map<Path, String> read = new TreeMap<>();
        for (Map<Path, String> texts : Arrays.asList(files.getManifests(), files.getPackageManagerFiles())) {
            for (Map.Entry<Path, String> text : texts.entrySet()) {
                if (!locks.contains(text.getKey())) {
                    read.put(text.getKey(), text.getValue());
                }
            }
        }
        read.putAll(edited);
        // another lock decides those manifests' edits, perhaps in a later cycle than this lock's verdict
        read.keySet().removeAll(decidedElsewhere);
        for (Map.Entry<Path, String> text : read.entrySet()) {
            in.append(text.getKey()).append('\0').append(text.getValue()).append('\0');
        }
        in.append('\1');
        if (files.getPaths() != null) {
            for (Path path : new TreeSet<>(files.getPaths())) {
                in.append(path).append('\0');
            }
        }
        in.append('\1').append(files.getPackageManager()).append('\0').append(files.isRunAtLockRoot()).append('\0')
                .append(lock == null ? "\2" : lock);
        return NodeDependencyScan.digest(in.toString());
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
        if (file != null && !file.bun) {
            NodeCatalogs output = output(file, current(ctx, file));
            String base = base(ctx, file);
            if (output != null && !output.print().equals(base)) {
                edited.put(file.path, output.print());
            }
        }
        return edited;
    }

    // the text before this recipe of a file the recipes edit, for what a regeneration reads; null for the scanned one
    private @Nullable String beforeText(ExecutionContext ctx, Path path) {
        if (captured(path) != null) {
            return requireNonNull(before(ctx, path)).toJson();
        }
        ManagedFile file = managed.get(path);
        if (file != null) {
            return base(ctx, file);
        }
        if (path.equals(inHandPath)) {
            return inHand;
        }
        String at = visited.get(path);
        if (at != null) {
            return at;
        }
        String yaml = yamlFiles.get(path);
        return yaml == null ? null : PackageJsonHelper.editedBefore(ctx, this, path, yaml);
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

    // a revision of a manifest, its facts: the document being visited, else the facts parsed again with what was kept
    // of that revision's markers
    private Json.@Nullable Document document(Path packageJson, PackageJsonFacts facts) {
        if (visiting != null && packageJson.equals(visiting.getSourcePath())) {
            return visiting instanceof Json.Document ? (Json.Document) visiting : null;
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
    private String base(ExecutionContext ctx, ManagedFile file) {
        if (file.bun) {
            file.rebase(requireNonNull(before(ctx, file.path)).toJson());
        } else {
            String at = visited.get(file.path);
            file.rebase(at != null ? PackageJsonHelper.waitingBefore(ctx, this, file.path, at) :
                    PackageJsonHelper.editedBefore(ctx, this, file.path, file.scanned));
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
        Map<PackageJsonFacts, PackageJsonFacts> revisions = editedManifests.computeIfAbsent(path, k -> new HashMap<>());
        PackageJsonFacts known = revisions.get(facts);
        if (known != null) {
            return known;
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
        revisions.put(facts, edited);
        return edited;
    }

    private void failure(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
        if (!failed.add(packageJson)) {
            return;
        }
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        // the same row again in a later cycle, from a file visited again, is written once
        if (deferrals != null && !deferrals.rows.computeIfAbsent(rows.table(), k -> new HashSet<>())
                .add(packageJson + "\0" + failure.getDetail())) {
            return;
        }
        if (cycle(ctx) > 1 && deferrals != null && deferrals.awaited.containsKey(packageJson)) {
            // first known in this cycle, as its lock's visit tried it silently in the last; a data table keeps rows
            // of the first cycle only
            if (deferrals.reported.add(packageJson)) {
                rows.failureAtEndOfRun(ctx, packageJson, failure);
            }
            return;
        }
        rows.failure(ctx, packageJson, failure);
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
            String yaml = yamlFiles.get(path);
            NodeDependencyScan.Manifest root = yaml == null ? captured(path) : null;
            Function<String, @Nullable SourceFile> parse = root != null ? root::parse :
                    text -> PackageJsonHelper.parseYaml(path, text);
            String scanned = yaml != null ? yaml : root == null ? null : root.getFacts().toJson();
            SourceFile document = scanned == null ? null : parse.apply(scanned);
            String rootManifest = rootBeside(path);
            NodeCatalogs catalogs = document == null ? null : NodeCatalogs.read(pm, document, rootManifest);
            managed.put(path, catalogs == null ? null : new ManagedFile(catalogs, parse, rootManifest, false));
        }
        return managed.get(path);
    }

    // the package.json beside a package-manager file, as scanned, which names the release that writes the file
    private @Nullable String rootBeside(Path file) {
        NodeDependencyScan.Manifest root = captured(file.resolveSibling("package.json"));
        return root == null ? null : root.getFacts().toJson();
    }

    // a file beside the manifest the host does not hold, which the decision's edits create
    private @Nullable ManagedFile created(ExecutionContext ctx, Path packageJson, String name) {
        Path path = packageJson.resolveSibling(name);
        ManagedFile file = managed.get(path);
        if (file == null && !scan.paths.contains(path)) {
            SourceFile empty = YamlParser.builder().build().parse(ctx, "").findFirst().orElse(null);
            ManifestRules rules = writes(name);
            String rootManifest = rootBeside(path);
            NodeCatalogs catalogs = empty == null || rules == null ? null :
                    NodeCatalogs.read(rules, empty.withSourcePath(path), rootManifest);
            if (catalogs != null) {
                file = new ManagedFile(catalogs, text -> PackageJsonHelper.parseYaml(path, text), rootManifest, true);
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
                    yamlFiles.containsKey(candidate) || managed.get(candidate) != null) {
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
    public interface Rows {
        void failure(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure);

        /**
         * A failure reported once the run's cycles are over, which a data table admitting rows only from the first
         * cycle would drop.
         */
        default void failureAtEndOfRun(ExecutionContext ctx, Path packageJson, LockFileRegeneration.Failure failure) {
            failure(ctx, packageJson, failure);
        }

        void declined(ExecutionContext ctx, Path path, String reason);

        /**
         * What the rows are written to, which outlives a cycle.
         */
        default Object table() {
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

        // the manifest's facts and its package-manager file's text decided from, and what was kept of the manifest's
        // markers
        private final PackageJsonFacts facts;
        private final @Nullable String base;
        private final NodeDependencyScan.Manifest revision;

        private @Nullable Function<Json.Document, Json.Document> manifestEdit;
        private @Nullable Map<String, Map<String, String>> declared;
        private final List<UnaryOperator<NodeCatalogs>> fileEdits = new ArrayList<>();
        private final Set<String> warnings = new LinkedHashSet<>();
        private @Nullable String description;
        private boolean withdrawn;

        private Decision(NodeDependencyEdits acc, Path path, Json.@Nullable Document manifest,
                         PackageJsonFacts facts, @Nullable String base, NodeDependencyScan.Manifest revision) {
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
                acc.rows.declined(ctx, path, reason);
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
            if (acc.inserted.add(row)) {
                table.insertRow(ctx, row);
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

    // what a regeneration read, and its result
    private static final class Regeneration {
        final String inputs;
        // without the lock's text once its visit is over
        LockFileRegeneration.@Nullable Result result;
        final Set<Path> readFiles;

        // whether the edits make the lock change; and, when they do, whether no verdict on them is in hand yet
        final boolean needed;
        final boolean unknown;
        // whether it was made from the lock in hand
        final boolean inHand;
        PackageJsonHelper.@Nullable Resolved resolved;

        // the package-manager files it read, as edited
        final Map<Path, String> packageManagerFiles;

        // the package manager that installs the manifest where its marker names another; null for the marker's
        final @Nullable PackageManager installs;

        Regeneration(String inputs, LockFileRegeneration.@Nullable Result result,
                     @Nullable PackageManager installs, Set<Path> readFiles,
                     Map<Path, String> packageManagerFiles, boolean needed, boolean unknown, boolean inHand,
                     PackageJsonHelper.@Nullable Resolved resolved) {
            this.inputs = inputs;
            this.needed = needed;
            this.unknown = unknown;
            this.inHand = inHand;
            this.resolved = resolved;
            this.result = result;
            this.installs = installs;
            this.readFiles = readFiles;
            this.packageManagerFiles = packageManagerFiles;
        }
    }

    // a package-manager file the decisions edit (pnpm-workspace.yaml, .yarnrc.yml, or Bun's root manifest), as
    // scanned or created, its revision before this recipe, and the edits decided on it in decision order; the
    // catalogs of a revision hold its tree, so they are kept only while memory allows and read again from its text
    private static final class ManagedFile {
        final Path path;
        final String scanned;
        final boolean created;
        final boolean bun;
        final ManifestRules rules;
        final @Nullable String rootManifest;
        final List<UnaryOperator<NodeCatalogs>> ops = new ArrayList<>();
        String base;
        int applied;

        // a revision's text parsed as the host parsed the file
        final Function<String, @Nullable SourceFile> parse;

        Reference<@Nullable NodeCatalogs> scannedCatalogs;
        Reference<@Nullable NodeCatalogs> baseCatalogs;
        Reference<@Nullable NodeCatalogs> current;

        @Nullable
        String editedFrom;

        int editedAt = -1;

        @Nullable
        String edited;

        ManagedFile(NodeCatalogs catalogs, Function<String, @Nullable SourceFile> parse,
                    @Nullable String rootManifest, boolean created) {
            this.path = catalogs.getPath();
            this.scanned = catalogs.print();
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
                catalogs = requireNonNull(NodeCatalogs.read(rules, requireNonNull(parse.apply(scanned)),
                        rootManifest));
                scannedCatalogs = new SoftReference<>(catalogs);
            }
            return catalogs;
        }

        // a revision another recipe may have read as plain text
        NodeCatalogs read(SourceFile revision) {
            NodeCatalogs catalogs = scanned();
            return catalogs.reread(revision.getClass() == catalogs.getDocument().getClass() ? revision :
                    PackageJsonHelper.reparseLock(catalogs.getDocument(), PackageJsonHelper.printed(revision)));
        }

        NodeCatalogs read(String revision) {
            NodeCatalogs at = revision.equals(base) ? baseCatalogs.get() : null;
            if (at != null) {
                return at;
            }
            NodeCatalogs catalogs = scanned();
            if (revision.equals(scanned)) {
                return catalogs;
            }
            SourceFile document = parse.apply(revision);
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

        void rebase(String before) {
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
