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
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.table.DependencyManagementDiagnostics;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.DependencyMatcher;
import org.openrewrite.semver.Semver;

import java.util.List;

import static java.util.stream.Collectors.toList;
import static org.openrewrite.maven.table.DependencyManagementDiagnostics.Reason.*;

final class GradleBomDiagnostics {
    private final DependencyManagementDiagnostics table;
    private final DependencyMatcher matcher;

    GradleBomDiagnostics(DependencyManagementDiagnostics table, DependencyMatcher matcher) {
        this.table = table;
        this.matcher = matcher;
    }

    void reportConfigurations(SourceFile source, GradleProject before, GradleProject after, ExecutionContext ctx) {
        for (GradleDependencyConfiguration configuration : after.getConfigurations()) {
            if (!configuration.isCanBeDeclared()) {
                continue;
            }
            List<Dependency> dependencies = configuration.getRequested();
            List<Dependency> declared = dependencies.stream()
                    .filter(d -> configuration.getExtendsFrom().stream().noneMatch(parent -> parent.getRequested().contains(d)))
                    .collect(toList());
            if (declared.isEmpty() || dependencies.stream().noneMatch(GradleBomDiagnostics::isPlatform) ||
                dependencies.stream().noneMatch(d -> matches(d.getGav()))) {
                continue;
            }
            GradleDependencyConfiguration previous = before.getConfiguration(configuration.getName());
            reportConfiguration(source, configuration, declared, previous, after.getMavenRepositories(), ctx);
        }
    }

    private void reportConfiguration(SourceFile source, GradleDependencyConfiguration configuration,
                                     List<Dependency> declared, @Nullable GradleDependencyConfiguration previous, List<MavenRepository> repositories,
                                     ExecutionContext ctx) {
        String path = source.getSourcePath().toString();
        String name = configuration.getName();
        ResolvedPom managed = resolve(path, configuration, repositories, ctx);
        if (managed == null) {
            return;
        }
        ResolvedPom wasManaged = previous == null || previous.getRequested().equals(configuration.getRequested()) ?
                null : resolve(path, previous, repositories, ctx);
        for (Dependency dependency : declared) {
            if (isPlatform(dependency)) {
                continue;
            }
            GroupArtifactVersion gav = dependency.getGav();
            ResolvedManagedDependency effective = getManagedDependency(managed, dependency);
            if (gav.getVersion() == null && effective == null && wasManaged != null) {
                ResolvedManagedDependency old = getManagedDependency(wasManaged, dependency);
                if (old != null && old.getBomGav() != null && (matches(gav) || matches(old.getBomGav().asGroupArtifactVersion()))) {
                    table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, name,
                            VERSIONLESS_DEPENDENCY_NO_LONGER_MANAGED, gav.withVersion(null).toString(), null,
                            old.getBomGav().toString(), old.getVersion(),
                            "The upgraded platform no longer supplies a version. Check the selected version or import a platform that manages it."));
                }
            } else if (effective != null && effective.getBomGav() != null &&
                       (matches(gav) || matches(effective.getBomGav().asGroupArtifactVersion())) &&
                       Semver.isVersion(gav.getVersion()) && Semver.isVersion(effective.getVersion()) &&
                       new Version(gav.getVersion()).compareTo(new Version(effective.getVersion())) < 0) {
                table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, name, PIN_BELOW_BOM,
                        gav.withVersion(null).toString(), gav.getVersion(), effective.getBomGav().toString(), effective.getVersion(),
                        "Review the direct version and remove the pin if this dependency should follow the platform."));
            }
        }
    }

    private @Nullable ResolvedPom resolve(String path, GradleDependencyConfiguration configuration,
                                           List<MavenRepository> repositories, ExecutionContext ctx) {
        try {
            return GradleDependencyManagement.resolve(configuration, repositories, ctx);
        } catch (MavenDownloadingException e) {
            table.insertRow(ctx, new DependencyManagementDiagnostics.Row(path, configuration.getName(), BOM_UNRESOLVABLE,
                    null, null, e.getRoot().toString(), null,
                    "Could not resolve BOM POM dependency " + e.getFailedOn() +
                    ". Verify the platform version and configured repositories."));
            return null;
        }
    }

    void reportLibraryDeclaration(SourceFile source, GradleDependency dependency, List<MavenRepository> repositories,
                                  ExecutionContext ctx) {
        GroupArtifactVersion gav = dependency.getGav();
        if (!Semver.isVersion(gav.getVersion())) {
            return;
        }
        try {
            Pom pom = new MavenPomDownloader(ctx).download(gav, null, null, repositories);
            if ("pom".equals(pom.getPackaging()) && !pom.getDependencyManagement().isEmpty()) {
                table.insertRow(ctx, new DependencyManagementDiagnostics.Row(source.getSourcePath().toString(),
                        dependency.getConfigurationName(), BOM_DECLARED_AS_LIBRARY, null, null, gav.toString(), null,
                        "This dependency is a BOM. Use platform(...) or enforcedPlatform(...) to import its version constraints."));
            }
        } catch (MavenDownloadingException ignored) {
            // A failed lookup cannot establish that this library declaration refers to a BOM.
        }
    }

    private static boolean isPlatform(Dependency dependency) {
        return dependency.findAttribute(Category.class).filter(Category::isBom).isPresent();
    }

    private boolean matches(GroupArtifactVersion gav) {
        return matcher.matches(gav.getGroupId(), gav.getArtifactId());
    }

    private static @Nullable ResolvedManagedDependency getManagedDependency(ResolvedPom pom, Dependency dependency) {
        return pom.getManagedDependency(dependency.getGroupId(), dependency.getArtifactId(),
                dependency.getType(), dependency.getClassifier());
    }
}
