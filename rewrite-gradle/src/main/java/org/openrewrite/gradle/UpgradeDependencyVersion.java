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
package org.openrewrite.gradle;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.internal.AddDependencyVisitor;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.SpringBomProperty;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.*;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.DependencyManagementDiagnostics;
import org.openrewrite.maven.table.DependencyVersionDecisions;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.properties.PropertiesVisitor;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;

@Value
@EqualsAndHashCode(callSuper = false)
public class UpgradeDependencyVersion extends ScanningRecipe<UpgradeDependencyVersion.DependencyVersionState> {
    private static final String GRADLE_PROPERTIES_FILE_NAME = "gradle.properties";

    @EqualsAndHashCode.Exclude
    MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @EqualsAndHashCode.Exclude
    transient DependencyVersionDecisions dependencyVersionDecisions = new DependencyVersionDecisions(this);

    @EqualsAndHashCode.Exclude
    transient DependencyManagementDiagnostics managementDiagnostics = new DependencyManagementDiagnostics(this);

    @Option(displayName = "Group",
            description = "The first part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "com.fasterxml.jackson*")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The second part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "jackson-module*")
    String artifactId;

    @Option(displayName = "New version",
            description = "An exact version number or node-style semver selector used to select the version number. " +
                    "You can also use `latest.release` for the latest available version and `latest.patch` if " +
                    "the current version is a valid semantic version. For more details, you can look at the documentation " +
                    "page of [version selectors](https://docs.openrewrite.org/reference/dependency-version-selectors). " +
                    "Defaults to `latest.release`.",
            example = "29.X",
            required = false)
    @Nullable
    String newVersion;

    @Option(displayName = "Version pattern",
            description = "Allows version selection to be extended beyond the original Node Semver semantics. So for example," +
                    "Setting 'newVersion' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    @Option(displayName = "Preserve version declarations",
            description = "Update existing version declarations in place. Skip upgrades that require adding a " +
                    "version, dropping an explicit version, or detaching a shared property or catalog reference. " +
                    "A literal platform upgrade is skipped if it would leave a requested dependency without a version. " +
                    "Defaults to false.",
            required = false)
    @Nullable
    Boolean preserveVersionDeclarations;

    @Option(displayName = "Override managed version",
            description = "Set to true to add a version to a targeted versionless direct dependency managed by a " +
                    "native Gradle platform, subject to Gradle's conflict resolution. Configurations with an enforced " +
                    "platform are skipped. Set to false to skip this pin and to update only existing Spring BOM " +
                    "property overrides. If omitted, the recipe retains its historical behavior. " +
                    "Preserve version declarations takes precedence.",
            required = false)
    @Nullable
    Boolean overrideManagedVersion;

    @Option(displayName = "Raise pins to BOM",
            description = "Align targeted direct dependencies that already declare a concrete literal version to " +
                    "at least the effective version supplied by their BOM. The alignment floor can cross the " +
                    "selector's patch or minor line. A higher selected upgrade still wins. Dependencies without " +
                    "a literal pin or a verifiable BOM owner are left alone. Defaults to false.",
            required = false)
    @Nullable
    Boolean raisePinsToBom;

    @Option(displayName = "Check for misdeclared BOMs",
            description = "Inspect ordinary dependency POMs to diagnose BOMs declared as libraries. " +
                    "This can issue extra repository requests even when no version changes. Defaults to false.",
            required = false)
    @Nullable
    Boolean checkForMisdeclaredBoms;

    @JsonCreator
    public UpgradeDependencyVersion(String groupId, String artifactId, @Nullable String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean preserveVersionDeclarations, @Nullable Boolean overrideManagedVersion,
                                    @Nullable Boolean raisePinsToBom, @Nullable Boolean checkForMisdeclaredBoms) {
        this.groupId = groupId;
        this.artifactId = artifactId;
        this.newVersion = newVersion;
        this.versionPattern = versionPattern;
        this.preserveVersionDeclarations = preserveVersionDeclarations;
        this.overrideManagedVersion = overrideManagedVersion;
        this.raisePinsToBom = raisePinsToBom;
        this.checkForMisdeclaredBoms = checkForMisdeclaredBoms;
    }

    public UpgradeDependencyVersion(String groupId, String artifactId, @Nullable String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean preserveVersionDeclarations, @Nullable Boolean overrideManagedVersion,
                                    @Nullable Boolean raisePinsToBom) {
        this(groupId, artifactId, newVersion, versionPattern, preserveVersionDeclarations, overrideManagedVersion, raisePinsToBom, null);
    }

    public UpgradeDependencyVersion(String groupId, String artifactId, @Nullable String newVersion, @Nullable String versionPattern) {
        this(groupId, artifactId, newVersion, versionPattern, null, null);
    }

    public UpgradeDependencyVersion(String groupId, String artifactId, @Nullable String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean preserveVersionDeclarations) {
        this(groupId, artifactId, newVersion, versionPattern, preserveVersionDeclarations, null);
    }

    public UpgradeDependencyVersion(String groupId, String artifactId, @Nullable String newVersion, @Nullable String versionPattern,
                                    @Nullable Boolean preserveVersionDeclarations, @Nullable Boolean overrideManagedVersion) {
        this(groupId, artifactId, newVersion, versionPattern, preserveVersionDeclarations, overrideManagedVersion, null);
    }

    String displayName = "Upgrade Gradle dependency versions";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s`", groupId, artifactId);
    }

    String description = "Upgrade the version of a dependency in a build.gradle file. " +
            "Supports updating dependency declarations of various forms:\n" +
            " * `String` notation: `\"group:artifact:version\"` \n" +
            " * `Map` notation: `group: 'group', name: 'artifact', version: 'version'`\n" +
            "Can update version numbers which are defined earlier in the same file in variable declarations, " +
            "and in a version catalog.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        return validated;
    }

    private static final String UPDATE_VERSION_ERROR_KEY = "UPDATE_VERSION_ERROR_KEY";
    private static final MethodMatcher PROPERTY_METHOD = new MethodMatcher("* property(String)");
    private static final MethodMatcher FIND_PROPERTY_METHOD = new MethodMatcher("* findProperty(String)");

    @Value
    public static class DependencyVersionState {
        Map<String, Map<GroupArtifact, Set<String>>> variableNames = new HashMap<>();
        Map<String, Map<GroupArtifact, Set<String>>> versionPropNameToGA = new HashMap<>();

        /**
         * The value is either a String representing the resolved version
         * or a MavenDownloadingException representing an error during resolution.
         */
        Map<GroupArtifact, @Nullable Object> gaToNewVersion = new HashMap<>();

        Map<String, Map<GroupArtifact, Set<String>>> configurationPerGAPerModule = new HashMap<>();

        /**
         * Cache of {@code safeUpdatedVersion} verdicts keyed by variable name. Populated when a
         * {@code GradleProject} is available (build.gradle visit phase) and consumed by paths that
         * do not have repository context (e.g. {@code gradle.properties}). A {@code null} value
         * means the variable cannot be safely bumped; absence means the verdict is not yet known.
         */
        Map<String, @Nullable String> safeVariableVerdict = new HashMap<>();

        /**
         * Per module, the properties of BOMs imported through the Spring dependency management plugin that govern
         * a targeted dependency. Overriding such a property is how the version is upgraded.
         */
        Map<String, Set<String>> bomPropertiesPerModule = new HashMap<>();

        Set<String> gradlePropertiesKeys = new HashSet<>();

        /**
         * BOMs imported by any script in the build, since {@code apply from:} scripts and a root {@code subprojects}
         * block import on behalf of a project whose own script says nothing.
         */
        List<GroupArtifactVersion> scriptImportedBoms = new ArrayList<>();
        Set<String> springImportVariables = new HashSet<>();

        /**
         * Extra properties any script declares, so an override is not written twice when the existing declaration
         * lives in another script.
         */
        Set<String> declaredExtProperties = new HashSet<>();

        /**
         * Dependencies possibly governed by a BOM property, resolved once the whole build has been scanned and the
         * imported BOMs of every script are known.
         */
        List<BomCandidate> bomCandidates = new ArrayList<>();

        /**
         * What resolving the BOM candidates reads of each project that has some, by project key.
         */
        Map<String, SpringBomProperty.Project> bomCandidateProjects = new HashMap<>();

        AtomicBoolean bomCandidatesResolved = new AtomicBoolean();

        /**
         * The root project's repositories if it was scanned, otherwise the first one's, so that a catalog
         * carrying no marker of its own resolves against the same repositories the build does.
         */
        AtomicReference<@Nullable ProjectRepositories> repositories = new AtomicReference<>();

        /**
         * The repositories of every project but the root, which a root {@code subprojects} or {@code allprojects}
         * block's dependencies resolve from.
         */
        Set<MavenRepository> subprojectRepositories = Collections.synchronizedSet(new LinkedHashSet<>());

        /**
         * Dependencies declared in a root {@code subprojects} or {@code allprojects} block, resolved once the
         * repositories of every subproject are known.
         */
        List<ProjectsBlockDependency> projectsBlockDependencies = new ArrayList<>();

        AtomicBoolean projectsBlockDependenciesResolved = new AtomicBoolean();
    }

    @Value
    static class ProjectsBlockDependency {
        ProjectRepositories rootRepositories;
        String block;
        GroupArtifact ga;

        /**
         * The version the root project requests, if it has the configuration at all.
         */
        @Nullable
        String version;

        String configurationName;
    }

    @Value
    static class BomCandidate {
        String projectKey;
        GroupArtifact ga;
        String configurationName;

        /**
         * The version Gradle resolved, which the BOM governs and this recipe may improve on.
         */
        String resolvedVersion;
    }

    /**
     * Narrows what the visitor upgrades, so a recipe bundling this one (like {@link AddDependency}) leaves declarations
     * unrelated to its own target alone.
     */
    interface UpgradeScope {
        UpgradeScope ALL = new UpgradeScope() {
            @Override
            public boolean includes(GradleDependency declaration) {
                return true;
            }

            @Override
            public boolean includesConfiguration(SourceFile buildFile, GradleDependencyConfiguration configuration) {
                return true;
            }

            @Override
            public boolean includesVersionVariable(String name) {
                return true;
            }

            @Override
            public boolean includesCatalogLibrary(GroupArtifact ga) {
                return true;
            }
        };

        boolean includes(GradleDependency declaration);

        /**
         * Whether the dependency model of this configuration follows the upgrade.
         */
        boolean includesConfiguration(SourceFile buildFile, GradleDependencyConfiguration configuration);

        boolean includesVersionVariable(String name);

        boolean includesCatalogLibrary(GroupArtifact ga);
    }

