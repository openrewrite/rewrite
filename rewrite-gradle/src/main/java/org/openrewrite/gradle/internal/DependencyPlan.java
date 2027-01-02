/*
 * Copyright 2026 the original author or authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * <p>
 * https://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.openrewrite.gradle.internal;

import lombok.AccessLevel;
import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.config.ScannedPreconditions.Applicability;
import org.openrewrite.gradle.IsBuildGradle;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleSettings;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.marker.Marker;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.DependencyExplain;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.scheduling.RecipeRunCycle;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.text.PlainText;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Supplier;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.Collections.singletonMap;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.internal.WrappedRecipes.editsWhatItScanned;

/**
 * What the upgrade recipes of this cycle will do to a Gradle build. An upgrade is superseded when a later recipe is
 * going to write a higher version.
 * <p>
 * {@link org.openrewrite.marketplace.RecipeClassLoader} loads this class from the host, so whatever recipes call here
 * must be public and take only types that come from the host too.
 */
public class DependencyPlan {
    public static final String DEPENDENCY = "Dependency";
    public static final String PLUGIN = "Plugin";
    public static final String WRAPPER = "Gradle wrapper";

    private static final String CURRENT = DependencyPlan.class.getName();
    private static final Integer AS_SCANNED = -1;
    // Gradle updates every lock if it isn't told which
    private static final Set<String> NOTHING = singleton("none:none");
    private static final String PROJECT_LOCKFILE = "gradle.lockfile";
    private static final String BUILDSCRIPT_LOCKFILE = "buildscript-gradle.lockfile";
    private static final String SETTINGS_LOCKFILE = "settings-gradle.lockfile";
    private static final Comparator<String> BY_VERSION = new LatestRelease(null)::compare;

    private final WeakReference<RecipeRunCycle<?>> cycle;

    private final Map<Coordinate, Set<Path>> declaredIn = new HashMap<>();
    private final Map<Coordinate, Set<String>> variablesOf = new HashMap<>();
    private final Map<String, Set<Path>> variableSetIn = new HashMap<>();

    private final NavigableMap<Integer, Set<Change>> upgrades = new TreeMap<>();
    private final NavigableMap<Integer, Set<Change>> renames = new TreeMap<>();
    private final Map<Change, Set<Path>> appliesTo = new IdentityHashMap<>();
    private final Map<Coordinate, NavigableSet<String>> passedOver = new HashMap<>();
    // What the recipe at each position wrote in place of each version the scan found
    private final Map<Coordinate, Map<@Nullable String, NavigableMap<Integer, Write>>> written = new HashMap<>();
    private final Set<DependencyExplain.Row> explained = new HashSet<>();
    private final Map<GroupArtifactVersion, Map<GroupArtifact, String>> managedByPlatform = new HashMap<>();
    private final Map<List<@Nullable Object>, Object> answers = new HashMap<>();

    private final Set<Path> lockfiles = new LinkedHashSet<>();
    private final WrittenNames writtenNames = new WrittenNames();
    // The directories of settings scripts, each the root of a build
    private final Set<Path> buildRoots = new HashSet<>();
    // The path of each project, by its build file
    private final Map<Path, String> projects = new LinkedHashMap<>();
    private final Set<Path> settingsScripts = new LinkedHashSet<>();
    // By a build's root and a project's path
    private final Map<List<Object>, List<Path>> buildFiles = new HashMap<>();
    private final NavigableMap<Integer, Editor> editors = new TreeMap<>();
    // The projects that each project of the build depends on, by its build file
    private final Map<Path, Set<String>> projectDependencies = new HashMap<>();
    private final Map<Path, Dependencies> dependencies = new HashMap<>();
    // What each project declares as scanned, then after each recipe that changes it
    private final Map<Path, NavigableMap<Integer, DeclaredProject>> states = new HashMap<>();
    // The positions of the recipes that change what a project brings into those that depend on it
    private final Map<Path, Set<Integer>> changesForOthers = new HashMap<>();
    // The build files that the lockfiles of projects were worked out from
    private final Set<Path> lockedFrom = new HashSet<>();
    // The text of each lockfile as scanned, then after each recipe
    private final Map<Path, NavigableMap<Integer, String>> lockfileTexts = new HashMap<>();
    // The modules that a build doesn't lock, by lockfile
    private final Map<Path, Set<String>> ignoredModules = new HashMap<>();
    // By the recipe's position and the build it edits, why it can't, by the build file to warn on
    private final Map<List<Object>, Map<Path, String>> lockingFailures = new HashMap<>();
    // Why what a recipe does to the project of a build file, or to the classpath of a script, isn't known, by position
    private final Map<Path, Map<Integer, String>> obstacles = new HashMap<>();
    private final Map<Path, Map<Integer, String>> classpathObstacles = new HashMap<>();
    private boolean lockfilesUpdated;
    private boolean workingOut;
    private @Nullable String unknown;
    private @Nullable String unknownClasspath;
    private @Nullable Path editing;
    private boolean settled;

    private DependencyPlan(RecipeRunCycle<?> cycle) {
        this.cycle = new WeakReference<>(cycle);
    }

    /**
     * @return The plan for the current cycle, or null outside a recipe run.
     */
    public static @Nullable DependencyPlan current(ExecutionContext ctx) {
        RecipeRunCycle<?> cycle = ctx.getMessage(ExecutionContext.CURRENT_CYCLE);
        if (cycle == null) {
            return null;
        }
        DependencyPlan[] holder = ctx.computeMessageIfAbsent(CURRENT, k -> new DependencyPlan[1]);
        if (holder[0] == null || holder[0].cycle.get() != cycle) {
            holder[0] = new DependencyPlan(cycle);
        }
        return holder[0];
    }

    /**
     * Ask a server that hosts Gradle something only once per cycle, however many recipes want to know. Each recipe
     * bundle asks for itself, since the answer can be of a class that it loads its own copy of.
     */
    @SuppressWarnings("unchecked")
    public static <T> T askOnce(String url, Supplier<T> ask, ExecutionContext ctx) {
        DependencyPlan plan = current(ctx);
        return plan == null ? ask.get() : (T) plan.answers.computeIfAbsent(Arrays.asList(url, ask.getClass().getClassLoader()), k -> ask.get());
    }

    /**
     * Say that a file declares a dependency or plugin.
     *
     * @param variable What its version is written as, if not as a literal.
     */
    public void declares(SourceFile file, String kind, GroupArtifact ga, @Nullable String variable) {
        if (!settled) {
            Coordinate coordinate = new Coordinate(kind, ga);
            declaredIn.computeIfAbsent(coordinate, k -> new LinkedHashSet<>()).add(file.getSourcePath());
            if (variable != null) {
                variablesOf.computeIfAbsent(coordinate, k -> new HashSet<>()).add(variable);
            }
        }
    }

    /**
     * Say that a file gives a variable its value.
     */
    public void setsVariable(SourceFile file, String variable) {
        if (!settled) {
            variableSetIn.computeIfAbsent(variable, k -> new LinkedHashSet<>()).add(file.getSourcePath());
        }
    }

