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

import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.MavenPomCache;
import org.apache.maven.model.Dependency;
import org.apache.maven.model.DependencyManagement;
import org.apache.maven.model.Model;
import org.apache.maven.model.Profile;
import org.apache.maven.model.building.ModelBuildingResult;
import org.openrewrite.maven.tree.GroupArtifactClassifierType;
import org.openrewrite.maven.tree.ManagedDependency;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedPom;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Finds the imported BOM that each managed dependency came from. Maven's {@link org.apache.maven.model.InputLocation}
 * names the pom that set the version, which may be the BOM's parent instead of the BOM that was imported. So this
 * builds each imported BOM's effective model and checks which one manages each entry. When two BOMs manage the same
 * entry, the one imported first wins, as in Maven.
 */
@RequiredArgsConstructor
public class BomGavAttributor {

    private static final String KEYS_CACHE_KEY =
            "org.openrewrite.maven.internal.resolution.bomManagementKeys" + DefaultMavenResolution.LOADER;

    private final EffectiveModelBuilder modelBuilder;
    private final EffectiveSettings settings;
    private final ReactorWorkspace reactor;
    private final ExecutionContext ctx;
    private final MavenPomCache pomCache;

    public Attribution attribute(ModelBuildingResult result, List<String> lineage, String rootModelId, Pom requested,
                                 Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                 Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes,
                                 Map<ResolvedGroupArtifactVersion, Pom> reactorPoms,
                                 Map<String, String> properties) {
        List<Membership> memberships = new ArrayList<>();
        // BOM imports from the pom and its parents (including active profiles), child first and in declaration order,
        // since the first import wins.
        for (ManagedDependency md : inheritedImports(result, lineage, rootModelId, requested, servedBy, reactorPoms)) {
            ResolvedGroupArtifactVersion bomKey = findServedKey(md, servedBy, properties);
            if (bomKey == null) {
                continue;
            }
            Set<GroupArtifactClassifierType> members = effectiveManagementKeys(bomKey, reactorPomBytes, reactorPoms);
            if (members != null) {
                ResolvedGroupArtifactVersion bomGav = new ResolvedGroupArtifactVersion(
                        bomKey.getRepository(), bomKey.getGroupId(), bomKey.getArtifactId(), bomKey.getVersion(), null);
                memberships.add(new Membership(md, bomGav, members));
            }
        }
        return new Attribution(memberships);
    }

    private List<ManagedDependency> inheritedImports(ModelBuildingResult result, List<String> lineage,
                                                     String rootModelId, Pom requested,
                                                     Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
                                                     Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        List<ManagedDependency> imports = new ArrayList<>();
        for (String id : lineage) {
            if (id.isEmpty()) {
                continue;
            }
            Pom pom = declaringPom(id, rootModelId, requested, servedBy, reactorPoms);
            if (pom == null) {
                continue;
            }
            Set<String> activeProfileIds = activeProfileIds(result, id);
            for (org.openrewrite.maven.tree.Profile profile : pom.getProfiles()) {
                if (activeProfileIds.contains(profile.getId())) {
                    for (ManagedDependency md : profile.getDependencyManagement()) {
                        if (md instanceof ManagedDependency.Imported) {
                            imports.add(md);
                        }
                    }
                }
            }
            for (ManagedDependency md : pom.getDependencyManagement()) {
                if (md instanceof ManagedDependency.Imported) {
                    imports.add(md);
                }
            }
        }
        return imports;
    }

