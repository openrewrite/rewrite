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

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.config.ScannedPreconditions.Applicability;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.DependencyExplain;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.scheduling.RecipeRunCycle;
import org.openrewrite.semver.LatestRelease;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptySet;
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
    private static final Comparator<String> BY_VERSION = new LatestRelease(null)::compare;

    private final WeakReference<RecipeRunCycle<?>> cycle;

    private final Map<Coordinate, Set<Path>> declaredIn = new HashMap<>();
    private final Map<Coordinate, Set<String>> variablesOf = new HashMap<>();
    private final Map<String, Set<Path>> variableSetIn = new HashMap<>();

    private final NavigableMap<Integer, Set<Change>> upgrades = new TreeMap<>();
    private final NavigableMap<Integer, Set<Change>> renames = new TreeMap<>();
    private final Map<Change, Set<Path>> appliesTo = new IdentityHashMap<>();
    private final Map<Coordinate, NavigableSet<String>> passedOver = new HashMap<>();
    // What an earlier recipe wrote in place of each version the scan found
    private final Map<Coordinate, Map<@Nullable String, Write>> written = new HashMap<>();
    private final Set<DependencyExplain.Row> explained = new HashSet<>();
    private final Map<GroupArtifactVersion, Map<GroupArtifact, String>> managedByPlatform = new HashMap<>();
    private final Map<List<@Nullable Object>, Object> answers = new HashMap<>();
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
                        candidates.removeIf(path -> applicability(change, path) == Applicability.NOT_APPLICABLE);
                    } else {
                        candidates.removeIf(path -> applicability(change, path) != Applicability.APPLICABLE ||
                                                    !editsWhatItScanned(change.getRecipe()));
                    }
                    appliesTo.put(change, candidates);
                }
            }
        }
    }

    private Applicability applicability(Change change, Path path) {
        RecipeRunCycle<?> c = cycle.get();
        return c == null || change.getRecipe() == null ? Applicability.NOT_APPLICABLE :
                c.getPreconditions().getApplicability(change.getRecipe(), path);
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
            for (Map.Entry<Integer, Set<Change>> changes : upgrades.tailMap(c.getRecipePosition(), false).entrySet()) {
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
        explain(coordinate, versions, requested, ownVersions, failed, planned, reason, paths, c.getCurrentRecipe(), ctx);
        return superseded;
    }

    private static String instanceName(Change change) {
        return change.getRecipe() == null ? "Another recipe" : change.getRecipe().getInstanceName();
    }

    private Map.@Nullable Entry<Integer, Change> nextRename(Coordinate coordinate, Set<Path> paths, @Nullable SourceFile addedTo) {
        RecipeRunCycle<?> c = cycle.get();
        for (Map.Entry<Integer, Set<Change>> later : renames.tailMap(c == null ? 0 : c.getRecipePosition(), false).entrySet()) {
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
        Map<@Nullable String, Write> earlier = written.computeIfAbsent(coordinate, k -> new HashMap<>());
        for (String version : versions) {
            boolean moves = own.containsKey(version);
            Write before = earlier.get(version);
            boolean lost = moves && (planned != own || before != null && BY_VERSION.compare(own.get(version), before.getVersion()) < 0);
            boolean lostToEarlier = lost && planned == own;
            String plannedVersion = lostToEarlier ? before.getVersion() : planned.get(version);
            String recipeName = recipe == null ? "" : recipe.getInstanceName();
            if (moves && !lost) {
                earlier.put(version, new Write(own.get(version), recipeName));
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
        for (Set<Change> changes : upgrades.subMap(c.getRecipePosition(), false, end, false).values()) {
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