    /**
     * Take note of a lockfile, or a script of a build that may have one. Call this for every file scanned by a recipe
     * that changes dependencies.
     *
     * @param editor What the recipe edits files with.
     */
    public void scanLocking(SourceFile file, Supplier<TreeVisitor<?, ExecutionContext>> editor) {
        RecipeRunCycle<?> c = cycle.get();
        if (c == null || settled) {
            return;
        }
        Recipe recipe = c.getCurrentRecipe();
        if (!editors.containsKey(c.getRecipePosition())) {
            editors.put(c.getRecipePosition(), new Editor(recipe, editor));
            if (recipe != null) {
                c.getPreconditions().or(recipe, new ChangedByLocking());
            }
        }
        writtenNames.scan(file);
        Path path = file.getSourcePath();
        if (file instanceof PlainText && isLockfile(path)) {
            lockfiles.add(path);
        } else if (path.endsWith("settings.gradle") || path.endsWith("settings.gradle.kts")) {
            buildRoots.add(directory(path));
            if (file.getMarkers().findFirst(GradleSettings.class).isPresent()) {
                settingsScripts.add(path);
            }
        } else if (!projects.containsKey(path) && file instanceof JavaSourceFile && new IsBuildGradle<Integer>(true).visit(file, 0) != file) {
            file.getMarkers().findFirst(GradleProject.class).ifPresent(project -> {
                projects.put(path, project.getPath());
                Set<String> dependsOn = DeclaredProject.projectDependencies(project);
                if (!dependsOn.isEmpty()) {
                    projectDependencies.put(path, dependsOn);
                }
            });
        }
    }

    public static boolean isLockfile(Path path) {
        return path.endsWith(PROJECT_LOCKFILE) || isOfClasspath(path);
    }

    /**
     * Whether a lockfile is that of a script's own classpath, rather than of a project.
     */
    private static boolean isOfClasspath(Path lockfile) {
        return lockfile.endsWith(BUILDSCRIPT_LOCKFILE) || lockfile.endsWith(SETTINGS_LOCKFILE);
    }

    /**
     * Whether the classpath of a build or settings script has a lockfile.
     */
    public boolean isClasspathLocked(Path script) {
        return lockfiles.contains(classpathLockfileBeside(script));
    }

    /**
     * Whether a file of the build writes the name of a dependency.
     */
    public boolean isWritten(String artifactId) {
        return writtenNames.contains(artifactId);
    }

    /**
     * The versions that the build sets for the tool that an artifact is part of, such as with {@code toolVersion}. One that
     * isn't written as text is empty.
     */
    public Set<String> getToolVersions(String artifactId) {
        return writtenNames.getToolVersions(artifactId);
    }

    /**
     * Whether the build fails for a configuration that it locks but that the lockfile doesn't have.
     */
    public boolean isLockingStrict() {
        return writtenNames.isLockingStrict();
    }

    /**
     * Work out how each recipe leaves the lockfiles, so that one can be visited before or after the build files. Call
     * this from {@code generate}. The first call does it for every recipe.
     */
    public void updateLockfiles(ExecutionContext ctx) {
        if (lockfilesUpdated || lockfiles.isEmpty()) {
            return;
        }
        lockfilesUpdated = true;
        settle();
        // The script that each lockfile is for
        Map<Path, Map<Path, Path>> byBuild = new LinkedHashMap<>();
        for (Set<Path> scripts : Arrays.asList(settingsScripts, projects.keySet())) {
            for (Path script : scripts) {
                for (Path lockfile : Arrays.asList(lockfileBeside(script), classpathLockfileBeside(script))) {
                    if (lockfiles.contains(lockfile) && (isOfClasspath(lockfile) || projects.containsKey(script))) {
                        byBuild.computeIfAbsent(outermostBuild(script), k -> new LinkedHashMap<>()).put(lockfile, script);
                    }
                }
            }
        }
        byBuild.forEach((build, locked) -> {
            for (Integer position : editors.keySet()) {
                Map<Path, String> failures = new LinkedHashMap<>();
                locked.forEach((lockfile, script) -> {
                    try {
                        lockfileAfter(lockfile, script, position, ctx);
                    } catch (RuntimeException | LinkageError e) {
                        failures.putIfAbsent(script, e.getMessage() == null ? e.toString() : e.getMessage());
                    }
                });
                if (!failures.isEmpty()) {
                    lockingFailures.put(Arrays.asList(position, build), failures);
                    // Later recipes edit the build files without this one's changes
                    states.keySet().removeIf(buildFile -> outermostBuild(buildFile).equals(build));
                    changesForOthers.keySet().removeIf(buildFile -> outermostBuild(buildFile).equals(build));
                    obstacles.keySet().removeIf(buildFile -> outermostBuild(buildFile).equals(build));
                    classpathObstacles.keySet().removeIf(script -> outermostBuild(script).equals(build));
                    for (Path lockfile : locked.keySet()) {
                        lockfileTexts.getOrDefault(lockfile, new TreeMap<>()).tailMap(position, true).clear();
                    }
                }
            }
        });
    }

    private boolean isLocked(Path buildFile) {
        return lockfiles.contains(lockfileBeside(buildFile));
    }

    private static Path lockfileBeside(Path buildFile) {
        return directory(buildFile).resolve(PROJECT_LOCKFILE);
    }

    private Path classpathLockfileBeside(Path script) {
        return directory(script).resolve(settingsScripts.contains(script) ? SETTINGS_LOCKFILE : BUILDSCRIPT_LOCKFILE);
    }

    /**
     * Warn on a script that the recipe running now leaves with other dependencies than its lockfiles were updated for, as
     * happens when a recipe that doesn't update lockfiles has changed it too.
     */
    private SourceFile checkLocking(SourceFile before, SourceFile after) {
        Path path = before.getSourcePath();
        boolean classpathLocked = isClasspathLocked(path);
        NavigableMap<Integer, DeclaredProject> declared = lockedFrom.contains(path) || classpathLocked ? states.get(path) : null;
        DeclaredProject is = declared == null || before == after && !declared.containsKey(position()) ? null : DeclaredProject.of(after);
        if (is == null) {
            return after;
        }
        DeclaredProject expected = declared.floorEntry(position()).getValue();
        if ((!lockedFrom.contains(path) || expected.declaresTheSame(is)) &&
                (!classpathLocked || expected.getClasspath().declaresTheSame(is.getClasspath()))) {
            return after;
        }
        return warnOnce(after, "The lockfile was not updated for every change to the dependencies. Run Gradle with --write-locks.");
    }

    /**
     * Another recipe, or an earlier cycle, can have given the same warning. What follows the first line can differ, such as
     * how each repository failed.
     */
    private static SourceFile warnOnce(SourceFile file, String warning) {
        String firstLine = warning.split("\n", 2)[0];
        return file.getMarkers().findAll(Markup.Warn.class).stream().anyMatch(w -> firstLine.equals(w.getMessage().split("\n", 2)[0])) ? file :
                Markup.warn(file, new IllegalStateException(warning));
    }

    /**
     * @param script The build or settings script that the lockfile is for.
     * @return The text of a lockfile as the recipes up to a position leave it.
     * @throws RuntimeException If it can't be updated for what one of them changes.
     */
    private String lockfileAfter(Path lockfile, Path script, int position, ExecutionContext ctx) {
        NavigableMap<Integer, String> texts = lockfileTexts.computeIfAbsent(lockfile, k -> new TreeMap<>());
        if (texts.isEmpty()) {
            texts.put(AS_SCANNED, read(lockfile).printAll());
        }
        // Working out a later edit can need the lockfile after an earlier one
        Map<String, DeclaredProject> scanned = lockedAt(lockfile, script, AS_SCANNED, ctx);
        if (!isOfClasspath(lockfile)) {
            lockedFrom.addAll(withDependencies(script));
        }
        for (Integer next : editors.headMap(position, true).keySet()) {
            if (!texts.containsKey(next)) {
                texts.put(next, updateLockfile(lockfile, script, next, texts.lowerEntry(next).getValue(), scanned, ctx));
            }
        }
        return texts.floorEntry(position).getValue();
    }

