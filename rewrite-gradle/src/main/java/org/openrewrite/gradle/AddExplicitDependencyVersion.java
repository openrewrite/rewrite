/*
 * Copyright 2025 the original author or authors.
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
import lombok.experimental.NonFinal;
import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.Tree;
import org.openrewrite.gradle.internal.AffixedVersion;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.maven.tree.GroupArtifact;
import org.openrewrite.semver.DependencyMatcher;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.openrewrite.marker.Markup.info;

/**
 * A visitor that adds an explicit version to dependencies that don't have one declared.
 * This is useful when a dependency version was previously managed (e.g., by a BOM or platform)
 * and the management is being removed, requiring the version to be explicitly specified.
 * <p>
 * The recipe looks up the resolved version from the GradleProject marker.
 * To change the version after adding it, use {@link UpgradeDependencyVersion}.
 */
@Value
@EqualsAndHashCode(callSuper = false)
public class AddExplicitDependencyVersion extends JavaIsoVisitor<ExecutionContext> {

    DependencyMatcher dependencyMatcher;

    /**
     * The version to add, or null for the one the Gradle project resolved.
     */
    @Nullable
    String version;

    public AddExplicitDependencyVersion(String groupId, String artifactId) {
        this(groupId, artifactId, null);
    }

    public AddExplicitDependencyVersion(String groupId, String artifactId, @Nullable String version) {
        this.dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
        this.version = version;
        this.gp = null;
    }

    @Nullable
    @NonFinal
    GradleProject gp;

    /**
     * The versions this visit added, by the configuration that declares each dependency.
     */
    @EqualsAndHashCode.Exclude
    Map<String, Map<GroupArtifact, String>> added = new HashMap<>();

    @Override
    public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
        J visited = super.visit(tree, ctx);
        if (tree instanceof SourceFile && visited != null && visited != tree && gp != null && !added.isEmpty()) {
            // The model requests the versions the script now declares
            GradleProject updated = gp;
            for (Map.Entry<String, Map<GroupArtifact, String>> declared : added.entrySet()) {
                if (updated.getConfiguration(declared.getKey()) == null) {
                    continue;
                }
                Map<GroupArtifact, String> versions = declared.getValue();
                updated = updated.mapConfiguration(declared.getKey(), c -> c.mapDependencies(d -> {
                    String version = versions.get(new GroupArtifact(d.getGroupId() == null ? "" : d.getGroupId(), d.getArtifactId()));
                    return version != null && StringUtils.isBlank(d.getVersion()) ? d.withGav(d.getGav().withVersion(version)) : d;
                }, gp.getMavenRepositories(), ctx), ctx);
            }
            visited = visited.withMarkers(visited.getMarkers().setByType(updated));
        }
        return visited;
    }

    @Override
    public @Nullable J preVisit(J tree, ExecutionContext ctx) {
        if (tree instanceof SourceFile) {
            added.clear();
            Optional<GradleProject> gradleProject = tree.getMarkers().findFirst(GradleProject.class);
            if (gradleProject.isPresent()) {
                gp = gradleProject.get();
            } else {
                stopAfterPreVisit();
            }
        }
        return super.preVisit(tree, ctx);
    }

    @Override
    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
        // Can't do anything without GradleProject
        if (gp == null) {
            return method;
        }
        J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

        // Use the GradleDependency trait to match dependencies
        return new GradleDependency.Matcher()
                .matcher(dependencyMatcher)
                .get(getCursor())
                .map(gradleDep -> {
                    // Skip if version is already declared
                    String declaredVersion = gradleDep.getResolvedDependency().getVersion();
                    if (!StringUtils.isBlank(declaredVersion) && gradleDep.getDeclaredVersion() != null ||
                        AffixedVersion.of(m, getCursor()) != null || AffixedVersion.wholeVariable(m, getCursor()) != null) {
                        return m;
                    }

                    // Look up the resolved version from the GradleProject marker
                    String versionToAdd = version == null ? gradleDep.getVersion() : version;

                    if (StringUtils.isBlank(versionToAdd)) {
                        return info(m, "The Gradle project marker did not contain a resolved version for this dependency. No version was added.");
                    }

                    added.computeIfAbsent(gradleDep.getConfigurationName(), k -> new HashMap<>())
                            .put(new GroupArtifact(gradleDep.getGroupId(), gradleDep.getArtifactId()), versionToAdd);
                    // Use the trait's withDeclaredVersion to add the version
                    return gradleDep.withDeclaredVersion(versionToAdd).getTree();
                })
                .orElse(m);
    }
}
