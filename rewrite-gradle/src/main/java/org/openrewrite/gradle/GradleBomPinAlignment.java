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
package org.openrewrite.gradle;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.SpringDependencyManagementPlugin;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.semver.Semver;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Collections.emptyList;

final class GradleBomPinAlignment {
    private GradleBomPinAlignment() {
    }

    static boolean hasVersionBlock(GradleDependency dependency) {
        AtomicBoolean found = new AtomicBoolean();
        new JavaIsoVisitor<AtomicBoolean>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, AtomicBoolean versionBlock) {
                if ("version".equals(method.getSimpleName()) &&
                        method.getArguments().stream().anyMatch(J.Lambda.class::isInstance)) {
                    versionBlock.set(true);
                }
                return super.visitMethodInvocation(method, versionBlock);
            }
        }.visit(dependency.getTree(), found);
        return found.get();
    }

    static @Nullable String managedVersion(GradleProject project, String configurationName, Dependency requested,
                                          ExecutionContext ctx) throws MavenDownloadingException {
        GradleDependencyConfiguration configuration = project.getConfiguration(configurationName);
        if (configuration == null) {
            return null;
        }
        if (configuration.isCanBeResolved()) {
            return managedVersion(project, configuration, requested, ctx);
        }
        String floor = null;
        boolean hasConsumer = false;
        for (GradleDependencyConfiguration consumer : project.configurationsExtendingFrom(configuration, true)) {
            if (!consumer.isCanBeResolved()) {
                continue;
            }
            hasConsumer = true;
            String version = managedVersion(project, consumer, requested, ctx);
            if (version == null || floor != null && !floor.equals(version)) {
                return null;
            }
            floor = version;
        }
        return hasConsumer ? floor : managedVersion(project, configuration, requested, ctx);
    }

    private static @Nullable String managedVersion(GradleProject project, GradleDependencyConfiguration configuration, Dependency requested,
                                                   ExecutionContext ctx) throws MavenDownloadingException {
        List<GradleDependencyConfiguration> configurations = new ArrayList<>(configuration.allExtendsFrom());
        configurations.add(configuration);
        Set<GroupArtifactVersion> platforms = new LinkedHashSet<>();
        configurations.forEach(conf -> conf.getRequested().forEach(dependency -> {
            if (dependency.findAttribute(Category.class).filter(Category::isBom).isPresent()) {
                platforms.add(dependency.getGav());
            }
        }));

        Set<String> managed = versionsFromBoms(project, requested, platforms, ctx);
        SpringDependencyManagementPlugin spring = project.getSpringDependencyManagementPlugin();
        if (spring != null) {
            String recorded = spring.getManagedVersions().get(requested.getGroupId() + ":" + requested.getArtifactId());
            if (recorded != null) {
                // The extension can also report explicit management. Require independent evidence from its imports.
                Set<String> fromImports = versionsFromBoms(project, requested, spring.getImportedBoms(), ctx);
                if (fromImports.size() != 1 || !fromImports.contains(recorded)) {
                    return null;
                }
                if (managed.isEmpty()) {
                    // The model's inferred Gradle constraints can reflect how Spring resolved the old pin.
                    return recorded;
                }
                managed.add(recorded);
            }
        }
        if (managed.size() != 1) {
            return null;
        }

        String version = managed.iterator().next();
        boolean competingConstraint = configurations.stream().flatMap(conf -> conf.getConstraints().stream())
                .anyMatch(constraint -> Objects.equals(constraint.getGroupId(), requested.getGroupId()) &&
                        Objects.equals(constraint.getArtifactId(), requested.getArtifactId()) &&
                        !Objects.equals(constraint.approximateEffectiveVersion(), version));
        return competingConstraint ? null : version;
    }

    private static Set<String> versionsFromBoms(GradleProject project, Dependency dependency,
                                                Iterable<GroupArtifactVersion> boms, ExecutionContext ctx)
            throws MavenDownloadingException {
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        Set<String> managed = new LinkedHashSet<>();
        for (GroupArtifactVersion bom : boms) {
            ResolvedPom pom = downloader.download(bom, null, null, project.getMavenRepositories())
                    .resolve(emptyList(), downloader, ctx);
            ResolvedManagedDependency entry = pom.getManagedDependency(dependency.getGroupId(), dependency.getArtifactId(),
                    dependency.getType(), dependency.getClassifier());
            if (entry != null && Semver.isVersion(entry.getVersion())) {
                managed.add(entry.getVersion());
            }
        }
        return managed;
    }
}
