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
package org.openrewrite.gradle.internal;

import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.attributes.ProjectAttribute;
import org.openrewrite.gradle.marker.*;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;

import java.util.*;

import static java.util.Collections.emptyList;

/**
 * What a project declares, without what that resolved to, in values small enough to keep for every project of a build.
 */
@Value
class DeclaredProject {
    private static final String CLASSPATH = "buildscript";

    String path;

    @Nullable
    String group;

    String name;

    @Nullable
    String version;

    List<MavenRepository> repositories;
    List<DeclaredConfiguration> configurations;
    List<MavenRepository> buildscriptRepositories;
    List<DeclaredConfiguration> buildscriptConfigurations;

    @Nullable
    SpringManagement springManagement;

    static DeclaredProject of(GradleProject project) {
        GradleBuildscript buildscript = project.getBuildscript();
        SpringDependencyManagementPlugin spring = project.getSpringDependencyManagementPlugin();
        return new DeclaredProject(project.getPath(), project.getGroup(), project.getName(), project.getVersion(),
                project.getMavenRepositories(), configurations(project.getConfigurations()),
                buildscript.getMavenRepositories(), configurations(buildscript.getConfigurations()),
                spring == null ? null : new SpringManagement(spring.getImportedBoms(), spring.getImportedProperties(), spring.getManagedVersions()));
    }

    /**
     * @return What a build or settings script declares, or null for a file without a Gradle model.
     */
    static @Nullable DeclaredProject of(SourceFile script) {
        GradleProject project = script.getMarkers().findFirst(GradleProject.class).orElse(null);
        if (project != null) {
            return of(project);
        }
        GradleSettings settings = script.getMarkers().findFirst(GradleSettings.class).orElse(null);
        return settings == null ? null : new DeclaredProject("settings", null, "settings", null, emptyList(), emptyList(),
                settings.getBuildscript().getMavenRepositories(), configurations(settings.getBuildscript().getConfigurations()), null);
    }

    static DeclaredProject of(GradleBuildscript buildscript) {
        return new DeclaredProject(CLASSPATH, null, CLASSPATH, null, buildscript.getMavenRepositories(),
                configurations(buildscript.getConfigurations()), emptyList(), emptyList(), null);
    }

    /**
     * @return The script's own classpath, as if it were a project of its own.
     */
    DeclaredProject getClasspath() {
        return new DeclaredProject(CLASSPATH, null, CLASSPATH, null, buildscriptRepositories, buildscriptConfigurations,
                emptyList(), emptyList(), null);
    }

    static Set<String> projectDependencies(GradleProject project) {
        Set<String> paths = new LinkedHashSet<>();
        for (GradleDependencyConfiguration c : project.getConfigurations()) {
            paths.addAll(projectDependencies(c));
        }
        return paths;
    }

    static Set<String> projectDependencies(GradleDependencyConfiguration configuration) {
        Set<String> paths = new LinkedHashSet<>();
        for (Dependency requested : configuration.getRequested()) {
            String path = requested.getAttributes().get(ProjectAttribute.key());
            if (path != null) {
                paths.add(path);
            }
        }
        return paths;
    }

    /**
     * Whether projects that depend on this one get the same from it.
     */
    boolean offersTheSame(DeclaredProject other) {
        return declaredModules(offered()).equals(declaredModules(other.offered()));
    }

    private List<DeclaredConfiguration> offered() {
        Set<String> names = new HashSet<>();
        Deque<DeclaredConfiguration> queue = new ArrayDeque<>(ListUtils.filter(configurations, c -> c.isCanBeConsumed() && !c.isCanBeResolved()));
        while (!queue.isEmpty()) {
            DeclaredConfiguration offered = queue.remove();
            if (names.add(offered.getName())) {
                queue.addAll(ListUtils.filter(configurations, c -> offered.getExtendsFrom().contains(c.getName())));
            }
        }
        return ListUtils.filter(configurations, c -> names.contains(c.getName()));
    }

    boolean declaresTheSame(DeclaredProject other) {
        return getDeclaredModules().equals(other.getDeclaredModules()) && getManagedVersions().equals(other.getManagedVersions()) &&
                getResolvableConfigurations().equals(other.getResolvableConfigurations()) && getAttributes().equals(other.getAttributes());
    }

    boolean hasDependencies() {
        return configurations.stream().anyMatch(c -> !c.getRequested().isEmpty());
    }

    /**
     * What each configuration asks for of the modules it resolves to, such as the version of Gradle that a plugin is for.
     */
    Map<String, Map<String, String>> getAttributes() {
        Map<String, Map<String, String>> attributes = new HashMap<>();
        for (DeclaredConfiguration c : configurations) {
            if (c.isCanBeResolved()) {
                attributes.put(c.getName(), c.getAttributes());
            }
        }
        return attributes;
    }

