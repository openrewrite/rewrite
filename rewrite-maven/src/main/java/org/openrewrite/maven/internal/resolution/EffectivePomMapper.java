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
package org.openrewrite.maven.internal.resolution;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.cache.MavenPomCache;
import org.apache.maven.model.Build;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Exclusion;
import org.apache.maven.model.InputLocation;
import org.apache.maven.model.Model;
import org.apache.maven.model.Plugin;
import org.apache.maven.model.PluginExecution;
import org.apache.maven.model.Profile;
import org.apache.maven.model.Repository;
import org.apache.maven.model.RepositoryPolicy;
import org.apache.maven.model.building.DefaultModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingRequest;
import org.apache.maven.model.building.ModelBuildingResult;
import org.apache.maven.model.building.ModelProblemCollector;
import org.apache.maven.model.inheritance.DefaultInheritanceAssembler;
import org.apache.maven.model.normalization.DefaultModelNormalizer;
import org.apache.maven.model.profile.DefaultProfileInjector;
import org.openrewrite.maven.tree.*;

import java.util.*;

/**
 * Turns the effective model that Maven builds into a {@link ResolvedPom}. Its requested and managed dependencies are
 * the same objects that the declaring {@link Pom}s hold, so callers can look them up by reference. Properties are
 * merged from the raw poms, and {@link ResolvedPom#getValue} fills in their placeholders when asked.
 * {@link BomGavAttributor} finds the BOM each imported managed dependency came from.
 */
@RequiredArgsConstructor
public class EffectivePomMapper {

    private final MavenPomCache pomCache;
    private final BomGavAttributor bomGavAttributor;
    private final ReactorWorkspace reactor;

    public ResolvedPom map(ModelBuildingOutcome outcome, Pom requested, List<String> activeProfiles,
                           Map<String, String> injectedProperties) {
        ModelBuildingResult result = requireResult(outcome);
        Model effective = result.getEffectiveModel();
        List<String> lineage = result.getModelIds();
        String rootModelId = lineage.get(0);
        Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy = outcome.getServedBy();
        Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes = outcome.getReactorPomBytes();
        Map<ResolvedGroupArtifactVersion, Pom> reactorPoms = outcome.getReactorPoms();

        // Ids in the parent chain are interpolated, but an InputLocation names its model by the raw id, which may hold
        // ${...}. This map lets both forms find the same model.
        Map<String, String> lineageIdBySourceId = lineageIdBySourceId(result, lineage);

        // The ids of the poms and BOMs that built this model. The super POM has no id, so its repositories and
        // plugins are left out. Parents come from the parent chain, because a parent read from the cache is not in
        // servedBy.
        Set<String> knownModelIds = knownModelIds(lineageIdBySourceId, servedBy);

        Map<String, String> properties = mergeProperties(result, lineage, rootModelId, requested, servedBy, reactorPoms, injectedProperties);
        List<ResolvedManagedDependency> dependencyManagement =
                dependencyManagement(result, lineage, requested, servedBy, reactorPomBytes, reactorPoms, lineageIdBySourceId, rootModelId, properties);
        List<org.openrewrite.maven.tree.Dependency> requestedDependencies =
                requestedDependencies(result, requested, servedBy, reactorPoms, lineage, rootModelId);
        Set<String> settingsRepositories = settingsRepositories(result);
        List<MavenRepository> repositories = repositories(effective.getRepositories(), knownModelIds, settingsRepositories);
        List<MavenRepository> pluginRepositories = repositories(effective.getPluginRepositories(), knownModelIds, settingsRepositories);
        Model uninterpolated = uninterpolatedModel(result, lineage);
        List<org.openrewrite.maven.tree.Plugin> plugins = plugins(buildPlugins(uninterpolated), knownModelIds);
        List<org.openrewrite.maven.tree.Plugin> pluginManagement = plugins(buildPluginManagement(uninterpolated), knownModelIds);

        ResolvedPom resolved = ResolvedPom.builder()
                .requested(requested)
                .activeProfiles(withFileActivatedProfiles(activeProfiles, result))
                .properties(properties)
                .dependencyManagement(dependencyManagement)
                .dependencyManagementSorted(false)
                .initialRepositories(repositories)
                .repositories(repositories)
                .pluginRepositories(pluginRepositories)
                .requestedDependencies(requestedDependencies)
                .plugins(plugins)
                .pluginManagement(pluginManagement)
                .subprojects(requested.getSubprojects())
                .build();
        resolved = withInterpolatedGav(resolved);
        return resolved.withScm(ScmInheritance.effectiveScm(
                declaringPoms(lineage, rootModelId, requested, servedBy, reactorPoms), resolved::getValue));
    }

