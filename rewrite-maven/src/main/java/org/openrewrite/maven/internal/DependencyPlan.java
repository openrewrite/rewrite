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
package org.openrewrite.maven.internal;

import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.config.ScannedPreconditions.Applicability;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.table.DependencyExplain;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Parent;
import org.openrewrite.maven.tree.Profile;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.scheduling.RecipeRunCycle;
import org.openrewrite.semver.LatestRelease;

import java.lang.ref.WeakReference;
import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.internal.StringUtils.matchesGlob;
import static org.openrewrite.maven.internal.WrappedRecipes.editsWhatItScanned;

/**
 * What every recipe in this cycle asked for while scanning. The highest version is chosen, whoever asked for it.
 * <p>
 * {@link org.openrewrite.marketplace.RecipeClassLoader} loads this class from the host, so whatever recipes call here
 * must be public and take only types that come from the host too.
 */
public class DependencyPlan {
    private static final String CURRENT = DependencyPlan.class.getName();

    private static final Comparator<String> BY_VERSION = new LatestRelease(null)::compare;

    private final WeakReference<RecipeRunCycle<?>> cycle;

    // Keyed so that scanning a file twice records its requests once
    private final Map<RequestKey, Request> requests = new LinkedHashMap<>();

    private final Map<VersionLine, String> planned = new HashMap<>();
    private final Map<List<@Nullable Object>, MavenSettings> settings = new HashMap<>();

    // What each recipe does to dependencies and plugins, whether or not the scan found any
    private final NavigableMap<Integer, Upgrade> upgrades = new TreeMap<>();
    private final NavigableMap<Integer, List<Rename>> renames = new TreeMap<>();
    private final NavigableMap<Integer, Removal> removals = new TreeMap<>();
    private final Set<DependencyExplain.Row> explainedSinceScan = new HashSet<>();
    private boolean explained;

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
     * Say that the recipe running now is scanning a pom, so that the plan knows whether its preconditions hold there.
     */
    public void scanned(SourceFile pom) {
        RecipeRunCycle<?> c = cycle.get();
        if (c != null && !explained) {
            c.getPreconditions().scan(c.getCurrentRecipe(), pom);
        }
    }

    /**
     * Ask for a parent to be at least a version.
     *
     * @param parent   The parent with the version it has now.
     * @param selected The version chosen for {@code requested}, or null when nothing newer was found.
     */
    public void requestParent(SourceFile pom, ResolvedGroupArtifactVersion pomGav, Parent parent, String before, String requested, @Nullable String selected) {
        scanned(pom);
        GroupArtifact ga = parent.getGav().asGroupArtifact();
        request(new Slot(pom.getSourcePath(), "Parent", ga), ga, before, requested, emptyList(), ctx -> selected, pomGav, parent);
    }

    /**
     * Ask for a dependency, managed dependency or imported BOM to be at least a version.
     *
     * @param retainVersions What to keep managing if the new version of a BOM no longer does.
     * @param select         Chooses the version, once it is known that the recipe applies.
     */
    public void requestDependency(SourceFile pom, GroupArtifact dependency, @Nullable String before, String requested,
                                  @Nullable List<String> retainVersions, Select select) {
        scanned(pom);
        request(new Slot(pom.getSourcePath(), "Dependency", dependency), dependency, before, requested,
                retainVersions == null ? emptyList() : retainVersions, select, null, null);
    }

    /**
     * Ask for a property that sets the version of dependencies in other poms to be at least a version.
     */
    public void requestProperty(Path declaringPom, String property, GroupArtifact dependency, @Nullable String before, String requested, Select select) {
        request(new Slot(declaringPom, "Property " + property, null), dependency, before, requested, emptyList(), select, null, null);
    }

    /**
     * Say which dependencies the recipe upgrades, for those that other recipes add after the scan.
     */
    public void upgradesDependencies(String groupId, String artifactId, String requested, SelectFrom select) {
        upgrades("Dependency", groupId, artifactId, requested, select);
    }

    /**
     * Say which plugins the recipe upgrades.
     */
    public void upgradesPlugins(String groupId, String artifactId, String requested, SelectFrom select) {
        upgrades("Plugin", groupId, artifactId, requested, select);
    }

