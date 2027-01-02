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
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.RemoveResolutionRules;
import org.openrewrite.gradle.internal.RemoveResolutionRules.SharedPin;
import org.openrewrite.gradle.internal.SharedDeclarations;
import org.openrewrite.gradle.internal.SpringManagedVersions;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static java.util.Collections.emptyList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;
import static java.util.Objects.requireNonNull;
import static org.openrewrite.gradle.internal.DependencyDeclarations.block;
import static org.openrewrite.internal.StringUtils.matchesGlob;

/**
 * The part of {@link RemoveRedundantDependencyVersions} for pins in blocks like {@code subprojects}, which are redundant
 * only when they are for every project that uses them.
 */
@Value
@EqualsAndHashCode(callSuper = false)
class RemoveRedundantSharedPins extends ScanningRecipe<RemoveRedundantSharedPins.Projects> {
    @Option(displayName = "Group",
            description = "Group glob expression pattern used to match dependencies that should be managed.",
            example = "com.google.*",
            required = false)
    @Nullable
    String groupPattern;

    @Option(displayName = "Artifact",
            description = "Artifact glob expression pattern used to match dependencies that should be managed.",
            example = "guava*",
            required = false)
    @Nullable
    String artifactPattern;

    @Option(displayName = "Only if managed version is ...",
            description = "Only remove the pin if the managed version has the specified comparative relationship to it. " +
                          "Default `eq`.",
            valid = {"ANY", "EQ", "LT", "LTE", "GT", "GTE"},
            required = false)
    RemoveRedundantDependencyVersions.@Nullable Comparator onlyIfManagedVersionIs;

    String displayName = "Remove redundant versions pinned for several projects";

    String description = "Remove versions pinned by `resolutionStrategy.eachDependency` rules in `allprojects`, `subprojects` " +
               "and `project` blocks when a platform or the `io.spring.dependency-management` plugin manages them in every " +
               "project that uses them.";

    /**
     * What a project does with a version pinned in it.
     */
    @Value
    static class Use {
        /**
         * Whether the pin is redundant with the platforms the project had during the scan.
         */
        boolean redundant;

        /**
         * The platforms that decide the version in every configuration that uses the pin, once it is gone.
         */
        Set<GroupArtifactVersion> platforms;

        List<MavenRepository> repositories;
    }

    /**
     * What the scan finds. All of it is from before any edit, so an edit reads a platform's new version from the file
     * at hand: the text of the build file with the pins, or the marker of a project the pins are for.
     */
    static class Projects {
        final SharedDeclarations files = new SharedDeclarations();
        final Map<Path, List<SharedPin>> pins = new ConcurrentHashMap<>();

        /**
         * By build file with shared pins, the versions of the platforms it names.
         */
        final Map<Path, Map<String, String>> platforms = new ConcurrentHashMap<>();

        /**
         * By build file, the versions pinned in its project.
         */
        final Map<Path, Map<GroupArtifactVersion, Use>> uses = new ConcurrentHashMap<>();

        List<Use> uses(Path file, String block, GroupArtifactVersion pin) {
            List<Use> found = new ArrayList<>();
            for (Path project : files.configuredBy(file, block)) {
                Use use = uses.getOrDefault(project, emptyMap()).get(pin);
                if (use != null) {
                    found.add(use);
                }
            }
            return found;
        }

        Set<String> pinnedNames(Path file, SharedPin pin) {
            if (pin.getNames() != null) {
                return pin.getNames();
            }
            Set<String> names = new HashSet<>();
            for (Path project : files.configuredBy(file, pin.getBlock())) {
                for (GroupArtifactVersion gav : uses.getOrDefault(project, emptyMap()).keySet()) {
                    if (pin.getGroup().equals(gav.getGroupId()) && pin.getVersion().equals(gav.getVersion())) {
                        names.add(gav.getArtifactId());
                    }
                }
            }
            return names;
        }
    }

