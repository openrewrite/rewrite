/*
 * Copyright 2020 the original author or authors.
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

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.internal.ApplicableFiles;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;

import static java.util.Collections.emptySet;

/**
 * Which files declare each version and which use it, so that a recipe whose preconditions only apply to some modules knows
 * whether it may change a version that is declared outside of them.
 */
public class SharedVersions {
    private final Map<String, Set<Path>> declaredIn = new HashMap<>();
    private final Map<Path, Set<String>> declares = new HashMap<>();
    private final Map<String, Set<Path>> usedIn = new HashMap<>();

    /**
     * The libraries of catalogs and of maps in scripts, which modules use by another name.
     */
    private final Map<GroupArtifact, Set<Path>> librariesDeclaredIn = new HashMap<>();
    private final Map<Path, Set<GroupArtifact>> declaresLibraries = new HashMap<>();
    private final Map<String, Set<GroupArtifact>> librariesByVersion = new HashMap<>();
    private final Map<GroupArtifact, Set<Path>> requestedIn = new HashMap<>();

    /**
     * The build files that the Spring dependency management plugin is applied to, and by artifact which of them resolve it.
     * Bits keep this small, as every project resolves most of the same artifacts.
     */
    private final List<Path> managedBuildFiles = new ArrayList<>();
    private final Map<GroupArtifact, BitSet> managedIn = new HashMap<>();

    /**
     * The files that the recipe's preconditions don't apply to, known once it gets to them.
     */
    private final Set<Path> notApplicable = new HashSet<>();

    public void declares(Path file, String version) {
        declaredIn.computeIfAbsent(version, k -> new LinkedHashSet<>()).add(file);
        declares.computeIfAbsent(file, k -> new LinkedHashSet<>()).add(version);
    }

    public void uses(Path file, String version) {
        usedIn.computeIfAbsent(version, k -> new LinkedHashSet<>()).add(file);
    }

    public void declaresLibrary(Path file, GroupArtifact ga) {
        librariesDeclaredIn.computeIfAbsent(ga, k -> new LinkedHashSet<>()).add(file);
        declaresLibraries.computeIfAbsent(file, k -> new LinkedHashSet<>()).add(ga);
    }

    public void libraryUses(GroupArtifact ga, String version) {
        librariesByVersion.computeIfAbsent(version, k -> new LinkedHashSet<>()).add(ga);
    }

    public void scan(SourceFile buildFile, GradleProject project) {
        if (SpringBomProperty.isPluginApplied(project)) {
            scanManaged(buildFile, project);
        }
        List<GradleDependencyConfiguration> configurations = new ArrayList<>(project.getConfigurations());
        configurations.addAll(project.getBuildscript().getConfigurations());
        for (GradleDependencyConfiguration configuration : configurations) {
            for (Dependency requested : configuration.getRequested()) {
                requests(buildFile, requested.getGroupId(), requested.getArtifactId());
            }
            for (GradleDependencyConstraint constraint : configuration.getConstraints()) {
                requests(buildFile, constraint.getGroupId(), constraint.getArtifactId());
            }
        }
    }

    private void scanManaged(SourceFile buildFile, GradleProject project) {
        int index = managedBuildFiles.size();
        managedBuildFiles.add(buildFile.getSourcePath());
        for (GradleDependencyConfiguration configuration : project.getConfigurations()) {
            for (ResolvedDependency resolved : configuration.getResolved()) {
                managedIn.computeIfAbsent(resolved.getGav().asGroupArtifact(), k -> new BitSet()).set(index);
            }
        }
    }

    /**
     * Count every build file that resolves one of these as using the version, since a BOM's property isn't named where it is used.
     */
    public void governs(String version, Collection<GroupArtifact> governed) {
        for (GroupArtifact ga : governed) {
            managedIn.getOrDefault(ga, new BitSet()).stream().forEach(i -> uses(managedBuildFiles.get(i), version));
        }
    }

    private void requests(SourceFile buildFile, @Nullable String groupId, String artifactId) {
        if (groupId != null) {
            requestedIn.computeIfAbsent(new GroupArtifact(groupId, artifactId), k -> new LinkedHashSet<>()).add(buildFile.getSourcePath());
        }
    }

    /**
     * Count the uses of a variable as uses of the version that it is set from.
     */
    public void isSetFrom(String variable, String version) {
        if (!variable.equals(version)) {
            usedIn.getOrDefault(variable, emptySet()).forEach(file -> uses(file, version));
            librariesByVersion.getOrDefault(variable, emptySet()).forEach(ga -> libraryUses(ga, version));
        }
    }

    private Set<Path> usedIn(String version) {
        Set<Path> files = new LinkedHashSet<>(usedIn.getOrDefault(version, emptySet()));
        for (GroupArtifact ga : librariesByVersion.getOrDefault(version, emptySet())) {
            files.addAll(requestedIn.getOrDefault(ga, emptySet()));
        }
        return files;
    }

    /**
     * Whether the version has to stay, so that a module needs its own.
     */
    public boolean isUsedByOthers(String version, ExecutionContext ctx) {
        return ApplicableFiles.isOnlySome(declaredIn.getOrDefault(version, emptySet()), usedIn(version), ctx);
    }

    /**
     * Whether a file that the preconditions don't apply to has a version that only modules they do apply to use.
     */
    public boolean declaresForApplicable(Path file, Predicate<String> versions, Predicate<GroupArtifact> libraries, ExecutionContext ctx) {
        notApplicable.add(file);
        for (String version : declares.getOrDefault(file, emptySet())) {
            if ((versions.test(version) || librariesByVersion.getOrDefault(version, emptySet()).stream().anyMatch(libraries)) &&
                    ApplicableFiles.isAll(usedIn(version), ctx)) {
                return true;
            }
        }
        for (GroupArtifact ga : declaresLibraries.getOrDefault(file, emptySet())) {
            if (libraries.test(ga) && includesLibrary(file, ga, ctx)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Call this before the recipe edits files, as working out its edits early says which files the preconditions don't
     * apply to, and another recipe can change that.
     */
    public void startEditing() {
        notApplicable.clear();
    }

    public boolean isApplicable(Path file) {
        return !notApplicable.contains(file);
    }

    public boolean hasDeclarations(Path file) {
        return declares.containsKey(file) || declaresLibraries.containsKey(file);
    }

    /**
     * Whether a version may change in this file.
     */
    public boolean includes(Path file, String version, ExecutionContext ctx) {
        return isApplicable(file) ? !isUsedByOthers(version, ctx) : ApplicableFiles.isAll(usedIn(version), ctx);
    }

    public boolean includesLibrary(Path file, GroupArtifact ga, ExecutionContext ctx) {
        Set<Path> users = requestedIn.getOrDefault(ga, emptySet());
        return isApplicable(file) ? !ApplicableFiles.isOnlySome(librariesDeclaredIn.getOrDefault(ga, emptySet()), users, ctx) :
                ApplicableFiles.isAll(users, ctx);
    }
}