    private void upgrades(String kind, String groupId, String artifactId, String requested, SelectFrom select) {
        RecipeRunCycle<?> c = cycle.get();
        if (c != null) {
            upgrades.putIfAbsent(c.getRecipePosition(), new Upgrade(kind, groupId, artifactId, requested, c.getCurrentRecipe(), select));
        }
    }

    /**
     * Say which dependencies the recipe replaces with others. An upgrade before that can't leave the version to one
     * after it, which no longer finds the dependency.
     */
    public void renamesDependencies(SourceFile pom, String groupId, String artifactId) {
        scanned(pom);
        renames("Dependency", groupId, artifactId);
    }

    /**
     * Like {@link #renamesDependencies}, for plugins.
     */
    public void renamesPlugins(String groupId, String artifactId) {
        renames("Plugin", groupId, artifactId);
    }

    private void renames(String kind, String groupId, String artifactId) {
        RecipeRunCycle<?> c = cycle.get();
        if (c != null) {
            List<Rename> atPosition = renames.computeIfAbsent(c.getRecipePosition(), k -> new ArrayList<>());
            Rename rename = new Rename(kind, groupId, artifactId, c.getCurrentRecipe());
            if (!atPosition.contains(rename)) {
                atPosition.add(rename);
            }
        }
    }

    /**
     * Say which managed dependencies the recipe removes, whatever their scope.
     */
    public void removesManagedDependencies(String groupId, String artifactId) {
        RecipeRunCycle<?> c = cycle.get();
        if (c != null) {
            removals.putIfAbsent(c.getRecipePosition(), new Removal(groupId, artifactId, c.getCurrentRecipe()));
        }
    }

    /**
     * @return The settings to look up versions with for a pom, shared by every pom with the same settings.
     */
    @Nullable
    public MavenSettings settings(MavenResolutionResult mrr, ExecutionContext ctx) {
        MavenSettings effective = MavenExecutionContextView.view(ctx).effectiveSettings(mrr);
        // Two settings are always equal to each other, so compare what is in them
        return effective == null ? null : settings.computeIfAbsent(Arrays.asList(
                effective.getLocalRepository(),
                effective.getProfiles() == null ? null : effective.getProfiles().getProfiles(),
                effective.getActiveProfiles() == null ? null : effective.getActiveProfiles().getActiveProfiles(),
                effective.getMirrors() == null ? null : effective.getMirrors().getMirrors(),
                effective.getServers() == null ? null : effective.getServers().getServers(),
                effective.getProxies() == null ? null : effective.getProxies().getProxies()), k -> effective);
    }

    private void request(Slot slot, GroupArtifact dependency, @Nullable String before, String requested, List<String> retainVersions,
                         Select select, @Nullable ResolvedGroupArtifactVersion pomGav, @Nullable Parent parent) {
        RecipeRunCycle<?> c = cycle.get();
        Recipe recipe = c == null ? null : c.getCurrentRecipe();
        if (recipe != null && !explained) {
            requests.putIfAbsent(new RequestKey(c.getRecipePosition(), slot),
                    new Request(dependency, before, requested, retainVersions, recipe, pomGav, parent, select, null, false, -1));
        }
    }