    private static Set<String> activeProfileIds(ModelBuildingResult result, String modelId) {
        Set<String> ids = new HashSet<>();
        List<Profile> active = result.getActivePomProfiles(modelId);
        if (active != null) {
            for (Profile profile : active) {
                ids.add(profile.getId());
            }
        }
        return ids;
    }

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
        return reactor.findReactorPom(coordinates[0], coordinates[1], coordinates[2]);
    }

    // An external BOM's managed keys depend on its gav and effective settings, so they are cached on the
    // ExecutionContext. Without this, a large reactor rebuilds every BOM for every module. Reactor BOMs bypass
    // the cache because their content can change between resolutions at the same epoch.
    private @Nullable Set<GroupArtifactClassifierType> effectiveManagementKeys(
            ResolvedGroupArtifactVersion bomKey,
            Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes,
            Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        if (reactorPomBytes.containsKey(bomKey) ||
                reactor.isReactorMember(bomKey.getGroupId(), bomKey.getArtifactId(), bomKey.getVersion())) {
            return computeEffectiveManagementKeys(bomKey, reactorPomBytes, reactorPoms);
        }
        EpochCache<ManagementKeysCacheKey, Optional<Set<GroupArtifactClassifierType>>> cache =
                ctx.computeMessageIfAbsent(KEYS_CACHE_KEY, k ->
                        new EpochCache<>(Caffeine.newBuilder().maximumSize(2048).build()));
        int epoch = reactor.getEpoch();
        ManagementKeysCacheKey key = new ManagementKeysCacheKey(
                epoch, bomKey, settings.cacheKey(MavenExecutionContextView.view(ctx).getActivationSystemProperties()));
        Optional<Set<GroupArtifactClassifierType>> cached = cache.at(epoch).getIfPresent(key);
        //noinspection OptionalAssignedToNull
        if (cached != null) {
            return cached.orElse(null);
        }
        Set<GroupArtifactClassifierType> computed = computeEffectiveManagementKeys(bomKey, reactorPomBytes, reactorPoms);
        cache.put(epoch, key, Optional.ofNullable(computed));
        return computed;
    }

    @Value
    private static class ManagementKeysCacheKey {
        int epoch;
        ResolvedGroupArtifactVersion bomGav;
        EffectiveSettings.CacheKey settings;
    }

    private @Nullable Set<GroupArtifactClassifierType> computeEffectiveManagementKeys(
            ResolvedGroupArtifactVersion bomKey,
            Map<ResolvedGroupArtifactVersion, byte[]> reactorPomBytes,
            Map<ResolvedGroupArtifactVersion, Pom> reactorPoms) {
        try {
            byte[] bytes = reactorPomBytes.get(bomKey);
            Pom bomPom = reactorPoms.get(bomKey);
            if (bytes == null || bomPom == null) {
                Optional<byte[]> cachedBytes = pomCache.getPomBytes(bomKey);
                Optional<Pom> cachedPom = pomCache.getPom(bomKey);
                //noinspection OptionalAssignedToNull
                if (cachedBytes == null || !cachedBytes.isPresent() || cachedPom == null || !cachedPom.isPresent()) {
                    return null;
                }
                bytes = cachedBytes.get();
                bomPom = cachedPom.get();
            }
            ModelBuildingOutcome outcome = modelBuilder.build(bytes, bomPom, settings, reactor, ctx);
            if (!outcome.isSuccess()) {
                return null;
            }
            return managementKeys(outcome.getResult().getEffectiveModel());
        } catch (MavenDownloadingException e) {
            return null;
        }
    }

    private static Set<GroupArtifactClassifierType> managementKeys(Model model) {
        Set<GroupArtifactClassifierType> keys = new LinkedHashSet<>();
        DependencyManagement dm = model.getDependencyManagement();
        if (dm != null) {
            for (Dependency d : dm.getDependencies()) {
                keys.add(key(d.getGroupId(), d.getArtifactId(), d.getClassifier(), d.getType()));
            }
        }
        return keys;
    }

    static GroupArtifactClassifierType key(@Nullable String groupId, String artifactId,
                                           @Nullable String classifier, @Nullable String type) {
        return new GroupArtifactClassifierType(groupId, artifactId, classifier, type == null ? "jar" : type);
    }

    private static @Nullable ResolvedGroupArtifactVersion findServedKey(
            ManagedDependency imported, Map<ResolvedGroupArtifactVersion, MavenRepository> servedBy,
            Map<String, String> properties) {
        // An import's coordinates may hold ${...}, but servedBy keys do not. So fill in the placeholders first.
        String groupId = interpolate(imported.getGroupId(), properties);
        String artifactId = interpolate(imported.getArtifactId(), properties);
        String version = interpolate(imported.getVersion(), properties);
        ResolvedGroupArtifactVersion fallback = null;
        for (ResolvedGroupArtifactVersion key : servedBy.keySet()) {
            if (Objects.equals(groupId, key.getGroupId()) && Objects.equals(artifactId, key.getArtifactId())) {
                if (version != null && version.equals(key.getVersion())) {
                    return key;
                }
                fallback = key;
            }
        }
        return fallback;
    }

    private static @Nullable String interpolate(@Nullable String value, Map<String, String> properties) {
        return value == null ? null : ResolvedPom.placeholderHelper.replacePlaceholders(value, properties::get);
    }

    /** One imported BOM and the keys of the dependencies it manages. */
    @Value
    private static class Membership {
        ManagedDependency imported;
        ResolvedGroupArtifactVersion bomGav;
        Set<GroupArtifactClassifierType> members;
    }

    @Value
    public static class Match {
        ManagedDependency requestedBom;
        ResolvedGroupArtifactVersion bomGav;
    }

    /** Looks up which imported BOM manages a dependency. {@link #match} returns the first import that does. */
    @RequiredArgsConstructor(access = AccessLevel.PRIVATE)
    public static class Attribution {
        private final List<Membership> memberships;

        public @Nullable Match match(GroupArtifactClassifierType key) {
            for (Membership membership : memberships) {
                if (membership.getMembers().contains(key)) {
                    return new Match(membership.getImported(), membership.getBomGav());
                }
            }
            return null;
        }
    }
}
