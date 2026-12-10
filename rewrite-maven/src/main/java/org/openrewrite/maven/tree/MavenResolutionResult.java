/*
 * Copyright 2021 the original author or authors.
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
package org.openrewrite.maven.tree;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIdentityInfo;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.ObjectIdGenerators;
import lombok.*;
import lombok.experimental.FieldDefaults;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Heavyweight;
import org.openrewrite.marker.Marker;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.engine.MavenEngineResolution;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.internal.StringUtils.matchesGlob;

@SuppressWarnings("unused")
@NoArgsConstructor(access = AccessLevel.PRIVATE, onConstructor_ = @JsonCreator)
@AllArgsConstructor
@FieldDefaults(level = AccessLevel.PRIVATE)
@Getter
@JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator.class, property = "@ref")
public class MavenResolutionResult implements Marker, Heavyweight {
    @EqualsAndHashCode.Include
    @With
    UUID id;

    @Nullable
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    Integer managedReference;

    @With
    ResolvedPom pom;

    /**
     * Resolution results of POMs in this repository that hold this POM as a parent.
     */
    @With
    List<MavenResolutionResult> modules;

    @Nullable
    @With
    MavenResolutionResult parent;

    @With
    Map<Scope, List<ResolvedDependency>> dependencies;

    @With
    @Nullable
    MavenSettings mavenSettings;

    @With
    List<String> activeProfiles;

    @With
    Map<String, String> userProperties;

    public List<String> getActiveProfiles() {
        // for backwards compatibility with ASTs that were serialized before activeProfiles was added
        //noinspection ConstantValue
        return activeProfiles == null ? emptyList() : activeProfiles;
    }

    public Map<String, String> getUserProperties() {
        // for backwards compatibility with ASTs that were serialized before userProperties was added
        //noinspection ConstantValue
        return userProperties == null ? emptyMap() : userProperties;
    }

    public MavenResolutionResult unsafeSetManagedReference(Integer id) {
        this.managedReference = id;
        return this;
    }

    public @Nullable ResolvedDependency getResolvedDependency(Dependency dependency) {
        for (int i = Scope.values().length - 1; i >= 0; i--) {
            Scope scope = Scope.values()[i];
            if (dependencies.containsKey(scope)) {
                for (ResolvedDependency resolvedDependency : dependencies.get(scope)) {
                    if (resolvedDependency.getRequested() == dependency) {
                        return resolvedDependency;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Finds dependencies (including any transitive dependencies) in the model that match the provided group and
     * artifact ids. The search can optionally be limited to a given scope.
     * <p>
     * Note: It is possible for the same dependency to be returned multiple times if it is present in multiple scopes.
     *
     * @param groupId    The groupId as a glob expression
     * @param artifactId The artifactId as a glob expression
     * @param scope      The scope to limit the search to, or null to search all scopes
     * @return A list of matching dependencies
     */
    public List<ResolvedDependency> findDependencies(String groupId, String artifactId, @Nullable Scope scope) {
        return findDependencies(d -> matchesGlob(d.getGroupId(), groupId) && matchesGlob(d.getArtifactId(), artifactId), scope);
    }

    /**
     * Finds dependencies (including any transitive dependencies) in the model that match the predicate. The search can
     * optionally be limited to a given scope.
     * <p>
     * Note: It is possible for the same dependency to be returned multiple times if it is present in multiple scopes.
     *
     * @param matcher The predicate to match the dependency
     * @param scope   A scope to limit the search to, or null to search all scopes
     * @return A list of matching dependencies
     */
    public List<ResolvedDependency> findDependencies(Predicate<ResolvedDependency> matcher, @Nullable Scope scope) {
        List<ResolvedDependency> found = null;
        for (Map.Entry<Scope, List<ResolvedDependency>> entry : dependencies.entrySet()) {
            if (scope != null && entry.getKey() != scope) {
                continue;
            }

            for (ResolvedDependency d : entry.getValue()) {
                if (matcher.test(d)) {
                    if (found == null) {
                        found = new ArrayList<>();
                    }
                    found.add(d);
                }
            }
        }
        return found == null ? emptyList() : found;
    }

    public void unsafeSet(UUID id, ResolvedPom pom, List<MavenResolutionResult> modules,
                          @Nullable MavenResolutionResult parent,
                          Map<Scope, List<ResolvedDependency>> dependencies) {
        this.id = id;
        this.pom = pom;
        this.modules = modules;
        this.parent = parent;
        this.dependencies = dependencies;
    }

    public void unsafeSetParent(MavenResolutionResult parent) {
        this.parent = parent;
    }

    public void unsafeSetModules(@Nullable List<MavenResolutionResult> modules) {
        this.modules = modules == null ? emptyList() : new ArrayList<>(modules);
    }

    public @Nullable ResolvedManagedDependency getResolvedManagedDependency(ManagedDependency dependency) {
        for (ResolvedManagedDependency dm : pom.getDependencyManagement()) {
            if (dm.getRequested() == dependency || dm.getRequestedBom() == dependency) {
                return dm;
            }
        }
        return null;
    }

    private static final Scope[] RESOLVE_SCOPES = new Scope[]{Scope.Compile, Scope.Runtime, Scope.Test, Scope.Provided};

    public MavenResolutionResult resolveDependencies(MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingExceptions {
        try {
            Map<Scope, List<ResolvedDependency>> dependencies = MavenEngineResolution.dependencyGraph(
                    pom, getActiveProfiles(), downloader, ctx, () -> legacyResolveDependencies(downloader, ctx));
            return withDependencies(dependencies);
        } catch (MavenDownloadingExceptions e) {
            // Re-attach the partial model with the full marker (id/parent/modules/settings preserved), whether the
            // failure came from the legacy pass or the engine mapper's minimal partial result.
            Map<Scope, List<ResolvedDependency>> partial = e.getPartialResult() == null ?
                    new LinkedHashMap<>() : e.getPartialResult().getDependencies();
            throw e.setPartialResult(withDependencies(partial));
        }
    }

    // The legacy all-scopes pass: resolve each scope, aggregating one exception per (root GA, failed GAV) across scopes.
    private Map<Scope, List<ResolvedDependency>> legacyResolveDependencies(MavenPomDownloader downloader, ExecutionContext ctx) throws MavenDownloadingExceptions {
        Map<Scope, List<ResolvedDependency>> dependencies = new LinkedHashMap<>();
        MavenDownloadingExceptions exceptions = null;

        Map<GroupArtifact, Set<GroupArtifactVersion>> exceptionsInLowerScopes = new HashMap<>();
        for (Scope scope : RESOLVE_SCOPES) {
            try {
                dependencies.put(scope, pom.resolveDependencies(scope, downloader, ctx));
            } catch (MavenDownloadingExceptions e) {
                for (MavenDownloadingException exception : e.getExceptions()) {
                    if (exceptionsInLowerScopes.computeIfAbsent(new GroupArtifact(
                            exception.getRoot().getGroupId() == null ? "" : exception.getRoot().getGroupId(),
                            exception.getRoot().getArtifactId()), ga -> new HashSet<>()).add(exception.getFailedOn())) {
                        exceptions = MavenDownloadingExceptions.append(exceptions, exception);
                    }
                }
            } catch (IllegalStateException e) {
                throw new IllegalStateException("Unable to resolve dependencies of " + pom.getGav(), e);
            }
        }
        if (exceptions != null) {
            throw exceptions.setPartialResult(withDependencies(dependencies));
        }
        return dependencies;
    }

    public Map<Path, Pom> getProjectPoms() {
        Map<Path, Pom> projectPoms = new HashMap<>();
        getProjectPomsRecursive(projectPoms);
        return projectPoms;
    }

    /**
     * Often recipes operating on multi-module projects will prefer to make changes to the parent pom rather than in multiple child poms.
     * But if the parent isn't in the same repository as the child, the recipe would need to be applied to the child poms.
     *
     * @return true when the parent pom of the current pom is present in the same repository as the current pom
     */
    public boolean parentPomIsProjectPom() {
        if (getParent() == null) {
            return false;
        }
        ResolvedGroupArtifactVersion parentGav = getParent().getPom().getGav();
        return getProjectPoms().values().stream()
                .map(Pom::getGav)
                .anyMatch(gav -> gav.equals(parentGav));
    }

    public boolean isMultiModulePom() {
        return getPom().getSubprojects() == null || !getPom().getSubprojects().isEmpty();
    }

    private void getProjectPomsRecursive(Map<Path, Pom> projectPoms) {
        // Strange edge case: Some projects specify a <relativePath> to their parent in the maven local directory
        // e.g.: ../../../.m2/repository/
        // This is bizarre and generally pointless, but not technically disallowed by Maven
        if (parent != null && !projectPoms.containsKey(parent.getPom().getRequested().getSourcePath())) {
            Path parentPath = parent.getPom().getRequested().getSourcePath();
            if (parentPath != null && !parentPath.toString().contains(".m2")) {
                parent.getProjectPomsRecursive(projectPoms);
            }
        }
        Path currentPath = requireNonNull(pom.getRequested().getSourcePath());
        if (!currentPath.toString().contains(".m2")) {
            projectPoms.put(currentPath, pom.getRequested());
        }
        for (MavenResolutionResult module : modules) {
            if (!projectPoms.containsKey(module.getPom().getRequested().getSourcePath())) {
                module.getProjectPomsRecursive(projectPoms);
            }
        }
    }
}
