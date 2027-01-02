/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.gradle.internal.plugins;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.gradle.attributes.ProjectAttribute;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.PluginClasspath;
import org.openrewrite.gradle.internal.PluginClasspath.Requested;
import org.openrewrite.gradle.internal.SpringManagedVersions;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradlePluginDescriptor;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;

import java.nio.file.Path;
import java.util.*;
import java.util.function.BiFunction;
import java.util.function.UnaryOperator;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;

/**
 * Keeps what plugins declare in a {@link GradleProject} marker in step with the versions of those plugins.
 */
public final class AppliedPlugins {
    private static final List<PluginDeclarations> DECLARATIONS = Arrays.asList(
            new SpotbugsDeclarations(),
            new LombokDeclarations(),
            new JmhDeclarations(),
            new PitestDeclarations(),
            new KtlintDeclarations(),
            new ErrorProneDeclarations(),
            new KotlinDeclarations(),
            new KotlinCompilerPluginDeclarations(),
            new SpringBootDeclarations()
    );

    /**
     * The groups of the tools and test libraries that Gradle's own plugins add, which change only with Gradle.
     */
    private static final Set<String> ADDED_BY_GRADLE = new HashSet<>(Arrays.asList(
            "antlr", "com.puppycrawl.tools", "net.sourceforge.pmd", "org.codenarc", "org.jacoco", "org.junit.jupiter",
            "org.junit.platform", "org.scala-sbt"));

    private static final Set<String> PLUGIN_PROJECTS = new HashSet<>(Arrays.asList(
            "org.gradle.java-gradle-plugin", "org.gradle.groovy-gradle-plugin", "org.gradle.kotlin.kotlin-dsl"));
    private static final String STRICT = "With strict locking, a configuration that it adds would break the build.";

    private AppliedPlugins() {
    }

    /**
     * What the build scripts of a build have on their classpaths before an upgrade.
     */
    public static class Classpaths {
        private final Map<Path, Map<GroupArtifact, Requested>> byBuildFile = new HashMap<>();

        /**
         * Of projects with plugins for the rest of the build, which put what they depend on on its classpath.
         */
        private final Map<Path, Map<GroupArtifact, Requested>> ofPluginProjects = new HashMap<>();

        public void scan(SourceFile buildFile, GradleProject project) {
            Map<GroupArtifact, Requested> requested = PluginClasspath.requested(project.getBuildscript());
            if (!requested.isEmpty()) {
                byBuildFile.put(buildFile.getSourcePath(), requested);
            }
            Path directory = buildFile.getSourcePath().getParent();
            boolean hasPlugins = directory != null && directory.endsWith("buildSrc");
            for (GradlePluginDescriptor plugin : project.getPlugins()) {
                hasPlugins |= PLUGIN_PROJECTS.contains(plugin.getId());
            }
            if (hasPlugins) {
                ofPluginProjects.put(buildFile.getSourcePath(), PluginClasspath.requested(project.getConfiguration("runtimeClasspath")));
            }
        }

        /**
         * Whether what one build file has on its classpath is on the classpath of another one too.
         */
        public boolean isInherited(Path from, Path buildFile) {
            return SpringManagedVersions.isParent(from, buildFile) ||
                   ofPluginProjects.containsKey(from) && !ofPluginProjects.containsKey(buildFile);
        }

        /**
         * The classpaths that a project gets from others, the closest project first.
         */
        private List<Map<GroupArtifact, Requested>> inheritedBy(Path buildFile) {
            List<Map<GroupArtifact, Requested>> inherited = new ArrayList<>();
            byBuildFile.entrySet().stream()
                    .filter(parent -> SpringManagedVersions.isParent(parent.getKey(), buildFile))
                    .sorted(Comparator.comparingInt(parent -> -parent.getKey().getNameCount()))
                    .forEach(parent -> inherited.add(parent.getValue()));
            if (!ofPluginProjects.containsKey(buildFile)) {
                inherited.addAll(ofPluginProjects.values());
            }
            return inherited;
        }
    }

