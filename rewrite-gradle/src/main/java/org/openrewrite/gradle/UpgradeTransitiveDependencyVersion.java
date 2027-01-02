/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.gradle;

import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.SpringBomProperty;
import org.openrewrite.gradle.internal.SpringManagedVersions;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.gradle.trait.ExtraProperty;
import org.openrewrite.groovy.GroovyIsoVisitor;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.format.BlankLinesVisitor;
import org.openrewrite.java.search.FindMethods;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.*;
import org.openrewrite.kotlin.KotlinIsoVisitor;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.Markup;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.DependencyNotation;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.properties.PropertiesVisitor;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.LatestRelease;
import org.openrewrite.semver.Semver;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static org.openrewrite.Preconditions.not;
import static org.openrewrite.gradle.GradleParser.requireParsed;
import static org.openrewrite.gradle.UpgradeDependencyVersion.getGradleProjectKey;

@SuppressWarnings("GroovyAssignabilityCheck")
@Incubating(since = "8.18.0")
@Value
@EqualsAndHashCode(callSuper = false)
@RequiredArgsConstructor
public class UpgradeTransitiveDependencyVersion extends ScanningRecipe<UpgradeTransitiveDependencyVersion.DependencyVersionState> {
    private static final MethodMatcher DEPENDENCIES_DSL_MATCHER = new MethodMatcher("org.gradle.api.Project dependencies(..)", true);
    private static final MethodMatcher CONSTRAINTS_MATCHER = new MethodMatcher("org.gradle.api.artifacts.dsl.DependencyHandler constraints(..)", true);
    private static final String CONSTRAINT_MATCHER = "DependencyHandlerSpec *(..)";

    @EqualsAndHashCode.Exclude
    transient MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Group",
            description = "The first part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "com.fasterxml.jackson*")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The second part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "jackson-module*")
    String artifactId;

