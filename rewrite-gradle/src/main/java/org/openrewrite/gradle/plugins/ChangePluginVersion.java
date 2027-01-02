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
import org.openrewrite.gradle.IsBuildGradle;
import org.openrewrite.gradle.IsSettingsGradle;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.PluginClasspath;
import org.openrewrite.gradle.internal.ProjectRepositories;
import org.openrewrite.gradle.internal.plugins.AppliedPlugins;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleSettings;
import org.openrewrite.gradle.trait.GradlePlugin;
import org.openrewrite.groovy.GroovyVisitor;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.search.UsesMethod;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.VersionSelector;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.MavenMetadataFailures;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.semver.Semver;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static java.util.Collections.emptySet;

/**
 * @deprecated in favor of {@link org.openrewrite.gradle.plugins.UpgradePluginVersion}.
 */
@Value
@EqualsAndHashCode(callSuper = false)
@Deprecated
public class ChangePluginVersion extends ScanningRecipe<ChangePluginVersion.Plugins> {
    private static final String GRADLE_PROPERTIES_FILE_NAME = "gradle.properties";

    @EqualsAndHashCode.Exclude
    transient MavenMetadataFailures metadataFailures = new MavenMetadataFailures(this);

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

    String displayName = "Change a Gradle plugin version by id";

    String description = "Change a Gradle plugin by id to a later version.";

    @Override
    public Validated<Object> validate() {
        Validated<Object> validated = super.validate();
        if (newVersion != null) {
            validated = validated.and(Semver.validate(newVersion, versionPattern));
        }
        return validated;
    }

    /**
     * The plugins that the scripts of a build give a version to.
     */
    public static class Plugins {
        private final Map<String, Set<String>> versions = new HashMap<>();
        private final AppliedPlugins.Classpaths classpaths = new AppliedPlugins.Classpaths();
    }