    /**
     * @param platforms the versions that platforms have now, by {@code "group:artifact"}.
     */
    private Set<GroupArtifactVersion> redundant(Projects acc, Path file, String block, Map<String, String> platforms, ExecutionContext ctx) {
        Set<GroupArtifactVersion> redundant = new HashSet<>();
        for (SharedPin pin : acc.pins.getOrDefault(file, emptyList())) {
            if (!pin.getBlock().equals(block)) {
                continue;
            }
            List<GroupArtifactVersion> found = new ArrayList<>();
            Set<String> names = acc.pinnedNames(file, pin);
            for (String name : names) {
                GroupArtifactVersion gav = new GroupArtifactVersion(pin.getGroup(), name, pin.getVersion());
                List<Use> uses = acc.uses(file, block, gav);
                if (!uses.isEmpty() && uses.stream().allMatch(use -> use.isRedundant() ||
                        isRedundantAfterUpgrade(gav, use, acc.platforms.getOrDefault(file, emptyMap()), platforms, ctx))) {
                    found.add(gav);
                }
            }
            if (pin.getNames() != null || found.size() == names.size()) {
                redundant.addAll(found);
            }
        }
        return redundant;
    }

    /**
     * A project resolves at least the version a platform manages, so an upgraded platform needs no other look at the
     * project when any newer version will do. Only an upgrade in the file with the pins counts, as that is one an edit
     * of either file can see.
     */
    private boolean isRedundantAfterUpgrade(GroupArtifactVersion pin, Use use, Map<String, String> before, Map<String, String> after,
                                            ExecutionContext ctx) {
        if (onlyIfManagedVersionIs != RemoveRedundantDependencyVersions.Comparator.GTE &&
            onlyIfManagedVersionIs != RemoveRedundantDependencyVersions.Comparator.GT &&
            onlyIfManagedVersionIs != RemoveRedundantDependencyVersions.Comparator.ANY) {
            return false;
        }
        for (GroupArtifactVersion platform : use.getPlatforms()) {
            String ga = platform.getGroupId() + ":" + platform.getArtifactId();
            String version = after.get(ga);
            if (version != null && !version.equals(platform.getVersion()) && requireNonNull(platform.getVersion()).equals(before.get(ga)) &&
                redundantVersions().matchesComparator(managedVersion(platform.withVersion(version), pin, use.getRepositories(), ctx), requireNonNull(pin.getVersion()))) {
                return true;
            }
        }
        return false;
    }

    private static @Nullable String managedVersion(GroupArtifactVersion platform, GroupArtifactVersion pin,
                                                   List<MavenRepository> repositories, ExecutionContext ctx) {
        MavenPomDownloader mpd = new MavenPomDownloader(ctx);
        try {
            return mpd.download(platform, null, null, repositories).resolve(emptyList(), mpd, ctx)
                    .getManagedVersion(pin.getGroupId(), pin.getArtifactId(), null, null);
        } catch (MavenDownloadingException e) {
            // A platform that can't be downloaded can't be shown to manage a pinned version
            return null;
        }
    }