    @Option(displayName = "Version",
            description = "An exact version number or node-style semver selector used to select the version number. " +
                          "You can also use `latest.release` for the latest available version and `latest.patch` if " +
                          "the current version is a valid semantic version. For more details, you can look at the documentation " +
                          "page of [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors). " +
                          "Defaults to `latest.release`.",
            example = "29.X",
            required = false)
    @Nullable
    String version;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example," +
                          "Setting 'newVersion' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    @Option(displayName = "Because",
            description = "The reason for upgrading the transitive dependency. For example, we could be responding to a vulnerability.",
            required = false,
            example = "CVE-2021-1234")
    @Nullable
    String because;

    @Option(displayName = "Include configurations",
            description = "A list of configurations to consider during the upgrade. For example, For example using `implementation, runtimeOnly`, we could be responding to a deployable asset vulnerability only (ignoring test scoped vulnerabilities).",
            required = false,
            example = "implementation, runtimeOnly")
    @Nullable
    List<String> onlyForConfigurations;

    /**
     * Parse a constant Gradle snippet as a build script, so that a recipe adding code gets a tree the parser
     * produced rather than one it assembled by hand, which is how printing and formatting stay correct.
     * The result is cached on the execution context, as GradleParser is slow enough that reparsing the same
     * snippet for every source file is noticeable.
     */
    private static Optional<JavaSourceFile> parseAsGradle(String snippet, boolean isKotlinDsl, ExecutionContext ctx) {
        //noinspection unchecked
        Map<String, Optional<JavaSourceFile>> cache = (Map<String, Optional<JavaSourceFile>>) ctx.getMessages()
                .computeIfAbsent(UpgradeTransitiveDependencyVersion.class.getName() + ".snippetCache", k -> new HashMap<String, Optional<JavaSourceFile>>());
        return cache.computeIfAbsent(snippet, s -> GradleParser.builder().build().parseInputs(singleton(
                        new Parser.Input(
                                Paths.get("build.gradle" + (isKotlinDsl ? ".kts" : "")),
                                () -> new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8))
                        )), null, ctx)
                .findFirst()
                .map(maybeCu -> {
                    maybeCu.getMarkers()
                            .findFirst(ParseExceptionResult.class)
                            .ifPresent(per -> {
                                throw new IllegalStateException("Encountered exception " + per.getExceptionType() + " with message " + per.getMessage() + " on snippet:\n" + s);
                            });
                    return (JavaSourceFile) maybeCu;
                }));
    }

    String displayName = "Upgrade transitive Gradle dependencies";

    String description = "Upgrades the version of a transitive dependency in a Gradle build file. " +
               "There are many ways to do this in Gradle, so the mechanism for upgrading a " +
               "transitive dependency must be considered carefully depending on your style " +
               "of dependency management.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (version != null) {
            validated = validated.and(Semver.validate(version, versionPattern));
        }
        return validated;
    }

    public static class DependencyVersionState {
        /**
         * Per project, the version each transitive dependency is upgraded to, by the name of the configuration that
         * constrains it.
         */
        Map<String, Map<GroupArtifact, Map<String, String>>> updatesPerProject = new LinkedHashMap<>();
        Map<String, GroupArtifact> versionPropNameToGA = new HashMap<>();

        /**
         * What the scan found to upgrade. The versions are looked up when the first edit needs them.
         */
        List<Candidate> candidates = new ArrayList<>();

        /**
         * Per project, the properties of BOMs imported through the Spring dependency management plugin that govern
         * a transitive dependency to upgrade, mapped to the artifact each governs. Overriding the property replaces
         * the resolution rule the plugin would otherwise require.
         */
        Map<String, Map<String, GroupArtifact>> bomPropertiesPerProject = new HashMap<>();

        Map<String, Set<String>> gradlePropertiesValues = new HashMap<>();

        /**
         * BOMs imported by any script in the build, since {@code apply from:} scripts and a root {@code subprojects}
         * block import on behalf of a project whose own script says nothing.
         */
        List<GroupArtifactVersion> scriptImportedBoms = new ArrayList<>();

        /**
         * Extra properties any script declares, so an override is not written twice when the existing declaration
         * lives in another script.
         */
        Set<String> declaredExtProperties = new HashSet<>();

        /**
         * Projects using the Spring dependency management plugin, whose updates are matched against the imported
         * BOMs once the whole build has been scanned.
         */
        Map<String, SpringBomProperty.Project> projectsUsingDependencyManagement = new LinkedHashMap<>();

        boolean bomPropertiesResolved;
        private boolean dependenciesToUpdateCalculated = false;
        private final Map<GroupArtifact, String> dependenciesToUpdate = new HashMap<>();

        /**
         * Collects a map of dependencies that require an update, regardless of which project they belong to.
         * <p>
         * Only dependencies that match the configured {@code dependencyMatcher} are included.
         *
         * @return a map of {@link GroupArtifact} to target version string, representing dependencies that need updating
         */
        private Map<GroupArtifact, String> dependenciesToUpdate(DependencyMatcher dependencyMatcher) {
            if (!dependenciesToUpdateCalculated) {
                for (Map<GroupArtifact, Map<String, String>> entry : updatesPerProject.values()) {
                    for (Map.Entry<GroupArtifact, Map<String, String>> update : entry.entrySet()) {
                        if (!dependencyMatcher.matches(update.getKey().getGroupId(), update.getKey().getArtifactId())) {
                            continue;
                        }
                        Map<String, String> configs = update.getValue();
                        for (Map.Entry<String, String> config : configs.entrySet()) {
                            dependenciesToUpdate.put(new GroupArtifact(update.getKey().getGroupId(), update.getKey().getArtifactId()), config.getValue());
                        }
                    }
                }
                dependenciesToUpdateCalculated = true;
            }
            return dependenciesToUpdate;
        }
    }

    @Value
    static class Candidate {
        String projectKey;
        Path path;

        /**
         * From the recipe that scanned, as recipes with different versions can share the state.
         */
        VersionSelector versions;

        GroupArtifactVersion gav;
        List<MavenRepository> repositories;
        String constraintConfiguration;

        /**
         * Every configuration a configuration of the project extends, by name.
         */
        Map<String, Set<String>> extendsFrom;
    }

    @Override
    public DependencyVersionState getInitialValue(ExecutionContext ctx) {
        return new DependencyVersionState();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(DependencyVersionState acc) {
        TreeVisitor<?, ExecutionContext> scanGradle = Preconditions.check(new IsBuildGradle<>(), new JavaVisitor<ExecutionContext>() {
            @SuppressWarnings("NotNullFieldNotInitialized")
            GradleProject gradleProject;

            final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    Optional<GradleProject> maybeGradleProject = tree.getMarkers().findFirst(GradleProject.class);
                    if (!maybeGradleProject.isPresent()) {
                        return (JavaSourceFile) tree;
                    }
                    gradleProject = maybeGradleProject.get();
                    acc.updatesPerProject.putIfAbsent(getGradleProjectKey(gradleProject), new HashMap<>());

                    VersionSelector versions = VersionSelector.of(version, versionPattern, metadataFailures).withExactAsGiven(true);
                    ProjectRepositories repositories = ProjectRepositories.of(gradleProject);
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    Map<String, Set<String>> extendsFrom = null;

                    // Determine the configurations used to declare dependencies.
                    // Include both configurations with user-declared dependencies (preferred for constraint target)
                    // and all declarable configurations (fallback for plugin-provided dependencies).
                    List<GradleDependencyConfiguration> declaredConfigurationsWithDeps = gradleProject.getConfigurations().stream()
                            .filter(c -> c.isCanBeDeclared() && !c.getRequested().isEmpty())
                            .collect(toList());
                    List<GradleDependencyConfiguration> allDeclarableConfigurations = gradleProject.getConfigurations().stream()
                            .filter(GradleDependencyConfiguration::isCanBeDeclared)
                            .collect(toList());

                    configurations:
                    for (GradleDependencyConfiguration configuration : gradleProject.getConfigurations()) {
                        // Skip when there's a direct dependency declared in the build script, as per openrewrite/rewrite#5355.
                        // UpgradeDependencyVersion is responsible for upgrading those.
                        boolean platformUpgraded = false;
                        for (Dependency dependency : configuration.getRequested()) {
                            if (dependencyMatcher.matches(dependency.getGroupId(), dependency.getArtifactId())) {
                                if (!dependency.findAttribute(Category.class).filter(Category::isBom).isPresent()) {
                                    continue configurations;
                                }
                                platformUpgraded = true;
                            }
                        }
                        for (ResolvedDependency resolved : configuration.getResolved()) {
                            // Only process transitive dependencies (depth > 0).
                            // Direct dependencies (depth=0), whether user-declared or plugin-provided, are not handled here.
                            // User-declared direct dependencies are skipped above via getRequested() check.
                            // Plugin-provided direct dependencies should use a different mechanism to upgrade.
                            if (platformUpgraded && !isManagedBySpringPlugin(resolved)) {
                                continue;
                            }
                            if (resolved.isTransitive() && dependencyMatcher.matches(resolved.getGroupId(), resolved.getArtifactId(), resolved.getVersion())) {
                                GradleDependencyConfiguration constraintConfig = constraintConfiguration(configuration, declaredConfigurationsWithDeps, allDeclarableConfigurations);
                                if (constraintConfig != null) {
                                    if (extendsFrom == null) {
                                        extendsFrom = extendsFrom(gradleProject);
                                    }
                                    acc.candidates.add(new Candidate(getGradleProjectKey(gradleProject), ((JavaSourceFile) tree).getSourcePath(), versions,
                                            resolved.getGav().asGroupArtifactVersion(), repositories.forConfiguration(configuration.getName()),
                                            constraintConfig.getName(), extendsFrom));
                                    if (plan != null) {
                                        plan.upgradesTransitive((JavaSourceFile) tree, constraintConfig.getName(),
                                                resolved.getGav().asGroupArtifact(), requested(), planned(versions));
                                    }
                                }
                            }
                        }
                    }

                    if (SpringBomProperty.isPluginApplied(gradleProject)) {
                        acc.projectsUsingDependencyManagement.put(getGradleProjectKey(gradleProject),
                                SpringBomProperty.Project.of(gradleProject));
                    }
                    for (GroupArtifactVersion bom : SpringBomProperty.importedBoms((JavaSourceFile) tree)) {
                        if (!acc.scriptImportedBoms.contains(bom)) {
                            acc.scriptImportedBoms.add(bom);
                        }
                    }
                    acc.declaredExtProperties.addAll(SpringBomProperty.declaredProperties((JavaSourceFile) tree));
                }
                return super.visit(tree, ctx);
            }

            /**
             * The Spring dependency management plugin overrides the versions of a Gradle platform.
             */
            private boolean isManagedBySpringPlugin(ResolvedDependency resolved) {
                SpringDependencyManagementPlugin plugin = gradleProject.getSpringDependencyManagementPlugin();
                return plugin != null && plugin.getManagedVersions().containsKey(resolved.getGroupId() + ":" + resolved.getArtifactId());
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

                // If a dependency uses a version property, map the property name to its group:artifact in versionPropNameToGA
                if (m.getArguments().get(0) instanceof G.MapEntry) {
                    String declaredGroupId = null;
                    String declaredArtifactId = null;
                    String declaredVersion = null;

                    for (Expression e : m.getArguments()) {
                        if (!(e instanceof G.MapEntry)) {
                            continue;
                        }
                        G.MapEntry arg = (G.MapEntry) e;
                        if (!(arg.getKey() instanceof J.Literal) || !(((J.Literal) arg.getKey()).getValue() instanceof String)) {
                            continue;
                        }

                        String keyValue = (String) ((J.Literal) arg.getKey()).getValue();
                        String valueValue = null;
                        if (arg.getValue() instanceof J.Literal) {
                            J.Literal value = (J.Literal) arg.getValue();
                            if (value.getValue() instanceof String) {
                                valueValue = (String) value.getValue();
                            }
                        } else if (arg.getValue() instanceof J.Identifier) {
                            valueValue = ((J.Identifier) arg.getValue()).getSimpleName();
                        } else if (arg.getValue() instanceof G.GString) {
                            List<J> strings = ((G.GString) arg.getValue()).getStrings();
                            if (!strings.isEmpty() && strings.get(0) instanceof G.GString.Value) {
                                G.GString.Value versionGStringValue = (G.GString.Value) strings.get(0);
                                if (versionGStringValue.getTree() instanceof J.Identifier) {
                                    valueValue = ((J.Identifier) versionGStringValue.getTree()).getSimpleName();
                                }
                            }
                        }

                        switch (keyValue) {
                            case "group":
                                declaredGroupId = valueValue;
                                break;
                            case "name":
                                declaredArtifactId = valueValue;
                                break;
                            case "version":
                                if (arg.getValue() instanceof J.Literal) {
                                    return m;
                                }
                                declaredVersion = valueValue;
                                break;
                        }
                    }
                    if (declaredGroupId == null || declaredArtifactId == null || declaredVersion == null) {
                        return m;
                    }
                    acc.versionPropNameToGA.put(declaredVersion, new GroupArtifact(declaredGroupId, declaredArtifactId));
                } else {
                    for (Expression depArg : m.getArguments()) {
                        if (depArg instanceof G.GString) {
                            List<J> strings = ((G.GString) depArg).getStrings();
                            if (strings.size() == 2 && strings.get(0) instanceof J.Literal && (((J.Literal) strings.get(0)).getValue() instanceof String) && strings.get(1) instanceof G.GString.Value) {
                                Dependency dep = DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                                if (dep != null) {
                                    G.GString.Value versionValue = (G.GString.Value) strings.get(1);
                                    acc.versionPropNameToGA.put(versionValue.getTree().toString(), new GroupArtifact(dep.getGroupId(), dep.getArtifactId()));
                                }
                            }
                        } else if (depArg instanceof K.StringTemplate) {
                            List<J> strings = ((K.StringTemplate) depArg).getStrings();
                            if (strings.size() == 2 && strings.get(0) instanceof J.Literal && (((J.Literal) strings.get(0)).getValue() instanceof String) && strings.get(1) instanceof K.StringTemplate.Expression) {
                                Dependency dep = DependencyNotation.parse((String) ((J.Literal) strings.get(0)).getValue());
                                if (dep != null) {
                                    K.StringTemplate.Expression versionValue = (K.StringTemplate.Expression) strings.get(1);
                                    acc.versionPropNameToGA.put(versionValue.getTree().toString(), new GroupArtifact(dep.getGroupId(), dep.getArtifactId()));
                                }
                            }
                        }
                    }
                }
                return m;
            }

            /*
             * It is typical in Gradle for there to be a number of unresolvable configurations that developers put
             * dependencies into in their build files, like implementation. Other configurations like compileClasspath
             * and runtimeClasspath are resolvable and will directly or transitively extend from those unresolvable
             * configurations.
             *
             * It isn't impossible to manage the version of the dependency directly in the child configuration, but you
             * might end up with the same dependency managed multiple times, something like this:
             *
             * constraints {
             *     runtimeClasspath("g:a:v") { }
             *     compileClasspath("g:a:v") { }
             *     testRuntimeClasspath("g:a:v") { }
             *     testCompileClasspath("g:a:v") { }
             * }
             *
             * whereas if we find a common root configuration, the above can be simplified to:
             *
             * constraints {
             *     implementation("g:a:v") { }
             * }
             */
            private @Nullable GradleDependencyConfiguration constraintConfiguration(
                    GradleDependencyConfiguration config,
                    List<GradleDependencyConfiguration> declaredConfigurationsWithDeps,
                    List<GradleDependencyConfiguration> allDeclarableConfigurations) {
                // Check if the resolved configuration e.g. compileClasspath extends from a declared configuration
                // defined in the build e.g. implementation. Constraints should only use the configuration name of the
                // dependency declared in the build.
                // For configurations with user-declared dependencies, prefer direct parents (getExtendsFrom)
                // to preserve the original behavior.
                Optional<GradleDependencyConfiguration> declaredConfig = config.getExtendsFrom().stream()
                        .filter(declaredConfigurationsWithDeps::contains)
                        .findFirst();

                // Only use allExtendsFrom fallback when there are no user-declared dependencies at all.
                // This is needed for plugin-provided dependencies when user hasn't declared any dependencies.
                // If there are user-declared deps but not in this config's parents, the original fallback
                // to config.getName() will be used below.
                if (!declaredConfig.isPresent() && declaredConfigurationsWithDeps.isEmpty()) {
                    declaredConfig = config.allExtendsFrom().stream()
                            .filter(allDeclarableConfigurations::contains)
                            .findFirst();
                }

                // The configuration name for the used constraint should be the name of the declared configuration if it exists,
                // otherwise the name of the current configuration
                String constraintConfigName = declaredConfig.map(GradleDependencyConfiguration::getName)
                        .orElseGet(config::getName);

                if (onlyForConfigurations != null && !onlyForConfigurations.isEmpty()) {
                    if (!onlyForConfigurations.contains(constraintConfigName)) {
                        return null;
                    }
                } else {
                    // Check direct parents only when there are user-declared deps, otherwise check all ancestors
                    // (allExtendsFrom() returns direct parents first, so no separate direct-parent loop needed)
                    Collection<GradleDependencyConfiguration> extendsFromConfigs =
                            declaredConfigurationsWithDeps.isEmpty() ? config.allExtendsFrom() : config.getExtendsFrom();
                    for (GradleDependencyConfiguration extended : extendsFromConfigs) {
                        if (extended.getName().equals(constraintConfigName)) {
                            return extended;
                        }
                    }
                }

                GradleDependencyConfiguration configuration = gradleProject.getConfiguration(constraintConfigName);
                if (configuration != null && configuration.isTransitive()) {
                    return configuration;
                }

                return null;
            }
        });

        return Lockfiles.scanner(new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return scanGradle.isAcceptable(sourceFile, ctx) ||
                        (sourceFile instanceof Properties.File && sourceFile.getSourcePath().endsWith("gradle.properties"));
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof Properties.File) {
                    // A BOM property defined here is updated in place rather than declared in the script
                    for (Properties.Content content : ((Properties.File) tree).getContent()) {
                        if (content instanceof Properties.Entry) {
                            Properties.Entry entry = (Properties.Entry) content;
                            acc.gradlePropertiesValues.computeIfAbsent(entry.getKey(), k -> new HashSet<>()).add(entry.getValue().getText());
                        }
                    }
                    return tree;
                }
                return scanGradle.visit(tree, ctx);
            }
        }, () -> getVisitor(acc));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(DependencyVersionState acc) {
        final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
        return Lockfiles.editor(new TreeVisitor<Tree, ExecutionContext>() {
            private final UpdateGradle updateGradle = new UpdateGradle(acc);
            private final UpdateProperties updateProperties = new UpdateProperties(acc);

            @Override
            public boolean isAcceptable(SourceFile sf, ExecutionContext ctx) {
                return updateProperties.isAcceptable(sf, ctx) || updateGradle.isAcceptable(sf, ctx);
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                Tree t = tree;
                if (t instanceof SourceFile) {
                    selectVersions(acc, ctx);
                    resolveBomProperties(acc, dependencyMatcher, ctx);
                    SourceFile sf = (SourceFile) t;
                    if (updateProperties.isAcceptable(sf, ctx)) {
                        t = updateProperties.visitNonNull(t, ctx);
                    } else if (updateGradle.isAcceptable(sf, ctx)) {
                        t = updateGradle.visitNonNull(t, ctx);
                    }
                    Optional<GradleProject> projectMarker = t.getMarkers().findFirst(GradleProject.class);
                    Map<String, String> oldProperties = new HashMap<>();
                    Map<String, String> newProperties = new HashMap<>();
                    projectMarker.ifPresent(project -> bomPropertiesWrittenElsewhere(project, oldProperties, newProperties));
                    if (projectMarker.isPresent() && (tree != t || !oldProperties.equals(newProperties))) {
                        GradleProject gradleProject = projectMarker.get();
                        gradleProject = updatedModel(gradleProject, stillRequiredUpdates(acc, gradleProject), ctx);
                        gradleProject = SpringManagedVersions.update(gradleProject, tree, oldProperties, t, newProperties, ctx);
                        if (projectMarker.get() != gradleProject) {
                            t = t.withMarkers(t.getMarkers().setByType(gradleProject));
                        }
                    }
                }
                return t;
            }

            /**
             * The properties of the project's BOMs that gradle.properties holds, before and after this recipe changes them.
             */
            private void bomPropertiesWrittenElsewhere(GradleProject project, Map<String, String> before, Map<String, String> after) {
                acc.bomPropertiesPerProject.getOrDefault(getGradleProjectKey(project), emptyMap()).forEach((property, ga) -> {
                    Set<String> values = acc.gradlePropertiesValues.getOrDefault(property, emptySet());
                    if (values.size() == 1) {
                        String value = values.iterator().next();
                        before.put(property, value);
                        after.put(property, acc.dependenciesToUpdate(dependencyMatcher).getOrDefault(ga, value));
                    }
                });
            }

            private GradleProject updatedModel(GradleProject gp, Map<GroupArtifact, Map<String, String>> toUpdate, ExecutionContext ctx) {
                Map<String, Set<GroupArtifactVersion>> configsToUpdate = new HashMap<>();
                SpringBomProperty.Project managed = acc.projectsUsingDependencyManagement.get(getGradleProjectKey(gp));
                for (Map.Entry<GroupArtifact, Map<String, String>> update : toUpdate.entrySet()) {
                    String groupId = update.getKey().getGroupId();
                    String artifactId = update.getKey().getArtifactId();
                    // A shared accumulator may hold another recipe's updates, which this one doesn't write
                    if (!dependencyMatcher.matches(groupId, artifactId)) {
                        continue;
                    }
                    Map<String, String> configs = update.getValue();
                    for (Map.Entry<String, String> configToVersion : configs.entrySet()) {
                        String configName = configToVersion.getKey();
                        String newVersion = configToVersion.getValue();
                        configsToUpdate.computeIfAbsent(configName, it -> new HashSet<>())
                                .add(new GroupArtifactVersion(groupId, artifactId, newVersion));
                    }
                    // The model records each version the dependency management plugin changes as a strict constraint on
                    // every configuration that resolves it, so the upgrade constrains those configurations too.
                    // One rule cannot carry a different version per configuration.
                    Set<String> versions = new HashSet<>(configs.values());
                    if (managed != null && versions.size() == 1) {
                        GroupArtifactVersion gav = new GroupArtifactVersion(groupId, artifactId, versions.iterator().next());
                        for (String resolving : managed.getResolvingConfigurations().getOrDefault(update.getKey(), emptySet())) {
                            configsToUpdate.computeIfAbsent(resolving, it -> new HashSet<>()).add(gav);
                        }
                    }
                }
                if (managed == null) {
                    return gp.addOrUpdateConstraints(configsToUpdate, ctx);
                }
                // With the plugin applied the upgrade is a resolution rule, which the model records as a strict constraint
                return gp.mapConfigurations(conf -> {
                    Set<GroupArtifactVersion> gavs = configsToUpdate.get(conf.getName());
                    if (gavs == null) {
                        return conf;
                    }
                    for (GroupArtifactVersion gav : gavs) {
                        conf = conf.addOrUpdateConstraint(GradleDependencyConstraint.builder()
                                .groupId(gav.getGroupId() == null ? "" : gav.getGroupId())
                                .artifactId(gav.getArtifactId())
                                .strictVersion(gav.getVersion())
                                .build(), gp.getMavenRepositories(), ctx);
                    }
                    return conf;
                }, ctx);
            }
        });
    }

    /**
     * The updates found while scanning that the project's current model does not already satisfy, since an earlier
     * recipe may have upgraded the dependency that brings in the transitive one.
     */
    private static Map<GroupArtifact, Map<String, String>> stillRequiredUpdates(DependencyVersionState acc, GradleProject gradleProject) {
        Map<GroupArtifact, Map<String, String>> required = new LinkedHashMap<>();
        for (Map.Entry<GroupArtifact, Map<String, String>> update :
                acc.updatesPerProject.getOrDefault(getGradleProjectKey(gradleProject), emptyMap()).entrySet()) {
            for (Map.Entry<String, String> configToVersion : update.getValue().entrySet()) {
                if (resolvesOlderVersion(gradleProject, configToVersion.getKey(), update.getKey(), configToVersion.getValue())) {
                    required.computeIfAbsent(update.getKey(), k -> new LinkedHashMap<>())
                            .put(configToVersion.getKey(), configToVersion.getValue());
                }
            }
        }
        return required;
    }

    /**
     * Whether the configuration, or any configuration extending from it, resolves the artifact to a version older than the given one.
     */
    private static boolean resolvesOlderVersion(GradleProject gradleProject, String configurationName, GroupArtifact ga, String version) {
        GradleDependencyConfiguration constrained = gradleProject.getConfiguration(configurationName);
        if (constrained == null) {
            return true;
        }
        List<GradleDependencyConfiguration> affected = new ArrayList<>(gradleProject.configurationsExtendingFrom(constrained, true));
        affected.add(constrained);
        LatestRelease comparator = new LatestRelease(null);
        for (GradleDependencyConfiguration configuration : affected) {
            for (ResolvedDependency resolved : configuration.getResolved()) {
                if (ga.equals(resolved.getGav().asGroupArtifact()) && comparator.compare(null, resolved.getVersion(), version) < 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Map<String, Set<String>> extendsFrom(GradleProject gradleProject) {
        Map<String, Set<String>> extendsFrom = new HashMap<>();
        for (GradleDependencyConfiguration configuration : gradleProject.getConfigurations()) {
            Set<String> names = new HashSet<>();
            for (GradleDependencyConfiguration extended : configuration.allExtendsFrom()) {
                names.add(extended.getName());
            }
            extendsFrom.put(configuration.getName(), names);
        }
        return extendsFrom;
    }

    private void selectVersions(DependencyVersionState acc, ExecutionContext ctx) {
        if (acc.candidates.isEmpty()) {
            return;
        }
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        for (Candidate candidate : acc.candidates) {
            GroupArtifactVersion gav = candidate.getGav();
            String selected;
            try {
                selected = candidate.getVersions().upgrade(gav, downloader, candidate.getRepositories(), ctx);
            } catch (MavenDownloadingException e) {
                // Recorded in the metadata failures table
                continue;
            }
            if (selected == null || selected.equals(gav.getVersion()) || isSuperseded(acc, candidate, selected, ctx)) {
                continue;
            }
            acc.updatesPerProject.computeIfAbsent(candidate.getProjectKey(), k -> new HashMap<>()).merge(
                    gav.asGroupArtifact(),
                    singletonMap(candidate.getConstraintConfiguration(), selected),
                    (existing, update) -> {
                        Map<String, String> all = new LinkedHashMap<>(existing);
                        all.putAll(update);
                        all.keySet().removeIf(name -> isConstrainedByAnother(name, all.keySet(), candidate.getExtendsFrom()));
                        return all;
                    });
        }
        acc.candidates.clear();
    }

    private boolean isSuperseded(DependencyVersionState acc, Candidate candidate, String selected, ExecutionContext ctx) {
        DependencyPlan plan = DependencyPlan.current(ctx);
        if (plan == null) {
            return false;
        }
        GroupArtifactVersion gav = candidate.getGav();
        String configuration = candidate.getConstraintConfiguration();
        SpringBomProperty.Project project = acc.projectsUsingDependencyManagement.get(candidate.getProjectKey());
        SpringBomProperty property = project == null ? null :
                SpringBomProperty.find(project, acc.scriptImportedBoms, gav.asGroupArtifact(), ctx);
        // An override that the build already has would outlast the BOM's upgrade
        if (property != null && !acc.declaredExtProperties.contains(property.getName()) &&
                !acc.gradlePropertiesValues.containsKey(property.getName()) &&
                plan.isTransitiveManagedLater(candidate.getPath(), configuration, gav, selected, property.getBom(),
                        project.getRepositories().getRepositories(), project.getRepositories().getClasspathRepositories(),
                        requested(), ctx)) {
            return true;
        }
        return plan.isTransitiveSuperseded(candidate.getPath(), configuration, gav, candidate.getRepositories(), requested(),
                planned(candidate.getVersions()), ctx);
    }

    private String requested() {
        return version == null ? "latest.release" : version;
    }

    /**
     * The recipe records a failed lookup when it upgrades, so planning doesn't.
     */
    private static DependencyPlan.Select planned(VersionSelector versions) {
        VersionSelector unrecorded = new VersionSelector(versions.getVersionComparator(), versions.getVersionPattern(),
                versions.isReleasesOnly(), versions.isExactAsGiven(), null);
        return (gav, repositories, ctx) -> unrecorded.upgrade(gav, new MavenPomDownloader(ctx), repositories, ctx);
    }

    private static boolean isConstrainedByAnother(String name, Set<String> constrained, Map<String, Set<String>> extendsFrom) {
        Set<String> extended = extendsFrom.get(name);
        if (extended == null) {
            return true; // TODO ?? how does this happen
        }
        for (String config : constrained) {
            if (extended.contains(config)) {
                return true;
            }
            // TODO there has to be a better way!
            if ("runtimeOnly".equals(name)) {
                if ("implementation".equals(config)) {
                    return true;
                }
            } else if ("testRuntimeOnly".equals(name)) {
                if ("testImplementation".equals(config) || "implementation".equals(config)) {
                    return true;
                }
            }
        }
        return false;
    }

    // Which BOMs the build imports isn't known until every script has been scanned.
    private void resolveBomProperties(DependencyVersionState acc, DependencyMatcher dependencyMatcher, ExecutionContext ctx) {
        if (acc.bomPropertiesResolved) {
            return;
        }
        acc.bomPropertiesResolved = true;
        for (Map.Entry<String, SpringBomProperty.Project> project : acc.projectsUsingDependencyManagement.entrySet()) {
            SpringBomProperty.Project bomProject = project.getValue();
            for (Map.Entry<GroupArtifact, Map<String, String>> update :
                    acc.updatesPerProject.getOrDefault(project.getKey(), emptyMap()).entrySet()) {
                GroupArtifact ga = update.getKey();
                if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId())) {
                    continue;
                }
                // One property cannot carry a different version per configuration
                Set<String> versions = new HashSet<>(update.getValue().values());
                if (versions.size() != 1) {
                    continue;
                }
                SpringBomProperty property = SpringBomProperty.find(bomProject, acc.scriptImportedBoms, ga, ctx);
                if (property != null && SpringBomProperty.isPublished(versions.iterator().next(),
                        property.governedOnClasspath(bomProject, ga).keySet(),
                        bomProject.getRepositories().getRepositories(), ctx)) {
                    acc.bomPropertiesPerProject.computeIfAbsent(project.getKey(), k -> new HashMap<>()).put(property.getName(), ga);
                    acc.versionPropNameToGA.put(property.getName(), ga);
                }
            }
        }
    }

    @RequiredArgsConstructor
    private class UpdateGradle extends JavaVisitor<ExecutionContext> {
        final DependencyVersionState acc;
        final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);

        @Override
        public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
            if (tree instanceof JavaSourceFile) {
                JavaSourceFile cu = (JavaSourceFile) tree;
                GradleProject gradleProject = cu.getMarkers().findFirst(GradleProject.class).orElse(null);
                Map<GroupArtifact, Map<String, String>> projectRequiredUpdates = gradleProject != null ? stillRequiredUpdates(acc, gradleProject) : emptyMap();
                Map<String, GroupArtifact> bomProperties = gradleProject != null ? acc.bomPropertiesPerProject.getOrDefault(getGradleProjectKey(gradleProject), emptyMap()) : emptyMap();
                if (projectRequiredUpdates.keySet().stream().anyMatch(ga -> dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) && !bomProperties.containsValue(ga))) {
                    // Spring dependency management plugin stomps on constraints. Use an alternative mechanism it does not override
                    if (SpringBomProperty.isPluginApplied(gradleProject)) {
                        Map<GroupArtifact, String> versions = new LinkedHashMap<>();
                        projectRequiredUpdates.forEach((ga, configs) -> {
                            if (dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) && !bomProperties.containsValue(ga)) {
                                // One rule cannot carry a different version per configuration
                                versions.put(ga, Collections.max(configs.values(), (v1, v2) -> new LatestRelease(null).compare(null, v1, v2)));
                            }
                        });
                        cu = DependencyConstraintToRule.useRules(cu, versions, because, ctx);
                    } else {
                        cu = (JavaSourceFile) Preconditions.check(
                                not(new JavaIsoVisitor<ExecutionContext>() {
                                    @Override
                                    public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                                        if (tree instanceof G.CompilationUnit) {
                                            return new UsesMethod<>(CONSTRAINTS_MATCHER).visit(tree, ctx);
                                        }
                                        // Kotlin is not type attributed, so do things more manually
                                        return super.visit(tree, ctx);
                                    }

                                    @Override
                                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                                        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                                        if ("constraints".equals(m.getSimpleName()) && withinBlock(getCursor(), "dependencies")) {
                                            return SearchResult.found(m);
                                        }
                                        return m;
                                    }
                                }),
                                new AddConstraintsBlock(cu instanceof K.CompilationUnit)
                        ).visitNonNull(cu, ctx);

                        for (Map.Entry<GroupArtifact, Map<String, String>> update : projectRequiredUpdates.entrySet()) {
                            if (!dependencyMatcher.matches(update.getKey().getGroupId(), update.getKey().getArtifactId()) || bomProperties.containsValue(update.getKey())) {
                                continue;
                            }
                            Map<String, String> configs = update.getValue();
                            for (Map.Entry<String, String> config : configs.entrySet()) {
                                cu = (JavaSourceFile) new AddConstraint(cu instanceof K.CompilationUnit, config.getKey(), new GroupArtifactVersion(update.getKey().getGroupId(),
                                        update.getKey().getArtifactId(), config.getValue()), gradleProject, because).visitNonNull(cu, ctx);
                            }
                        }
                    }
                }
                cu = overrideBomProperties(cu, bomProperties, ctx);
                if (cu != tree) {
                    return cu;
                }
            }
            return super.visit(tree, ctx);
        }

        // Skips properties gradle.properties defines, which UpdateProperties handles instead. The script itself is read
        // too, since the scan misses a declaration an earlier recipe made this cycle. A declaration is only ever raised.
        private JavaSourceFile overrideBomProperties(JavaSourceFile cu, Map<String, GroupArtifact> bomProperties, ExecutionContext ctx) {
            Set<String> declaredInScript = bomProperties.isEmpty() ? emptySet() : SpringBomProperty.declaredProperties(cu);
            for (Map.Entry<String, GroupArtifact> bomProperty : bomProperties.entrySet()) {
                String name = bomProperty.getKey();
                String version = acc.dependenciesToUpdate(dependencyMatcher).get(bomProperty.getValue());
                if (version == null || acc.gradlePropertiesValues.containsKey(name)) {
                    continue;
                }
                if (acc.declaredExtProperties.contains(name) || declaredInScript.contains(name)) {
                    cu = (JavaSourceFile) new ExtraProperty.Matcher().propertyName(name).matchVariableDeclarations(false)
                            .<ExecutionContext>asVisitor((property, c) -> new LatestRelease(null).compare(null, property.getValue(), version) < 0 ?
                                    property.withValue(version).getTree() : property.getTree())
                            .visitNonNull(cu, ctx);
                } else {
                    cu = SpringBomProperty.addDeclaration(new Cursor(getCursor(), cu), name, version);
                }
            }
            return cu;
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
            // rare case that gradle versions are set via settings.gradle ext block (only possible for Groovy DSL)
            if ("ext".equals(method.getSimpleName()) && getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath().endsWith("settings.gradle")) {
                m = (J.MethodInvocation) new JavaIsoVisitor<ExecutionContext>() {
                    @Override
                    public J.Assignment visitAssignment(J.Assignment assignment, ExecutionContext executionContext) {
                        J.Assignment a = super.visitAssignment(assignment, executionContext);
                        if (!(a.getVariable() instanceof J.Identifier)) {
                            return a;
                        }
                        GroupArtifact ga = acc.versionPropNameToGA.get("gradle." + a.getVariable());
                        if (acc.dependenciesToUpdate(dependencyMatcher).containsKey(ga)) {
                            if (!(a.getAssignment() instanceof J.Literal)) {
                                return a;
                            }
                            J.Literal l = (J.Literal) a.getAssignment();
                            String newVersion = acc.dependenciesToUpdate(dependencyMatcher).get(ga);
                            String quote = l.getValueSource() == null ? "\"" : l.getValueSource().substring(0, 1);
                            a = a.withAssignment(l.withValue(newVersion).withValueSource(quote + newVersion + quote));
                        }
                        return a;
                    }
                }.visitNonNull(m, ctx, getCursor().getParentTreeCursor());
            }
            return m;
        }
    }

    @RequiredArgsConstructor
    private class UpdateProperties extends PropertiesVisitor<ExecutionContext> {
        final DependencyVersionState acc;
        final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);

        @Override
        public Properties visitFile(Properties.File file, ExecutionContext ctx) {
            return file.getSourcePath().endsWith("gradle.properties") ? super.visitFile(file, ctx) : file;
        }

        @Override
        public Properties visitEntry(Properties.Entry entry, ExecutionContext ctx) {
            GroupArtifact ga = acc.versionPropNameToGA.get(entry.getKey());
            if (acc.dependenciesToUpdate(dependencyMatcher).containsKey(ga)) {
                return entry.withValue(entry.getValue().withText(acc.dependenciesToUpdate(dependencyMatcher).get(ga)));
            }
            return entry;
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class AddConstraintsBlock extends JavaIsoVisitor<ExecutionContext> {
        boolean isKotlinDsl;

        @Override
        public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
            if (tree instanceof JavaSourceFile) {
                JavaSourceFile cu = (JavaSourceFile) tree;
                if (cu instanceof G.CompilationUnit && !isKotlinDsl) {
                    G.CompilationUnit g = (G.CompilationUnit) cu;
                    if (!hasDependenciesBlock(g.getStatements())) {
                        J.MethodInvocation dependencies = parseAsGradle(
                                //language=groovy
                                "dependencies {\n" +
                                "}\n", false, ctx)
                                .map(requireParsed(G.CompilationUnit.class))
                                .map(parsed -> (J.MethodInvocation) parsed.getStatements().get(0))
                                .orElseThrow(() -> new IllegalStateException("Unable to parse dependencies block"))
                                .withPrefix(Space.format("\n\n"));
                        cu = g.withStatements(ListUtils.concat(g.getStatements(), dependencies));
                    }
                } else if (cu instanceof K.CompilationUnit && isKotlinDsl) {
                    K.CompilationUnit k = (K.CompilationUnit) cu;
                    List<Statement> statements = k.getStatements().stream()
                            .filter(J.Block.class::isInstance)
                            .map(J.Block.class::cast)
                            .flatMap(block -> block.getStatements().stream())
                            .collect(toList());
                    if (!hasDependenciesBlock(statements)) {
                        J.MethodInvocation dependencies = parseAsGradle(
                                //language=kotlin
                                "dependencies {\n" +
                                "}\n", true, ctx)
                                .map(requireParsed(K.CompilationUnit.class))
                                .map(parsed -> (J.Block) parsed.getStatements().get(0))
                                .map(block -> (J.MethodInvocation) block.getStatements().get(0))
                                .map(m -> m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                                    if (!(arg instanceof J.Lambda)) {
                                        return arg;
                                    }
                                    J.Lambda lambda = (J.Lambda) arg;
                                    if (!(lambda.getBody() instanceof J.Block)) {
                                        return arg;
                                    }
                                    J.Block body = (J.Block) lambda.getBody();
                                    return lambda.withBody(body);
                                })))
                                .orElseThrow(() -> new IllegalStateException("Unable to parse dependencies block"))
                                .withPrefix(Space.format("\n\n"));
                        if (!k.getStatements().isEmpty() && k.getStatements().get(0) instanceof J.Block) {
                            J.Block block = (J.Block) k.getStatements().get(0);
                            cu = k.withStatements(singletonList(block.withStatements(
                                    ListUtils.concat(block.getStatements(), dependencies))));
                        }
                    }
                }
                // Continue with the visit to add constraints inside the dependencies block
                return super.visit(cu, ctx);
            }
            return super.visit(tree, ctx);
        }

        private boolean hasDependenciesBlock(List<Statement> statements) {
            for (Statement statement : statements) {
                if (statement instanceof J.MethodInvocation && DEPENDENCIES_DSL_MATCHER.matches((J.MethodInvocation) statement, true)) {
                    return true;
                } else if (statement instanceof J.MethodInvocation && "dependencies".equals(((J.MethodInvocation) statement).getSimpleName())) {
                    return true;
                } else if (statement instanceof J.Return &&
                        ((J.Return) statement).getExpression() instanceof J.MethodInvocation &&
                        DEPENDENCIES_DSL_MATCHER.matches((J.MethodInvocation) ((J.Return) statement).getExpression(), true)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

            if (!isKotlinDsl && DEPENDENCIES_DSL_MATCHER.matches(method)) {
                G.CompilationUnit withConstraints = (G.CompilationUnit) parseAsGradle(
                        //language=groovy
                        "plugins { id 'java' }\n" +
                        "dependencies {\n" +
                        "    constraints {\n" +
                        "    }\n" +
                        "}\n", false, ctx)
                        .orElseThrow(() -> new IllegalStateException("Unable to parse constraints block"));

                Statement constraints = FindMethods.find(withConstraints, "org.gradle.api.artifacts.dsl.DependencyHandler constraints(..)", true)
                        .stream()
                        .filter(J.MethodInvocation.class::isInstance)
                        .map(J.MethodInvocation.class::cast)
                        .filter(m2 -> "constraints".equals(m2.getSimpleName()))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("Unable to find constraints block"))
                        .withMarkers(Markers.EMPTY);

                return autoFormat(m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                    if (!(arg instanceof J.Lambda)) {
                        return arg;
                    }
                    J.Lambda dependencies = (J.Lambda) arg;
                    if (!(dependencies.getBody() instanceof J.Block)) {
                        return m;
                    }
                    J.Block body = (J.Block) dependencies.getBody();

                    List<Statement> statements = ListUtils.mapFirst(body.getStatements(), stat -> stat.withPrefix(stat.getPrefix().withWhitespace(
                            BlankLinesVisitor.minimumLines(stat.getPrefix().getWhitespace(), 1))));
                    return dependencies.withBody(body.withStatements(
                            ListUtils.concat(constraints, statements)));
                })), constraints, ctx, getCursor().getParentOrThrow());
            } else if (isKotlinDsl && "dependencies".equals(m.getSimpleName()) && getCursor().getParentTreeCursor().firstEnclosing(J.MethodInvocation.class) == null) {
                K.CompilationUnit withConstraints = (K.CompilationUnit) parseAsGradle(
                        //language=kotlin
                        "plugins { id(\"java\") }\n" +
                        "dependencies {\n" +
                        "    constraints {}\n" +
                        "}\n", true, ctx)
                        .orElseThrow(() -> new IllegalStateException("Unable to parse constraints block"));

                J.MethodInvocation constraints = withConstraints.getStatements()
                        .stream()
                        .map(J.Block.class::cast)
                        .flatMap(block -> block.getStatements().stream())
                        .filter(J.MethodInvocation.class::isInstance)
                        .map(J.MethodInvocation.class::cast)
                        .filter(m2 -> "dependencies".equals(m2.getSimpleName()))
                        .flatMap(dependencies -> ((J.Block) ((J.Lambda) dependencies.getArguments().get(0)).getBody()).getStatements().stream())
                        .filter(J.MethodInvocation.class::isInstance)
                        .map(J.MethodInvocation.class::cast)
                        .filter(m2 -> "constraints".equals(m2.getSimpleName()))
                        .findFirst()
                        .map(m2 -> m2.withArguments(ListUtils.mapFirst(m2.getArguments(), arg -> {
                            J.Lambda lambda = (J.Lambda) arg;
                            return lambda.withBody(((J.Block) lambda.getBody()).withEnd(Space.format("\n")));
                        })))
                        .orElseThrow(() -> new IllegalStateException("Unable to find constraints block"))
                        .withMarkers(Markers.EMPTY);

                return m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                    if (!(arg instanceof J.Lambda)) {
                        return arg;
                    }
                    J.Lambda dependencies = (J.Lambda) arg;
                    if (!(dependencies.getBody() instanceof J.Block)) {
                        return m;
                    }
                    J.Block body = (J.Block) dependencies.getBody();

                    List<Statement> statements = ListUtils.mapFirst(body.getStatements(), stat -> stat.withPrefix(stat.getPrefix().withWhitespace(
                            BlankLinesVisitor.minimumLines(stat.getPrefix().getWhitespace(), 1))));
                    return dependencies.withBody(body.withStatements(
                            ListUtils.concat(autoFormat(constraints, ctx, getCursor().getParentOrThrow()), statements)));
                }));
            }

            return m;
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class AddConstraint extends JavaIsoVisitor<ExecutionContext> {
        boolean isKotlinDsl;
        String config;
        GroupArtifactVersion gav;
        GradleProject gradleProject;

        @Nullable
        String because;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (!CONSTRAINTS_MATCHER.matches(m) && !(isKotlinDsl && "constraints".equals(m.getSimpleName()) && withinBlock(getCursor(), "dependencies"))) {
                return m;
            }
            String ga = gav.getGroupId() + ":" + gav.getArtifactId();
            String existingConstraintVersion = null;
            J.MethodInvocation existingConstraint = null;
            List<J.MethodInvocation> constraintsToRemove = new ArrayList<>();
            MethodMatcher constraintMatcher = new MethodMatcher(CONSTRAINT_MATCHER, true);

            // Find the configuration being added
            GradleDependencyConfiguration targetConfig = gradleProject.getConfiguration(config);

            // Check all constraints
            if (!(m.getArguments().get(0) instanceof J.Lambda) || !(((J.Lambda) m.getArguments().get(0)).getBody() instanceof J.Block)) {
                return m;
            }
            for (Statement statement : ((J.Block) ((J.Lambda) m.getArguments().get(0)).getBody()).getStatements()) {
                if (statement instanceof J.MethodInvocation || (statement instanceof J.Return && ((J.Return) statement).getExpression() instanceof J.MethodInvocation)) {
                    J.MethodInvocation m2 = (J.MethodInvocation) (statement instanceof J.Return ? ((J.Return) statement).getExpression() : statement);
                    if ((!isKotlinDsl && constraintMatcher.matches(m2)) || (isKotlinDsl && "constraints".equals(m.getSimpleName()))) {
                        if (matchesConstraint(m2, ga)) {
                            if (m2.getSimpleName().equals(config)) {
                                existingConstraint = m2;
                                if (m2.getArguments().get(0) instanceof J.Literal) {
                                    Dependency notation = DependencyNotation.parse((String) requireNonNull(((J.Literal) m2.getArguments().get(0)).getValue()));
                                    if (notation == null) {
                                        continue;
                                    }
                                    existingConstraintVersion = notation.getVersion();
                                }
                            } else if (targetConfig != null) {
                                // Check if this constraint is on a configuration that extends from our target
                                GradleDependencyConfiguration constraintConfig = gradleProject.getConfiguration(m2.getSimpleName());
                                if (constraintConfig != null && constraintConfig.allExtendsFrom().contains(targetConfig)) {
                                    constraintsToRemove.add(m2);
                                }
                            }
                        }
                    }
                }
            }

            if (Objects.equals(gav.getVersion(), existingConstraintVersion)) {
                return m;
            }

            // Remove constraints from child configurations
            if (!constraintsToRemove.isEmpty()) {
                m = m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                    if (!(arg instanceof J.Lambda)) {
                        return arg;
                    }
                    J.Lambda lambda = (J.Lambda) arg;
                    if (!(lambda.getBody() instanceof J.Block)) {
                        return arg;
                    }
                    J.Block body = (J.Block) lambda.getBody();
                    List<Statement> statements = new ArrayList<>(body.getStatements());
                    statements.removeIf(statement -> {
                        if (statement instanceof J.MethodInvocation) {
                            return constraintsToRemove.contains(statement);
                        } else if (statement instanceof J.Return && ((J.Return) statement).getExpression() instanceof J.MethodInvocation) {
                            return constraintsToRemove.contains(((J.Return) statement).getExpression());
                        }
                        return false;
                    });
                    return lambda.withBody(body.withStatements(statements));
                }));
            }

            if (existingConstraint == null) {
                m = (J.MethodInvocation) new CreateConstraintVisitor(config, gav, because, isKotlinDsl)
                        .visitNonNull(m, ctx, requireNonNull(getCursor().getParent()));
            } else {
                m = (J.MethodInvocation) new UpdateConstraintVersionVisitor(gav, existingConstraint, because, isKotlinDsl)
                        .visitNonNull(m, ctx, requireNonNull(getCursor().getParent()));
            }
            return m;
        }

        private boolean matchesConstraint(J.MethodInvocation m, String ga) {
            Expression arg = m.getArguments().get(0);

            if (arg instanceof G.MapEntry) {
                String declaredGroupId = null;
                String declaredArtifactId = null;

                for (Expression e : m.getArguments()) {
                    if (!(e instanceof G.MapEntry)) {
                        continue;
                    }
                    G.MapEntry entry = (G.MapEntry) e;
                    if (!(entry.getKey() instanceof J.Literal) || !(((J.Literal) entry.getKey()).getValue() instanceof String)) {
                        continue;
                    }
                    String keyValue = (String) ((J.Literal) entry.getKey()).getValue();
                    if (entry.getValue() instanceof J.Literal) {
                        J.Literal value = (J.Literal) entry.getValue();
                        if (value.getValue() instanceof String) {
                            if ("group".equals(keyValue)) {
                                declaredGroupId = (String) value.getValue();
                            } else if ("name".equals(keyValue)) {
                                declaredArtifactId = (String) value.getValue();
                            }
                        }
                    }
                }
                return (declaredGroupId + ":" + declaredArtifactId).equals(ga);
            } else if (arg instanceof G.GString || arg instanceof K.StringTemplate) {
                List<J> strings = arg instanceof G.GString ? ((G.GString) arg).getStrings() : ((K.StringTemplate) arg).getStrings();
                for (J j : strings) {
                    if (j instanceof J.Literal && ((J.Literal) j).getValue() != null && isNotationOf(((J.Literal) j).getValue().toString(), ga)) {
                        return true;
                    }
                }
                return false;
            }  else if (arg instanceof J.Literal && ((J.Literal) arg).getValue() != null) {
                return isNotationOf(((J.Literal) arg).getValue().toString(), ga);
            }
            return false;
        }

        /**
         * Whether a notation names these coordinates, as {@code org.ow2.asm:asm-tree:9.6} doesn't name {@code org.ow2.asm:asm}.
         */
        private boolean isNotationOf(String notation, String ga) {
            return notation.equals(ga) || notation.startsWith(ga + ":");
        }
    }

    //language=groovy
    private static final String INDIVIDUAL_CONSTRAINT_SNIPPET_GROOVY =
            "plugins {\n" +
            "    id 'java'\n" +
            "}\n" +
            "dependencies {\n" +
            "    constraints {\n" +
            "        implementation('foobar')\n" +
            "    }\n" +
            "}";
    //language=kotlin
    private static final String INDIVIDUAL_CONSTRAINT_SNIPPET_KOTLIN =
            "plugins {\n" +
            "    id(\"java\")\n" +
            "}\n" +
            "dependencies {\n" +
            "    constraints {\n" +
            "        implementation(\"foobar\")\n" +
            "    }\n" +
            "}";
    //language=groovy
    private static final String INDIVIDUAL_CONSTRAINT_BECAUSE_SNIPPET_GROOVY =
            "plugins {\n" +
            "    id 'java'\n" +
            "}\n" +
            "dependencies {\n" +
            "    constraints {\n" +
            "        implementation('foobar') {\n" +
            "            because 'because'\n" +
            "        }\n" +
            "    }\n" +
            "}";
    //language=kotlin
    private static final String INDIVIDUAL_CONSTRAINT_BECAUSE_SNIPPET_KOTLIN =
            "plugins {\n" +
            "    id(\"java\")\n" +
            "}\n" +
            "dependencies {\n" +
            "    constraints {\n" +
            "        implementation(\"foobar\") {\n" +
            "            because(\"because\")\n" +
            "        }\n" +
            "    }\n" +
            "}";

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class CreateConstraintVisitor extends JavaIsoVisitor<ExecutionContext> {

        String config;
        GroupArtifactVersion gav;

        @Nullable
        String because;

        boolean isKotlinDsl;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            if ("version".equals(method.getSimpleName())) {
                return method;
            }
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

            J.MethodInvocation constraint;
            if (!isKotlinDsl) {
                constraint = parseAsGradle(because == null ? INDIVIDUAL_CONSTRAINT_SNIPPET_GROOVY : INDIVIDUAL_CONSTRAINT_BECAUSE_SNIPPET_GROOVY, false, ctx)
                        .map(requireParsed(G.CompilationUnit.class))
                        .map(it -> (J.MethodInvocation) it.getStatements().get(1))
                        .map(dependenciesMethod -> (J.Lambda) dependenciesMethod.getArguments().get(0))
                        .map(dependenciesClosure -> (J.Block) dependenciesClosure.getBody())
                        .map(dependenciesBody -> (J.Return) dependenciesBody.getStatements().get(0))
                        .map(returnConstraints -> (J.MethodInvocation) returnConstraints.getExpression())
                        .map(constraintsInvocation -> (J.Lambda) constraintsInvocation.getArguments().get(0))
                        .map(constraintsLambda -> (J.Block) constraintsLambda.getBody())
                        .map(constraintsBlock -> (J.Return) constraintsBlock.getStatements().get(0))
                        .map(returnConfiguration -> (J.MethodInvocation) returnConfiguration.getExpression())
                        .map(it -> it.withName(it.getName().withSimpleName(config))
                                .withArguments(ListUtils.map(it.getArguments(), arg -> {
                                    if (arg instanceof J.Literal) {
                                        return ((J.Literal) requireNonNull(arg))
                                                .withValue(gav.toString())
                                                .withValueSource("'" + gav + "'");
                                    } else if (arg instanceof J.Lambda && because != null) {
                                        return (Expression) new GroovyIsoVisitor<Integer>() {
                                            @Override
                                            public J.Literal visitLiteral(J.Literal literal, Integer integer) {
                                                return literal.withValue(because)
                                                        .withValueSource("'" + because + "'");
                                            }
                                        }.visitNonNull(arg, 0);
                                    }
                                    return arg;
                                })))
                        // Assign a unique ID so multiple constraints can be added
                        .map(it -> it.withId(Tree.randomId()))
                        .orElseThrow(() -> new IllegalStateException("Unable to find constraint"));
            } else {
                constraint = parseAsGradle(because == null ? INDIVIDUAL_CONSTRAINT_SNIPPET_KOTLIN : INDIVIDUAL_CONSTRAINT_BECAUSE_SNIPPET_KOTLIN, true, ctx)
                        .map(requireParsed(K.CompilationUnit.class))
                        .map(it -> (J.Block) it.getStatements().get(0))
                        .map(it -> (J.MethodInvocation) it.getStatements().get(1))
                        .map(dependenciesMethod -> (J.Lambda) dependenciesMethod.getArguments().get(0))
                        .map(dependenciesClosure -> (J.Block) dependenciesClosure.getBody())
                        .map(dependenciesBody -> (J.MethodInvocation) dependenciesBody.getStatements().get(0))
                        .map(constraintsInvocation -> (J.Lambda) constraintsInvocation.getArguments().get(0))
                        .map(constraintsLambda -> (J.Block) constraintsLambda.getBody())
                        .map(constraintsBlock -> (J.MethodInvocation) constraintsBlock.getStatements().get(0))
                        .map(it -> it.withName(it.getName().withSimpleName(config))
                                .withArguments(ListUtils.map(it.getArguments(), arg -> {
                                    if (arg instanceof J.Literal) {
                                        return ChangeStringLiteral.withStringValue((J.Literal) requireNonNull(arg), gav.toString());
                                    } else if (arg instanceof J.Lambda && because != null) {
                                        return (Expression) new KotlinIsoVisitor<Integer>() {
                                            @Override
                                            public J.Literal visitLiteral(J.Literal literal, Integer integer) {
                                                return ChangeStringLiteral.withStringValue(literal, because);
                                            }
                                        }.visitNonNull(arg, 0);
                                    }
                                    return arg;
                                })))
                        // Assign a unique ID so multiple constraints can be added
                        .map(it -> it.withId(Tree.randomId()))
                        .orElseThrow(() -> new IllegalStateException("Unable to find constraint"));
            }

            return autoFormat(m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                if (!(arg instanceof J.Lambda)) {
                    return arg;
                }
                J.Lambda dependencies = (J.Lambda) arg;
                if (!(dependencies.getBody() instanceof J.Block)) {
                    return arg;
                }
                J.Block body = (J.Block) dependencies.getBody();

                return dependencies.withBody(body.withStatements(
                        ListUtils.concat(constraint, body.getStatements())));
            })), ctx, getCursor().getParentOrThrow());
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class UpdateConstraintVersionVisitor extends JavaIsoVisitor<ExecutionContext> {
        GroupArtifactVersion gav;
        J.MethodInvocation existingConstraint;

        @Nullable
        String because;

        boolean isKotlinDsl;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            if ("version".equals(method.getSimpleName())) {
                return method;
            }
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (existingConstraint.isScope(m)) {
                AtomicBoolean updatedBecause = new AtomicBoolean(false);
                m = m.withArguments(ListUtils.map(m.getArguments(), arg -> {
                    if (arg instanceof J.Literal) {
                        String valueSource = ((J.Literal) arg).getValueSource();
                        char quote;
                        if (valueSource == null) {
                            quote = '\'';
                        } else {
                            quote = valueSource.charAt(0);
                        }
                        return ((J.Literal) arg).withValue(gav.toString())
                                .withValueSource(quote + gav.toString() + quote);
                    } else if (arg instanceof J.Lambda) {
                        arg = (Expression) new UpdateVersionVisitor(gav.getVersion()).visitNonNull(arg, ctx);
                    }
                    if (because != null) {
                        Expression arg2 = (Expression) new UpdateBecauseTextVisitor(because)
                                .visitNonNull(arg, ctx, getCursor());
                        if (arg2 != arg) {
                            updatedBecause.set(true);
                        }
                        return arg2;
                    }
                    return arg;
                }));
                if (because != null && !updatedBecause.get()) {
                    m = (J.MethodInvocation) new CreateBecauseVisitor(because, isKotlinDsl).visitNonNull(m, ctx, requireNonNull(getCursor().getParent()));
                }
            }
            return m;
        }
    }

    /**
     * Updates version constraint methods (strictly, require, prefer) with a new version
     * instead of removing the version block entirely.
     */
    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class UpdateVersionVisitor extends JavaIsoVisitor<ExecutionContext> {
        String newVersion;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            String methodName = m.getSimpleName();
            // Update version constraint methods: strictly, require, prefer
            if ("strictly".equals(methodName) || "require".equals(methodName) || "prefer".equals(methodName)) {
                return m.withArguments(ListUtils.map(m.getArguments(), arg -> {
                    if (arg instanceof J.Literal) {
                        J.Literal literal = (J.Literal) arg;
                        String valueSource = literal.getValueSource();
                        char quote = valueSource != null ? valueSource.charAt(0) : '\'';
                        return literal.withValue(newVersion)
                                .withValueSource(quote + newVersion + quote);
                    }
                    return arg;
                }));
            }
            return m;
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class UpdateBecauseTextVisitor extends JavaIsoVisitor<ExecutionContext> {
        String because;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
            if (!"because".equals(m.getSimpleName())) {
                return m;
            }
            return m.withArguments(ListUtils.map(m.getArguments(), arg -> {
                if (arg instanceof J.Literal) {
                    char quote;
                    if (((J.Literal) arg).getValueSource() == null) {
                        quote = '"';
                    } else {
                        quote = ((J.Literal) arg).getValueSource().charAt(0);
                    }
                    return ((J.Literal) arg).withValue(because)
                            .withValueSource(quote + because + quote);
                }
                return arg;
            }));
        }
    }

    @Value
    @EqualsAndHashCode(callSuper = false)
    private static class CreateBecauseVisitor extends JavaIsoVisitor<ExecutionContext> {
        String because;
        boolean isKotlinDsl;

        @Override
        public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.Lambda becauseArg;
            if (!isKotlinDsl) {
                becauseArg = parseAsGradle(INDIVIDUAL_CONSTRAINT_BECAUSE_SNIPPET_GROOVY, false, ctx)
                        .map(requireParsed(G.CompilationUnit.class))
                        .map(cu -> (J.MethodInvocation) cu.getStatements().get(1))
                        .map(dependencies -> (J.Lambda) dependencies.getArguments().get(0))
                        .map(dependenciesClosure -> ((J.Block) dependenciesClosure.getBody()).getStatements().get(0))
                        .map(constraints -> withoutImplicitReturn(constraints).getArguments().get(0))
                        .map(J.Lambda.class::cast)
                        .map(constraintsClosure -> ((J.Block) constraintsClosure.getBody()).getStatements().get(0))
                        .map(implementation -> withoutImplicitReturn(implementation).getArguments().get(1))
                        .map(J.Lambda.class::cast)
                        .map(it -> (J.Lambda) new GroovyIsoVisitor<Integer>() {
                            @Override
                            public J.Literal visitLiteral(J.Literal literal, Integer integer) {
                                return literal.withValue(because)
                                        .withValueSource("'" + because + "'");
                            }
                        }.visitNonNull(it, 0))
                        .orElseThrow(() -> new IllegalStateException("Unable to parse because text"));
            } else {
                becauseArg = parseAsGradle(INDIVIDUAL_CONSTRAINT_BECAUSE_SNIPPET_KOTLIN, true, ctx)
                        .map(requireParsed(K.CompilationUnit.class))
                        .map(cu -> (J.Block) cu.getStatements().get(0))
                        .map(block -> (J.MethodInvocation) block.getStatements().get(1))
                        .map(dependencies -> (J.Lambda) dependencies.getArguments().get(0))
                        .map(dependenciesClosure -> ((J.Block) dependenciesClosure.getBody()).getStatements().get(0))
                        .map(constraints -> withoutImplicitReturn(constraints).getArguments().get(0))
                        .map(J.Lambda.class::cast)
                        .map(constraintsClosure -> ((J.Block) constraintsClosure.getBody()).getStatements().get(0))
                        .map(implementation -> withoutImplicitReturn(implementation).getArguments().get(1))
                        .map(J.Lambda.class::cast)
                        .map(it -> (J.Lambda) new KotlinIsoVisitor<Integer>() {
                            @Override
                            public J.Literal visitLiteral(J.Literal literal, Integer integer) {
                                return literal.withValue(because)
                                        .withValueSource("\"" + because + "\"");
                            }
                        }.visitNonNull(it, 0))
                        .orElseThrow(() -> new IllegalStateException("Unable to parse because text"));
            }
            return autoFormat(method.withArguments(addBecause(method.getArguments(), becauseArg)), ctx, getCursor().getParentOrThrow());
        }

        private static List<Expression> addBecause(List<Expression> arguments, J.Lambda becauseArg) {
            Expression last = arguments.get(arguments.size() - 1);
            if (!(last instanceof J.Lambda) || !(((J.Lambda) last).getBody() instanceof J.Block)) {
                return ListUtils.concat(ListUtils.filter(arguments, arg -> !(arg instanceof J.Empty)), becauseArg);
            }
            J.Lambda configuration = (J.Lambda) last;
            J.Block body = (J.Block) configuration.getBody();
            Statement becauseStatement = ((J.Block) becauseArg.getBody()).getStatements().get(0);
            List<Statement> statements = ListUtils.mapLast(body.getStatements(), statement ->
                    statement instanceof J.Return && ((J.Return) statement).getExpression() instanceof Statement ?
                            ((Statement) requireNonNull(((J.Return) statement).getExpression())).withPrefix(statement.getPrefix()) :
                            statement);
            return ListUtils.mapLast(arguments, arg -> configuration.withBody(body.withStatements(ListUtils.concat(statements, becauseStatement))));
        }
    }

    private static J.MethodInvocation withoutImplicitReturn(Statement statement) {
        return (J.MethodInvocation) (statement instanceof J.Return ? requireNonNull(((J.Return) statement).getExpression()) : statement);
    }

    private static boolean withinBlock(Cursor cursor, String name) {
        Cursor parentCursor = cursor.getParent();
        while (parentCursor != null) {
            if (parentCursor.getValue() instanceof J.MethodInvocation) {
                J.MethodInvocation m = parentCursor.getValue();
                if (m.getSimpleName().equals(name)) {
                    return true;
                }
            }
            parentCursor = parentCursor.getParent();
        }

        return false;
    }
}