    // The pom and its parent poms, nearest first. The super POM, and a parent whose parsed pom cannot be found, are
    // left out.
    private List<Pom> declaringPoms(List<String> lineage, String rootModelId, Pom requested,
                                    Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                    Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        List<Pom> poms = new ArrayList<>(lineage.size());
        for (String id : lineage) {
            Pom pom = declaringPom(id, rootModelId, requested, servedBy, reactorPoms);
            if (pom != null) {
                poms.add(pom);
            }
        }
        return poms;
    }

    // Fills in placeholders like ${revision} in the requested pom's coordinates, now that the properties are merged.
    private static ResolvedPom withInterpolatedGav(ResolvedPom resolved) {
        ResolvedGroupArtifactVersion gav = resolved.getGav();
        ResolvedGroupArtifactVersion interpolated = gav
                .withRepository(resolved.getValue(gav.getRepository()))
                .withGroupId(resolved.getValue(gav.getGroupId()))
                .withArtifactId(resolved.getValue(gav.getArtifactId()))
                .withVersion(resolved.getValue(gav.getVersion()))
                .withDatedSnapshotVersion(resolved.getValue(gav.getDatedSnapshotVersion()));
        return interpolated.equals(gav) ? resolved : resolved.withRequested(resolved.getRequested().withGav(interpolated));
    }

    // ---- properties ----

