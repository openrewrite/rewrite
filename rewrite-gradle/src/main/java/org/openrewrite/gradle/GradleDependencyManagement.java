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

import org.openrewrite.ExecutionContext;
import org.openrewrite.Validated;
import org.openrewrite.gradle.attributes.Category;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.tree.*;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.semver.XRange;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static java.util.Collections.emptyList;
import static java.util.Objects.requireNonNull;

/** Management inspection belongs to the recipe so bundles can use existing published Gradle markers. */
final class GradleDependencyManagement {
    private GradleDependencyManagement() {
    }

    static ResolvedPom resolve(GradleDependencyConfiguration configuration, List<MavenRepository> repositories,
                               ExecutionContext ctx) throws MavenDownloadingException {
        MavenPomDownloader downloader = new MavenPomDownloader(ctx);
        List<ManagedDependency> managed = new ArrayList<>();
        for (Dependency dependency : configuration.getRequested()) {
            if (dependency.findAttribute(Category.class).filter(Category::isBom).isPresent()) {
                managed.add(new ManagedDependency.Imported(concrete(dependency, downloader, repositories).getGav()));
            }
        }
        Set<GradleDependencyConstraint> constraints = new LinkedHashSet<>(configuration.getConstraints());
        for (GradleDependencyConfiguration parent : configuration.allExtendsFrom()) {
            constraints.addAll(parent.getConstraints());
        }
        for (GradleDependencyConstraint constraint : constraints) {
            String version = constraint.getStrictVersion();
            if (version == null || version.isEmpty()) {
                version = constraint.getRequiredVersion();
            }
            if (version == null || version.isEmpty()) {
                version = constraint.getPreferredVersion();
            }
            if (version != null && !version.isEmpty()) {
                managed.add(new ManagedDependency.Defined(new GroupArtifactVersion(
                        constraint.getGroupId(), constraint.getArtifactId(), version), null, null, null, null));
            }
        }
        return Pom.builder()
                .gav(new ResolvedGroupArtifactVersion(null, "org.openrewrite", "gradle-dependency-management", "1", null))
                .repositories(repositories)
                .dependencyManagement(managed)
                .build()
                .resolve(emptyList(), downloader, ctx);
    }

    private static Dependency concrete(Dependency dependency, MavenPomDownloader downloader,
                                        List<MavenRepository> repositories) throws MavenDownloadingException {
        String declared = dependency.getVersion();
        if (declared == null || dependency.getGroupId() == null ||
                !(declared.regionMatches(true, 0, "latest.", 0, "latest.".length()) || XRange.build(declared, null).isValid())) {
            return dependency;
        }
        Validated<VersionComparator> selector = Semver.validate(declared, null);
        String version = null;
        if (selector.isValid()) {
            MavenMetadata metadata = downloader.downloadMetadata(dependency.getGav().asGroupArtifact(), null, repositories);
            version = requireNonNull(selector.getValue()).maxSatisfying(metadata.getVersioning().getVersions()).orElse(null);
        }
        if (version == null) {
            throw new MavenDownloadingException("Unable to resolve the dynamic version \"" + declared +
                    "\" of " + dependency.getGav().asGroupArtifact() + " to a published version.", null, dependency.getGav());
        }
        return dependency.withGav(dependency.getGav().withVersion(version));
    }
}