    /**
     * Changes what the plugins of a project declare after the recipe upgraded them, in this build file or in another. What
     * the build itself sets stays. No lockfile of the project is updated if it isn't known what a new version declares.
     *
     * @param moved        The version that something on the classpath of another build file has after the upgrade, or null if
     *                     it isn't upgraded.
     * @param repositories Where the plugins come from, or null for where the build script gets them from.
     */
    public static SourceFile follow(SourceFile before, SourceFile after, Classpaths classpaths,
                                    BiFunction<GroupArtifact, String, @Nullable String> moved,
                                    @Nullable List<MavenRepository> repositories, ExecutionContext ctx) {
        GradleProject was = before.getMarkers().findFirst(GradleProject.class).orElse(null);
        GradleProject is = after.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (was == null || is == null) {
            return after;
        }
        Map<GroupArtifact, Requested> requested = PluginClasspath.requested(was.getBuildscript());
        Map<GroupArtifact, String> classpath = new LinkedHashMap<>();
        requested.forEach((artifact, version) -> classpath.put(artifact, version.getResolvedVersion()));
        Map<GroupArtifact, String> upgraded = new LinkedHashMap<>();
        PluginClasspath.requested(is.getBuildscript()).forEach((artifact, version) -> {
            Requested old = requested.get(artifact);
            if (old != null && !version.getVersion().equals(old.getVersion())) {
                upgraded.put(artifact, version.getResolvedVersion());
            }
        });
        for (Map<GroupArtifact, Requested> inherited : classpaths.inheritedBy(before.getSourcePath())) {
            inherited.forEach((artifact, version) -> {
                if (classpath.putIfAbsent(artifact, version.getResolvedVersion()) == null) {
                    String now = moved.apply(artifact, version.getVersion());
                    if (now != null && !now.equals(version.getVersion())) {
                        upgraded.put(artifact, now);
                    }
                }
            });
        }
        GradleProject updated = upgraded.isEmpty() ? is : upgrade(is, classpath, upgraded,
                repositories == null ? is.getBuildscript().getMavenRepositories() : repositories, ctx);
        return updated == is ? after : after.withMarkers(after.getMarkers().setByType(updated));
    }

    private static GradleProject upgrade(GradleProject project, Map<GroupArtifact, String> classpath, Map<GroupArtifact, String> upgraded,
                                         List<MavenRepository> repositories, ExecutionContext ctx) {
        GradleProject result = project;
        for (Map.Entry<GroupArtifact, String> upgrade : upgraded.entrySet()) {
            GroupArtifact artifact = upgrade.getKey();
            String pluginId = PluginClasspath.pluginId(artifact);
            if (pluginId != null && !isApplied(pluginId, project)) {
                continue;
            }
            try {
                GroupArtifactVersion was = module(artifact, classpath.get(artifact), repositories, ctx);
                GroupArtifactVersion is = module(artifact, upgrade.getValue(), repositories, ctx);
                PluginDeclarations declarations = describing(pluginId, was, project);
                if (pluginId == null && declarations == null && PluginJar.of(was, repositories, ctx).pluginIds().stream().noneMatch(id -> isApplied(id, project))) {
                    continue;
                }
                List<GradleDependencyConfiguration> before = declarations == null ? null :
                        declarations.declaredBy(requireNonNull(was.getVersion()), PluginJar.of(was, repositories, ctx));
                List<GradleDependencyConfiguration> after = before == null ? null :
                        declarations.declaredBy(requireNonNull(is.getVersion()), PluginJar.of(is, repositories, ctx));
                if (after != null && !declarations.resolvesIndependently(was.getVersion(), is.getVersion())) {
                    after = null;
                }
                Set<String> undecided = new TreeSet<>();
                result = upgrade(result, was, is, after == null ? emptyList() : before, after == null ? emptyList() : after, undecided, ctx);
                String unknown = !Lockfiles.isWorkingOut(ctx) ? null :
                        !undecided.isEmpty() ? setByCode(undecided) :
                        after != null ? leftBehind(result, before, after, ctx) :
                        unknown(result, artifact, is, classpath, repositories, ctx);
                if (unknown != null) {
                    Lockfiles.unknown(new IllegalStateException("It is not known what " + (pluginId == null ? is.getArtifactId() : pluginId) + " " +
                                                                is.getVersion() + " adds to the build. " + unknown), ctx);
                }
            } catch (MavenDownloadingException e) {
                Lockfiles.unknown(e, ctx);
            }
        }
        return result;
    }