    @Override
    public Projects getInitialValue(ExecutionContext ctx) {
        return new Projects();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Projects acc) {
        return Lockfiles.scanner(Preconditions.check(new IsBuildGradle<>(), new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    JavaSourceFile buildFile = (JavaSourceFile) tree;
                    buildFile.getMarkers().findFirst(GradleProject.class)
                            .filter(project -> !StringUtils.isBlank(project.getPath()))
                            .ifPresent(project -> {
                                acc.files.record(buildFile, buildFile);
                                List<SharedPin> pins = RemoveResolutionRules.sharedPins(buildFile);
                                if (!pins.isEmpty()) {
                                    acc.pins.put(buildFile.getSourcePath(), pins);
                                    acc.platforms.put(buildFile.getSourcePath(), SpringManagedVersions.namedBoms(buildFile));
                                }
                                Map<GroupArtifactVersion, Use> uses = uses(project, ctx);
                                if (!uses.isEmpty()) {
                                    acc.uses.put(buildFile.getSourcePath(), uses);
                                }
                            });
                }
                return (J) tree;
            }
        }), () -> getVisitor(acc));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Projects acc) {
        if (acc.pins.isEmpty()) {
            return TreeVisitor.noop();
        }
        return Lockfiles.editor(Preconditions.check(new IsBuildGradle<>(), new RemoveResolutionRules() {
            Path file;
            Map<String, String> platforms = emptyMap();

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof JavaSourceFile)) {
                    return super.visit(tree, ctx);
                }
                JavaSourceFile buildFile = (JavaSourceFile) tree;
                file = buildFile.getSourcePath();
                platforms = acc.pins.containsKey(file) ? SpringManagedVersions.namedBoms(buildFile) : emptyMap();
                J after = super.visit(tree, ctx);
                GradleProject project = after == null ? null : after.getMarkers().findFirst(GradleProject.class).orElse(null);
                if (project == null) {
                    return after;
                }

                Set<GroupArtifactVersion> removed = new LinkedHashSet<>();
                Map<String, String> requested = null;
                for (Map.Entry<Path, List<SharedPin>> shared : acc.pins.entrySet()) {
                    Set<String> blocks = new LinkedHashSet<>();
                    for (SharedPin pin : shared.getValue()) {
                        if (acc.files.configuredBy(shared.getKey(), pin.getBlock()).contains(file)) {
                            blocks.add(pin.getBlock());
                        }
                    }
                    for (String block : blocks) {
                        requested = requested == null ? requestedPlatforms(project) : requested;
                        removed.addAll(redundant(acc, shared.getKey(), block, shared.getKey().equals(file) ? platforms : requested, ctx));
                    }
                }

                // The plugin still imposes a version that is the same as the pin
                removed.removeIf(pin -> requireNonNull(pin.getVersion()).equals(versionManagedByPlugin(project, pin)));
                GradleProject updated = removed.isEmpty() ? project : withoutPins(project, new ArrayList<>(removed), ctx);
                return updated == project ? after : after.withMarkers(after.getMarkers().setByType(updated));
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                return "eachDependency".equals(method.getSimpleName()) && block(getCursor()) == null ?
                        method : super.visitMethodInvocation(method, ctx);
            }

            @Override
            protected Collection<String> pinnedNames(String group, String version, boolean inBuildscript) {
                return acc.pinnedNames(file, new SharedPin(requireNonNull(block(getCursor())), group, null, version));
            }

            @Override
            protected boolean isCandidate(GroupArtifactVersion pin, @Nullable String because, boolean inBuildscript, ExecutionContext ctx) {
                return because == null && !inBuildscript;
            }

            @Override
            protected List<GroupArtifactVersion> redundantPins(List<GroupArtifactVersion> candidates, boolean inBuildscript, ExecutionContext ctx) {
                List<GroupArtifactVersion> redundant = new ArrayList<>(candidates);
                redundant.retainAll(RemoveRedundantSharedPins.this.redundant(acc, file, requireNonNull(block(getCursor())), platforms, ctx));
                return redundant;
            }

            @Override
            protected boolean isRedundant(GroupArtifactVersion pin, List<String> versionsWithoutPin) {
                return isManaged(pin, versionsWithoutPin);
            }

            @Override
            protected GradleProject update(GradleProject project, List<GroupArtifactVersion> removed,
                                           List<GroupArtifactVersion> removedFromBuildscript, ExecutionContext ctx) {
                // A block like subprojects doesn't configure this project
                return project;
            }
        }));
    }

    /**
     * The versions that rules, rather than declared constraints, pin in the project.
     */
    private Set<GroupArtifactVersion> pinned(GradleProject project) {
        Set<GroupArtifactVersion> pinned = new LinkedHashSet<>();
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            for (GradleDependencyConstraint constraint : configuration.getConstraints()) {
                if (constraint.getStrictVersion() != null && StringUtils.isBlank(constraint.getRequiredVersion()) &&
                    matchesGlob(constraint.getGroupId(), groupPattern) && matchesGlob(constraint.getArtifactId(), artifactPattern)) {
                    pinned.add(new GroupArtifactVersion(constraint.getGroupId(), constraint.getArtifactId(), constraint.getStrictVersion()));
                }
            }
        }
        return pinned;
    }

    private Map<GroupArtifactVersion, Use> uses(GradleProject project, ExecutionContext ctx) {
        Set<GroupArtifactVersion> pins = pinned(project);
        Collection<ResolvedPom> platforms = null;
        Set<GroupArtifactVersion> redundant = new HashSet<>();
        List<GroupArtifactVersion> candidates = new ArrayList<>();
        for (GroupArtifactVersion pin : pins) {
            String managedByPlugin = versionManagedByPlugin(project, pin);
            String managed = managedByPlugin;
            if (managed == null) {
                if (platforms == null) {
                    platforms = RemoveRedundantDependencyVersions.requestedPlatforms(project.getConfigurations(), project.getMavenRepositories(), ctx);
                }
                managed = RemoveRedundantDependencyVersions.managedVersion(pin.asGroupArtifact(), platforms);
            }
            if (redundantVersions().matchesComparator(managed, requireNonNull(pin.getVersion()))) {
                // The plugin gives the same version without the pin
                (pin.getVersion().equals(managedByPlugin) ? redundant : candidates).add(pin);
            }
        }
        if (!candidates.isEmpty()) {
            List<GradleDependencyConfiguration> without = RemoveResolutionRules.withoutPins(project, candidates, ctx).getConfigurations();
            for (GroupArtifactVersion pin : candidates) {
                if (isManaged(pin, RemoveResolutionRules.versionsWithoutPin(pin, project.getConfigurations(), without))) {
                    redundant.add(pin);
                }
            }
        }
        Map<GroupArtifactVersion, Use> uses = new HashMap<>();
        for (GroupArtifactVersion pin : pins) {
            boolean isRedundant = redundant.contains(pin);
            uses.put(pin, new Use(isRedundant, isRedundant ? emptySet() : decidingPlatforms(project, pin, ctx), project.getMavenRepositories()));
        }
        return uses;
    }

    private static Set<GroupArtifactVersion> decidingPlatforms(GradleProject project, GroupArtifactVersion pin, ExecutionContext ctx) {
        String managedByPlugin = versionManagedByPlugin(project, pin);
        if (managedByPlugin != null) {
            Set<GroupArtifactVersion> imported = new LinkedHashSet<>(project.getSpringDependencyManagementPlugin().getImportedBoms());
            // Anything else, like a property the project sets, still decides after an upgrade
            imported.removeIf(bom -> !managedByPlugin.equals(managedVersion(bom, pin, project.getMavenRepositories(), ctx)));
            return imported;
        }
        Set<GroupArtifactVersion> shared = null;
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            ResolvedDependency resolved = configuration.isCanBeResolved() ?
                    configuration.findResolvedDependency(pin.getGroupId(), pin.getArtifactId()) : null;
            if (resolved != null && resolved.getVersion().equals(pin.getVersion())) {
                Set<GroupArtifactVersion> platforms = platforms(configuration);
                if (shared == null) {
                    shared = platforms;
                } else {
                    shared.retainAll(platforms);
                }
            }
        }
        return shared == null ? emptySet() : shared;
    }

    private static Set<GroupArtifactVersion> platforms(GradleDependencyConfiguration configuration) {
        Set<GroupArtifactVersion> platforms = new LinkedHashSet<>();
        for (Dependency requested : configuration.getRequested()) {
            if (requested.getVersion() != null && requested.findAttribute(Category.class).filter(Category::isBom).isPresent()) {
                platforms.add(requested.getGav());
            }
        }
        return platforms;
    }

    /**
     * The versions of the platforms a project's marker lists, by {@code "group:artifact"}.
     */
    private static Map<String, String> requestedPlatforms(GradleProject project) {
        Set<GroupArtifactVersion> platforms = new LinkedHashSet<>();
        if (project.getSpringDependencyManagementPlugin() != null) {
            platforms.addAll(project.getSpringDependencyManagementPlugin().getImportedBoms());
        }
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            platforms.addAll(platforms(configuration));
        }
        Map<String, String> versions = new HashMap<>();
        for (GroupArtifactVersion platform : platforms) {
            versions.put(platform.getGroupId() + ":" + platform.getArtifactId(), platform.getVersion());
        }
        return versions;
    }

    private boolean isManaged(GroupArtifactVersion pin, List<String> versionsWithoutPin) {
        return versionsWithoutPin.stream()
                .allMatch(v -> !v.isEmpty() && redundantVersions().matchesComparator(v, requireNonNull(pin.getVersion())));
    }

    private RemoveRedundantDependencyVersions redundantVersions() {
        return new RemoveRedundantDependencyVersions(groupPattern, artifactPattern, onlyIfManagedVersionIs);
    }

    private static @Nullable String versionManagedByPlugin(GradleProject project, GroupArtifactVersion pin) {
        SpringDependencyManagementPlugin plugin = project.getSpringDependencyManagementPlugin();
        return plugin == null ? null : plugin.getManagedVersions().get(pin.getGroupId() + ":" + pin.getArtifactId());
    }
}
