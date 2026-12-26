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
package org.openrewrite.python.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.json.tree.Json;
import org.openrewrite.marker.Markup;
import org.openrewrite.python.internal.LockFileRegeneration.Failure;
import org.openrewrite.python.internal.LockFileRegeneration.Kind;
import org.openrewrite.python.internal.LockFileRegeneration.Reason;
import org.openrewrite.python.internal.LockFileRegeneration.Result;
import org.openrewrite.python.internal.PythonResolutionLinker.UnlinkedPackage;
import org.openrewrite.python.marker.PythonResolutionResult;
import org.openrewrite.python.marker.PythonResolutionResult.PackageManager;
import org.openrewrite.python.table.PythonDependencyEditsDeclined;
import org.openrewrite.python.table.PythonLockRegenerationFailures;
import org.openrewrite.python.trait.PythonDependencyFile;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static java.util.Objects.requireNonNull;

/**
 * The dependency recipes' one engine: it edits each manifest in hand and regenerates its lock from the lock in hand,
 * as one change. Between files it keeps {@link ManifestFacts}, never a file's text or tree.
 * <p>
 * A lock visited before its manifest is regenerated at its visit, and the manifest is edited
 * only if that succeeded. A manifest visited before its lock is left alone until the lock's visit has
 * tried the edit; the next cycle then writes both.
 */
public final class PythonDependencyEdits {

    private static final String DEFERRED = "org.openrewrite.python.dependencyEditsDeferred";
    private static final String CYCLE = "org.openrewrite.python.dependencyEditsInCycle";
    private static final String FAILED = "lock regeneration failed; dependency edits were not made: ";

    private final Recipe recipe;
    private final Rows rows;
    private final @Nullable Decider decider;
    /**
     * Whether the decider is asked about every file that lists requirements, and only once everything is scanned.
     */
    private final boolean everyFile;
    private final PythonDependencyFile.Matcher matcher;
    private final Map<Path, Project> projects = new HashMap<>();

    public PythonDependencyEdits(Recipe recipe, Rows rows, Decider decider) {
        this(recipe, rows, decider, false);
    }

    private PythonDependencyEdits(Recipe recipe, Rows rows, @Nullable Decider decider, boolean everyFile) {
        this.recipe = recipe;
        this.rows = rows;
        this.decider = decider;
        this.everyFile = everyFile;
        this.matcher = everyFile ? new PythonDependencyFile.Matcher().everyFile() : new PythonDependencyFile.Matcher();
    }

    /**
     * Edits of a migration, whose decider goes by what the project's sources use. It is asked once everything is
     * scanned, and about every file that lists requirements: also a nested or unresolved one, setup.py, setup.cfg and
     * tox.ini.
     */
    public static PythonDependencyEdits ofMigration(Recipe recipe, Rows rows, Decider decider) {
        return new PythonDependencyEdits(recipe, rows, decider, true);
    }

    /**
     * Make no edit, and regenerate each lock for what earlier recipes changed in its manifest without regenerating it.
     */
    public static PythonDependencyEdits ofEarlierRecipes(Recipe recipe, PythonLockRegenerationFailures failures) {
        return new PythonDependencyEdits(recipe, new Rows() {
            @Override
            public void failure(ExecutionContext ctx, Path manifest, Failure failure) {
                insert(ctx, failures, LockFileRegeneration.failureRow(manifest, failure, null));
            }

            @Override
            public void declined(ExecutionContext ctx, Path manifest, String reason) {
                // there is no edit to decline
            }
        }, null, false);
    }

    /**
     * Decides one manifest's edit, by calling {@link Decision#editManifest} or {@link Decision#decline} or neither.
     */
    @FunctionalInterface
    public interface Decider {
        void decide(Decision decision);
    }

    public static final class Decision {
        private final PythonDependencyFile manifest;

        /**
         * Whether the lock of the manifest's package manager is beside it.
         */
        private final boolean locked;
        private @Nullable UnaryOperator<PythonDependencyFile> edit;
        private @Nullable String declined;
        private @Nullable String unchanged;
        private @Nullable String onlyIfLocked;
        private boolean evenIfNotLocked;

        private Decision(PythonDependencyFile manifest, boolean locked) {
            this.manifest = manifest;
            this.locked = locked;
        }

        /**
         * The manifest as the recipes before this one leave it. When its lock is in hand and it is not, this is a
         * document with only the values {@link ManifestFacts} keeps.
         */
        public PythonDependencyFile getManifest() {
            return manifest;
        }

        /**
         * @param edit applied to this manifest and again to the file in hand, so it must not hold either
         */
        public void editManifest(UnaryOperator<PythonDependencyFile> edit) {
            this.edit = edit;
        }

        /**
         * @param declined why a manifest the edit does not change is left as it is
         */
        public void editManifest(UnaryOperator<PythonDependencyFile> edit, @Nullable String declined) {
            editManifest(edit);
            this.unchanged = declined;
        }

        /**
         * Make the edit only if the lock turns out to hold {@code packageName}, for a manifest whose marker resolves nothing.
         * A lock that can't be read fails the edit, which reports why.
         */
        public void editManifestIfLocked(String packageName, UnaryOperator<PythonDependencyFile> edit) {
            if (locked) {
                editManifest(edit);
                this.onlyIfLocked = packageName;
            }
        }

        /**
         * Make the edit even if the lock can't follow it, for a migration whose sources need it already. The lock is
         * then marked as out of step, and a row says why.
         */
        public void editManifestEvenIfNotLocked(UnaryOperator<PythonDependencyFile> edit) {
            editManifest(edit);
            this.evenIfNotLocked = true;
        }

        /**
         * @param reason why the manifest is left as it is, or null when there is nothing to say
         */
        public void decline(@Nullable String reason) {
            this.declined = reason;
        }

        /**
         * As {@link #editManifest(UnaryOperator, String)}, but declined for the constraint where that is all that
         * keeps the manifest from being edited.
         *
         * @param edit takes the constraint to write
         */
        public void editManifest(String constraint, BiFunction<PythonDependencyFile, String, PythonDependencyFile> edit,
                                 @Nullable String declined) {
            this.edit = m -> edit.apply(m, constraint);
            this.unchanged = declined;
            if (PyProjectHelper.normalizeVersionConstraint(constraint) == null && apply(this.edit, manifest) == null &&
                apply(m -> edit.apply(m, ""), manifest) != null) {
                this.edit = null;
                this.unchanged = null;
                decline("it can't declare the constraint " + constraint + ", which no single PEP 440 specifier set says");
            }
        }