    /**
     * Says that no lockfile of a project can follow the addition of a plugin, if the plugin may add to what it locks.
     */
    public static void add(Tree buildFile, String pluginId, ExecutionContext ctx) {
        if (!buildFile.getMarkers().findFirst(GradleProject.class).isPresent() || isPartOfGradle(pluginId)) {
            return;
        }
        PluginDeclarations declarations = describing(pluginId);
        if (declarations != null && declarations.addsToOtherConfigurations()) {
            Lockfiles.unknown(new IllegalStateException("It is not known what " + pluginId + " adds to the build."), ctx);
        } else if (Lockfiles.isStrict(ctx)) {
            Lockfiles.unknown(new IllegalStateException("It is not known what " + pluginId + " adds to the build. " + STRICT), ctx);
        }
    }

    /**
     * Says that no lockfile of a project can follow the removal of a plugin, if the plugin may have added to what it locks.
     * Gradle leaves the configurations that only the plugin has in the lockfile.
     */
    public static void remove(Tree buildFile, String pluginId, ExecutionContext ctx) {
        GradleProject project = buildFile.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (project == null || !Lockfiles.isWorkingOut(ctx) || isPartOfGradle(pluginId) || !isApplied(pluginId, project)) {
            return;
        }
        PluginDeclarations declarations = describing(pluginId);
        String unknown = null;
        if (declarations != null) {
            unknown = declarations.addsToOtherConfigurations() ? "" : null;
        } else {
            Map<GroupArtifact, String> classpath = new LinkedHashMap<>();
            PluginClasspath.requested(project.getBuildscript()).forEach((artifact, version) -> classpath.put(artifact, version.getResolvedVersion()));
            unknown = unknown(project, new GroupArtifact(pluginId, pluginId + ".gradle.plugin"), null, classpath,
                    project.getBuildscript().getMavenRepositories(), ctx);
        }
        if (unknown != null) {
            Lockfiles.unknown(new IllegalStateException(("It is not known what " + pluginId + " adds to the build. " + unknown).trim()), ctx);
        }
    }

    private static boolean isPartOfGradle(String pluginId) {
        return !pluginId.contains(".") || pluginId.startsWith("org.gradle.");
    }

    private static @Nullable PluginDeclarations describing(String pluginId) {
        for (PluginDeclarations declarations : DECLARATIONS) {
            if (declarations.describes(pluginId)) {
                return declarations;
            }
        }
        return null;
    }