    @Override
    public DependencyVersionState getInitialValue(ExecutionContext ctx) {
        return new DependencyVersionState();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(DependencyVersionState acc) {

        //noinspection BooleanMethodIsAlwaysInverted
        JavaVisitor<ExecutionContext> scanGradle = new JavaVisitor<ExecutionContext>() {
            final VersionCatalog.Matcher catalogMatcher = new VersionCatalog.Matcher();

            @Nullable
            GradleProject gradleProject;

            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return (sourceFile instanceof G.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle")) ||
                        (sourceFile instanceof K.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle.kts"));
            }

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    gradleProject = tree.getMarkers().findFirst(GradleProject.class).orElse(null);
                    if (gradleProject != null && (acc.repositories.get() == null || ":".equals(gradleProject.getPath()))) {
                        acc.repositories.set(ProjectRepositories.of(gradleProject));
                    }
                    if (gradleProject != null && !":".equals(gradleProject.getPath())) {
                        acc.subprojectRepositories.addAll(gradleProject.getMavenRepositories());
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

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

                // Resolve the multi-dependency once and apply the recipe's matcher inline. The
                // unfiltered pass also records variable usages for unmatched neighbours so a
                // shared variable backing dependencies the upgrade does not target is detected
                // before we corrupt those neighbours.
                GradleMultiDependency.matcher()
                        .get(getCursor())
                        .ifPresent(multiDependency -> {
                            DependencyMatcher matcher = new DependencyMatcher(groupId, artifactId, getVersionComparator());
                            multiDependency.forEach(dep -> {
                                trackVariableUsage(dep);
                                if (matcher.matches(dep.getGroupId(), dep.getArtifactId())) {
                                    scanDependency(dep, ctx);
                                }
                            });
                        });

                new SpringDependencyManagementPluginEntry.Matcher()
                        .groupId(groupId)
                        .artifactId(artifactId)
                        .get(getCursor())
                        .ifPresent(entry -> scanSpringDependencyManagementEntry(entry, ctx));

                catalogMatcher.get(getCursor()).ifPresent(this::trackCatalogVariableUsage);
                return m;
            }

            /**
             * Records every library, matched or not, so the shared-variable guard vets the neighbours.
             * Plugins are left out: their marker artifact usually lives in the plugin portal, so
             * requiring it be published there would decline safe upgrades.
             */
            private void trackCatalogVariableUsage(VersionCatalog catalog) {
                Map<String, String> declarationVariables = catalog.getVersionDeclarationVariables();
                catalog.getLibraryVersions().forEach((ga, library) -> {
                    String variable = library.getResolvedVersionVariable(declarationVariables);
                    if (variable != null) {
                        acc.versionPropNameToGA.computeIfAbsent(variable, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new HashSet<>());
                        acc.variableNames.computeIfAbsent(variable, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new HashSet<>());
                    }
                });
            }

            private void trackVariableUsage(GradleDependency gradleDependency) {
                String versionVariableName = gradleDependency.getVersionVariable();
                if (versionVariableName == null) {
                    return;
                }
                String depGroupId = gradleDependency.getGroupId();
                String depArtifactId = gradleDependency.getArtifactId();
                if (depGroupId == null || depArtifactId == null) {
                    return;
                }
                GroupArtifact ga = new GroupArtifact(depGroupId, depArtifactId);
                Set<String> configs = acc.variableNames
                        .computeIfAbsent(versionVariableName, k -> new HashMap<>())
                        .computeIfAbsent(ga, k -> new HashSet<>());
                String configName = gradleDependency.getConfigurationName();
                if (configName != null) {
                    configs.add(configName);
                }
            }

            private void scanSpringDependencyManagementEntry(SpringDependencyManagementPluginEntry entry, ExecutionContext ctx) {
                if (Boolean.TRUE.equals(preserveVersionDeclarations) && "mavenBom".equals(entry.getTree().getSimpleName()) &&
                    entry.getVersionVariable() != null) {
                    acc.springImportVariables.add(entry.getVersionVariable());
                }
                String entryGroup = entry.getGroup();
                for (String entryArtifact : entry.getArtifacts()) {
                    if (!shouldResolveVersion(entryGroup, entryArtifact)) {
                        continue;
                    }

                    GroupArtifact ga = new GroupArtifact(entryGroup, entryArtifact);

                    // Track version variable if present
                    String versionVar = entry.getVersionVariable();
                    if (versionVar != null) {
                        acc.versionPropNameToGA
                                .computeIfAbsent(versionVar, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new HashSet<>())
                                .add("dependencyManagement");

                        acc.variableNames
                                .computeIfAbsent(versionVar, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new HashSet<>())
                                .add("dependencyManagement");
                    }

                    // Resolve the new version if needed
                    if (!acc.gaToNewVersion.containsKey(ga) &&
                            !deferToProjectsBlock(ga, entry.getVersion(), "dependencyManagement")) {
                        try {
                            String selectedVersion;
                            if (entry.getVersion() != null) {
                                GroupArtifactVersion gav = new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), entry.getVersion());
                                selectedVersion = new DependencyVersionSelector(metadataFailures, gradleProject, null)
                                        .select(gav, "dependencyManagement", UpgradeDependencyVersion.this.newVersion, versionPattern, ctx);
                            } else {
                                selectedVersion = new DependencyVersionSelector(metadataFailures, gradleProject, null)
                                        .select(ga, "dependencyManagement", UpgradeDependencyVersion.this.newVersion, versionPattern, ctx);
                            }
                            acc.gaToNewVersion.put(ga, selectedVersion);
                        } catch (MavenDownloadingException e) {
                            acc.gaToNewVersion.put(ga, e);
                        }
                    }
                }
            }

            /**
             * Scans a single dependency and records its information for later processing.
             */
            private void scanDependency(GradleDependency gradleDependency, ExecutionContext ctx) {
                String declaredGroupId = gradleDependency.getGroupId();
                String declaredArtifactId = gradleDependency.getArtifactId();

                // Record the dependency and resolve its version if needed
                GroupArtifact ga = new GroupArtifact(declaredGroupId, declaredArtifactId);
                String configName = gradleDependency.getConfigurationName();

                if (gradleProject != null) {
                    acc.getConfigurationPerGAPerModule()
                            .computeIfAbsent(getGradleProjectKey(gradleProject), k -> new HashMap<>())
                            .computeIfAbsent(ga, k -> new HashSet<>())
                            .add(configName);
                }

                if (!shouldResolveVersion(declaredGroupId, declaredArtifactId)) {
                    return;
                }

                // Recorded per module, since each module needs its own override written
                recordBomCandidate(gradleDependency, ga, configName);

                if (!acc.gaToNewVersion.containsKey(ga)) {
                    String versionVar = gradleDependency.getVersionVariable();
                    if (deferToProjectsBlock(ga, requestedVersion(ga, configName), configName)) {
                        if (versionVar != null) {
                            recordVersionProperty(versionVar, ga, configName);
                        }
                        return;
                    }
                    try {
                        String selectedVersion = new DependencyVersionSelector(metadataFailures, gradleProject, null)
                                .select(ga, configName, UpgradeDependencyVersion.this.newVersion, versionPattern, ctx);

                        if (versionVar != null) {
                            recordVersionProperty(versionVar, ga, configName);
                        }

                        acc.gaToNewVersion.put(ga, selectedVersion);
                    } catch (MavenDownloadingException e) {
                        acc.gaToNewVersion.put(ga, e);
                    }
                }
            }

            private void recordVersionProperty(String versionVar, GroupArtifact ga, String configName) {
                acc.versionPropNameToGA
                        .computeIfAbsent(versionVar, k -> new HashMap<>())
                        .computeIfAbsent(ga, k -> new HashSet<>())
                        .add(configName);
            }

            // Which repositories the subprojects declare isn't known until every script has been scanned.
            private boolean deferToProjectsBlock(GroupArtifact ga, @Nullable String version, String configName) {
                String block = enclosingProjectsBlock(getCursor());
                if (gradleProject == null || block == null || !":".equals(gradleProject.getPath())) {
                    return false;
                }
                acc.projectsBlockDependencies.add(new ProjectsBlockDependency(ProjectRepositories.of(gradleProject), block, ga, version, configName));
                return true;
            }

            private @Nullable String requestedVersion(GroupArtifact ga, String configName) {
                GradleDependencyConfiguration configuration = gradleProject == null ? null : gradleProject.getConfiguration(configName);
                Dependency requested = configuration == null ? null :
                        configuration.findRequestedDependency(ga.getGroupId(), ga.getArtifactId());
                return requested == null ? null : requested.getVersion();
            }

            // Which BOMs the build imports isn't known until every script has been scanned.
            private void recordBomCandidate(GradleDependency gradleDependency, GroupArtifact ga, String configName) {
                GradleProject project = gradleProject;
                if (project != null && SpringBomProperty.isPluginApplied(project) &&
                        gradleDependency.getDeclaredVersion() == null && !gradleDependency.isPlatform()) {
                    String projectKey = getGradleProjectKey(project);
                    acc.bomCandidates.add(new BomCandidate(projectKey, ga, configName, gradleDependency.getVersion()));
                    acc.bomCandidateProjects.computeIfAbsent(projectKey, k -> SpringBomProperty.Project.of(project));
                }
            }

            // Some recipes make use of UpgradeDependencyVersion as an implementation detail.
            // Those other recipes might not know up-front which dependency needs upgrading
            // So they use the UpgradeDependencyVersion recipe with null groupId and artifactId to pre-populate all data they could possibly need
            // This works around the lack of proper recipe pipelining which might allow us to have multiple scanning phases as necessary
            private boolean shouldResolveVersion(String declaredGroupId, String declaredArtifactId) {
                //noinspection ConstantValue
                return (groupId == null || artifactId == null) ||
                        new DependencyMatcher(groupId, artifactId, null).matches(declaredGroupId, declaredArtifactId);
            }

        };

        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return scanGradle.isAcceptable(sourceFile, ctx) ||
                        (sourceFile instanceof Properties.File && sourceFile.getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME));
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof Properties.File) {
                    // Only the keys matter: a BOM property defined here is updated in place rather than declared in the script
                    for (Properties.Content content : ((Properties.File) tree).getContent()) {
                        if (content instanceof Properties.Entry) {
                            acc.gradlePropertiesKeys.add(((Properties.Entry) content).getKey());
                        }
                    }
                    return tree;
                }
                return scanGradle.visit(tree, ctx);
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(DependencyVersionState acc) {
        return getVisitor(acc, UpgradeScope.ALL);
    }

    TreeVisitor<?, ExecutionContext> getVisitor(DependencyVersionState acc, UpgradeScope scope) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            private final UpdateGradle updateGradle = new UpdateGradle(acc, scope);
            private final UpdateProperties updateProperties = new UpdateProperties(acc, scope);
            private final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
            private final TreeVisitor<?, ExecutionContext> updateVersionCatalog = new VersionCatalog.Matcher().asVisitor((catalog, ctx) -> {
                // A catalog file has no marker and a settings script no GradleProject, so fall back to a scanned project's repositories
                ProjectRepositories repositories = acc.repositories.get();
                DependencyVersionSelector selector = catalog.getCursor().firstEnclosingOrThrow(SourceFile.class).getMarkers()
                        .findFirst(GradleProject.class)
                        .map(gradleProject -> new DependencyVersionSelector(metadataFailures, gradleProject, null))
                        .orElseGet(() -> repositories == null ? new DependencyVersionSelector(metadataFailures, null, null) :
                                repositories.selector(metadataFailures));
                return upgradeCatalog(catalog, dependencyMatcher, scope, selector, ctx);
            });

            @Override
            public boolean isAcceptable(SourceFile sf, ExecutionContext ctx) {
                return updateGradle.isAcceptable(sf, ctx) || updateVersionCatalog.isAcceptable(sf, ctx) ||
                        !Boolean.TRUE.equals(raisePinsToBom) && updateProperties.isAcceptable(sf, ctx);
            }

            @Override
            public @Nullable Tree preVisit(@Nullable Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                Tree t = tree;
                if (t instanceof SourceFile) {
                    if (!Boolean.TRUE.equals(raisePinsToBom)) {
                        resolveProjectsBlockDependencies(acc, ctx);
                        resolveBomCandidates(acc, ctx);
                    }
                    SourceFile sf = (SourceFile) t;
                    if (!Boolean.TRUE.equals(raisePinsToBom) && updateProperties.isAcceptable(sf, ctx)) {
                        t = updateProperties.visitNonNull(t, ctx);
                    } else if (updateGradle.isAcceptable(sf, ctx)) {
                        t = updateGradle.visitNonNull(t, ctx);
                    }
                    if (updateVersionCatalog.isAcceptable(sf, ctx)) {
                        t = updateVersionCatalog.visitNonNull(t, ctx);
                    }
                    Optional<GradleProject> projectMarker = t.getMarkers().findFirst(GradleProject.class);
                    if (tree != t && projectMarker.isPresent()) {
                        try {
                            GradleProject gradleProject = projectMarker.get();
                            List<MavenRepository> repositories = gradleProject.getMavenRepositories();
                            if (Boolean.TRUE.equals(raisePinsToBom)) {
                                gradleProject = gradleProject.mapConfigurations(conf -> scope.includesConfiguration(sf, conf) ?
                                        updateGradle.applyRequestedVersions(conf, emptyList(), repositories, ctx) : conf, ctx);
                            } else {
                                Map<GroupArtifact, Set<String>> configurationsPerGa = acc.getConfigurationPerGAPerModule().getOrDefault(getGradleProjectKey(gradleProject), emptyMap());
                                List<GroupArtifactVersion> upgrades = new ArrayList<>();
                                if (acc.gaToNewVersion.isEmpty()) {
                                    DependencyMatcher matcher = new DependencyMatcher(groupId, artifactId, null);
                                    DependencyVersionSelector versionSelector = new DependencyVersionSelector(metadataFailures, gradleProject, null);
                                    for (GroupArtifact groupArtifact : configurationsPerGa.keySet()) {
                                        if (!matcher.matches(groupArtifact.getGroupId(), groupArtifact.getArtifactId())) {
                                            continue;
                                        }
                                        String selectedVersion = versionSelector.select(groupArtifact, null, newVersion, versionPattern, ctx);
                                        GroupArtifactVersion gav = new GroupArtifactVersion(groupArtifact.getGroupId(), groupArtifact.getArtifactId(), selectedVersion);
                                        upgrades.add(gav);
                                    }

                                } else {
                                    for (Map.Entry<GroupArtifact, @Nullable Object> upgrade : acc.gaToNewVersion.entrySet()) {
                                        if (upgrade.getValue() instanceof String) {
                                            GroupArtifactVersion gav = new GroupArtifactVersion(upgrade.getKey().getGroupId(), upgrade.getKey().getArtifactId(), (String) upgrade.getValue());
                                            upgrades.add(gav);
                                        }
                                    }
                                }
                                gradleProject = constrainBomGoverned(gradleProject.mapConfigurations(conf -> scope.includesConfiguration(sf, conf) ?
                                                updateGradle.applyRequestedVersions(conf, upgrades, repositories, ctx) : conf, ctx)
                                        .mapBuildscriptConfigurations(conf -> updateGradle.applyRequestedVersions(
                                                conf, upgrades, projectMarker.get().getBuildscript().getMavenRepositories(), ctx), ctx), ctx);
                            }
                            if (projectMarker.get() != gradleProject) {
                                t = t.withMarkers(t.getMarkers().setByType(gradleProject));
                            }
                        } catch (MavenDownloadingException e) {
                            t = Markup.warn(t, e);
                        }
                    }
                    if (updateGradle.isAcceptable(sf, ctx)) {
                        GradleProject before = sf.getMarkers().findFirst(GradleProject.class).orElse(null);
                        GradleProject after = t.getMarkers().findFirst(GradleProject.class).orElse(null);
                        if (before != null && after != null) {
                            new GradleBomDiagnostics(managementDiagnostics, new DependencyMatcher(groupId, artifactId, null))
                                    .reportConfigurations(sf, before, after, ctx);
                            if (ctx.getCycle() <= 1 && sf instanceof JavaSourceFile && t instanceof JavaSourceFile) {
                                new SpringBomDiagnostics(managementDiagnostics, dependencyMatcher, scope)
                                        .report((JavaSourceFile) sf, (JavaSourceFile) t, before, ctx);
                            }
                        }
                    }

                    if (updateGradle.noLongerManaged != null) {
                        for (GroupArtifact ga : updateGradle.noLongerManaged) {
                            doAfterVisit(new AddExplicitDependencyVersion(ga.getGroupId(), ga.getArtifactId()));
                        }
                    }

                    if (updateGradle.newlyManaged != null) {
                        for (GroupArtifact ga : updateGradle.newlyManaged) {
                            doAfterVisit(new RemoveRedundantDependencyVersions(ga.getGroupId(), ga.getArtifactId(), RemoveRedundantDependencyVersions.Comparator.GTE).getVisitor());
                        }
                    }
                }
                return t;
            }

            /**
             * A BOM property override also moves every other artifact the property governs; the model reflects
             * that as a constraint on each configuration resolving one of them.
             */
            private GradleProject constrainBomGoverned(GradleProject gradleProject, ExecutionContext ctx) {
                Map<String, Set<GroupArtifactVersion>> constraints = new HashMap<>();
                for (String property : acc.bomPropertiesPerModule.getOrDefault(getGradleProjectKey(gradleProject), emptySet())) {
                    String version = safeUpdatedVersion(property, updateGradle.dependencyMatcher, acc, gradleProject, ctx);
                    if (version == null) {
                        continue;
                    }
                    for (Map.Entry<GroupArtifact, Set<String>> usage : acc.variableNames.get(property).entrySet()) {
                        GroupArtifact ga = usage.getKey();
                        if (!acc.gaToNewVersion.containsKey(ga) || Boolean.TRUE.equals(preserveVersionDeclarations) ||
                                Boolean.FALSE.equals(overrideManagedVersion)) {
                            for (String configuration : usage.getValue()) {
                                constraints.computeIfAbsent(configuration, k -> new HashSet<>())
                                        .add(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version));
                            }
                        }
                    }
                }
                return constraints.isEmpty() ? gradleProject : gradleProject.addOrUpdateConstraints(constraints, ctx);
            }
        };
    }

    /**
     * Moves every library this recipe matches to its selected version, however the catalog holding
     * them is declared. A library whose metadata can't be downloaded is left alone and warned about
     * on the catalog, the exception naming the library.
     */
    private Tree upgradeCatalog(VersionCatalog catalog, DependencyMatcher dependencyMatcher, UpgradeScope scope,
                                DependencyVersionSelector versionSelector, ExecutionContext ctx) {
        Map<String, String> declarations = catalog.getVersionDeclarations();
        Map<GroupArtifact, String> selected = new LinkedHashMap<>();
        List<MavenDownloadingException> failures = new ArrayList<>();
        String sourcePath = sourcePath(catalog.getCursor());
        for (Map.Entry<GroupArtifact, VersionCatalog.Entry> library : catalog.getLibraryVersions().entrySet()) {
            GroupArtifact ga = library.getKey();
            String currentVersion = library.getValue().getResolvedVersion(declarations);
            if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) || !scope.includesCatalogLibrary(ga)) {
                continue;
            }
            if (Boolean.TRUE.equals(raisePinsToBom)) {
                report(ctx, sourcePath, ga, currentVersion, null, "catalog", "skipped", "BOM alignment requires a direct literal pin");
                continue;
            }
            if (currentVersion == null) {
                if (library.getValue().getResolvedVersionVariable(catalog.getVersionDeclarationVariables()) == null) {
                    report(ctx, sourcePath, ga, null, null, "catalog", "skipped", "no editable catalog version");
                }
                continue;
            }
            try {
                GroupArtifactVersion gav = new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), currentVersion);
                String selectedVersion = versionSelector.select(gav, null, newVersion, versionPattern, ctx);
                if (selectedVersion != null && !selectedVersion.equals(currentVersion)) {
                    selected.put(ga, selectedVersion);
                } else {
                    report(ctx, sourcePath, ga, currentVersion, null, "catalog", "unchanged", "no newer matching version");
                }
            } catch (MavenDownloadingException e) {
                failures.add(e);
                report(ctx, sourcePath, ga, currentVersion, null, "catalog", "failed", "metadata lookup failed");
            }
        }
        VersionCatalog updated = catalog.withVersions(selected, !Boolean.TRUE.equals(preserveVersionDeclarations));
        selected.forEach((ga, target) -> {
            boolean changed = target.equals(updated.getVersion(ga));
            report(ctx, sourcePath, ga, catalog.getVersion(ga), target, "catalog",
                    changed ? "changed" : "skipped", changed ? "version edited" : "catalog version could not be edited");
        });
        Tree t = updated.getTree();
        // Warn once: a later cycle reports the same failure differently, which would never stabilize
        if (!t.getMarkers().findFirst(Markup.Warn.class).isPresent()) {
            for (MavenDownloadingException failure : failures) {
                t = failure.warn(t);
            }
        }
        return t;
    }

    @RequiredArgsConstructor
    private class UpdateProperties extends PropertiesVisitor<ExecutionContext> {
        final DependencyVersionState acc;
        final UpgradeScope scope;
        final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);

        @Override
        public Properties visitFile(Properties.File file, ExecutionContext ctx) {
            if (!file.getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME)) {
                return file;
            }
            return super.visitFile(file, ctx);
        }

        @Override
        public Properties visitEntry(Properties.Entry entry, ExecutionContext ctx) {
            if (acc.versionPropNameToGA.containsKey(entry.getKey()) && scope.includesVersionVariable(entry.getKey())) {
                String agreedVersion = safeUpdatedVersion(entry.getKey(), dependencyMatcher, acc, null, entry.getValue().getText(), ctx);
                if (agreedVersion == null) {
                    return entry;
                }
                if (Boolean.TRUE.equals(preserveVersionDeclarations) &&
                    !preservesExternalSpringProperty(entry.getKey(), entry.getValue().getText(), agreedVersion, ctx)) {
                    reportSkippedSpringProperty(ctx, getCursor(), acc, entry.getKey(), entry.getValue().getText(), agreedVersion);
                    reportUnverifiedSpringManagement(ctx, sourcePath(getCursor()));
                    return entry;
                }
                VersionComparator versionComparator = getVersionComparator();
                if (versionComparator == null) {
                    return entry;
                }
                Optional<String> finalVersion = versionComparator.upgrade(entry.getValue().getText(), singletonList(agreedVersion));
                return finalVersion.map(v -> {
                    Properties.Entry updated = entry.withValue(entry.getValue().withText(v));
                    if (updated != entry) {
                        reportOwnerEdit(ctx, getCursor(), dependencyMatcher, acc, entry.getKey(),
                                entry.getValue().getText(), v, "gradle.properties");
                    }
                    return updated;
                }).orElse(entry);
            }
            return entry;
        }

        private boolean preservesExternalSpringProperty(String property, String current, String selected, ExecutionContext ctx) {
            if (acc.springImportVariables.contains(property)) {
                return false;
            }
            SpringBomDiagnostics diagnostics = new SpringBomDiagnostics(managementDiagnostics, dependencyMatcher, scope);
            for (Map.Entry<String, Set<String>> module : acc.bomPropertiesPerModule.entrySet()) {
                if (module.getValue().contains(property)) {
                    SpringBomProperty.Project project = acc.bomCandidateProjects.get(module.getKey());
                    if (project == null || !diagnostics.preservesExternalProperty(project, sourcePath(getCursor()),
                            property, current, selected, ctx)) {
                        return false;
                    }
                }
            }
            return true;
        }

    }

    private void resolveProjectsBlockDependencies(DependencyVersionState acc, ExecutionContext ctx) {
        if (!acc.projectsBlockDependenciesResolved.compareAndSet(false, true)) {
            return;
        }
        for (ProjectsBlockDependency dependency : acc.projectsBlockDependencies) {
            GroupArtifact ga = dependency.getGa();
            if (acc.gaToNewVersion.containsKey(ga)) {
                continue;
            }
            ProjectRepositories root = dependency.getRootRepositories();
            DependencyVersionSelector selector = new ProjectRepositories(
                    projectsBlockRepositories(root.getRepositories(), dependency.getBlock(), acc),
                    root.getClasspathRepositories()).selector(metadataFailures);
            try {
                String version = dependency.getVersion();
                acc.gaToNewVersion.put(ga, version == null ?
                        selector.select(ga, dependency.getConfigurationName(), newVersion, versionPattern, ctx) :
                        selector.select(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version),
                                dependency.getConfigurationName(), newVersion, versionPattern, ctx));
            } catch (MavenDownloadingException e) {
                acc.gaToNewVersion.put(ga, e);
            }
        }
    }

    /**
     * Gradle resolves a dependency declared in the root's {@code subprojects} or {@code allprojects} block in each
     * subproject, against that subproject's repositories, which the root project often does not declare itself.
     */
    private static List<MavenRepository> projectsBlockRepositories(List<MavenRepository> rootRepositories, String block,
                                                                   DependencyVersionState acc) {
        if (acc.subprojectRepositories.isEmpty()) {
            return rootRepositories;
        }
        Set<MavenRepository> repositories = new LinkedHashSet<>();
        if ("allprojects".equals(block)) {
            repositories.addAll(rootRepositories);
        }
        synchronized (acc.subprojectRepositories) {
            repositories.addAll(acc.subprojectRepositories);
        }
        return new ArrayList<>(repositories);
    }

    private static @Nullable String enclosingProjectsBlock(Cursor cursor) {
        for (Cursor c = cursor.getParent(); c != null; c = c.getParent()) {
            if (c.getValue() instanceof J.MethodInvocation) {
                String name = ((J.MethodInvocation) c.getValue()).getSimpleName();
                if ("subprojects".equals(name) || "allprojects".equals(name)) {
                    return name;
                }
            }
        }
        return null;
    }

    // Recorded like a version variable so the shared-variable guard vets the other artifacts the property governs.
    private void resolveBomCandidates(DependencyVersionState acc, ExecutionContext ctx) {
        if (!acc.bomCandidatesResolved.compareAndSet(false, true)) {
            return;
        }
        for (BomCandidate candidate : acc.bomCandidates) {
            SpringBomProperty.Project project = acc.bomCandidateProjects.get(candidate.getProjectKey());
            GroupArtifact ga = candidate.getGa();
            SpringBomProperty property = SpringBomProperty.find(project, acc.scriptImportedBoms, ga, ctx);
            if (property == null) {
                continue;
            }
            if ((Boolean.TRUE.equals(preserveVersionDeclarations) || Boolean.FALSE.equals(overrideManagedVersion)) &&
                    !acc.gradlePropertiesKeys.contains(property.getName()) &&
                    !acc.declaredExtProperties.contains(property.getName())) {
                continue;
            }
            String selected;
            try {
                GroupArtifactVersion gav = new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), candidate.getResolvedVersion());
                selected = project.getRepositories().selector(metadataFailures)
                        .select(gav, candidate.getConfigurationName(), newVersion, versionPattern, ctx);
            } catch (MavenDownloadingException e) {
                continue;
            }
            if (selected == null || selected.equals(candidate.getResolvedVersion())) {
                continue;
            }
            acc.gaToNewVersion.put(ga, selected);
            acc.bomPropertiesPerModule.computeIfAbsent(candidate.getProjectKey(), k -> new HashSet<>()).add(property.getName());
            acc.versionPropNameToGA.computeIfAbsent(property.getName(), k -> new HashMap<>())
                    .computeIfAbsent(ga, k -> new HashSet<>())
                    .add(candidate.getConfigurationName());
            Map<GroupArtifact, Set<String>> usages = acc.variableNames.computeIfAbsent(property.getName(), k -> new HashMap<>());
            usages.computeIfAbsent(ga, k -> new HashSet<>()).add(candidate.getConfigurationName());
            property.governedOnClasspath(project, ga).forEach((governed, configurations) ->
                    usages.computeIfAbsent(governed, k -> new HashSet<>()).addAll(configurations));
        }
    }

    private @Nullable VersionComparator getVersionComparator() {
        return Semver.validate(StringUtils.isBlank(newVersion) ? "latest.release" : newVersion, versionPattern).getValue();
    }

    private @Nullable String safeUpdatedVersion(
            String varName,
            DependencyMatcher dependencyMatcher,
            DependencyVersionState acc,
            @Nullable GradleProject gradleProject,
            ExecutionContext ctx) {
        return safeUpdatedVersion(varName, dependencyMatcher, acc, gradleProject, null, ctx);
    }

    /**
     * Returns the agreed-upon resolved version when it is safe to update the shared variable,
     * or null otherwise. The check has two phases:
     * <ol>
     *   <li>Agreement among targeted users: every dependency matched by the recipe must resolve
     *       to the same concrete version.</li>
     *   <li>Resolution for untargeted neighbours: the agreed version must be published for every
     *       dependency that shares the variable but is not matched by the recipe. This protects
     *       the original concern of PR #7491 (don't bump a shared variable to a version that does
     *       not exist for one of its sharers) while restoring pre-#7491 GString preservation
     *       whenever the bump is safe.</li>
     * </ol>
     * When the verdict cannot be computed because no {@code GradleProject} is available (e.g.
     * the {@code gradle.properties} visitor path), the previously-cached verdict from the
     * build.gradle visit is consulted instead.
     * <p>
     * {@code currentVersion} is the version the variable holds now, so that a selector relative to
     * it such as {@code latest.patch} resolves against the real version rather than a stand-in.
     */
    private @Nullable String safeUpdatedVersion(
            String varName,
            DependencyMatcher dependencyMatcher,
            DependencyVersionState acc,
            @Nullable GradleProject gradleProject,
            @Nullable String currentVersion,
            ExecutionContext ctx) {
        Map<GroupArtifact, Set<String>> usages = acc.variableNames.get(varName);
        if (usages == null || usages.isEmpty()) {
            return null;
        }
        DependencyVersionSelector selector = null;
        String agreedVersion = null;
        List<Map.Entry<GroupArtifact, Set<String>>> untargetedNeighbours = new ArrayList<>();
        for (Map.Entry<GroupArtifact, Set<String>> entry : usages.entrySet()) {
            GroupArtifact ga = entry.getKey();
            if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId())) {
                untargetedNeighbours.add(entry);
                continue;
            }
            Object cached = acc.gaToNewVersion.get(ga);
            if (cached instanceof Exception) {
                return null;
            }
            String selected;
            if (cached instanceof String) {
                selected = (String) cached;
            } else {
                // Not cached: happens for GAs the matcher targets but which were not encountered
                // in a regular dependencies {} block (only via a shared variable). Resolve now.
                Set<String> configs = entry.getValue();
                String configName = configs == null ? null : configs.stream().findFirst().orElse(null);
                if (selector == null) {
                    selector = new DependencyVersionSelector(metadataFailures, gradleProject, null);
                }
                try {
                    selected = currentVersion == null ?
                            selector.select(ga, configName, newVersion, versionPattern, ctx) :
                            selector.select(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), currentVersion),
                                    configName, newVersion, versionPattern, ctx);
                } catch (MavenDownloadingException e) {
                    return null;
                }
            }
            if (selected == null) {
                return null;
            }
            if (agreedVersion == null) {
                agreedVersion = selected;
            } else if (!agreedVersion.equals(selected)) {
                return null;
            }
        }
        if (agreedVersion == null) {
            return null;
        }
        if (untargetedNeighbours.isEmpty()) {
            return agreedVersion;
        }
        if (gradleProject == null) {
            // No repos available; defer to the cached verdict produced by the build.gradle visit.
            if (acc.safeVariableVerdict.containsKey(varName)) {
                String verdict = acc.safeVariableVerdict.get(varName);
                return agreedVersion.equals(verdict) ? agreedVersion : null;
            }
            return null;
        }
        boolean publishedForAllNeighbours = isVersionPublishedForAll(agreedVersion, untargetedNeighbours, gradleProject, ctx);
        acc.safeVariableVerdict.put(varName, publishedForAllNeighbours ? agreedVersion : null);
        return publishedForAllNeighbours ? agreedVersion : null;
    }

    /**
     * Returns {@code true} only when {@code agreedVersion} is listed in the Maven metadata of every
     * untargeted neighbour. Any unresolvable metadata or missing version disqualifies the bump and
     * causes the caller to fall back to the detach-to-literal path.
     */
    private boolean isVersionPublishedForAll(
            String agreedVersion,
            List<Map.Entry<GroupArtifact, Set<String>>> untargetedNeighbours,
            GradleProject gradleProject,
            ExecutionContext ctx) {
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        for (Map.Entry<GroupArtifact, Set<String>> entry : untargetedNeighbours) {
            GroupArtifact ga = entry.getKey();
            Set<String> configs = entry.getValue();
            String configName = configs == null ? null : configs.stream().findFirst().orElse(null);
            List<MavenRepository> repos = "classpath".equals(configName) ?
                    gradleProject.getBuildscript().getMavenRepositories() :
                    gradleProject.getMavenRepositories();
            try {
                MavenMetadata metadata = metadataFailures.insertRows(ctx, () -> downloader.downloadMetadata(ga, null, repos));
                if (!metadata.getVersioning().getVersions().contains(agreedVersion)) {
                    return false;
                }
            } catch (MavenDownloadingException e) {
                return false;
            }
        }
        return true;
    }

    @RequiredArgsConstructor
    private class UpdateGradle extends JavaVisitor<ExecutionContext> {
        private final Map<GroupArtifact, GroupArtifactVersion> acceptedSpringImports = new LinkedHashMap<>();
        private final Map<String, String> acceptedSpringProperties = new LinkedHashMap<>();

        final DependencyVersionState acc;
        final UpgradeScope scope;

        @Nullable
        GradleProject gradleProject;

        @Nullable
        List<GroupArtifact> newlyManaged;

        @Nullable
        List<GroupArtifact> noLongerManaged;

        final Map<String, Map<GroupArtifactVersion, Set<@Nullable String>>> requestedVersions = new HashMap<>();

        final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);

        @Override
        public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
            return (sourceFile instanceof G.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle")) ||
                    (sourceFile instanceof K.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle.kts"));
        }

        @Override
        public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
            if (tree instanceof JavaSourceFile) {
                JavaSourceFile original = (JavaSourceFile) tree;
                noLongerManaged = null;
                newlyManaged = null;
                requestedVersions.clear();
                acceptedSpringImports.clear();
                acceptedSpringProperties.clear();
                gradleProject = original.getMarkers().findFirst(GradleProject.class)
                        .orElse(null);
                boolean preserve = Boolean.TRUE.equals(preserveVersionDeclarations) || Boolean.TRUE.equals(raisePinsToBom);
                JavaSourceFile sourceFile = preserve ? original : applyPluginProvidedDependencies(original, ctx);
                JavaSourceFile result = (JavaSourceFile) super.visit(sourceFile, ctx);
                if (!preserve && !Boolean.FALSE.equals(overrideManagedVersion)) {
                    result = declareBomProperties(result, ctx);
                }
                if (result != original && gradleProject != null) {
                    JavaSourceSet.markDirty(ctx, gradleProject.getProjectName());
                }
                return result;
            }
            return super.visit(tree, ctx);
        }

        /**
         * Scans for and applies plugin-provided direct dependencies that are not declared in the build script.
         * A dependency is considered plugin-provided if it appears in resolved dependencies but was not
         * found during the AST scan (not in acc.configurationPerGAPerModule).
         */
        private JavaSourceFile applyPluginProvidedDependencies(JavaSourceFile sourceFile, ExecutionContext ctx) {
            if (gradleProject == null) {
                return sourceFile;
            }

            DependencyVersionSelector versionSelector = new DependencyVersionSelector(metadataFailures, gradleProject, null);

            for (GradleDependencyConfiguration configuration : gradleProject.getConfigurations()) {
                if (!configuration.isCanBeResolved() || !scope.includesConfiguration(sourceFile, configuration)) {
                    continue;
                }

                for (ResolvedDependency resolved : configuration.getDirectResolvedShallow()) {
                    if (!dependencyMatcher.matches(resolved.getGroupId(), resolved.getArtifactId())) {
                        continue;
                    }

                    GroupArtifact ga = new GroupArtifact(resolved.getGroupId(), resolved.getArtifactId());

                    // Skip if declared in this configuration's requested list
                    if (configuration.getRequested().stream().anyMatch(req ->
                            ga.getGroupId().equals(req.getGroupId()) &&
                                    ga.getArtifactId().equals(req.getArtifactId()))) {
                        continue;
                    }

                    try {
                        String selectedVersion = versionSelector.select(
                                resolved.getGav(), configuration.getName(),
                                newVersion, versionPattern, ctx);
                        if (selectedVersion == null || resolved.getVersion().equals(selectedVersion)) {
                            continue;
                        }

                        // Find a declarable configuration to add the dependency to
                        GradleDependencyConfiguration depConfig = findDependencyConfiguration(configuration);
                        if (depConfig == null || !isOnSourceSetClasspath(depConfig)) {
                            continue;
                        }

                        // Add a direct dependency declaration using internal AddDependencyVisitor
                        // We use the internal visitor directly because the outer one checks if the
                        // dependency is already in the requested list (which it is for plugin-provided deps)
                        boolean isKotlinDsl = sourceFile instanceof K.CompilationUnit;
                        // For Groovy, the predicate triggers at the root level (JavaSourceFile)
                        // For Kotlin, it triggers at the block level when the parent is the compilation unit
                        Predicate<Cursor> insertPredicate = cursor -> {
                            Object value = cursor.getValue();
                            if (value instanceof JavaSourceFile) {
                                return true;
                            }
                            if (value instanceof J.Block) {
                                Cursor parent = cursor.getParentTreeCursor();
                                return parent != null && parent.getValue() instanceof K.CompilationUnit;
                            }
                            return false;
                        };
                        AddDependencyVisitor addDepVisitor =
                                new AddDependencyVisitor(
                                        depConfig.getName(),
                                        ga.getGroupId(),
                                        ga.getArtifactId(),
                                        selectedVersion,
                                        null, // classifier
                                        null, // extension
                                        insertPredicate,
                                        null, // dependencyModifier
                                        isKotlinDsl
                                );

                        JavaSourceFile before = sourceFile;
                        Tree result = addDepVisitor.visit(sourceFile, ctx);
                        if (result instanceof JavaSourceFile) {
                            sourceFile = (JavaSourceFile) result;
                            // If the AST was modified, update the dependency model as well
                            if (sourceFile != before) {
                                sourceFile = AddDependencyVisitor.addDependency(
                                        sourceFile,
                                        depConfig,
                                        new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), selectedVersion),
                                        null, // classifier
                                        ctx
                                );
                            }
                        }
                    } catch (MavenDownloadingException e) {
                        // Ignore errors for plugin-provided dependencies
                    }
                }
            }
            return sourceFile;
        }

        /**
         * Declares each BOM property override the script does not set yet. Properties the script already sets are
         * updated in {@code postVisit}, and those defined in gradle.properties by {@code UpdateProperties}.
         * The script itself is read too, since the scan misses a declaration an earlier recipe made this cycle.
         */
        private JavaSourceFile declareBomProperties(JavaSourceFile cu, ExecutionContext ctx) {
            if (gradleProject == null) {
                return cu;
            }
            Set<String> bomProperties = acc.bomPropertiesPerModule.getOrDefault(getGradleProjectKey(gradleProject), emptySet());
            Set<String> declaredInScript = bomProperties.isEmpty() ? emptySet() : SpringBomProperty.declaredProperties(cu);
            for (String property : bomProperties) {
                if (acc.gradlePropertiesKeys.contains(property) || acc.declaredExtProperties.contains(property) ||
                        declaredInScript.contains(property)) {
                    continue;
                }
                String version = safeUpdatedVersion(property, dependencyMatcher, acc, gradleProject, ctx);
                if (version != null) {
                    cu = SpringBomProperty.addDeclaration(new Cursor(getCursor(), cu), property, version);
                }
            }
            return cu;
        }

        /// Configurations off every source set classpath, like `kotlinCompilerPluginClasspath`, hold plugin tooling
        /// that is upgraded along with the plugin itself.
        private boolean isOnSourceSetClasspath(GradleDependencyConfiguration declarable) {
            if (gradleProject == null) {
                return false;
            }
            for (GradleDependencyConfiguration configuration : gradleProject.getConfigurations()) {
                String name = configuration.getName();
                if (("compileClasspath".equals(name) || "runtimeClasspath".equals(name) ||
                        name.endsWith("CompileClasspath") || name.endsWith("RuntimeClasspath")) &&
                        configuration.allExtendsFrom().stream().anyMatch(c -> c.getName().equals(declarable.getName()))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Finds a declarable configuration to add the dependency to.
         */
        private @Nullable GradleDependencyConfiguration findDependencyConfiguration(GradleDependencyConfiguration config) {
            for (GradleDependencyConfiguration parent : config.allExtendsFrom()) {
                if (parent.isCanBeDeclared()) {
                    return parent;
                }
            }
            return null;
        }

        @Override
        public J postVisit(J tree, ExecutionContext ctx) {
            if (!Boolean.TRUE.equals(raisePinsToBom) && tree instanceof JavaSourceFile) {
                JavaSourceFile cu = (JavaSourceFile) tree;
                if (!acc.variableNames.isEmpty()) {
                    // Update properties using the ExtraProperty trait
                    JavaSourceFile cuForProperties = cu;
                    cu = (JavaSourceFile) new ExtraProperty.Matcher()
                            .matchVariableDeclarations(true)
                            .<ExecutionContext>asVisitor((prop, execCtx) -> {
                                String variableName = prop.getName();
                                if (!acc.variableNames.containsKey(variableName) || !scope.includesVersionVariable(variableName)) {
                                    return prop.getTree();
                                }
                                String selectedVersion = safeUpdatedVersion(variableName, dependencyMatcher, acc, gradleProject, prop.getValue(), execCtx);
                                if (selectedVersion == null) {
                                    return prop.getTree();
                                }
                                VersionComparator versionComparator = getVersionComparator();
                                if (versionComparator != null) {
                                    selectedVersion = versionComparator
                                            .upgrade(prop.getValue(), singletonList(selectedVersion))
                                            .orElse(null);
                                }
                                if (selectedVersion == null) {
                                    return prop.getTree();
                                }
                                if (Boolean.TRUE.equals(preserveVersionDeclarations) &&
                                    !preservesSpringProperty(cuForProperties, variableName, selectedVersion, execCtx)) {
                                    reportSkippedSpringProperty(execCtx, prop.getCursor(), acc, variableName, prop.getValue(), selectedVersion);
                                    return prop.getTree();
                                }
                                J result = prop.withValue(selectedVersion).getTree();
                                if (result != prop.getTree()) {
                                    reportOwnerEdit(execCtx, prop.getCursor(), dependencyMatcher, acc, variableName,
                                            prop.getValue(), selectedVersion, "property");
                                }
                                return result;
                            })
                            .visitNonNull(cu, ctx);
                }
                return cu;
            }
            return tree;
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

            GradleMultiDependency multiDependency = GradleMultiDependency.matcher()
                    .matcher(dependencyMatcher)
                    .get(getCursor())
                    .orElse(null);
            if (multiDependency != null) {
                m = multiDependency.map(dep -> {
                    if (!scope.includes(dep)) {
                        return dep.getTree();
                    }
                    if (Boolean.TRUE.equals(checkForMisdeclaredBoms) && !dep.isPlatform() && gradleProject != null && ctx.getCycle() == 1) {
                        new GradleBomDiagnostics(managementDiagnostics, dependencyMatcher).reportLibraryDeclaration(
                                getCursor().firstEnclosingOrThrow(SourceFile.class), dep, gradleProject.getMavenRepositories(), ctx);
                    }
                    if (Boolean.TRUE.equals(raisePinsToBom)) {
                        return alignPin(dep, ctx);
                    }
                    Object scanResult = acc.gaToNewVersion.get(new GroupArtifact(dep.getGroupId(), dep.getArtifactId()));
                    if (scanResult instanceof Exception) {
                        String current = dep.getVersionVariable() == null ? dep.getDeclaredVersion() : dep.getGav().getVersion();
                        reportDependency(ctx, dep, current, null, "failed", "metadata lookup failed");
                        return Markup.warn(skipVersionUpgrade(dep), (Exception) scanResult);
                    }
                    return updateDependency(dep, ctx);
                });
            }

            if (Boolean.TRUE.equals(raisePinsToBom)) {
                return m;
            }

            SpringDependencyManagementPluginEntry bomEntry = new SpringDependencyManagementPluginEntry.Matcher()
                    .groupId(groupId)
                    .artifactId(artifactId)
                    .get(getCursor())
                    .orElse(null);
            if (bomEntry != null && bomEntry.getVersionVariable() == null) {
                m = updateBomEntry(bomEntry, ctx);
            }


            if ("ext".equals(method.getSimpleName()) && getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath().endsWith("settings.gradle")) {
                // rare case that gradle versions are set via settings.gradle ext block (only possible for Groovy DSL)
                m = (J.MethodInvocation) new JavaIsoVisitor<ExecutionContext>() {
                    @Override
                    public J.Assignment visitAssignment(J.Assignment assignment, ExecutionContext executionContext) {
                        J.Assignment a = super.visitAssignment(assignment, executionContext);
                        if (!(a.getVariable() instanceof J.Identifier)) {
                            return a;
                        }
                        String varName = "gradle." + a.getVariable();
                        // Guard to ensure that an unsupported notation doesn't throw an exception
                        if (!acc.versionPropNameToGA.containsKey(varName) || !scope.includesVersionVariable(varName)) {
                            return a;
                        }
                        String selectedVersion = safeUpdatedVersion(varName, dependencyMatcher, acc, gradleProject, executionContext);
                        if (selectedVersion == null) {
                            return a;
                        }
                        if (!(a.getAssignment() instanceof J.Literal)) {
                            return a;
                        }
                        J.Literal l = (J.Literal) a.getAssignment();
                        if (J.Literal.isLiteralValue(l, selectedVersion)) {
                            return a;
                        }
                        VersionComparator versionComparator = getVersionComparator();
                        String currentVersion = (String) l.getValue();
                        //noinspection DataFlowIssue
                        if (versionComparator != null &&
                                !versionComparator.upgrade(currentVersion, singletonList(selectedVersion)).isPresent()) {
                            // Would be a downgrade, don't change
                            return a;
                        }

                        if (Boolean.TRUE.equals(preserveVersionDeclarations) && acc.springImportVariables.contains(varName)) {
                            reportSkippedSpringProperty(executionContext, getCursor(), acc, varName, currentVersion, selectedVersion);
                            reportUnverifiedSpringManagement(executionContext, sourcePath(getCursor()));
                            return a;
                        }

                        String quote = l.getValueSource() == null ? "\"" : l.getValueSource().substring(0, 1);
                        return a.withAssignment(l.withValue(selectedVersion).withValueSource(quote + selectedVersion + quote));
                    }
                }.visitNonNull(m, ctx, getCursor().getParentTreeCursor());
            } else if ("ext".equals(m.getSimpleName())) {
                return m.withArguments(ListUtils.map(m.getArguments(), arg -> (Expression) new JavaIsoVisitor<ExecutionContext>() {
                    @Override
                    public J.Assignment visitAssignment(J.Assignment assignment, ExecutionContext executionContext) {
                        if (assignment.getVariable() instanceof J.Identifier && acc.versionPropNameToGA.containsKey(((J.Identifier) assignment.getVariable()).getSimpleName())) {
                            acc.variableNames
                                    .computeIfAbsent(((J.Identifier) assignment.getVariable()).getSimpleName(), it -> acc.versionPropNameToGA.get(((J.Identifier) assignment.getVariable()).getSimpleName()));
                        }
                        return super.visitAssignment(assignment, executionContext);
                    }
                }.visitNonNull(arg, ctx)));
            }
            return m;
        }

        /**
         * Updates a dependency and returns the transformed GradleDependency.
         */
        private J.MethodInvocation updateDependency(GradleDependency dependency, ExecutionContext ctx) {
            // Get the current version and coordinates
            String currentVersion = dependency.getDeclaredVersion();
            String declaredGroupId = dependency.getDeclaredGroupId();
            String declaredArtifactId = dependency.getDeclaredArtifactId();

            if (declaredGroupId == null || declaredArtifactId == null) {
                return dependency.getTree();
            }

            // Check if we have a new version for this dependency
            Object scanResult = acc.gaToNewVersion.get(new GroupArtifact(declaredGroupId, declaredArtifactId));
            if (scanResult instanceof Exception) {
                // Can't mark warning on a synthetic tree, so just return unchanged
                return dependency.getTree();
            }

            // Handle variable references
            String versionVariable = dependency.getVersionVariable();
            if (versionVariable != null) {
                String safeVersion = safeUpdatedVersion(versionVariable, dependencyMatcher, acc, gradleProject, ctx);
                if (safeVersion != null) {
                    // Leave the call site alone. The applying owner visitor reports an edit if it changes source.
                    if (safeVersion.equals(dependency.getGav().getVersion())) {
                        reportDependency(ctx, dependency, safeVersion, safeVersion, "unchanged", "version already selected");
                    }
                    return dependency.getTree();
                }
                // The variable is shared with another dependency that this upgrade does not target,
                // or the new version does not resolve uniformly across all sharers. Detach this
                // call site to a literal version so its neighbours stay on a working version.
                if (scanResult instanceof String) {
                    if (Boolean.TRUE.equals(preserveVersionDeclarations)) {
                        reportDependency(ctx, dependency, dependency.getGav().getVersion(), (String) scanResult,
                                "skipped", "preserving a shared version reference");
                        return skipVersionUpgrade(dependency);
                    }
                    J.MethodInvocation updated = dependency.withDeclaredVersion((String) scanResult).getTree();
                    boolean changed = updated != dependency.getTree();
                    reportDependency(ctx, dependency, dependency.getGav().getVersion(), (String) scanResult,
                            changed ? "changed" : "skipped",
                            changed ? "version detached from shared or unavailable property" : "property reference could not be edited");
                    return trackVersionUpgrade(dependency, updated, (String) scanResult);
                }
                String resolvedVersion = dependency.getGav().getVersion();
                reportDependency(ctx, dependency, resolvedVersion, null, resolvedVersion == null ? "skipped" : "unchanged",
                        resolvedVersion == null ? "version property could not be resolved" : "no newer matching version");
                return skipVersionUpgrade(dependency);
            }

            // If version starts with $, it's a variable reference we can't handle directly
            if (currentVersion != null && currentVersion.startsWith("$")) {
                reportDependency(ctx, dependency, dependency.getGav().getVersion(), null, "skipped", "unsupported version expression");
                return skipVersionUpgrade(dependency);
            }

            // Select the new version
            GradleProject resolvingProject = gradleProject;
            String block = enclosingProjectsBlock(dependency.getCursor());
            if (resolvingProject != null && block != null && ":".equals(resolvingProject.getPath())) {
                resolvingProject = resolvingProject.withMavenRepositories(
                        projectsBlockRepositories(resolvingProject.getMavenRepositories(), block, acc));
            }
            String selectedVersion;
            try {
                String configName = dependency.getConfigurationName();

                if (currentVersion == null) {
                    if (Boolean.TRUE.equals(preserveVersionDeclarations)) {
                        reportDependency(ctx, dependency, dependency.getVersion(), scanResult instanceof String ? (String) scanResult : null,
                                "skipped", "preserving a versionless declaration");
                        return skipVersionUpgrade(dependency);
                    }
                    GroupArtifact ga = new GroupArtifact(declaredGroupId, declaredArtifactId);
                    if (dependency.isPlatform()) {
                        selectedVersion = new DependencyVersionSelector(metadataFailures, resolvingProject, null)
                                .select(ga, configName, newVersion, versionPattern, ctx);
                    } else {
                        // A version the build never declares is ours to pin only when a platform supplies it.
                        // One supplied by a constraint belongs to UpgradeTransitiveDependencyVersion.
                        if (Boolean.FALSE.equals(overrideManagedVersion)) {
                            reportDependency(ctx, dependency, dependency.getVersion(), scanResult instanceof String ? (String) scanResult : null,
                                    "skipped", "managed version override disabled");
                            return skipVersionUpgrade(dependency);
                        }
                        String managedVersion = platformManagedVersion(ga, configName, ctx);
                        if (managedVersion == null) {
                            reportDependency(ctx, dependency, dependency.getGav().getVersion(), null,
                                    "skipped", "no editable version or managing platform");
                            return skipVersionUpgrade(dependency);
                        }
                        currentVersion = Boolean.TRUE.equals(overrideManagedVersion) ? dependency.getVersion() : managedVersion;
                        GroupArtifactVersion gav = new GroupArtifactVersion(declaredGroupId, declaredArtifactId, currentVersion);
                        selectedVersion = new DependencyVersionSelector(metadataFailures, resolvingProject, null)
                                .select(gav, configName, newVersion, versionPattern, ctx);
                        if (managedVersion.equals(selectedVersion)) {
                            reportDependency(ctx, dependency, currentVersion, selectedVersion, "unchanged", "platform already supplies the selected version");
                            return skipVersionUpgrade(dependency);
                        }
                    }
                } else {
                    GroupArtifactVersion gav = new GroupArtifactVersion(declaredGroupId, declaredArtifactId, currentVersion);
                    selectedVersion = new DependencyVersionSelector(metadataFailures, resolvingProject, null)
                            .select(gav, configName, newVersion, versionPattern, ctx);
                }

                if (selectedVersion == null || (currentVersion != null && currentVersion.equals(selectedVersion))) {
                    reportDependency(ctx, dependency, currentVersion, selectedVersion, "unchanged", "no newer matching version");
                    return skipVersionUpgrade(dependency);
                }
            } catch (MavenDownloadingException e) {
                reportDependency(ctx, dependency, currentVersion, null, "failed", "metadata lookup failed");
                return skipVersionUpgrade(dependency);
            }

            if (Boolean.TRUE.equals(preserveVersionDeclarations)) {
                if (dependency.isPlatform() && (resolvingProject == null ||
                        !preservesPlatformManagement(dependency, selectedVersion, resolvingProject, ctx))) {
                    reportDependency(ctx, dependency, currentVersion, selectedVersion, "skipped", "platform upgrade would require a version declaration");
                    return skipVersionUpgrade(dependency);
                }
                J.MethodInvocation updated = dependency.withDeclaredVersion(selectedVersion).getTree();
                reportDependency(ctx, dependency, currentVersion, selectedVersion, updated == dependency.getTree() ? "skipped" : "changed",
                        updated == dependency.getTree() ? "version declaration could not be edited" : "version edited");
                return trackVersionUpgrade(dependency, updated, selectedVersion);
            }

            try {
                if (resolvingProject != null && dependency.isPlatform()) {
                    MavenPomDownloader mpd = new MavenPomDownloader(ctx);
                    Set<GroupArtifact> requested = resolvingProject.getConfigurations().stream()
                            .flatMap(conf -> conf.getRequested().stream())
                            .map(Dependency::getGav)
                            .map(GroupArtifactVersion::asGroupArtifact)
                            .collect(toSet());
                    List<GroupArtifact> oldPlatformManaged = mpd.download(dependency.getGav(), null, null, resolvingProject.getMavenRepositories()).getDependencyManagement().stream()
                            .map(md -> new GroupArtifact(md.getGroupId(), md.getArtifactId()))
                            .filter(requested::contains)
                            .collect(toList());
                    List<GroupArtifact> newPlatformManaged = mpd.download(dependency.getGav().withVersion(selectedVersion), null, null, resolvingProject.getMavenRepositories()).getDependencyManagement().stream()
                            .map(md -> new GroupArtifact(md.getGroupId(), md.getArtifactId()))
                            .filter(requested::contains)
                            .collect(toList());

                    noLongerManaged = new ArrayList<>(oldPlatformManaged);
                    noLongerManaged.removeAll(newPlatformManaged);

                    newlyManaged = new ArrayList<>(newPlatformManaged);
                    newlyManaged.removeAll(oldPlatformManaged);

                }
            } catch (MavenDownloadingException ignored) {
                // If we can't download the POM, we can still just upgrade the dependency version.
            }

            J.MethodInvocation updated = dependency.withDeclaredVersion(selectedVersion).getTree();
            boolean changed = updated != dependency.getTree();
            reportDependency(ctx, dependency, currentVersion, selectedVersion, changed ? "changed" : "skipped",
                    changed ? "version edited" : "dependency declaration could not be edited");
            return trackVersionUpgrade(dependency, updated, selectedVersion);
        }

        private J.MethodInvocation alignPin(GradleDependency dependency, ExecutionContext ctx) {
            String current = dependency.getDeclaredVersion();
            if (dependency.isPlatform() || dependency.getVersionVariable() != null ||
                    current == null || !Semver.isVersion(current) || current.contains("+")) {
                reportDependency(ctx, dependency, current, null, "skipped", "BOM alignment requires a direct literal pin");
                return skipVersionUpgrade(dependency);
            }
            if (GradleBomPinAlignment.hasVersionBlock(dependency)) {
                reportDependency(ctx, dependency, current, null, "skipped", "BOM alignment does not rewrite rich version declarations");
                return skipVersionUpgrade(dependency);
            }
            GradleProject project = gradleProject;
            if (project == null || enclosingProjectsBlock(dependency.getCursor()) != null) {
                reportDependency(ctx, dependency, current, null, "skipped", "no single Gradle project model for BOM alignment");
                return skipVersionUpgrade(dependency);
            }
            String configuration = dependency.getConfigurationName();
            Dependency requested = dependency.getResolvedDependency().getRequested();
            String floor;
            try {
                floor = GradleBomPinAlignment.managedVersion(project, configuration, requested, ctx);
            } catch (MavenDownloadingException e) {
                reportDependency(ctx, dependency, current, null, "skipped", "could not resolve BOM management");
                return skipVersionUpgrade(dependency);
            }
            if (floor == null) {
                reportDependency(ctx, dependency, current, null, "skipped", "no unambiguous BOM version");
                return skipVersionUpgrade(dependency);
            }
            String target = floor;
            try {
                String selected = new DependencyVersionSelector(metadataFailures, project, null)
                        .select(requested.getGav().withVersion(current), configuration, newVersion, versionPattern, ctx);
                if (selected != null && new Version(selected).compareTo(new Version(floor)) > 0) {
                    target = selected;
                }
            } catch (MavenDownloadingException e) {
                // The resolved BOM still establishes a usable floor.
            }
            if (new Version(target).compareTo(new Version(current)) <= 0) {
                reportDependency(ctx, dependency, current, null, "unchanged", "pin already meets the BOM floor");
                return skipVersionUpgrade(dependency);
            }
            J.MethodInvocation updated = dependency.withDeclaredVersion(target).getTree();
            if (updated == dependency.getTree()) {
                reportDependency(ctx, dependency, current, target, "skipped", "literal pin could not be edited");
                return skipVersionUpgrade(dependency);
            }
            recordRequestVersion(dependency, current, target);
            reportDependency(ctx, dependency, current, target, "changed",
                    floor.equals(target) ? "raised literal pin to the BOM version" : "selected upgrade exceeds the BOM floor");
            return updated;
        }

        private void reportDependency(ExecutionContext ctx, GradleDependency dependency, @Nullable String current,
                                      @Nullable String target, String outcome, String reason) {
            String variable = dependency.getVersionVariable();
            String owner = dependency.isPlatform() ? "BOM" :
                    variable != null ? acc.gradlePropertiesKeys.contains(variable) ? "gradle.properties" : "property" :
                    dependency.getDeclaredVersion() == null ? "managed" : "literal";
            String group = dependency.getGroupId();
            String artifact = dependency.getArtifactId();
            if (group != null && artifact != null) {
                report(ctx, sourcePath(dependency.getCursor()), new GroupArtifact(group, artifact), current, target, owner, outcome, reason);
            }
        }

        private boolean trackOrdinaryRequests() {
            return Boolean.TRUE.equals(preserveVersionDeclarations) || Boolean.FALSE.equals(overrideManagedVersion);
        }

        private J.MethodInvocation skipVersionUpgrade(GradleDependency dependency) {
            if (trackOrdinaryRequests() || Boolean.TRUE.equals(raisePinsToBom)) {
                String version = dependency.getDeclaredVersion();
                if (dependency.getVersionVariable() != null && gradleProject != null) {
                    GradleDependencyConfiguration configuration = gradleProject.getConfiguration(dependency.getConfigurationName());
                    Dependency requested = configuration == null ? null :
                            configuration.findRequestedDependency(dependency.getGroupId(), dependency.getArtifactId());
                    version = requested == null ? dependency.getVersion() : requested.getVersion();
                }
                recordRequestVersion(dependency, version, version);
            }
            return dependency.getTree();
        }

        private J.MethodInvocation trackVersionUpgrade(GradleDependency dependency, J.MethodInvocation updated, String target) {
            if (updated == dependency.getTree()) {
                return skipVersionUpgrade(dependency);
            }
            if (trackOrdinaryRequests()) {
                String version = dependency.getVersionVariable() == null ? dependency.getDeclaredVersion() : dependency.getVersion();
                recordRequestVersion(dependency, version, target);
            }
            return updated;
        }

        private void recordRequestVersion(GradleDependency dependency, @Nullable String version, @Nullable String target) {
            GroupArtifactVersion request = new GroupArtifactVersion(dependency.getGroupId(), dependency.getArtifactId(), version);
            requestedVersions.computeIfAbsent(dependency.getConfigurationName(), key -> new HashMap<>())
                    .computeIfAbsent(request, key -> new LinkedHashSet<>()).add(target);
        }

        private GradleDependencyConfiguration applyRequestedVersions(GradleDependencyConfiguration configuration,
                                                                      List<GroupArtifactVersion> fallback,
                                                                      List<MavenRepository> repositories, ExecutionContext ctx) {
            if (!trackOrdinaryRequests() && requestedVersions.isEmpty()) {
                return configuration.upgradeDirectDependencies(fallback, repositories, ctx);
            }
            // Requested dependencies are flattened in each configuration. Retain both outcomes when identical
            // requests in separate parents have diverged, including the original request when one was skipped.
            Map<GroupArtifactVersion, Set<@Nullable String>> inherited = new HashMap<>();
            List<GradleDependencyConfiguration> ancestors = configuration.allExtendsFrom();
            ancestors.add(configuration);
            for (GradleDependencyConfiguration ancestor : ancestors) {
                requestedVersions.getOrDefault(ancestor.getName(), emptyMap()).forEach((request, targets) ->
                        inherited.computeIfAbsent(request, key -> new LinkedHashSet<>()).addAll(targets));
            }
            List<Dependency> requested = configuration.getRequested();
            List<Dependency> updated = new ArrayList<>(requested.size());
            Set<GroupArtifact> edited = new HashSet<>();
            for (Dependency dependency : requested) {
                GroupArtifactVersion gav = dependency.getGav();
                Set<@Nullable String> targets = inherited.get(gav);
                if (targets == null) {
                    String target = gav.getVersion();
                    // A versionless request can gain a pin only through a recorded source edit.
                    if (trackOrdinaryRequests() && target == null) {
                        updated.add(dependency);
                        continue;
                    }
                    for (GroupArtifactVersion upgrade : fallback) {
                        if (gav.asGroupArtifact().equals(upgrade.asGroupArtifact())) {
                            target = Semver.max(target, upgrade.getVersion());
                        }
                    }
                    if (!Objects.equals(target, gav.getVersion())) {
                        updated.add(dependency.withGav(gav.withVersion(target)));
                    } else {
                        updated.add(dependency);
                    }
                    continue;
                }
                for (String target : targets) {
                    if (Objects.equals(gav.getVersion(), target)) {
                        updated.add(dependency);
                    } else {
                        updated.add(dependency.withGav(gav.withVersion(target)));
                        edited.add(gav.asGroupArtifact());
                    }
                }
            }
            if (updated.equals(requested)) {
                return configuration;
            }
            Set<GroupArtifact> seen = new HashSet<>();
            Set<GroupArtifact> conflicts = new HashSet<>();
            for (Dependency dependency : updated) {
                GroupArtifact ga = dependency.getGav().asGroupArtifact();
                if (edited.contains(ga) && !seen.add(ga)) {
                    conflicts.add(ga);
                }
            }
            GradleDependencyConfiguration result = configuration.withRequested(updated).markForReResolution(repositories, ctx);
            if (conflicts.isEmpty()) {
                return result;
            }
            // Only competing edited requests need eager resolution. Keep requests intact and select one
            // resolved direct version through existing marker APIs, including on an older bundle host.
            List<ResolvedDependency> selected = new ArrayList<>();
            Map<List<@Nullable String>, Integer> positions = new HashMap<>();
            for (ResolvedDependency dependency : result.getDirectResolved()) {
                if (!conflicts.contains(dependency.getGav().asGroupArtifact())) {
                    selected.add(dependency);
                    continue;
                }
                List<@Nullable String> key = Arrays.asList(dependency.getGroupId(), dependency.getArtifactId(),
                        dependency.getType(), dependency.getClassifier());
                Integer position = positions.putIfAbsent(key, selected.size());
                if (position == null) {
                    selected.add(dependency);
                } else {
                    ResolvedDependency previous = selected.get(position);
                    if (Semver.isVersion(previous.getVersion()) && Semver.isVersion(dependency.getVersion()) &&
                            !Objects.equals(Semver.max(previous.getVersion(), dependency.getVersion()), previous.getVersion())) {
                        selected.set(position, dependency);
                    }
                }
            }
            return result.withDirectResolved(selected);
        }

        private boolean preservesPlatformManagement(GradleDependency platform, String newVersion,
                                                    GradleProject project, ExecutionContext ctx) {
            Set<GroupArtifact> versionless = project.getConfigurations().stream()
                    .flatMap(conf -> conf.getRequested().stream())
                    .filter(dep -> dep.getVersion() == null)
                    .map(dep -> dep.getGav().asGroupArtifact())
                    .collect(toSet());
            if (versionless.isEmpty()) {
                return true;
            }
            MavenPomDownloader downloader = new MavenPomDownloader(ctx);
            GroupArtifactVersion gav = platform.getGav();
            try {
                ResolvedPom oldBom = downloader.download(gav, null, null, project.getMavenRepositories())
                        .resolve(emptyList(), downloader, ctx);
                ResolvedPom newBom = downloader.download(gav.withVersion(newVersion), null, null, project.getMavenRepositories())
                        .resolve(emptyList(), downloader, ctx);
                return versionless.stream().noneMatch(ga ->
                        oldBom.getManagedVersion(ga.getGroupId(), ga.getArtifactId(), null, null) != null &&
                        newBom.getManagedVersion(ga.getGroupId(), ga.getArtifactId(), null, null) == null);
            } catch (MavenDownloadingException ignored) {
                return false;
            }
        }

        private @Nullable String platformManagedVersion(GroupArtifact ga, String configName, ExecutionContext ctx) {
            if (gradleProject == null) {
                return null;
            }
            GradleDependencyConfiguration configuration = gradleProject.getConfiguration(configName);
            if (configuration == null) {
                return null;
            }
            if (Boolean.TRUE.equals(overrideManagedVersion)) {
                List<GradleDependencyConfiguration> configurations = new ArrayList<>(configuration.allExtendsFrom());
                configurations.add(0, configuration);
                if (configurations.stream().flatMap(conf -> conf.getRequested().stream())
                        .anyMatch(dep -> dep.findAttribute(Category.class).orElse(null) == Category.ENFORCED_PLATFORM)) {
                    return null;
                }
                for (GradleDependencyConfiguration inherited : configurations) {
                    String managed = platformManagedVersion(inherited, ga, ctx);
                    if (managed != null) {
                        return managed;
                    }
                }
                return null;
            }
            return platformManagedVersion(configuration, ga, ctx);
        }

        private @Nullable String platformManagedVersion(GradleDependencyConfiguration configuration, GroupArtifact ga,
                                                         ExecutionContext ctx) {
            return configuration.getPlatformManagedVersion(ga, requireNonNull(gradleProject).getMavenRepositories(), ctx, bomGa -> {
                Object upgradedBomVersion = acc.gaToNewVersion.get(bomGa);
                if (upgradedBomVersion instanceof String) {
                    return (String) upgradedBomVersion;
                }
                return null;
            });
        }

        private boolean preservesSpringProperty(JavaSourceFile source, String property, String selected, ExecutionContext ctx) {
            boolean override = gradleProject != null && acc.bomPropertiesPerModule
                    .getOrDefault(getGradleProjectKey(gradleProject), emptySet()).contains(property);
            if (!override && !acc.springImportVariables.contains(property)) {
                return true;
            }
            Map<GroupArtifact, GroupArtifactVersion> replacements = new LinkedHashMap<>();
            boolean[] sharedImport = {false};
            new SpringDependencyManagementPluginEntry.Matcher().<ExecutionContext>asVisitor((entry, unused) -> {
                if ("mavenBom".equals(entry.getTree().getSimpleName()) && property.equals(entry.getVersionVariable())) {
                    sharedImport[0] |= enclosingProjectsBlock(entry.getCursor()) != null;
                    for (String artifact : entry.getArtifacts()) {
                        replacements.put(new GroupArtifact(entry.getGroup(), artifact), new GroupArtifactVersion(entry.getGroup(), artifact, selected));
                    }
                }
                return entry.getTree();
            }).visit(source, ctx);
            if (gradleProject == null || sharedImport[0] || replacements.isEmpty() && !override) {
                reportUnverifiedSpringManagement(ctx, source.getSourcePath().toString());
                return false;
            }
            return preservesSpringEdits(source, replacements,
                    override ? singletonMap(property, selected) : emptyMap(), ctx);
        }

        private boolean preservesSpringEdits(JavaSourceFile source, Map<GroupArtifact, GroupArtifactVersion> imports,
                                             Map<String, String> properties, ExecutionContext ctx) {
            if (gradleProject == null) {
                return false;
            }
            Map<GroupArtifact, GroupArtifactVersion> proposedImports = new LinkedHashMap<>(acceptedSpringImports);
            proposedImports.putAll(imports);
            Map<String, String> proposedProperties = new LinkedHashMap<>(acceptedSpringProperties);
            proposedProperties.putAll(properties);
            if (!new SpringBomDiagnostics(managementDiagnostics, dependencyMatcher, scope).preservesManagement(
                    source, gradleProject, proposedImports, proposedProperties, ctx)) {
                return false;
            }
            acceptedSpringImports.putAll(imports);
            acceptedSpringProperties.putAll(properties);
            return true;
        }

        /**
         * Updates a BOM entry with a literal version and returns the transformed method invocation.
         */
        private J.MethodInvocation updateBomEntry(SpringDependencyManagementPluginEntry bomEntry, ExecutionContext ctx) {
            String entryGroup = bomEntry.getGroup();

            for (String entryArtifact : bomEntry.getArtifacts()) {
                GroupArtifact ga = new GroupArtifact(entryGroup, entryArtifact);
                Object scanResult = acc.gaToNewVersion.get(ga);

                boolean matched = dependencyMatcher.matches(entryGroup, entryArtifact);
                String owner = "mavenBom".equals(bomEntry.getTree().getSimpleName()) ? "BOM" : "literal";
                String sourcePath = sourcePath(bomEntry.getCursor());
                if (scanResult instanceof Exception) {
                    if (matched) {
                        report(ctx, sourcePath, ga, bomEntry.getVersion(), null, owner, "failed", "metadata lookup failed");
                    }
                    return Markup.warn(bomEntry.getTree(), (Exception) scanResult);
                }

                if (scanResult instanceof String) {
                    String selectedVersion = (String) scanResult;
                    if (Boolean.TRUE.equals(preserveVersionDeclarations) && "BOM".equals(owner) &&
                        !Objects.equals(bomEntry.getVersion(), selectedVersion)) {
                        boolean shared = gradleProject == null || enclosingProjectsBlock(bomEntry.getCursor()) != null;
                        if (shared) {
                            reportUnverifiedSpringManagement(ctx, sourcePath);
                        }
                        if (shared || !preservesSpringEdits(bomEntry.getCursor().firstEnclosingOrThrow(JavaSourceFile.class),
                                singletonMap(ga, new GroupArtifactVersion(entryGroup, entryArtifact, selectedVersion)), emptyMap(), ctx)) {
                            report(ctx, sourcePath, ga, bomEntry.getVersion(), selectedVersion, owner, "skipped",
                                    "could not preserve management of versionless dependencies");
                            return bomEntry.getTree();
                        }
                    }
                    SpringDependencyManagementPluginEntry updated = bomEntry.withGroupArtifactVersion(
                            dependencyMatcher,
                            null,  // don't change group
                            null,  // don't change artifact
                            selectedVersion,
                            versionPattern,
                            metadataFailures,
                            ctx
                    );

                    if (updated != null) {
                        boolean changed = updated.getTree() != bomEntry.getTree();
                        if (matched) {
                            report(ctx, sourcePath, ga, bomEntry.getVersion(), selectedVersion, owner,
                                    changed ? "changed" : "unchanged", changed ? "version edited" : "version already set");
                        }
                        return updated.getTree();
                    }
                    if (matched) {
                        report(ctx, sourcePath, ga, bomEntry.getVersion(), selectedVersion, owner, "skipped", "BOM entry could not be edited");
                    }
                } else if (matched) {
                    report(ctx, sourcePath, ga, bomEntry.getVersion(), null, owner, "unchanged", "no newer matching version");
                }
            }

            return bomEntry.getTree();
        }
    }


    private static String sourcePath(Cursor cursor) {
        return cursor.firstEnclosingOrThrow(SourceFile.class).getSourcePath().toString();
    }

    private void reportUnverifiedSpringManagement(ExecutionContext ctx, String path) {
        managementDiagnostics.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, null,
                DependencyManagementDiagnostics.Reason.SPRING_BOM_MANAGEMENT_UNKNOWN, null, null, null, null,
                "Spring BOM upgrade skipped because management could not be verified in all consuming projects."));
    }

    private void reportSkippedSpringProperty(ExecutionContext ctx, Cursor cursor, DependencyVersionState acc, String property,
                                             String current, String selected) {
        for (GroupArtifact ga : acc.variableNames.getOrDefault(property, emptyMap()).keySet()) {
            if (new DependencyMatcher(groupId, artifactId, null).matches(ga.getGroupId(), ga.getArtifactId())) {
                report(ctx, sourcePath(cursor), ga, current, selected, "BOM", "skipped",
                        "could not preserve management of versionless dependencies");
            }
        }
    }

    private void reportOwnerEdit(ExecutionContext ctx, Cursor cursor, DependencyMatcher matcher,
                                 DependencyVersionState acc, String variable, @Nullable String current,
                                 String target, String owner) {
        if (ctx.getCycle() > 1) {
            return;
        }
        Set<GroupArtifact> coordinates = new LinkedHashSet<>(acc.variableNames.getOrDefault(variable, emptyMap()).keySet());
        coordinates.addAll(acc.versionPropNameToGA.getOrDefault(variable, emptyMap()).keySet());
        for (GroupArtifact ga : coordinates) {
            if (matcher.matches(ga.getGroupId(), ga.getArtifactId())) {
                report(ctx, sourcePath(cursor), ga, current, target, owner, "changed", "version edited");
            }
        }
    }

    private void report(ExecutionContext ctx, String path, GroupArtifact ga, @Nullable String current,
                        @Nullable String target, String owner, String outcome, String reason) {
        dependencyVersionDecisions.insertRow(ctx, new DependencyVersionDecisions.Row(path, ga.getGroupId(),
                ga.getArtifactId(), StringUtils.isBlank(newVersion) ? "latest.release" : newVersion,
                current, target, owner, outcome, reason));
    }

    static String getGradleProjectKey(GradleProject project) {
        if (StringUtils.isBlank(project.getGroup())) {
            return project.getName();
        }
        if (":".equals(project.getPath())) {
            return project.getGroup();
        }
        return project.getGroup() + project.getPath().replace(":", ".");
    }
}
