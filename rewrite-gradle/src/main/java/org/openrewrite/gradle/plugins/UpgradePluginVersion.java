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
package org.openrewrite.gradle.plugins;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.*;
import org.openrewrite.gradle.internal.AffixedVersion;
import org.openrewrite.gradle.internal.ChangeStringLiteral;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.plugins.AppliedPlugins;
import org.openrewrite.gradle.internal.PluginClasspath;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.RecordedVersions;
import org.openrewrite.gradle.internal.RequestedVersion;
import org.openrewrite.gradle.internal.SpringManagedVersions;
import org.openrewrite.gradle.internal.VersionRead;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleSettings;
import org.openrewrite.gradle.trait.GradlePlugin;
import org.openrewrite.gradle.trait.VersionCatalog;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.properties.PropertiesVisitor;
import org.openrewrite.properties.tree.Properties;
import org.openrewrite.semver.Semver;
import org.openrewrite.toml.tree.Toml;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toSet;

@SuppressWarnings("DuplicatedCode")
@Value
@EqualsAndHashCode(callSuper = false)
public class UpgradePluginVersion extends ScanningRecipe<UpgradePluginVersion.DependencyVersionState> {
    private static final String GRADLE_PROPERTIES_FILE_NAME = "gradle.properties";

    @EqualsAndHashCode.Exclude
    MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

