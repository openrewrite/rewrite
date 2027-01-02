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

import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.internal.AddDependencyVisitor;
import org.openrewrite.gradle.internal.AffixedVersion;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.PinnedVersion;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.RequestedVersion;
import org.openrewrite.gradle.internal.SharedVersions;
import org.openrewrite.gradle.internal.SpringBomProperty;
import org.openrewrite.gradle.internal.SpringManagedVersions;
import org.openrewrite.gradle.internal.ToolVersion;
import org.openrewrite.gradle.internal.RecordedVersions;
import org.openrewrite.gradle.internal.VersionRead;
import org.openrewrite.gradle.internal.plugins.AppliedPlugins;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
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
import org.openrewrite.java.tree.JContainer;
import org.openrewrite.java.tree.JRightPadded;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.Space;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.marker.Markers;
import org.openrewrite.marker.Markup;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.ApplicableFiles;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.*;
import org.openrewrite.properties.PropertiesVisitor;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static java.util.Arrays.asList;
import static java.util.Collections.*;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toCollection;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;
import static org.openrewrite.Tree.randomId;

@Value
@EqualsAndHashCode(callSuper = false)
public class UpgradeDependencyVersion extends ScanningRecipe<UpgradeDependencyVersion.DependencyVersionState> {
    private static final String GRADLE_PROPERTIES_FILE_NAME = "gradle.properties";

    @EqualsAndHashCode.Exclude
    MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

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
            "in a version catalog, in a `constraints` block, and as the `toolVersion` of a plugin such as `checkstyle`.";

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
         * The build files of projects that resolve a targeted dependency directly, whether or not a script declares it.
         */
        Set<Path> resolvesTarget = new HashSet<>();

        /**
         * The value is either a String representing the resolved version
         * or a MavenDownloadingException representing an error during resolution.
         */
        Map<GroupArtifact, @Nullable Object> gaToNewVersion = new HashMap<>();

        /**
         * What the scan found that may need a version. Each is looked up the first time an edit asks for it.
         */
        Map<GroupArtifact, List<Lookup>> lookups = new LinkedHashMap<>();

        Map<String, Map<GroupArtifact, Set<String>>> configurationPerGAPerModule = new HashMap<>();

        /**
         * Whether a version is published for every untargeted dependency sharing a variable, by the variable's name
         * and then the version.
         */
        Map<String, Map<String, Boolean>> publishedForNeighbours = new HashMap<>();

        /**
         * Every dependency declaration of the build's scripts.
         */
        Map<GroupArtifact, Set<Declaration>> declarations = new HashMap<>();

        /**
         * The declarations whose version is a variable with text around it, by the variable's name.
         */
        Map<String, Set<Declaration>> affixedDeclarations = new HashMap<>();

        /**
         * The values each version variable is given in {@code gradle.properties} files and scripts.
         */
        Map<String, Set<String>> variableValues = new HashMap<>();

        /**
         * The libraries of the build's version catalogs.
         */
        Set<CatalogLibrary> catalogLibraries = new LinkedHashSet<>();

        /**
         * The tools that scripts give a {@code toolVersion}.
         */
        Set<CatalogLibrary> tools = new LinkedHashSet<>();

        /**
         * The versions that {@code force} and {@code eachDependency} rules give dependencies.
         */
        Set<CatalogLibrary> pins = new LinkedHashSet<>();

        /**
         * By the version a rule gives several dependencies, those that only move together.
         */
        Map<String, Set<Set<GroupArtifact>>> pinnedTogether = new HashMap<>();

        /**
         * What each variable is set from, when that is another variable.
         */
        Map<String, Set<String>> variableAliases = new HashMap<>();

        /**
         * The libraries that take their version from each version of a catalog file, named as scripts read it.
         */
        Map<String, Set<GroupArtifact>> catalogVersionLibraries = new HashMap<>();

        /**
         * The catalog versions that plugins use. This recipe doesn't upgrade plugins, so it leaves them as they are.
         */
        Set<String> catalogVersionsOfPlugins = new HashSet<>();

        /**
         * Where the markers of the build's projects say versions come from.
         */
        RecordedVersions recorded = new RecordedVersions();
        AppliedPlugins.Classpaths classpaths = new AppliedPlugins.Classpaths();

        SharedVersions shared = new SharedVersions();

        /**
         * Files that hold a catalog if a marker says so, as their names don't.
         */
        List<ScannedCatalog> possibleCatalogs = new ArrayList<>();

        AtomicBoolean recordedVersionsUsed = new AtomicBoolean();

        /**
         * The name of the property or catalog version behind each variable that no scanned file gives a value.
         */
        Map<String, String> variableSources = new HashMap<>();

        /**
         * By build file, the dependencies that only a marker traces to their version.
         */
        Map<Path, Set<GroupArtifact>> onlyRecorded = new HashMap<>();

        /**
         * The variables that something uses in a way the scan can't follow, so they stay as they are.
         */
        Set<String> untraceableVariables = new HashSet<>();

        /**
         * The version selected for a declaration or catalog library whose own file isn't being visited.
         */
        Map<Object, Optional<String>> selectedElsewhere = new HashMap<>();

        /**
         * The version that dependencies sharing one all move to, by their current version and what they are.
         */
        Map<List<Object>, Optional<String>> selectedTogether = new HashMap<>();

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
         * Dependencies declared in a root {@code subprojects} or {@code allprojects} block, looked up once the
         * repositories of every subproject are known.
         */
        Map<GroupArtifact, ProjectsBlockDependency> projectsBlockDependencies = new LinkedHashMap<>();

        /**
         * What each dependency governed by a BOM property shares that property with.
         */
        Map<GroupArtifact, Set<GroupArtifact>> governedTogether = new HashMap<>();

        /**
         * Whether each dependency is left to a later recipe.
         */
        Map<GroupArtifact, Boolean> superseded = new HashMap<>();

        String source(String variable) {
            return variableSources.getOrDefault(variable, variable);
        }

