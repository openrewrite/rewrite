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

import lombok.Value;
import org.gradle.api.Project;
import org.gradle.api.artifacts.*;
import org.gradle.api.artifacts.repositories.ArtifactRepository;
import org.gradle.api.artifacts.repositories.MavenArtifactRepository;
import org.gradle.api.artifacts.repositories.PasswordCredentials;
import org.gradle.api.attributes.Attribute;
import org.gradle.api.attributes.HasAttributes;
import org.gradle.api.capabilities.Capability;
import org.gradle.api.credentials.Credentials;
import org.gradle.api.initialization.Settings;
import org.gradle.api.internal.plugins.PluginManagerInternal;
import org.gradle.api.plugins.PluginManager;
import org.gradle.api.provider.Property;
import org.gradle.internal.artifacts.repositories.AuthenticationSupportedInternal;
import org.gradle.invocation.DefaultGradle;
import org.gradle.plugin.use.PluginId;
import org.gradle.util.GradleVersion;
import org.jspecify.annotations.Nullable;
import org.openrewrite.gradle.attributes.Capabilities;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.attributes.RichVersion;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedGroupArtifactVersion;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.util.Collections.*;
import static java.util.stream.Collectors.*;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.gradle.marker.GradleSettingsBuilder.GRADLE_PLUGIN_PORTAL;

public final class GradleProjectBuilder {

    private GradleProjectBuilder() {
    }

    public static GradleProject gradleProject(Project project) {
        // Ordered as declared, as everything the marker holds is, so that the same build yields the same marker
        Set<MavenRepository> pluginRepositories = new LinkedHashSet<>();
        if (GradleVersion.current().compareTo(GradleVersion.version("4.4")) >= 0) {
            Settings settings = ((DefaultGradle) project.getGradle()).getSettings();
            pluginRepositories.addAll(mapRepositories(settings.getPluginManagement().getRepositories()));
            pluginRepositories.addAll(mapRepositories(settings.getBuildscript().getRepositories()));
        }
        List<ArtifactRepository> repositories = new ArrayList<>(project.getRepositories());
        if (GradleVersion.current().compareTo(GradleVersion.version("6.8")) >= 0) {
            Settings settings = ((DefaultGradle) project.getGradle()).getSettings();
            //noinspection UnstableApiUsage
            repositories.addAll(settings.getDependencyResolutionManagement().getRepositories());
        }
        pluginRepositories.addAll(mapRepositories(project.getBuildscript().getRepositories()));
        if (pluginRepositories.isEmpty()) {
            pluginRepositories.add(GRADLE_PLUGIN_PORTAL);
        }

        return new GradleProject(randomId(),
                project.getGroup().toString(),
                project.getName(),
                project.getVersion().toString(),
                project.getPath(),
                GradleProjectBuilder.pluginDescriptors(project.getPluginManager()),
                mapRepositories(repositories),
                null,
                GradleProjectBuilder.dependencyConfigurations(project.getConfigurations()),
                new GradleBuildscript(
                        randomId(),
                        new ArrayList<>(pluginRepositories),
                        GradleProjectBuilder.dependencyConfigurations(project.getBuildscript().getConfigurations())
                ),
                springDependencyManagementPlugin(project),
                buildFilePath(project),
                publication(project),
                null);
    }

    /**
     * The coordinate the project is published under, or null when it publishes nothing or has no main publication.
     */
    public static @Nullable GroupArtifactVersion publication(Project project) {
        return PublishedCoordinate.of(project);
    }

    /**
     * Relative rather than absolute so the build machine's layout does not leak into the LST.
     */
    private static String buildFilePath(Project project) {
        return project.getProjectDir().toPath().relativize(project.getBuildFile().toPath()).toString();
    }