    Set<String> getResolvableConfigurations() {
        Set<String> names = new HashSet<>();
        for (DeclaredConfiguration c : configurations) {
            // Gradle doesn't lock these two
            if (c.isCanBeResolved() && !"archives".equals(c.getName()) && !"default".equals(c.getName())) {
                names.add(c.getName());
            }
        }
        return names;
    }

    /**
     * How each module is declared, by configuration.
     */
    Map<String, Set<List<Object>>> getDeclaredModules() {
        return declaredModules(configurations);
    }

    private static Map<String, Set<List<Object>>> declaredModules(Collection<DeclaredConfiguration> configurations) {
        Map<String, Set<List<Object>>> declared = new HashMap<>();
        for (DeclaredConfiguration c : configurations) {
            for (List<Dependency> dependencies : Arrays.asList(c.getRequested(), c.getPluginDeclared())) {
                for (Dependency d : dependencies) {
                    declared.computeIfAbsent(d.getGroupId() + ":" + d.getArtifactId(), k -> new HashSet<>()).add(Arrays.asList(c.getName(), d));
                }
            }
            for (GradleDependencyConstraint k : c.getConstraints()) {
                declared.computeIfAbsent(k.getGroupId() + ":" + k.getArtifactId(), m -> new HashSet<>()).add(Arrays.asList(c.getName(), k));
            }
        }
        return declared;
    }

    Map<String, String> getManagedVersions() {
        return springManagement == null ? Collections.emptyMap() : springManagement.getManagedVersions();
    }

    GradleProject toGradleProject() {
        return GradleProject.builder()
                .path(path)
                .group(group)
                .name(name)
                .version(version)
                .mavenRepositories(repositories)
                .nameToConfiguration(nameToConfiguration(configurations))
                .buildscript(getClasspath().toBuildscript())
                .springDependencyManagementPlugin(springManagement == null ? null : SpringDependencyManagementPlugin.builder()
                        .importedBoms(springManagement.getImportedBoms())
                        .importedProperties(springManagement.getImportedProperties())
                        .managedVersions(springManagement.getManagedVersions())
                        .build())
                .build();
    }

    GradleBuildscript toBuildscript() {
        return GradleBuildscript.builder()
                .mavenRepositories(repositories)
                .nameToConfiguration(nameToConfiguration(configurations))
                .build();
    }

    private static List<DeclaredConfiguration> configurations(Collection<GradleDependencyConfiguration> configurations) {
        List<DeclaredConfiguration> declared = new ArrayList<>(configurations.size());
        for (GradleDependencyConfiguration c : configurations) {
            List<String> extendsFrom = new ArrayList<>(c.getExtendsFrom().size());
            for (GradleDependencyConfiguration extended : c.getExtendsFrom()) {
                extendsFrom.add(extended.getName());
            }
            declared.add(new DeclaredConfiguration(c.getName(), c.isTransitive(), c.isCanBeResolved(), c.isCanBeConsumed(),
                    c.isCanBeDeclared(), extendsFrom, c.getRequested(), c.getConstraints(), c.getAttributes(),
                    c.getExclusions(), c.getPluginDeclared()));
        }
        return declared;
    }

    private static Map<String, GradleDependencyConfiguration> nameToConfiguration(List<DeclaredConfiguration> configurations) {
        Map<String, GradleDependencyConfiguration> named = new LinkedHashMap<>();
        for (DeclaredConfiguration c : configurations) {
            named.put(c.getName(), GradleDependencyConfiguration.builder()
                    .name(c.getName())
                    .isTransitive(c.isTransitive())
                    .isCanBeResolved(c.isCanBeResolved())
                    .isCanBeConsumed(c.isCanBeConsumed())
                    .isCanBeDeclared(c.isCanBeDeclared())
                    .extendsFrom(new ArrayList<>())
                    .requested(c.getRequested())
                    .directResolved(new ArrayList<>())
                    .constraints(c.getConstraints())
                    .attributes(c.getAttributes())
                    .exclusions(c.getExclusions())
                    .pluginDeclared(c.getPluginDeclared())
                    .build());
        }
        for (DeclaredConfiguration c : configurations) {
            List<GradleDependencyConfiguration> extendsFrom = new ArrayList<>(c.getExtendsFrom().size());
            for (String extended : c.getExtendsFrom()) {
                if (named.containsKey(extended)) {
                    extendsFrom.add(named.get(extended));
                }
            }
            named.get(c.getName()).unsafeSetExtendsFrom(extendsFrom);
        }
        return named;
    }

    @Value
    static class DeclaredConfiguration {
        String name;
        boolean isTransitive;
        boolean isCanBeResolved;
        boolean isCanBeConsumed;
        boolean isCanBeDeclared;
        List<String> extendsFrom;
        List<Dependency> requested;
        List<GradleDependencyConstraint> constraints;
        Map<String, String> attributes;
        List<GroupArtifact> exclusions;
        List<Dependency> pluginDeclared;
    }

    @Value
    static class SpringManagement {
        List<GroupArtifactVersion> importedBoms;
        Map<String, String> importedProperties;
        Map<String, String> managedVersions;
    }
}