    /**
     * Changes what Gradle's own plugins declare in the project of a build file to what they declare in another version of
     * Gradle.
     */
    public static SourceFile upgradeGradle(SourceFile buildFile, String from, String to, ExecutionContext ctx) {
        GradleProject project = buildFile.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (project == null || from.equals(to)) {
            return buildFile;
        }
        List<GradleDependencyConfiguration> before = GradleDeclarations.declaredBy(from, project);
        List<GradleDependencyConfiguration> after = before == null ? null : GradleDeclarations.declaredBy(to, project);
        GradleProject updated = project;
        String unknown = null;
        if (after == null) {
            for (GradleDependencyConfiguration c : project.getConfigurations()) {
                for (Dependency d : added(c, ctx)) {
                    if (ADDED_BY_GRADLE.contains(d.getGroupId())) {
                        unknown = "It may change the version of " + d.getGroupId() + ":" + d.getArtifactId() + " in " + c.getName() + ".";
                    }
                }
            }
            if (Lockfiles.isStrict(ctx)) {
                unknown = STRICT;
            }
        } else {
            before.removeIf(c -> project.getConfiguration(c.getName()) == null);
            Set<String> inBoth = new HashSet<>();
            before.forEach(c -> inBoth.add(c.getName()));
            // Tools of plugins that the project doesn't have
            after.removeIf(c -> !inBoth.contains(c.getName()) && (!c.getPluginDeclared().isEmpty() || project.getConfiguration(c.getName()) != null));
            Set<String> undecided = new TreeSet<>();
            GroupArtifactVersion gradle = new GroupArtifactVersion("org.gradle", "gradle", from);
            updated = upgrade(project, gradle, gradle.withVersion(to), before, after, undecided, ctx);
            unknown = undecided.isEmpty() ? null : setByCode(undecided);
        }
        for (GradlePluginDescriptor plugin : project.getPlugins()) {
            if (plugin.getId() != null && plugin.getId().startsWith("org.gradle.kotlin.")) {
                unknown = plugin.getId() + " adds the version of Kotlin that is part of Gradle.";
            }
        }
        if (unknown != null) {
            Lockfiles.unknown(new IllegalStateException("It is not known what Gradle " + to + " adds to the build. " + unknown), ctx);
        }
        return updated == project ? buildFile : buildFile.withMarkers(buildFile.getMarkers().setByType(updated));
    }

    private static String setByCode(Set<String> undecided) {
        return "The build sets the version of " + String.join(", ", undecided) + " with something other than text.";
    }

    private static GroupArtifactVersion module(GroupArtifact artifact, String version, List<MavenRepository> repositories,
                                               ExecutionContext ctx) throws MavenDownloadingException {
        GroupArtifactVersion gav = new GroupArtifactVersion(artifact.getGroupId(), artifact.getArtifactId(), version);
        return PluginClasspath.pluginId(artifact) == null ? gav : PluginJar.module(gav, repositories, ctx);
    }

    private static boolean isApplied(String pluginId, GradleProject project) {
        boolean idsKnown = false;
        for (GradlePluginDescriptor plugin : project.getPlugins()) {
            if (pluginId.equals(plugin.getId())) {
                return true;
            }
            idsKnown |= plugin.getId() != null;
        }
        // Old versions of Gradle don't say what id a plugin has
        return !idsKnown;
    }

    /**
     * @param pluginId Null for a module that is on the classpath without a plugin id.
     */
    private static @Nullable PluginDeclarations describing(@Nullable String pluginId, GroupArtifactVersion module, GradleProject project) {
        if (pluginId != null) {
            return describing(pluginId);
        }
        for (PluginDeclarations declarations : DECLARATIONS) {
            if (declarations.getModule().equals(new GroupArtifact(module.getGroupId(), module.getArtifactId()))) {
                for (GradlePluginDescriptor plugin : project.getPlugins()) {
                    if (plugin.getId() != null && declarations.describes(plugin.getId())) {
                        return declarations;
                    }
                }
            }
        }
        return null;
    }