    // Reflective because OpenRewrite depends on neither plugin, and null when anything is unavailable so that
    // recipes fall back to what the scripts say.
    private static @Nullable SpringDependencyManagementPlugin springDependencyManagementPlugin(Project project) {
        try {
            Object extension = project.getExtensions().findByName("dependencyManagement");
            if (extension == null) {
                return null;
            }
            //noinspection unchecked
            Map<String, String> importedProperties = (Map<String, String>) extension.getClass()
                    .getMethod("getImportedProperties").invoke(extension);
            //noinspection unchecked
            Map<String, String> managedVersions = (Map<String, String>) extension.getClass()
                    .getMethod("getManagedVersions").invoke(extension);
            return new SpringDependencyManagementPlugin(
                    importedBoms(project, extension),
                    importedProperties == null ? emptyMap() : new LinkedHashMap<>(importedProperties),
                    managedVersions == null ? emptyMap() : new LinkedHashMap<>(managedVersions));
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static List<GroupArtifactVersion> importedBoms(Project project, Object extension) {
        List<GroupArtifactVersion> boms = new ArrayList<>();
        // The Boot plugin publishes the coordinates it imports, so prefer that over the other plugin's internals
        Object bootPlugin = project.getPlugins().findPlugin("org.springframework.boot");
        if (bootPlugin != null) {
            try {
                Object coordinates = bootPlugin.getClass().getField("BOM_COORDINATES").get(null);
                GroupArtifactVersion gav = parseCoordinates(String.valueOf(coordinates));
                if (gav != null) {
                    boms.add(gav);
                }
            } catch (Exception | LinkageError ignored) {
                // Fall through to the dependency management plugin's own view of what it imported
            }
        }
        try {
            Field containerField = extension.getClass().getDeclaredField("dependencyManagementContainer");
            containerField.setAccessible(true);
            Object container = containerField.get(extension);
            Object globalDependencyManagement = container.getClass().getMethod("getGlobalDependencyManagement").invoke(container);
            Method getImportedBomReferences = globalDependencyManagement.getClass().getDeclaredMethod("getImportedBomReferences");
            getImportedBomReferences.setAccessible(true);
            Object references = getImportedBomReferences.invoke(globalDependencyManagement);
            if (references instanceof Iterable) {
                for (Object reference : (Iterable<?>) references) {
                    Object coordinates = reference.getClass().getMethod("getCoordinates").invoke(reference);
                    GroupArtifactVersion gav = coordinates == null ? null : new GroupArtifactVersion(
                            (String) coordinates.getClass().getMethod("getGroupId").invoke(coordinates),
                            (String) coordinates.getClass().getMethod("getArtifactId").invoke(coordinates),
                            (String) coordinates.getClass().getMethod("getVersion").invoke(coordinates));
                    if (gav != null && gav.getArtifactId() != null && !boms.contains(gav)) {
                        boms.add(gav);
                    }
                }
            }
        } catch (Exception | LinkageError ignored) {
            // Plugin internals differ across versions; what the Boot plugin reported, if anything, still stands
        }
        return boms;
    }

    private static @Nullable GroupArtifactVersion parseCoordinates(String coordinates) {
        String[] gav = coordinates.split(":");
        return gav.length == 3 ? new GroupArtifactVersion(gav[0], gav[1], gav[2]) : null;
    }

    static List<MavenRepository> mapRepositories(List<ArtifactRepository> repositories) {
        return repositories.stream()
                .filter(MavenArtifactRepository.class::isInstance)
                .map(MavenArtifactRepository.class::cast)
                .map(repo -> withAuthentication(repo, MavenRepository.builder()
                        .id(repo.getName())
                        .uri(repo.getUrl().toString())
                        .releases(true)
                        .snapshots(true))
                        .build())
                .collect(toList());
    }

    private static MavenRepository.Builder withAuthentication(MavenArtifactRepository repo, MavenRepository.Builder builder) {
        if (!(repo instanceof AuthenticationSupportedInternal)) {
            return builder;
        }

        Credentials credentials = getCredentials((AuthenticationSupportedInternal) repo);
        if (credentials instanceof PasswordCredentials) {
            PasswordCredentials passwordCredentials = (PasswordCredentials) credentials;
            if (passwordCredentials.getUsername() != null) {
                builder = builder.username(passwordCredentials.getUsername());
            }
            if (passwordCredentials.getPassword() != null) {
                builder = builder.password(passwordCredentials.getPassword());
            }
        }
        return builder;
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Credentials getCredentials(AuthenticationSupportedInternal authenticatedRepo) {
        try {
            Method getConfiguredCredentialsMethod = AuthenticationSupportedInternal.class.getDeclaredMethod("getConfiguredCredentials");
            Object configuredCredentials = getConfiguredCredentialsMethod.invoke(authenticatedRepo);
            if (configuredCredentials instanceof Property) {
                // Gradle 6.6+ returns a Property<Credentials> instance
                return ((Property<Credentials>) configuredCredentials).getOrNull();
            }
            if (configuredCredentials instanceof Credentials) {
                // Gradle < 6.6 returns a Credentials instance
                return (Credentials) configuredCredentials;
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static List<GradlePluginDescriptor> pluginDescriptors(@Nullable PluginManager pluginManager) {
        if (pluginManager instanceof PluginManagerInternal) {
            return pluginDescriptors((PluginManagerInternal) pluginManager);
        }
        return emptyList();
    }

    public static List<GradlePluginDescriptor> pluginDescriptors(PluginManagerInternal pluginManager) {
        return pluginManager.getPluginContainer().stream()
                .map(plugin -> new GradlePluginDescriptor(
                        plugin.getClass().getName(),
                        pluginIdForClass(pluginManager, plugin.getClass())))
                .collect(toList());
    }

    private static @Nullable String pluginIdForClass(PluginManagerInternal pluginManager, Class<?> pluginClass) {
        try {
            Method findPluginIdForClass = PluginManagerInternal.class.getMethod("findPluginIdForClass", Class.class);
            //noinspection unchecked
            Optional<PluginId> maybePluginId = (Optional<PluginId>) findPluginIdForClass.invoke(pluginManager, pluginClass);
            return maybePluginId.map(PluginId::getId).orElse(null);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            // On old versions of gradle that don't have this method, returning null is fine
        }
        return null;
    }

    private static boolean isCanBeDeclared(Configuration configuration) {
        try {
            Method isCanBeDeclared = Configuration.class.getMethod("isCanBeDeclared");
            return (boolean) isCanBeDeclared.invoke(configuration);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            // On old versions of gradle that don't have this method will fall back on a heuristic
            // Commonly not-for-declaration configurations include "compileClasspath", "TestRuntimeClasspath"
            // But _not_ included is the buildscript "classpath" configuration
            return !configuration.getName().endsWith("Classpath");
        }
    }

    private static final Map<GroupArtifact, GroupArtifact> groupArtifactCache = new ConcurrentHashMap<>();

    private static GroupArtifact groupArtifact(org.openrewrite.maven.tree.Dependency dep) {
        //noinspection ConstantConditions
        return groupArtifactCache.computeIfAbsent(new GroupArtifact(dep.getGroupId(), dep.getArtifactId()), it -> it);
    }

    private static GroupArtifact groupArtifact(ResolvedDependency dep) {
        return groupArtifactCache.computeIfAbsent(new GroupArtifact(dep.getModuleGroup(), dep.getModuleName()), it -> it);
    }

    private static final Map<GroupArtifactVersion, GroupArtifactVersion> groupArtifactVersionCache = new ConcurrentHashMap<>();

    private static GroupArtifactVersion groupArtifactVersion(ResolvedDependency dep) {
        return groupArtifactVersionCache.computeIfAbsent(
                new GroupArtifactVersion(dep.getModuleGroup(), dep.getModuleName(), unspecifiedToNull(dep.getModuleVersion())),
                it -> it);
    }

    private static GroupArtifactVersion groupArtifactVersion(Dependency dep) {
        return groupArtifactVersionCache.computeIfAbsent(
                new GroupArtifactVersion(dep.getGroup(), dep.getName(), unspecifiedToNull(dep.getVersion())), it -> it);
    }

    private static final Map<ResolvedGroupArtifactVersion, ResolvedGroupArtifactVersion> resolvedGroupArtifactVersionCache = new ConcurrentHashMap<>();

    private static ResolvedGroupArtifactVersion resolvedGroupArtifactVersion(ResolvedDependency dep) {
        return resolvedGroupArtifactVersionCache.computeIfAbsent(new ResolvedGroupArtifactVersion(
                        null, dep.getModuleGroup(), dep.getModuleName(), dep.getModuleVersion(), null),
                it -> it);
    }

    /**
     * Some Gradle dependency functions will have the String "unspecified" to indicate a missing value.
     * Rewrite's dependency API represents these missing things as "null"
     */
    private static @Nullable String unspecifiedToNull(@Nullable String maybeUnspecified) {
        if ("unspecified".equals(maybeUnspecified)) {
            return null;
        }
        return maybeUnspecified;
    }

    /**
     * The markers of every configuration in the container. rewrite-gradle's bundled resolver builds them this way too.
     */
    public static Map<String, GradleDependencyConfiguration> dependencyConfigurations(ConfigurationContainer configurationContainer) {
        // In the order the container lists them
        Map<String, GradleDependencyConfiguration> results = new LinkedHashMap<>();
        List<Configuration> configurations = new ArrayList<>(configurationContainer);
        for (Configuration conf : configurations) {
            try {
                List<Dependency> declared = new ArrayList<>(conf.getAllDependencies());
                ResolvedConfiguration resolvedConf = null;
                // Archives and default are redundant with other configurations
                // Newer versions of gradle display warnings with long stack traces when attempting to resolve them
                // Some Scala plugin we don't care about creates configurations that, for some unknown reason, are difficult to resolve
                if (conf.isCanBeResolved() && !"archives".equals(conf.getName()) && !"default".equals(conf.getName()) && !conf.getName().startsWith("incrementalScalaAnalysis")) {
                    resolvedConf = conf.getResolvedConfiguration();
                }

                // Read the excludes after resolving, since the Spring dependency management plugin adds its own to
                // the dependencies as the configuration resolves
                List<org.openrewrite.maven.tree.Dependency> requested = declared.stream()
                        .map(dep -> dependency(dep, conf))
                        .collect(toList());
                // A plugin can add dependencies as the configuration resolves
                List<org.openrewrite.maven.tree.Dependency> pluginDeclared = new ArrayList<>();
                if (resolvedConf != null) {
                    for (Dependency dep : conf.getAllDependencies()) {
                        if (!declared.contains(dep)) {
                            pluginDeclared.add(dependency(dep, conf));
                        }
                    }
                }

                List<org.openrewrite.maven.tree.ResolvedDependency> resolved;
                Map<GroupArtifact, org.openrewrite.maven.tree.Dependency> gaToRequested = requested.stream()
                        .collect(toMap(GradleProjectBuilder::groupArtifact, dep -> dep, (a, b) -> a, LinkedHashMap::new));
                String exceptionType = null;
                String exceptionMessage = null;
                List<String> detectedCycles = new ArrayList<>();
                if (resolvedConf != null) {
                    if (resolvedConf.hasError()) {
                        try {
                            resolvedConf.rethrowFailure();
                        } catch (ResolveException e) {
                            exceptionType = e.getClass().getName();
                            exceptionMessage = e.getMessage();
                        }
                    }
                    // With an error, only the lenient view lists what did resolve; the strict one throws
                    Set<ResolvedDependency> firstLevel = resolvedConf.hasError() ?
                            resolvedConf.getLenientConfiguration().getFirstLevelModuleDependencies() :
                            resolvedConf.getFirstLevelModuleDependencies();
                    Map<GroupArtifact, ResolvedDependency> gaToResolved = firstLevel.stream()
                            .collect(toMap(GradleProjectBuilder::groupArtifact, dep -> dep, (a, b) -> a, LinkedHashMap::new));
                    resolved = resolved(gaToRequested, gaToResolved, detectedCycles);
                } else {
                    resolved = emptyList();
                }

                // If cycles were detected, record them in the exception fields
                if (!detectedCycles.isEmpty()) {
                    if (exceptionType == null) {
                        exceptionType = "org.openrewrite.gradle.marker.CyclicDependencyException";
                    }
                    String cycleMessage = "Cyclic dependency detected: " + String.join("; ", detectedCycles);
                    if (exceptionMessage == null) {
                        exceptionMessage = cycleMessage;
                    } else {
                        exceptionMessage = exceptionMessage + "; " + cycleMessage;
                    }
                }

                GradleDependencyConfiguration dc = new GradleDependencyConfiguration(conf.getName(), conf.getDescription(),
                        conf.isTransitive(), conf.isCanBeResolved(), conf.isCanBeConsumed(), isCanBeDeclared(conf), emptyList(), requested, resolved, exceptionType, exceptionMessage, constraints(configurationContainer, conf), withCapabilities(attributes(conf), conf), exclusions(conf.getExcludeRules()),
                        pluginDeclared);
                results.put(conf.getName(), dc);
            } catch (Exception e) {
                GradleDependencyConfiguration dc = new GradleDependencyConfiguration(conf.getName(), conf.getDescription(),
                        conf.isTransitive(), conf.isCanBeResolved(), conf.isCanBeConsumed(), isCanBeDeclared(conf), emptyList(), emptyList(), emptyList(), e.getClass().getName(), e.getMessage(), constraints(configurationContainer, conf), withCapabilities(attributes(conf), conf), exclusions(conf.getExcludeRules()));
                results.put(conf.getName(), dc);
            }
        }

        // Record the relationships between dependency configurations
        for (Configuration conf : configurations) {
            if (conf.getExtendsFrom().isEmpty()) {
                continue;
            }
            GradleDependencyConfiguration dc = results.get(conf.getName());
            if (dc != null) {
                List<GradleDependencyConfiguration> extendsFrom = conf.getExtendsFrom().stream()
                        .map(it -> results.get(it.getName()))
                        .collect(toList());
                dc.unsafeSetExtendsFrom(extendsFrom);
            }
        }
        return results;
    }

    private static List<org.openrewrite.gradle.marker.GradleDependencyConstraint> constraints(ConfigurationContainer configurations, Configuration conf) {
        // Discover the results of other resolution strategy manipulation
        // Model them as synthetic constraints so we have knowledge of them for later GradleProject updates
        Set<GradleDependencyConstraint> inferredConstraints = new LinkedHashSet<>();
        if (conf.isCanBeResolved()) {
            try {
                // If conf has already been resolved it is an error to attach a new resolutionStrategy to it
                // So create a new configuration which can inherit everything we're interested in and resolve that
                String name = conf.getName() + "Inheritor";
                if (configurations.findByName(name) != null) {
                    // I'd rather use an anonymous, detached configuration but those are deprecated and don't extendFrom() correctly
                    name = name + new Random().nextInt();
                }
                Configuration inheritor = configurations.create(name);
                inheritor.extendsFrom(conf);
                inheritor.getResolutionStrategy().eachDependency(details -> {
                    ModuleVersionSelector target = details.getTarget();
                    if (!details.getRequested().equals(target)) {
                        inferredConstraints.add(GradleDependencyConstraint.builder()
                                .groupId(target.getGroup())
                                .artifactId(target.getName())
                                .strictVersion(target.getVersion())
                                .build());
                    }
                });
                // The rules run while Gradle resolves the graph, so its files, which are downloads, aren't needed
                inheritor.getIncoming().getResolutionResult().getRoot();
            } catch (Exception e) {
                // this is more of a nice-to-have than an essential
            }
        }
        Set<GradleDependencyConstraint> configuredConstraints = conf.getDependencyConstraints().stream()
                .map(constraint -> new GradleDependencyConstraint(
                        constraint.getGroup(),
                        constraint.getName(),
                        constraint.getVersionConstraint().getRequiredVersion(),
                        constraint.getVersionConstraint().getPreferredVersion(),
                        constraint.getVersionConstraint().getStrictVersion(),
                        constraint.getVersionConstraint().getBranch(),
                        constraint.getReason(),
                        constraint.getVersionConstraint().getRejectedVersions()))
                .collect(toCollection(LinkedHashSet::new));

        return GradleDependencyConfiguration.merge(inferredConstraints, configuredConstraints);
    }

    /**
     * Shared by every configuration of every project. Keyed by everything a cached dependency holds, so that what a
     * configuration gets does not depend on which configuration, or which project, was seen first, which is not the
     * same from one Gradle run to the next. So it is keyed by attributes, since a project or platform dependency has
     * the coordinates of what Gradle resolves it to, and by scope, the configuration the dependency is requested in.
     */
    private static final Map<RequestedKey, org.openrewrite.maven.tree.Dependency>
            requestedCache = new ConcurrentHashMap<>();

    @Value
    private static class RequestedKey {
        GroupArtifactVersion gav;
        Map<String, String> attributes;
        String scope;
    }

    private static org.openrewrite.maven.tree.Dependency dependency(Dependency dep, Configuration configuration) {
        org.openrewrite.maven.tree.Dependency requested = cachedDependency(dep, configuration);
        List<GroupArtifact> exclusions = exclusions(dep);
        // The cache isn't keyed by excludes, so declarations that differ only in their excludes must not share it
        return exclusions.isEmpty() ? requested : requested.withExclusions(exclusions);
    }

    private static List<GroupArtifact> exclusions(Dependency dep) {
        if (!(dep instanceof ModuleDependency)) {
            return emptyList();
        }
        return exclusions(((ModuleDependency) dep).getExcludeRules());
    }

    private static List<GroupArtifact> exclusions(Set<ExcludeRule> rules) {
        if (rules.isEmpty()) {
            return emptyList();
        }
        List<GroupArtifact> exclusions = new ArrayList<>(rules.size());
        for (ExcludeRule rule : rules) {
            exclusions.add(new GroupArtifact(orWildcard(rule.getGroup()), orWildcard(rule.getModule())));
        }
        return exclusions;
    }

    private static String orWildcard(@Nullable String coordinate) {
        return coordinate == null || coordinate.isEmpty() ? "*" : coordinate;
    }

    private static org.openrewrite.maven.tree.Dependency cachedDependency(Dependency dep, Configuration configuration) {
        GroupArtifactVersion gav = groupArtifactVersion(dep);
        Map<String, String> attributes = withCapabilities(withRichVersion(attributes(dep), dep), dep);
        return requestedCache.computeIfAbsent(new RequestedKey(gav, attributes, configuration.getName()), it -> {
                    String type = "jar";
                    if (Optional.ofNullable(Category.from(attributes.get(Category.key())))
                            .filter(cat -> cat == Category.REGULAR_PLATFORM || cat == Category.ENFORCED_PLATFORM)
                            .isPresent()) {
                        type = "pom";
                    }

                    return org.openrewrite.maven.tree.Dependency.builder()
                            .gav(gav)
                            .type(type)
                            .scope(configuration.getName())
                            .exclusions(emptyList())
                            .attributes(attributes)
                            .build();
                }
        );
    }

    /**
     * The parts of the dependency's rich version that its version alone doesn't say. Gradle reports a strict version as
     * the dependency's version, so a strict one is only flagged.
     */
    private static Map<String, String> withRichVersion(Map<String, String> attributes, Dependency dep) {
        if (!(dep instanceof ExternalDependency) || dep.getVersion() == null) {
            return attributes;
        }
        Map<String, String> result = new TreeMap<>(attributes);
        try {
            VersionConstraint constraint = ((ExternalDependency) dep).getVersionConstraint();
            if (dep.getVersion().equals(constraint.getStrictVersion())) {
                result.put(RichVersion.STRICTLY, "true");
            }
            if (!constraint.getPreferredVersion().isEmpty() && !constraint.getPreferredVersion().equals(dep.getVersion())) {
                result.put(RichVersion.PREFER, constraint.getPreferredVersion());
            }
            if (!constraint.getRejectedVersions().isEmpty()) {
                result.put(RichVersion.REJECT, String.join(";", constraint.getRejectedVersions()));
            }
        } catch (NoSuchMethodError e) {
            // Gradle releases before rich versions
            return attributes;
        }
        return result.size() == attributes.size() ? attributes : result;
    }

    /**
     * The capabilities that a dependency requests, if not those that its target has by default.
     */
    private static Map<String, String> withCapabilities(Map<String, String> attributes, Dependency dep) {
        if (!(dep instanceof ModuleDependency)) {
            return attributes;
        }
        List<String> requested = new ArrayList<>();
        try {
            // Introduced in Gradle 8.11, and what later versions have in place of getRequestedCapabilities
            for (Object selector : (Iterable<?>) ModuleDependency.class.getMethod("getCapabilitySelectors").invoke(dep)) {
                // The selectors' own methods, as their classes aren't public
                for (Class<?> type : selector.getClass().getInterfaces()) {
                    if ("FeatureCapabilitySelector".equals(type.getSimpleName())) {
                        requested.add((String) type.getMethod("getFeatureName").invoke(selector));
                    } else if ("SpecificCapabilitySelector".equals(type.getSimpleName())) {
                        requested.add(type.getMethod("getGroup").invoke(selector) + ":" + type.getMethod("getName").invoke(selector));
                    }
                }
            }
        } catch (ReflectiveOperationException e) {
            try {
                for (Capability capability : ((ModuleDependency) dep).getRequestedCapabilities()) {
                    requested.add(capability.getGroup() + ":" + capability.getName());
                }
            } catch (NoSuchMethodError ignored) {
                // Gradle releases before dependencies could request capabilities
            }
        }
        return withCapabilities(attributes, requested);
    }

    private static Map<String, String> withCapabilities(Map<String, String> attributes, Configuration conf) {
        List<String> provided = new ArrayList<>();
        try {
            for (Capability capability : conf.getOutgoing().getCapabilities()) {
                provided.add(capability.getGroup() + ":" + capability.getName() +
                             (capability.getVersion() == null ? "" : ":" + capability.getVersion()));
            }
        } catch (LinkageError ignored) {
            // Gradle releases before configurations had capabilities
        }
        return withCapabilities(attributes, provided);
    }

    private static Map<String, String> withCapabilities(Map<String, String> attributes, List<String> capabilities) {
        if (capabilities.isEmpty()) {
            return attributes;
        }
        Map<String, String> result = new TreeMap<>(attributes);
        result.put(Capabilities.KEY, String.join(";", capabilities));
        return result;
    }

    private static Map<String, String> attributes(Object maybeAttributed) {
        if (!(maybeAttributed instanceof HasAttributes)) {
            return emptyMap();
        }
        Map<String, String> result = new TreeMap<>();
        HasAttributes attributed = (HasAttributes) maybeAttributed;
        for (Attribute<?> attribute : attributed.getAttributes().keySet()) {
            Object attr = attributed.getAttributes().getAttribute(attribute);
            result.put(attribute.getName(), String.valueOf(attr));
        }
        if (maybeAttributed instanceof ProjectDependency) {
            result.put("org.gradle.api.artifacts.ProjectDependency", projectPath((ProjectDependency) maybeAttributed));
        }
        return result;
    }

    /**
     * Reflectively retrieve the project path for compatibility with a wide range of Gradle versions.
     */
    private static String projectPath(ProjectDependency pd) {
        try {
            // ProjectDependency.getPath introduced in gradle 8.11
            Method getPath = ProjectDependency.class.getMethod("getPath");
            return (String) getPath.invoke(pd);
        } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            // ProjectDependency.getDependencyProject() scheduled for removal in Gradle 9.0
            try {
                //noinspection JavaReflectionMemberAccess
                Method getDependencyProject = ProjectDependency.class.getMethod("getDependencyProject");
                return ((Project) getDependencyProject.invoke(pd)).getPath();
            } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException ex) {
                // All supported versions of Gradle have getPath(), getDependencyProject(), or both, so this hopefully never happens
                throw new IllegalStateException(e);
            }
        }
    }

    static List<org.openrewrite.maven.tree.ResolvedDependency> resolved(
            Map<GroupArtifact, org.openrewrite.maven.tree.Dependency> gaToRequested,
            Map<GroupArtifact, ResolvedDependency> gaToResolved,
            List<String> detectedCycles) {
        // There may not be a requested entry if a dependency substitution rule took effect
        // the DependencyHandler has the substitution mapping buried inside it, but not exposed publicly
        Map<ResolvedGroupArtifactVersion, org.openrewrite.maven.tree.Dependency> firstLevelRequested = new HashMap<>();
        gaToResolved.forEach((ga, resolved) -> firstLevelRequested.put(resolvedGroupArtifactVersion(resolved),
                gaToRequested.getOrDefault(ga, dependency(resolved))));
        Map<org.openrewrite.maven.tree.ResolvedGroupArtifactVersion, org.openrewrite.maven.tree.ResolvedDependency>
                resolvedCache = new HashMap<>();
        return gaToResolved.values().stream()
                .map(resolved -> {
                    // Track the traversal path to detect cycles at any depth
                    List<GroupArtifactVersion> ancestorPath = new ArrayList<>();
                    ancestorPath.add(groupArtifactVersion(resolved));
                    return resolved(resolved, 0, resolvedCache, detectedCycles, ancestorPath, firstLevelRequested);
                })
                .collect(toList());
    }

    /**
     * When there is a resolved dependency that cannot be matched up with a requested dependency, construct a requested
     * dependency corresponding to the exact version which was resolved. This isn't strictly accurate, but there is no
     * obvious way to access the resolution of transitive dependencies to figure out what versions are requested during
     * the resolution process.
     */
    private static org.openrewrite.maven.tree.Dependency dependency(ResolvedDependency dep) {
        GroupArtifactVersion gav = groupArtifactVersion(dep);
        // Synthesize a Category attribute if this is a BOM
        // Both enforcedPlatform() and platform() appear the same in this context, so assume platform()
        boolean platform = dep.getConfiguration().startsWith("platform-");
        Map<String, String> attributes = platform ? singletonMap(Category.key(), "platform") : emptyMap();
        return requestedCache.computeIfAbsent(new RequestedKey(gav, attributes, dep.getConfiguration()), it ->
                org.openrewrite.maven.tree.Dependency.builder()
                        .gav(gav)
                        // platform() dependencies are effectively BOMs, so their jar isn't actually used
                        .type(platform ? "pom" : "jar")
                        .attributes(attributes)
                        .scope(dep.getConfiguration())
                        .exclusions(emptyList())
                        .build());
    }

    static org.openrewrite.maven.tree.ResolvedDependency resolved(
            ResolvedDependency dep, int depth,
            Map<org.openrewrite.maven.tree.ResolvedGroupArtifactVersion, org.openrewrite.maven.tree.ResolvedDependency> resolvedCache,
            List<String> detectedCycles,
            List<GroupArtifactVersion> ancestorPath
    ) {
        return resolved(dep, depth, resolvedCache, detectedCycles, ancestorPath, emptyMap());
    }

    /**
     * A module that is also a first-level dependency is the same node wherever it is reached, so that it has
     * its declared requested dependency and depth 0 whichever path reaches it first.
     */
    private static org.openrewrite.maven.tree.ResolvedDependency resolved(
            ResolvedDependency dep, int pathDepth,
            Map<org.openrewrite.maven.tree.ResolvedGroupArtifactVersion, org.openrewrite.maven.tree.ResolvedDependency> resolvedCache,
            List<String> detectedCycles,
            List<GroupArtifactVersion> ancestorPath,
            Map<ResolvedGroupArtifactVersion, org.openrewrite.maven.tree.Dependency> firstLevelRequested
    ) {
        ResolvedGroupArtifactVersion resolvedGav = resolvedGroupArtifactVersion(dep);
        org.openrewrite.maven.tree.ResolvedDependency resolvedDependency = resolvedCache.get(resolvedGav);
        if (resolvedDependency == null) {
            List<org.openrewrite.maven.tree.ResolvedDependency> dependencies = new ArrayList<>();
            org.openrewrite.maven.tree.Dependency declared = firstLevelRequested.get(resolvedGav);
            org.openrewrite.maven.tree.Dependency requested = declared == null ? dependency(dep) : declared;
            int depth = declared == null ? pathDepth : 0;
            resolvedDependency = org.openrewrite.maven.tree.ResolvedDependency.builder()
                    .gav(resolvedGav)
                    .requested(requested)
                    .dependencies(dependencies)
                    .licenses(emptyList())
                    .type(requested.getType())
                    .depth(depth)
                    .build();
            //we add a temporal resolved dependency in the cache to avoid stackoverflow with dependencies that have cycles
            resolvedCache.put(resolvedGav, resolvedDependency);

            // Detect cycles at any depth by checking if a child dependency is already in our traversal path
            dep.getChildren().forEach(child -> {
                GroupArtifactVersion childGav = groupArtifactVersion(child);
                // Check if the child is already in the current traversal path (cycle detection)
                // Compare by GroupArtifact only since the same artifact may appear with different versions
                GroupArtifact childGa = new GroupArtifact(childGav.getGroupId(), childGav.getArtifactId());
                int cycleIndex = -1;
                for (int i = 0; i < ancestorPath.size(); i++) {
                    GroupArtifactVersion ancestor = ancestorPath.get(i);
                    if (childGa.equals(new GroupArtifact(ancestor.getGroupId(), ancestor.getArtifactId()))) {
                        cycleIndex = i;
                        break;
                    }
                }

                if (cycleIndex >= 0) {
                    // Build the full cycle chain for the error message
                    StringBuilder cycleChain = new StringBuilder();
                    for (int i = cycleIndex; i < ancestorPath.size(); i++) {
                        GroupArtifactVersion gav = ancestorPath.get(i);
                        if (i > cycleIndex) {
                            cycleChain.append(" -> ");
                        }
                        cycleChain.append(gav.getGroupId()).append(":").append(gav.getArtifactId());
                        if (gav.getVersion() != null) {
                            cycleChain.append(":").append(gav.getVersion());
                        }
                    }
                    cycleChain.append(" -> ");
                    cycleChain.append(childGav.getGroupId()).append(":").append(childGav.getArtifactId());
                    if (childGav.getVersion() != null) {
                        cycleChain.append(":").append(childGav.getVersion());
                    }
                    detectedCycles.add(cycleChain.toString());
                } else {
                    // Add current child to the path before recursing
                    ancestorPath.add(childGav);
                    try {
                        dependencies.add(resolved(child, depth + 1, resolvedCache, detectedCycles, ancestorPath,
                                firstLevelRequested));
                    } finally {
                        // Remove from path after processing (backtrack)
                        ancestorPath.remove(ancestorPath.size() - 1);
                    }
                }
            });
        }
        return resolvedDependency;
    }

    @SuppressWarnings("unused")
    public static void clearCaches() {
        requestedCache.clear();
        groupArtifactCache.clear();
        groupArtifactVersionCache.clear();
        resolvedGroupArtifactVersionCache.clear();
    }
}
