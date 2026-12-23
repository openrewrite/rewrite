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
package org.openrewrite.gradle.marker;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Value;
import lombok.With;
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Heavyweight;
import org.openrewrite.Validated;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.attributes.ProjectAttribute;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.attributes.Attributed;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Version;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.semver.XRange;

import java.io.Serializable;
import java.nio.file.Paths;
import java.util.*;
import java.util.function.Function;

import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;

@SuppressWarnings("unused")
@Value
@With
@AllArgsConstructor(onConstructor_ = {@JsonCreator})
@Builder
public class GradleDependencyConfiguration implements Heavyweight, Serializable, Attributed {
    private static final String LATEST_STATUS_PREFIX = "latest.";

    /**
     * The name of the dependency configuration. Unique within a given project.
     */
    String name;

    @Nullable
    String description;

    boolean isTransitive;

    /**
     * Indicates that this configuration is intended for resolving a set of dependencies into a dependency graph. A resolvable configuration should not be declarable or consumable.
     * See <a href="https://docs.gradle.org/current/userguide/declaring_configurations.html#sec:configuration-flags-roles">Configuration flag roles</a>
     */
    boolean isCanBeResolved;

    /**
     * Indicates that this configuration is intended for exposing artifacts outside this project. A consumable configuration should not be declarable or resolvable.
     * See <a href="https://docs.gradle.org/current/userguide/declaring_configurations.html#sec:configuration-flags-roles">Configuration flag roles</a>
     */
    boolean isCanBeConsumed;

    /**
     * Indicates that this configuration is intended for declaring dependencies. A declarable configuration should not be resolvable or consumable.
     * See <a href="https://docs.gradle.org/current/userguide/declaring_configurations.html#sec:configuration-flags-roles">Configuration flag roles</a>
     */
    boolean isCanBeDeclared;

    /**
     * The list of zero or more configurations this configuration extends from.
     * The extended configuration's dependencies are all requested as part of this configuration, but different versions
     * may be resolved.
     */
    @NonFinal
    List<GradleDependencyConfiguration> extendsFrom;

    /**
     * The list of all repositories requested by this configuration.
     * Includes dependencies requested by parent configurations.
     */
    List<Dependency> requested;

    @NonFinal
    List<ResolvedDependency> directResolved;