    @Option(displayName = "Plugin id",
            description = "The `ID` part of `plugin { ID }`, as a glob expression.",
            example = "com.jfrog.bintray")
    String pluginIdPattern;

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
                    "Setting 'version' to \"25-29\" can be paired with a metadata pattern of \"-jre\" to select Guava 29.0-jre",
            example = "-jre",
            required = false)
    @Nullable
    String versionPattern;

    String displayName = "Update a Gradle plugin by id";

    String description = "Update a Gradle plugin by id to a later version defined by the plugins DSL. " +
                "To upgrade a plugin dependency defined by `buildscript.dependencies`, use the `UpgradeDependencyVersion` " +
                "recipe instead.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        return validated;
    }

    public static class DependencyVersionState {
        Map<String, String> versionPropNameToPluginId = new HashMap<>();

        /**
         * What was selected for each targeted plugin, by the version it had.
         */
        Map<String, Map<String, Optional<String>>> selectedVersions = new HashMap<>();

        /**
         * The versions each targeted plugin has, and the repositories to look for others in.
         */
        Map<String, Set<String>> scannedVersions = new HashMap<>();
        Map<String, @Nullable ProjectRepositories> scannedRepositories = new HashMap<>();

        /**
         * Whether each plugin is left to a later recipe.
         */
        Map<String, Boolean> superseded = new HashMap<>();

        /**
         * The root project's repositories if it was scanned, otherwise the first one's, which a catalog resolves
         * against when no settings script was scanned.
         */
        AtomicReference<@Nullable ProjectRepositories> projectRepositories = new AtomicReference<>();
        AtomicReference<@Nullable ProjectRepositories> settingsRepositories = new AtomicReference<>();

        /**
         * The plugins whose version is written as each variable, whether this recipe targets them or not.
         */
        Map<String, Set<String>> pluginIdsByVariable = new HashMap<>();

        /**
         * The values each property is given in {@code gradle.properties} files.
         */
        Map<String, Set<String>> propertyValues = new HashMap<>();

        /**
         * The versions a settings script gives each targeted plugin.
         */
        Map<String, Set<String>> settingsPluginVersions = new HashMap<>();

        /**
         * The versions that build files give each targeted plugin before the upgrade, by plugin id and build file.
         */
        Map<String, Map<Path, Set<String>>> versionsInBuildFiles = new HashMap<>();

        AppliedPlugins.Classpaths classpaths = new AppliedPlugins.Classpaths();

        /**
         * The plugins of each version catalog, and the versions selected for them once a build file needs them.
         */
        Map<CatalogPlugins, @Nullable Map<String, String>> catalogs = new LinkedHashMap<>();

        /**
         * Where the markers of the build's projects say versions come from.
         */
        RecordedVersions recorded = new RecordedVersions();

        /**
         * Files that hold a catalog if a marker says so, as their names don't.
         */
        Map<Path, CatalogPlugins> possibleCatalogs = new LinkedHashMap<>();

        AtomicBoolean recordedVersionsUsed = new AtomicBoolean();
    }

    @Value
    static class CatalogPlugins {
        Map<String, String> versions;
        Map<String, String> versionRefs;
        Set<String> libraryVersionRefs;

        /**
         * The versions that none of the catalog's entries refer to, named as scripts read them.
         */
        Map<String, String> unreferenced;

        static CatalogPlugins of(VersionCatalog catalog) {
            Map<String, String> declarations = catalog.getVersionDeclarations();
            Map<String, String> versions = new LinkedHashMap<>();
            Map<String, String> versionRefs = new HashMap<>();
            catalog.getPluginVersions().forEach((id, plugin) -> {
                String version = plugin.getResolvedVersion(declarations);
                if (version != null) {
                    versions.put(id, version);
                }
                if (plugin.getVersionRef() != null) {
                    versionRefs.put(id, plugin.getVersionRef());
                }
            });
            Set<String> libraryVersionRefs = new HashSet<>();
            for (VersionCatalog.Entry library : catalog.getLibraryVersions().values()) {
                if (library.getVersionRef() != null) {
                    libraryVersionRefs.add(library.getVersionRef());
                }
            }
            Map<String, String> unreferenced = new LinkedHashMap<>();
            declarations.forEach((alias, version) -> {
                String name = catalogVersion(catalog, alias);
                if (name != null && !versionRefs.containsValue(alias) && !libraryVersionRefs.contains(alias)) {
                    unreferenced.put(name, version);
                }
            });
            return new CatalogPlugins(versions, versionRefs, libraryVersionRefs, unreferenced);
        }

        /**
         * Whether {@link VersionCatalog#withPluginVersions} moves a plugin, which it doesn't when that would move a
         * library or a plugin staying behind.
         */
        boolean moves(String pluginId, Map<String, String> selected) {
            String ref = versionRefs.get(pluginId);
            return ref == null || !libraryVersionRefs.contains(ref) && versionRefs.entrySet().stream()
                    .allMatch(other -> !ref.equals(other.getValue()) ||
                                       Objects.equals(selected.get(pluginId), selected.get(other.getKey())));
        }
    }

    private static @Nullable String catalogVersion(VersionCatalog catalog, String alias) {
        return catalog.getTree() instanceof Toml.Document ?
                VersionRead.catalogVersion(((Toml.Document) catalog.getTree()).getSourcePath(), alias) : null;
    }

    @Override
    public DependencyVersionState getInitialValue(ExecutionContext ctx) {
        return new DependencyVersionState();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(DependencyVersionState acc) {

        JavaVisitor<ExecutionContext> javaVisitor = new JavaVisitor<ExecutionContext>() {
            @Nullable
            private GradleProject gradleProject;

            @Nullable
            private GradleSettings gradleSettings;

            private final Map<String, String> localVariableValues = new HashMap<>();

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    gradleProject = tree.getMarkers().findFirst(GradleProject.class).orElse(null);
                    gradleSettings = tree.getMarkers().findFirst(GradleSettings.class).orElse(null);
                    if (gradleProject != null && (acc.projectRepositories.get() == null || ":".equals(gradleProject.getPath()))) {
                        acc.projectRepositories.set(ProjectRepositories.of(gradleProject));
                    }
                    if (gradleProject != null) {
                        acc.recorded.scan((SourceFile) tree, gradleProject);
                        acc.classpaths.scan((SourceFile) tree, gradleProject);
                    }
                    if (gradleSettings != null) {
                        acc.settingsRepositories.set(ProjectRepositories.of(gradleSettings));
                    }
                    localVariableValues.clear();
                }
                return super.visit(tree, ctx);
            }

            @Override
            public J visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                J.VariableDeclarations.NamedVariable v = (J.VariableDeclarations.NamedVariable) super.visitVariable(variable, ctx);
                if (v.getInitializer() instanceof J.Literal) {
                    String value = literalValue(v.getInitializer());
                    if (value != null) {
                        localVariableValues.put(v.getSimpleName(), value);
                        DependencyPlan plan = DependencyPlan.current(ctx);
                        if (plan != null) {
                            plan.setsVariable(getCursor().firstEnclosingOrThrow(SourceFile.class), v.getSimpleName());
                        }
                    }
                }
                return v;
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

                GradlePlugin plugin = new GradlePlugin.Matcher().get(getCursor()).orElse(null);
                if (plugin == null || plugin.getPluginId() == null) {
                    return m;
                }
                String variable = plugin.getVersion() == null && !m.getArguments().isEmpty() ?
                        versionVariable(m.getArguments().get(0), getCursor()) : null;
                DependencyPlan plan = DependencyPlan.current(ctx);
                if (plan != null) {
                    plan.declares(getCursor().firstEnclosingOrThrow(SourceFile.class), DependencyPlan.PLUGIN,
                            markerArtifact(plugin.getPluginId()), variable);
                }
                if (variable != null) {
                    acc.pluginIdsByVariable.computeIfAbsent(variable, k -> new HashSet<>()).add(plugin.getPluginId());
                }
                if (!StringUtils.matchesGlob(plugin.getPluginId(), pluginIdPattern)) {
                    return m;
                }
                if (plugin.getVersion() != null && gradleSettings != null) {
                    acc.settingsPluginVersions.computeIfAbsent(plugin.getPluginId(), k -> new HashSet<>()).add(plugin.getVersion());
                }

                String pluginId = plugin.getPluginId();
                String currentVersion = plugin.getVersion();
                if (currentVersion != null) {
                    if (gradleProject != null) {
                        acc.versionsInBuildFiles.computeIfAbsent(pluginId, k -> new HashMap<>())
                                .computeIfAbsent(getCursor().firstEnclosingOrThrow(SourceFile.class).getSourcePath(), k -> new HashSet<>())
                                .add(currentVersion);
                    }
                } else if (variable != null) {
                    acc.versionPropNameToPluginId.put(variable, pluginId);
                    currentVersion = localVariableValues.get(variable);
                    if (currentVersion == null) {
                        currentVersion = RequestedVersion.find(markerArtifact(pluginId), "classpath", gradleProject, gradleSettings);
                    }
                } else {
                    return m;
                }
                if (currentVersion != null) {
                    acc.scannedVersions.computeIfAbsent(pluginId, k -> new LinkedHashSet<>()).add(currentVersion);
                }
                acc.scannedRepositories.putIfAbsent(pluginId, ProjectRepositories.of(gradleProject, gradleSettings));
                return m;
            }
        };
        TreeVisitor<?, ExecutionContext> gradleVisitor =
                Preconditions.check(Preconditions.or(new IsBuildGradle<>(), new IsSettingsGradle<>()), javaVisitor);
        TreeVisitor<?, ExecutionContext> catalogVisitor = new VersionCatalog.Matcher().asVisitor((catalog, ctx) -> {
            addCatalog(scanCatalog(catalog, ctx), acc);
            return catalog.getTree();
        });
        return Lockfiles.scanner(new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return isGradleProperties(sourceFile) || catalogVisitor.isAcceptable(sourceFile, ctx) ||
                        gradleVisitor.isAcceptable(sourceFile, ctx) || sourceFile instanceof Toml.Document;
            }

            @Override
            public @Nullable Tree preVisit(@Nullable Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                if (tree instanceof SourceFile) {
                    SourceFile sourceFile = (SourceFile) tree;
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    if (isGradleProperties(sourceFile)) {
                        for (Properties.Content content : ((Properties.File) sourceFile).getContent()) {
                            if (content instanceof Properties.Entry) {
                                Properties.Entry entry = (Properties.Entry) content;
                                if (plan != null) {
                                    plan.setsVariable(sourceFile, entry.getKey());
                                }
                                acc.propertyValues.computeIfAbsent(entry.getKey(), k -> new HashSet<>()).add(entry.getValue().getText());
                            }
                        }
                    }
                    if (catalogVisitor.isAcceptable(sourceFile, ctx)) {
                        catalogVisitor.visit(sourceFile, ctx);
                    }
                    VersionCatalog possible = RecordedVersions.possibleCatalog(sourceFile);
                    if (possible != null) {
                        acc.possibleCatalogs.put(sourceFile.getSourcePath(), scanCatalog(possible, ctx));
                    }
                    if (gradleVisitor.isAcceptable(sourceFile, ctx)) {
                        gradleVisitor.visit(sourceFile, ctx);
                    }
                    if (plan != null && isAcceptable(sourceFile, ctx)) {
                        plan.upgrades(sourceFile, DependencyPlan.PLUGIN, pluginIdPattern, "*", requested(), UpgradePluginVersion.this::selectPlanned);
                    }
                }
                return tree;
            }
        }, () -> getVisitor(acc));
    }

    private static CatalogPlugins scanCatalog(VersionCatalog catalog, ExecutionContext ctx) {
        CatalogPlugins plugins = CatalogPlugins.of(catalog);
        DependencyPlan plan = DependencyPlan.current(ctx);
        if (plan != null) {
            SourceFile file = catalog.getCursor().firstEnclosingOrThrow(SourceFile.class);
            plugins.getVersions().keySet().forEach(id -> plan.declares(file, DependencyPlan.PLUGIN, markerArtifact(id),
                    plugins.getVersionRefs().containsKey(id) ? file.getSourcePath() + "#" + plugins.getVersionRefs().get(id) : null));
        }
        return plugins;
    }

    private static void addCatalog(CatalogPlugins catalog, DependencyVersionState acc) {
        acc.catalogs.put(catalog, null);
        catalog.getUnreferenced().forEach((name, version) ->
                acc.propertyValues.computeIfAbsent(name, k -> new HashSet<>()).add(version));
    }

    /**
     * Adds the plugins that only a marker traces to a property or catalog version, once everything is scanned.
     */
    private void useRecordedVersions(DependencyVersionState acc) {
        if (!acc.recordedVersionsUsed.compareAndSet(false, true)) {
            return;
        }
        acc.possibleCatalogs.forEach((file, catalog) -> {
            if (acc.recorded.isCatalog(file)) {
                addCatalog(catalog, acc);
            }
        });
        acc.recorded.getUses().forEach((name, dependencies) -> dependencies.forEach((ga, uses) -> {
            String pluginId = RecordedVersions.pluginId(ga);
            RecordedVersions.Use use = uses.iterator().next();
            if (pluginId == null || !acc.propertyValues.getOrDefault(name, emptySet()).contains(use.getVersion())) {
                return;
            }
            acc.pluginIdsByVariable.computeIfAbsent(name, k -> new HashSet<>()).add(pluginId);
            if (!StringUtils.matchesGlob(pluginId, pluginIdPattern) || acc.versionPropNameToPluginId.containsKey(name)) {
                return;
            }
            acc.scannedVersions.computeIfAbsent(pluginId, k -> new LinkedHashSet<>()).add(use.getVersion());
            acc.scannedRepositories.putIfAbsent(pluginId, use.getRepositories());
            acc.versionPropNameToPluginId.put(name, pluginId);
        }));
    }

    /**
     * Whether everything recorded to use a version is published at a new one.
     */
    private static boolean isPublishedForAll(String name, String currentVersion, String version, DependencyVersionState acc, ExecutionContext ctx) {
        for (Map.Entry<GroupArtifact, Set<RecordedVersions.Use>> user : acc.recorded.getUses(name).entrySet()) {
            RecordedVersions.Use use = user.getValue().iterator().next();
            AffixedVersion written = AffixedVersion.of(user.getKey(), name, singleton(currentVersion), use.getVersion());
            if (written == null || !VersionSelector.isPublished(new GroupArtifactVersion(user.getKey().getGroupId(), user.getKey().getArtifactId(), written.withValue(version)),
                    new MavenPomDownloader(ctx), use.getRepositories().forConfiguration(use.getConfigurationName()))) {
                return false;
            }
        }
        return true;
    }

    private static boolean isGradleProperties(SourceFile sourceFile) {
        return sourceFile instanceof Properties.File && sourceFile.getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME);
    }

    private static @Nullable String versionVariable(Expression version, Cursor cursor) {
        String read = VersionRead.nameOf(version, cursor);
        if (read != null) {
            return read;
        }
        if (version instanceof G.GString) {
            List<J> strings = ((G.GString) version).getStrings();
            return strings.isEmpty() || !(strings.get(0) instanceof G.GString.Value) ? null :
                    ((G.GString.Value) strings.get(0)).getTree().toString();
        }
        return version instanceof J.Identifier ? ((J.Identifier) version).getSimpleName() : null;
    }

    private static @Nullable ProjectRepositories catalogRepositories(DependencyVersionState acc) {
        // Settings resolve plugins from their own repositories alone
        ProjectRepositories settingsRepositories = acc.settingsRepositories.get();
        return settingsRepositories != null ? settingsRepositories : acc.projectRepositories.get();
    }

    private static GroupArtifact markerArtifact(String pluginId) {
        return new GroupArtifact(pluginId, pluginId + ".gradle.plugin");
    }

    private String requested() {
        return StringUtils.isBlank(newVersion) ? "latest.release" : newVersion;
    }

    private boolean isSuperseded(DependencyVersionState acc, String pluginId, ExecutionContext ctx) {
        Boolean superseded = acc.superseded.get(pluginId);
        if (superseded == null) {
            DependencyPlan plan = DependencyPlan.current(ctx);
            Set<@Nullable String> versions = new LinkedHashSet<>(acc.scannedVersions.getOrDefault(pluginId, emptySet()));
            acc.pluginIdsByVariable.forEach((variable, plugins) -> {
                if (plugins.contains(pluginId)) {
                    versions.addAll(acc.propertyValues.getOrDefault(variable, emptySet()));
                }
            });
            for (CatalogPlugins catalog : acc.catalogs.keySet()) {
                if (catalog.getVersions().containsKey(pluginId)) {
                    versions.add(catalog.getVersions().get(pluginId));
                }
            }
            ProjectRepositories repositories = acc.scannedRepositories.containsKey(pluginId) ?
                    acc.scannedRepositories.get(pluginId) : catalogRepositories(acc);
            superseded = plan != null && !versions.isEmpty() && plan.isSuperseded(DependencyPlan.PLUGIN, markerArtifact(pluginId), versions,
                    emptySet(), repositories == null ? null : repositories.getClasspathRepositories(), requested(), this::selectPlanned, ctx);
            acc.superseded.put(pluginId, superseded);
        }
        return superseded;
    }

    private @Nullable String selectPlanned(GroupArtifactVersion current, @Nullable List<MavenRepository> repositories,
                                           ExecutionContext ctx) throws MavenDownloadingException {
        // Failures are recorded when the recipe selects a version to write
        VersionSelector versions = VersionSelector.of(newVersion, versionPattern, null).withExactAsGiven(true);
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        return current.getVersion() == null ? versions.select(current.asGroupArtifact(), null, downloader, repositories, ctx) :
                versions.upgrade(current, downloader, repositories, ctx);
    }

    /**
     * The version to move a targeted plugin to, from the version it has where that is written. Null to leave it there.
     */
    private @Nullable String selectVersion(@Nullable String pluginId, @Nullable String currentVersion, DependencyVersionState acc, ExecutionContext ctx) {
        if (pluginId == null || StringUtils.isBlank(currentVersion) || !StringUtils.matchesGlob(pluginId, pluginIdPattern) ||
            isSuperseded(acc, pluginId, ctx)) {
            return null;
        }
        Map<String, Optional<String>> selected = acc.selectedVersions.computeIfAbsent(pluginId, k -> new HashMap<>());
        //noinspection OptionalAssignedToNull
        if (selected.get(currentVersion) == null) {
            String version = null;
            try {
                ProjectRepositories repositories = acc.scannedRepositories.get(pluginId);
                version = selectVersion(pluginId, currentVersion, repositories == null ? catalogRepositories(acc) : repositories, ctx);
            } catch (MavenDownloadingException ignored) {
                // The version stays as it is, and the failure is in the data table
            }
            selected.put(currentVersion, Optional.ofNullable(version));
        }
        return selected.get(currentVersion).orElse(null);
    }

    private @Nullable String selectVersion(String pluginId, String currentVersion, @Nullable ProjectRepositories repositories,
                                           ExecutionContext ctx) throws MavenDownloadingException {
        return VersionSelector.of(newVersion, versionPattern, metadataFailures).withExactAsGiven(true)
                .upgrade(new GroupArtifactVersion(pluginId, pluginId + ".gradle.plugin", currentVersion),
                        new MavenPomDownloader(ctx), repositories == null ? null : repositories.getClasspathRepositories(), ctx);
    }

    /**
     * A plugin's version can be written in {@code gradle.properties}, a catalog or the settings script. The marker of
     * a script requesting it follows an upgrade there even when its own text stays the same.
     */
    private Tree followVersionsWrittenElsewhere(SourceFile before, Tree after, DependencyVersionState acc, ExecutionContext ctx) {
        GradleSettings settings = before.getMarkers().findFirst(GradleSettings.class).orElse(null);
        if (settings != null) {
            Map<String, @Nullable String> moved = new HashMap<>();
            PluginClasspath.requestedVersions(settings.getBuildscript()).forEach((pluginId, version) ->
                    moved.put(pluginId, movedElsewhere(pluginId, version, acc, ctx)));
            return PluginClasspath.update(after, classpath -> PluginClasspath.upgrade(classpath, moved, ctx));
        }
        GradleProject was = before.getMarkers().findFirst(GradleProject.class).orElse(null);
        GradleProject is = after.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (was == null || is == null) {
            return after;
        }
        Map<String, @Nullable String> moved = new HashMap<>();
        Map<String, String> requested = PluginClasspath.requestedVersions(was.getBuildscript());
        requested.forEach((pluginId, version) -> {
            String newVersion = movedElsewhere(pluginId, version, acc, ctx);
            if (newVersion != null && !newVersion.equals(version)) {
                moved.put(pluginId, newVersion);
            }
        });
        GradleProject updated = upgradeClasspath(is, moved, ctx);
        String boot = moved.get("org.springframework.boot");
        if (boot != null) {
            updated = SpringManagedVersions.updateBootVersion(updated, requested.get("org.springframework.boot"), boot, ctx);
        } else if (!requested.containsKey("org.springframework.boot")) {
            String imported = SpringManagedVersions.bootVersion(was);
            boot = imported == null ? null : movedInParent("org.springframework.boot", imported, before.getSourcePath(), acc, ctx);
            if (boot != null && !boot.equals(imported)) {
                updated = SpringManagedVersions.updateBootVersion(updated, imported, boot, ctx);
            }
        }
        return updated == is ? after : after.withMarkers(after.getMarkers().setByType(updated));
    }

    private static GradleProject upgradeClasspath(GradleProject project, Map<String, @Nullable String> versions, ExecutionContext ctx) {
        GradleBuildscript upgraded = PluginClasspath.upgrade(project.getBuildscript(), versions, ctx);
        return upgraded == project.getBuildscript() ? project : project.withBuildscript(upgraded);
    }

    /**
     * The version of a plugin after the upgrade, for a build file that leaves its version to a parent project.
     */
    private @Nullable String movedInParent(String pluginId, String version, Path buildFile, DependencyVersionState acc, ExecutionContext ctx) {
        for (Map.Entry<Path, Set<String>> parent : acc.versionsInBuildFiles.getOrDefault(pluginId, emptyMap()).entrySet()) {
            if (SpringManagedVersions.isParent(parent.getKey(), buildFile) && parent.getValue().contains(version)) {
                return selectVersion(pluginId, version, acc, ctx);
            }
        }
        return movedElsewhere(pluginId, version, acc, ctx);
    }

    /**
     * Changes what the upgraded plugins declare in the project of a build file, such as the tools that they run.
     */
    private SourceFile followDeclarations(SourceFile before, SourceFile after, DependencyVersionState acc, ExecutionContext ctx) {
        ProjectRepositories repositories = null;
        for (String pluginId : acc.versionsInBuildFiles.keySet()) {
            repositories = repositories == null ? acc.scannedRepositories.get(pluginId) : repositories;
        }
        if (repositories == null) {
            repositories = catalogRepositories(acc);
        }
        return AppliedPlugins.follow(before, after, acc.classpaths, (artifact, version) -> {
            String pluginId = PluginClasspath.pluginId(artifact);
            return pluginId == null ? null : movedInParent(pluginId, version, before.getSourcePath(), acc, ctx);
        }, repositories == null ? null : repositories.getClasspathRepositories(), ctx);
    }

    private @Nullable String movedElsewhere(String pluginId, String version, DependencyVersionState acc, ExecutionContext ctx) {
        for (Map.Entry<String, Set<String>> variable : acc.pluginIdsByVariable.entrySet()) {
            if (variable.getValue().contains(pluginId) &&
                acc.propertyValues.getOrDefault(variable.getKey(), emptySet()).contains(version)) {
                return upgradedProperty(variable.getKey(), version, acc, ctx);
            }
        }
        if (acc.settingsPluginVersions.getOrDefault(pluginId, emptySet()).contains(version)) {
            return selectVersion(pluginId, version, acc, ctx);
        }
        for (Map.Entry<CatalogPlugins, @Nullable Map<String, String>> catalog : acc.catalogs.entrySet()) {
            CatalogPlugins plugins = catalog.getKey();
            if (version.equals(plugins.getVersions().get(pluginId)) && StringUtils.matchesGlob(pluginId, pluginIdPattern)) {
                Map<String, String> selected = catalog.getValue();
                if (selected == null) {
                    // The catalog itself gets the warnings about failures
                    selected = selectVersions(plugins.getVersions(), catalogRepositories(acc), new ArrayList<>(), acc, ctx);
                    catalog.setValue(selected);
                }
                return plugins.moves(pluginId, selected) ? selected.get(pluginId) : null;
            }
        }
        return null;
    }

    private @Nullable String upgradedProperty(String property, String currentVersion, DependencyVersionState acc, ExecutionContext ctx) {
        String version = selectVersion(acc.versionPropNameToPluginId.get(property), currentVersion, acc, ctx);
        return version != null && isPublishedForAll(property, currentVersion, version, acc, ctx) ? version : null;
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(DependencyVersionState acc) {
        TreeVisitor<?, ExecutionContext> updateVersionCatalog = acc.recorded.catalogVisitor((catalog, ctx) ->
                upgradeVersionCatalog(catalog, catalogRepositories(acc), acc, ctx));
        PropertiesVisitor<ExecutionContext> propertiesVisitor = new PropertiesVisitor<ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return super.isAcceptable(sourceFile, ctx) && sourceFile.getSourcePath().endsWith(GRADLE_PROPERTIES_FILE_NAME);
            }

            @Override
            public Properties visitEntry(Properties.Entry entry, ExecutionContext ctx) {
                if (acc.versionPropNameToPluginId.containsKey(entry.getKey())) {
                    String upgraded = upgradedProperty(entry.getKey(), entry.getValue().getText(), acc, ctx);
                    if (upgraded != null) {
                        return entry.withValue(entry.getValue().withText(upgraded));
                    }
                }
                return entry;
            }
        };
        JavaVisitor<ExecutionContext> javaVisitor = new JavaVisitor<ExecutionContext>() {

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof SourceFile) {
                    GradleProject gradleProject = tree.getMarkers().findFirst(GradleProject.class).orElse(null);
                    String currentBoot = gradleProject == null ? null : springBootPluginVersion(tree);
                    String sbVersion = selectVersion("org.springframework.boot", currentBoot, acc, ctx);
                    if (gradleProject != null && sbVersion != null) {
                        if (gradleProject.getPlugins().stream().anyMatch(plugin -> "io.spring.dependency-management".equals(plugin.getId())) &&
                                gradleProject.getPlugins().stream().anyMatch(plugin -> "org.springframework.boot".equals(plugin.getId()))) {
                            Set<GroupArtifact> requested = gradleProject.getConfigurations().stream()
                                    .flatMap(conf -> conf.getRequested().stream())
                                    .map(Dependency::getGav)
                                    .map(GroupArtifactVersion::asGroupArtifact)
                                    .collect(toSet());
                            try {
                                MavenPomDownloader mpd = new MavenPomDownloader(ctx);
                                List<GroupArtifact> oldPlatformManaged = mpd.download(new GroupArtifactVersion("org.springframework.boot", "spring-boot-dependencies", currentBoot), null, null, gradleProject.getMavenRepositories())
                                        .resolve(emptyList(), mpd, gradleProject.getMavenRepositories(), ctx).getDependencyManagement().stream()
                                        .map(md -> new GroupArtifact(md.getGroupId(), md.getArtifactId()))
                                        .filter(requested::contains)
                                        .collect(toList());
                                List<GroupArtifactVersion> newPlatformManaged = mpd.download(new GroupArtifactVersion("org.springframework.boot", "spring-boot-dependencies", sbVersion), null, null, gradleProject.getMavenRepositories())
                                        .resolve(emptyList(), mpd, gradleProject.getMavenRepositories(), ctx).getDependencyManagement().stream()
                                        .map(md -> new GroupArtifactVersion(md.getGroupId(), md.getArtifactId(), md.getVersion()))
                                        .filter(gav -> requested.stream().anyMatch(r -> r.equals(gav.asGroupArtifact())))
                                        .collect(toList());

                                List<GroupArtifact> newlyManaged = newPlatformManaged.stream().map(GroupArtifactVersion::asGroupArtifact).collect(toList());
                                List<GroupArtifact> noLongerManaged = new ArrayList<>(oldPlatformManaged);
                                noLongerManaged.removeAll(newlyManaged);

                                newlyManaged.removeAll(oldPlatformManaged);


                                gradleProject = gradleProject.upgradeDirectDependencyVersions(newPlatformManaged, ctx);
                                DependencyPlan plan = DependencyPlan.current(ctx);
                                List<MavenRepository> repositories = gradleProject.getMavenRepositories();
                                for (GroupArtifact ga : noLongerManaged) {
                                    doAfterVisit(new AddExplicitDependencyVersion(ga.getGroupId(), ga.getArtifactId(), plan == null ? null :
                                            plan.lastManagedVersion(DependencyPlan.PLUGIN, markerArtifact("org.springframework.boot"),
                                                    new GroupArtifact("org.springframework.boot", "spring-boot-dependencies"), ga,
                                                    repositories, ctx)));
                                }

                                for (GroupArtifact ga : newlyManaged) {
                                    doAfterVisit(new RemoveRedundantDependencyVersions(ga.getGroupId(), ga.getArtifactId(), RemoveRedundantDependencyVersions.Comparator.GTE).getVisitor());
                                }
                            } catch (MavenDownloadingException e) {
                                tree = Markup.warn(tree, e);
                            }
                        }
                        gradleProject = gradleProject.upgradeBuildscriptDirectDependencyVersions(singletonList(new GroupArtifactVersion("org.springframework.boot", "org.springframework.boot.gradle.plugin", sbVersion)), ctx);
                        tree = tree.withMarkers(tree.getMarkers().setByType(gradleProject));
                    }
                }
                J visited = super.visit(tree, ctx);
                if (tree instanceof SourceFile && visited != tree && visited != null) {
                    GradleProject gradleProject = visited.getMarkers().findFirst(GradleProject.class).orElse(null);
                    if (gradleProject != null) {
                        // The build script's classpath requests the plugins whose versions this file now names
                        GradleProject updated = upgradeClasspath(gradleProject, selectedFor(gradleProject, ctx), ctx);
                        // A new Spring Boot plugin imports a new BOM, which changes what the dependency management plugin manages
                        updated = SpringManagedVersions.update(updated, tree, visited, ctx);
                        if (updated != gradleProject) {
                            visited = visited.withMarkers(visited.getMarkers().setByType(updated));
                        }
                    }
                }
                return visited;
            }

            private @Nullable String springBootPluginVersion(Tree buildFile) {
                //noinspection NullableProblems
                return new GradlePlugin.Matcher()
                        .pluginIdPattern("org.springframework.boot")
                        .asVisitor((GradlePlugin plugin, AtomicReference<String> ref) -> {
                            if (plugin.getVersion() != null) {
                                ref.set(plugin.getVersion());
                            }
                            return plugin.getTree();
                        }).reduce(buildFile, new AtomicReference<>()).get();
            }

            private Map<String, @Nullable String> selectedFor(GradleProject project, ExecutionContext ctx) {
                Map<String, @Nullable String> selected = new LinkedHashMap<>();
                PluginClasspath.requestedVersions(project.getBuildscript()).forEach((id, version) ->
                        selected.put(id, selectVersion(id, version, acc, ctx)));
                return selected;
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                // Match the trait before super to ensure the cursor is unmodified
                GradlePlugin plugin = new GradlePlugin.Matcher().pluginIdPattern(pluginIdPattern).get(getCursor()).orElse(null);

                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);

                if (plugin == null || plugin.getPluginId() == null || plugin.getVersion() == null ||
                        !"version".equals(m.getSimpleName())) {
                    return m;
                }

                String resolvedVersion = selectVersion(plugin.getPluginId(), plugin.getVersion(), acc, ctx);
                if (resolvedVersion == null) {
                    return m;
                }
                List<Expression> versionArgs = m.getArguments();
                return m.withArguments(ListUtils.map(versionArgs, v -> ChangeStringLiteral.withStringValue(v, resolvedVersion)));
            }

            @Override
            public J visitVariable(J.VariableDeclarations.NamedVariable variable, ExecutionContext ctx) {
                J.VariableDeclarations.NamedVariable visited = (J.VariableDeclarations.NamedVariable) super.visitVariable(variable, ctx);
                if (acc.versionPropNameToPluginId.containsKey(visited.getSimpleName()) && visited.getInitializer() instanceof J.Literal) {
                    J.Literal initializer = (J.Literal) visited.getInitializer();
                    String resolvedVersion = selectVersion(acc.versionPropNameToPluginId.get(visited.getSimpleName()), literalValue(initializer), acc, ctx);
                    if (resolvedVersion != null) {
                        return visited.withInitializer(ChangeStringLiteral.withStringValue(initializer, resolvedVersion));
                    }
                }
                return visited;
            }
        };
        TreeVisitor<?, ExecutionContext> gradleVisitor =
                Preconditions.check(Preconditions.or(new IsBuildGradle<>(), new IsSettingsGradle<>()), javaVisitor);
        return Lockfiles.editor(new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return propertiesVisitor.isAcceptable(sourceFile, ctx) ||
                        updateVersionCatalog.isAcceptable(sourceFile, ctx) ||
                        gradleVisitor.isAcceptable(sourceFile, ctx);
            }

            @Override
            public @Nullable Tree preVisit(@Nullable Tree tree, ExecutionContext ctx) {
                stopAfterPreVisit();
                Tree t = tree;
                if (t instanceof SourceFile) {
                    SourceFile sourceFile = (SourceFile) t;
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    if (plan != null) {
                        plan.settle();
                    }
                    useRecordedVersions(acc);
                    if (propertiesVisitor.isAcceptable(sourceFile, ctx)) {
                        t = propertiesVisitor.visitNonNull(t, ctx);
                    }
                    if (updateVersionCatalog.isAcceptable(sourceFile, ctx)) {
                        t = updateVersionCatalog.visitNonNull(t, ctx);
                    }
                    if (gradleVisitor.isAcceptable(sourceFile, ctx)) {
                        t = gradleVisitor.visitNonNull(t, ctx);
                        t = followVersionsWrittenElsewhere(sourceFile, t, acc, ctx);
                        t = followDeclarations(sourceFile, (SourceFile) t, acc, ctx);
                    }
                }
                return t;
            }
        });
    }

    private Tree upgradeVersionCatalog(VersionCatalog catalog, @Nullable ProjectRepositories repositories,
                                       DependencyVersionState acc, ExecutionContext ctx) {
        List<MavenDownloadingException> failures = new ArrayList<>();
        CatalogPlugins plugins = CatalogPlugins.of(catalog);
        Map<String, String> selectedVersions = selectVersions(plugins.getVersions(), repositories, failures, acc, ctx);
        VersionCatalog upgraded = catalog.withPluginVersions(selectedVersions);
        for (Map.Entry<String, String> declared : catalog.getVersionDeclarations().entrySet()) {
            String name = catalogVersion(catalog, declared.getKey());
            String version = name == null || !plugins.getUnreferenced().containsKey(name) ? null :
                    upgradedProperty(name, declared.getValue(), acc, ctx);
            if (version != null) {
                upgraded = upgraded.withVersionDeclarationValue(declared.getKey(), version);
            }
        }
        Tree tree = upgraded.getTree();
        if (!tree.getMarkers().findFirst(Markup.Warn.class).isPresent()) {
            for (MavenDownloadingException failure : failures) {
                tree = failure.warn(tree);
            }
        }
        return tree;
    }

    private Map<String, String> selectVersions(Map<String, String> pluginVersions, @Nullable ProjectRepositories repositories,
                                               List<MavenDownloadingException> failures, DependencyVersionState acc,
                                               ExecutionContext ctx) {
        Map<String, String> selectedVersions = new LinkedHashMap<>();
        for (Map.Entry<String, String> plugin : pluginVersions.entrySet()) {
            if (!StringUtils.matchesGlob(plugin.getKey(), pluginIdPattern) || isSuperseded(acc, plugin.getKey(), ctx)) {
                continue;
            }
            String currentVersion = plugin.getValue();
            try {
                String selectedVersion = selectVersion(plugin.getKey(), currentVersion, repositories, ctx);
                if (selectedVersion != null && !selectedVersion.equals(currentVersion)) {
                    selectedVersions.put(plugin.getKey(), selectedVersion);
                }
            } catch (MavenDownloadingException e) {
                failures.add(e);
            }
        }
        return selectedVersions;
    }

    private @Nullable String literalValue(Expression expr) {
        return new JavaVisitor<AtomicReference<@Nullable String>>() {
            @Override
            public J visitLiteral(J.Literal literal, AtomicReference<@Nullable String> value) {
                if (literal.getType() == JavaType.Primitive.String) {
                    value.compareAndSet(null, (String) literal.getValue());
                }
                return literal;
            }
        }.reduce(expr, new AtomicReference<>(null)).get();
    }
}