    /**
     * What a lockfile locks: the classpath of a script, or a project, first, and the projects it depends on.
     */
    private Map<String, DeclaredProject> lockedAt(Path lockfile, Path script, int position, ExecutionContext ctx) {
        if (!isOfClasspath(lockfile)) {
            return projectsAt(script, position, ctx);
        }
        DeclaredProject classpath = declaredAfterEachRecipe(script, ctx).floorEntry(position).getValue().getClasspath();
        return singletonMap(classpath.getPath(), classpath);
    }

    private String updateLockfile(Path path, Path script, int position, String lockfile, Map<String, DeclaredProject> scanned, ExecutionContext ctx) {
        if (lockingFailures.containsKey(Arrays.<Object>asList(position, outermostBuild(script)))) {
            return lockfile;
        }
        boolean ofClasspath = isOfClasspath(path);
        for (Path file : ofClasspath ? singletonList(script) : withDependencies(script)) {
            String obstacle = (ofClasspath ? classpathObstacles : obstacles).getOrDefault(file, emptyMap()).get(position);
            if (obstacle != null) {
                throw new IllegalStateException(obstacle);
            }
        }
        if (!states.get(script).containsKey(position) && (ofClasspath || !dependencyChanges(script, position, ctx))) {
            return lockfile;
        }
        Map<String, DeclaredProject> before = lockedAt(path, script, position - 1, ctx);
        Map<String, DeclaredProject> after = lockedAt(path, script, position, ctx);
        if (ofClasspath && !after.values().iterator().next().hasDependencies()) {
            // Gradle doesn't resolve an empty classpath, and leaves its lockfile as it was
            return lockfile;
        }
        Set<String> changed = changedModules(before, after);
        Set<String> added = addedConfigurations(before, after, lockfile);
        Set<String> missing = ofClasspath ? emptySet() : dependenciesOf(script).getMissing();
        if (changed.isEmpty() && added.isEmpty() &&
                before.values().iterator().next().getAttributes().equals(after.values().iterator().next().getAttributes())) {
            return lockfile;
        } else if (!missing.isEmpty()) {
            throw new IllegalStateException("The build file of " + String.join(", ", missing) + " was not parsed");
        }
        GradleResolution resolution = GradleResolution.bundled();
        if (resolution == null) {
            throw new IllegalStateException("rewrite-gradle was built without the bundled Gradle resolver, which updates lockfiles");
        }
        Set<String> ignored = ignoredModules.get(path);
        if (ignored == null) {
            ignored = ignoredModules(resolution, ofClasspath, scanned, lockfileTexts.get(path).firstEntry().getValue(), ctx);
            ignoredModules.put(path, ignored);
        }
        return updateLocks(resolution, ofClasspath, after, lockfile, added, changed.isEmpty() ? NOTHING : changed, ignored, ctx);
    }

    /**
     * The configurations that a recipe adds to the project of a lockfile, if the build locks them all.
     */
    private static Set<String> addedConfigurations(Map<String, DeclaredProject> before, Map<String, DeclaredProject> after, String lockfile) {
        Set<String> was = before.values().iterator().next().getResolvableConfigurations();
        Set<String> added = new TreeSet<>(after.values().iterator().next().getResolvableConfigurations());
        added.removeAll(was);
        return added.isEmpty() || !lockedConfigurations(lockfile).containsAll(was) ? emptySet() : added;
    }

    private static Set<String> lockedConfigurations(String lockfile) {
        Set<String> configurations = new HashSet<>();
        for (String line : lockfile.split("\\R")) {
            if (!line.startsWith("#")) {
                configurations.addAll(Arrays.asList(line.substring(line.indexOf('=') + 1).split(",")));
            }
        }
        return configurations;
    }

    private SourceFile read(Path path) {
        RecipeRunCycle<?> c = cycle.get();
        SourceFile file = c == null ? null : c.getSourceFile(path);
        if (file == null) {
            throw new IllegalStateException(path + " could not be read");
        }
        return file;
    }

    /**
     * Edit a file as the recipe running now does. A lockfile is updated as Gradle's {@code --update-locks} does for what
     * the recipe changes. Files of a build with a lockfile that can't be updated are left alone, as the recipe would
     * break that build.
     *
     * @param editor All that the recipe does to the file. It can use the visitors of other recipes that call this too.
     */
    public @Nullable Tree edit(SourceFile file, TreeVisitor<?, ExecutionContext> editor, ExecutionContext ctx) {
        if (editing != null) {
            return editor.isAcceptable(file, ctx) ? editor.visit(file, ctx) : file;
        }
        SourceFile left = workingOut ? null : leftByLocking(file, ctx);
        if (left != null) {
            return left;
        }
        RecipeRunCycle<?> c = cycle.get();
        Recipe recipe = currentRecipe();
        boolean follows = dependencyChanges(file.getSourcePath(), position(), ctx);
        editing = file.getSourcePath();
        try {
            Tree after = file;
            // What a dependency changes reaches projects that the recipe's preconditions don't apply to
            if (editor.isAcceptable(file, ctx) && (!follows || c == null || recipe == null || c.getPreconditions().isApplicable(recipe, file))) {
                after = editor.visit(file, ctx);
            }
            if (after instanceof SourceFile && !workingOut) {
                after = checkLocking(file, (SourceFile) after);
            }
            return after instanceof SourceFile && (follows || changesItsOwnDependencies(file, (SourceFile) after)) ?
                    resolvedAgain((SourceFile) after, ctx) : after;
        } finally {
            editing = null;
        }
    }