    /**
     * The list of direct dependencies resolved for this configuration. Each returned dependency has its full
     * transitive tree populated under {@link ResolvedDependency#getDependencies()}.
     */
    public List<ResolvedDependency> getDirectResolved() {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.resolve();
        }
        //noinspection ConstantValue
        return directResolved == null ? emptyList() : directResolved;
    }

    /**
     * Like {@link #getDirectResolved()}, but avoids downloading the transitive closure of each direct dependency.
     * Each returned dependency has an empty {@link ResolvedDependency#getDependencies()} list unless a full
     * resolution has already been performed previously. Use this when you only need the declared coordinates of
     * direct dependencies and do not intend to walk into their transitives.
     */
    public List<ResolvedDependency> getDirectResolvedShallow() {
        resolutionContext.resolveDirect();
        //noinspection ConstantValue
        return directResolved == null ? emptyList() : directResolved;
    }

    /**
     * The list of all dependencies resolved for this configuration, including transitive dependencies.
     */
    public List<ResolvedDependency> getResolved() {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.resolve();
        }
        return resolutionContext.getResolved();
    }

    /**
     * The type of exception thrown when attempting to resolve this configuration. null if no exception was thrown.
     */
    @Nullable
    @NonFinal
    String exceptionType;
    public @Nullable String getExceptionType() {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.resolve();
        }
        return exceptionType;
    }

    /**
     * The message of the exception thrown when attempting to resolve this configuration. null if no exception was thrown.
     */
    @Nullable
    @NonFinal
    String message;
    public @Nullable String getExceptionMessage() {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.resolve();
        }
        return message;
    }

    /**
     * Lists the constraints applied to manage the versions of transitive dependencies.
     * Produces a list of _only_ those constraints applied directly to this configuration.
     * But configurations inherit the constraints of the configurations they extend, so to get all the constraints
     * actually in effect for a given configuration call getAllConstraints()
     */
    @NonFinal
    @Nullable // TO-BE-REMOVED(2025-12-31) This annotation and the explicit getter below can be removed in the future
    List<GradleDependencyConstraint> constraints;

    public List<GradleDependencyConstraint> getConstraints() {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.resolve();
        }
        return constraints != null ? constraints : emptyList();
    }

    @Nullable // TO-BE-REMOVED(2025-12-31) This annotation and the explicit getter below can be removed in the future
    Map<String, String> attributes;

    @Override
    public Map<String, String> getAttributes() {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.resolve();
        }
        return attributes != null ? attributes : emptyMap();
    }

    /**
     * The exclusions declared on this configuration itself, such as {@code configurations.all { exclude group: 'x' }}.
     * A configuration also applies those of the configurations it extends, which {@link #getAllExclusions()} lists.
     */
    @Nullable // null on markers built before configurations recorded their exclusions
    List<GroupArtifact> exclusions;

    public List<GroupArtifact> getExclusions() {
        return exclusions == null ? emptyList() : exclusions;
    }

    /**
     * The exclusions in effect for this configuration, including those of the configurations it extends.
     */
    public List<GroupArtifact> getAllExclusions() {
        Set<GroupArtifact> all = new LinkedHashSet<>(getExclusions());
        for (GradleDependencyConfiguration parentConfiguration : allExtendsFrom()) {
            all.addAll(parentConfiguration.getExclusions());
        }
        return new ArrayList<>(all);
    }

    /**
     * When the current list of directResolved dependencies may have been invalidated by a mutation this stores the
     * state required to lazily re-resolve the new direct dependencies upon request.
     */
    transient LazyResolutionContext resolutionContext = new LazyResolutionContext();
    public GradleDependencyConfiguration markForReResolution(List<MavenRepository> repositories, ExecutionContext ctx) {
        resolutionContext.markForReResolution(repositories, ctx);
        return this;
    }

    /**
     * Has a configuration marked for re-resolution resolve with Gradle's resolver, together with the rest of its project.
     */
    void resolveWith(ProjectResolution project) {
        if (resolutionContext.isResolveRequired()) {
            resolutionContext.project = project;
        }
    }
    private class LazyResolutionContext {
        private boolean resolveRequired;
        private boolean transitivesResolved;
        private @Nullable List<MavenRepository> repositories;
        private @Nullable ExecutionContext ctx;
        private @Nullable List<ResolvedDependency> resolved;
        private @Nullable ProjectResolution project;

        public boolean isResolveRequired() {
            // Resolution (or upgrade-to-deep) is still possible as long as we retain repositories + ctx.
            return (resolveRequired || !transitivesResolved) && repositories != null && ctx != null;
        }

        public void markForReResolution(List<MavenRepository> repositories, ExecutionContext ctx) {
            this.repositories = repositories;
            this.resolveRequired = true;
            this.transitivesResolved = false;
            this.ctx = ctx;
        }

        /**
         * Ensure {@code directResolved} is populated with the complete transitive dependency tree under each
         * direct dependency. If only a shallow resolution has been done previously within this run, this will
         * upgrade the state to a full resolution. After deep resolution succeeds, the captured repositories and
         * execution context are released.
         * It is expected that some dependencies may both be valid and beyond our ability to resolve.
         * Anything coming from an ivy repository, flat directory, gcp artifact service, etc., OpenRewrite does not support.
         * This method has not been tested in a Gradle composite build.
         * So given that circumstances where some dependencies cannot be resolved is unexceptional, this does not throw an
         * exception if dependency resolution fails. If resolution fails the original resolved dependency is preserved unaltered
         * and the exception class and message fields on this object are set.
         * It is the responsibility of recipes to report this to the user, typically via GradleProject.maybeWarn()
         */
        public void resolve() {
            if (transitivesResolved || repositories == null || ctx == null) {
                return;
            }
            doResolve(true);
            transitivesResolved = true;
            repositories = null;
            ctx = null;
        }

        /**
         * Populate {@code directResolved} with direct dependencies only, skipping the download of their transitive
         * closure. If a full resolution has already happened this is a no-op. Repositories + ctx are retained so
         * that a later call to {@link #resolve()} can upgrade the state to a full resolution if a caller that walks
         * transitive dependencies needs it.
         */
        public void resolveDirect() {
            if (!resolveRequired) {
                return;
            }
            if (repositories == null || ctx == null) {
                return;
            }
            doResolve(false);
            resolveRequired = false;
        }

        private void doResolve(boolean resolveTransitives) {
            List<MavenRepository> repositories = this.repositories;
            if (repositories == null || ctx == null) {
                return;
            }
            if (project != null && isCanBeResolved) {
                GradleDependencyConfiguration gradle = project.configuration(name);
                if (gradle != null) {
                    List<ResolvedDependency> newResolved = new ArrayList<>(gradle.getDirectResolved());
                    if (gradle.getExceptionType() != null) {
                        // As before, a dependency that no longer resolves keeps what it last resolved to, which recipes
                        // such as AddExplicitDependencyVersion read
                        Set<GroupArtifact> resolvedGas = new HashSet<>();
                        for (ResolvedDependency d : newResolved) {
                            resolvedGas.add(d.getGav().asGroupArtifact());
                        }
                        for (ResolvedDependency previous : directResolved) {
                            GroupArtifact ga = previous.getGav().asGroupArtifact();
                            if (!resolvedGas.contains(ga) && findRequestedDependency(ga.getGroupId(), ga.getArtifactId()) != null) {
                                newResolved.add(previous);
                                resolvedGas.add(ga);
                            }
                        }
                    }
                    unsafeSetDirectResolved(newResolved);
                    exceptionType = gradle.getExceptionType();
                    message = gradle.getExceptionMessage();
                    resolved = null;
                    resolveRequired = false;
                    return;
                }
            }
            if (isCanBeResolved) {
                MavenPomDownloader mpd = new MavenPomDownloader(ctx);
                // A platform/BOM dependency manages the versions of every other dependency here, so
                // selectors are resolved for the whole list rather than only for the dependency being
                // resolved. One that resolves to nothing is dropped; the failure is recorded when that
                // dependency's own turn in the loop below throws again.
                List<Dependency> requestedConcrete = ListUtils.map(requested, dep -> {
                    try {
                        return withConcreteVersion(dep, mpd, repositories);
                    } catch (MavenDownloadingException ignored) {
                        return null;
                    }
                });
                List<ResolvedDependency> newResolved = new ArrayList<>(requested.size());
                Map<GroupArtifact, ResolvedDependency> gaToOriginalDirectResolved = null;
                for (Dependency dep : requested) {
                    try {
                        if (dep.findAttribute(ProjectAttribute.class).isPresent()) {
                            // Dependencies representing another project can't be resolved
                            ResolvedDependency resolved = ResolvedDependency.builder()
                                    .gav(dep.getGav().asResolved())
                                    .requested(dep)
                                    .classifier(dep.getClassifier())
                                    .build();
                            newResolved.add(resolved);
                        } else {
                            Pom singlePom = singleDependencyPom(withConcreteVersion(dep, mpd, repositories), requestedConcrete, repositories, ctx);
                            ResolvedPom singleDependencyResolved = singlePom.resolve(emptyList(), mpd, ctx);
                            List<ResolvedDependency> resolvedList = resolveTransitives
                                    ? singleDependencyResolved.resolveDependencies(Scope.Compile, mpd, ctx)
                                    : singleDependencyResolved.resolveDirectDependencies(Scope.Compile, mpd, ctx);
                            newResolved.add(resolvedList.get(0));
                        }
                    } catch (MavenDownloadingException | MavenDownloadingExceptions | MavenParsingException e) {
                        // An edit can remove the constraint or BOM that gave a dependency its version, which makes the
                        // model invalid. Handle that like a download failure instead of failing the recipe run.
                        Throwable m = e instanceof MavenDownloadingExceptions ?
                                ((MavenDownloadingExceptions) e).getExceptions().get(0) : e;
                        exceptionType = m.getClass().getName();
                        message = m.getMessage();
                        // There are some dependencies that we cannot resolve with a maven resolver
                        // Perhaps these come from non-maven repositories (ivy, flat directory, gcp, etc.)
                        // Since we do not support all possible repositories, fall back on leaving the original resolved dependency in place
                        if (gaToOriginalDirectResolved == null) {
                            gaToOriginalDirectResolved = directResolved.stream()
                                    .collect(toMap(it -> it.getGav().asGroupArtifact(), it -> it, GradleDependencyConfiguration::newer, LinkedHashMap::new));
                        }
                        // If a new dependency was added but could not be resolved there may be no pre-existing resolved dependency available
                        // Add a synthetic resolved dependency so that if a
                        ResolvedDependency maybeOriginal = gaToOriginalDirectResolved.get(dep.getGav().asGroupArtifact());
                        if (maybeOriginal != null) {
                            newResolved.add(maybeOriginal);
                        }
                    }
                }
                unsafeSetDirectResolved(newResolved);
                resolved = null;
            }
            resolveRequired = false;
        }

        public List<ResolvedDependency> getResolved() {
            if (resolved == null) {
                resolve();
                List<ResolvedDependency> newResolved = new ArrayList<>(getDirectResolved());
                Map<GroupArtifact, ResolvedDependency> alreadyResolved = new HashMap<>();
                Map<String, Version> versionCache = new HashMap<>();
                resolveTransitiveDependencies(newResolved, alreadyResolved, versionCache);
                resolved = new ArrayList<>(alreadyResolved.values());
            }
            return resolved;
        }
    }

    private static ResolvedDependency newer(ResolvedDependency a, ResolvedDependency b) {
        if (!Semver.isVersion(a.getVersion()) || !Semver.isVersion(b.getVersion())) {
            // If we can make no meaningful comparison of version numbers then give up and return _something_
            return a;
        }
        String newer = Semver.max(a.getVersion(), b.getVersion());
        if (Objects.equals(newer, a.getVersion())) {
            return a;
        }
        return b;
    }

    private static GradleDependencyConstraint newer(GradleDependencyConstraint a, GradleDependencyConstraint b) {
        if (!Semver.isVersion(a.approximateEffectiveVersion()) || !Semver.isVersion(b.approximateEffectiveVersion())) {
            // If we can make no meaningful comparison of version numbers then give up and return _something_
            return a;
        }
        String newer = Semver.max(a.approximateEffectiveVersion(), b.approximateEffectiveVersion());
        if (Objects.equals(newer, a.approximateEffectiveVersion())) {
            return a;
        }
        return b;
    }

    /**
     * Lists all the constraints in effect for the current configuration, including those constraints inherited from
     * parent configurations.
     */
    public List<GradleDependencyConstraint> getAllConstraints() {
        Set<GradleDependencyConstraint> constraintSet = constraints != null ? new LinkedHashSet<>(constraints) : new LinkedHashSet<>();
        for (GradleDependencyConfiguration parentConfiguration : allExtendsFrom()) {
            constraintSet.addAll(parentConfiguration.getConstraints());
        }
        return new ArrayList<>(constraintSet);
    }

    /**
     * The constructor from before configurations recorded their exclusions.
     */
    public GradleDependencyConfiguration(
            String name,
            @Nullable String description,
            boolean isTransitive,
            boolean isCanBeResolved,
            boolean isCanBeConsumed,
            boolean isCanBeDeclared,
            List<GradleDependencyConfiguration> extendsFrom,
            List<Dependency> requested,
            List<ResolvedDependency> directResolved,
            @Nullable String exceptionType,
            @Nullable String message,
            @Nullable List<GradleDependencyConstraint> constraints,
            @Nullable Map<String, String> attributes
    ) {
        this(name, description, isTransitive, isCanBeResolved, isCanBeConsumed, isCanBeDeclared, extendsFrom, requested,
                directResolved, exceptionType, message, constraints, attributes, emptyList());
    }

    @Deprecated
    public GradleDependencyConfiguration(
            String name,
            @Nullable String description,
            boolean isTransitive,
            boolean isCanBeResolved,
            boolean isCanBeConsumed,
            List<GradleDependencyConfiguration> extendsFrom,
            List<Dependency> requested,
            List<ResolvedDependency> directResolved,
            @Nullable String exceptionType,
            @Nullable String message
    ) {
        this(name, description, isTransitive, isCanBeResolved, isCanBeConsumed,
                // Introduced in Gradle 8.2, but the concept is relevant for earlier versions as well.
                // Most of the time this means excluding "runtimeClasspath" and "compileClasspath", but not just the buildscript's "classpath"
                !name.endsWith("Classpath"),
                extendsFrom, requested, directResolved, exceptionType, message);

    }

    @Deprecated
    public GradleDependencyConfiguration(
            String name,
            @Nullable String description,
            boolean isTransitive,
            boolean isCanBeResolved,
            boolean isCanBeConsumed,
            boolean isCanBeDeclared,
            List<GradleDependencyConfiguration> extendsFrom,
            List<Dependency> requested,
            List<ResolvedDependency> directResolved,
            @Nullable String exceptionType,
            @Nullable String message
    ) {
        this.name = name;
        this.description = description;
        this.isTransitive = isTransitive;
        this.isCanBeResolved = isCanBeResolved;
        this.isCanBeConsumed = isCanBeConsumed;
        this.isCanBeDeclared = isCanBeDeclared;
        this.extendsFrom = extendsFrom;
        this.requested = requested;
        this.directResolved = directResolved;
        this.exceptionType = exceptionType;
        this.message = message;
        this.constraints = emptyList();
        this.attributes = emptyMap();
        this.exclusions = emptyList();
    }

    /**
     * List the configurations which are extended by the given configuration.
     * Assuming a hierarchy like:
     * <pre>
     *     implementation
     *     |> compileClasspath
     *     |> runtimeClasspath
     *     |> testImplementation
     *        |> testCompileClasspath
     *        |> testRuntimeClasspath
     * </pre>
     * <p>
     * When querying "testCompileClasspath" this function will return [testImplementation, implementation].
     */
    public List<GradleDependencyConfiguration> allExtendsFrom() {
        Set<GradleDependencyConfiguration> result = new LinkedHashSet<>();
        for (GradleDependencyConfiguration parentConfiguration : getExtendsFrom()) {
            result.add(parentConfiguration);
            result.addAll(parentConfiguration.allExtendsFrom());
        }
        return new ArrayList<>(result);
    }

    public @Nullable Dependency findRequestedDependency(@Nullable String groupId, String artifactId) {
        for (Dependency d : requested) {
            if (StringUtils.matchesGlob(d.getGav().getGroupId(), groupId) &&
                StringUtils.matchesGlob(d.getGav().getArtifactId(), artifactId)) {
                return d;
            }
        }
        return null;
    }

    public @Nullable ResolvedDependency findResolvedDependency(@Nullable String groupId, String artifactId) {
        for (ResolvedDependency d : getDirectResolved()) {
            ResolvedDependency dependency = d.findDependency(groupId == null ? "" : groupId, artifactId);
            if (dependency != null) {
                return dependency;
            }
        }
        return null;
    }

    public @Nullable String getPlatformManagedVersion(GroupArtifact ga, List<MavenRepository> repositories, ExecutionContext ctx) {
        return getPlatformManagedVersion(ga, repositories, ctx, bomGa -> null);
    }

    /**
     * The version a platform imported by this configuration supplies for a coordinate, or null when no such
     * platform governs it. A version supplied by a constraint rather than a platform is not reported here.
     * <p>
     * {@code bomVersionOverride} answers, for a platform's own coordinate, the version it is being upgraded to
     * in the same run so the answer reflects the state the build is moving toward; it returns null when a
     * platform's version is unchanged.
     */
    public @Nullable String getPlatformManagedVersion(GroupArtifact ga, List<MavenRepository> repositories, ExecutionContext ctx,
                                                      Function<GroupArtifact, @Nullable String> bomVersionOverride) {
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        for (Dependency dependency : requested) {
            if (!dependency.findAttribute(Category.class).filter(Category::isBom).isPresent()) {
                continue;
            }
            GroupArtifactVersion bomGav = dependency.getGav();
            String override = bomVersionOverride.apply(bomGav.asGroupArtifact());
            if (override != null) {
                bomGav = bomGav.withVersion(override);
            }
            try {
                String managedVersion = downloader.download(bomGav, null, null, repositories)
                        .resolve(emptyList(), downloader, ctx)
                        .getManagedVersion(ga.getGroupId(), ga.getArtifactId(), null, null);
                if (managedVersion != null) {
                    return managedVersion;
                }
            } catch (MavenDownloadingException ignored) {
                // A platform that cannot be downloaded cannot be shown to govern this coordinate
            }
        }
        return null;
    }

    public void unsafeSetExtendsFrom(List<GradleDependencyConfiguration> extendsFrom) {
        this.extendsFrom = extendsFrom;
    }

    public void unsafeSetConstraints(List<GradleDependencyConstraint> constraints) {
        this.constraints = constraints;
    }

    void unsafeSetDirectResolved(List<ResolvedDependency> directResolved) {
        this.directResolved = directResolved;
    }

    private static void resolveTransitiveDependencies(List<ResolvedDependency> resolved, Map<GroupArtifact, ResolvedDependency> alreadyResolved, Map<String, Version> versionCache) {
        for (ResolvedDependency dependency : resolved) {
            GroupArtifact ga = dependency.getGav().asGroupArtifact();
            if (alreadyResolved.containsKey(ga)) {
                ResolvedDependency alreadyPresent = alreadyResolved.get(ga);
                if (alreadyPresent.getVersion().equals(dependency.getVersion()) && alreadyPresent.getDependencies().size() == dependency.getDependencies().size()) {
                    continue;
                }

                Version newVersion = versionCache.computeIfAbsent(dependency.getVersion(), Version::new);
                Version presentVersion = versionCache.computeIfAbsent(alreadyPresent.getVersion(), Version::new);
                int compared = presentVersion.compareTo(newVersion);
                if (compared > 0 || (compared == 0 && alreadyPresent.getDependencies().size() == dependency.getDependencies().size())) {
                    continue;
                }
            }
            alreadyResolved.put(ga, dependency);
            resolveTransitiveDependencies(dependency.getDependencies(), alreadyResolved, versionCache);
        }
    }

    /**
     * Merge two collections of constraints, giving precedence to the constraints in the preferred collection.
     * The preferred set are populated from resolved version numbers that cannot be explained only by things we can observe from Gradle's public API.
     * The others are the constraints reported from Gradle's public API.
     * When the preferred collection is null or empty, returns the others collection.
     * When the others collection is null or empty, returns the preferred collection.
     * If both are null or empty, returns an empty list.
     */
    public static List<GradleDependencyConstraint> merge(@Nullable Collection<GradleDependencyConstraint> preferred, @Nullable Collection<GradleDependencyConstraint> others) {
        if ((preferred == null || preferred.isEmpty()) && (others == null || others.isEmpty())) {
            return emptyList();
        }
        if (preferred == null || preferred.isEmpty()) {
            return new ArrayList<>(others);
        }
        if (others == null || others.isEmpty()) {
            return new ArrayList<>(preferred);
        }
        Map<GroupArtifact, GradleDependencyConstraint> results = preferred.stream().collect(toMap(it -> new GroupArtifact(it.getGroupId(), it.getArtifactId()), it -> it, GradleDependencyConfiguration::newer));
        for (GradleDependencyConstraint lowerPrecedenceConstraint : others) {
            results.putIfAbsent(new GroupArtifact(lowerPrecedenceConstraint.getGroupId(), lowerPrecedenceConstraint.getArtifactId()), lowerPrecedenceConstraint);
        }
        return new ArrayList<>(results.values());
    }

    public GradleDependencyConfiguration removeDirectDependencies(
            Collection<GroupArtifact> gas,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        return mapDependencies(d -> {
            for (GroupArtifact gav : gas) {
                if (Objects.equals(d.getGroupId(), gav.getGroupId()) &&
                    Objects.equals(d.getArtifactId(), gav.getArtifactId())) {
                    return null;
                }
            }
            return d;
        }, repositories, ctx);
    }

    public GradleDependencyConfiguration removeConstraints(
            Collection<GroupArtifact> gas,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        return mapConstraints(c -> {
            for (GroupArtifact ga : gas) {
                if (Objects.equals(c.getGroupId(), ga.getGroupId()) &&
                    Objects.equals(c.getArtifactId(), ga.getArtifactId())) {
                    return null;
                }
            }
            return c;
        }, repositories, ctx);
    }

    public GradleDependencyConfiguration upgradeDirectDependencies(
            Collection<GroupArtifactVersion> gavs,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        return mapDependencies(d -> {
            for (GroupArtifactVersion gav : gavs) {
                if (Objects.equals(d.getGroupId(), gav.getGroupId()) &&
                    Objects.equals(d.getArtifactId(), gav.getArtifactId()) &&
                    !Objects.equals(d.getVersion(), Semver.max(d.getVersion(), gav.getVersion()))) {
                    return d.withGav(new GroupArtifactVersion(gav.getGroupId(), gav.getArtifactId(), gav.getVersion()));
                }
            }
            return d;
        }, repositories, ctx);
    }

    /**
     * Produces a GradleDependencyConfiguration where dependencies with the specified GroupId and ArtifactId have been
     * updated to use a new version number.
     */
    public GradleDependencyConfiguration upgradeDirectDependency(
            GroupArtifactVersion gav,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        return mapDependencies(d -> {
            if (Objects.equals(d.getGroupId(), gav.getGroupId()) &&
                Objects.equals(d.getArtifactId(), gav.getArtifactId()) &&
                !Objects.equals(d.getVersion(), Semver.max(d.getVersion(), gav.getVersion()))) {
                return d.withGav(gav);
            }
            return d;
        }, repositories, ctx);
    }

    public GradleDependencyConfiguration changeDependencyConstraints(
            Collection<GroupArtifactVersion> gavs,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        return mapConstraints(c -> {
            for (GroupArtifactVersion gav : gavs) {
                if (Objects.equals(c.getGroupId(), gav.getGroupId()) &&
                    Objects.equals(c.getArtifactId(), gav.getArtifactId()) &&
                    !Objects.equals(c.approximateEffectiveVersion(), gav.getVersion())) {
                    return c.withPreferredVersion(null)
                            .withStrictVersion(null)
                            .withRequiredVersion(gav.getVersion());
                }
            }
            return c;
        }, repositories, ctx);
    }

    /**
     * Apply a transformation to this configuration's constraints.
     * Does not handle automatically updating configurations which extend from this one.
     */
    public GradleDependencyConfiguration mapConstraints(
            Function<GradleDependencyConstraint, @Nullable GradleDependencyConstraint> mapping,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        List<GradleDependencyConstraint> newConstraints = ListUtils.map(constraints, mapping);
        if (constraints == newConstraints) {
            return this;
        }
        return withConstraints(newConstraints)
                .markForReResolution(repositories, ctx);
    }

    public GradleDependencyConfiguration addConstraint(
            GradleDependencyConstraint constraint,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        List<GradleDependencyConstraint> newConstraints = ListUtils.concat(constraints, constraint);
        if (constraints == newConstraints) {
            return this;
        }
        return withConstraints(newConstraints)
                .markForReResolution(repositories, ctx);
    }

    /**
     * Update a matching constraint in place or add a new one as needed.
     */
    public GradleDependencyConfiguration addOrUpdateConstraint(
            GroupArtifactVersion gav,
            List<MavenRepository> repositories,
            ExecutionContext ctx) {
        return addOrUpdateConstraint(GradleDependencyConstraint.builder()
                .groupId(gav.getGroupId() == null ? "" : gav.getGroupId())
                .artifactId(gav.getArtifactId())
                .requiredVersion(gav.getVersion())
                .build(), repositories, ctx);
    }

    /**
     * Update a matching constraint in place or add a new one as needed.
     */
    public GradleDependencyConfiguration addOrUpdateConstraint(
            GradleDependencyConstraint constraint,
            List<MavenRepository> repositories,
            ExecutionContext ctx) {
        GradleDependencyConfiguration maybeUpdated = mapConstraints(it -> {
            if (Objects.equals(it.getArtifactId(), constraint.getArtifactId()) &&
                Objects.equals(it.getGroupId(), constraint.getGroupId()) &&
                !Objects.equals(it.approximateEffectiveVersion(), constraint.approximateEffectiveVersion())) {
                return constraint;
            }
            return it;
        }, repositories, ctx);
        if (maybeUpdated == this && (constraints == null || constraints.stream().noneMatch(it ->
                Objects.equals(it.getArtifactId(), constraint.getArtifactId()) &&
                Objects.equals(it.getGroupId(), constraint.getGroupId())))) {
            maybeUpdated = addConstraint(constraint, repositories, ctx);
        }
        return maybeUpdated;
    }

    /**
     * Produce a new GradleDependencyConfiguration according to the supplied mapping function.
     *
     * @param mapping An arbitrary mapping function which is applied to the requested dependencies of the named configuration.
     * @param repositories The repositories to resolve the new requested dependencies from.
     * @param ctx the ExecutionContext of a recipe run suitable for retrieving HTTP communication and dependency caching configuration.
     * @return A GradleDependencyConfiguration with its requested and resolved dependencies upgraded according to the mapping function.
     *         Or the original GradleDependencyConfiguration if the mapping function made no changes.
     *         If there was a problem downloading the new requested dependencies the MavenDownloadingException will be noted in the exception field.
     */
    public GradleDependencyConfiguration mapDependencies(
            Function<Dependency, @Nullable Dependency> mapping,
            List<MavenRepository> repositories,
            ExecutionContext ctx
    ) {
        List<Dependency> newRequested = ListUtils.map(requested, mapping);
        if (requested == newRequested) {
            return this;
        }

        return withRequested(newRequested)
                .markForReResolution(repositories, ctx);
    }

    /**
     * Combines the constraints applicable to this configuration with any BOMs found in the provided list of dependencies
     * to produce a list of managed dependencies which approximately represents all the relevant versions.
     *
     * @param maybeContainsBoms a list of dependencies. Those that are marked with an org.gradle.category indicating
     *                          they are to be treated as BOMs are considered and the rest ignored.
     */
    private List<ManagedDependency> managedFrom(List<Dependency> maybeContainsBoms) {
        List<GradleDependencyConstraint> allConstraints = getAllConstraints();
        List<ManagedDependency> managed = new ArrayList<>(allConstraints.size() + maybeContainsBoms.size());
        for (Dependency maybeBom : maybeContainsBoms) {
            maybeBom.findAttribute(Category.class).ifPresent(category -> {
                if (category.isBom()) {
                    managed.add(new ManagedDependency.Imported(maybeBom.getGav()));
                }
            });
        }

        for (GradleDependencyConstraint constraint : allConstraints) {
            String version = null;
            if (StringUtils.isNotEmpty(constraint.getStrictVersion())) {
                version = constraint.getStrictVersion();
            } else if (StringUtils.isNotEmpty(constraint.getRequiredVersion())) {
                version = constraint.getRequiredVersion();
            } else if (StringUtils.isNotEmpty(constraint.getPreferredVersion())) {
                version = constraint.getPreferredVersion();
            }
            if (version == null) {
                continue;
            }
            managed.add(new ManagedDependency.Defined(
                    new GroupArtifactVersion(constraint.getGroupId(), constraint.getArtifactId(), version),
                    null,
                    null,
                    null,
                    null
            ));
        }

        return managed;
    }

    /**
     * Whether a declared version is one of Gradle's dynamic version notations. Maven does not know these, so
     * {@link #withConcreteVersion} picks a version for them first. Maven resolves its own version ranges and
     * {@code LATEST}/{@code RELEASE} from metadata, so those are left to it.
     */
    private static boolean isGradleDynamicVersion(String version) {
        return version.regionMatches(true, 0, LATEST_STATUS_PREFIX, 0, LATEST_STATUS_PREFIX.length()) ||
               XRange.build(version, null).isValid();
    }

    /**
     * Resolve a Gradle dynamic version to a concrete version published in the module's
     * {@code maven-metadata.xml}. The selector names a set of candidate versions rather than an artifact,
     * so a POM requested at its literal path asks for a file that cannot exist.
     *
     * @throws MavenDownloadingException if the selector cannot be resolved, so that no POM is requested for
     *                                   it and the caller treats it as any other resolution failure.
     */
    private static Dependency withConcreteVersion(Dependency dep, MavenPomDownloader mpd, List<MavenRepository> repositories) throws MavenDownloadingException {
        String declaredVersion = dep.getVersion();
        if (declaredVersion == null || dep.getGroupId() == null || !isGradleDynamicVersion(declaredVersion)) {
            return dep;
        }
        GroupArtifact ga = dep.getGav().asGroupArtifact();
        String version = null;
        // Gradle accepts any status after "latest.", including statuses no comparator models. Such a
        // selector is unresolvable, so not even metadata is requested for it.
        Validated<VersionComparator> selector = Semver.validate(declaredVersion, null);
        if (selector.isValid()) {
            MavenMetadata metadata = mpd.downloadMetadata(ga, null, repositories);
            version = requireNonNull(selector.getValue()).maxSatisfying(metadata.getVersioning().getVersions()).orElse(null);
        }
        if (version == null) {
            throw new MavenDownloadingException("Unable to resolve the dynamic version \"" + declaredVersion +
                                                "\" of " + ga + " to a published version.", null, dep.getGav());
        }
        return dep.withGav(dep.getGav().withVersion(version));
    }

    /**
     * Produce a Maven POM whose resolution produces results often identical and hopefully at least _similar_ to what Gradle would resolve.
     */
    private Pom singleDependencyPom(Dependency requested, List<Dependency> maybeContainsBoms, List<MavenRepository> repositories, ExecutionContext ctx) {
        // Gradle Dependency tend to list their "scope" as the name of the gradle configuration they are listed in
        Dependency mavenCompatibleRequested = requested.withScope("compile");
        if (requested.findAttribute(Category.class).isPresent()) {
            mavenCompatibleRequested = mavenCompatibleRequested.withType("pom");
        }
        GroupArtifactVersion requestedGav = requested.getGav();
        List<Dependency> bomsOnly = ListUtils.filter(maybeContainsBoms, it -> it.findAttribute(Category.class).isPresent());
        return Pom.builder()
                .gav(requestedGav.asResolved()
                        .withGroupId("sdp-" + requestedGav.getGroupId())
                        .withArtifactId("sdp-" + requestedGav.getArtifactId())
                        // Only if all of these things are identical should this be retrieved from a cache
                        .withVersion(String.valueOf(Objects.hash(requested, getAllConstraints(), bomsOnly, repositories)))
                )
                .repositories(repositories)
                .dependencyManagement(managedFrom(bomsOnly))
                .dependencies(singletonList(mavenCompatibleRequested))
                .sourcePath(Paths.get("pom.xml"))
                .build();
    }

    /**
     * Recursively update the extendsFrom in the collection to point to only other members of that same collection.
     * This mutates objects in the collections passed in as parameters.
     */
    public static Map<String, GradleDependencyConfiguration> updateExtendsFrom(Map<String, GradleDependencyConfiguration> updatedConfigurations, Map<String, GradleDependencyConfiguration> untouchedConfigurations) {
        Map<String, GradleDependencyConfiguration> result = new HashMap<>();
        for (GradleDependencyConfiguration conf : updatedConfigurations.values()) {
            conf.unsafeSetExtendsFrom(ListUtils.map(conf.getExtendsFrom(), extending ->
                    updatedConfigurations.getOrDefault(extending.getName(), untouchedConfigurations.get(extending.getName()))));
            result.put(conf.getName(), conf);
        }
        for (GradleDependencyConfiguration conf : untouchedConfigurations.values()) {
            conf.unsafeSetExtendsFrom(ListUtils.map(conf.getExtendsFrom(), extending ->
                    updatedConfigurations.getOrDefault(extending.getName(), untouchedConfigurations.get(extending.getName()))));
            result.put(conf.getName(), conf);
        }
        return result;
    }


    /**
     *
     */
    @SuppressWarnings("MethodDoesntCallSuperMethod")
    @Override
    protected GradleDependencyConfiguration clone() {
        // When I defined GradleDependencyConfiguration I foolishly made extendsFrom() a list of other GradleDependencyConfiguration
        // instead of a list of names, thinking the user-friendliness would be worth the additional complexity.
        // These are the wages of that sin.
        return new GradleDependencyConfiguration(
                name,
                description,
                isTransitive,
                isCanBeResolved,
                isCanBeConsumed,
                isCanBeDeclared,
                extendsFrom.stream().map(GradleDependencyConfiguration::clone).collect(toList()),
                requested,
                getDirectResolved(),
                exceptionType,
                message,
                constraints,
                attributes,
                exclusions
        );
    }
}