    /**
     * Settle the plan and write one row per request, the first time this is called in a cycle.
     */
    public void explain(ExecutionContext ctx) {
        if (explained) {
            return;
        }
        explained = true;
        dropInapplicableRequests();
        requests.replaceAll((key, request) -> request.withRenamedAt(lastRename(key, request.getDependency())));
        requests.replaceAll((key, request) -> {
            try {
                return request.withSelected(requireNonNull(request.getSelect()).select(ctx)).withSelect(null);
            } catch (MavenDownloadingException ignored) {
                // The recipe asks again when it edits the pom, and reports the failure there
                return request.withLookupFailed(true).withSelect(null);
            }
        });
        requests.forEach((key, request) -> {
            if (request.getSelected() != null) {
                planned.merge(request.line(key), request.getSelected(), (v1, v2) -> BY_VERSION.compare(v1, v2) < 0 ? v2 : v1);
            }
        });
        DependencyExplain table = new DependencyExplain();
        requests.forEach((key, request) -> {
            String plannedVersion = planned.get(request.line(key));
            String outcome;
            String reason;
            if (request.getSelected() == null) {
                outcome = "No change";
                reason = request.isLookupFailed() ? "Looking up versions failed" : "No newer version matches the request";
            } else if (BY_VERSION.compare(request.getSelected(), plannedVersion) < 0) {
                outcome = "Superseded";
                reason = asksForHigher(requests.entrySet().stream()
                        .filter(e -> e.getValue().line(e.getKey()).equals(request.line(key)) &&
                                     plannedVersion.equals(e.getValue().getSelected()))
                        .findFirst().orElseThrow(IllegalStateException::new).getValue().getRecipe());
            } else {
                outcome = "Chosen";
                reason = whyChosen(key, request);
            }
            table.insertRow(ctx, new DependencyExplain.Row(
                    key.getSlot().getPom().toString(),
                    request.getDependency().getGroupId(),
                    request.getDependency().getArtifactId(),
                    request.getRequested(),
                    request.getBefore(),
                    plannedVersion,
                    key.getSlot().getSetBy(),
                    outcome,
                    reason,
                    request.getRecipe().getInstanceName()));
        });
    }

    private String whyChosen(RequestKey key, Request request) {
        for (Map.Entry<RequestKey, Request> later : requests.entrySet()) {
            // Only a rename puts requests for the same place on different lines
            if (later.getKey().getRecipePosition() > key.getRecipePosition() && later.getKey().getSlot().equals(key.getSlot()) &&
                later.getValue().getRenamedAt() > request.getRenamedAt() && later.getValue().getSelected() != null &&
                BY_VERSION.compare(request.getSelected(), later.getValue().getSelected()) < 0) {
                return asksForHigher(later.getValue().getRecipe()) +
                       renamedFirst(renames.get(later.getValue().getRenamedAt()).get(0).getRecipe());
            }
        }
        for (Map.Entry<RequestKey, Request> other : requests.entrySet()) {
            if (other.getValue().isLookupFailed() && other.getValue().line(other.getKey()).equals(request.line(key))) {
                return mayAskForHigher(other.getValue().getRecipe());
            }
        }
        return "No recipe asks for a higher version";
    }

    private static String asksForHigher(Recipe recipe) {
        return recipe.getInstanceName() + " asks for a higher version";
    }

    private static String mayAskForHigher(Recipe recipe) {
        return recipe.getInstanceName() + " may ask for a higher version, but looking up versions failed";
    }

    private static String renamedFirst(Recipe recipe) {
        return ", but " + recipe.getInstanceName() + " replaces the dependency first";
    }

    /**
     * @param current The dependency as declared now, or without a version if it declares none.
     * @param own     Chooses the version that the recipe running now asks for.
     * @return A later version that another recipe is going to write, or null for the recipe running now to go ahead.
     */
    @Nullable
    public String laterDependencyVersion(SourceFile pom, GroupArtifactVersion current, MavenResolutionResult mrr, Select own,
                                         ExecutionContext ctx) throws MavenDownloadingException {
        explain(ctx);
        RequestKey key = ownKey(new Slot(pom.getSourcePath(), "Dependency", current.asGroupArtifact()));
        Request request = requests.get(key);
        return request != null && !request.isLookupFailed() ? laterVersion(key) : laterVersion("Dependency", pom, current, mrr, own, ctx);
    }

    /**
     * Like {@link #laterDependencyVersion}, for a plugin.
     */
    @Nullable
    public String laterPluginVersion(SourceFile pom, GroupArtifactVersion current, MavenResolutionResult mrr, Select own,
                                     ExecutionContext ctx) throws MavenDownloadingException {
        return laterVersion("Plugin", pom, current, mrr, own, ctx);
    }

    /**
     * Like {@link #laterDependencyVersion}, for a property.
     */
    @Nullable
    public String laterPropertyVersion(Path declaringPom, String property, ExecutionContext ctx) {
        explain(ctx);
        return laterVersion(ownKey(new Slot(declaringPom, "Property " + property, null)));
    }

