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
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Heavyweight;
import org.openrewrite.Tree;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.marker.ProjectIdentity;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.tree.*;

import java.io.Serializable;
import java.util.*;
import java.util.function.Function;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.stream.Collectors.toSet;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.gradle.marker.GradleDependencyConfiguration.updateExtendsFrom;

/**
 * Contains metadata about a Gradle Project. Queried from Gradle itself when the OpenRewrite build plugin runs.
 * Not automatically available on LSTs that aren't parsed through a Gradle plugin, so tests won't automatically have
 * access to this metadata.
 */
@SuppressWarnings("unused")
@Value
@AllArgsConstructor(onConstructor_ = {@JsonCreator})
@Builder
public class GradleProject implements ProjectIdentity, Heavyweight, Serializable {

    /**
     * The project's {@link #getPath() path}, because two projects of a build can have the same name. It is also the
     * {@code projectName} of the {@link org.openrewrite.java.marker.JavaProject} on the project's source files.
     */
    @Override
    public String getProjectName() {
        return StringUtils.isBlank(path) ? name : path;
    }

    @With
    @Builder.Default
    UUID id = randomId();

    @With
    @Nullable
    String group;

    @With
    @Builder.Default
    String name = "";

    @With
    @Nullable
    String version;

    @With
    @Builder.Default
    String path = "";

    @With
    @Builder.Default
    List<GradlePluginDescriptor> plugins = emptyList();

    @With
    @Builder.Default
    List<MavenRepository> mavenRepositories = emptyList();

    @SuppressWarnings("DeprecatedIsStillUsed")
    @With
    @Deprecated
    @Nullable
    List<MavenRepository> mavenPluginRepositories;

    @Builder.Default
    Map<String, GradleDependencyConfiguration> nameToConfiguration = emptyMap();

    @Builder.Default
    @With
    GradleBuildscript buildscript = new GradleBuildscript(randomId(), emptyList(), emptyMap());

    /**
     * State of the {@code io.spring.dependency-management} plugin, or null when it is not applied.
     */
    @With
    @Nullable
    SpringDependencyManagementPlugin springDependencyManagementPlugin;

    /**
     * The project's build script, relative to its project directory and with platform separators as
     * {@code SourceFile.getSourcePath()} records them; null on LSTs parsed before this field existed.
     * Gradle permits a name other than {@code build.gradle} via {@code ProjectDescriptor.setBuildFileName},
     * so the conventional names alone cannot identify a build script.
     */
    @With
    @Nullable
    String buildFilePath;

    /**
     * The coordinate the build publishes this project under, which may differ from its {@link #group} and
     * {@link #name}. Null when it publishes nothing, or several things with none of them the main one.
     */
    @With
    @Nullable
    GroupArtifactVersion publication;

    /**
     * Where this project's versions come from when a script doesn't write them itself. Null when that wasn't recorded,
     * as on older LSTs. A version that isn't listed can still be in use.
     */
    @With
    @Nullable
    List<VersionSource> versionSources;

    /**
     * The test framework each {@code Test} task of the project ended up with once Gradle had configured the build,
     * keyed by task name. Unlike what the build script says, this includes what applied plugins and shared build logic
     * (convention plugins, included builds, applied scripts, plugins from other repositories) configured.
     * A value is {@link #TEST_FRAMEWORK_JUNIT_PLATFORM}, {@link #TEST_FRAMEWORK_JUNIT} (Gradle's default),
     * {@link #TEST_FRAMEWORK_TESTNG}, or the simple name of the framework class for any other.
     * Null on LSTs built before this field existed, or when Gradle could not report it.
     */
    @With
    @Nullable
    Map<String, String> testFrameworks;

    public static final String TEST_FRAMEWORK_JUNIT_PLATFORM = "junit-platform";
    public static final String TEST_FRAMEWORK_JUNIT = "junit";
    public static final String TEST_FRAMEWORK_TESTNG = "testng";

    /**
     * @return True when Gradle reported at least one {@code Test} task and every one runs on the JUnit Platform,
     * so nothing more needs to be configured to run JUnit Jupiter tests. False when any task uses another framework,
     * there are no {@code Test} tasks, or {@link #getTestFrameworks()} is not known.
     */
    public boolean allTestTasksUseJUnitPlatform() {
        return testFrameworks != null && !testFrameworks.isEmpty() &&
               testFrameworks.values().stream().allMatch(TEST_FRAMEWORK_JUNIT_PLATFORM::equals);
    }