    private static GradleProject upgrade(GradleProject project, GroupArtifactVersion was, GroupArtifactVersion is,
                                         List<GradleDependencyConfiguration> before, List<GradleDependencyConfiguration> after,
                                         Set<String> undecided, ExecutionContext ctx) {
        Map<String, GradleDependencyConfiguration> configurations = new LinkedHashMap<>(project.getNameToConfiguration());
        Set<String> added = new HashSet<>();
        for (GradleDependencyConfiguration configuration : after) {
            if (!configurations.containsKey(configuration.getName()) && named(configuration.getName(), before) == null) {
                configurations.put(configuration.getName(), configuration);
                added.add(configuration.getName());
            }
        }
        GradleProject withAdded = added.isEmpty() ? project : project.withNameToConfiguration(configurations);
        return withAdded.mapConfigurations(c -> {
            if (added.contains(c.getName())) {
                // A copy resolves when it is first read
                return c.withRequested(new ArrayList<>(c.getRequested()));
            }
            GradleDependencyConfiguration cBefore = named(c.getName(), before);
            GradleDependencyConfiguration cAfter = named(c.getName(), after);
            if (cBefore != null && cAfter == null) {
                return null;
            }
            return upgrade(c, was, is, before, after, withAdded, undecided, ctx);
        }, ctx);
    }

    private static GradleDependencyConfiguration upgrade(GradleDependencyConfiguration c, GroupArtifactVersion was, GroupArtifactVersion is,
                                                         List<GradleDependencyConfiguration> allBefore,
                                                         List<GradleDependencyConfiguration> allAfter,
                                                         GradleProject project, Set<String> undecided, ExecutionContext ctx) {
        GradleDependencyConfiguration before = named(c.getName(), allBefore);
        GradleDependencyConfiguration after = named(c.getName(), allAfter);
        UnaryOperator<@Nullable Dependency> upgrade = d -> {
            // A configuration also lists what it inherits
            Dependency declared = declaredIn(before, d, allBefore);
            Dependency upgraded = d;
            if (declared != null && Objects.equals(declared.getVersion(), d.getVersion())) {
                Dependency now = declaredIn(after, d, allAfter);
                upgraded = now == null ? null : withVersion(d, now.getVersion());
            } else if (Objects.equals(d.getGroupId(), was.getGroupId()) && Objects.equals(d.getVersion(), was.getVersion())) {
                // Many plugins add parts of themselves
                upgraded = withVersion(d, is.getVersion());
            }
            if (upgraded != d) {
                Set<String> set = Lockfiles.toolVersions(d.getArtifactId(), ctx);
                if (set.contains(d.getVersion())) {
                    return d;
                } else if (set.contains("")) {
                    undecided.add(d.getArtifactId());
                    return d;
                }
            }
            return upgraded;
        };
        List<Dependency> pluginDeclared = ListUtils.map(c.getPluginDeclared(), upgrade);
        // Some plugins declare dependencies as a script does
        List<Dependency> requested = ListUtils.map(c.getRequested(), d -> Lockfiles.isWritten(d.getArtifactId(), ctx) ? d : upgrade.apply(d));
        if (after != null && isAsDeclared(c, before)) {
            for (Dependency d : after.getPluginDeclared()) {
                if ((before == null || find(d, before.getPluginDeclared()) == null) && find(d, pluginDeclared) == null && find(d, requested) == null) {
                    pluginDeclared = ListUtils.concat(pluginDeclared, d);
                }
            }
        }
        GradleDependencyConfiguration upgraded = c;
        if (before != null && after != null && before.isCanBeResolved() != after.isCanBeResolved()) {
            upgraded = upgraded.withCanBeResolved(after.isCanBeResolved());
        }
        if (before != null && after != null && !before.getAttributes().equals(after.getAttributes())) {
            Map<String, String> attributes = new LinkedHashMap<>(c.getAttributes());
            attributes.keySet().removeAll(before.getAttributes().keySet());
            attributes.putAll(after.getAttributes());
            upgraded = upgraded.withAttributes(attributes);
        }
        if (pluginDeclared != c.getPluginDeclared()) {
            upgraded = upgraded.withPluginDeclared(pluginDeclared);
        }
        if (requested != c.getRequested()) {
            upgraded = upgraded.withRequested(requested);
        }
        if (after != null) {
            List<GradleDependencyConfiguration> extendsFrom = new ArrayList<>(c.getExtendsFrom());
            for (GradleDependencyConfiguration extended : before == null ? Collections.<GradleDependencyConfiguration>emptyList() : before.getExtendsFrom()) {
                GradleDependencyConfiguration inProject = named(extended.getName(), extendsFrom);
                if (inProject != null && named(extended.getName(), after.getExtendsFrom()) == null) {
                    extendsFrom.remove(inProject);
                    upgraded = upgraded.withRequested(ListUtils.map(upgraded.getRequested(), d -> find(d, inProject.getRequested()) == null ? d : null));
                }
            }
            for (GradleDependencyConfiguration extended : after.getExtendsFrom()) {
                GradleDependencyConfiguration inProject = project.getConfiguration(extended.getName());
                if (inProject != null && named(extended.getName(), extendsFrom) == null) {
                    extendsFrom.add(inProject);
                }
            }
            if (!extendsFrom.equals(c.getExtendsFrom())) {
                upgraded = upgraded.withExtendsFrom(extendsFrom);
            }
        }
        return upgraded;
    }

