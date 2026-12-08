/*
 * Copyright 2022 the original author or authors.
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
package org.openrewrite.maven.utilities;

import lombok.Getter;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.Validated;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.AddManagedDependencyVisitor;
import org.openrewrite.maven.ChangeDependencyGroupIdAndArtifactId;
import org.openrewrite.maven.MavenVisitor;
import org.openrewrite.maven.search.FindDependency;
import org.openrewrite.maven.search.FindManagedDependency;
import org.openrewrite.maven.tree.*;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.internal.StringUtils.matchesGlob;

public class RetainVersions {

    /**
     * Validates that every non-blank entry of a GAV list option consists of a group ID, an artifact ID,
     * and optionally a version. Blank entries are tolerated, as they are ignored when the recipe runs.
     */
    public static Validated<Object> validate(String optionName, @Nullable List<String> gavs) {
        Validated<Object> validated = Validated.none();
        if (gavs != null) {
            for (int i = 0; i < gavs.size(); i++) {
                String gav = gavs.get(i);
                if (StringUtils.isBlank(gav)) {
                    continue;
                }
                validated = validated.and(Validated.test(
                        String.format("%s[%d]", optionName, i),
                        "did not look like a two-or-three-part GAV",
                        gav,
                        maybeGav -> {
                            int gavParts = maybeGav.split(":").length;
                            return gavParts == 2 || gavParts == 3;
                        }));
            }
        }
        return validated;
    }

    /**
     * Returns a list of recipes which can be applied to add explicit versions
     * for dependencies matching the GAVs in param `retainVersions`
     */
    public static List<Recipe> plan(MavenVisitor<?> visitor, List<String> retainVersions) {
        return plan(visitor, retainVersions, emptyList(), null, null);
    }

    /**
     * The explicit versions of {@link #plan(MavenVisitor, List)}, followed by a managed entry for each of
     * {@code forModules} that the pom does not already manage. A dependency without a version that one of those
     * entries manages keeps no version of its own, unless a GAV that names a version matches only dependencies
     * without one, as that GAV sets its version on all of them.
     */
    public static List<TreeVisitor<?, ExecutionContext>> plan(MavenVisitor<?> visitor, List<String> retainVersions,
                                                             List<ResolvedManagedDependency> forModules) {
        return plan(visitor, retainVersions, forModules, null);
    }

    /**
     * {@link #plan(MavenVisitor, List, List)}, giving explicit versions only to the dependencies in {@code only}, when
     * it is not null, such as those whose management an upgrade drops.
     */
    public static List<TreeVisitor<?, ExecutionContext>> plan(MavenVisitor<?> visitor, List<String> retainVersions,
                                                             List<ResolvedManagedDependency> forModules,
                                                             @Nullable Set<GroupArtifact> only) {
        Xml.Document document = visitor.getCursor().firstEnclosingOrThrow(Xml.Document.class);
        // AddManagedDependencyVisitor adds nothing for a groupId and artifactId the pom already manages.
        Set<GroupArtifact> addedGroupArtifacts = new HashSet<>();
        List<ResolvedManagedDependency> added = new ArrayList<>();
        for (ResolvedManagedDependency dependency : forModules) {
            if (FindManagedDependency.find(document, dependency.getGroupId(), dependency.getArtifactId()).isEmpty() &&
                addedGroupArtifacts.add(new GroupArtifact(dependency.getGroupId(), dependency.getArtifactId()))) {
                added.add(dependency);
            }
        }
        List<TreeVisitor<?, ExecutionContext>> visitors = new ArrayList<>();
        for (Recipe recipe : plan(visitor, retainVersions, added,
                document.getMarkers().findFirst(MavenResolutionResult.class).map(MavenResolutionResult::getPom).orElse(null), only)) {
            visitors.add(recipe.getVisitor());
        }
        for (ResolvedManagedDependency dependency : added) {
            visitors.add(new AddManagedDependencyVisitor(dependency.getGroupId(), dependency.getArtifactId(),
                    requireNonNull(dependency.getVersion()), dependency.getScope() == null ? null :
                    dependency.getScope().toString().toLowerCase(), dependency.getType(), dependency.getClassifier(), null));
        }
        return visitors;
    }

    private static List<Recipe> plan(MavenVisitor<?> visitor, List<String> retainVersions,
                                     List<ResolvedManagedDependency> managedHere, @Nullable ResolvedPom pom,
                                     @Nullable Set<GroupArtifact> only) {
        List<Recipe> recipes = new ArrayList<>();
        for (String gav : retainVersions) {
            if (StringUtils.isBlank(gav)) {
                continue;
            }
            String[] split = gav.split(":");
            String requestedRetainedGroupId = split[0];
            String requestedRetainedArtifactId = split[1];
            String requestedRetainedVersion = split.length == 3 ? split[2] : null;
            Set<Xml.Tag> existingDependencies = new LinkedHashSet<>(FindDependency.find(
                    visitor.getCursor().firstEnclosingOrThrow(Xml.Document.class),
                    requestedRetainedGroupId, requestedRetainedArtifactId));
            if (only != null) {
                existingDependencies.removeIf(tag -> !only.contains(new GroupArtifact(
                        value(pom, tag.getChildValue("groupId").orElse(null)),
                        value(pom, tag.getChildValue("artifactId").orElse(null)))));
            }

            // optimization for glob GAVs: more efficient to use one CDGIAAI recipe if they all will have the same version anyway
            if (only == null && requestedRetainedVersion != null &&
                noneMatch(existingDependencies, it -> it.getChild("version").isPresent())) {
                recipes.add(new ChangeDependencyGroupIdAndArtifactId(requestedRetainedGroupId, requestedRetainedArtifactId, null, null,
                        requestedRetainedVersion, null, true, true));
                continue;
            }

            for (Xml.Tag existingDependency : existingDependencies) {
                String retainedGroupId = existingDependency.getChildValue("groupId")
                        .orElseThrow(() -> new IllegalStateException("Dependency tag must have groupId"));
                String retainedArtifactId = existingDependency.getChildValue("artifactId")
                        .orElseThrow(() -> new IllegalStateException("Dependency tag must have artifactId"));
                String retainedVersion = requestedRetainedVersion;

                if (pom != null && !existingDependency.getChildValue("version").isPresent() &&
                    isManagedBy(managedHere, pom, existingDependency)) {
                    continue;
                }
                if (retainedVersion == null) {
                    if (existingDependency.getChildValue("version").isPresent()) {
                        continue;
                    } else {
                        ResolvedManagedDependency managedDependency = visitor.findManagedDependency(
                                retainedGroupId, retainedArtifactId);
                        retainedVersion = Objects.requireNonNull(managedDependency, String.format(
                                "'%s' from 'retainVersions' did not have a version specified and was not in the project's dependency management",
                                gav)).getVersion();

                    }
                }
                recipes.add(new ChangeDependencyGroupIdAndArtifactId(retainedGroupId, retainedArtifactId, null, null,
                        retainedVersion, null, true, true));
            }
        }
        return recipes;
    }

    /**
     * Retain management dropped by an upgraded BOM on behalf of descendant modules. The importing
     * POM owns this management: restoring it there leaves explicit dependency versions and child
     * dependency-management overrides in place.
     *
     * @deprecated Plans from the importing pom's own view of its modules, so a module importing the same BOM, or
     * another BOM managing the dependency, is not respected. Use
     * {@link #planForModules(Map)}.
     */
    @Deprecated
    public static List<ResolvedManagedDependency> planForModules(MavenResolutionResult importer,
                                                                ResolvedGroupArtifactVersion oldBom,
                                                                ResolvedPom newBom,
                                                                List<String> retainVersions) {
        Map<GroupArtifactClassifierType, ResolvedManagedDependency> retained = new LinkedHashMap<>();
        for (ResolvedManagedDependency managed : importer.getPom().getDependencyManagement()) {
            if (!oldBom.equals(managed.getBomGav()) ||
                newBom.getManagedDependency(managed.getGroupId(), managed.getArtifactId(),
                        managed.getType(), managed.getClassifier()) != null) {
                continue;
            }
            for (String gav : retainVersions) {
                if (StringUtils.isBlank(gav)) {
                    continue;
                }
                String[] parts = gav.split(":");
                if (matchesGlob(managed.getGroupId(), parts[0]) && matchesGlob(managed.getArtifactId(), parts[1]) &&
                    usedByDescendant(importer, managed)) {
                    ResolvedManagedDependency dependency = parts.length == 3 ?
                            managed.withGav(managed.getGav().withVersion(parts[2])) : managed;
                    retained.put(new GroupArtifactClassifierType(managed.getGroupId(), managed.getArtifactId(),
                            managed.getClassifier(), managed.getType()), dependency);
                }
            }
        }
        return new ArrayList<>(retained.values());
    }

    /**
     * What one pom adds to retain management dropped by an upgraded BOM: managed entries, and versions for its own
     * dependencies given as {@code group:artifact:version}.
     */
    @Getter
    public static class Retention {
        private final List<ResolvedManagedDependency> managed = new ArrayList<>();
        private final List<String> versions = new ArrayList<>();
    }

    /**
     * What retention needs to know about one pom, as it was before any pom was changed, limited to the dependencies
     * that versions are retained for.
     */
    @Value
    public static class Module {
        Path sourcePath;

        @Nullable
        Path parent;

        List<Path> modules;
        Set<GroupArtifact> importedBoms;
        Map<GroupArtifact, ResolvedManagedDependency> managed;
        Set<GroupArtifact> declaredWithoutVersion;
        Set<GroupArtifact> dependencies;

        /**
         * Management of retained dependencies that this pom's own imports drop when they are upgraded.
         */
        List<ResolvedManagedDependency> dropped;

        public static Module of(MavenResolutionResult mrr, List<String> retainVersions,
                                List<ResolvedManagedDependency> dropped) {
            ResolvedPom pom = mrr.getPom();
            MavenResolutionResult parentMrr = mrr.getParent();
            List<Path> modules = new ArrayList<>();
            for (MavenResolutionResult module : mrr.getModules()) {
                if (module.getPom().getRequested().getSourcePath() != null) {
                    modules.add(module.getPom().getRequested().getSourcePath());
                }
            }
            Set<GroupArtifact> importedBoms = new HashSet<>();
            for (ManagedDependency requested : pom.getRequested().getDependencyManagement()) {
                if (requested instanceof ManagedDependency.Imported) {
                    importedBoms.add(new GroupArtifact(String.valueOf(pom.getValue(requested.getGroupId())),
                            String.valueOf(pom.getValue(requested.getArtifactId()))));
                }
            }
            Map<GroupArtifact, ResolvedManagedDependency> managed = new HashMap<>();
            for (ResolvedManagedDependency entry : pom.getDependencyManagement()) {
                if (isRetained(entry.getGroupId(), entry.getArtifactId(), retainVersions)) {
                    managed.putIfAbsent(new GroupArtifact(entry.getGroupId(), entry.getArtifactId()), entry);
                }
            }
            Set<GroupArtifact> declaredWithoutVersion = declaredWithoutVersion(pom, retainVersions);
            Set<GroupArtifact> dependencies = new HashSet<>();
            for (List<ResolvedDependency> scoped : mrr.getDependencies().values()) {
                for (ResolvedDependency dependency : scoped) {
                    if (isRetained(dependency.getGroupId(), dependency.getArtifactId(), retainVersions)) {
                        dependencies.add(new GroupArtifact(dependency.getGroupId(), dependency.getArtifactId()));
                    }
                }
            }
            return new Module(requireNonNull(pom.getRequested().getSourcePath()),
                    parentMrr == null ? null : parentMrr.getPom().getRequested().getSourcePath(),
                    modules, importedBoms, managed, declaredWithoutVersion, dependencies, dropped);
        }

        @Nullable
        ResolvedManagedDependency managed(GroupArtifact ga) {
            return managed.get(ga);
        }
    }

    /**
     * The retained dependencies {@code pom} declares without a version.
     */
    public static Set<GroupArtifact> declaredWithoutVersion(ResolvedPom pom, List<String> retainVersions) {
        Set<GroupArtifact> declaredWithoutVersion = new HashSet<>();
        for (Dependency dependency : pom.getRequested().getDependencies()) {
            String groupId = pom.getValue(dependency.getGroupId());
            String artifactId = pom.getValue(dependency.getArtifactId());
            if (dependency.getVersion() == null && groupId != null && artifactId != null &&
                isRetained(groupId, artifactId, retainVersions)) {
                declaredWithoutVersion.add(new GroupArtifact(groupId, artifactId));
            }
        }
        return declaredWithoutVersion;
    }

    /**
     * The retained dependencies {@code document} declares without a version, which may differ from its model when an
     * earlier recipe removed a version without updating the model.
     */
    public static Set<GroupArtifact> declaredWithoutVersion(Xml.Document document, ResolvedPom pom, List<String> retainVersions) {
        Set<GroupArtifact> declaredWithoutVersion = new HashSet<>();
        for (String gav : retainVersions) {
            if (StringUtils.isBlank(gav)) {
                continue;
            }
            String[] parts = gav.split(":");
            for (Xml.Tag dependency : FindDependency.find(document, parts[0], parts[1])) {
                if (!dependency.getChild("version").isPresent()) {
                    declaredWithoutVersion.add(new GroupArtifact(value(pom, dependency.getChildValue("groupId").orElse(null)),
                            value(pom, dependency.getChildValue("artifactId").orElse(null))));
                }
            }
        }
        return declaredWithoutVersion;
    }

    /**
     * Versions, as {@code group:artifact:version}, for dependencies that {@code module} declares without a version
     * only after an earlier recipe changed it, so that no plan made before any pom was changed retains them, and
     * whose management an ancestor's upgraded import drops without the ancestor retaining it.
     */
    public static List<String> planForNewUsers(Module module, Set<GroupArtifact> declaredWithoutVersion,
                                               Map<Path, Module> modules) {
        List<String> versions = new ArrayList<>();
        for (GroupArtifact ga : declaredWithoutVersion) {
            ResolvedManagedDependency entry = module.managed(ga);
            ResolvedGroupArtifactVersion bom = entry == null ? null : entry.getBomGav();
            if (module.getDeclaredWithoutVersion().contains(ga) || bom == null) {
                continue;
            }
            GroupArtifact bomGa = new GroupArtifact(bom.getGroupId(), bom.getArtifactId());
            Module importer = importerOf(module, null, bomGa, modules);
            if (importer == null || importer == module) {
                continue;
            }
            for (ResolvedManagedDependency dropped : importer.getDropped()) {
                if (ga.getGroupId().equals(dropped.getGroupId()) && ga.getArtifactId().equals(dropped.getArtifactId()) &&
                    !retainsItself(importer, ga, modules)) {
                    versions.add(ga.getGroupId() + ":" + ga.getArtifactId() + ":" + dropped.getVersion());
                    break;
                }
            }
        }
        return versions;
    }

    private static boolean retainsItself(Module importer, GroupArtifact ga, Map<Path, Module> modules) {
        for (ResolvedManagedDependency managed : planForImporter(importer, importer.getDropped(), modules)) {
            if (ga.getGroupId().equals(managed.getGroupId()) && ga.getArtifactId().equals(managed.getArtifactId())) {
                return true;
            }
        }
        return false;
    }

    /**
     * The management of retained dependencies that {@code mrr}'s import of {@code oldBom} drops when upgraded to
     * {@code newBom}, with the version a retained GAV names, if any.
     */
    public static List<ResolvedManagedDependency> dropped(MavenResolutionResult mrr, ResolvedGroupArtifactVersion oldBom,
                                                          ResolvedPom newBom, List<String> retainVersions) {
        List<ResolvedManagedDependency> dropped = new ArrayList<>();
        for (ResolvedManagedDependency managed : mrr.getPom().getDependencyManagement()) {
            if (oldBom.equals(managed.getBomGav()) &&
                newBom.getManagedDependency(managed.getGroupId(), managed.getArtifactId(),
                        managed.getType(), managed.getClassifier()) == null) {
                ResolvedManagedDependency retained = retained(managed, retainVersions);
                if (retained != null) {
                    dropped.add(retained);
                }
            }
        }
        return dropped;
    }

    /**
     * Plan what each pom adds to retain the management its imports, or its ancestors' imports, drop. Every pom is
     * planned from {@code modules}, as they were before any pom was changed, so the outcome is the same in whichever
     * order the poms are visited.
     * <p>
     * A version is retained where its management came from: by the importing pom on behalf of the modules relying on
     * its import, while a module importing the same BOM itself retains its own versions. Where a managed entry in the
     * importing pom would override a module whose management comes from another BOM, the modules relying on the
     * import retain their versions instead, or, when the importing pom uses the dependency itself, the pom importing
     * the other BOM keeps the version it has.
     */
    public static Map<Path, Retention> planForModules(Map<Path, Module> modules) {
        Map<Path, Retention> plan = new HashMap<>();
        for (Module importer : modules.values()) {
            place(importer, importer.getDropped(), modules, plan, false);
        }
        return plan;
    }

    /**
     * The managed entries {@code importer} adds itself to retain what its upgraded imports drop. These are planned
     * when the importer is visited, from its {@code dropped} management as it is after earlier recipes changed it, so
     * that the version retained is the one managed just before this upgrade. What other poms add is planned by
     * {@link #planForModules(Map)}.
     */
    public static List<ResolvedManagedDependency> planForImporter(Module importer, List<ResolvedManagedDependency> dropped,
                                                                  Map<Path, Module> modules) {
        Map<Path, Retention> plan = new HashMap<>();
        place(importer, dropped, modules, plan, true);
        Retention retention = plan.get(importer.getSourcePath());
        return retention == null ? emptyList() : retention.managed;
    }

    private static void place(Module importer, List<ResolvedManagedDependency> dropped, Map<Path, Module> modules,
                              Map<Path, Retention> plan, boolean importerOnly) {
        for (ResolvedManagedDependency retained : dropped) {
            ResolvedGroupArtifactVersion oldBom = requireNonNull(retained.getBomGav());
            GroupArtifact ga = new GroupArtifact(retained.getGroupId(), retained.getArtifactId());
            List<Module> users = new ArrayList<>();
            collectUsers(importer, oldBom, ga, modules, users);
            Set<Module> otherSources = new LinkedHashSet<>();
            collectOtherSources(importer, importer, oldBom, ga, modules, otherSources);
            if (otherSources.isEmpty()) {
                if (importerOnly && !users.isEmpty()) {
                    retention(plan, importer).managed.add(retained);
                }
            } else if (importer.getDeclaredWithoutVersion().contains(ga)) {
                if (importerOnly) {
                    retention(plan, importer).managed.add(retained);
                } else {
                    keepVersions(otherSources, ga, plan);
                }
            } else if (!importerOnly) {
                for (Module user : users) {
                    if (user.getModules().isEmpty()) {
                        retention(plan, user).versions.add(ga.getGroupId() + ":" + ga.getArtifactId() + ":" +
                                                          retained.getVersion());
                    } else {
                        retention(plan, user).managed.add(retained);
                        Set<Module> underUser = new LinkedHashSet<>();
                        collectOtherSources(user, user, oldBom, ga, modules, underUser);
                        keepVersions(underUser, ga, plan);
                    }
                }
            }
        }
    }

    private static boolean isRetained(String groupId, String artifactId, List<String> retainVersions) {
        for (String gav : retainVersions) {
            if (!StringUtils.isBlank(gav)) {
                String[] parts = gav.split(":");
                if (matchesGlob(groupId, parts[0]) && matchesGlob(artifactId, parts[1])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static @Nullable ResolvedManagedDependency retained(ResolvedManagedDependency managed, List<String> retainVersions) {
        ResolvedManagedDependency retained = null;
        for (String gav : retainVersions) {
            if (StringUtils.isBlank(gav)) {
                continue;
            }
            String[] parts = gav.split(":");
            if (matchesGlob(managed.getGroupId(), parts[0]) && matchesGlob(managed.getArtifactId(), parts[1])) {
                retained = parts.length == 3 ? managed.withGav(managed.getGav().withVersion(parts[2])) : managed;
            }
        }
        return retained;
    }

    /**
     * Modules below {@code pom} whose management of {@code ga} comes from the importing pom's import, and that
     * declare it without a version. A module importing the same BOM itself retains its own versions.
     */
    private static void collectUsers(Module pom, ResolvedGroupArtifactVersion oldBom, GroupArtifact ga,
                                     Map<Path, Module> modules, List<Module> users) {
        for (Module module : modules(pom, modules)) {
            ResolvedManagedDependency entry = module.managed(ga);
            // Compared without versions, as the importer may be planned after earlier recipes upgraded its import
            if (module.getImportedBoms().contains(new GroupArtifact(oldBom.getGroupId(), oldBom.getArtifactId())) ||
                entry == null || !sameBom(entry.getBomGav(), oldBom)) {
                continue;
            }
            if (module.getDeclaredWithoutVersion().contains(ga)) {
                users.add(module);
            }
            collectUsers(module, oldBom, ga, modules, users);
        }
    }

    /**
     * The poms below {@code top} whose import of another BOM supplies the management of {@code ga} to a module
     * depending on it, which a managed entry in {@code top} would override.
     */
    private static void collectOtherSources(Module top, Module pom, ResolvedGroupArtifactVersion oldBom, GroupArtifact ga,
                                            Map<Path, Module> modules, Set<Module> sources) {
        for (Module module : modules(pom, modules)) {
            ResolvedManagedDependency entry = module.managed(ga);
            ResolvedGroupArtifactVersion bom = entry == null ? null : entry.getBomGav();
            if (bom != null && module.getDependencies().contains(ga) && !sameBom(bom, oldBom)) {
                Module source = importerOf(module, top, new GroupArtifact(bom.getGroupId(), bom.getArtifactId()), modules);
                if (source != null) {
                    sources.add(source);
                }
            }
            collectOtherSources(top, module, oldBom, ga, modules, sources);
        }
    }

    private static @Nullable Module importerOf(Module module, @Nullable Module top, GroupArtifact bom, Map<Path, Module> modules) {
        for (Module pom = module; pom != null && pom != top; pom = pom.getParent() == null ? null : modules.get(pom.getParent())) {
            if (pom.getImportedBoms().contains(bom)) {
                return pom;
            }
        }
        return null;
    }

    private static boolean sameBom(@Nullable ResolvedGroupArtifactVersion bom, ResolvedGroupArtifactVersion other) {
        return bom != null && bom.getGroupId().equals(other.getGroupId()) && bom.getArtifactId().equals(other.getArtifactId());
    }

    private static void keepVersions(Set<Module> sources, GroupArtifact ga, Map<Path, Retention> plan) {
        for (Module source : sources) {
            ResolvedManagedDependency entry = source.managed(ga);
            if (entry != null) {
                retention(plan, source).managed.add(entry);
            }
        }
    }

    private static Retention retention(Map<Path, Retention> plan, Module pom) {
        return plan.computeIfAbsent(pom.getSourcePath(), p -> new Retention());
    }

    private static List<Module> modules(Module pom, Map<Path, Module> modules) {
        List<Module> found = new ArrayList<>(pom.getModules().size());
        for (Path path : pom.getModules()) {
            Module module = modules.get(path);
            if (module != null) {
                found.add(module);
            }
        }
        return found;
    }

    private static String value(@Nullable ResolvedPom pom, @Nullable String value) {
        String resolved = pom == null ? value : pom.getValue(value);
        return resolved == null ? "" : resolved;
    }

    private static boolean isManagedBy(List<ResolvedManagedDependency> managed, ResolvedPom pom, Xml.Tag dependency) {
        String groupId = pom.getValue(dependency.getChildValue("groupId").orElse(null));
        String artifactId = pom.getValue(dependency.getChildValue("artifactId").orElse(null));
        String type = pom.getValue(dependency.getChildValue("type").orElse(null));
        String classifier = pom.getValue(dependency.getChildValue("classifier").orElse(null));
        for (ResolvedManagedDependency entry : managed) {
            if (artifactId != null && entry.matches(groupId, artifactId, type, classifier)) {
                return true;
            }
        }
        return false;
    }

    private static boolean usedByDescendant(MavenResolutionResult parent, ResolvedManagedDependency managed) {
        for (MavenResolutionResult module : parent.getModules()) {
            ResolvedPom pom = module.getPom();
            ResolvedManagedDependency inherited = pom.getManagedDependency(managed.getGroupId(), managed.getArtifactId(),
                    managed.getType(), managed.getClassifier());
            if (inherited == null || !Objects.equals(managed.getBomGav(), inherited.getBomGav())) {
                continue;
            }
            // An equal BOM provenance may come from a local re-import. That import is also
            // upgraded by the recipe and will no longer supply this dependency.
            for (Dependency dependency : pom.getRequested().getDependencies()) {
                if (dependency.getVersion() == null &&
                    managed.matches(pom.getValue(dependency.getGroupId()), pom.getValue(dependency.getArtifactId()),
                            pom.getValue(dependency.getType()), pom.getValue(dependency.getClassifier()))) {
                    return true;
                }
            }
            if (usedByDescendant(module, managed)) {
                return true;
            }
        }
        return false;
    }

    private static <T> boolean noneMatch(Set<T> existingDependencies, Predicate<T> predicate) {
        for (T existingDependency : existingDependencies) {
            if (predicate.test(existingDependency)) {
                return false;
            }
        }
        return true;
    }
}
