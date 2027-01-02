/*
 * Copyright 2026 the original author or authors.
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
package org.openrewrite.gradle.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.Cursor;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.VersionSource;
import org.openrewrite.gradle.trait.VersionCatalog;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.toml.tree.Toml;
import org.openrewrite.trait.VisitFunction2;

import java.nio.file.Path;
import java.util.*;

import static java.util.Collections.emptyMap;
import static java.util.Collections.emptySet;

/**
 * The {@link VersionSource}s of the projects a recipe has scanned. For older LSTs without any, {@link CatalogFileNames}
 * stands in.
 */
public class RecordedVersions {
    private static final String PLUGIN_MARKER_SUFFIX = ".gradle.plugin";

    /**
     * False when the host running this recipe is older than the recipe. Its LSTs have no version sources either.
     */
    private static final boolean SUPPORTED = hasVersionSources();

    private static boolean hasVersionSources() {
        try {
            GradleProject.class.getMethod("getVersionSources");
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private final Set<Path> catalogs = new HashSet<>();
    private final Map<String, Map<GroupArtifact, Set<Use>>> uses = new LinkedHashMap<>();
    private final Map<GroupArtifact, Set<String>> names = new HashMap<>();

    /**
     * One place that requests a dependency.
     */
    @Value
    public static class Use {
        Path buildFile;
        String projectPath;
        String configurationName;
        boolean constraint;
        String version;
        ProjectRepositories repositories;
    }

    /**
     * Scan the marker of a project's build file.
     */
    public void scan(SourceFile buildFile, GradleProject project) {
        if (!SUPPORTED || project.getVersionSources() == null || project.getVersionSources().isEmpty()) {
            return;
        }
        Map<GroupArtifact, Set<String>> namesHere = new HashMap<>();
        for (VersionSource source : project.getVersionSources()) {
            boolean catalog = isToml(source.getSourcePath());
            if (catalog) {
                catalogs.add(source.getSourcePath());
            }
            String name = catalog ? VersionRead.catalogVersion(source.getSourcePath(), source.getName()) : source.getName();
            for (GroupArtifact ga : source.getDependencies()) {
                namesHere.computeIfAbsent(ga, k -> new LinkedHashSet<>()).add(name);
                names.computeIfAbsent(ga, k -> new LinkedHashSet<>()).add(name);
            }
        }
        ProjectRepositories repositories = ProjectRepositories.of(project);
        List<GradleDependencyConfiguration> configurations = new ArrayList<>(project.getConfigurations());
        configurations.addAll(project.getBuildscript().getConfigurations());
        for (GradleDependencyConfiguration configuration : configurations) {
            for (Dependency requested : configuration.getRequested()) {
                if (!isInherited(configuration, requested)) {
                    addUse(namesHere, buildFile, project, configuration, false, requested, repositories);
                }
            }
            for (Dependency added : configuration.getPluginDeclared()) {
                addUse(namesHere, buildFile, project, configuration, false, added, repositories);
            }
            for (GradleDependencyConstraint constraint : configuration.getConstraints()) {
                addUse(namesHere, buildFile, project, configuration, true, constraint.getGroupId(), constraint.getArtifactId(),
                        constraint.approximateEffectiveVersion(), repositories);
            }
        }
    }

    private static boolean isInherited(GradleDependencyConfiguration configuration, Dependency requested) {
        for (GradleDependencyConfiguration extended : configuration.allExtendsFrom()) {
            if (extended.findRequestedDependency(requested.getGroupId(), requested.getArtifactId()) != null) {
                return true;
            }
        }
        return false;
    }

    private void addUse(Map<GroupArtifact, Set<String>> namesHere, SourceFile buildFile, GradleProject project,
                        GradleDependencyConfiguration configuration, boolean constraint, Dependency dependency, ProjectRepositories repositories) {
        addUse(namesHere, buildFile, project, configuration, constraint, dependency.getGroupId(), dependency.getArtifactId(),
                dependency.getVersion(), repositories);
    }

    private void addUse(Map<GroupArtifact, Set<String>> namesHere, SourceFile buildFile, GradleProject project,
                        GradleDependencyConfiguration configuration, boolean constraint, @Nullable String groupId, String artifactId,
                        @Nullable String version, ProjectRepositories repositories) {
        if (groupId == null || StringUtils.isBlank(version)) {
            return;
        }
        GroupArtifact ga = new GroupArtifact(groupId, artifactId);
        for (String name : namesHere.getOrDefault(ga, emptySet())) {
            uses.computeIfAbsent(name, k -> new LinkedHashMap<>())
                    .computeIfAbsent(ga, k -> new LinkedHashSet<>())
                    .add(new Use(buildFile.getSourcePath(), project.getPath(), configuration.getName(), constraint, version, repositories));
        }
    }

    /**
     * @return the uses of each version by dependency. A version is a property's name, or what
     * {@link VersionRead#catalogVersion} calls it.
     */
    public Map<String, Map<GroupArtifact, Set<Use>>> getUses() {
        return uses;
    }

    public Map<GroupArtifact, Set<Use>> getUses(String name) {
        return uses.getOrDefault(name, emptyMap());
    }

    /**
     * @return the names of the versions that a dependency uses.
     */
    public Set<String> getNames(GroupArtifact ga) {
        return names.getOrDefault(ga, emptySet());
    }

    public boolean isCatalog(Path file) {
        return catalogs.contains(file) || isKnownWithoutRecord(file);
    }

    private static boolean isToml(Path file) {
        return file.toString().endsWith(".toml");
    }

    private static boolean isKnownWithoutRecord(Path file) {
        return VersionRead.isDefaultCatalog(file) || CatalogFileNames.isCatalog(file);
    }

    /**
     * @return the catalog that a file holds if it is one, though nothing in its name says so. Whether it is one is
     * known from {@link #isCatalog} once everything is scanned.
     */
    public static @Nullable VersionCatalog possibleCatalog(@Nullable Tree tree) {
        return tree instanceof Toml.Document && !isKnownWithoutRecord(((Toml.Document) tree).getSourcePath()) ? catalogIn(tree) : null;
    }

    private static @Nullable VersionCatalog catalogIn(Tree tree) {
        return new VersionCatalog.Matcher().get(new Cursor(new Cursor(null, Cursor.ROOT_VALUE), tree)).orElse(null);
    }

    /**
     * Visits every catalog, whatever its file is called. For use once everything is scanned.
     */
    public <P> TreeVisitor<?, P> catalogVisitor(VisitFunction2<VersionCatalog, P> visitor) {
        TreeVisitor<?, P> byName = new VersionCatalog.Matcher().asVisitor(visitor);
        return new TreeVisitor<Tree, P>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, P p) {
                return byName.isAcceptable(sourceFile, p) ||
                       sourceFile instanceof Toml.Document && isCatalog(sourceFile.getSourcePath());
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, P p) {
                if (!(tree instanceof Toml.Document) || byName.isAcceptable((SourceFile) tree, p)) {
                    return byName.visit(tree, p);
                }
                VersionCatalog catalog = catalogIn(tree);
                return catalog == null ? tree : visitor.visit(catalog, p);
            }
        };
    }

    /**
     * @return the id of the plugin that this is the marker artifact of, or null if it isn't one.
     */
    public static @Nullable String pluginId(GroupArtifact ga) {
        return ga.getArtifactId().equals(ga.getGroupId() + PLUGIN_MARKER_SUFFIX) ? ga.getGroupId() : null;
    }
}