        private @Nullable SourceFile edited() {
            SourceFile edited = edit == null ? null : apply(edit, manifest);
            if (edited == null && unchanged != null && manifest.getTree() instanceof Toml.Document) {
                declined = unchanged;
            }
            return edited;
        }
    }

    /**
     * The rows a recipe writes: a failed regeneration and a declined edit.
     */
    public interface Rows {
        void failure(ExecutionContext ctx, Path manifest, Failure failure);

        void declined(ExecutionContext ctx, Path manifest, String reason);
    }

    /**
     * @param packageName names a failure or declined edit that names no package itself
     */
    public static Rows rows(PythonLockRegenerationFailures failures, PythonDependencyEditsDeclined declines,
                            String packageName) {
        return new Rows() {
            @Override
            public void failure(ExecutionContext ctx, Path manifest, Failure failure) {
                insert(ctx, failures, LockFileRegeneration.failureRow(manifest, failure, packageName));
            }

            @Override
            public void declined(ExecutionContext ctx, Path manifest, String reason) {
                insert(ctx, declines, new PythonDependencyEditsDeclined.Row(manifest.toString(), packageName, reason));
            }
        };
    }

    // DataTable.insertRow drops rows after the first cycle, which is when a deferred edit is made or found to fail
    private static <Row> void insert(ExecutionContext ctx, DataTable<Row> table, Row row) {
        DataTableExecutionContextView.view(ctx).getDataTableStore().insertRow(table, ctx, row);
    }

    /**
     * A manifest and its locks, as scanned and as visited so far this cycle.
     */
    private static final class Project {
        /**
         * Each lock file beside the manifest, by name, and whether it is visited first.
         */
        final Map<String, Boolean> locks = new HashMap<>();
        boolean scanned;
        @Nullable ManifestFacts facts;

        /**
         * Whether the package manager was settled by the locks found, not by the manifest, so no edit is decided for it yet.
         */
        boolean undecided;

        /**
         * Several locks, none of them of the package manager the manifest names.
         */
        boolean ambiguous;

        /**
         * The edit of the manifest as scanned, or as visited when it is visited first.
         */
        @Nullable Edit edit;
        @Nullable Verdict verdict;
        @Nullable Edit written;

        /**
         * The manifest as this recipe found it, when it is visited before its lock. Later recipes may have changed it since.
         */
        @Nullable ManifestFacts visited;

        /**
         * What {@link #ofEarlierRecipes} last regenerated the lock for, whether or not it could.
         */
        @Nullable ManifestFacts regenerated;

        /**
         * Changed by a later recipe in an earlier cycle, after this run wrote its lock or put off doing so.
         */
        boolean changedSinceLocked;

        /**
         * A later recipe may have changed the manifest in an earlier cycle and left its marker as it was.
         */
        boolean staleMarker;
    }

    /**
     * What an edit changes the manifest's facts from and to.
     */
    @Value
    private static class Edit {
        ManifestFacts before;
        ManifestFacts after;
        UnaryOperator<PythonDependencyFile> edit;

        /**
         * The package the lock has to hold for the edit to be made, if any.
         */
        @Nullable String onlyIfLocked;
        boolean evenIfNotLocked;
    }

    /**
     * What regenerating the lock for an edit came to: the packages it resolves, or the failure.
     */
    @Value
    private static class Verdict {
        Edit edit;
        @Nullable List<UnlinkedPackage> resolved;
        @Nullable Failure failure;
    }

    /**
     * An edit of a recipe, across the cycles of a run.
     */
    @Value
    private static class Key {
        Recipe recipe;
        Path manifest;
    }

    /**
     * Kept for the whole run: the verdicts the next cycle acts on, and what is still waiting for one.
     */
    private static final class Deferrals {
        int cycle;

        /**
         * The manifests of the edits left to the next cycle by this one.
         */
        final Set<Path> manifests = new HashSet<>();
        final Map<Key, Verdict> verdicts = new HashMap<>();
        final Map<Key, Pending> pending = new LinkedHashMap<>();

        /**
         * Every edit left to a next cycle so far in the run.
         */
        final Set<Key> left = new HashSet<>();
    }

    @Value
    private static class Pending {
        Rows rows;
        String why;

        /**
         * The edit is made and only the lock is left.
         */
        boolean made;
    }

    /**
     * What the recipes before this one in the cycle did to files not in hand.
     */
    private static final class InCycle {
        int cycle;
        final Map<Path, ManifestFacts> manifests = new HashMap<>();

        /**
         * Failures already reported in this run, since a later cycle finds the same one again.
         */
        final Map<Key, Failure> reported = new HashMap<>();

        /**
         * Edits a migration declined so far in the run.
         */
        final Set<Key> declined = new HashSet<>();

        /**
         * What each manifest declared when its lock was last in step with it: as first scanned in this run, or as a
         * recipe last wrote the lock for. A lock behind more than this was stale before the run.
         */
        final Map<Path, ManifestFacts> locked = new HashMap<>();

        /**
         * Manifests edited after their lock was written, whose lock the next cycle regenerates.
         */
        final Set<Path> behind = new HashSet<>();

        /**
         * Edits made with their lock so far in the run. A recipe that sets a value in every cycle can undo one.
         */
        final Set<Key> made = new HashSet<>();

        /**
         * Edits a later recipe undid. Making one again would only have it undone again, so the lock follows without it.
         * Also edits for a package that the lock turned out not to hold.
         */
        final Set<Key> undone = new HashSet<>();

        /**
         * Manifests whose lock was written so far in the run, and the recipe's rows to say so if it ends up behind.
         */
        final Map<Path, Rows> relocked = new HashMap<>();

        /**
         * Manifests that a recipe may still change, or have changed, after this cycle wrote their lock.
         */
        final Set<Path> unchecked = new HashSet<>();

        /**
         * Manifests whose lock this cycle wrote before visiting them, and whether they have been visited since. The visit
         * of any later file checks whether another recipe may have changed them.
         */
        final Map<Path, Boolean> toCheck = new HashMap<>();