    private Map<String, String> mergeProperties(ModelBuildingResult result, List<String> lineage, String rootModelId,
                                                Pom requested, Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                                Map<ResolvedGroupArtifactVersion, Pom> reactorPoms,
                                                Map<String, String> injected) {
        Map<String, String> merged = new LinkedHashMap<>();
        for (String id : lineage) {
            // The parsed Pom knows how an empty property was written, and Maven's model does not. See putAllIfAbsent.
            Pom declaring = declaringPom(id, rootModelId, requested, servedBy, reactorPoms);
            for (Profile profile : result.getActivePomProfiles(id)) {
                putAllIfAbsent(merged, profile.getProperties(), declaring);
            }
            Model raw = result.getRawModel(id);
            if (raw != null) {
                putAllIfAbsent(merged, raw.getProperties(), declaring);
            }
        }
        // Properties set on the parser win over the poms' own values. The parser wrote them into each project pom, so
        // apply one only when the requested pom holds it with the same value. A downloaded pom never gets them.
        for (Map.Entry<String, String> entry : injected.entrySet()) {
            if (Objects.equals(requested.getProperties().get(entry.getKey()), entry.getValue())) {
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        return merged;
    }

    private static void putAllIfAbsent(Map<String, String> target, Properties properties, @Nullable Pom rawSource) {
        for (String name : properties.stringPropertyNames()) {
            if (!target.containsKey(name)) {
                String value = properties.getProperty(name);
                // The parsed Pom reads <tag/> as null and <tag></tag> as "", but Maven reads both as "". Keep the
                // Pom's value when it has the property.
                if (value.isEmpty() && rawSource != null && rawSource.getProperties().containsKey(name)) {
                    target.put(name, rawSource.getProperties().get(name));
                } else {
                    target.put(name, value.isEmpty() ? null : value);
                }
            }
        }
    }

    // ---- dependency management ----

    private List<ResolvedManagedDependency> dependencyManagement(
            ModelBuildingResult result, List<String> lineage, Pom requested,
            Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
            Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes,
            Map<ResolvedGroupArtifactVersion, Pom> reactorPoms,
            Map<String, String> lineageIdBySourceId, String rootModelId, Map<String, String> mergedProperties) {
        DependencyManagement dm = result.getEffectiveModel().getDependencyManagement();
        if (dm == null || dm.getDependencies().isEmpty()) {
            return new ArrayList<>();
        }
        BomGavAttributor.Attribution attribution = bomGavAttributor.attribute(
                result, lineage, rootModelId, requested, servedBy, reactorPomBytes, reactorPoms, mergedProperties);
        List<ResolvedManagedDependency> managed = new ArrayList<>(dm.getDependencies().size());
        // Maven keeps duplicate managed entries. Keep only the first one for each group, artifact, classifier and
        // type, so a lookup by those four finds a single entry.
        Set<GroupArtifactClassifierType> seenManaged = new HashSet<>();
        for (Dependency e : dm.getDependencies()) {
            if (!seenManaged.add(BomGavAttributor.key(e.getGroupId(), e.getArtifactId(), e.getClassifier(), e.getType()))) {
                continue;
            }
            GroupArtifactVersion gav = new GroupArtifactVersion(e.getGroupId(), e.getArtifactId(), e.getVersion());
            Scope scope = e.getScope() == null ? null : Scope.fromName(e.getScope());
            List<GroupArtifact> exclusions = exclusions(e.getExclusions());
            InputLocation location = e.getLocation("");
            String sourceId = location == null ? rootModelId : location.getSource().getModelId();
            String lineageId = lineageIdBySourceId.get(sourceId);

            ManagedDependency requestedInstance =
                    joinRequested(result, sourceId, lineageId, location, e, requested, servedBy, reactorPoms, rootModelId);
            ManagedDependency requestedBom = null;
            ResolvedGroupArtifactVersion bomGav = null;
            if (lineageId == null) {
                BomGavAttributor.Match match = attribution.match(
                        BomGavAttributor.key(e.getGroupId(), e.getArtifactId(), e.getClassifier(), e.getType()));
                if (match != null) {
                    requestedBom = match.getRequestedBom();
                    bomGav = match.getBomGav();
                }
            }
            managed.add(new ResolvedManagedDependency(gav, scope, e.getType(), e.getClassifier(),
                    exclusions, requestedInstance, requestedBom, bomGav));
        }
        return managed;
    }

    /**
     * Finds the {@link ManagedDependency} that declared an effective managed entry. For the pom and its parents, the
     * entry's line and column give its position in the declaring pom. Otherwise, as for an imported BOM, it matches
     * on group, artifact and classifier.
     */
    private ManagedDependency joinRequested(
            ModelBuildingResult result, String sourceId, @Nullable String lineageId, @Nullable InputLocation location,
            Dependency effective, Pom requested, Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
            Map<ResolvedGroupArtifactVersion, Pom> reactorPoms, String rootModelId) {
        String declaringId = lineageId != null ? lineageId : sourceId;
        Pom declaring = declaringPom(declaringId, rootModelId, requested, servedBy, reactorPoms);
        List<ManagedDependency> declared = declaring == null ? Collections.emptyList() : declaring.getDependencyManagement();

        if (location != null && lineageId != null) {
            Model rawModel = result.getRawModel(lineageId);
            int index = indexByLocation(rawModel == null ? null : rawModel.getDependencyManagement(), location);
            if (index >= 0 && index < declared.size()) {
                return declared.get(index);
            }
            if (declaring != null) {
                List<Profile> activeProfiles = result.getActivePomProfiles(lineageId);
                if (activeProfiles != null) {
                    for (Profile activeProfile : activeProfiles) {
                        int profileIndex = indexByLocation(activeProfile.getDependencyManagement(), location);
                        if (profileIndex >= 0) {
                            for (org.openrewrite.maven.tree.Profile p : declaring.getProfiles()) {
                                if (Objects.equals(p.getId(), activeProfile.getId()) &&
                                        profileIndex < p.getDependencyManagement().size()) {
                                    return p.getDependencyManagement().get(profileIndex);
                                }
                            }
                        }
                    }
                }
            }
        }
        if (declaring != null && lineageId != null) {
            Set<String> activeProfileIds = activeProfileIds(result, lineageId);
            for (org.openrewrite.maven.tree.Profile profile : declaring.getProfiles()) {
                if (activeProfileIds.contains(profile.getId())) {
                    for (ManagedDependency candidate : profile.getDependencyManagement()) {
                        if (matchesManagedCandidate(candidate, effective)) {
                            return candidate;
                        }
                    }
                }
            }
        }
        for (ManagedDependency candidate : declared) {
            if (matchesManagedCandidate(candidate, effective)) {
                return candidate;
            }
        }
        // Not expected to happen. A stand-in keeps the requested field non-null.
        return new ManagedDependency.Defined(
                new GroupArtifactVersion(effective.getGroupId(), effective.getArtifactId(), effective.getVersion()),
                effective.getScope(), effective.getType(), effective.getClassifier(), null);
    }

    private static int indexByLocation(@Nullable DependencyManagement dm, InputLocation location) {
        if (dm == null) {
            return -1;
        }
        List<Dependency> raw = dm.getDependencies();
        for (int i = 0; i < raw.size(); i++) {
            InputLocation candidate = raw.get(i).getLocation("");
            if (candidate != null && candidate.getLineNumber() == location.getLineNumber() &&
                    candidate.getColumnNumber() == location.getColumnNumber()) {
                return i;
            }
        }
        return -1;
    }

    private static boolean matchesManagedCandidate(ManagedDependency candidate, Dependency effective) {
        String effectiveType = effective.getType() == null ? "jar" : effective.getType();
        String candidateType = typeOf(candidate);
        return Objects.equals(candidate.getGroupId(), effective.getGroupId()) &&
                Objects.equals(candidate.getArtifactId(), effective.getArtifactId()) &&
                Objects.equals(classifierOf(candidate), effective.getClassifier()) &&
                Objects.equals(candidateType, effectiveType);
    }

    private static String typeOf(ManagedDependency md) {
        if (md instanceof ManagedDependency.Imported) {
            return "pom";
        }
        String type = ((ManagedDependency.Defined) md).getType();
        return type == null ? "jar" : type;
    }

    private static @Nullable String classifierOf(ManagedDependency md) {
        return md instanceof ManagedDependency.Defined ? ((ManagedDependency.Defined) md).getClassifier() : null;
    }

    // ---- requested dependencies ----

    private List<org.openrewrite.maven.tree.Dependency> requestedDependencies(
            ModelBuildingResult result, Pom requested,
            Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
            Map<ResolvedGroupArtifactVersion, Pom> reactorPoms, List<String> lineage, String rootModelId) {
        List<org.openrewrite.maven.tree.Dependency> requestedDependencies = new ArrayList<>();
        for (String id : lineage) {
            Pom pom = declaringPom(id, rootModelId, requested, servedBy, reactorPoms);
            if (pom == null) {
                continue;
            }
            Set<String> activeProfileIds = activeProfileIds(result, id);
            for (org.openrewrite.maven.tree.Profile profile : pom.getProfiles()) {
                if (activeProfileIds.contains(profile.getId())) {
                    mergeRequested(requestedDependencies, profile.getDependencies());
                }
            }
            mergeRequested(requestedDependencies, pom.getDependencies());
        }
        return requestedDependencies;
    }

    // The first non-empty list is copied whole, so a pom's own duplicate declarations all stay. Each later list adds
    // only dependencies whose group and artifact are not there yet, so the child wins.
    private static void mergeRequested(List<org.openrewrite.maven.tree.Dependency> target,
                                       List<org.openrewrite.maven.tree.Dependency> incoming) {
        if (incoming.isEmpty()) {
            return;
        }
        if (target.isEmpty()) {
            target.addAll(incoming);
            return;
        }
        for (org.openrewrite.maven.tree.Dependency dependency : incoming) {
            boolean found = false;
            for (org.openrewrite.maven.tree.Dependency existing : target) {
                if (Objects.equals(existing.getGroupId(), dependency.getGroupId()) &&
                        existing.getArtifactId().equals(dependency.getArtifactId())) {
                    found = true;
                    break;
                }
            }
            if (!found) {
                target.add(dependency);
            }
        }
    }

    private static Set<String> activeProfileIds(ModelBuildingResult result, String modelId) {
        Set<String> ids = new HashSet<>();
        for (Profile profile : result.getActivePomProfiles(modelId)) {
            ids.add(profile.getId());
        }
        return ids;
    }

    // ---- repositories ----

    private static List<MavenRepository> repositories(List<Repository> repositories, Set<String> knownModelIds,
                                                      Set<String> settingsRepositories) {
        List<MavenRepository> result = new ArrayList<>();
        for (Repository repo : repositories) {
            InputLocation location = repo.getLocation("");
            if (!isKnownModel(location, knownModelIds) ||
                    (location == null && settingsRepositories.contains(repositoryKey(repo)))) {
                continue;
            }
            result.add(new MavenRepository(repo.getId(), repo.getUrl(),
                    enabled(repo.getReleases()), enabled(repo.getSnapshots()), false, null, null, null, null));
        }
        return result;
    }

    // Repositories that active settings.xml profiles add to the effective model. Settings apply at download time, so
    // the result keeps only the repositories that the pom and its parents declare.
    private static Set<String> settingsRepositories(ModelBuildingResult result) {
        Set<String> keys = new HashSet<>();
        for (Profile profile : result.getActiveExternalProfiles()) {
            for (Repository repo : profile.getRepositories()) {
                keys.add(repositoryKey(repo));
            }
            for (Repository repo : profile.getPluginRepositories()) {
                keys.add(repositoryKey(repo));
            }
        }
        return keys;
    }

    private static String repositoryKey(Repository repo) {
        return repo.getId() + "|" + repo.getUrl();
    }

    // Profiles that a <file> activated stay active on re-resolution, which may run where the file is missing.
    private static List<String> withFileActivatedProfiles(List<String> activeProfiles, ModelBuildingResult result) {
        List<String> profiles = new ArrayList<>(activeProfiles);
        for (String modelId : result.getModelIds()) {
            List<Profile> active = result.getActivePomProfiles(modelId);
            if (active == null) {
                continue;
            }
            for (Profile profile : active) {
                if (profile.getActivation() != null && profile.getActivation().getFile() != null &&
                    !profiles.contains(profile.getId())) {
                    profiles.add(profile.getId());
                }
            }
        }
        return profiles;
    }

    // Maps each model's raw id and its interpolated id to the interpolated id.
    private static Map<String, String> lineageIdBySourceId(ModelBuildingResult result, List<String> lineage) {
        Map<String, String> map = new HashMap<>();
        for (String id : lineage) {
            // The super POM has an empty id.
            if (id.isEmpty()) {
                continue;
            }
            map.put(id, id);
            Model raw = result.getRawModel(id);
            if (raw != null) {
                map.put(rawId(raw), id);
            }
        }
        return map;
    }

    private static Set<String> knownModelIds(Map<String, String> lineageIdBySourceId,
                                             Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy) {
        Set<String> known = new HashSet<>(lineageIdBySourceId.keySet());
        for (ResolvedGroupArtifactVersion key : servedBy.keySet()) {
            known.add(key.getGroupId() + ":" + key.getArtifactId() + ":" + key.getVersion());
        }
        return known;
    }

    // The raw id that an InputLocation names, built the way Maven's ModelProblemUtils.toId(Model) builds it.
    static String rawId(Model model) {
        String groupId = model.getGroupId();
        if (groupId == null && model.getParent() != null) {
            groupId = model.getParent().getGroupId();
        }
        String version = model.getVersion();
        if (version == null && model.getParent() != null) {
            version = model.getParent().getVersion();
        }
        return coordinate(groupId, "[unknown-group-id]") + ":" +
                coordinate(model.getArtifactId(), "[unknown-artifact-id]") + ":" +
                coordinate(version, "[unknown-version]");
    }

    private static String coordinate(@Nullable String value, String fallback) {
        return value != null && !value.isEmpty() ? value : fallback;
    }

    // False for an element from the super POM, whose model id is never known.
    private static boolean isKnownModel(@Nullable InputLocation location, Set<String> knownModelIds) {
        return location == null || knownModelIds.contains(location.getSource().getModelId());
    }

    private static @Nullable String enabled(@Nullable RepositoryPolicy policy) {
        return policy == null ? null : policy.getEnabled();
    }

    // ---- plugins ----

    // Applies Maven's duplicate merging, profiles and inheritance to the raw models, but not interpolation. Plugins
    // then keep their ${...} references, and ResolvedPom.getValue fills them in from the properties.
    private static Model uninterpolatedModel(ModelBuildingResult result, List<String> lineage) {
        ModelBuildingRequest request = new DefaultModelBuildingRequest();
        ModelProblemCollector problems = problem -> {
        };
        DefaultModelNormalizer normalizer = new DefaultModelNormalizer();
        DefaultProfileInjector profileInjector = new DefaultProfileInjector();
        List<Model> models = new ArrayList<>();
        for (String id : lineage) {
            Model raw = id.isEmpty() ? null : result.getRawModel(id);
            if (raw == null) {
                // The super POM, whose plugins are left out
                continue;
            }
            Model model = raw.clone();
            normalizer.mergeDuplicates(model, request, problems);
            for (Profile profile : result.getActivePomProfiles(id)) {
                profileInjector.injectProfile(model, profile, request, problems);
            }
            models.add(model);
        }
        if (models.isEmpty()) {
            return result.getEffectiveModel();
        }
        DefaultInheritanceAssembler inheritance = new DefaultInheritanceAssembler();
        for (int i = models.size() - 2; i >= 0; i--) {
            inheritance.assembleModelInheritance(models.get(i), models.get(i + 1), request, problems);
        }
        return models.get(0);
    }

    private static List<Plugin> buildPlugins(Model effective) {
        Build build = effective.getBuild();
        return build == null ? Collections.emptyList() : build.getPlugins();
    }

    private static List<Plugin> buildPluginManagement(Model effective) {
        Build build = effective.getBuild();
        if (build == null || build.getPluginManagement() == null) {
            return Collections.emptyList();
        }
        return build.getPluginManagement().getPlugins();
    }

    private static List<org.openrewrite.maven.tree.Plugin> plugins(List<Plugin> plugins, Set<String> knownModelIds) {
        List<org.openrewrite.maven.tree.Plugin> result = new ArrayList<>(plugins.size());
        for (Plugin plugin : plugins) {
            if (!isKnownModel(plugin.getLocation(""), knownModelIds)) {
                continue;
            }
            result.add(new org.openrewrite.maven.tree.Plugin(
                    plugin.getGroupId(),
                    plugin.getArtifactId(),
                    plugin.getVersion(),
                    plugin.getExtensions(),
                    plugin.getInherited(),
                    PluginConfigurations.toJson(plugin.getConfiguration()),
                    dependencies(plugin.getDependencies()),
                    executions(plugin.getExecutions())));
        }
        return result;
    }

    private static List<org.openrewrite.maven.tree.Plugin.Execution> executions(List<PluginExecution> executions) {
        List<org.openrewrite.maven.tree.Plugin.Execution> result = new ArrayList<>(executions.size());
        for (PluginExecution execution : executions) {
            JsonNode configuration = PluginConfigurations.toJson(execution.getConfiguration());
            result.add(new org.openrewrite.maven.tree.Plugin.Execution(
                    execution.getId(),
                    execution.getGoals() == null ? null : new ArrayList<>(execution.getGoals()),
                    execution.getPhase(),
                    execution.getInherited(),
                    configuration));
        }
        return result;
    }

    private static List<org.openrewrite.maven.tree.Dependency> dependencies(List<Dependency> dependencies) {
        List<org.openrewrite.maven.tree.Dependency> result = new ArrayList<>(dependencies.size());
        for (Dependency dependency : dependencies) {
            result.add(org.openrewrite.maven.tree.Dependency.builder()
                    .gav(new GroupArtifactVersion(dependency.getGroupId(), dependency.getArtifactId(), dependency.getVersion()))
                    .classifier(dependency.getClassifier())
                    .type(dependency.getType())
                    .scope(dependency.getScope())
                    .exclusions(exclusions(dependency.getExclusions()))
                    .optional(dependency.getOptional())
                    .build());
        }
        return result;
    }

    private static @Nullable List<GroupArtifact> exclusions(@Nullable List<Exclusion> exclusions) {
        if (exclusions == null || exclusions.isEmpty()) {
            return null;
        }
        List<GroupArtifact> result = new ArrayList<>(exclusions.size());
        for (Exclusion exclusion : exclusions) {
            result.add(new GroupArtifact(exclusion.getGroupId(), exclusion.getArtifactId()));
        }
        return result;
    }

    // ---- shared helpers ----

    private @Nullable Pom declaringPom(String modelId, String rootModelId, Pom requested,
                                       Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                       Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        if (modelId.equals(rootModelId)) {
            return requested;
        }
        String[] coordinates = modelId.split(":");
        if (coordinates.length < 3) {
            return null;
        }
        for (ResolvedGroupArtifactVersion key : servedBy.keySet()) {
            if (coordinates[0].equals(key.getGroupId()) && coordinates[1].equals(key.getArtifactId()) &&
                    coordinates[2].equals(key.getVersion())) {
                Pom reactorPom = reactorPoms.get(key);
                if (reactorPom != null) {
                    return reactorPom;
                }
                try {
                    Optional<Pom> pom = pomCache.getPom(key);
                    //noinspection OptionalAssignedToNull
                    if (pom != null && pom.isPresent()) {
                        return pom.get();
                    }
                } catch (Exception ignored) {
                    // Try the next candidate.
                }
            }
        }
        // A parent in the reactor is never in servedBy, so look for it in the reactor.
        return reactor.findReactorPom(coordinates[0], coordinates[1], coordinates[2]);
    }

    private static ModelBuildingResult requireResult(ModelBuildingOutcome outcome) {
        ModelBuildingResult result = outcome.getResult();
        if (result == null) {
            throw new IllegalArgumentException("Cannot map a failed model-building outcome: " + outcome.getFailure());
        }
        return result;
    }
}