    public GradleBuildscript getBuildscript() {
        // Temporary workaround for better compatibility with old LSTs that don't have a buildscript field yet.
        //noinspection ConstantValue
        if (buildscript == null) {
            return new GradleBuildscript(randomId(), emptyList(), emptyMap());
        }
        return buildscript;
    }

    /**
     * Get a list of Maven plugin repositories.
     *
     * @return list of Maven plugin repositories
     * @deprecated Use {@link GradleBuildscript#getMavenRepositories()} instead.
     */
    @Deprecated
    public List<MavenRepository> getMavenPluginRepositories() {
        //noinspection ConstantValue
        if (buildscript != null) {
            return buildscript.getMavenRepositories();
        }
        return mavenPluginRepositories == null ? emptyList() : mavenPluginRepositories;
    }

    public @Nullable GradleDependencyConfiguration getConfiguration(String name) {
        return nameToConfiguration.get(name);
    }

    public List<GradleDependencyConfiguration> getConfigurations() {
        return new ArrayList<>(nameToConfiguration.values());
    }

    /**
     * List the configurations which extend from the given configuration.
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
     * When querying "implementation" with transitive is false this function will return [compileClasspath, runtimeClasspath, testImplementation].
     * When transitive is true this function will also return [testCompileClasspath, testRuntimeClasspath].
     */
    public List<GradleDependencyConfiguration> configurationsExtendingFrom(
            GradleDependencyConfiguration parentConfiguration,
            boolean transitive
    ) {
        return configurationsExtendingFrom(parentConfiguration, nameToConfiguration, transitive);
    }

    /**
     * List the configurations which extend from the given configuration.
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
     * When querying "implementation" with transitive is false this function will return [compileClasspath, runtimeClasspath, testImplementation].
     * When transitive is true this function will also return [testCompileClasspath, testRuntimeClasspath].
     */
    public static List<GradleDependencyConfiguration> configurationsExtendingFrom(GradleDependencyConfiguration parentConfiguration, Map<String, GradleDependencyConfiguration> nameToConfiguration, boolean transitive) {
        Map<String, List<GradleDependencyConfiguration>> extendingByName = new HashMap<>();
        for (GradleDependencyConfiguration configuration : nameToConfiguration.values()) {
            for (GradleDependencyConfiguration extendsFrom : configuration.getExtendsFrom()) {
                extendingByName.computeIfAbsent(extendsFrom.getName(), k -> new ArrayList<>()).add(configuration);
            }
        }
        // By name, as hashing a configuration resolves it
        Map<String, GradleDependencyConfiguration> result = new LinkedHashMap<>();
        addExtending(parentConfiguration.getName(), extendingByName, transitive, result);
        result.remove(parentConfiguration.getName());
        return new ArrayList<>(result.values());
    }

    private static void addExtending(String parent, Map<String, List<GradleDependencyConfiguration>> extendingByName,
                                     boolean transitive, Map<String, GradleDependencyConfiguration> result) {
        for (GradleDependencyConfiguration extending : extendingByName.getOrDefault(parent, emptyList())) {
            // Configurations share parents, so one can be reached many ways
            if (result.putIfAbsent(extending.getName(), extending) == null && transitive) {
                addExtending(extending.getName(), extendingByName, true, result);
            }
        }
    }

    public GradleProject withNameToConfiguration(Map<String, GradleDependencyConfiguration> nameToConfiguration) {
        Map<String, GradleDependencyConfiguration> configurations = new HashMap<>(nameToConfiguration);
        for (GradleDependencyConfiguration gdc : configurations.values()) {
            List<GradleDependencyConfiguration> extendsFromList = new ArrayList<>(gdc.getExtendsFrom());
            boolean changed = false;
            for (int i = 0; i < extendsFromList.size(); i++) {
                GradleDependencyConfiguration extendsFrom = extendsFromList.get(i);
                if (configurations.get(extendsFrom.getName()) != extendsFrom) {
                    extendsFromList.set(i, configurations.get(extendsFrom.getName()));
                    changed = true;
                }
            }
            if (changed) {
                configurations.put(gdc.getName(), gdc.withExtendsFrom(extendsFromList));
            }
        }

        return new GradleProject(
                id,
                group,
                name,
                version,
                path,
                plugins,
                mavenRepositories,
                mavenPluginRepositories,
                configurations,
                buildscript,
                springDependencyManagementPlugin,
                buildFilePath,
                publication,
                versionSources,
                testFrameworks
        );
    }


    public GradleProject removeDirectDependencies(Collection<GroupArtifact> gas, ExecutionContext ctx) {
        return mapConfigurations(
                conf -> conf.removeDirectDependencies(gas, getMavenRepositories(), ctx),
                ctx
        );
    }