    /**
     * Whether adding a managed dependency can be skipped, since a later recipe removes it and no pom that would
     * inherit it declares the dependency.
     */
    public boolean isManagedOnlyUntilRemoved(SourceFile pom, GroupArtifact managed, String requested, MavenResolutionResult mrr, ExecutionContext ctx) {
        RecipeRunCycle<?> c = cycle.get();
        if (c == null || isDeclared(managed, mrr)) {
            return false;
        }
        int end = nextRename("Dependency", managed, pom);
        for (Removal removal : removals.subMap(c.getRecipePosition(), false, end, false).values()) {
            if (matchesGlob(managed.getGroupId(), removal.getGroupId()) && matchesGlob(managed.getArtifactId(), removal.getArtifactId()) &&
                applies(removal.getRecipe(), pom)) {
                explainSinceScan(new DependencyExplain.Row(pom.getSourcePath().toString(), managed.getGroupId(), managed.getArtifactId(),
                        requested, null, null, "Managed dependency", "Superseded", removal.getRecipe().getInstanceName() + " removes it later",
                        c.getCurrentRecipe().getInstanceName()), ctx);
                return true;
            }
        }
        return false;
    }

    private static boolean isDeclared(GroupArtifact ga, MavenResolutionResult mrr) {
        ResolvedPom pom = mrr.getPom();
        for (Dependency dependency : ListUtils.concatAll(pom.getRequestedDependencies(), pom.getRequested().getDependencies())) {
            if (ga.getGroupId().equals(pom.getValue(dependency.getGroupId())) &&
                ga.getArtifactId().equals(pom.getValue(dependency.getArtifactId()))) {
                return true;
            }
        }
        for (Profile profile : pom.getRequested().getProfiles()) {
            for (Dependency dependency : profile.getDependencies()) {
                if (ga.getGroupId().equals(pom.getValue(dependency.getGroupId())) &&
                    ga.getArtifactId().equals(pom.getValue(dependency.getArtifactId()))) {
                    return true;
                }
            }
        }
        for (MavenResolutionResult module : mrr.getModules()) {
            if (isDeclared(ga, module)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return The position of the next recipe that renames the dependency, or the highest integer.
     */
    private int nextRename(String kind, GroupArtifact ga, SourceFile pom) {
        RecipeRunCycle<?> c = requireNonNull(cycle.get());
        for (Map.Entry<Integer, List<Rename>> atPosition : renames.tailMap(c.getRecipePosition(), false).entrySet()) {
            for (Rename rename : atPosition.getValue()) {
                if (rename.matches(kind, ga) && c.getPreconditions().isApplicable(rename.getRecipe(), pom)) {
                    return atPosition.getKey();
                }
            }
        }
        return Integer.MAX_VALUE;
    }

    /**
     * Say that the recipe running now upgrades a parent it has no plan for, as when its preconditions depend on every
     * source file.
     */
    public void upgradesParentUnplanned(SourceFile pom, GroupArtifactVersion parent, String requested, String selected, ExecutionContext ctx) {
        RecipeRunCycle<?> c = cycle.get();
        Recipe recipe = c == null ? null : c.getCurrentRecipe();
        explainSinceScan(new DependencyExplain.Row(pom.getSourcePath().toString(), parent.getGroupId(), parent.getArtifactId(), requested,
                parent.getVersion(), selected, "Parent", "Chosen", "Only decided while editing",
                recipe == null ? "" : recipe.getInstanceName()), ctx);
    }

    private void explainSinceScan(DependencyExplain.Row row, ExecutionContext ctx) {
        if (explainedSinceScan.add(row)) {
            new DependencyExplain().insertRow(ctx, row);
        }
    }

    private RequestKey ownKey(Slot slot) {
        RecipeRunCycle<?> c = cycle.get();
        return new RequestKey(c == null ? -1 : c.getRecipePosition(), slot);
    }

    private @Nullable String laterVersion(RequestKey key) {
        Request own = requests.get(key);
        if (own == null || own.getSelected() == null) {
            return null;
        }
        String plannedVersion = requireNonNull(planned.get(own.line(key)));
        return BY_VERSION.compare(own.getSelected(), plannedVersion) < 0 ? plannedVersion : null;
    }

    /**
     * For what the scan didn't make a request for, such as a dependency that an earlier recipe added.
     */
    private @Nullable String laterVersion(String kind, SourceFile pom, GroupArtifactVersion current, MavenResolutionResult mrr,
                                          Select own, ExecutionContext ctx) throws MavenDownloadingException {
        RecipeRunCycle<?> c = cycle.get();
        String ownVersion = c == null || current.getVersion() == null ? null : own.select(ctx);
        if (ownVersion == null) {
            return null;
        }
        GroupArtifact ga = current.asGroupArtifact();
        int position = c.getRecipePosition();
        int end = nextRename(kind, ga, pom);
        String highest = ownVersion;
        String reason = "No recipe asks for a higher version";
        for (Map.Entry<Integer, Upgrade> later : upgrades.tailMap(position, false).entrySet()) {
            Upgrade upgrade = later.getValue();
            boolean renamed = later.getKey() >= end;
            if (renamed && !highest.equals(ownVersion)) {
                break;
            }
            if (!upgrade.matches(kind, ga)) {
                continue;
            }
            try {
                String version = upgrade.getSelect().select(current, mrr, ctx);
                if (version != null && BY_VERSION.compare(highest, version) < 0 && applies(upgrade.getRecipe(), pom)) {
                    reason = asksForHigher(upgrade.getRecipe());
                    if (renamed) {
                        reason += renamedFirst(renames.get(end).get(0).getRecipe());
                        break;
                    }
                    highest = version;
                }
            } catch (MavenDownloadingException ignored) {
                // The later recipe reports it
                if (highest.equals(ownVersion) && applies(upgrade.getRecipe(), pom)) {
                    reason = mayAskForHigher(upgrade.getRecipe());
                }
            }
        }
        boolean superseded = !highest.equals(ownVersion);
        Upgrade asked = upgrades.get(position);
        explainSinceScan(new DependencyExplain.Row(pom.getSourcePath().toString(), ga.getGroupId(), ga.getArtifactId(),
                asked == null ? ownVersion : asked.getRequested(), current.getVersion(), highest, kind,
                superseded ? "Superseded" : "Chosen", reason,
                c.getCurrentRecipe().getInstanceName()), ctx);
        return superseded ? highest : null;
    }

    /**
     * What every recipe that asked for a BOM wants kept, since the superseded ones no longer do it themselves.
     */
    public List<String> retainVersions(Path pom, GroupArtifact bom, ExecutionContext ctx) {
        explain(ctx);
        Slot slot = new Slot(pom, "Dependency", bom);
        return requests.entrySet().stream()
                .filter(e -> e.getKey().getSlot().equals(slot) && e.getValue().getSelected() != null)
                .flatMap(e -> e.getValue().getRetainVersions().stream())
                .distinct()
                .collect(toList());
    }

    /**
     * What the recipe running now does to the parent of each pom it made a request for.
     */
    public List<ParentWrite> parentWrites(ExecutionContext ctx) {
        explain(ctx);
        RecipeRunCycle<?> c = cycle.get();
        if (c == null) {
            return emptyList();
        }
        List<ParentWrite> result = new ArrayList<>();
        requests.forEach((key, request) -> {
            if (key.getRecipePosition() != c.getRecipePosition() || request.getSelected() == null || request.getParent() == null) {
                return;
            }
            String plannedVersion = requireNonNull(planned.get(request.line(key)));
            List<Map.Entry<RequestKey, Request>> forSameParent = requests.entrySet().stream()
                    .filter(e -> e.getKey().getSlot().equals(key.getSlot()) && e.getValue().getSelected() != null)
                    .collect(toList());
            int writer = forSameParent.stream()
                    .filter(e -> plannedVersion.equals(e.getValue().getSelected()))
                    .findFirst()
                    .map(e -> e.getKey().getRecipePosition())
                    .orElse(-1);
            List<String> passedOver = forSameParent.stream()
                    .map(e -> e.getValue().getSelected())
                    .filter(version -> !plannedVersion.equals(version))
                    .distinct()
                    .sorted(BY_VERSION.reversed())
                    .collect(toList());
            result.add(new ParentWrite(key.getSlot().getPom(), requireNonNull(request.getPomGav()), request.getParent(),
                    writer == key.getRecipePosition() ? plannedVersion : null, passedOver));
        });
        return result;
    }

    @Value
    public static class ParentWrite {
        Path pom;
        ResolvedGroupArtifactVersion pomGav;

        /**
         * The parent before any recipe ran.
         */
        Parent parent;

        /**
         * The version to write, or null to leave the parent to another recipe.
         */
        @Nullable
        String version;

        /**
         * The versions that lost to the planned one, newest first.
         */
        List<String> passedOver;
    }

    /**
     * Drop the requests of recipes whose preconditions don't apply, which is only known once scanning is done.
     */
    private void dropInapplicableRequests() {
        RecipeRunCycle<?> c = cycle.get();
        if (c != null) {
            requests.entrySet().removeIf(e ->
                    !editsWhatItScanned(e.getValue().getRecipe()) ||
                    c.getPreconditions().getApplicability(e.getValue().getRecipe(), e.getKey().getSlot().getPom()) != Applicability.APPLICABLE);
        }
    }

    /**
     * @return The position of the last recipe before the request that renames the dependency, or -1.
     */
    private int lastRename(RequestKey key, GroupArtifact dependency) {
        RecipeRunCycle<?> c = cycle.get();
        for (Map.Entry<Integer, List<Rename>> atPosition : renames.headMap(key.getRecipePosition(), false).descendingMap().entrySet()) {
            for (Rename rename : atPosition.getValue()) {
                if (rename.matches(key.getSlot().getSetBy(), dependency) &&
                    c != null && c.getPreconditions().getApplicability(rename.getRecipe(), key.getSlot().getPom()) != Applicability.NOT_APPLICABLE) {
                    return atPosition.getKey();
                }
            }
        }
        return -1;
    }

    private boolean applies(Recipe recipe, SourceFile pom) {
        RecipeRunCycle<?> c = cycle.get();
        return c != null && editsWhatItScanned(recipe) && c.getPreconditions().isApplicable(recipe, pom);
    }

    /**
     * Kept until every file has been scanned, so an implementation must not hold a visitor, tree or model. Neither
     * must a {@link SelectFrom}.
     */
    public interface Select {
        @Nullable
        String select(ExecutionContext ctx) throws MavenDownloadingException;
    }

    public interface SelectFrom {
        @Nullable
        String select(GroupArtifactVersion current, MavenResolutionResult mrr, ExecutionContext ctx) throws MavenDownloadingException;
    }

    @Value
    private static class Upgrade {
        String kind;
        String groupId;
        String artifactId;
        String requested;
        Recipe recipe;
        SelectFrom select;

        boolean matches(String kind, GroupArtifact ga) {
            return this.kind.equals(kind) && matchesGlob(ga.getGroupId(), groupId) && matchesGlob(ga.getArtifactId(), artifactId);
        }
    }

    @Value
    private static class Removal {
        String groupId;
        String artifactId;
        Recipe recipe;
    }

    @Value
    private static class Rename {
        String kind;
        String groupId;
        String artifactId;
        Recipe recipe;

        boolean matches(String kind, GroupArtifact ga) {
            return this.kind.equals(kind) && matchesGlob(ga.getGroupId(), groupId) && matchesGlob(ga.getArtifactId(), artifactId);
        }
    }

    /**
     * One place that holds a version.
     */
    @Value
    private static class Slot {
        Path pom;
        String setBy;

        /**
         * Null for a property, since several dependencies can share it.
         */
        @Nullable
        GroupArtifact dependency;
    }

    /**
     * The requests that compete for one place. A rename starts a new one.
     */
    @Value
    private static class VersionLine {
        Slot slot;
        int renamedAt;
    }

    @Value
    private static class RequestKey {
        int recipePosition;
        Slot slot;
    }

    @Value
    private static class Request {
        GroupArtifact dependency;

        @Nullable
        String before;

        String requested;
        List<String> retainVersions;
        Recipe recipe;

        @Nullable
        ResolvedGroupArtifactVersion pomGav;

        @Nullable
        Parent parent;

        @With
        @Nullable
        Select select;

        @With
        @Nullable
        String selected;

        @With
        boolean lookupFailed;

        @With
        int renamedAt;

        VersionLine line(RequestKey key) {
            return new VersionLine(key.getSlot(), renamedAt);
        }
    }
}