    /**
     * Whether the build leaves it to the plugin what to add to a configuration.
     */
    private static boolean isAsDeclared(GradleDependencyConfiguration c, @Nullable GradleDependencyConfiguration before) {
        if (before == null || before.getPluginDeclared().isEmpty()) {
            return true;
        }
        for (Dependency declared : before.getPluginDeclared()) {
            for (List<Dependency> dependencies : Arrays.asList(c.getPluginDeclared(), c.getRequested())) {
                Dependency d = find(declared, dependencies);
                if (d != null && Objects.equals(d.getVersion(), declared.getVersion())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * @return How a plugin declares a dependency of a configuration, there or else in the configuration that it is
     * inherited from.
     */
    private static @Nullable Dependency declaredIn(@Nullable GradleDependencyConfiguration configuration, Dependency d,
                                                   List<GradleDependencyConfiguration> all) {
        Dependency declared = configuration == null ? null : find(d, configuration.getPluginDeclared());
        if (declared != null) {
            return declared;
        }
        for (GradleDependencyConfiguration other : all) {
            Dependency inherited = find(d, other.getPluginDeclared());
            if (inherited != null && declared != null && !Objects.equals(declared.getVersion(), inherited.getVersion())) {
                return null;
            }
            declared = inherited == null ? declared : inherited;
        }
        return declared;
    }

    private static Dependency withVersion(Dependency d, @Nullable String version) {
        return Objects.equals(d.getVersion(), version) ? d : d.withGav(d.getGav().withVersion(version));
    }

    /**
     * @return Why the lockfile can't be updated for a plugin whose declarations aren't known, or null if it can. What
     * nothing else accounts for may come from that plugin.
     */
    private static @Nullable String unknown(GradleProject project, GroupArtifact plugin, @Nullable GroupArtifactVersion is,
                                            Map<GroupArtifact, String> classpath, List<MavenRepository> repositories, ExecutionContext ctx) {
        if (is != null && Lockfiles.isStrict(ctx)) {
            return STRICT;
        }
        Set<Object> accountedFor = null;
        for (GradleDependencyConfiguration c : project.getConfigurations()) {
            for (Dependency d : added(c, ctx)) {
                if (ADDED_BY_GRADLE.contains(d.getGroupId()) || Lockfiles.toolVersions(d.getArtifactId(), ctx).contains(d.getVersion())) {
                    continue;
                }
                if (accountedFor == null) {
                    accountedFor = accountedFor(project, plugin, classpath, repositories, ctx);
                    if (is != null) {
                        accountedFor.add(Arrays.asList(is.getGroupId(), is.getVersion()));
                    }
                }
                if (!accountedFor.contains(Arrays.asList(d.getGroupId(), d.getVersion())) &&
                    !accountedFor.contains(new GroupArtifact(d.getGroupId(), d.getArtifactId()))) {
                    return "It may be what adds " + d.getGroupId() + ":" + d.getArtifactId() + ":" + d.getVersion() + " to " + c.getName() + ".";
                }
            }
        }
        return null;
    }

    /**
     * What other plugins declare, by group and version or by group and artifact.
     */
    private static Set<Object> accountedFor(GradleProject project, GroupArtifact upgraded, Map<GroupArtifact, String> classpath,
                                            List<MavenRepository> repositories, ExecutionContext ctx) {
        Set<Object> accountedFor = new HashSet<>();
        classpath.forEach((artifact, version) -> {
            String pluginId = PluginClasspath.pluginId(artifact);
            if (artifact.equals(upgraded) || pluginId != null && !isApplied(pluginId, project)) {
                return;
            }
            try {
                GroupArtifactVersion module = module(artifact, version, repositories, ctx);
                accountedFor.add(Arrays.asList(module.getGroupId(), module.getVersion()));
                PluginDeclarations declarations = describing(pluginId, module, project);
                List<GradleDependencyConfiguration> declared = declarations == null ? null :
                        declarations.declaredBy(version, PluginJar.of(module, repositories, ctx));
                for (GradleDependencyConfiguration c : declared == null ? Collections.<GradleDependencyConfiguration>emptyList() : declared) {
                    for (Dependency d : c.getPluginDeclared()) {
                        accountedFor.add(new GroupArtifact(d.getGroupId(), d.getArtifactId()));
                    }
                }
            } catch (MavenDownloadingException ignored) {
                // What it declares stays unaccounted for
            }
        });
        return accountedFor;
    }

    /**
     * @return A dependency that still has the old version of a tool, as when another plugin adds a part of the tool.
     */
    private static @Nullable String leftBehind(GradleProject project, List<GradleDependencyConfiguration> before,
                                               List<GradleDependencyConfiguration> after, ExecutionContext ctx) {
        for (GradleDependencyConfiguration cBefore : before) {
            GradleDependencyConfiguration cAfter = named(cBefore.getName(), after);
            for (Dependency was : cBefore.getPluginDeclared()) {
                Dependency is = cAfter == null ? null : find(was, cAfter.getPluginDeclared());
                if (is == null || Objects.equals(was.getVersion(), is.getVersion())) {
                    continue;
                }
                for (GradleDependencyConfiguration c : project.getConfigurations()) {
                    for (Dependency d : added(c, ctx)) {
                        if (Objects.equals(was.getGroupId(), d.getGroupId()) && Objects.equals(was.getVersion(), d.getVersion()) &&
                            !Lockfiles.toolVersions(d.getArtifactId(), ctx).contains(d.getVersion())) {
                            return "Something else adds " + d.getGroupId() + ":" + d.getArtifactId() + ":" + d.getVersion() + " to " + c.getName() + ".";
                        }
                    }
                }
            }
        }
        return null;
    }

    /**
     * What plugins add to a configuration, as far as the files of the build tell.
     */
    private static List<Dependency> added(GradleDependencyConfiguration c, ExecutionContext ctx) {
        List<Dependency> added = new ArrayList<>(c.getPluginDeclared());
        for (Dependency d : c.getRequested()) {
            if (!Lockfiles.isWritten(d.getArtifactId(), ctx)) {
                added.add(d);
            }
        }
        added.removeIf(d -> d.getGroupId() == null || d.getAttributes().containsKey(ProjectAttribute.key()));
        return added;
    }

    private static @Nullable Dependency find(Dependency like, List<Dependency> dependencies) {
        for (Dependency d : dependencies) {
            if (Objects.equals(d.getGroupId(), like.getGroupId()) && Objects.equals(d.getArtifactId(), like.getArtifactId())) {
                return d;
            }
        }
        return null;
    }

    private static @Nullable GradleDependencyConfiguration named(String name, List<GradleDependencyConfiguration> configurations) {
        for (GradleDependencyConfiguration c : configurations) {
            if (name.equals(c.getName())) {
                return c;
            }
        }
        return null;
    }
}