    public GradleProject removeConstraints(Collection<GroupArtifact> gas, ExecutionContext ctx) {
        return mapConfigurations(
                conf -> conf.removeConstraints(gas, getMavenRepositories(), ctx),
                ctx
        );
    }

    /**
     * Upgrade the specified dependency within all configurations.
     */
    public GradleProject upgradeDirectDependencyVersions(Collection<GroupArtifactVersion> gavs, ExecutionContext ctx) {
        return mapConfigurations(
                conf -> conf.upgradeDirectDependencies(gavs, getMavenRepositories(), ctx),
                ctx
        );
    }

    /**
     * Upgrade the specified dependency within the specified configuration and all configurations which extend from that configuration.
     */
    public GradleProject upgradeDirectDependencyVersion(String configuration, GroupArtifactVersion gav, ExecutionContext ctx) {
        return mapConfiguration(
                configuration,
                conf -> conf.upgradeDirectDependency(gav, getMavenRepositories(), ctx),
                ctx);
    }

    public GradleProject addOrUpdateConstraints(Map<String, ? extends Collection<GroupArtifactVersion>> configurationNameToConstraints, ExecutionContext ctx) {
        return mapConfigurations(
                it -> {
                    Collection<GroupArtifactVersion> gavs = configurationNameToConstraints.get(it.getName());
                    if (gavs != null && !gavs.isEmpty()) {
                        for (GroupArtifactVersion gav : gavs) {
                            it = it.addOrUpdateConstraint(gav, mavenRepositories, ctx);
                        }
                    }
                    return it;
                },
                ctx
        );
    }

    /**
     * Applies the specified mapping function to the named configuration and all configurations which extend from it.
     * @param configuration name of the configuration to apply the mapping function to
     * @param mapping mapping function which is expected to either return a new configuration with modifications or the original configuration unchanged
     * @return a GradleProject marker with updated configurations, or the original GradleProject marker if no updates were made.
     */
    public GradleProject mapConfiguration(
            String configuration,
            Function<GradleDependencyConfiguration, @Nullable GradleDependencyConfiguration> mapping,
            ExecutionContext ctx
    ) {
        Set<String> extendingFrom = configurationsExtendingFrom(nameToConfiguration.get(configuration), true).stream()
                .map(GradleDependencyConfiguration::getName)
                .collect(toSet());
        return mapConfigurations(it -> {
            if (configuration.equals(it.getName()) || extendingFrom.contains(it.getName())) {
                return mapping.apply(it);
            }
            return it;
        }, ctx);
    }

    /**
     * Applies a change to the configurations of this project. Those that changed, and those that extend them, resolve
     * again when something reads what they resolve to.
     */
    public GradleProject mapConfigurations(
            Function<GradleDependencyConfiguration, @Nullable GradleDependencyConfiguration> mapping,
            ExecutionContext ctx
    ) {
        Map<String, GradleDependencyConfiguration> updatedConfigurations = new HashMap<>(nameToConfiguration.size());
        Map<String, GradleDependencyConfiguration> untouchedConfigurations = new HashMap<>(nameToConfiguration.size());
        for (GradleDependencyConfiguration configuration : getConfigurations()) {
            GradleDependencyConfiguration mapped = mapping.apply(configuration);
            if (mapped == configuration) {
                untouchedConfigurations.put(configuration.getName(), configuration);
            } else if (mapped != null) {
                updatedConfigurations.put(mapped.getName(), mapped);
            }
        }
        if (updatedConfigurations.isEmpty()) {
            return this;
        }
        // Defensively copy the original configurations so that there's no mutation of the original objects' extendsFrom
        untouchedConfigurations.replaceAll((name, configuration) -> configuration.clone());

        GradleProject result = new GradleProject(
                id,
                group,
                name,
                version,
                path,
                plugins,
                mavenRepositories,
                mavenPluginRepositories,
                updateExtendsFrom(updatedConfigurations, untouchedConfigurations),
                buildscript,
                springDependencyManagementPlugin,
                buildFilePath,
                publication,
                versionSources,
                testFrameworks
        );

        updatedConfigurations.values().forEach(updated -> updated.markForReResolution(getMavenRepositories(), ctx));
        // All configurations extending from a mutated configuration must be marked as requiring re-resolution to propagate heritable changes
        updatedConfigurations.values().stream()
                .flatMap(it -> result.configurationsExtendingFrom(it, true).stream()
                        .map(GradleDependencyConfiguration::getName))
                .map(untouchedConfigurations::get)
                .filter(Objects::nonNull)
                .distinct()
                .forEach(needsUpdate -> needsUpdate.markForReResolution(getMavenRepositories(), ctx));

        ProjectResolution resolution = ProjectResolution.of(result, ctx);
        for (GradleDependencyConfiguration configuration : result.getNameToConfiguration().values()) {
            configuration.resolveWith(resolution);
        }
        return result;
    }