    @Override
    public Plugins getInitialValue(ExecutionContext ctx) {
        return new Plugins();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Plugins acc) {
        return Lockfiles.scanner(Preconditions.check(Preconditions.or(new IsBuildGradle<>(), new IsSettingsGradle<>()), new GroovyVisitor<ExecutionContext>() {
            @Override
            public J visitCompilationUnit(G.CompilationUnit cu, ExecutionContext ctx) {
                cu.getMarkers().findFirst(GradleProject.class).ifPresent(project -> acc.classpaths.scan(cu, project));
                return super.visitCompilationUnit(cu, ctx);
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                GradlePlugin plugin = new GradlePlugin.Matcher().pluginIdPattern(pluginIdPattern).get(getCursor()).orElse(null);
                if (plugin != null && plugin.getPluginId() != null && plugin.getVersion() != null) {
                    acc.versions.computeIfAbsent(plugin.getPluginId(), k -> new HashSet<>()).add(plugin.getVersion());
                }
                return super.visitMethodInvocation(method, ctx);
            }
        }), () -> getVisitor(acc));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Plugins acc) {
        MethodMatcher pluginMatcher = new MethodMatcher("PluginSpec id(..)", false);
        MethodMatcher versionMatcher = new MethodMatcher("Plugin version(..)", false);
        GroovyVisitor<ExecutionContext> groovyVisitor = new GroovyVisitor<ExecutionContext>() {
            @Nullable
            private GradleProject gradleProject;

            @Nullable
            private GradleSettings gradleSettings;

            @Override
            public J visitCompilationUnit(G.CompilationUnit cu, ExecutionContext ctx) {
                gradleProject = cu.getMarkers().findFirst(GradleProject.class).orElse(null);
                gradleSettings = cu.getMarkers().findFirst(GradleSettings.class).orElse(null);
                if (gradleProject == null && gradleSettings == null) {
                    return cu;
                }
                J g = super.visitCompilationUnit(cu, ctx);
                if (!(g instanceof G.CompilationUnit)) {
                    return g;
                }
                // The version can be in this script or in another
                G.CompilationUnit updated = PluginClasspath.update((G.CompilationUnit) g, classpath -> {
                    GradleBuildscript changed = classpath;
                    for (Map.Entry<String, String> plugin : PluginClasspath.requestedVersions(classpath).entrySet()) {
                        String version = changedVersion(plugin.getKey(), plugin.getValue(), ctx);
                        if (version != null) {
                            changed = PluginClasspath.change(changed, plugin.getKey(), plugin.getKey(), version, ctx);
                        }
                    }
                    return changed;
                });
                return (J) AppliedPlugins.follow(cu, updated, acc.classpaths, (artifact, version) -> {
                    String pluginId = PluginClasspath.pluginId(artifact);
                    return pluginId == null ? null : changedVersion(pluginId, version, ctx);
                }, null, ctx);
            }

            /**
             * @return The version that the recipe gives a plugin, or null if it leaves the plugin alone.
             */
            private @Nullable String changedVersion(String pluginId, String version, ExecutionContext ctx) {
                try {
                    return acc.versions.getOrDefault(pluginId, emptySet()).contains(version) ? select(pluginId, version, ctx) : null;
                } catch (MavenDownloadingException e) {
                    // The plugin itself gets the warning
                    return null;
                }
            }

            private @Nullable String select(String pluginId, String currentVersion, ExecutionContext ctx) throws MavenDownloadingException {
                String selectedNewVersion = "0".equals(currentVersion) && "latest.patch".equals(newVersion) ? "latest.release" : newVersion;
                ProjectRepositories repositories = ProjectRepositories.of(gradleProject, gradleSettings);
                return VersionSelector.of(selectedNewVersion, versionPattern, metadataFailures).withExactAsGiven(true).upgrade(
                        new GroupArtifactVersion(pluginId, pluginId + ".gradle.plugin", currentVersion), new MavenPomDownloader(ctx),
                        repositories == null ? null : repositories.getClasspathRepositories(), ctx);
            }

            @Override
            public J visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = (J.MethodInvocation) super.visitMethodInvocation(method, ctx);
                if (!(versionMatcher.matches(m) &&
                      m.getSelect() instanceof J.MethodInvocation &&
                      pluginMatcher.matches(m.getSelect()))) {
                    return m;
                }
                List<Expression> pluginArgs = ((J.MethodInvocation) m.getSelect()).getArguments();
                if (!(pluginArgs.get(0) instanceof J.Literal)) {
                    return m;
                }
                String pluginId = (String) ((J.Literal) pluginArgs.get(0)).getValue();
                if (pluginId == null || !StringUtils.matchesGlob(pluginId, pluginIdPattern)) {
                    return m;
                }

                List<Expression> versionArgs = m.getArguments();
                String currentVersion = "0";
                if (versionArgs.get(0) instanceof J.Literal) {
                    currentVersion = (String) ((J.Literal) versionArgs.get(0)).getValue();
                    if (currentVersion == null) {
                        currentVersion = "0";
                    }
                }

                try {
                    String resolvedVersion = select(pluginId, currentVersion, ctx);
                    if (resolvedVersion == null) {
                        return m;
                    }
                    return m.withArguments(ListUtils.map(versionArgs, v -> new J.Literal(
                            Tree.randomId(),
                            v.getPrefix(),
                            v.getMarkers(),
                            resolvedVersion,
                            "'" + resolvedVersion + "'",
                            null,
                            JavaType.Primitive.String
                    )));
                } catch (MavenDownloadingException e) {
                    return Markup.warn(m, e);
                }
            }
        };
        // Also require the plugin `version(..)` method to be used so the recipe only runs on
        // build/settings scripts that reference it.
        return Lockfiles.editor(Preconditions.check(
                Preconditions.and(new UsesMethod<>(versionMatcher),
                        Preconditions.or(new IsBuildGradle<>(), new IsSettingsGradle<>())),
                groovyVisitor));
    }
}