    /**
     * Whether the recipe at a position changes what a project gets from those that it depends on.
     */
    private boolean dependencyChanges(Path buildFile, int position, ExecutionContext ctx) {
        if (!projectDependencies.containsKey(buildFile)) {
            return false;
        }
        for (Path dependency : dependenciesOf(buildFile).getBuildFiles()) {
            declaredAfterEachRecipe(dependency, ctx);
            if (changesForOthers.getOrDefault(dependency, emptySet()).contains(position)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether an edit to a project also changes what configurations resolve to that it doesn't touch. One can depend on
     * the project itself, as tests do on its test fixtures, or be locked to the versions of another.
     */
    private boolean changesItsOwnDependencies(SourceFile before, SourceFile after) {
        Path path = before.getSourcePath();
        return before != after && (isLocked(path) || dependenciesOf(path).isItself()) &&
                before.getMarkers().findFirst(GradleProject.class).orElse(null) != after.getMarkers().findFirst(GradleProject.class).orElse(null);
    }

    private SourceFile resolvedAgain(SourceFile buildFile, ExecutionContext ctx) {
        boolean locked = isLocked(buildFile.getSourcePath());
        return buildFile.getMarkers().findFirst(GradleProject.class)
                // A copy of a configuration resolves again when it is read
                .map(project -> project.mapConfigurations(c -> locked || !DeclaredProject.projectDependencies(c).isEmpty() ?
                        c.withRequested(new ArrayList<>(c.getRequested())) : c, ctx))
                .<SourceFile>map(project -> buildFile.withMarkers(buildFile.getMarkers().setByType(project)))
                .orElse(buildFile);
    }

    /**
     * @return What the project being edited resolves with besides what it declares, or null if that is nothing or not known.
     */
    public @Nullable RestOfBuild restOfBuild(GradleProject project, ExecutionContext ctx) {
        Path buildFile = editing;
        if (buildFile == null || !project.getPath().equals(projects.get(buildFile)) ||
                !isLocked(buildFile) && !projectDependencies.containsKey(buildFile)) {
            return null;
        }
        int position = position();
        Map<String, DeclaredProject> dependencies = projectsAt(dependenciesOf(buildFile).getBuildFiles(), position, ctx);
        if (!isLocked(buildFile)) {
            return new RestOfBuild(dependencies, () -> null);
        }
        return new RestOfBuild(dependencies, lockfileBefore(lockfileBeside(buildFile), buildFile, ctx));
    }

    /**
     * @return The lockfile that the classpath of the script being edited resolves with, or null if it has none.
     */
    public @Nullable RestOfBuild restOfBuildscript(ExecutionContext ctx) {
        Path script = editing;
        if (script == null || !projects.containsKey(script) && !settingsScripts.contains(script)) {
            return null;
        }
        return isClasspathLocked(script) ? new RestOfBuild(emptyMap(), lockfileBefore(classpathLockfileBeside(script), script, ctx)) : null;
    }

    private Supplier<@Nullable Lockfile> lockfileBefore(Path path, Path script, ExecutionContext ctx) {
        int position = position();
        Supplier<@Nullable Lockfile> lockfile = () -> {
            try {
                return new Lockfile(lockfileAfter(path, script, position - 1, ctx), lockedAt(path, script, position - 1, ctx),
                        ignoredModules.getOrDefault(path, emptySet()));
            } catch (RuntimeException | LinkageError e) {
                // The earlier recipe is going to be left out because of this
                return null;
            }
        };
        if (workingOut) {
            return lockfile;
        }
        // All of it was worked out before, and what reads this later must not keep the plan
        Lockfile known = lockfile.get();
        return () -> known;
    }
    /**
     * @return A lockfile, or a file of a build that can't be updated, as the recipe leaves it. Null if it can edit the file.
     */
    private @Nullable SourceFile leftByLocking(SourceFile file, ExecutionContext ctx) {
        updateLockfiles(ctx);
        Path path = file.getSourcePath();
        Map<Path, String> failures = lockingFailures.getOrDefault(Arrays.<Object>asList(position(), outermostBuild(path)), emptyMap());
        if (failures.containsKey(path)) {
            return warnOnce(file, "The lockfile can't be updated, so the dependencies were not changed: " + failures.get(path));
        } else if (!isLockfile(path)) {
            return failures.isEmpty() ? null : file;
        }
        NavigableMap<Integer, String> texts = lockfileTexts.get(path);
        String text = texts == null ? null : texts.get(position());
        return text == null || !(file instanceof PlainText) || text.equals(texts.lowerEntry(position()).getValue()) ? file :
                ((PlainText) file).withText(text);
    }

    /**
     * Finds lockfiles to update, build files to warn on, and projects to resolve again that the recipe's preconditions
     * don't apply to. A lockfile doesn't say which project it is part of.
     */
    private class ChangedByLocking extends TreeVisitor<Tree, ExecutionContext> {
        @Override
        public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
            if (!(tree instanceof SourceFile)) {
                return tree;
            }
            SourceFile file = (SourceFile) tree;
            SourceFile left = workingOut ? null : leftByLocking(file, ctx);
            return left != null ? left : dependencyChanges(file.getSourcePath(), position(), ctx) ? resolvedAgain(file, ctx) : file;
        }
    }

    private static Path directory(Path file) {
        return file.getParent() == null ? Paths.get("") : file.getParent();
    }

    /**
     * The root of the build that a file is part of. Gradle builds {@code buildSrc} on its own, with or without settings.
     */
    private Path build(Path file) {
        for (Path directory = file.getParent(); directory != null; directory = directory.getParent()) {
            if (buildRoots.contains(directory) || directory.endsWith("buildSrc")) {
                return directory;
            }
        }
        return Paths.get("");
    }

    /**
     * Builds inside another count as one with it, as they can share its catalog and properties.
     */
    private Path outermostBuild(Path file) {
        Path outermost = Paths.get("");
        if (!buildRoots.contains(outermost)) {
            for (Path directory = file.getParent(); directory != null; directory = directory.getParent()) {
                if (buildRoots.contains(directory)) {
                    outermost = directory;
                }
            }
        }
        return outermost;
    }

    /**
     * A model that leads to other locks than the build's would also update them wrongly. What it adds is what the build
     * says not to lock.
     *
     * @return The modules that the build doesn't lock.
     */
    private static Set<String> ignoredModules(GradleResolution resolution, boolean ofClasspath, Map<String, DeclaredProject> scanned, String lockfile,
                                              ExecutionContext ctx) {
        String reproduced = updateLocks(resolution, ofClasspath, scanned, lockfile, emptySet(), NOTHING, emptySet(), ctx);
        Set<String> ignored = lockedModules(reproduced);
        ignored.removeAll(lockedModules(lockfile));
        Set<String> different = locks(reproduced, ignored);
        Set<String> expected = locks(lockfile, ignored);
        if (!different.equals(expected)) {
            expected.removeIf(different::remove);
            expected.addAll(different);
            throw new IllegalStateException("it differs from what the build resolves to, such as in " + expected.iterator().next());
        }
        return ignored;
    }

    /**
     * The lines of a lockfile for all but some modules.
     */
    private static Set<String> locks(String lockfile, Set<String> without) {
        Set<String> locks = new TreeSet<>();
        for (String line : lockfile.split("\\R")) {
            String module = lockedModule(line);
            if (module != null && !without.contains(module)) {
                locks.add(line);
            }
        }
        return locks;
    }

    private static String updateLocks(GradleResolution resolution, boolean ofClasspath, Map<String, DeclaredProject> projects, String lockfile,
                                      Set<String> added, Set<String> update, Set<String> ignored, ExecutionContext ctx) {
        if (ofClasspath) {
            return resolution.updateBuildscriptLocks(projects.values().iterator().next().toBuildscript(), lockfile, added, update, ignored, ctx);
        }
        Map<String, GradleProject> build = new LinkedHashMap<>();
        projects.forEach((path, project) -> build.put(path, project.toGradleProject()));
        return resolution.updateLocks(build.values().iterator().next(), build, lockfile, added, update, ignored, ctx);
    }

    private static Set<String> lockedModules(String lockfile) {
        Set<String> modules = new TreeSet<>();
        for (String line : lockfile.split("\\R")) {
            String module = lockedModule(line);
            if (module != null) {
                modules.add(module);
            }
        }
        return modules;
    }

    private static @Nullable String lockedModule(String line) {
        int version = line.indexOf('=') < 0 ? -1 : line.lastIndexOf(':', line.indexOf('='));
        return version > 0 && !line.startsWith("#") ? line.substring(0, version) : null;
    }

    /**
     * The project of a build file, first, and the projects it depends on, as the recipes up to a position leave them.
     */
    private Map<String, DeclaredProject> projectsAt(Path buildFile, int position, ExecutionContext ctx) {
        return projectsAt(withDependencies(buildFile), position, ctx);
    }

    private List<Path> withDependencies(Path buildFile) {
        List<Path> buildFiles = new ArrayList<>();
        buildFiles.add(buildFile);
        buildFiles.addAll(dependenciesOf(buildFile).getBuildFiles());
        return buildFiles;
    }

    private Map<String, DeclaredProject> projectsAt(Collection<Path> buildFiles, int position, ExecutionContext ctx) {
        Map<String, DeclaredProject> declared = new LinkedHashMap<>();
        for (Path buildFile : buildFiles) {
            DeclaredProject project = declaredAfterEachRecipe(buildFile, ctx).floorEntry(position).getValue();
            declared.putIfAbsent(project.getPath(), project);
        }
        return declared;
    }

    /**
     * The projects that the one of a build file depends on, directly or not. No recipe adds to these.
     */
    private Dependencies dependenciesOf(Path buildFile) {
        Dependencies known = dependencies.get(buildFile);
        if (known == null) {
            Set<Path> buildFiles = new LinkedHashSet<>();
            Set<String> missing = new TreeSet<>();
            boolean itself = false;
            Deque<Path> queue = new ArrayDeque<>();
            queue.add(buildFile);
            while (!queue.isEmpty()) {
                Path next = queue.remove();
                for (String path : projectDependencies.getOrDefault(next, emptySet())) {
                    Path dependency = buildFileOf(path, build(next));
                    if (dependency == null) {
                        missing.add(path);
                    } else if (dependency.equals(buildFile)) {
                        itself = true;
                    } else if (buildFiles.add(dependency)) {
                        queue.add(dependency);
                    }
                }
            }
            known = new Dependencies(buildFiles, missing, itself);
            dependencies.put(buildFile, known);
        }
        return known;
    }

    private @Nullable Path buildFileOf(String projectPath, Path build) {
        if (buildFiles.isEmpty()) {
            projects.forEach((buildFile, path) -> buildFiles
                    .computeIfAbsent(Arrays.asList(build(buildFile), path), k -> new ArrayList<>(1))
                    .add(buildFile));
        }
        List<Path> found = buildFiles.getOrDefault(Arrays.<Object>asList(build, projectPath), emptyList());
        return found.size() == 1 ? found.get(0) : null;
    }

    /**
     * What a project declares as scanned, then after each recipe that changes it. While this is being worked out, only the
     * recipes so far.
     */
    private NavigableMap<Integer, DeclaredProject> declaredAfterEachRecipe(Path buildFile, ExecutionContext ctx) {
        NavigableMap<Integer, DeclaredProject> declared = states.get(buildFile);
        if (declared != null) {
            return declared;
        }
        SourceFile file = read(buildFile);
        DeclaredProject scanned = DeclaredProject.of(file);
        if (scanned == null) {
            throw new IllegalStateException(buildFile + " has no Gradle model");
        }
        declared = new TreeMap<>();
        declared.put(AS_SCANNED, scanned);
        states.put(buildFile, declared);
        Path outermostBuild = outermostBuild(buildFile);

        // Another build file can be in the middle of an edit that depends on this one
        boolean wasWorkingOut = workingOut;
        Path wasEditing = editing;
        String wasUnknown = unknown;
        String wasUnknownClasspath = unknownClasspath;
        workingOut = true;
        editing = null;
        try {
            for (Map.Entry<Integer, Editor> next : editors.entrySet()) {
                if (lockingFailures.containsKey(Arrays.<Object>asList(next.getKey(), outermostBuild))) {
                    continue;
                }
                SourceFile after = file;
                unknown = null;
                unknownClasspath = null;
                try {
                    after = next.getValue().edit(file, next.getKey(), cycle.get(), ctx);
                } catch (RuntimeException | LinkageError e) {
                    unknown(e);
                    unknownClasspath(e);
                }
                if (unknown != null) {
                    obstacles.computeIfAbsent(buildFile, k -> new HashMap<>()).put(next.getKey(), unknown);
                }
                if (unknownClasspath != null) {
                    classpathObstacles.computeIfAbsent(buildFile, k -> new HashMap<>()).put(next.getKey(), unknownClasspath);
                }
                boolean sameModel = model(file) == model(after);
                file = after;
                if (!sameModel) {
                    DeclaredProject is = DeclaredProject.of(file);
                    DeclaredProject was = declared.lastEntry().getValue();
                    if (is != null && (!is.declaresTheSame(was) || !is.getClasspath().declaresTheSame(was.getClasspath()))) {
                        declared.put(next.getKey(), is);
                        if (!is.offersTheSame(was)) {
                            changesForOthers.computeIfAbsent(buildFile, k -> new HashSet<>()).add(next.getKey());
                        }
                    }
                }
            }
        } finally {
            workingOut = wasWorkingOut;
            editing = wasEditing;
            unknown = wasUnknown;
            unknownClasspath = wasUnknownClasspath;
        }
        return declared;
    }

    private static @Nullable Marker model(SourceFile script) {
        Marker project = script.getMarkers().findFirst(GradleProject.class).orElse(null);
        return project == null ? script.getMarkers().findFirst(GradleSettings.class).orElse(null) : project;
    }

    /**
     * Whether it matters now if an edit's effect on the dependencies is {@link #unknown}.
     */
    public boolean isWorkingOut() {
        return workingOut;
    }

    /**
     * Say that the recipe running now can't tell what its edit does to the dependencies of a project, so that no lockfile
     * can follow it.
     */
    public void unknown(Throwable why) {
        if (workingOut) {
            unknown = why.getMessage() == null ? why.toString() : why.getMessage();
        }
    }

    /**
     * Say the same of the classpath of a build or settings script.
     */
    public void unknownClasspath(Throwable why) {
        if (workingOut) {
            unknownClasspath = why.getMessage() == null ? why.toString() : why.getMessage();
        }
    }

    private static Set<String> changedModules(Map<String, DeclaredProject> before, Map<String, DeclaredProject> after) {
        Set<String> changed = new TreeSet<>();
        Set<String> paths = new LinkedHashSet<>(before.keySet());
        paths.addAll(after.keySet());
        for (String path : paths) {
            DeclaredProject was = before.get(path);
            DeclaredProject is = after.get(path);
            if (was != is) {
                addChanged(was == null ? emptyMap() : was.getDeclaredModules(), is == null ? emptyMap() : is.getDeclaredModules(), changed);
                addChanged(was == null ? emptyMap() : was.getManagedVersions(), is == null ? emptyMap() : is.getManagedVersions(), changed);
            }
        }
        return changed;
    }

    private static void addChanged(Map<String, ?> was, Map<String, ?> is, Set<String> changed) {
        if (was != is) {
            for (Map<String, ?> side : Arrays.asList(was, is)) {
                for (String module : side.keySet()) {
                    if (!Objects.equals(was.get(module), is.get(module))) {
                        changed.add(module);
                    }
                }
            }
        }
    }

    /**
     * Say what the recipe running now upgrades. Call this for every file it could write to, once the file's
     * declarations are known.
     */
    public void upgrades(SourceFile file, String kind, String groupId, String artifactId, String requested, Select select) {
        record(file, upgrades, new Change(kind, groupId, artifactId, requested, null, currentRecipe(), select));
    }

    /**
     * Say what the recipe running now upgrades in one configuration of one file, where nothing declares it.
     */
    public void upgradesTransitive(SourceFile file, String configuration, GroupArtifact ga, String requested, Select select) {
        String kind = transitiveIn(configuration);
        declares(file, kind, ga, null);
        record(file, upgrades, new Change(kind, ga.getGroupId(), ga.getArtifactId(), requested, file.getSourcePath(), currentRecipe(), select));
    }

    private static String transitiveIn(String configuration) {
        return "Constraint on " + configuration;
    }

    /**
     * Say what the recipe running now replaces. An upgrade before it can't leave the version to one after it, which
     * no longer finds the dependency.
     */
    public void renames(SourceFile file, String kind, String groupId, String artifactId) {
        record(file, renames, new Change(kind, groupId, artifactId, "", null, currentRecipe(), (gav, repositories, ctx) -> null));
    }

    private void record(SourceFile file, NavigableMap<Integer, Set<Change>> changes, Change change) {
        RecipeRunCycle<?> c = cycle.get();
        if (c != null && !settled) {
            c.getPreconditions().scan(c.getCurrentRecipe(), file);
            changes.computeIfAbsent(c.getRecipePosition(), k -> new LinkedHashSet<>()).add(change);
        }
    }

    private @Nullable Recipe currentRecipe() {
        RecipeRunCycle<?> c = cycle.get();
        return c == null ? null : c.getCurrentRecipe();
    }

    private int position() {
        RecipeRunCycle<?> c = cycle.get();
        return c == null ? 0 : c.getRecipePosition();
    }

    /**
     * Work out which files each recipe applies to. Only call this from an edit, once every file has been scanned.
     */
    public void settle() {
        if (settled) {
            return;
        }
        settled = true;
        for (NavigableMap<Integer, Set<Change>> changes : Arrays.asList(upgrades, renames)) {
            for (Set<Change> atPosition : changes.values()) {
                for (Change change : atPosition) {
                    Set<Path> candidates = new HashSet<>();
                    if (change.getPath() != null) {
                        candidates.add(change.getPath());
                    }
                    for (Coordinate coordinate : declaredIn.keySet()) {
                        if (change.getPath() == null && change.matches(coordinate)) {
                            candidates.addAll(filesOf(coordinate));
                        }
                    }
                    if (changes == renames) {
                        // One that may happen counts too, so that no upgrade is left to a recipe after it
                        candidates.removeIf(path -> applicability(change.getRecipe(), path) == Applicability.NOT_APPLICABLE);
                    } else {
                        candidates.removeIf(path -> applicability(change.getRecipe(), path) != Applicability.APPLICABLE ||
                                                    !editsWhatItScanned(change.getRecipe()));
                    }
                    appliesTo.put(change, candidates);
                }
            }
        }
    }

    private Applicability applicability(@Nullable Recipe recipe, Path path) {
        RecipeRunCycle<?> c = cycle.get();
        return c == null || recipe == null ? Applicability.NOT_APPLICABLE : c.getPreconditions().getApplicability(recipe, path);
    }

    private boolean applies(Change change, SourceFile addedTo) {
        RecipeRunCycle<?> c = cycle.get();
        return c != null && change.getRecipe() != null && c.getPreconditions().isApplicable(change.getRecipe(), addedTo);
    }

    private Set<Path> filesOf(Coordinate coordinate) {
        Set<Path> paths = new LinkedHashSet<>(declaredIn.getOrDefault(coordinate, emptySet()));
        for (String variable : variablesOf.getOrDefault(coordinate, emptySet())) {
            paths.addAll(variableSetIn.getOrDefault(variable, emptySet()));
        }
        return paths;
    }

    /**
     * Whether the scan found the dependency or plugin, rather than an earlier recipe having added it since.
     */
    public boolean wasScanned(String kind, GroupArtifact ga) {
        return declaredIn.containsKey(new Coordinate(kind, ga));
    }

    /**
     * Whether the recipe running now leaves a dependency or plugin to a later recipe, everywhere in the build.
     *
     * @param versions The versions the build has now. Null stands for one that isn't known.
     * @param sharing  What else moves along with it, beyond what the scan found to share its version variable.
     */
    public boolean isSuperseded(String kind, GroupArtifact ga, Collection<@Nullable String> versions, Set<GroupArtifact> sharing,
                                @Nullable List<MavenRepository> repositories, String requested, Select own, ExecutionContext ctx) {
        settle();
        Coordinate coordinate = new Coordinate(kind, ga);
        Set<Path> paths = filesOf(coordinate);
        return !paths.isEmpty() && isSuperseded(coordinate, versions, sharing, repositories, requested, own, paths, null, ctx);
    }

    /**
     * Like {@link #isSuperseded}, for what an earlier recipe added to a file after the scan.
     */
    public boolean isSupersededIn(SourceFile file, String kind, GroupArtifactVersion current, @Nullable List<MavenRepository> repositories,
                                  String requested, Select own, ExecutionContext ctx) {
        settle();
        return isSuperseded(new Coordinate(kind, current.asGroupArtifact()), Collections.singleton(current.getVersion()), emptySet(),
                repositories, requested, own, Collections.singleton(file.getSourcePath()), file, ctx);
    }

    /**
     * Whether the recipe running now leaves a transitive dependency to a later recipe that upgrades it in the same
     * configuration of the same file.
     */
    public boolean isTransitiveSuperseded(Path path, String configuration, GroupArtifactVersion current,
                                          List<MavenRepository> repositories, String requested, Select own, ExecutionContext ctx) {
        settle();
        return isSuperseded(new Coordinate(transitiveIn(configuration), current.asGroupArtifact()), Collections.singleton(current.getVersion()),
                emptySet(), repositories, requested, own, Collections.singleton(path), null, ctx);
    }

    private boolean isSuperseded(Coordinate coordinate, Collection<@Nullable String> versions, Set<GroupArtifact> sharing,
                                 @Nullable List<MavenRepository> repositories, String requested, Select own, Set<Path> paths,
                                 @Nullable SourceFile addedTo, ExecutionContext ctx) {
        RecipeRunCycle<?> c = cycle.get();
        if (c == null) {
            return false;
        }
        Map<@Nullable String, String> ownVersions = new LinkedHashMap<>();
        Set<@Nullable String> failed = new HashSet<>();
        for (String version : versions) {
            try {
                String selected = select(own, coordinate, version, repositories, ctx);
                if (selected != null && !selected.equals(version)) {
                    ownVersions.put(version, selected);
                }
            } catch (MavenDownloadingException ignored) {
                // The recipe asks again when it edits the file, and reports the failure there
                failed.add(version);
            }
        }
        Map<@Nullable String, String> planned = ownVersions;
        String reason = null;
        if (!ownVersions.isEmpty()) {
            Map.Entry<Integer, Change> rename = nextRename(coordinate, paths, addedTo);
            for (Map.Entry<Integer, Set<Change>> changes : upgrades.tailMap(position(), false).entrySet()) {
                for (Change later : changes.getValue()) {
                    if (!later.matches(coordinate) || !appliesToAny(later, paths, addedTo) || !editsWhatItScanned(later.getRecipe())) {
                        continue;
                    }
                    Map<@Nullable String, String> higher;
                    try {
                        higher = higherVersions(later, coordinate, planned, repositories, ctx);
                    } catch (MavenDownloadingException ignored) {
                        if (reason == null) {
                            reason = instanceName(later) + " may ask for a higher version, but looking up versions failed";
                        }
                        continue;
                    }
                    if (higher.isEmpty()) {
                        continue;
                    }
                    String obstacle = rename != null && changes.getKey() >= rename.getKey() ?
                            instanceName(rename.getValue()) + " replaces the dependency first" :
                            !appliesToAll(later, paths, addedTo) ? "not in every file that holds this version" :
                                    higher.size() < planned.size() ? "not for every version in use" :
                                            obstacleInSharing(later, coordinate, higher, sharing, repositories, ctx);
                    if (obstacle == null) {
                        planned = higher;
                        reason = instanceName(later) + " asks for a higher version";
                    } else if (reason == null) {
                        reason = instanceName(later) + " asks for a higher version, but " + obstacle;
                    }
                }
            }
        }
        boolean superseded = planned != ownVersions;
        if (superseded) {
            passedOver.computeIfAbsent(coordinate, k -> new TreeSet<>(BY_VERSION)).addAll(ownVersions.values());
        }
        explain(coordinate, versions, requested, ownVersions, failed, planned, reason, paths, currentRecipe(), ctx);
        return superseded;
    }

    private static String instanceName(Change change) {
        return change.getRecipe() == null ? "Another recipe" : change.getRecipe().getInstanceName();
    }

    private Map.@Nullable Entry<Integer, Change> nextRename(Coordinate coordinate, Set<Path> paths, @Nullable SourceFile addedTo) {
        RecipeRunCycle<?> c = cycle.get();
        for (Map.Entry<Integer, Set<Change>> later : renames.tailMap(position(), false).entrySet()) {
            for (Change rename : later.getValue()) {
                if (rename.matches(coordinate) && (addedTo != null ? applies(rename, addedTo) :
                        !Collections.disjoint(appliesTo.getOrDefault(rename, emptySet()), paths))) {
                    return new AbstractMap.SimpleImmutableEntry<>(later.getKey(), rename);
                }
            }
        }
        return null;
    }

    private boolean appliesToAny(Change change, Set<Path> paths, @Nullable SourceFile addedTo) {
        return addedTo != null ? applies(change, addedTo) : !Collections.disjoint(appliesTo.getOrDefault(change, emptySet()), paths);
    }

    private boolean appliesToAll(Change change, Set<Path> paths, @Nullable SourceFile addedTo) {
        return addedTo != null ? applies(change, addedTo) : appliesTo.getOrDefault(change, emptySet()).containsAll(paths);
    }

    /**
     * @return What a later recipe selects in place of each planned version, for those where that is higher.
     */
    private static Map<@Nullable String, String> higherVersions(Change later, Coordinate coordinate, Map<@Nullable String, String> planned,
                                                                @Nullable List<MavenRepository> repositories, ExecutionContext ctx)
            throws MavenDownloadingException {
        Map<@Nullable String, String> higher = new LinkedHashMap<>();
        for (Map.Entry<@Nullable String, String> entry : planned.entrySet()) {
            String version = select(later.getSelect(), coordinate, entry.getKey(), repositories, ctx);
            if (version != null && BY_VERSION.compare(entry.getValue(), version) < 0) {
                higher.put(entry.getKey(), version);
            }
        }
        return higher;
    }

    /**
     * @return Why a later recipe can't move whatever shares the version along with it, or null if it can.
     */
    private @Nullable String obstacleInSharing(Change later, Coordinate coordinate, Map<@Nullable String, String> higher,
                                               Set<GroupArtifact> sharing, @Nullable List<MavenRepository> repositories,
                                               ExecutionContext ctx) {
        Set<Coordinate> alsoMoved = new LinkedHashSet<>();
        for (GroupArtifact ga : sharing) {
            alsoMoved.add(new Coordinate(coordinate.getKind(), ga));
        }
        Set<String> variables = variablesOf.getOrDefault(coordinate, emptySet());
        variablesOf.forEach((other, used) -> {
            if (other.getKind().equals(coordinate.getKind()) && !Collections.disjoint(used, variables)) {
                alsoMoved.add(other);
            }
        });
        alsoMoved.remove(coordinate);
        for (Coordinate other : alsoMoved) {
            String ga = other.getGa().getGroupId() + ":" + other.getGa().getArtifactId();
            if (!later.matches(other)) {
                return "not for " + ga + ", which shares the version";
            }
            for (Map.Entry<@Nullable String, String> entry : higher.entrySet()) {
                try {
                    if (!entry.getValue().equals(select(later.getSelect(), other, entry.getKey(), repositories, ctx))) {
                        return "a different one for " + ga + ", which shares the version";
                    }
                } catch (MavenDownloadingException ignored) {
                    return "looking up versions failed for " + ga + ", which shares the version";
                }
            }
        }
        return null;
    }

    private static @Nullable String select(Select select, Coordinate coordinate, @Nullable String version,
                                           @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        GroupArtifact ga = coordinate.getGa();
        return select.select(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version), repositories, ctx);
    }

    private void explain(Coordinate coordinate, Collection<@Nullable String> versions, String requested,
                         Map<@Nullable String, String> own, Set<@Nullable String> failed, Map<@Nullable String, String> planned, @Nullable String reason, Set<Path> paths,
                         @Nullable Recipe recipe, ExecutionContext ctx) {
        Map<@Nullable String, NavigableMap<Integer, Write>> writes = written.computeIfAbsent(coordinate, k -> new HashMap<>());
        for (String version : versions) {
            boolean moves = own.containsKey(version);
            NavigableMap<Integer, Write> byPosition = writes.computeIfAbsent(version, k -> new TreeMap<>());
            Map.Entry<Integer, Write> earlier = byPosition.lowerEntry(position());
            Write before = earlier == null ? null : earlier.getValue();
            boolean lost = moves && (planned != own || before != null && BY_VERSION.compare(own.get(version), before.getVersion()) < 0);
            boolean lostToEarlier = lost && planned == own;
            String plannedVersion = lostToEarlier ? before.getVersion() : planned.get(version);
            String recipeName = recipe == null ? "" : recipe.getInstanceName();
            if (moves && !lost) {
                byPosition.put(position(), new Write(own.get(version), recipeName));
            }
            for (Path path : paths) {
                DependencyExplain.Row row = new DependencyExplain.Row(path.toString(), coordinate.getGa().getGroupId(),
                        coordinate.getGa().getArtifactId(), requested, version, plannedVersion, coordinate.getKind(),
                        !moves ? "No change" : lost ? "Superseded" : "Chosen",
                        !moves ? failed.contains(version) ? "Looking up versions failed" : "No newer version matches the request" :
                                lostToEarlier ? before.getRecipe() + " already wrote a higher version" :
                                        reason == null ? "No recipe asks for a higher version" : reason,
                        recipeName);
                insertRow(row, ctx);
            }
        }
    }

    /**
     * Whether a later recipe upgrades the BOM that manages a dependency to one managing it at the same version as the
     * recipe running now would, or a higher one.
     *
     * @param current  The dependency at the version it has now.
     * @param selected What the recipe running now would override it with.
     * @param classpathRepositories Where plugins resolve from.
     */
    public boolean isManagedLater(GroupArtifactVersion current, String selected, GroupArtifactVersion bom,
                                  List<MavenRepository> repositories, List<MavenRepository> classpathRepositories,
                                  String requested, ExecutionContext ctx) {
        settle();
        return isManagedLater(DEPENDENCY, filesOf(new Coordinate(DEPENDENCY, current.asGroupArtifact())), current, selected, bom,
                repositories, classpathRepositories, requested, ctx);
    }

    /**
     * Like {@link #isManagedLater}, for a transitive dependency in one configuration of a file.
     */
    public boolean isTransitiveManagedLater(Path path, String configuration, GroupArtifactVersion current, String selected,
                                            GroupArtifactVersion bom, List<MavenRepository> repositories,
                                            List<MavenRepository> classpathRepositories, String requested, ExecutionContext ctx) {
        settle();
        return isManagedLater(transitiveIn(configuration), Collections.singleton(path), current, selected, bom,
                repositories, classpathRepositories, requested, ctx);
    }

    private boolean isManagedLater(String kind, Set<Path> paths, GroupArtifactVersion current, String selected, GroupArtifactVersion bom,
                                   List<MavenRepository> repositories, List<MavenRepository> classpathRepositories,
                                   String requested, ExecutionContext ctx) {
        Write laterBom = laterBom(bom, repositories, classpathRepositories, ctx);
        String managed = laterBom == null ? null :
                managedVersions(bom.withVersion(laterBom.getVersion()), repositories, ctx).get(current.asGroupArtifact());
        if (managed == null || BY_VERSION.compare(managed, selected) < 0) {
            return false;
        }
        // Null when the BOM as it is now can't be resolved, as happens with milestones
        String managedNow = managedVersions(bom, repositories, ctx).get(current.asGroupArtifact());
        if (managedNow != null && !managedNow.equals(current.getVersion())) {
            // Whatever else sets the version now would outlast the BOM's upgrade
            return false;
        }
        Recipe recipe = currentRecipe();
        for (Path path : paths) {
            insertRow(new DependencyExplain.Row(path.toString(), current.getGroupId(), current.getArtifactId(), requested,
                    current.getVersion(), managed, kind, "Superseded",
                    laterBom.getRecipe() + " upgrades " + bom.getGroupId() + ":" + bom.getArtifactId() + ", which manages it",
                    recipe == null ? "" : recipe.getInstanceName()), ctx);
        }
        return true;
    }

    private @Nullable Write laterBom(GroupArtifactVersion bom, List<MavenRepository> repositories,
                                     List<MavenRepository> classpathRepositories, ExecutionContext ctx) {
        Coordinate declared = new Coordinate(DEPENDENCY, bom.asGroupArtifact());
        if (declaredIn.containsKey(declared)) {
            return laterVersion(declared, bom.getVersion(), repositories, ctx);
        } else if ("org.springframework.boot".equals(bom.getGroupId()) && "spring-boot-dependencies".equals(bom.getArtifactId())) {
            // Spring Boot's plugin decides which version of its BOM is imported
            Coordinate plugin = new Coordinate(PLUGIN, new GroupArtifact(bom.getGroupId(), "org.springframework.boot.gradle.plugin"));
            Coordinate classpath = new Coordinate(DEPENDENCY, new GroupArtifact(bom.getGroupId(), "spring-boot-gradle-plugin"));
            return laterVersion(declaredIn.containsKey(plugin) ? plugin : classpath, bom.getVersion(),
                    classpathRepositories, ctx);
        }
        return null;
    }

    /**
     * @return The highest version that recipes after the one running now will write, or null if none does.
     */
    private @Nullable Write laterVersion(Coordinate coordinate, @Nullable String current, List<MavenRepository> repositories, ExecutionContext ctx) {
        RecipeRunCycle<?> c = cycle.get();
        Set<Path> paths = filesOf(coordinate);
        if (c == null || paths.isEmpty()) {
            return null;
        }
        Write highest = null;
        Map.Entry<Integer, Change> rename = nextRename(coordinate, paths, null);
        int end = rename == null ? Integer.MAX_VALUE : rename.getKey();
        for (Set<Change> changes : upgrades.subMap(position(), false, end, false).values()) {
            for (Change later : changes) {
                String version = null;
                try {
                    version = later.matches(coordinate) && appliesToAll(later, paths, null) ?
                            select(later.getSelect(), coordinate, current, repositories, ctx) : null;
                } catch (MavenDownloadingException ignored) {
                    // The recipe running now goes ahead, and the later one reports it
                }
                if (version != null && !version.equals(current) && (highest == null || BY_VERSION.compare(highest.getVersion(), version) < 0)) {
                    highest = new Write(version, instanceName(later));
                }
            }
        }
        return highest;
    }

    private Map<GroupArtifact, String> managedVersions(GroupArtifactVersion platform, List<MavenRepository> repositories, ExecutionContext ctx) {
        Map<GroupArtifact, String> managed = managedByPlatform.get(platform);
        if (managed == null) {
            managed = new HashMap<>();
            MavenPomDownloader downloader = new MavenPomDownloader(ctx);
            try {
                for (ResolvedManagedDependency m : downloader.download(platform, null, null, repositories)
                        .resolve(emptyList(), downloader, repositories, ctx).getDependencyManagement()) {
                    if (m.getVersion() != null) {
                        managed.putIfAbsent(new GroupArtifact(m.getGroupId(), m.getArtifactId()), m.getVersion());
                    }
                }
            } catch (MavenDownloadingException ignored) {
                // Treated as managing nothing
            }
            managedByPlatform.put(platform, managed);
        }
        return managed;
    }

    private void insertRow(DependencyExplain.Row row, ExecutionContext ctx) {
        if (explained.add(row)) {
            new DependencyExplain().insertRow(ctx, row);
        }
    }

    /**
     * What to pin a dependency to when a platform no longer manages it: the version from the newest platform that was
     * passed over and still did.
     *
     * @param setBy The dependency or plugin whose version decides the platform's.
     */
    public @Nullable String lastManagedVersion(String kind, GroupArtifact setBy, GroupArtifact platform, GroupArtifact dependency,
                                               List<MavenRepository> repositories, ExecutionContext ctx) {
        for (String version : passedOver.getOrDefault(new Coordinate(kind, setBy), Collections.emptyNavigableSet()).descendingSet()) {
            String managed = managedVersions(new GroupArtifactVersion(platform.getGroupId(), platform.getArtifactId(), version),
                    repositories, ctx).get(dependency);
            if (managed != null) {
                return managed;
            }
        }
        return null;
    }

    /**
     * The build files of the other projects that one depends on, and the paths of those whose build files weren't parsed.
     */
    @Value
    private static class Dependencies {
        Set<Path> buildFiles;
        Set<String> missing;
        boolean itself;
    }

    /**
     * A lockfile before a recipe changes its project, and what the project and those it depends on declared then.
     */
    @Value
    private static class Lockfile {
        String text;
        Map<String, DeclaredProject> projects;
        Set<String> ignored;
    }

    /**
     * What a project resolves with besides what it declares: the projects it depends on, and its lockfile.
     */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static final class RestOfBuild {
        private final Map<String, DeclaredProject> dependencies;
        private final Supplier<@Nullable Lockfile> lockfile;

        public Map<String, GradleDependencyConfiguration> resolve(GradleProject project, GradleResolution resolution, ExecutionContext ctx) {
            Map<String, GradleProject> build = new LinkedHashMap<>();
            build.put(project.getPath(), project);
            dependencies.forEach((path, dependency) -> build.putIfAbsent(path, dependency.toGradleProject()));
            Lockfile before = lockfile.get();
            if (before == null) {
                return resolution.resolve(project, build, ctx);
            }
            Map<String, DeclaredProject> after = new LinkedHashMap<>(dependencies);
            after.put(project.getPath(), DeclaredProject.of(project));
            return resolution.resolve(project, build, before.getText(), changedModules(before.getProjects(), after), before.getIgnored(), ctx);
        }

        public Map<String, GradleDependencyConfiguration> resolve(GradleBuildscript buildscript, GradleResolution resolution, ExecutionContext ctx) {
            Lockfile before = lockfile.get();
            if (before == null) {
                return resolution.resolveBuildscript(buildscript, ctx);
            }
            DeclaredProject after = DeclaredProject.of(buildscript);
            Set<String> changed = changedModules(before.getProjects(), singletonMap(after.getPath(), after));
            return resolution.resolveBuildscript(buildscript, before.getText(), changed.isEmpty() ? NOTHING : changed, before.getIgnored(), ctx);
        }
    }

    @Value
    private static class Editor {
        @Nullable
        Recipe recipe;
        Supplier<TreeVisitor<?, ExecutionContext>> visitor;

        SourceFile edit(SourceFile file, int position, @Nullable RecipeRunCycle<?> cycle, ExecutionContext ctx) {
            if (cycle == null || recipe == null || !editsWhatItScanned(recipe)) {
                return file;
            }
            return cycle.attributedTo(recipe, position, () -> {
                Tree edited = cycle.getPreconditions().isVisited(recipe, file) ? visitor.get().visit(file, ctx) : file;
                return edited instanceof SourceFile ? (SourceFile) edited : file;
            });
        }
    }

    public interface Select {
        @Nullable
        String select(GroupArtifactVersion current, @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException;
    }

    /**
     * A version, and the instance name of the recipe that writes it.
     */
    @Value
    private static class Write {
        String version;
        String recipe;
    }

    @Value
    private static class Coordinate {
        String kind;
        GroupArtifact ga;
    }

    @Value
    private static class Change {
        String kind;
        String groupId;
        String artifactId;
        String requested;

        /**
         * The only file the change is made for, or null for every file declaring a match.
         */
        @Nullable
        Path path;

        @EqualsAndHashCode.Exclude
        @Nullable
        Recipe recipe;

        @EqualsAndHashCode.Exclude
        Select select;

        boolean matches(Coordinate coordinate) {
            return kind.equals(coordinate.getKind()) && matchesGlob(coordinate.getGa().getGroupId(), groupId) &&
                    matchesGlob(coordinate.getGa().getArtifactId(), artifactId);
        }
    }
}