    /**
     * Sets the state of the Spring dependency management plugin, and resolves every configuration again with it when
     * what the plugin manages changed.
     */
    public GradleProject withSpringDependencyManagementPlugin(SpringDependencyManagementPlugin plugin, ExecutionContext ctx) {
        Map<String, String> was = springDependencyManagementPlugin == null ? emptyMap() :
                springDependencyManagementPlugin.getManagedVersions();
        Map<String, String> is = plugin.getManagedVersions();
        if (was.equals(is)) {
            return withSpringDependencyManagementPlugin(plugin);
        }
        // The model records a version the plugin chose as a strict constraint, which must go when that version does
        Map<String, GradleDependencyConfiguration> copies = new HashMap<>(nameToConfiguration.size());
        for (GradleDependencyConfiguration configuration : nameToConfiguration.values()) {
            copies.put(configuration.getName(), configuration.withoutConstraints(k -> isChoiceOfPlugin(k, was, is)));
        }
        GradleProject result = new GradleProject(
                id,
                group,
                name,
                version,
                path,
                plugins,
                mavenRepositories,
                mavenPluginRepositories,
                updateExtendsFrom(copies, new HashMap<>()),
                buildscript,
                plugin,
                buildFilePath,
                publication,
                versionSources,
                testFrameworks
        );
        ProjectResolution resolution = ProjectResolution.of(result, ctx);
        for (GradleDependencyConfiguration configuration : result.getNameToConfiguration().values()) {
            configuration.markForReResolution(mavenRepositories, ctx);
            configuration.resolveWith(resolution);
        }
        return result;
    }

    /**
     * A version a resolution rule chose is recorded as a constraint with only a strict version. This one is the
     * plugin's when it is the version the plugin managed before, and the plugin now manages another.
     */
    private static boolean isChoiceOfPlugin(GradleDependencyConstraint constraint, Map<String, String> was, Map<String, String> is) {
        String strict = constraint.getStrictVersion();
        if (strict == null || constraint.getRequiredVersion() != null || constraint.getPreferredVersion() != null ||
            !constraint.getRejectedVersions().isEmpty()) {
            return false;
        }
        String ga = constraint.getGroupId() + ":" + constraint.getArtifactId();
        return strict.equals(was.get(ga)) && !strict.equals(is.get(ga));
    }

    /**
     * Upgrade the specified dependency within all configurations.
     */
    public GradleProject upgradeBuildscriptDirectDependencyVersions(Collection<GroupArtifactVersion> gavs, ExecutionContext ctx) {
        return mapBuildscriptConfigurations(
                conf -> conf.upgradeDirectDependencies(gavs, buildscript.getMavenRepositories(), ctx),
                ctx
        );
    }

    /**
     * Apply a transformation to the configurations of the buildscript.
     * Typically, buildscripts have only the "classpath" configuration, but it is technically possible to declare more.
     */
    public GradleProject mapBuildscriptConfigurations(
            Function<GradleDependencyConfiguration, @Nullable GradleDependencyConfiguration> mapping,
            ExecutionContext ctx) {
        return withBuildscript(buildscript.mapConfigurations(mapping, ctx));
    }

    /**
     * If any configurations within this GradleProject marker have reported dependency resolution failure attach
     * the type and message to the specified tree as a Warning marker.
     * This can be used to ensure that model-updating errors are not hidden.
     * This does not always mean that OpenRewrite attempted to resolve a dependency and failed, sometimes this comes
     * directly from Gradle at parse time.
     *
     * @param tree an LST element to be used to report a dependency resolution failure.
     * @return Either the tree with a warning marker or the original tree if there are no errors to report
     */
    public <T extends Tree> T maybeWarn(T tree) {
        for (GradleDependencyConfiguration conf : nameToConfiguration.values()) {
            if (conf.getExceptionType() != null) {
                return Markup.warn(tree, new IllegalStateException(
                        conf.getName() + " reported a non-fatal dependency resolution problem which may cause inaccuracies: " +
                        conf.getExceptionType() + " " + conf.getMessage()));
            }
        }
        return tree;
    }
}