        /**
         * The last file of the cycle, once everything is scanned.
         */
        @Nullable Path lastScanned;

        /**
         * What each manifest declared at the start of the cycle.
         */
        final Map<Path, ManifestFacts> scanned = new HashMap<>();

        /**
         * What each manifest declared and its lock was written for, at the start of each cycle after the first.
         */
        final Map<Path, Set<List<LockInputs<?>>>> states = new HashMap<>();

        /**
         * Manifests that began this cycle as they began an earlier one, so that more cycles would only repeat.
         */
        final Set<Path> repeating = new HashSet<>();

        /**
         * The recipes that change files only through this engine, by identity.
         */
        final Set<Recipe> dependencyRecipes = Collections.newSetFromMap(new IdentityHashMap<>());

        /**
         * The lock in hand as the recipes before this one would write it next cycle. Held only during that lock's visit.
         */
        @Nullable Tried tried;
    }

    @Value
    private static class Tried {
        Path lock;
        String content;
        ManifestFacts manifest;
    }

    public TreeVisitor<Tree, ExecutionContext> scanner() {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (tree instanceof SourceFile) {
                    scan(getCursor(), ctx);
                }
                return tree;
            }
        };
    }

    /**
     * Note what a dependency recipe's scan reads from the file at {@code cursor}.
     */
    public void scan(Cursor cursor, ExecutionContext ctx) {
        SourceFile sf = cursor.getValue();
        inCycle(ctx).lastScanned = sf.getSourcePath();
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (deferrals != null && deferrals.cycle < ctx.getCycle()) {
            // each is decided again from this cycle's files
            deferrals.pending.clear();
        }
        Path manifest = manifestOf(sf);
        if (manifest != null) {
            Project project = projects.computeIfAbsent(manifest, k -> new Project());
            project.locks.put(sf.getSourcePath().getFileName().toString(), !project.scanned);
            return;
        }
        PythonDependencyFile file = matcher.get(cursor).orElse(null);
        // the parser leaves some manifests without a marker, such as a Pipfile beside a pyproject.toml or a nested project
        boolean pipfile = sf.getSourcePath().endsWith("Pipfile");
        boolean unresolved = file == null && decider == null && (pipfile || sf.getSourcePath().endsWith("pyproject.toml"));
        if (sf instanceof Toml.Document && (file != null || unresolved)) {
            Project project = projects.computeIfAbsent(sf.getSourcePath(), k -> new Project());
            project.scanned = true;
            PackageManager packageManager = file != null ? file.getMarker().getPackageManager() :
                    pipfile ? PackageManager.Pipenv : null;
            if (LockFileRegeneration.forPackageManager(packageManager) != null) {
                project.facts = facts(sf, packageManager);
                project.edit = decider == null ? null : scanEdit(requireNonNull(file), project, ctx);
            } else if (packageManager == null && sf.getSourcePath().endsWith("pyproject.toml")) {
                // Poetry and uv need no table of their own; the locks still to be scanned say which it is
                project.facts = facts(sf, PackageManager.Uv);
                project.undecided = true;
                if (decider != null) {
                    scanEdit(requireNonNull(file), project, ctx);
                }
            }
            if (project.facts != null) {
                noteStart(project.facts, ctx);
            }
        }
    }

    private static void noteStart(ManifestFacts scanned, ExecutionContext ctx) {
        Path path = scanned.getPath();
        InCycle inCycle = inCycle(ctx);
        if (inCycle.scanned.putIfAbsent(path, scanned) != null) {
            return;
        }
        if (ctx.getCycle() <= 1) {
            inCycle.locked.putIfAbsent(path, scanned);
        } else if (!inCycle.states.computeIfAbsent(path, k -> new HashSet<>())
                .add(Arrays.asList(scanned.getInputs(), lockedFor(ctx, path, scanned).getInputs()))) {
            inCycle.repeating.add(path);
        }
    }

    /**
     * The edit of a manifest as this cycle finds it, unless a recipe after this one undid it in an earlier cycle.
     */
    private @Nullable Edit scanEdit(PythonDependencyFile file, Project project, ExecutionContext ctx) {
        ManifestFacts scanned = requireNonNull(project.facts);
        Path path = scanned.getPath();
        InCycle inCycle = inCycle(ctx);
        Key key = new Key(recipe, path);
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (inCycle.relocked.containsKey(path) || deferrals != null && deferrals.left.contains(key)) {
            project.staleMarker = true;
            project.changedSinceLocked = !sameInputs(lockedFor(ctx, path, scanned), scanned);
            file = fileOf(refreshed(file.getTree())).orElse(file);
        }
        if (everyFile) {
            return null;
        }
        Edit edit = edit(decide(file, project.locks.containsKey(lockName(scanned.getPackageManager()))), scanned);
        if (edit != null && inCycle.made.contains(key)) {
            inCycle.undone.add(key);
        }
        return inCycle.undone.contains(key) ? null : edit;
    }

    private static @Nullable Path manifestOf(SourceFile lock) {
        Path path = lock.getSourcePath();
        switch (path.getFileName().toString()) {
            case "uv.lock":
            case "poetry.lock":
            case "pdm.lock":
                return lock instanceof Toml.Document ? PyProjectHelper.correspondingPyprojectPath(path) : null;
            case "Pipfile.lock":
                return lock instanceof Json.Document ? PyProjectHelper.correspondingPipfilePath(path) : null;
            default:
                return null;
        }
    }

    private static @Nullable String lockName(@Nullable PackageManager packageManager) {
        if (packageManager == null) {
            return null;
        }
        switch (packageManager) {
            case Uv:
                return "uv.lock";
            case Poetry:
                return "poetry.lock";
            case Pdm:
                return "pdm.lock";
            case Pipenv:
                return "Pipfile.lock";
            default:
                return null;
        }
    }

    /**
     * Once everything is scanned, take the package manager from the lock beside the manifest where the manifest names
     * none or one whose lock is not there: {@code [tool.pdm.build]} only configures a build backend.
     */
    private static void settlePackageManager(@Nullable Project project) {
        if (project == null || project.facts == null || project.locks.isEmpty() ||
            !project.undecided && project.locks.containsKey(lockName(project.facts.getPackageManager()))) {
            return;
        }
        if (project.locks.size() > 1) {
            project.ambiguous = true;
            return;
        }
        PackageManager packageManager = packageManagerOf(project.locks.keySet().iterator().next());
        if (project.facts.getPackageManager() != packageManager) {
            project.facts = project.facts.withPackageManager(packageManager);
            project.edit = null;
            project.undecided = true;
        }
    }

    private static String whyAmbiguous(Project project) {
        return "it has " + String.join(" and ", new TreeSet<>(project.locks.keySet())) +
               " beside it, and does not say which its package manager keeps";
    }

    private static PackageManager packageManagerOf(String lock) {
        for (PackageManager packageManager : PackageManager.values()) {
            if (lock.equals(lockName(packageManager))) {
                return packageManager;
            }
        }
        throw new IllegalArgumentException(lock);
    }

    private static ManifestFacts facts(SourceFile manifest, @Nullable PackageManager packageManager) {
        return ManifestFacts.of((Toml.Document) manifest, requireNonNull(packageManager),
                requireNonNull(LockFileRegeneration.forPackageManager(packageManager)));
    }

    private Decision decide(PythonDependencyFile manifest, boolean locked) {
        Decision decision = new Decision(manifest, locked);
        requireNonNull(decider).decide(decision);
        return decision;
    }

    /**
     * Whether a migration still makes the edit an earlier cycle left to this one, now that its sources have changed.
     */
    private boolean isStillDecided(Edit left, PythonDependencyFile file, ManifestFacts at) {
        if (!everyFile) {
            return true;
        }
        Edit now = edit(decide(file, true), at);
        return now != null && sameInputs(now.after, left.after);
    }

    private static @Nullable Edit edit(Decision decision, ManifestFacts before) {
        SourceFile edited = decision.edited();
        return edited == null ? null :
                new Edit(before, facts(edited, before.getPackageManager()), requireNonNull(decision.edit), decision.onlyIfLocked, decision.evenIfNotLocked);
    }

    private static @Nullable SourceFile apply(UnaryOperator<PythonDependencyFile> edit, PythonDependencyFile manifest) {
        SourceFile edited = edit.apply(manifest).getTree();
        return edited == manifest.getTree() ? null : edited;
    }

    public TreeVisitor<Tree, ExecutionContext> visitor() {
        return visitor(manifest -> true);
    }

    /**
     * @param applies whether the recipe edits the project of a manifest, asked once everything is scanned
     */
    public TreeVisitor<Tree, ExecutionContext> visitor(Predicate<Path> applies) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree preVisit(Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sf = (SourceFile) tree;
                InCycle inCycle = inCycle(ctx);
                Recipe current = ctx.getCycleDetails().getCurrentRecipe();
                if (isThisRecipe(current)) {
                    inCycle.dependencyRecipes.add(current);
                }
                checkVisited(sf.getSourcePath(), ctx);
                if (inCycle.tried != null && !inCycle.tried.lock.equals(sf.getSourcePath())) {
                    inCycle.tried = null;
                }
                Path manifest = manifestOf(sf);
                if (manifest != null) {
                    Project project = projects.get(manifest);
                    settlePackageManager(project);
                    if (project == null || project.facts == null || project.ambiguous || !applies.test(manifest)) {
                        return sf;
                    }
                    String lock = requireNonNull(lockName(project.facts.getPackageManager()));
                    if (sf.getSourcePath().endsWith(lock)) {
                        return decider == null ? visitLockOfEdited(sf, manifest, project, ctx) : visitLock(sf, manifest, project, ctx);
                    }
                    if (ctx.getCycle() <= 1 && (project.edit != null || everyFile && editFacts(project.facts, "") != null)) {
                        rows.declined(ctx, manifest, sf.getSourcePath() + " was not updated, because " + lock +
                                                     " is the lock this project's package manager writes");
                    }
                    return sf;
                }
                if (decider == null) {
                    return visitEdited(sf, ctx);
                }
                PythonDependencyFile file = matcher.get(getCursor()).orElse(null);
                if (file == null || !applies.test(sf.getSourcePath())) {
                    return sf;
                }
                SourceFile edited = visitManifest(sf, file, ctx);
                // recipes that need what the parser resolved go by the marker
                return sf.getMarkers().findFirst(PythonResolutionResult.class).isPresent() ? edited :
                        edited.withMarkers(edited.getMarkers().removeByType(PythonResolutionResult.class));
            }
        };
    }

    private SourceFile visitManifest(SourceFile sf, PythonDependencyFile file, ExecutionContext ctx) {
        Path path = sf.getSourcePath();
        Project project = projects.get(path);
        settlePackageManager(project);
        if (project != null && project.ambiguous) {
            Decision decision = decide(file, true);
            SourceFile edited = decision.edited();
            if (edited == null) {
                return sf;
            }
            if (decision.evenIfNotLocked) {
                String why = whyAmbiguous(project);
                failed(ctx, path, cannotKnow(why));
                return warn(PyProjectHelper.refreshMarker(edited), notLocked(why));
            }
            if (ctx.getCycle() <= 1) {
                rows.declined(ctx, path, whyAmbiguous(project));
            }
            return sf;
        }
        PackageManager packageManager = file.getMarker().getPackageManager();
        if (project != null && project.facts != null && !project.locks.isEmpty() &&
            project.facts.getPackageManager() != packageManager) {
            // the recipe edits a manifest by what its package manager reads
            packageManager = project.facts.getPackageManager();
            file = fileOf(sf.withMarkers(sf.getMarkers().setByType(file.getMarker().withPackageManager(packageManager)))).orElse(file);
        }
        String lock = lockName(packageManager);
        Boolean lockFirst = project == null || lock == null ? null : project.locks.get(lock);
        if (lockFirst == null || project.facts == null) {
            Decision decision = decide(file, false);
            SourceFile edited = decision.edited();
            declined(ctx, path, decision);
            return edited == null ? sf : PyProjectHelper.refreshMarker(edited);
        }

        ManifestFacts at = facts(sf, project.facts.getPackageManager());
        if (project.staleMarker || !sameInputs(project.facts, at)) {
            // a recipe that edits the text alone leaves the marker as it was, and dependency recipes decide by the marker
            file = fileOf(refreshed(file.getTree())).orElse(file);
        }
        if (lockFirst && project.verdict != null) {
            return writeManifest(sf, file, at, project, project.verdict, ctx);
        }
        InCycle inCycle = inCycle(ctx);
        Key key = new Key(recipe, path);
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        Verdict tried = deferrals == null ? null : deferrals.verdicts.get(key);
        if (!lockFirst) {
            inCycle.manifests.put(path, at);
            project.visited = at;
        }
        if (inCycle.undone.contains(key)) {
            return sf;
        }
        if (!lockFirst) {
            if (tried != null && sameInputs(tried.edit.before, at) && isStillDecided(tried.edit, file, at)) {
                SourceFile out = writeManifest(sf, file, at, project, tried, ctx);
                if (tried.failure == null && out != sf) {
                    project.written = new Edit(at, facts(out, at.getPackageManager()), tried.edit.edit, null, false);
                    inCycle.manifests.put(path, project.written.after);
                }
                return out;
            }
        }

        Decision decision = decide(file, true);
        project.edit = edit(decision, at);
        declined(ctx, path, decision);
        if (everyFile && project.edit != null && sameInputs(project.edit.before, project.edit.after)) {
            // of requirements that no lock follows, such as those of a Hatch environment
            return refreshed(requireNonNull(apply(project.edit.edit, file)));
        }
        if (project.edit != null) {
            if (lockFirst && inCycle.made.contains(key)) {
                return writeAheadOfLock(requireNonNull(apply(project.edit.edit, file)), at, ctx);
            }
            defer(ctx, key, lockFirst ?
                    "an earlier recipe changed " + path + " after " + lock + " was visited" :
                    lock + " is visited after " + path);
        }
        return sf;
    }

    /**
     * Make the edit whose lock was regenerated, on the manifest in hand.
     */
    private SourceFile writeManifest(SourceFile sf, PythonDependencyFile file, ManifestFacts at, Project project,
                                     Verdict verdict, ExecutionContext ctx) {
        if (verdict.failure != null) {
            SourceFile notLocked = verdict.edit.evenIfNotLocked ? apply(verdict.edit.edit, file) : null;
            return notLocked != null ? warn(refreshed(notLocked), notLocked(verdict.failure.getDetail())) :
                    warn(sf, FAILED + verdict.failure.getDetail());
        }
        SourceFile edited = apply(verdict.edit.edit, file);
        boolean madeBefore = !inCycle(ctx).made.add(new Key(recipe, sf.getSourcePath()));
        if (edited == null && madeBefore) {
            // an edit the lock doesn't record, such as of [build-system], leaves the manifest looking as it was before
            return sf;
        }
        if (edited == null || !sameInputs(verdict.edit.after, facts(edited, at.getPackageManager()))) {
            if (project.verdict == verdict) {
                return writeAheadOfLock(edited == null ? sf : edited, at, ctx);
            }
            String why = lockName(at.getPackageManager()) + " was regenerated from other dependencies than " +
                         sf.getSourcePath() + " now declares";
            failed(ctx, sf.getSourcePath(), cannotKnow(why));
            return warn(sf, why);
        }
        return PyProjectHelper.withResolvedDependencies(PyProjectHelper.refreshMarker(edited),
                PythonResolutionLinker.buildGraph(requireNonNull(verdict.resolved)));
    }

    /**
     * Make the edit on a manifest that an earlier recipe changed since its lock's visit. The next cycle regenerates the
     * lock, unless this brings the manifest back to what the lock was written for.
     */
    private SourceFile writeAheadOfLock(SourceFile edited, ManifestFacts at, ExecutionContext ctx) {
        Path path = edited.getSourcePath();
        InCycle inCycle = inCycle(ctx);
        if (sameInputs(lockedFor(ctx, path, at), facts(edited, at.getPackageManager()))) {
            inCycle.behind.remove(path);
            Deferrals deferrals = ctx.getMessage(DEFERRED);
            if (deferrals != null) {
                deferrals.pending.entrySet().removeIf(e -> e.getKey().manifest.equals(path) && e.getValue().made);
            }
        } else {
            defer(ctx, new Key(recipe, path), "an earlier recipe changed " + path + " after " +
                    lockName(at.getPackageManager()) + " was visited", true);
            inCycle.behind.add(path);
        }
        return refreshed(edited);
    }

    private SourceFile visitLock(SourceFile sf, Path manifest, Project project, ExecutionContext ctx) {
        ManifestFacts scanned = requireNonNull(project.facts);
        boolean lockFirst = project.locks.get(sf.getSourcePath().getFileName().toString());
        InCycle inCycle = inCycle(ctx);
        if (project.written != null) {
            Result result = regenerate(project.written.before, project.written.after, print(sf), ctx);
            if (result.isSuccess()) {
                relocked(ctx, manifest, project.written.after);
                return write(sf, requireNonNull(result.getLockFileContent()));
            }
            // it succeeded last cycle, so the lock or the index has changed since
            Failure failure = requireNonNull(result.getFailure());
            failed(ctx, manifest, failure);
            return warn(sf, "lock regeneration failed: " + failure.getDetail());
        }

        Tried tried = inCycle.tried;
        ManifestFacts before = tried != null ? tried.manifest :
                project.visited != null ? project.visited : editedBefore(ctx, manifest, scanned);
        String content = tried != null ? tried.content : print(sf);
        Key key = new Key(recipe, manifest);
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        Verdict previous = deferrals == null ? null : deferrals.verdicts.get(key);
        if (previous != null && previous.failure != null && sameInputs(previous.edit.before, before)) {
            return warn(sf, whyNotWritten(previous));
        }
        SourceFile caughtUp = sf;
        if (inCycle.behind.remove(manifest)) {
            caughtUp = catchUp(sf, manifest, before, content, ctx);
            if (!sameInputs(lockedFor(ctx, manifest, before), before)) {
                return caughtUp;
            }
            content = print(caughtUp);
        }
        Edit edit = inCycle.undone.contains(key) ? null :
                !everyFile && !project.undecided && before.equals(project.edit == null ? scanned : project.edit.before) ? project.edit :
                editFacts(before, content);
        if (edit == null) {
            return project.changedSinceLocked && tried == null && !sameInputs(lockedFor(ctx, manifest, before), before) ?
                    catchUp(caughtUp, manifest, before, content, ctx) : caughtUp;
        }

        if (edit.onlyIfLocked != null && lacks(PyProjectHelper.parseResolvedDependencies(before.getPackageManager(), content), edit.onlyIfLocked)) {
            inCycle.undone.add(key);
            if (deferrals != null) {
                deferrals.pending.remove(key);
            }
            return caughtUp;
        }

        // a lock an earlier recipe tried is in step with this recipe's manifest, and with no other
        Result result = tried != null ? regenerateFrom(edit.before, edit.after, content, ctx) :
                regenerate(edit.before, edit.after, content, ctx);
        Verdict verdict = new Verdict(edit, result.isSuccess() ? PythonResolutionLinker.unlink(
                PyProjectHelper.parseResolvedDependencies(before.getPackageManager(),
                        requireNonNull(result.getLockFileContent()))) : null, result.getFailure());
        if (lockFirst) {
            project.verdict = verdict;
        } else {
            defer(ctx, key, sf.getSourcePath() + " is visited after " + manifest).verdicts.put(key, verdict);
        }
        if (!result.isSuccess()) {
            Failure failure = requireNonNull(result.getFailure());
            failed(ctx, manifest, failure);
            if (lockFirst) {
                return warn(caughtUp, whyNotWritten(verdict));
            }
            // both files are warned in the next cycle
            requireNonNull(ctx.<Deferrals>getMessage(DEFERRED)).pending.remove(key);
            return caughtUp;
        }
        if (lockFirst) {
            inCycle.manifests.put(manifest, edit.after);
            relocked(ctx, manifest, edit.after);
            return write(sf, requireNonNull(result.getLockFileContent()));
        }
        inCycle.tried = new Tried(sf.getSourcePath(), requireNonNull(result.getLockFileContent()), edit.after);
        return caughtUp;
    }

    private static String whyNotWritten(Verdict verdict) {
        String detail = requireNonNull(verdict.failure).getDetail();
        return verdict.edit.evenIfNotLocked ? notLocked(detail) : FAILED + detail;
    }

    private static String notLocked(String detail) {
        return "Could not regenerate the lock file (" + detail + "); re-run the package manager's lock command.";
    }

    /**
     * Whether a lock that could be read does not hold the package.
     */
    private static boolean lacks(List<PythonResolutionResult.ResolvedDependency> resolved, String packageName) {
        return !resolved.isEmpty() && resolved.stream().noneMatch(dependency ->
                PythonResolutionResult.normalizeName(dependency.getName()).equals(PythonResolutionResult.normalizeName(packageName)));
    }

    /**
     * Regenerate the lock for the manifest as other recipes left it.
     */
    private SourceFile catchUp(SourceFile lock, Path manifest, ManifestFacts now, String content, ExecutionContext ctx) {
        Result result = regenerate(now, now, content, ctx);
        if (!result.isSuccess()) {
            Failure failure = requireNonNull(result.getFailure());
            failed(ctx, manifest, failure);
            return warn(lock, "lock regeneration failed: " + failure.getDetail());
        }
        return writeFor(now, lock, content, requireNonNull(result.getLockFileContent()), ctx);
    }

    private SourceFile writeFor(ManifestFacts now, SourceFile lock, String content, String regenerated, ExecutionContext ctx) {
        if (regenerated.equals(content)) {
            inCycle(ctx).locked.put(now.getPath(), now);
            return lock;
        }
        relocked(ctx, now.getPath(), now);
        return write(lock, regenerated);
    }

    /**
     * Note a manifest that earlier recipes changed. A lock already visited is left to the next cycle.
     */
    private SourceFile visitEdited(SourceFile sf, ExecutionContext ctx) {
        Path path = sf.getSourcePath();
        Project project = projects.get(path);
        if (project == null || project.facts == null) {
            return sf;
        }
        settlePackageManager(project);
        String lock = requireNonNull(lockName(project.facts.getPackageManager()));
        Boolean lockFirst = project.locks.get(lock);
        ManifestFacts at = facts(sf, project.facts.getPackageManager());
        project.visited = at;
        if (project.locks.isEmpty() || sameInputs(lockedFor(ctx, path, project.facts), at) ||
            project.regenerated != null && sameInputs(project.regenerated, at)) {
            return sf;
        }
        if (project.ambiguous) {
            String why = whyAmbiguous(project);
            failed(ctx, path, cannotKnow(why));
            return warn(PyProjectHelper.refreshMarker(sf), "lock regeneration failed: " + why);
        }
        if (Boolean.TRUE.equals(lockFirst)) {
            defer(ctx, new Key(recipe, path), "an earlier recipe changed " + path + " after " + lock + " was visited");
        }
        return PyProjectHelper.refreshMarker(sf);
    }

    private SourceFile visitLockOfEdited(SourceFile sf, Path manifest, Project project, ExecutionContext ctx) {
        ManifestFacts scanned = requireNonNull(project.facts);
        ManifestFacts now = project.visited != null ? project.visited : editedBefore(ctx, manifest, scanned);
        if (sameInputs(lockedFor(ctx, manifest, scanned), now)) {
            return sf;
        }
        project.regenerated = now;
        String content = print(sf);
        // a recipe that regenerates the lock itself leaves it recording this manifest already, and then nothing changes
        Result result = regenerate(now, now, content, ctx);
        if (!result.isSuccess()) {
            Failure failure = requireNonNull(result.getFailure());
            failed(ctx, manifest, failure);
            return warn(sf, "lock regeneration failed; the lock still holds the previous dependencies: " + failure.getDetail());
        }
        return writeFor(now, sf, content, requireNonNull(result.getLockFileContent()), ctx);
    }

    private void relocked(ExecutionContext ctx, Path manifest, ManifestFacts now) {
        InCycle inCycle = inCycle(ctx);
        inCycle.locked.put(manifest, now);
        inCycle.relocked.put(manifest, rows);
        if (requireNonNull(projects.get(manifest)).visited != null) {
            check(manifest, ctx);
        } else if (ctx.getCycleDetails().getCurrentRecipe() == recipe && !manifest.equals(inCycle.lastScanned)) {
            inCycle.toCheck.put(manifest, false);
        } else {
            // a precondition around this recipe can keep it from the later files, or there are none
            inCycle.unchecked.add(manifest);
        }
    }

    private static void checkVisited(Path visiting, ExecutionContext ctx) {
        InCycle inCycle = inCycle(ctx);
        if (inCycle.toCheck.isEmpty()) {
            return;
        }
        for (Path manifest : new ArrayList<>(inCycle.toCheck.keySet())) {
            if (manifest.equals(visiting)) {
                inCycle.toCheck.put(manifest, true);
            } else if (inCycle.toCheck.get(manifest)) {
                inCycle.toCheck.remove(manifest);
                check(manifest, ctx);
                if (inCycle.unchecked.contains(manifest)) {
                    // counts as this recipe's change, so that needsAnotherCycle() is asked
                    ctx.putMessage(CYCLE, inCycle);
                }
            }
        }
    }

    /**
     * Once every recipe has visited a manifest in this cycle, it stays as its lock was written for, unless a recipe
     * outside this engine changed it.
     */
    private static void check(Path manifest, ExecutionContext ctx) {
        InCycle inCycle = inCycle(ctx);
        if (othersMadeChanges(ctx)) {
            inCycle.unchecked.add(manifest);
        } else {
            inCycle.scanned.put(manifest, requireNonNull(inCycle.locked.get(manifest)));
        }
    }

    /**
     * Whether {@code current} is this recipe, or a precondition around it. Any other recipe that runs this one's visitor
     * can change the manifest itself too.
     */
    private boolean isThisRecipe(@Nullable Recipe current) {
        while (current instanceof Recipe.DelegatingRecipe && current != recipe) {
            current = ((Recipe.DelegatingRecipe) current).getDelegate();
        }
        return current == recipe;
    }

    /**
     * Whether a recipe that can change files without this engine made a change so far in this cycle, to whichever file.
     */
    // deprecated for adding to it, and nothing else tells which recipes made changes
    @SuppressWarnings("deprecation")
    private static boolean othersMadeChanges(ExecutionContext ctx) {
        Set<Recipe> dependencyRecipes = inCycle(ctx).dependencyRecipes;
        for (Recipe recipe : ctx.getCycleDetails().getMadeChangesInThisCycle()) {
            if (!dependencyRecipes.contains(recipe)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The facts of {@code manifest} that its lock was last in step with.
     */
    private static ManifestFacts lockedFor(ExecutionContext ctx, Path manifest, ManifestFacts scanned) {
        ManifestFacts locked = inCycle(ctx).locked.getOrDefault(manifest, scanned);
        return locked.getPackageManager() == scanned.getPackageManager() ? locked :
                locked.withPackageManager(scanned.getPackageManager());
    }

    /**
     * The facts of {@code manifest} as the recipes before this one in the cycle leave it.
     */
    private static ManifestFacts editedBefore(ExecutionContext ctx, Path manifest, ManifestFacts scanned) {
        return inCycle(ctx).manifests.getOrDefault(manifest, scanned);
    }

    /**
     * Decide the edit of a manifest that is not in hand and that an earlier recipe changed since it was.
     */
    private @Nullable Edit editFacts(ManifestFacts before, String lockContent) {
        Toml.Document document = before.toDocument();
        PythonResolutionResult marker = document == null ? null : PyProjectHelper.createMarker(document);
        if (document == null || marker == null) {
            return null;
        }
        SourceFile manifest = PyProjectHelper.withResolvedDependencies(document.withMarkers(document.getMarkers()
                        .add(marker.withPackageManager(before.getPackageManager()))),
                PyProjectHelper.parseResolvedDependencies(before.getPackageManager(), lockContent));
        return fileOf(manifest).map(file -> edit(decide(file, true), before)).orElse(null);
    }

    private Optional<PythonDependencyFile> fileOf(SourceFile manifest) {
        return matcher.get(new Cursor(new Cursor(null, Cursor.ROOT_VALUE), manifest));
    }

    /**
     * The manifest with a marker for what it now declares, which keeps the packages its lock resolves.
     */
    private static SourceFile refreshed(SourceFile manifest) {
        return manifest.getMarkers().findFirst(PythonResolutionResult.class)
                .map(marker -> PyProjectHelper.withResolvedDependencies(PyProjectHelper.refreshMarker(manifest), marker.getResolvedDependencies()))
                .orElse(manifest);
    }

    /**
     * Regenerate the lock from the manifest it was last in step with, or from {@code before} where another recipe has
     * regenerated it since. A lock can't always tell the two apart: Poetry before 2.3 hashes no dependency groups.
     */
    private static Result regenerate(ManifestFacts before, ManifestFacts after, String lockContent, ExecutionContext ctx) {
        ManifestFacts locked = lockedFor(ctx, before.getPath(), before);
        if (!sameInputs(locked, before)) {
            Result sinceLocked = regenerateFrom(locked, after, lockContent, ctx);
            if (!isStale(sinceLocked)) {
                return sinceLocked;
            }
        }
        return regenerateFrom(before, after, lockContent, ctx);
    }

    private static Result regenerateFrom(ManifestFacts before, ManifestFacts after, String lockContent, ExecutionContext ctx) {
        return requireNonNull(LockFileRegeneration.forPackageManager(before.getPackageManager()))
                .regenerate(after.getInputs(), before.getInputs(), lockContent, ctx);
    }

    private static boolean isStale(Result result) {
        Failure failure = result.getFailure();
        return failure != null && failure.getKind() == Kind.PM_REJECTS && failure.getReason() == Reason.RESOLUTION_REQUIRED;
    }

    // without the warnings a recipe left on the file, which are not part of it
    private static String print(SourceFile file) {
        return file.printAll(new PrintOutputCapture<>(0, PrintOutputCapture.MarkerPrinter.SANITIZED));
    }

    private static SourceFile write(SourceFile lock, String content) {
        if (lock instanceof Toml.Document) {
            return PyProjectHelper.reparseToml((Toml.Document) lock, content);
        }
        return lock instanceof Json.Document ? PyProjectHelper.reparseJson((Json.Document) lock, content) : lock;
    }

    private static boolean sameInputs(ManifestFacts a, ManifestFacts b) {
        // inputs that can't be read fail alike, whatever else the manifest declares
        return a.getInputs().equals(b.getInputs()) &&
               (a.getInputs().getFailure() == null || a.lockedValues().equals(b.lockedValues()));
    }

    private void declined(ExecutionContext ctx, Path path, Decision decision) {
        // a migration can wait a cycle for its sources to change
        if (decision.declined != null &&
            (everyFile ? inCycle(ctx).declined.add(new Key(recipe, path)) : ctx.getCycle() <= 1)) {
            rows.declined(ctx, path, decision.declined);
        }
    }

    private void failed(ExecutionContext ctx, Path manifest, Failure failure) {
        // the detail can differ once later recipes have changed the lock
        Failure reported = inCycle(ctx).reported.put(new Key(recipe, manifest), failure);
        if (reported == null || reported.getKind() != failure.getKind() || reported.getReason() != failure.getReason() ||
            !Objects.equals(reported.getPackageName(), failure.getPackageName())) {
            rows.failure(ctx, manifest, failure);
        }
    }

    private static Failure cannotKnow(String why) {
        return new Failure(Kind.CANNOT_KNOW, Reason.RESOLUTION_REQUIRED, null, null, why);
    }

    private static SourceFile warn(SourceFile sf, String message) {
        for (Markup.Warn warn : sf.getMarkers().findAll(Markup.Warn.class)) {
            if (message.equals(warn.getMessage())) {
                return sf;
            }
        }
        return Markup.warn(sf, new RuntimeException(message));
    }

    private static InCycle inCycle(ExecutionContext ctx) {
        InCycle inCycle = ctx.computeMessageIfAbsent(CYCLE, k -> new InCycle());
        if (inCycle.cycle != ctx.getCycle()) {
            inCycle.cycle = ctx.getCycle();
            inCycle.manifests.clear();
            inCycle.unchecked.clear();
            inCycle.toCheck.clear();
            inCycle.repeating.clear();
            inCycle.scanned.clear();
            inCycle.dependencyRecipes.clear();
            inCycle.tried = null;
        }
        return inCycle;
    }

    /**
     * Leave an edit to the next cycle. The new message counts as the recipe's change, so the end of the cycle asks
     * {@link #needsAnotherCycle()} whether to run another.
     */
    private Deferrals defer(ExecutionContext ctx, Key key, String why) {
        return defer(ctx, key, why, false);
    }

    private Deferrals defer(ExecutionContext ctx, Key key, String why, boolean made) {
        Deferrals deferrals = ctx.computeMessageIfAbsent(DEFERRED, k -> new Deferrals());
        if (deferrals.cycle != ctx.getCycle()) {
            deferrals.cycle = ctx.getCycle();
            deferrals.manifests.clear();
        }
        deferrals.manifests.add(key.manifest);
        deferrals.pending.put(key, new Pending(rows, "the edit needs another recipe cycle, because " + why, made));
        deferrals.left.add(key);
        ctx.putMessage(DEFERRED, deferrals);
        return deferrals;
    }

    /**
     * Whether this recipe left its edit of the manifest to a later cycle. Sources that asked for the edit may have been
     * rewritten since.
     */
    public boolean leftEarlier(Path manifest) {
        ExecutionContext ctx = RecipeScheduler.currentContext();
        Deferrals deferrals = ctx == null ? null : ctx.getMessage(DEFERRED);
        return deferrals != null && deferrals.left.contains(new Key(recipe, manifest));
    }

    /**
     * Whether the cycle now running left an edit to the next one, or wrote a lock whose manifest a recipe outside this
     * engine may change after that. Nothing tells this recipe that one did, so the next cycle compares the two.
     */
    public static boolean needsAnotherCycle() {
        ExecutionContext ctx = RecipeScheduler.currentContext();
        InCycle inCycle = ctx == null ? null : ctx.getMessage(CYCLE);
        if (inCycle == null) {
            return false;
        }
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        return deferrals != null && deferrals.cycle == ctx.getCycle() && !inCycle.repeating.containsAll(deferrals.manifests) ||
               inCycle.cycle == ctx.getCycle() && !inCycle.repeating.containsAll(inCycle.unchecked);
    }

    /**
     * Report the edits left to a next cycle that the run ended before, and the locks it may have left behind.
     */
    public static void reportUnresolvedDeferrals(ExecutionContext ctx) {
        Deferrals deferrals = ctx.getMessage(DEFERRED);
        if (ctx.getMessage(CYCLE) != null) {
            reportLocksBehind(deferrals, ctx);
            // the context can outlive the run, and a later run's files can have the same paths
            ctx.pollMessage(CYCLE);
        }
        if (deferrals != null) {
            for (Map.Entry<Key, Pending> pending : deferrals.pending.entrySet()) {
                pending.getValue().rows.failure(ctx, pending.getKey().manifest, cannotKnow(pending.getValue().why));
            }
            deferrals.pending.clear();
            deferrals.verdicts.clear();
            deferrals.left.clear();
        }
    }

    /**
     * A lock is behind when its manifest began the last cycle declaring something else, unless only this engine changed
     * files in that cycle.
     */
    private static void reportLocksBehind(@Nullable Deferrals deferrals, ExecutionContext ctx) {
        InCycle inCycle = inCycle(ctx);
        if (!othersMadeChanges(ctx)) {
            return;
        }
        Set<Path> reported = new HashSet<>();
        for (Key key : inCycle.reported.keySet()) {
            reported.add(key.manifest);
        }
        if (deferrals != null) {
            for (Key key : deferrals.pending.keySet()) {
                reported.add(key.manifest);
            }
        }
        for (Map.Entry<Path, Rows> relocked : inCycle.relocked.entrySet()) {
            Path path = relocked.getKey();
            ManifestFacts scanned = inCycle.scanned.get(path);
            ManifestFacts locked = requireNonNull(inCycle.locked.get(path));
            if (scanned != null && !reported.contains(path) &&
                !sameInputs(scanned.getPackageManager() == locked.getPackageManager() ? scanned :
                        scanned.withPackageManager(locked.getPackageManager()), locked)) {
                relocked.getValue().failure(ctx, path, cannotKnow("the edit needs another recipe cycle, because another recipe " +
                        "may have changed " + path + " after " + lockName(locked.getPackageManager()) + " was written"));
            }
        }
    }
}