        boolean isAlwaysVersioned(GroupArtifact ga) {
            return lookups.getOrDefault(ga, emptyList()).stream().anyMatch(lookup ->
                    !lookup.isVersionless() && lookup.getCurrentVersion() != null);
        }
    }

    @Value
    static class Lookup {
        /**
         * From the recipe that scanned, as recipes with different versions can share the state.
         */
        VersionSelector versions;

        @Nullable
        String currentVersion;

        @Nullable
        List<MavenRepository> repositories;

        /**
         * A declaration without a version only counts if there is something newer than what it resolves to.
         */
        boolean versionless;
    }

    @Value
    static class Declaration {
        /**
         * The build file declaring it for its own project, or null when it can apply to other projects, as in a root
         * {@code subprojects} block or a script that is applied.
         */
        @Nullable
        Path buildFile;

        @Nullable
        String projectPath;

        @Nullable
        String projectsBlock;

        String configurationName;
        boolean constraint;
        GroupArtifact ga;

        /**
         * The version when it is written at the declaration itself.
         */
        @Nullable
        String version;

        @Nullable
        String versionVariable;

        /**
         * The version when it is a variable with text around it, which {@code versionVariable} leaves out.
         */
        @Nullable
        AffixedVersion affixedVersion;

        @Nullable
        ProjectRepositories repositories;
    }

    @Value
    static class CatalogLibrary {
        GroupArtifact ga;

        @Nullable
        String version;

        @Nullable
        String versionVariable;

        /**
         * The catalog version it refers to, named as scripts read it.
         */
        @Nullable
        String catalogVersion;
    }

    @Value
    static class ScannedCatalog {
        Path file;

        /**
         * The value of each version, named as scripts read it.
         */
        Map<String, String> versions = new LinkedHashMap<>();
        Set<CatalogLibrary> libraries = new LinkedHashSet<>();
        Map<String, Set<GroupArtifact>> librariesByVersion = new HashMap<>();
        Set<String> versionsOfPlugins = new HashSet<>();

        static ScannedCatalog of(VersionCatalog catalog) {
            ScannedCatalog scanned = new ScannedCatalog(catalog.getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath());
            Map<String, String> declarations = catalog.getVersionDeclarations();
            Map<String, String> declarationVariables = catalog.getVersionDeclarationVariables();
            for (Map.Entry<String, String> declared : declarations.entrySet()) {
                String name = catalogVersion(catalog, declared.getKey());
                if (name != null) {
                    scanned.versions.put(name, declared.getValue());
                }
            }
            catalog.getLibraryVersions().forEach((ga, library) -> {
                String name = catalogVersion(catalog, library.getVersionRef());
                scanned.libraries.add(new CatalogLibrary(ga, library.getResolvedVersion(declarations),
                        ExtraProperty.Matcher.referenceName(library.getResolvedVersionVariable(declarationVariables)), name));
                if (name != null) {
                    scanned.librariesByVersion.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(ga);
                }
            });
            for (VersionCatalog.Entry plugin : catalog.getPluginVersions().values()) {
                String name = catalogVersion(catalog, plugin.getVersionRef());
                if (name != null) {
                    scanned.versionsOfPlugins.add(name);
                }
            }
            return scanned;
        }

        void addTo(DependencyVersionState acc) {
            versions.forEach((name, value) -> {
                acc.variableValues.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(value);
                acc.shared.declares(file, name);
            });
            acc.catalogLibraries.addAll(libraries);
            for (CatalogLibrary library : libraries) {
                acc.shared.declaresLibrary(file, library.getGa());
                if (library.getVersionVariable() != null) {
                    acc.shared.libraryUses(library.getGa(), library.getVersionVariable());
                }
            }
            librariesByVersion.forEach((name, gas) -> {
                acc.catalogVersionLibraries.computeIfAbsent(name, k -> new LinkedHashSet<>()).addAll(gas);
                gas.forEach(ga -> acc.shared.libraryUses(ga, name));
            });
            acc.catalogVersionsOfPlugins.addAll(versionsOfPlugins);
        }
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
            public boolean includes(Declaration declaration) {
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

            @Override
            public boolean includesConstraints() {
                return true;
            }
        };

        boolean includes(GradleDependency declaration);

        /**
         * The same for a declaration in a file that isn't being visited.
         */
        boolean includes(Declaration declaration);

        /**
         * Whether the dependency model of this configuration follows the upgrade.
         */
        boolean includesConfiguration(SourceFile buildFile, GradleDependencyConfiguration configuration);

        boolean includesVersionVariable(String name);

        boolean includesCatalogLibrary(GroupArtifact ga);

        default boolean includesConstraints() {
            return false;
        }
    }

    /**
     * Leaves out the versions that modules outside the recipe's preconditions use too. In a file that the preconditions
     * don't apply to, only versions that other files use are left.
     */
    @RequiredArgsConstructor
    private static class SharedVersionScope implements UpgradeScope {
        final UpgradeScope scope;
        final DependencyVersionState acc;

        @Nullable
        Path file;

        @Nullable
        ExecutionContext ctx;

        void visiting(SourceFile sourceFile, ExecutionContext ctx) {
            this.file = sourceFile.getSourcePath();
            this.ctx = ctx;
        }

        /**
         * Whether the recipe can change more of this file than the versions that other files use.
         */
        boolean isApplicable() {
            return file == null || acc.shared.isApplicable(file);
        }

        @Override
        public boolean includes(GradleDependency declaration) {
            return isApplicable() && scope.includes(declaration);
        }

        @Override
        public boolean includes(Declaration declaration) {
            return scope.includes(declaration);
        }

        @Override
        public boolean includesConfiguration(SourceFile buildFile, GradleDependencyConfiguration configuration) {
            return scope.includesConfiguration(buildFile, configuration);
        }

        @Override
        public boolean includesVersionVariable(String name) {
            return scope.includesVersionVariable(name) &&
                    (file == null || ctx == null || acc.shared.includes(file, acc.source(name), ctx));
        }

        @Override
        public boolean includesCatalogLibrary(GroupArtifact ga) {
            return scope.includesCatalogLibrary(ga) &&
                    (file == null || ctx == null || acc.shared.includesLibrary(file, ga, ctx));
        }

        @Override
        public boolean includesConstraints() {
            return scope.includesConstraints();
        }
    }

    @Override
    public DependencyVersionState getInitialValue(ExecutionContext ctx) {
        return new DependencyVersionState();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(DependencyVersionState acc) {
        return Lockfiles.scanner(getScanner(acc, true), () -> getVisitor(acc));
    }

    /**
     * @param certain Whether the upgrade happens whenever the recipe's preconditions hold, so that earlier upgrades can
     *                leave the version to it.
     */
    TreeVisitor<?, ExecutionContext> getScanner(DependencyVersionState acc, boolean certain) {

        //noinspection BooleanMethodIsAlwaysInverted
        JavaVisitor<ExecutionContext> scanGradle = new JavaVisitor<ExecutionContext>() {
            final VersionCatalog.Matcher catalogMatcher = new VersionCatalog.Matcher();

            @Nullable
            GradleProject gradleProject;

            @Nullable
            ProjectRepositories repositories;

            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return (sourceFile instanceof G.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle")) ||
                        (sourceFile instanceof K.CompilationUnit && sourceFile.getSourcePath().toString().endsWith(".gradle.kts"));
            }

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    gradleProject = tree.getMarkers().findFirst(GradleProject.class).orElse(null);
                    repositories = gradleProject == null ? null : ProjectRepositories.of(gradleProject);
                    if (gradleProject != null && (acc.repositories.get() == null || ":".equals(gradleProject.getPath()))) {
                        acc.repositories.set(repositories);
                    }
                    if (gradleProject != null && !":".equals(gradleProject.getPath())) {
                        acc.subprojectRepositories.addAll(gradleProject.getMavenRepositories());
                    }
                    if (gradleProject != null) {
                        if (resolvesTarget(gradleProject)) {
                            acc.resolvesTarget.add(((SourceFile) tree).getSourcePath());
                        }
                        acc.recorded.scan((SourceFile) tree, gradleProject);
                        acc.classpaths.scan((SourceFile) tree, gradleProject);
                        acc.shared.scan((SourceFile) tree, gradleProject);
                    }
                    for (GroupArtifactVersion bom : SpringBomProperty.importedBoms((JavaSourceFile) tree)) {
                        if (!acc.scriptImportedBoms.contains(bom)) {
                            acc.scriptImportedBoms.add(bom);
                        }
                    }
                    acc.declaredExtProperties.addAll(SpringBomProperty.declaredProperties((JavaSourceFile) tree));
                    recordVariableValues((JavaSourceFile) tree, ctx);
                    recordVariableAliases((JavaSourceFile) tree);
                }
                return super.visit(tree, ctx);
            }

            private boolean resolvesTarget(GradleProject project) {
                DependencyMatcher target = new DependencyMatcher(groupId, artifactId, null);
                return project.getConfigurations().stream()
                        .filter(GradleDependencyConfiguration::isCanBeResolved)
                        .flatMap(c -> c.getDirectResolved().stream())
                        .anyMatch(resolved -> target.matches(resolved.getGroupId(), resolved.getArtifactId()));
            }

            private void recordVariableAliases(JavaSourceFile script) {
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable variable, Integer p) {
                        record(variable.getSimpleName(), variable.getInitializer());
                        return super.visitVariable(variable, p);
                    }

                    @Override
                    public J.Assignment visitAssignment(J.Assignment assignment, Integer p) {
                        record(ExtraProperty.Matcher.assignedProperty(getCursor()), assignment.getAssignment());
                        return super.visitAssignment(assignment, p);
                    }

                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, Integer p) {
                        String property = ExtraProperty.Matcher.assignedProperty(getCursor());
                        if (property != null && method.getArguments().size() == 2) {
                            record(property, method.getArguments().get(1));
                        }
                        return super.visitMethodInvocation(method, p);
                    }

                    private void record(@Nullable String variable, @Nullable Expression value) {
                        if (variable == null || value == null) {
                            return;
                        }
                        String read = VersionRead.nameOf(value, getCursor());
                        if (read == null && (value instanceof J.Identifier || value instanceof J.FieldAccess)) {
                            read = ExtraProperty.Matcher.referenceName(value.printTrimmed(getCursor()));
                        }
                        if (read != null && !read.equals(variable)) {
                            acc.variableAliases.computeIfAbsent(variable, k -> new LinkedHashSet<>()).add(read);
                        }
                    }
                }.visit(script, 0);
            }

            private void recordVariableValues(JavaSourceFile script, ExecutionContext ctx) {
                String path = script.getSourcePath().toString();
                boolean settings = path.endsWith("settings.gradle") || path.endsWith("settings.gradle.kts");
                new ExtraProperty.Matcher()
                        .matchVariableDeclarations(true)
                        .qualifiedNames(true)
                        .<ExecutionContext>asVisitor((property, c) -> {
                            recordVariableValue(acc, script, property.getName(), property.getValue(), c);
                            if (settings) {
                                recordVariableValue(acc, script, "gradle." + property.getName(), property.getValue(), c);
                            }
                            return property.getTree();
                        })
                        .visit(script, ctx);
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

                // Resolve the multi-dependency once and apply the recipe's matcher inline. The
                // unfiltered pass also records variable usages for unmatched neighbours so a
                // shared variable backing dependencies the upgrade does not target is detected
                // before we corrupt those neighbours.
                GradleMultiDependency.matcher()
                        .constraints(true)
                        .get(getCursor())
                        .ifPresent(multiDependency -> {
                            DependencyMatcher matcher = new DependencyMatcher(groupId, artifactId, getVersionComparator());
                            multiDependency.forEach(dep -> {
                                trackVariableUsage(dep);
                                recordDeclaration(dep);
                                usesVariable(dep);
                                planDeclaration(dep, ctx);
                                if (matcher.matches(dep.getGroupId(), dep.getArtifactId())) {
                                    scanDependency(dep, ctx);
                                }
                            });
                        });

                new SpringDependencyManagementPluginEntry.Matcher()
                        .get(getCursor())
                        .ifPresent(entry -> scanSpringDependencyManagementEntry(entry, ctx));

                // The trait for these entries doesn't match a version with text around its variable
                if (("dependency".equals(m.getSimpleName()) || "mavenBom".equals(m.getSimpleName())) &&
                        isWithin("dependencyManagement")) {
                    AffixedVersion affixed = AffixedVersion.of(m, getCursor());
                    if (affixed != null && affixed.getGroupArtifact() != null) {
                        recordDeclaration(affixed.getGroupArtifact(), "dependencyManagement", false, null, null, affixed);
                        planDeclaration(affixed.getGroupArtifact(), affixed.getVariable(), ctx);
                        usesVariable(affixed.getVariable());
                    }
                }

                catalogMatcher.get(getCursor()).ifPresent(catalog -> {
                    trackCatalogVariableUsage(catalog);
                    recordCatalogLibraries(acc, catalog, ctx);
                });
                return m;
            }

            @Override
            public @Nullable J postVisit(J tree, ExecutionContext ctx) {
                GradleDependency library = libraryInMap(tree, getCursor());
                if (library != null) {
                    scanLibraryInMap(library, acc.catalogLibraries, ctx);
                }
                GradleDependency forced = forcedModule(tree, getCursor());
                if (forced != null) {
                    usesVariable(forced);
                    scanLibraryInMap(forced, acc.pins, ctx);
                }
                PinnedVersion pinned = PinnedVersion.of(tree, getCursor());
                if (pinned != null) {
                    Set<GroupArtifact> artifacts = pinnedArtifacts(pinned, gradleProject);
                    if (pinned.getVersion() != null && artifacts.size() > 1) {
                        acc.pinnedTogether.computeIfAbsent(pinned.getVersion(), k -> new LinkedHashSet<>()).add(artifacts);
                    }
                    usesVariable(pinned.getVariable());
                    for (GroupArtifact ga : artifacts) {
                        scanLibrary(ga, pinned.getVersion(), pinned.getVariable(), acc.pins, ctx);
                    }
                }
                ToolVersion tool = ToolVersion.of(tree, getCursor());
                if (tool != null) {
                    usesVariable(tool.getVariable());
                    for (GroupArtifact ga : tool.getArtifacts()) {
                        scanLibrary(ga, tool.getVersion(), tool.getVariable(), acc.tools, ctx);
                    }
                }
                return super.postVisit(tree, ctx);
            }

            private void scanLibraryInMap(GradleDependency library, Set<CatalogLibrary> libraries, ExecutionContext ctx) {
                GroupArtifact ga = new GroupArtifact(library.getDeclaredGroupId(), library.getDeclaredArtifactId());
                AffixedVersion affixed = AffixedVersion.of(library.getTree(), library.getCursor());
                if (affixed != null) {
                    recordDeclaration(ga, library.getConfigurationName(), false, null, null, affixed);
                    planDeclaration(ga, affixed.getVariable(), ctx);
                    usesVariable(affixed.getVariable());
                    return;
                }
                String variable = versionVariable(library);
                if (libraries == acc.catalogLibraries) {
                    acc.shared.declaresLibrary(getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath(), ga);
                    if (variable != null) {
                        acc.shared.libraryUses(ga, variable);
                    }
                }
                scanLibrary(ga, variable == null ? library.getDeclaredVersion() : null, variable, libraries, ctx);
            }

            private void scanLibrary(GroupArtifact ga, @Nullable String version, @Nullable String variable,
                                     Set<CatalogLibrary> libraries, ExecutionContext ctx) {
                if (variable == null && !isSingleVersion(version)) {
                    return;
                }
                planDeclaration(ga, variable, ctx);
                libraries.add(new CatalogLibrary(ga, version, variable, null));
                if (variable != null) {
                    acc.variableNames.computeIfAbsent(variable, k -> new HashMap<>()).computeIfAbsent(ga, k -> new HashSet<>());
                }
                if (shouldResolveVersion(ga.getGroupId(), ga.getArtifactId())) {
                    if (variable != null) {
                        acc.versionPropNameToGA.computeIfAbsent(variable, k -> new HashMap<>()).computeIfAbsent(ga, k -> new HashSet<>());
                    }
                    if (!acc.isAlwaysVersioned(ga)) {
                        // An applied script has no repositories of its own
                        acc.lookups.computeIfAbsent(ga, k -> new ArrayList<>())
                                .add(new Lookup(versions(), version, null, false));
                    }
                }
            }

            private void usesVariable(GradleDependency dependency) {
                AffixedVersion affixed = AffixedVersion.of(dependency.getTree(), dependency.getCursor());
                usesVariable(affixed != null ? affixed.getVariable() : versionVariable(dependency));
            }

            private void usesVariable(@Nullable String variable) {
                if (variable != null) {
                    acc.shared.uses(getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath(), variable);
                }
            }

            private void planDeclaration(GradleDependency dependency, ExecutionContext ctx) {
                if (dependency.getGroupId() != null && dependency.getArtifactId() != null) {
                    AffixedVersion affixed = AffixedVersion.of(dependency.getTree(), dependency.getCursor());
                    planDeclaration(new GroupArtifact(dependency.getGroupId(), dependency.getArtifactId()),
                            affixed != null ? affixed.getVariable() : versionVariable(dependency), ctx);
                }
            }

            private void planDeclaration(GroupArtifact ga, @Nullable String variable, ExecutionContext ctx) {
                DependencyPlan plan = DependencyPlan.current(ctx);
                if (plan != null) {
                    SourceFile file = getCursor().firstEnclosingOrThrow(SourceFile.class);
                    plan.declares(file, DependencyPlan.DEPENDENCY, ga, variable);
                    for (String name : acc.recorded.getNames(ga)) {
                        plan.declares(file, DependencyPlan.DEPENDENCY, ga, name);
                    }
                }
            }

            private boolean isWithin(String block) {
                for (Cursor c = getCursor().getParent(); c != null; c = c.getParent()) {
                    if (c.getValue() instanceof J.MethodInvocation && block.equals(((J.MethodInvocation) c.getValue()).getSimpleName())) {
                        return true;
                    }
                }
                return false;
            }

            private void recordDeclaration(GradleDependency dependency) {
                AffixedVersion affixed = AffixedVersion.of(dependency.getTree(), dependency.getCursor());
                String variable = versionVariable(dependency);
                String version = variable == null && affixed == null ? dependency.getDeclaredVersion() : null;
                if (dependency.getGroupId() == null || dependency.getArtifactId() == null ||
                        dependency.getConfigurationName() == null || variable == null && version == null && affixed == null) {
                    return;
                }
                recordDeclaration(new GroupArtifact(dependency.getGroupId(), dependency.getArtifactId()),
                        dependency.getConfigurationName(), dependency.isConstraint(), version, variable, affixed);
            }

            private void recordDeclaration(GroupArtifact ga, String configurationName, boolean constraint,
                                           @Nullable String version, @Nullable String variable, @Nullable AffixedVersion affixed) {
                String block = enclosingProjectsBlock(getCursor());
                // A script that is applied has a marker of no project
                boolean ownProject = block == null && gradleProject != null && !StringUtils.isBlank(gradleProject.getPath());
                Declaration declaration = new Declaration(
                        ownProject ? getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath() : null,
                        gradleProject == null ? null : gradleProject.getPath(),
                        block, configurationName, constraint, ga, version, variable, affixed, repositories);
                acc.declarations.computeIfAbsent(ga, k -> new LinkedHashSet<>()).add(declaration);
                if (affixed != null) {
                    acc.affixedDeclarations.computeIfAbsent(affixed.getVariable(), k -> new LinkedHashSet<>()).add(declaration);
                }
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
                String versionVariableName = versionVariable(gradleDependency);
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
                String entryGroup = entry.getGroup();
                String versionVar = ExtraProperty.Matcher.referenceName(entry.getVersionVariable());
                usesVariable(versionVar);
                for (String artifact : entry.getArtifacts()) {
                    planDeclaration(new GroupArtifact(entryGroup, artifact), versionVar, ctx);
                }
                if (versionVar == null &&
                        !entry.getArtifacts().stream().allMatch(artifact -> shouldResolveVersion(entryGroup, artifact))) {
                    return;
                }
                boolean bom = "mavenBom".equals(entry.getTree().getSimpleName());
                boolean unknownValue = versionVar != null && !bom && !hasManagedVersion(gradleProject, entry);
                for (String entryArtifact : entry.getArtifacts()) {
                    GroupArtifact ga = new GroupArtifact(entryGroup, entryArtifact);
                    boolean targeted = shouldResolveVersion(entryGroup, entryArtifact);
                    if (versionVar != null && (!unknownValue || !targeted)) {
                        acc.variableNames
                                .computeIfAbsent(versionVar, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new HashSet<>())
                                .add("dependencyManagement");
                    }

                    if (unknownValue || !targeted) {
                        continue;
                    }

                    if (versionVar != null) {
                        acc.versionPropNameToGA
                                .computeIfAbsent(versionVar, k -> new HashMap<>())
                                .computeIfAbsent(ga, k -> new HashSet<>())
                                .add("dependencyManagement");
                    }

                    // Resolve the new version if needed
                    String currentVersion = versionVar == null || bom ? entry.getVersion() : managedVersion(gradleProject, ga);
                    if (!acc.isAlwaysVersioned(ga) &&
                            !deferToProjectsBlock(ga, currentVersion, "dependencyManagement")) {
                        recordLookup(ga, currentVersion, "dependencyManagement", false);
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

                if (gradleDependency.isConstraint()) {
                    scanConstraint(gradleDependency, ga, configName);
                    return;
                }

                if (gradleProject != null) {
                    acc.configurationPerGAPerModule
                            .computeIfAbsent(getGradleProjectKey(gradleProject), k -> new HashMap<>())
                            .computeIfAbsent(ga, k -> new HashSet<>())
                            .add(configName);
                }

                if (!shouldResolveVersion(declaredGroupId, declaredArtifactId)) {
                    return;
                }

                // Recorded per module, since each module needs its own override written
                recordBomCandidate(gradleDependency, ga, configName);

                String versionVar = versionVariable(gradleDependency);
                if (versionVar != null) {
                    recordVersionProperty(versionVar, ga, configName);
                }
                if (!acc.isAlwaysVersioned(ga) &&
                        !deferToProjectsBlock(ga, requestedVersion(ga, configName), configName)) {
                    boolean versionless = gradleDependency.getDeclaredVersion() == null && !gradleDependency.isPlatform();
                    String resolvedVersion = versionless ? gradleDependency.getVersion() : null;
                    recordLookup(ga, StringUtils.isBlank(resolvedVersion) ?
                            RequestedVersion.find(ga, configName, gradleProject, null) : resolvedVersion, configName, versionless);
                }
            }

            private void scanConstraint(GradleDependency constraint, GroupArtifact ga, String configName) {
                String versionVar = versionVariable(constraint);
                String version = versionVar == null ? constraint.getDeclaredVersion() : modelConstraintVersion(ga, configName, gradleProject);
                if (!shouldResolveVersion(ga.getGroupId(), ga.getArtifactId()) || versionVar == null && !isSingleVersion(version)) {
                    return;
                }
                if (versionVar != null) {
                    recordVersionProperty(versionVar, ga, configName);
                }
                if (!acc.isAlwaysVersioned(ga) && !deferToProjectsBlock(ga, version, configName)) {
                    List<MavenRepository> own = repositories(gradleProject, configName);
                    acc.lookups.computeIfAbsent(ga, k -> new ArrayList<>())
                            .add(new Lookup(versions(), version, own == null || own.isEmpty() ? null : own, false));
                }
            }

            private void recordLookup(GroupArtifact ga, @Nullable String currentVersion, String configName, boolean versionless) {
                Lookup lookup = new Lookup(versions(), currentVersion, repositories(gradleProject, configName), versionless);
                List<Lookup> lookups = acc.lookups.computeIfAbsent(ga, k -> new ArrayList<>());
                if (!lookups.contains(lookup)) {
                    lookups.add(lookup);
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
                acc.projectsBlockDependencies.putIfAbsent(ga, new ProjectsBlockDependency(ProjectRepositories.of(gradleProject), block, ga, version, configName));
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

        TreeVisitor<?, ExecutionContext> scanCatalog = new VersionCatalog.Matcher().asVisitor((catalog, ctx) -> {
            recordCatalogLibraries(acc, catalog, ctx);
            return catalog.getTree();
        });

        TreeVisitor<?, ExecutionContext> sharedVersions = certain ? new DeclaresVersionsOfApplicableModules(acc) : null;

        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return scanGradle.isAcceptable(sourceFile, ctx) || scanCatalog.isAcceptable(sourceFile, ctx) ||
                        sourceFile instanceof Toml.Document ||
                        (sourceFile instanceof Properties.File && sourceFile.getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME));
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                VersionCatalog possible = RecordedVersions.possibleCatalog(tree);
                if (possible != null) {
                    acc.possibleCatalogs.add(scanCatalog(possible, ctx));
                }
                Tree t = scan(tree, ctx);
                if (tree instanceof SourceFile) {
                    ApplicableFiles.scan((SourceFile) tree, sharedVersions, ctx);
                }
                DependencyPlan plan = DependencyPlan.current(ctx);
                //noinspection ConstantValue
                if (certain && plan != null && groupId != null && artifactId != null &&
                        tree instanceof SourceFile && isAcceptable((SourceFile) tree, ctx)) {
                    plan.upgrades((SourceFile) tree, DependencyPlan.DEPENDENCY, groupId, artifactId, requested(),
                            UpgradeDependencyVersion.this::selectPlanned);
                }
                return t;
            }

            private @Nullable Tree scan(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof Properties.File) {
                    for (Properties.Content content : ((Properties.File) tree).getContent()) {
                        if (content instanceof Properties.Entry) {
                            Properties.Entry entry = (Properties.Entry) content;
                            // A BOM property defined here is updated in place rather than declared in the script
                            acc.gradlePropertiesKeys.add(entry.getKey());
                            recordVariableValue(acc, (SourceFile) tree, entry.getKey(), entry.getValue().getText(), ctx);
                        }
                    }
                    return tree;
                }
                if (tree instanceof SourceFile && !scanGradle.isAcceptable((SourceFile) tree, ctx)) {
                    return scanCatalog.visit(tree, ctx);
                }
                return scanGradle.visit(tree, ctx);
            }
        };
    }

    /**
     * Finds files that the recipe's preconditions don't apply to, such as a root {@code gradle.properties}, with a version
     * that only modules they do apply to use.
     */
    @EqualsAndHashCode(callSuper = false, onlyExplicitlyIncluded = true)
    @RequiredArgsConstructor
    private class DeclaresVersionsOfApplicableModules extends TreeVisitor<Tree, ExecutionContext> {
        final DependencyVersionState acc;

        @Override
        public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
            DependencyPlan plan = DependencyPlan.current(ctx);
            if (plan != null) {
                plan.settle();
            }
            useRecordedVersions(acc);
            resolveBomCandidates(acc, ctx);
            return acc.shared.hasDeclarations(sourceFile.getSourcePath());
        }

        @Override
        public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
            DependencyMatcher matcher = new DependencyMatcher(groupId, artifactId, null);
            return tree instanceof SourceFile && acc.shared.declaresForApplicable(((SourceFile) tree).getSourcePath(),
                    acc.versionPropNameToGA::containsKey, ga -> matcher.matches(ga.getGroupId(), ga.getArtifactId()), ctx) ?
                    SearchResult.found(tree) : tree;
        }
    }

    /**
     * A constraint may hold a range such as {@code [1.0, 2.0[} instead, which is the author's to change.
     */
    private static boolean isSingleVersion(@Nullable String version) {
        return !StringUtils.isBlank(version) && Character.isLetterOrDigit(version.charAt(0)) &&
               !version.startsWith("latest.") && !version.endsWith("+");
    }

    /**
     * Whether a declaration like {@code implementation('g:a') { version { strictly '1.0' } }} has no version outside the block.
     */
    private static boolean isVersionInBlock(GradleDependency dependency) {
        Expression notation = dependency.getTree().getArguments().get(0);
        Dependency declared = notation instanceof J.Literal && ((J.Literal) notation).getValue() instanceof String ?
                DependencyNotation.parse((String) ((J.Literal) notation).getValue()) : null;
        return declared != null && StringUtils.isBlank(declared.getVersion()) && dependency.getDeclaredVersion() != null;
    }

    /**
     * A map in a script can serve as a catalog, as in {@code libs = [guava: "com.google.guava:guava:$versions.guava"]}.
     * The entry's value is wrapped in a call, so that it reads like a declared dependency.
     */
    private static @Nullable GradleDependency libraryInMap(@Nullable J tree, Cursor cursor) {
        if (!(tree instanceof G.MapEntry) || !(cursor.getParentTreeCursor().getValue() instanceof G.MapLiteral)) {
            return null;
        }
        return library(((G.MapEntry) tree).getValue(), cursor);
    }

    /**
     * A module given to {@code resolutionStrategy.force}, read like a declared dependency.
     */
    private static @Nullable GradleDependency forcedModule(@Nullable J tree, Cursor cursor) {
        if (!(tree instanceof Expression)) {
            return null;
        }
        Object call = cursor.getParentTreeCursor().getValue();
        if (!(call instanceof J.MethodInvocation) || !"force".equals(((J.MethodInvocation) call).getSimpleName())) {
            return null;
        }
        Expression select = ((J.MethodInvocation) call).getSelect();
        boolean inStrategy = select == null ?
                cursor.getPathAsStream(J.MethodInvocation.class::isInstance)
                        .anyMatch(m -> "resolutionStrategy".equals(((J.MethodInvocation) m).getSimpleName())) :
                select instanceof J.Identifier && "resolutionStrategy".equals(((J.Identifier) select).getSimpleName()) ||
                select instanceof J.FieldAccess && "resolutionStrategy".equals(((J.FieldAccess) select).getSimpleName());
        return inStrategy ? library((Expression) tree, cursor) : null;
    }

    /**
     * What a rule pins. For a whole group, that is what the project resolves from it.
     */
    private static Set<GroupArtifact> pinnedArtifacts(PinnedVersion pinned, @Nullable GradleProject project) {
        Set<GroupArtifact> artifacts = new LinkedHashSet<>();
        if (pinned.getArtifactIds() != null) {
            pinned.getArtifactIds().forEach(name -> artifacts.add(new GroupArtifact(pinned.getGroupId(), name)));
        } else if (project != null) {
            for (GradleDependencyConfiguration conf : project.getConfigurations()) {
                for (ResolvedDependency resolved : conf.isCanBeResolved() ? conf.getResolved() : Collections.<ResolvedDependency>emptyList()) {
                    if (pinned.getGroupId().equals(resolved.getGroupId())) {
                        artifacts.add(new GroupArtifact(resolved.getGroupId(), resolved.getArtifactId()));
                    }
                }
            }
        }
        return artifacts;
    }

    private static @Nullable GradleDependency library(Expression notation, Cursor cursor) {
        if (!(notation instanceof G.GString) && !(notation instanceof K.StringTemplate) &&
            !(notation instanceof J.Literal && ((J.Literal) notation).getValue() instanceof String)) {
            return null;
        }
        J.MethodInvocation call = new J.MethodInvocation(randomId(), Space.EMPTY, Markers.EMPTY, null, null,
                new J.Identifier(randomId(), Space.EMPTY, Markers.EMPTY, emptyList(), "implementation", null, null),
                JContainer.build(singletonList(JRightPadded.build(notation))), null);
        GradleDependency library = new GradleDependency(new Cursor(cursor.getParent(), call), ResolvedDependency.builder()
                .depth(-1)
                .gav(new ResolvedGroupArtifactVersion(null, "", "", "", null))
                .build());
        return StringUtils.isBlank(library.getDeclaredGroupId()) || StringUtils.isBlank(library.getDeclaredArtifactId()) ||
               library.getDeclaredVersion() == null && AffixedVersion.of(call, cursor) == null ? null : library;
    }

    private static @Nullable String versionVariable(GradleDependency dependency) {
        if (AffixedVersion.of(dependency.getTree(), dependency.getCursor()) != null) {
            return null;
        }
        String variable = AffixedVersion.wholeVariable(dependency.getTree(), dependency.getCursor());
        return variable != null ? variable : ExtraProperty.Matcher.referenceName(dependency.getVersionVariable());
    }

    private static void recordVariableValue(DependencyVersionState acc, SourceFile file, String name, @Nullable String value,
                                            ExecutionContext ctx) {
        DependencyPlan plan = DependencyPlan.current(ctx);
        if (plan != null) {
            plan.setsVariable(file, name);
        }
        if (value != null) {
            acc.variableValues.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(value);
            acc.shared.declares(file.getSourcePath(), name);
        }
    }

    private static void recordCatalogLibraries(DependencyVersionState acc, VersionCatalog catalog, ExecutionContext ctx) {
        scanCatalog(catalog, ctx).addTo(acc);
    }

    private static ScannedCatalog scanCatalog(VersionCatalog catalog, ExecutionContext ctx) {
        ScannedCatalog scanned = ScannedCatalog.of(catalog);
        DependencyPlan plan = DependencyPlan.current(ctx);
        if (plan != null) {
            SourceFile file = catalog.getCursor().firstEnclosingOrThrow(SourceFile.class);
            catalog.getLibraryVersions().forEach((ga, library) -> plan.declares(file, DependencyPlan.DEPENDENCY, ga,
                    library.getVersionRef() == null ? null : file.getSourcePath() + "#" + library.getVersionRef()));
            scanned.getVersions().keySet().forEach(name -> plan.setsVariable(file, name));
        }
        return scanned;
    }

    /**
     * The name scripts read a catalog file's version by, or null for a catalog declared in a script.
     */
    private static @Nullable String catalogVersion(VersionCatalog catalog, @Nullable String alias) {
        return alias == null || !(catalog.getTree() instanceof Toml.Document) ? null :
                VersionRead.catalogVersion(((Toml.Document) catalog.getTree()).getSourcePath(), alias);
    }

    @Override
    public Collection<? extends SourceFile> generate(DependencyVersionState acc, ExecutionContext ctx) {
        Lockfiles.update(ctx);
        acc.shared.startEditing();
        return emptyList();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(DependencyVersionState acc) {
        return Lockfiles.editor(getVisitor(acc, UpgradeScope.ALL));
    }

    TreeVisitor<?, ExecutionContext> getVisitor(DependencyVersionState acc, UpgradeScope within) {
        SharedVersionScope scope = new SharedVersionScope(within, acc);
        return new TreeVisitor<Tree, ExecutionContext>() {
            private final UpdateGradle updateGradle = new UpdateGradle(acc, scope);
            private final UpdateProperties updateProperties = new UpdateProperties(acc, scope);
            private final DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
            private final TreeVisitor<?, ExecutionContext> updateVersionCatalog = acc.recorded.catalogVisitor((catalog, ctx) -> {
                // A catalog file has no marker and a settings script no GradleProject, so fall back to a scanned project's repositories
                ProjectRepositories repositories = acc.repositories.get();
                List<MavenRepository> catalogRepositories = catalog.getCursor().firstEnclosingOrThrow(SourceFile.class).getMarkers()
                        .findFirst(GradleProject.class)
                        .map(GradleProject::getMavenRepositories)
                        .orElse(repositories == null ? null : repositories.getRepositories());
                return upgradeCatalog(catalog, dependencyMatcher, scope, catalogRepositories, acc, ctx);
            });

            @Override
            public boolean isAcceptable(SourceFile sf, ExecutionContext ctx) {
                return updateProperties.isAcceptable(sf, ctx) || updateGradle.isAcceptable(sf, ctx) ||
                        updateVersionCatalog.isAcceptable(sf, ctx);
            }

            @Override
            public @Nullable Tree preVisit(@Nullable Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                Tree t = tree;
                if (t instanceof SourceFile) {
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    if (plan != null) {
                        plan.settle();
                    }
                    useRecordedVersions(acc);
                    scope.visiting((SourceFile) t, ctx);
                    resolveBomCandidates(acc, ctx);
                    SourceFile sf = (SourceFile) t;
                    if (updateProperties.isAcceptable(sf, ctx)) {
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
                            Map<GroupArtifact, Set<String>> configurationsPerGa = acc.configurationPerGAPerModule.getOrDefault(getGradleProjectKey(gradleProject), emptyMap());
                            List<GroupArtifactVersion> upgrades = new ArrayList<>();
                            if (hasNoNewVersions(acc, ctx)) {
                                DependencyMatcher matcher = new DependencyMatcher(groupId, artifactId, null);
                                for (GroupArtifact groupArtifact : configurationsPerGa.keySet()) {
                                    if (!matcher.matches(groupArtifact.getGroupId(), groupArtifact.getArtifactId())) {
                                        continue;
                                    }
                                    String selectedVersion = selectVersion(acc, groupArtifact, null, gradleProject.getMavenRepositories(), ctx);
                                    GroupArtifactVersion gav = new GroupArtifactVersion(groupArtifact.getGroupId(), groupArtifact.getArtifactId(), selectedVersion);
                                    upgrades.add(gav);
                                }

                            } else {
                                for (GroupArtifact requested : requestedBy(gradleProject)) {
                                    Object selectedVersion = newVersion(acc, requested, ctx);
                                    if (selectedVersion instanceof String) {
                                        upgrades.add(new GroupArtifactVersion(requested.getGroupId(), requested.getArtifactId(), (String) selectedVersion));
                                    }
                                }
                            }
                            // A dependency the recipe doesn't target moves too when it shares a changed variable
                            Set<String> bomProperties = acc.bomPropertiesPerModule.getOrDefault(getGradleProjectKey(gradleProject), emptySet());
                            for (Map.Entry<String, String> variable : updateGradle.updatedVariables.entrySet()) {
                                if (bomProperties.contains(variable.getKey())) {
                                    continue;
                                }
                                for (GroupArtifact ga : acc.variableNames.getOrDefault(variable.getKey(), emptyMap()).keySet()) {
                                    if (!updateGradle.dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId())) {
                                        upgrades.add(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), variable.getValue()));
                                    }
                                }
                            }

                            // Whether these move is up to the file their version is in, which the marker follows below
                            Set<GroupArtifact> onlyRecorded = acc.onlyRecorded.getOrDefault(sf.getSourcePath(), emptySet());
                            upgrades.removeIf(upgrade -> onlyRecorded.contains(upgrade.asGroupArtifact()));

                            List<MavenRepository> repositories = gradleProject.getMavenRepositories();
                            List<MavenRepository> buildscriptRepositories = gradleProject.getBuildscript().getMavenRepositories();
                            gradleProject = constrainBomGoverned(gradleProject.mapConfigurations(conf -> scope.includesConfiguration(sf, conf) ?
                                            withConstraintVersions(conf, updateGradle.constraintVersions.getOrDefault(conf.getName(), emptyMap()), repositories, ctx)
                                                    .upgradeDirectDependencies(upgradesOf(conf, upgrades), repositories, ctx) : conf, ctx)
                                    .mapBuildscriptConfigurations(conf -> conf.upgradeDirectDependencies(
                                            withUpdatedVariables(conf, upgrades), buildscriptRepositories, ctx), ctx), ctx);
                            gradleProject = SpringManagedVersions.update(gradleProject, tree, t, ctx);
                            if (projectMarker.get() != gradleProject) {
                                t = t.withMarkers(t.getMarkers().setByType(gradleProject));
                            }
                        } catch (MavenDownloadingException e) {
                            t = Markup.warn(t, e);
                        }
                    }
                    t = followVersionsWrittenElsewhere(sf, (SourceFile) t, acc, scope, ctx);
                    t = AppliedPlugins.follow(sf, (SourceFile) t, acc.classpaths, (artifact, version) ->
                            movedInParent(sf.getSourcePath(), artifact, version, acc, scope, ctx), null, ctx);
                    if (updateGradle.noLongerManaged != null) {
                        for (GroupArtifact ga : updateGradle.noLongerManaged) {
                            doAfterVisit(new AddExplicitDependencyVersion(ga.getGroupId(), ga.getArtifactId(),
                                    updateGradle.lastManagedVersions.get(ga)));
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

            private Set<GroupArtifact> requestedBy(GradleProject gradleProject) {
                return Stream.concat(gradleProject.getConfigurations().stream(), gradleProject.getBuildscript().getConfigurations().stream())
                        .flatMap(conf -> conf.getRequested().stream())
                        .filter(requested -> requested.getGroupId() != null)
                        .map(requested -> new GroupArtifact(requested.getGroupId(), requested.getArtifactId()))
                        .collect(toCollection(LinkedHashSet::new));
            }

            /**
             * A dependency whose version is a variable of this script gets what the variable was changed to.
             */
            private List<GroupArtifactVersion> withUpdatedVariables(GradleDependencyConfiguration conf, List<GroupArtifactVersion> upgrades) {
                List<GroupArtifactVersion> updated = new ArrayList<>();
                for (GroupArtifactVersion upgrade : upgrades) {
                    Dependency requested = conf.findRequestedDependency(upgrade.getGroupId(), upgrade.getArtifactId());
                    String version = upgrade.getVersion();
                    for (Map.Entry<String, String> variable : updateGradle.updatedVariables.entrySet()) {
                        if (requested != null && requested.getVersion() != null &&
                                acc.variableNames.getOrDefault(variable.getKey(), emptyMap()).containsKey(upgrade.asGroupArtifact()) &&
                                acc.variableValues.getOrDefault(variable.getKey(), emptySet()).contains(requested.getVersion())) {
                            version = variable.getValue();
                        }
                    }
                    updated.add(upgrade.withVersion(version));
                }
                return updated;
            }

            /**
             * A declaration's version is selected from its own, so it can differ from the one chosen for the build.
             * A configuration takes the version written on what it or a configuration it extends declares.
             */
            private List<GroupArtifactVersion> upgradesOf(GradleDependencyConfiguration conf, List<GroupArtifactVersion> allUpgrades) {
                List<GroupArtifactVersion> upgrades = withUpdatedVariables(conf, allUpgrades);
                // A request without a version stays that way when a constraint supplies it
                upgrades.removeIf(upgrade -> {
                    Dependency requested = conf.findRequestedDependency(upgrade.getGroupId(), upgrade.getArtifactId());
                    return requested != null && StringUtils.isBlank(requested.getVersion()) &&
                           acc.declarations.getOrDefault(upgrade.asGroupArtifact(), emptySet()).stream().anyMatch(Declaration::isConstraint);
                });
                List<GradleDependencyConfiguration> declaring = new ArrayList<>(conf.allExtendsFrom());
                declaring.add(0, conf);
                Map<GroupArtifact, String> declared = new LinkedHashMap<>();
                for (GradleDependencyConfiguration c : declaring) {
                    for (Map.Entry<GroupArtifact, String> written : updateGradle.declaredVersions.getOrDefault(c.getName(), emptyMap()).entrySet()) {
                        declared.putIfAbsent(written.getKey(), written.getValue());
                    }
                }
                if (declared.isEmpty()) {
                    return upgrades;
                }
                List<GroupArtifactVersion> merged = new ArrayList<>();
                declared.forEach((ga, version) -> merged.add(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version)));
                for (GroupArtifactVersion upgrade : upgrades) {
                    if (!declared.containsKey(upgrade.asGroupArtifact())) {
                        merged.add(upgrade);
                    }
                }
                return merged;
            }

            /**
             * A BOM property override also moves every other artifact the property governs; the model reflects
             * that as a constraint on each configuration resolving one of them.
             */
            private GradleProject constrainBomGoverned(GradleProject gradleProject, ExecutionContext ctx) {
                Map<String, Set<GroupArtifactVersion>> constraints = new HashMap<>();
                for (String property : acc.bomPropertiesPerModule.getOrDefault(getGradleProjectKey(gradleProject), emptySet())) {
                    String version = agreedVersion(property, updateGradle.dependencyMatcher, acc, gradleProject, null, ctx);
                    if (version == null) {
                        continue;
                    }
                    for (Map.Entry<GroupArtifact, Set<String>> usage : acc.variableNames.get(property).entrySet()) {
                        GroupArtifact ga = usage.getKey();
                        if (!hasNewVersion(acc, ga, ctx)) {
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
     * A build file's versions can be written in a catalog, {@code gradle.properties} or another script. Its marker
     * follows an upgrade there even when its own text stays the same.
     */
    SourceFile followVersionsWrittenElsewhere(SourceFile before, SourceFile after, DependencyVersionState acc,
                                              UpgradeScope scope, ExecutionContext ctx) {
        GradleProject was = before.getMarkers().findFirst(GradleProject.class).orElse(null);
        GradleProject is = after.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (was == null || is == null) {
            return after;
        }
        useRecordedVersions(acc);
        resolveBomCandidates(acc, ctx);
        Path buildFile = before.getSourcePath();
        GradleProject updated = is.mapConfigurations(conf -> {
            GradleDependencyConfiguration requesting = was.getConfiguration(conf.getName());
            List<GroupArtifactVersion> moved = requesting == null ? emptyList() :
                    movedElsewhere(buildFile, requesting, acc, scope, ctx);
            Map<GroupArtifact, String> constraints = requesting == null ? emptyMap() :
                    movedConstraints(buildFile, requesting, acc, scope, ctx);
            GradleDependencyConfiguration constrained = withConstraintVersions(conf, constraints, is.getMavenRepositories(), ctx);
            if (requesting != null) {
                constrained = constrained.changePluginDeclaredVersions(movedTools(requesting, acc, scope, ctx), is.getMavenRepositories(), ctx);
            }
            if (!moved.isEmpty()) {
                constrained = constrained.upgradeDirectDependencies(moved, is.getMavenRepositories(), ctx);
            }
            return withMovedPins(constrained, is.getMavenRepositories(), acc, scope, ctx);
        }, ctx);
        updated = updated.mapBuildscriptConfigurations(conf -> {
            GradleDependencyConfiguration requesting = was.getBuildscript().getConfiguration(conf.getName());
            List<GroupArtifactVersion> moved = requesting == null ? emptyList() :
                    movedElsewhere(buildFile, requesting, acc, scope, ctx);
            return withMovedPins(moved.isEmpty() ? conf : conf.upgradeDirectDependencies(moved, is.getBuildscript().getMavenRepositories(), ctx),
                    is.getBuildscript().getMavenRepositories(), acc, scope, ctx);
        }, ctx);
        if (was.getSpringDependencyManagementPlugin() != null) {
            for (GradleDependencyConfiguration conf : was.getBuildscript().getConfigurations()) {
                Dependency boot = conf.findRequestedDependency("org.springframework.boot", "spring-boot-gradle-plugin");
                for (GroupArtifactVersion moved : boot == null ? Collections.<GroupArtifactVersion>emptyList() :
                        movedElsewhere(buildFile, conf, acc, scope, ctx)) {
                    if (boot.getVersion() != null && moved.getVersion() != null &&
                            moved.asGroupArtifact().equals(boot.getGav().asGroupArtifact())) {
                        updated = SpringManagedVersions.updateBootVersion(updated, boot.getVersion(), moved.getVersion(), ctx);
                    }
                }
            }
            String imported = SpringManagedVersions.bootVersion(updated);
            String boot = imported == null ? null : bootMovedInParent(buildFile, was, imported, acc, scope, ctx);
            if (boot != null) {
                updated = SpringManagedVersions.updateBootVersion(updated, imported, boot, ctx);
            }
            Map<String, String> oldValues = new HashMap<>();
            Map<String, String> newValues = new HashMap<>();
            for (String variable : acc.variableNames.keySet()) {
                Set<String> values = acc.variableValues.getOrDefault(variable, emptySet());
                if (values.size() == 1) {
                    String value = values.iterator().next();
                    String moved = movedVariable(variable, value, acc, scope, ctx);
                    oldValues.put(variable, value);
                    newValues.put(variable, moved == null ? value : moved);
                }
            }
            if (!oldValues.equals(newValues)) {
                updated = SpringManagedVersions.update(updated, before, oldValues, after, newValues, ctx);
            }
        }
        if (updated == is) {
            return after;
        }
        JavaSourceSet.markDirty(ctx, updated.getProjectName());
        return after.withMarkers(after.getMarkers().setByType(updated));
    }

    /**
     * The version of Spring Boot after the upgrade, for a project that gets its plugin from a parent's build script.
     */
    private @Nullable String bootMovedInParent(Path buildFile, GradleProject project, String version, DependencyVersionState acc,
                                               UpgradeScope scope, ExecutionContext ctx) {
        GroupArtifact plugin = new GroupArtifact("org.springframework.boot", "spring-boot-gradle-plugin");
        for (GradleDependencyConfiguration conf : project.getBuildscript().getConfigurations()) {
            if (conf.findRequestedDependency(plugin.getGroupId(), plugin.getArtifactId()) != null) {
                return null;
            }
        }
        return movedInParent(buildFile, plugin, version, acc, scope, ctx);
    }

    /**
     * The version after the upgrade of something that is on the classpath of a build file because another one puts it there.
     */
    private @Nullable String movedInParent(Path buildFile, GroupArtifact plugin, String version, DependencyVersionState acc,
                                           UpgradeScope scope, ExecutionContext ctx) {
        for (Declaration declaration : acc.declarations.getOrDefault(plugin, emptySet())) {
            if (declaration.getBuildFile() == null || !acc.classpaths.isInherited(declaration.getBuildFile(), buildFile)) {
                continue;
            }
            String moved = declaration.getVersion() == null ? movedVariable(declaration, version, acc, scope, ctx) :
                    version.equals(declaration.getVersion()) && scope.includes(declaration) ?
                            movedDeclaration(declaration, acc, ctx) : null;
            if (moved != null) {
                return moved;
            }
        }
        return null;
    }

    /**
     * What a configuration requests at a version that this recipe changes outside of its project's build file.
     */
    private List<GroupArtifactVersion> movedElsewhere(Path buildFile, GradleDependencyConfiguration conf,
                                                      DependencyVersionState acc, UpgradeScope scope, ExecutionContext ctx) {
        Set<String> declaring = new HashSet<>();
        declaring.add(conf.getName());
        for (GradleDependencyConfiguration extended : conf.allExtendsFrom()) {
            declaring.add(extended.getName());
        }
        List<GroupArtifactVersion> moved = new ArrayList<>();
        for (Dependency requested : conf.getRequested()) {
            if (requested.getVersion() == null || requested.getGroupId() == null) {
                continue;
            }
            GroupArtifact ga = new GroupArtifact(requested.getGroupId(), requested.getArtifactId());
            String version = movedElsewhere(buildFile, declaring, ga, requested.getVersion(), acc, scope, ctx);
            if (version != null) {
                moved.add(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version));
            }
        }
        return moved;
    }

    private Map<GroupArtifact, String> movedConstraints(Path buildFile, GradleDependencyConfiguration conf,
                                                        DependencyVersionState acc, UpgradeScope scope, ExecutionContext ctx) {
        Map<GroupArtifact, String> moved = new HashMap<>();
        for (GradleDependencyConstraint constraint : scope.includesConstraints() ? conf.getConstraints() :
                Collections.<GradleDependencyConstraint>emptyList()) {
            GroupArtifact ga = new GroupArtifact(constraint.getGroupId(), constraint.getArtifactId());
            String version = movedElsewhere(buildFile, singleton(conf.getName()), true, ga, constraint.approximateEffectiveVersion(),
                    acc, scope, ctx);
            if (version != null) {
                moved.put(ga, version);
            }
        }
        return moved;
    }

    /**
     * The marker records a pin as a strict constraint when it differs from the version that is requested.
     */
    private GradleDependencyConfiguration withMovedPins(GradleDependencyConfiguration conf, List<MavenRepository> repositories,
                                                        DependencyVersionState acc, UpgradeScope scope, ExecutionContext ctx) {
        return acc.pins.isEmpty() ? conf : conf.mapConstraints(constraint -> {
            String pinned = constraint.getStrictVersion();
            GroupArtifact ga = new GroupArtifact(constraint.getGroupId(), constraint.getArtifactId());
            String version = StringUtils.isBlank(pinned) ? null : movedLibrary(acc.pins, ga, pinned, acc, scope, ctx);
            if (version == null) {
                return constraint;
            }
            for (Set<GroupArtifact> together : acc.pinnedTogether.getOrDefault(pinned, emptySet())) {
                for (GroupArtifact other : together.contains(ga) ? together : Collections.<GroupArtifact>emptySet()) {
                    if (!version.equals(movedLibrary(acc.pins, other, pinned, acc, scope, ctx))) {
                        return constraint;
                    }
                }
            }
            Dependency requested = conf.findRequestedDependency(constraint.getGroupId(), constraint.getArtifactId());
            return requested != null && version.equals(requested.getVersion()) ? null : constraint.withStrictVersion(version);
        }, repositories, ctx);
    }

    /**
     * Keeps each constraint as strict as it was.
     */
    private static GradleDependencyConfiguration withConstraintVersions(GradleDependencyConfiguration conf, Map<GroupArtifact, String> versions,
                                                                        List<MavenRepository> repositories, ExecutionContext ctx) {
        return versions.isEmpty() ? conf : conf.mapConstraints(constraint -> {
            String version = versions.get(new GroupArtifact(constraint.getGroupId(), constraint.getArtifactId()));
            return version == null ? constraint : constraint
                    .withRequiredVersion(StringUtils.isBlank(constraint.getRequiredVersion()) ? constraint.getRequiredVersion() : version)
                    .withPreferredVersion(StringUtils.isBlank(constraint.getPreferredVersion()) ? constraint.getPreferredVersion() : version)
                    .withStrictVersion(StringUtils.isBlank(constraint.getStrictVersion()) ? constraint.getStrictVersion() : version);
        }, repositories, ctx);
    }

    private @Nullable String movedElsewhere(Path buildFile, Set<String> configurations, GroupArtifact ga, String version,
                                            DependencyVersionState acc, UpgradeScope scope, ExecutionContext ctx) {
        return movedElsewhere(buildFile, configurations, false, ga, version, acc, scope, ctx);
    }

    private @Nullable String movedElsewhere(Path buildFile, Set<String> configurations, boolean constraint, GroupArtifact ga,
                                            String version, DependencyVersionState acc, UpgradeScope scope, ExecutionContext ctx) {
        List<Declaration> shared = new ArrayList<>();
        boolean declaredHere = false;
        for (Declaration declaration : acc.declarations.getOrDefault(ga, emptySet())) {
            if (constraint != declaration.isConstraint() || !configurations.contains(declaration.getConfigurationName())) {
                continue;
            }
            if (declaration.getBuildFile() == null) {
                shared.add(declaration);
            } else if (buildFile.equals(declaration.getBuildFile())) {
                declaredHere = true;
                String moved = movedVariable(declaration, version, acc, scope, ctx);
                if (moved != null) {
                    return moved;
                }
            }
        }
        for (Declaration declaration : shared) {
            // A projects block applies here as well, where the highest version wins, but another script may not
            if (declaredHere && declaration.getProjectsBlock() == null) {
                continue;
            }
            String moved = declaration.getVersion() == null ? movedVariable(declaration, version, acc, scope, ctx) :
                    version.equals(declaration.getVersion()) && scope.includes(declaration) ?
                            movedDeclaration(declaration, acc, ctx) : null;
            if (moved == null && declaration.getProjectsBlock() != null && scope.includes(declaration)) {
                moved = movedInsteadOfVariable(declaration, version, acc, ctx);
            }
            if (moved != null) {
                return moved;
            }
        }
        if (declaredHere) {
            return null;
        }
        return movedLibrary(acc.catalogLibraries, ga, version, acc, scope, ctx);
    }

    private List<GroupArtifactVersion> movedTools(GradleDependencyConfiguration conf, DependencyVersionState acc,
                                                  UpgradeScope scope, ExecutionContext ctx) {
        List<GroupArtifactVersion> moved = new ArrayList<>();
        for (Dependency added : acc.tools.isEmpty() ? Collections.<Dependency>emptyList() : conf.getPluginDeclared()) {
            if (added.getVersion() != null && added.getGroupId() != null) {
                String version = movedLibrary(acc.tools, new GroupArtifact(added.getGroupId(), added.getArtifactId()),
                        added.getVersion(), acc, scope, ctx);
                if (version != null) {
                    moved.add(added.getGav().withVersion(version));
                }
            }
        }
        return moved;
    }

    private @Nullable String movedLibrary(Set<CatalogLibrary> libraries, GroupArtifact ga, String version,
                                          DependencyVersionState acc, UpgradeScope scope, ExecutionContext ctx) {
        for (CatalogLibrary library : libraries) {
            if (!ga.equals(library.getGa())) {
                continue;
            }
            String variable = library.getVersionVariable();
            if (variable == null && acc.variableNames.containsKey(library.getCatalogVersion())) {
                String moved = movedVariable(library.getCatalogVersion(), version, acc, scope, ctx);
                if (moved != null) {
                    return moved;
                }
            }
            String moved = variable != null ?
                    movedVariable(variable, version, acc, scope, ctx) :
                    version.equals(library.getVersion()) && scope.includesCatalogLibrary(ga) ?
                            movedLibrary(library, acc, ctx) : null;
            String together = moved == null || variable != null ? null :
                    selectCatalogVersion(library.getCatalogVersion(), version, acc, scope, ctx);
            if (together != null) {
                return together.equals(version) ? null : together;
            }
            if (moved != null) {
                return moved;
            }
        }
        return null;
    }

    private @Nullable String movedVariable(Declaration declaration, String version, DependencyVersionState acc,
                                           UpgradeScope scope, ExecutionContext ctx) {
        AffixedVersion affixed = declaration.getAffixedVersion();
        if (affixed != null) {
            String value = affixed.valueIn(version);
            String moved = value == null ? null : movedVariable(affixed.getVariable(), value, acc, scope, ctx);
            return moved == null ? null : affixed.withValue(moved);
        }
        return declaration.getVersionVariable() == null ? null :
                movedVariable(declaration.getVersionVariable(), version, acc, scope, ctx);
    }

    private @Nullable String movedVariable(String variable, String version, DependencyVersionState acc, UpgradeScope scope,
                                           ExecutionContext ctx) {
        String name = acc.source(variable);
        if (!acc.variableValues.getOrDefault(name, emptySet()).contains(version) || !scope.includesVersionVariable(name)) {
            return null;
        }
        String agreed = safeUpdatedVersion(name, new DependencyMatcher(groupId, artifactId, null), acc, null, version, ctx);
        VersionComparator versionComparator = getVersionComparator();
        return agreed == null || versionComparator == null ? null :
                versionComparator.upgrade(version, singletonList(agreed)).orElse(null);
    }

    private @Nullable String movedInsteadOfVariable(Declaration declaration, String version, DependencyVersionState acc, ExecutionContext ctx) {
        GroupArtifact ga = declaration.getGa();
        String variable = declaration.getVersionVariable();
        DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
        if (variable == null || declaration.getAffixedVersion() != null || !dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) ||
            safeUpdatedVersion(variable, dependencyMatcher, acc, null, version, ctx) != null) {
            return null;
        }
        ProjectRepositories repositories = declaringRepositories(declaration, acc);
        try {
            return selectInsteadOfVariable(acc, ga, variable, version,
                    repositories == null ? null : repositories.forConfiguration(declaration.getConfigurationName()), ctx);
        } catch (MavenDownloadingException e) {
            return null;
        }
    }

    private @Nullable String movedDeclaration(Declaration declaration, DependencyVersionState acc, ExecutionContext ctx) {
        ProjectRepositories repositories = declaringRepositories(declaration, acc);
        return selectElsewhere(declaration, declaration.getGa(), requireNonNull(declaration.getVersion()),
                declaration.getConfigurationName(), repositories, acc, ctx);
    }

    private @Nullable String movedLibrary(CatalogLibrary library, DependencyVersionState acc, ExecutionContext ctx) {
        return selectElsewhere(library, library.getGa(), requireNonNull(library.getVersion()), null,
                acc.repositories.get(), acc, ctx);
    }

    /**
     * The best match newer than the current version, or the best match when there is no current version. Null when the
     * dependency is left to a later recipe.
     */
    private @Nullable String selectVersion(DependencyVersionState acc, GroupArtifact ga, @Nullable String currentVersion,
                                           @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        return isSuperseded(acc, ga, ctx) ? null : selectVersion(versions(), ga, currentVersion, repositories, ctx);
    }

    private boolean isSuperseded(DependencyVersionState acc, GroupArtifact ga, ExecutionContext ctx) {
        Boolean superseded = acc.superseded.get(ga);
        if (superseded == null) {
            DependencyPlan plan = DependencyPlan.current(ctx);
            superseded = plan != null && plan.wasScanned(DependencyPlan.DEPENDENCY, ga) &&
                    plan.isSuperseded(DependencyPlan.DEPENDENCY, ga, scannedVersions(acc, ga), acc.governedTogether.getOrDefault(ga, emptySet()),
                            scannedRepositories(acc, ga), requested(), this::selectPlanned, ctx);
            acc.superseded.put(ga, superseded);
        }
        return superseded;
    }

    private static Set<@Nullable String> scannedVersions(DependencyVersionState acc, GroupArtifact ga) {
        Set<@Nullable String> versions = new LinkedHashSet<>();
        for (Declaration declaration : acc.declarations.getOrDefault(ga, emptySet())) {
            AffixedVersion affixed = declaration.getAffixedVersion();
            if (declaration.getVersion() != null) {
                versions.add(declaration.getVersion());
            } else if (affixed != null) {
                acc.variableValues.getOrDefault(acc.source(affixed.getVariable()), emptySet()).forEach(v -> versions.add(affixed.withValue(v)));
            } else if (declaration.getVersionVariable() != null) {
                versions.addAll(acc.variableValues.getOrDefault(acc.source(declaration.getVersionVariable()), emptySet()));
            }
        }
        for (Set<CatalogLibrary> libraries : asList(acc.catalogLibraries, acc.tools, acc.pins)) {
            for (CatalogLibrary library : libraries) {
                if (!ga.equals(library.getGa())) {
                    continue;
                }
                if (library.getVersion() != null) {
                    versions.add(library.getVersion());
                } else if (library.getVersionVariable() != null) {
                    versions.addAll(acc.variableValues.getOrDefault(acc.source(library.getVersionVariable()), emptySet()));
                }
            }
        }
        for (BomCandidate candidate : acc.bomCandidates) {
            if (ga.equals(candidate.getGa())) {
                versions.add(candidate.getResolvedVersion());
            }
        }
        for (Lookup lookup : acc.lookups.getOrDefault(ga, emptyList())) {
            if (lookup.getCurrentVersion() != null) {
                versions.add(lookup.getCurrentVersion());
            }
        }
        ProjectsBlockDependency inBlock = acc.projectsBlockDependencies.get(ga);
        if (inBlock != null && inBlock.getVersion() != null) {
            versions.add(inBlock.getVersion());
        }
        return versions.isEmpty() ? singleton(null) : versions;
    }

    private static @Nullable List<MavenRepository> scannedRepositories(DependencyVersionState acc, GroupArtifact ga) {
        ProjectsBlockDependency inBlock = acc.projectsBlockDependencies.get(ga);
        if (inBlock != null) {
            ProjectRepositories root = inBlock.getRootRepositories();
            return new ProjectRepositories(projectsBlockRepositories(root.getRepositories(), inBlock.getBlock(), acc),
                    root.getClasspathRepositories()).forConfiguration(inBlock.getConfigurationName());
        }
        for (Lookup lookup : acc.lookups.getOrDefault(ga, emptyList())) {
            if (lookup.getRepositories() != null) {
                return lookup.getRepositories();
            }
        }
        for (Declaration declaration : acc.declarations.getOrDefault(ga, emptySet())) {
            ProjectRepositories repositories = declaringRepositories(declaration, acc);
            if (repositories != null && !(declaration.isConstraint() && repositories.getRepositories().isEmpty())) {
                return repositories.forConfiguration(declaration.getConfigurationName());
            }
        }
        ProjectRepositories repositories = acc.repositories.get();
        if (repositories != null && !repositories.getRepositories().isEmpty()) {
            return repositories.getRepositories();
        }
        // A platform or root project may leave the repositories to the projects that resolve something
        synchronized (acc.subprojectRepositories) {
            return acc.subprojectRepositories.isEmpty() ? repositories == null ? null : repositories.getRepositories() :
                    new ArrayList<>(acc.subprojectRepositories);
        }
    }

    private @Nullable String selectPlanned(GroupArtifactVersion current, @Nullable List<MavenRepository> repositories,
                                           ExecutionContext ctx) throws MavenDownloadingException {
        return selectVersion(plannedVersions(), current.asGroupArtifact(), current.getVersion(), repositories, ctx);
    }

    // Failures are recorded when the recipe selects a version to write
    private VersionSelector plannedVersions() {
        return VersionSelector.of(newVersion, versionPattern, null).withExactAsGiven(true);
    }

    private String requested() {
        return StringUtils.isBlank(newVersion) ? "latest.release" : newVersion;
    }

    private VersionSelector versions() {
        return VersionSelector.of(newVersion, versionPattern, metadataFailures).withExactAsGiven(true);
    }

    private static @Nullable String selectVersion(VersionSelector versions, GroupArtifact ga, @Nullable String currentVersion,
                                                  @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        return currentVersion == null ?
                versions.select(ga, null, new MavenPomDownloader(ctx), repositories, ctx) :
                upgradeVersion(versions, ga, currentVersion, repositories, ctx);
    }

    /**
     * Unlike {@link #selectVersion}, selects nothing relative to a current version that isn't known.
     */
    private static @Nullable String upgradeVersion(VersionSelector versions, GroupArtifact ga, @Nullable String currentVersion,
                                                   @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        return versions.upgrade(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), currentVersion),
                new MavenPomDownloader(ctx), repositories, ctx);
    }

    private static @Nullable List<MavenRepository> repositories(@Nullable GradleProject gradleProject, @Nullable String configuration) {
        return gradleProject == null ? null : ProjectRepositories.of(gradleProject).forConfiguration(configuration);
    }

    private @Nullable String selectElsewhere(Object declaredAs, GroupArtifact ga, String version, @Nullable String configuration,
                                             @Nullable ProjectRepositories repositories, DependencyVersionState acc, ExecutionContext ctx) {
        if (!new DependencyMatcher(groupId, artifactId, null).matches(ga.getGroupId(), ga.getArtifactId())) {
            return null;
        }
        Optional<String> selected = acc.selectedElsewhere.get(declaredAs);
        if (selected == null) {
            try {
                selected = Optional.ofNullable(selectVersion(acc, ga, version,
                        repositories == null ? null : repositories.forConfiguration(configuration), ctx));
            } catch (MavenDownloadingException e) {
                // The file it is written in gets the warning
                selected = Optional.empty();
            }
            acc.selectedElsewhere.put(declaredAs, selected);
        }
        return selected.filter(v -> !v.equals(version)).orElse(null);
    }

    private static @Nullable ProjectRepositories declaringRepositories(Declaration declaration, DependencyVersionState acc) {
        ProjectRepositories repositories = declaration.getRepositories();
        String block = declaration.getProjectsBlock();
        return repositories == null || block == null ? repositories : new ProjectRepositories(
                projectsBlockRepositories(repositories.getRepositories(), block, acc), repositories.getClasspathRepositories());
    }

    /**
     * Moves every library this recipe matches to its selected version, however the catalog holding
     * them is declared. A library whose metadata can't be downloaded is left alone and warned about
     * on the catalog, the exception naming the library.
     */
    private Tree upgradeCatalog(VersionCatalog catalog, DependencyMatcher dependencyMatcher, UpgradeScope scope,
                                @Nullable List<MavenRepository> repositories, DependencyVersionState acc, ExecutionContext ctx) {
        Map<String, String> declarations = catalog.getVersionDeclarations();
        Map<GroupArtifact, String> selected = new LinkedHashMap<>();
        List<MavenDownloadingException> failures = new ArrayList<>();
        for (Map.Entry<GroupArtifact, VersionCatalog.Entry> library : catalog.getLibraryVersions().entrySet()) {
            GroupArtifact ga = library.getKey();
            String currentVersion = library.getValue().getResolvedVersion(declarations);
            if (currentVersion == null || !dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) ||
                    !scope.includesCatalogLibrary(ga)) {
                continue;
            }
            try {
                String selectedVersion = selectVersion(acc, ga, currentVersion, repositories, ctx);
                if (selectedVersion != null && !selectedVersion.equals(currentVersion)) {
                    selected.put(ga, selectedVersion);
                }
            } catch (MavenDownloadingException e) {
                failures.add(e);
            }
        }
        VersionCatalog upgraded = catalog;
        for (Map.Entry<String, String> declared : declarations.entrySet()) {
            String name = catalogVersion(catalog, declared.getKey());
            if (name == null) {
                continue;
            }
            if (!acc.variableNames.containsKey(name)) {
                Set<GroupArtifact> libraries = acc.catalogVersionLibraries.getOrDefault(name, emptySet());
                String together = disjoint(selected.keySet(), libraries) ? null :
                        selectCatalogVersion(name, declared.getValue(), acc, scope, ctx);
                if (together != null && together.equals(declared.getValue())) {
                    selected.keySet().removeAll(libraries);
                } else if (together != null) {
                    libraries.forEach(ga -> selected.put(ga, together));
                }
                continue;
            }
            // Dependencies in scripts share this version with the catalog's own libraries
            String moved = movedVariable(name, declared.getValue(), acc, scope, ctx);
            if (moved != null) {
                upgraded = upgraded.withVersionDeclarationValue(declared.getKey(), moved);
            }
            for (GroupArtifact ga : acc.catalogVersionLibraries.getOrDefault(name, emptySet())) {
                String selectedVersion = selected.remove(ga);
                if (moved == null && selectedVersion != null) {
                    upgraded = upgraded.withDetachedLibraryVersion(ga, selectedVersion);
                }
            }
        }
        Tree t = upgraded.withVersions(selected).getTree();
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
                VersionComparator versionComparator = getVersionComparator();
                if (versionComparator == null) {
                    return entry;
                }
                Optional<String> finalVersion = versionComparator.upgrade(entry.getValue().getText(), singletonList(agreedVersion));
                return finalVersion.map(v -> entry.withValue(entry.getValue().withText(v))).orElse(entry);
            }
            return entry;
        }
    }

    /**
     * The version selected for a scanned dependency, the exception looking it up failed with, or null.
     */
    private @Nullable Object newVersion(DependencyVersionState acc, GroupArtifact ga, ExecutionContext ctx) {
        if (acc.gaToNewVersion.containsKey(ga)) {
            return acc.gaToNewVersion.get(ga);
        }
        if (!acc.lookups.containsKey(ga) && !acc.projectsBlockDependencies.containsKey(ga)) {
            return null;
        }
        if (isSuperseded(acc, ga, ctx)) {
            acc.gaToNewVersion.put(ga, null);
            return null;
        }
        Set<@Nullable String> scanned = scannedVersions(acc, ga);
        List<Lookup> lookups = acc.lookups.remove(ga);
        ProjectsBlockDependency inBlock = acc.projectsBlockDependencies.remove(ga);
        try {
            if (lookups != null) {
                for (Lookup lookup : lookups) {
                    List<MavenRepository> repositories = lookup.getRepositories() == null ? scannedRepositories(acc, ga) : lookup.getRepositories();
                    String currentVersion = lookup.getCurrentVersion();
                    if (currentVersion == null && !lookup.isVersionless()) {
                        // A script without a resolved model, as in `buildSrc`, can still set the variable itself
                        currentVersion = scanned.stream().filter(Objects::nonNull).findFirst().orElse(null);
                    }
                    String selected = lookup.isVersionless() ?
                            selectVersion(lookup.getVersions(), ga, currentVersion, repositories, ctx) :
                            upgradeVersion(lookup.getVersions(), ga, currentVersion, repositories, ctx);
                    if (selected != null || !lookup.isVersionless()) {
                        acc.gaToNewVersion.put(ga, selected);
                        return selected;
                    }
                }
            }
            if (inBlock != null) {
                ProjectRepositories root = inBlock.getRootRepositories();
                ProjectRepositories repositories = new ProjectRepositories(
                        projectsBlockRepositories(root.getRepositories(), inBlock.getBlock(), acc),
                        root.getClasspathRepositories());
                String selected = selectVersion(acc, ga, inBlock.getVersion(),
                        repositories.forConfiguration(inBlock.getConfigurationName()), ctx);
                acc.gaToNewVersion.put(ga, selected);
                return selected;
            }
        } catch (MavenDownloadingException e) {
            acc.gaToNewVersion.put(ga, e);
            return e;
        }
        return null;
    }

    private static @Nullable String modelConstraintVersion(GroupArtifact ga, String configName, @Nullable GradleProject gradleProject) {
        GradleDependencyConfiguration configuration = gradleProject == null ? null : gradleProject.getConfiguration(configName);
        if (configuration != null) {
            for (GradleDependencyConstraint constraint : configuration.getConstraints()) {
                if (ga.equals(new GroupArtifact(constraint.getGroupId(), constraint.getArtifactId()))) {
                    return Stream.of(constraint.getStrictVersion(), constraint.getRequiredVersion(), constraint.getPreferredVersion())
                            .filter(version -> !StringUtils.isBlank(version))
                            .findFirst().orElse(null);
                }
            }
        }
        return null;
    }

    /**
     * The version for a declaration that can't follow its variable, which starts from the version that declaration has now.
     */
    private @Nullable String selectInsteadOfVariable(DependencyVersionState acc, GroupArtifact ga, String variable, @Nullable String requested,
                                                     @Nullable List<MavenRepository> repositories, ExecutionContext ctx) throws MavenDownloadingException {
        if (isSuperseded(acc, ga, ctx)) {
            return null;
        }
        Set<@Nullable String> currentVersions = requested != null ? singleton(requested) :
                acc.variableValues.getOrDefault(variable, singleton(null));
        if (repositories == null || repositories.isEmpty()) {
            repositories = scannedRepositories(acc, ga);
        }
        String selected = null;
        for (String currentVersion : currentVersions) {
            String upgraded = upgradeVersion(versions(), ga, currentVersion, repositories, ctx);
            if (upgraded == null || selected != null && !selected.equals(upgraded)) {
                return null;
            }
            selected = upgraded;
        }
        return selected;
    }

    /**
     * Whether the scan found a declaration this recipe can choose a version for, even if there is nothing newer.
     */
    private boolean hasNewVersion(DependencyVersionState acc, GroupArtifact ga, ExecutionContext ctx) {
        newVersion(acc, ga, ctx);
        return acc.gaToNewVersion.containsKey(ga);
    }

    private boolean hasNoNewVersions(DependencyVersionState acc, ExecutionContext ctx) {
        for (GroupArtifact ga : new ArrayList<>(acc.lookups.keySet())) {
            if (!acc.gaToNewVersion.isEmpty()) {
                return false;
            }
            newVersion(acc, ga, ctx);
        }
        for (GroupArtifact ga : new ArrayList<>(acc.projectsBlockDependencies.keySet())) {
            if (!acc.gaToNewVersion.isEmpty()) {
                return false;
            }
            newVersion(acc, ga, ctx);
        }
        return acc.gaToNewVersion.isEmpty();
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

    /**
     * Adds what the markers recorded to what the scan read from the files, once all of them have been scanned.
     */
    private static void useRecordedVersions(DependencyVersionState acc) {
        if (!acc.recordedVersionsUsed.compareAndSet(false, true)) {
            return;
        }
        for (ScannedCatalog catalog : acc.possibleCatalogs) {
            if (acc.recorded.isCatalog(catalog.getFile())) {
                catalog.addTo(acc);
            }
        }
        findVariableSources(acc);
        acc.variableSources.forEach(acc.shared::isSetFrom);
        acc.recorded.getUses().forEach((name, dependencies) -> {
            Set<String> values = acc.variableValues.getOrDefault(name, emptySet());
            if (!values.isEmpty()) {
                dependencies.values().forEach(uses -> uses.forEach(use -> acc.shared.uses(use.getBuildFile(), name)));
                dependencies.forEach((ga, uses) -> {
                    if (!isTraced(name, ga, acc)) {
                        uses.forEach(use -> addRecordedUse(name, values, ga, use, acc));
                    }
                });
            }
        });
    }

    /**
     * A variable without a value in any file, such as an entry of a map that a plugin fills, stands for the version that
     * everything using it is recorded to come from.
     */
    private static void findVariableSources(DependencyVersionState acc) {
        Set<String> variables = new LinkedHashSet<>(acc.variableNames.keySet());
        variables.addAll(acc.affixedDeclarations.keySet());
        variables.removeAll(acc.variableValues.keySet());
        for (String variable : variables) {
            String setFrom = setFrom(variable, acc);
            if (setFrom != null) {
                acc.variableSources.put(variable, setFrom);
                continue;
            }
            Set<GroupArtifact> users = new LinkedHashSet<>(acc.variableNames.getOrDefault(variable, emptyMap()).keySet());
            acc.affixedDeclarations.getOrDefault(variable, emptySet()).forEach(declaration -> users.add(declaration.getGa()));
            Set<String> sources = new HashSet<>();
            users.forEach(ga -> sources.addAll(acc.recorded.getNames(ga)));
            sources.retainAll(acc.variableValues.keySet());
            if (sources.size() == 1) {
                acc.variableSources.put(variable, sources.iterator().next());
            }
        }
        acc.variableSources.forEach((variable, source) -> {
            for (Map<String, Map<GroupArtifact, Set<String>>> usages : asList(acc.variableNames, acc.versionPropNameToGA)) {
                usages.getOrDefault(variable, emptyMap()).forEach((ga, configurations) -> usages
                        .computeIfAbsent(source, k -> new HashMap<>())
                        .computeIfAbsent(ga, k -> new HashSet<>())
                        .addAll(configurations));
            }
            if (acc.affixedDeclarations.containsKey(variable)) {
                acc.affixedDeclarations.computeIfAbsent(source, k -> new LinkedHashSet<>()).addAll(acc.affixedDeclarations.get(variable));
            }
        });
    }

    /**
     * Follows a variable that is set from another one to the one with a value. Null when it is set from several.
     */
    private static @Nullable String setFrom(String variable, DependencyVersionState acc) {
        Set<String> followed = new HashSet<>();
        String name = variable;
        while (followed.add(name) && !acc.variableValues.containsKey(name)) {
            Set<String> aliases = acc.variableAliases.getOrDefault(name, emptySet());
            if (aliases.size() != 1) {
                return null;
            }
            name = aliases.iterator().next();
        }
        return acc.variableValues.containsKey(name) ? name : null;
    }

    /**
     * Whether the files alone show that a dependency uses a version.
     */
    private static boolean isTraced(String name, GroupArtifact ga, DependencyVersionState acc) {
        return acc.variableNames.getOrDefault(name, emptyMap()).containsKey(ga) ||
                acc.catalogVersionLibraries.getOrDefault(name, emptySet()).contains(ga) ||
                acc.affixedDeclarations.getOrDefault(name, emptySet()).stream().anyMatch(declaration -> ga.equals(declaration.getGa())) ||
                acc.catalogVersionsOfPlugins.contains(name) && RecordedVersions.pluginId(ga) != null;
    }

    private static void addRecordedUse(String name, Set<String> values, GroupArtifact ga, RecordedVersions.Use use, DependencyVersionState acc) {
        Set<Declaration> declarations = acc.declarations.computeIfAbsent(ga, k -> new LinkedHashSet<>());
        if (declarations.stream().anyMatch(declaration -> use.getBuildFile().equals(declaration.getBuildFile()) &&
                use.getConfigurationName().equals(declaration.getConfigurationName()) && use.isConstraint() == declaration.isConstraint())) {
            return;
        }
        String version = use.getVersion();
        AffixedVersion affixed = values.contains(version) ? null : AffixedVersion.of(ga, name, values, version);
        if (affixed == null && !values.contains(version)) {
            acc.untraceableVariables.add(name);
            return;
        }
        Declaration declaration = new Declaration(use.getBuildFile(), use.getProjectPath(), null, use.getConfigurationName(),
                use.isConstraint(), ga, null, affixed == null ? name : null, affixed, use.getRepositories());
        declarations.add(declaration);
        acc.onlyRecorded.computeIfAbsent(use.getBuildFile(), k -> new HashSet<>()).add(ga);
        if (affixed != null) {
            acc.affixedDeclarations.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(declaration);
            return;
        }
        for (Map<String, Map<GroupArtifact, Set<String>>> usages : asList(acc.variableNames, acc.versionPropNameToGA)) {
            usages.computeIfAbsent(name, k -> new HashMap<>()).computeIfAbsent(ga, k -> new HashSet<>()).add(use.getConfigurationName());
        }
    }

    // Recorded like a version variable so the shared-variable guard vets the other artifacts the property governs.
    private void resolveBomCandidates(DependencyVersionState acc, ExecutionContext ctx) {
        if (!acc.bomCandidatesResolved.compareAndSet(false, true)) {
            return;
        }
        Map<BomCandidate, SpringBomProperty> properties = new LinkedHashMap<>();
        for (BomCandidate candidate : acc.bomCandidates) {
            SpringBomProperty.Project project = acc.bomCandidateProjects.get(candidate.getProjectKey());
            SpringBomProperty property = SpringBomProperty.find(project, acc.scriptImportedBoms, candidate.getGa(), ctx);
            if (property != null) {
                properties.put(candidate, property);
                acc.governedTogether.computeIfAbsent(candidate.getGa(), k -> new LinkedHashSet<>())
                        .addAll(property.governedOnClasspath(project, candidate.getGa()).keySet());
            }
        }
        for (Map.Entry<BomCandidate, SpringBomProperty> governedCandidate : properties.entrySet()) {
            BomCandidate candidate = governedCandidate.getKey();
            SpringBomProperty property = governedCandidate.getValue();
            SpringBomProperty.Project project = acc.bomCandidateProjects.get(candidate.getProjectKey());
            GroupArtifact ga = candidate.getGa();
            String selected;
            try {
                selected = selectVersion(acc, ga, candidate.getResolvedVersion(),
                        project.getRepositories().forConfiguration(candidate.getConfigurationName()), ctx);
            } catch (MavenDownloadingException e) {
                continue;
            }
            if (selected == null || selected.equals(candidate.getResolvedVersion())) {
                continue;
            }
            DependencyPlan plan = DependencyPlan.current(ctx);
            // An override that the build already has would outlast the BOM's upgrade
            if (plan != null && !acc.declaredExtProperties.contains(property.getName()) &&
                    !acc.gradlePropertiesKeys.contains(property.getName()) &&
                    plan.isManagedLater(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), candidate.getResolvedVersion()),
                            selected, property.getBom(), project.getRepositories().getRepositories(),
                            project.getRepositories().getClasspathRepositories(), requested(), ctx)) {
                continue;
            }
            acc.gaToNewVersion.put(ga, selected);
            if (acc.bomPropertiesPerModule.computeIfAbsent(candidate.getProjectKey(), k -> new HashSet<>()).add(property.getName())) {
                acc.shared.governs(acc.source(property.getName()), property.getGoverned());
            }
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
     *       to the same concrete version, or have a newer version on that line in common.</li>
     *   <li>Resolution for untargeted neighbours: the agreed version must be published for every
     *       dependency that shares the variable but is not matched by the recipe. This protects
     *       the original concern of PR #7491 (don't bump a shared variable to a version that does
     *       not exist for one of its sharers) while restoring pre-#7491 GString preservation
     *       whenever the bump is safe. A dependency adding text to the variable, like
     *       {@code ${v}-alpha}, needs that version published, whether the recipe matches it or not.</li>
     * </ol>
     * A neighbour is looked up in the repositories of a project declaring it, so that every file sharing the variable
     * gets the same answer, whichever is visited first.
     * <p>
     * {@code currentVersion} is the version the variable holds now, so that a selector relative to
     * it such as {@code latest.patch} resolves against the real version rather than a stand-in.
     */
    private @Nullable String safeUpdatedVersion(
            String variable,
            DependencyMatcher dependencyMatcher,
            DependencyVersionState acc,
            @Nullable GradleProject gradleProject,
            @Nullable String currentVersion,
            ExecutionContext ctx) {
        return acc.shared.isUsedByOthers(acc.source(variable), ctx) ? null :
                agreedVersion(variable, dependencyMatcher, acc, gradleProject, currentVersion, ctx);
    }

    /**
     * Like {@link #safeUpdatedVersion}, for a module that can be given its own value when others use the variable too.
     */
    private @Nullable String agreedVersion(
            String variable,
            DependencyMatcher dependencyMatcher,
            DependencyVersionState acc,
            @Nullable GradleProject gradleProject,
            @Nullable String currentVersion,
            ExecutionContext ctx) {
        String varName = acc.source(variable);
        Map<GroupArtifact, Set<String>> usages = acc.variableNames.get(varName);
        if (usages == null || usages.isEmpty() || acc.catalogVersionsOfPlugins.contains(varName) ||
                acc.untraceableVariables.contains(varName)) {
            return null;
        }
        if (acc.catalogVersionLibraries.containsKey(varName)) {
            usages = new HashMap<>(usages);
            for (GroupArtifact library : acc.catalogVersionLibraries.get(varName)) {
                usages.putIfAbsent(library, emptySet());
            }
        }
        Set<String> values = acc.variableValues.getOrDefault(varName, emptySet());
        String onlyValue = values.size() == 1 ? values.iterator().next() : null;
        if (currentVersion == null && isSingleVersion(onlyValue)) {
            currentVersion = onlyValue;
        }
        Set<@Nullable String> selections = new LinkedHashSet<>();
        Set<GroupArtifact> targeted = new LinkedHashSet<>();
        List<Map.Entry<GroupArtifact, Set<String>>> untargetedNeighbours = new ArrayList<>();
        for (Map.Entry<GroupArtifact, Set<String>> entry : usages.entrySet()) {
            GroupArtifact ga = entry.getKey();
            if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId())) {
                untargetedNeighbours.add(entry);
                continue;
            }
            Object cached = newVersion(acc, ga, ctx);
            if (cached instanceof Exception) {
                return null;
            }
            String selected;
            if (cached instanceof String && (currentVersion == null || scannedVersions(acc, ga).size() == 1)) {
                selected = (String) cached;
            } else {
                // The build has this dependency at several versions, and the cached one may be for another of them.
                // Not cached: happens for GAs the matcher targets but which were not encountered
                // in a regular dependencies {} block (only via a shared variable). Resolve now.
                Set<String> configs = entry.getValue();
                String configName = configs == null ? null : configs.stream().findFirst().orElse(null);
                try {
                    selected = selectVersion(acc, ga, currentVersion == null ?
                            RequestedVersion.find(ga, configName, gradleProject, null) : currentVersion,
                            gradleProject == null ? scannedRepositories(acc, ga) : repositories(gradleProject, configName), ctx);
                } catch (MavenDownloadingException e) {
                    return null;
                }
            }
            if (selected == null && isSuperseded(acc, ga, ctx)) {
                return null;
            }
            selections.add(selected);
            targeted.add(ga);
        }
        // Variables with several values get no common version, as a declaration can't tell which of them it follows
        String agreedVersion = selections.size() == 1 ? selections.iterator().next() :
                selections.isEmpty() || onlyValue == null ? null : selectTogether(acc, targeted, onlyValue, ctx);
        if (agreedVersion == null || agreedVersion.equals(onlyValue)) {
            return agreedVersion;
        }
        if (untargetedNeighbours.isEmpty() && !acc.affixedDeclarations.containsKey(varName)) {
            return agreedVersion;
        }
        Map<String, Boolean> published = acc.publishedForNeighbours.computeIfAbsent(varName, k -> new HashMap<>());
        Boolean safe = published.get(agreedVersion);
        if (safe == null) {
            safe = isVersionPublishedForAll(varName, agreedVersion, untargetedNeighbours, acc, gradleProject, ctx);
            published.put(agreedVersion, safe);
        }
        return safe ? agreedVersion : null;
    }

    /**
     * The newest version that all of these have, when the newest of each differs. It can be the one they have now.
     */
    private @Nullable String selectTogether(DependencyVersionState acc, Set<GroupArtifact> gas, String currentVersion, ExecutionContext ctx) {
        List<Object> key = asList(currentVersion, gas);
        Optional<String> selected = acc.selectedTogether.get(key);
        if (selected == null) {
            Map<GroupArtifact, List<MavenRepository>> repositories = new LinkedHashMap<>();
            for (GroupArtifact ga : gas) {
                List<MavenRepository> scanned = scannedRepositories(acc, ga);
                repositories.put(ga, scanned == null ? emptyList() : scanned);
            }
            try {
                selected = Optional.ofNullable(versions().upgradeTogether(repositories, currentVersion, new MavenPomDownloader(ctx), ctx));
            } catch (MavenDownloadingException e) {
                selected = Optional.empty();
            }
            acc.selectedTogether.put(key, selected);
        }
        return selected.orElse(null);
    }

    /**
     * The version a catalog version moves to when the newest of each library using it differs.
     */
    private @Nullable String selectCatalogVersion(@Nullable String catalogVersion, String currentVersion, DependencyVersionState acc,
                                                  UpgradeScope scope, ExecutionContext ctx) {
        Set<GroupArtifact> libraries = acc.catalogVersionLibraries.getOrDefault(catalogVersion, emptySet());
        if (libraries.size() < 2 || acc.catalogVersionsOfPlugins.contains(catalogVersion) || acc.variableNames.containsKey(catalogVersion) ||
                !singleton(currentVersion).equals(acc.variableValues.get(catalogVersion))) {
            return null;
        }
        DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
        for (GroupArtifact ga : libraries) {
            if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) || !scope.includesCatalogLibrary(ga) ||
                    isSuperseded(acc, ga, ctx)) {
                return null;
            }
        }
        return selectTogether(acc, libraries, currentVersion, ctx);
    }

    /**
     * Returns {@code true} only when {@code agreedVersion} is listed in the Maven metadata of every
     * untargeted neighbour, and with the text around the variable for every dependency adding some. Any unresolvable metadata or missing version disqualifies the bump and
     * causes the caller to fall back to the detach-to-literal path.
     */
    private boolean isVersionPublishedForAll(
            String varName,
            String agreedVersion,
            List<Map.Entry<GroupArtifact, Set<String>>> untargetedNeighbours,
            DependencyVersionState acc,
            @Nullable GradleProject gradleProject,
            ExecutionContext ctx) {
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        for (Map.Entry<GroupArtifact, Set<String>> entry : untargetedNeighbours) {
            GroupArtifact ga = entry.getKey();
            Set<String> configs = entry.getValue();
            String configName = configs == null ? null : configs.stream().findFirst().orElse(null);
            ProjectRepositories repositories = null;
            for (Declaration declaration : acc.declarations.getOrDefault(ga, emptySet())) {
                if (declaration.getVersionVariable() != null && varName.equals(acc.source(declaration.getVersionVariable())) &&
                        declaration.getRepositories() != null) {
                    repositories = declaringRepositories(declaration, acc);
                    break;
                }
            }
            if (!isPublished(ga, agreedVersion, configName, repositories, acc, gradleProject, downloader, ctx)) {
                return false;
            }
        }
        for (Declaration declaration : acc.affixedDeclarations.getOrDefault(varName, emptySet())) {
            String version = requireNonNull(declaration.getAffixedVersion()).withValue(agreedVersion);
            if (!isPublished(declaration.getGa(), version, declaration.getConfigurationName(),
                    declaringRepositories(declaration, acc), acc, gradleProject, downloader, ctx)) {
                return false;
            }
        }
        return true;
    }

    private boolean isPublished(GroupArtifact ga, String version, @Nullable String configuration,
                                @Nullable ProjectRepositories declaring, DependencyVersionState acc,
                                @Nullable GradleProject gradleProject, MavenPomDownloader downloader, ExecutionContext ctx) {
        ProjectRepositories repositories = declaring != null ? declaring :
                gradleProject == null || StringUtils.isBlank(gradleProject.getPath()) ? acc.repositories.get() : ProjectRepositories.of(gradleProject);
        if (repositories == null) {
            return false;
        }
        return VersionSelector.isPublished(new GroupArtifactVersion(ga.getGroupId(), ga.getArtifactId(), version),
                downloader, repositories.forConfiguration(configuration));
    }

    @RequiredArgsConstructor
    private class UpdateGradle extends JavaVisitor<ExecutionContext> {
        final DependencyVersionState acc;
        final SharedVersionScope scope;

        @Nullable
        GradleProject gradleProject;

        @Nullable
        List<GroupArtifact> newlyManaged;

        @Nullable
        List<GroupArtifact> noLongerManaged;

        /**
         * What a platform version that was passed over last managed each of those at.
         */
        final Map<GroupArtifact, @Nullable String> lastManagedVersions = new HashMap<>();

        /**
         * The versions this visit wrote on declarations, by the configuration that declares them.
         */
        final Map<String, Map<GroupArtifact, String>> declaredVersions = new HashMap<>();

        /**
         * The versions this visit wrote on constraints, by the configuration that declares them.
         */
        final Map<String, Map<GroupArtifact, String>> constraintVersions = new HashMap<>();

        /**
         * The version each variable of the script was changed to.
         */
        final Map<String, String> updatedVariables = new HashMap<>();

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
                lastManagedVersions.clear();
                declaredVersions.clear();
                constraintVersions.clear();
                updatedVariables.clear();
                gradleProject = original.getMarkers().findFirst(GradleProject.class)
                        .orElse(null);
                JavaSourceFile sourceFile = applyPluginProvidedDependencies(original, ctx);
                JavaSourceFile result = declareBomProperties((JavaSourceFile) super.visit(sourceFile, ctx), ctx);
                if (result != original && gradleProject != null) {
                    JavaSourceSet.markDirty(ctx, gradleProject.getProjectName());
                }
                return result;
            }
            return super.visit(tree, ctx);
        }

        /**
         * Tells without having to resolve a project again that an earlier recipe changed.
         */
        private boolean mayResolveTarget(SourceFile buildFile, GradleProject project) {
            return acc.resolvesTarget.contains(buildFile.getSourcePath()) || project.getConfigurations().stream()
                    .flatMap(c -> c.getPluginDeclared().stream())
                    .anyMatch(added -> dependencyMatcher.matches(added.getGroupId(), added.getArtifactId()));
        }

        /**
         * Scans for and applies plugin-provided direct dependencies that are not declared in the build script.
         * A dependency is considered plugin-provided if it appears in resolved dependencies but was not
         * found during the AST scan (not in acc.configurationPerGAPerModule).
         */
        private JavaSourceFile applyPluginProvidedDependencies(JavaSourceFile sourceFile, ExecutionContext ctx) {
            if (gradleProject == null || !scope.isApplicable() || !mayResolveTarget(sourceFile, gradleProject)) {
                return sourceFile;
            }

            for (GradleDependencyConfiguration configuration : gradleProject.getConfigurations()) {
                if (!configuration.isCanBeResolved() || !scope.includesConfiguration(sourceFile, configuration)) {
                    continue;
                }

                for (ResolvedDependency resolved : configuration.getDirectResolved()) {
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
                        String selectedVersion = selectVersion(acc, ga, resolved.getVersion(),
                                repositories(gradleProject, configuration.getName()), ctx);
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
         * A value set elsewhere that has to stay for other modules is overridden here.
         */
        private JavaSourceFile declareBomProperties(JavaSourceFile cu, ExecutionContext ctx) {
            if (gradleProject == null || !scope.isApplicable()) {
                return cu;
            }
            Set<String> bomProperties = acc.bomPropertiesPerModule.getOrDefault(getGradleProjectKey(gradleProject), emptySet());
            Set<String> declaredInScript = bomProperties.isEmpty() ? emptySet() : SpringBomProperty.declaredProperties(cu);
            for (String property : bomProperties) {
                boolean declaredElsewhere = acc.gradlePropertiesKeys.contains(property) || acc.declaredExtProperties.contains(property);
                if (declaredInScript.contains(property) ||
                        declaredElsewhere && !acc.shared.isUsedByOthers(acc.source(property), ctx)) {
                    continue;
                }
                String version = agreedVersion(property, dependencyMatcher, acc, gradleProject, null, ctx);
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
            if (tree instanceof JavaSourceFile) {
                JavaSourceFile cu = (JavaSourceFile) tree;
                if (!acc.variableNames.isEmpty()) {
                    // Update properties using the ExtraProperty trait
                    cu = (JavaSourceFile) new ExtraProperty.Matcher()
                            .matchVariableDeclarations(true)
                            .qualifiedNames(true)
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
                                updatedVariables.put(variableName, selectedVersion);
                                return prop.withValue(selectedVersion).getTree();
                            })
                            .visitNonNull(cu, ctx);
                }
                return cu;
            }
            GradleDependency library = libraryInMap(tree, getCursor());
            if (library != null) {
                return ((G.MapEntry) tree).withValue(updateLibraryInMap(library, ctx));
            }
            if (!scope.isApplicable()) {
                return tree;
            }
            ToolVersion tool = ToolVersion.of(tree, getCursor());
            if (tool != null) {
                return updateToolVersion(tool, ctx);
            }
            PinnedVersion pinned = PinnedVersion.of(tree, getCursor());
            if (pinned != null) {
                return updatePinnedVersion(pinned, ctx);
            }
            GradleDependency forced = forcedModule(tree, getCursor());
            return forced == null ? tree : updateLibraryInMap(forced, ctx);
        }

        private J updateToolVersion(ToolVersion tool, ExecutionContext ctx) {
            String version = tool.getVersion();
            for (GroupArtifact ga : tool.getArtifacts()) {
                if (isSingleVersion(version) && dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) &&
                    scope.includesCatalogLibrary(ga)) {
                    try {
                        String selected = selectVersion(acc, ga, version, scannedRepositories(acc, ga), ctx);
                        return selected == null || selected.equals(version) ? tool.getTree() : tool.withVersion(selected);
                    } catch (MavenDownloadingException e) {
                        return Markup.warn(tool.getTree(), e);
                    }
                }
            }
            return tool.getTree();
        }

        /**
         * The rule moves when everything it pins can move to the same version.
         */
        private J updatePinnedVersion(PinnedVersion pinned, ExecutionContext ctx) {
            String version = pinned.getVersion();
            Set<GroupArtifact> artifacts = pinnedArtifacts(pinned, gradleProject);
            if (artifacts.isEmpty() || !isSingleVersion(version)) {
                return pinned.getTree();
            }
            for (GroupArtifact ga : artifacts) {
                if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) || !scope.includesCatalogLibrary(ga)) {
                    return pinned.getTree();
                }
            }
            Set<@Nullable String> selected = new HashSet<>();
            try {
                for (GroupArtifact ga : artifacts) {
                    selected.add(selectVersion(acc, ga, version, scannedRepositories(acc, ga), ctx));
                }
            } catch (MavenDownloadingException e) {
                return Markup.warn(pinned.getTree(), e);
            }
            String newVersion = selected.size() == 1 ? selected.iterator().next() : null;
            return newVersion == null || newVersion.equals(version) ? pinned.getTree() : pinned.withVersion(newVersion);
        }

        private Expression updateLibraryInMap(GradleDependency library, ExecutionContext ctx) {
            Expression notation = library.getTree().getArguments().get(0);
            GroupArtifact ga = new GroupArtifact(library.getDeclaredGroupId(), library.getDeclaredArtifactId());
            if (!dependencyMatcher.matches(ga.getGroupId(), ga.getArtifactId()) || !scope.includesCatalogLibrary(ga) ||
                AffixedVersion.of(library.getTree(), library.getCursor()) != null) {
                return notation;
            }
            String variable = versionVariable(library);
            String selected = null;
            try {
                if (variable == null) {
                    String version = library.getDeclaredVersion();
                    if (isSingleVersion(version)) {
                        selected = selectVersion(acc, ga, version, scannedRepositories(acc, ga), ctx);
                    }
                } else if (safeUpdatedVersion(variable, dependencyMatcher, acc, gradleProject, ctx) == null) {
                    // Other libraries that use the variable can't move with it
                    selected = selectInsteadOfVariable(acc, ga, variable, null,
                            repositories(gradleProject, library.getConfigurationName()), ctx);
                }
            } catch (MavenDownloadingException e) {
                return Markup.warn(notation, e);
            }
            return selected == null ? notation : library.withDeclaredVersion(selected).getTree().getArguments().get(0);
        }

        @Override
        public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
            J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

            GradleMultiDependency multiDependency = GradleMultiDependency.matcher()
                    .matcher(dependencyMatcher)
                    .constraints(scope.includesConstraints())
                    .get(getCursor())
                    .orElse(null);
            if (multiDependency != null) {
                m = multiDependency.map(dep -> {
                    if (!scope.includes(dep)) {
                        return dep.getTree();
                    }
                    GroupArtifact ga = new GroupArtifact(dep.getGroupId(), dep.getArtifactId());
                    if ((dep.isConstraint() || isVersionInBlock(dep)) && versionVariable(dep) == null &&
                            !isSingleVersion(dep.getDeclaredVersion())) {
                        return dep.getTree();
                    }
                    if (dep.getDeclaredVersion() == null && versionVariable(dep) == null && !dep.isPlatform() &&
                            platformManagedVersion(ga, dep.getConfigurationName(), ctx) == null) {
                        // Nothing here to upgrade, so don't look for a newer version
                        return dep.getTree();
                    }
                    Object scanResult = newVersion(acc, ga, ctx);
                    if (scanResult instanceof Exception) {
                        return Markup.warn(dep.getTree(), (Exception) scanResult);
                    }
                    return updateDependency(dep, ctx);
                });
            }

            SpringDependencyManagementPluginEntry bomEntry = new SpringDependencyManagementPluginEntry.Matcher()
                    .groupId(groupId)
                    .artifactId(artifactId)
                    .get(getCursor())
                    .orElse(null);
            if (bomEntry != null && scope.isApplicable()) {
                String versionVariable = ExtraProperty.Matcher.referenceName(bomEntry.getVersionVariable());
                if (versionVariable == null) {
                    m = updateBomEntry(bomEntry, ctx);
                } else if ("dependency".equals(m.getSimpleName()) && hasManagedVersion(gradleProject, bomEntry) &&
                        safeUpdatedVersion(versionVariable, dependencyMatcher, acc, gradleProject,
                                managedVersion(gradleProject, new GroupArtifact(bomEntry.getGroup(),
                                        bomEntry.getArtifacts().iterator().next())), ctx) == null) {
                    m = detachBomEntry(m, bomEntry, ctx);
                }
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
            if (newVersion(acc, new GroupArtifact(declaredGroupId, declaredArtifactId), ctx) instanceof Exception) {
                // Can't mark warning on a synthetic tree, so just return unchanged
                return dependency.getTree();
            }

            GradleProject resolvingProject = gradleProject;
            String block = enclosingProjectsBlock(dependency.getCursor());
            if (resolvingProject != null && block != null && ":".equals(resolvingProject.getPath())) {
                resolvingProject = resolvingProject.withMavenRepositories(
                        projectsBlockRepositories(resolvingProject.getMavenRepositories(), block, acc));
            }

            // Handle variable references
            String versionVariable = versionVariable(dependency);
            if (versionVariable != null) {
                if (safeUpdatedVersion(versionVariable, dependencyMatcher, acc, gradleProject, ctx) != null) {
                    // Variable is safe to update — leave the call site referencing it; postVisit / UpdateProperties will rewrite the variable.
                    return dependency.getTree();
                }
                // The variable is shared with another dependency that this upgrade does not target,
                // or the new version does not resolve uniformly across all sharers. Detach this
                // call site to a literal version so its neighbours stay on a working version.
                try {
                    GroupArtifact ga = new GroupArtifact(declaredGroupId, declaredArtifactId);
                    String configName = dependency.getConfigurationName();
                    String requested = dependency.isConstraint() ? modelConstraintVersion(ga, configName, resolvingProject) :
                            RequestedVersion.find(ga, configName, resolvingProject, null);
                    String selected = selectInsteadOfVariable(acc, ga, versionVariable, requested,
                            repositories(resolvingProject, configName), ctx);
                    if (selected == null) {
                        return dependency.getTree();
                    }
                    recordWritten(dependency.isConstraint() ? constraintVersions : declaredVersions, dependency, selected);
                    return dependency.withDeclaredVersion(selected).getTree();
                } catch (MavenDownloadingException e) {
                    return dependency.getTree();
                }
            }

            // If version starts with $, it's a variable reference we can't handle directly
            if (currentVersion != null && currentVersion.startsWith("$")) {
                return dependency.getTree();
            }

            // Select the new version
            String selectedVersion;
            try {
                String configName = dependency.getConfigurationName();

                if (currentVersion == null) {
                    GroupArtifact ga = new GroupArtifact(declaredGroupId, declaredArtifactId);
                    if (dependency.isPlatform()) {
                        selectedVersion = selectVersion(acc, ga, RequestedVersion.find(ga, configName, resolvingProject, null),
                                repositories(resolvingProject, configName), ctx);
                    } else {
                        // A version the build never declares is ours to pin only when a platform supplies it.
                        // One supplied by a constraint belongs to UpgradeTransitiveDependencyVersion.
                        String managedVersion = platformManagedVersion(ga, configName, ctx);
                        if (managedVersion == null) {
                            return dependency.getTree();
                        }
                        selectedVersion = selectVersion(acc, ga, managedVersion, repositories(resolvingProject, configName), ctx);
                        if (managedVersion.equals(selectedVersion)) {
                            return dependency.getTree();
                        }
                    }
                } else {
                    GroupArtifact ga = new GroupArtifact(declaredGroupId, declaredArtifactId);
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    if (plan != null && !plan.wasScanned(DependencyPlan.DEPENDENCY, ga) &&
                            plan.isSupersededIn(getCursor().firstEnclosingOrThrow(SourceFile.class), DependencyPlan.DEPENDENCY,
                                    new GroupArtifactVersion(declaredGroupId, declaredArtifactId, currentVersion),
                                    repositories(resolvingProject, configName), requested(),
                                    UpgradeDependencyVersion.this::selectPlanned, ctx)) {
                        return dependency.getTree();
                    }
                    List<MavenRepository> repositories = repositories(resolvingProject, configName);
                    if (dependency.isConstraint() && (repositories == null || repositories.isEmpty())) {
                        repositories = scannedRepositories(acc, ga);
                    }
                    selectedVersion = selectVersion(acc, ga, currentVersion, repositories, ctx);
                }

                if (selectedVersion == null || (currentVersion != null && currentVersion.equals(selectedVersion))) {
                    return dependency.getTree();
                }
            } catch (MavenDownloadingException e) {
                return dependency.getTree();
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
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    if (plan != null) {
                        GroupArtifact platform = new GroupArtifact(declaredGroupId, declaredArtifactId);
                        for (GroupArtifact ga : noLongerManaged) {
                            lastManagedVersions.put(ga, plan.lastManagedVersion(DependencyPlan.DEPENDENCY, platform, platform, ga,
                                    resolvingProject.getMavenRepositories(), ctx));
                        }
                    }

                    newlyManaged = new ArrayList<>(newPlatformManaged);
                    newlyManaged.removeAll(oldPlatformManaged);
                }
            } catch (MavenDownloadingException ignored) {
                // If we can't download the POM, we can still just upgrade the dependency version
            }

            recordWritten(dependency.isConstraint() ? constraintVersions : declaredVersions, dependency, selectedVersion);
            return dependency.withDeclaredVersion(selectedVersion).getTree();
        }

        private void recordWritten(Map<String, Map<GroupArtifact, String>> written, GradleDependency dependency, String version) {
            written.computeIfAbsent(dependency.getConfigurationName(), k -> new HashMap<>())
                    .put(new GroupArtifact(dependency.getDeclaredGroupId(), dependency.getDeclaredArtifactId()), version);
        }

        private @Nullable String platformManagedVersion(GroupArtifact ga, String configName, ExecutionContext ctx) {
            if (gradleProject == null) {
                return null;
            }
            GradleDependencyConfiguration configuration = gradleProject.getConfiguration(configName);
            if (configuration == null) {
                return null;
            }
            return configuration.getPlatformManagedVersion(ga, gradleProject.getMavenRepositories(), ctx, bomGa -> {
                Object upgradedBomVersion = newVersion(acc, bomGa, ctx);
                if (upgradedBomVersion instanceof String) {
                    return (String) upgradedBomVersion;
                }
                return null;
            });
        }

        /**
         * Updates a BOM entry with a literal version and returns the transformed method invocation.
         */
        private J.MethodInvocation updateBomEntry(SpringDependencyManagementPluginEntry bomEntry, ExecutionContext ctx) {
            String entryGroup = bomEntry.getGroup();

            for (String entryArtifact : bomEntry.getArtifacts()) {
                GroupArtifact ga = new GroupArtifact(entryGroup, entryArtifact);
                Object scanResult = newVersion(acc, ga, ctx);

                if (scanResult instanceof Exception) {
                    return Markup.warn(bomEntry.getTree(), (Exception) scanResult);
                }

                if (hasNewVersion(acc, ga, ctx) && bomEntry.getVersion() != null) {
                    String selectedVersion;
                    try {
                        selectedVersion = selectFromOwnVersion(bomEntry, entryArtifact, bomEntry.getVersion(), ctx);
                    } catch (MavenDownloadingException e) {
                        return Markup.warn(bomEntry.getTree(), e);
                    }
                    if (selectedVersion == null) {
                        continue;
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
                        return updated.getTree();
                    }
                }
            }

            return bomEntry.getTree();
        }

        private @Nullable String selectFromOwnVersion(SpringDependencyManagementPluginEntry bomEntry, String artifact,
                                                      String currentVersion, ExecutionContext ctx) throws MavenDownloadingException {
            List<MavenRepository> repositories;
            if (gradleProject == null) {
                ProjectRepositories scanned = acc.repositories.get();
                repositories = scanned == null ? null : scanned.getRepositories();
            } else {
                repositories = gradleProject.getMavenRepositories();
                String block = enclosingProjectsBlock(bomEntry.getCursor());
                if (block != null && ":".equals(gradleProject.getPath())) {
                    repositories = projectsBlockRepositories(repositories, block, acc);
                }
            }
            return selectVersion(acc, new GroupArtifact(bomEntry.getGroup(), artifact), currentVersion, repositories, ctx);
        }

        private J.MethodInvocation detachBomEntry(J.MethodInvocation m, SpringDependencyManagementPluginEntry bomEntry, ExecutionContext ctx) {
            String artifact = bomEntry.getArtifacts().iterator().next();
            String currentVersion = managedVersion(gradleProject, new GroupArtifact(bomEntry.getGroup(), artifact));
            String selectedVersion;
            try {
                selectedVersion = currentVersion == null ? null : selectFromOwnVersion(bomEntry, artifact, currentVersion, ctx);
            } catch (MavenDownloadingException e) {
                return m;
            }
            if (selectedVersion == null) {
                return m;
            }
            String notation = bomEntry.getGroup() + ":" + artifact + ":" + selectedVersion;
            return m.withArguments(ListUtils.mapFirst(m.getArguments(), arg -> {
                if (arg instanceof G.GString && ((G.GString) arg).getStrings().get(0) instanceof J.Literal) {
                    G.GString gString = (G.GString) arg;
                    J.Literal literal = (J.Literal) gString.getStrings().get(0);
                    return ChangeStringLiteral.withoutInterpolation(gString, literal.withValue(notation).withValueSource(notation));
                } else if (arg instanceof K.StringTemplate && ((K.StringTemplate) arg).getStrings().get(0) instanceof J.Literal) {
                    K.StringTemplate template = (K.StringTemplate) arg;
                    J.Literal literal = (J.Literal) template.getStrings().get(0);
                    return literal.withValue(notation)
                            .withValueSource(template.getDelimiter() + notation + template.getDelimiter())
                            .withPrefix(template.getPrefix());
                }
                return arg;
            }));
        }
    }


    private static @Nullable String managedVersion(@Nullable GradleProject gradleProject, GroupArtifact ga) {
        if (gradleProject == null) {
            return null;
        }
        SpringDependencyManagementPlugin plugin = gradleProject.getSpringDependencyManagementPlugin();
        return plugin == null ? null : plugin.getManagedVersions().get(ga.getGroupId() + ":" + ga.getArtifactId());
    }

    private static boolean hasManagedVersion(@Nullable GradleProject gradleProject, SpringDependencyManagementPluginEntry entry) {
        return entry.getArtifacts().stream()
                .allMatch(artifact -> managedVersion(gradleProject, new GroupArtifact(entry.getGroup(), artifact)) != null);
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
