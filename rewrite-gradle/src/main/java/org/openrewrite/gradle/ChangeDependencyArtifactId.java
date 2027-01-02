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
package org.openrewrite.gradle;

import lombok.EqualsAndHashCode;
import lombok.Value;
import org.jspecify.annotations.Nullable;
import org.openrewrite.*;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.internal.SharedDeclarations;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.semver.DependencyMatcher;

import java.util.Optional;

import static java.util.Objects.requireNonNull;

@EqualsAndHashCode(callSuper = false)
@Value
public class ChangeDependencyArtifactId extends ScanningRecipe<SharedDeclarations> {
    @Option(displayName = "Group",
            description = "The first part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "com.fasterxml.jackson*")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The second part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "jackson-module*")
    String artifactId;

    @Option(displayName = "New artifactId",
            description = "The new artifactId to use.",
            example = "jackson-custom")
    String newArtifactId;

    @Option(displayName = "Dependency configuration",
            description = "The dependency configuration to search for dependencies in.",
            example = "api",
            required = false)
    @Nullable
    String configuration;

    String displayName = "Change Gradle dependency artifact";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s`", groupId, artifactId);
    }

    String description = "Change the artifact of a specified Gradle dependency.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(DependencyMatcher.build(groupId + ":" + artifactId));
    }

    @Override
    public SharedDeclarations getInitialValue(ExecutionContext ctx) {
        return new SharedDeclarations();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(SharedDeclarations acc) {
        return Lockfiles.scanner(Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile && tree.getMarkers().findFirst(GradleProject.class).isPresent()) {
                    DependencyPlan plan = DependencyPlan.current(ctx);
                    if (plan != null) {
                        plan.renames((SourceFile) tree, DependencyPlan.DEPENDENCY, groupId, artifactId);
                    }
                    acc.record((JavaSourceFile) tree, (JavaSourceFile) renameDeclarations().visitNonNull(tree, ctx));
                }
                return tree;
            }
        }), () -> getVisitor(acc));
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(SharedDeclarations acc) {
        return Lockfiles.editor(Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            final DependencyMatcher depMatcher = requireNonNull(DependencyMatcher.build(groupId + ":" + artifactId).getValue());

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                Optional<GradleProject> project = tree instanceof JavaSourceFile ?
                        tree.getMarkers().findFirst(GradleProject.class) : Optional.empty();
                if (!project.isPresent()) {
                    return tree;
                }
                JavaSourceFile before = (JavaSourceFile) tree;
                JavaSourceFile after = (JavaSourceFile) renameDeclarations().visitNonNull(before, ctx);
                GradleProject updated = updateGradleModel(project.get(), before, after, ctx);
                return updated == project.get() ? after : after.withMarkers(after.getMarkers().setByType(updated));
            }

            private boolean isChangedElsewhere(JavaSourceFile buildFile) {
                return acc.declaredElsewhere(buildFile.getSourcePath()).keySet().stream()
                        .anyMatch(ga -> depMatcher.matches(ga.getGroupId(), ga.getArtifactId()));
            }

            private GradleProject updateGradleModel(GradleProject gp, JavaSourceFile before, JavaSourceFile after, ExecutionContext ctx) {
                GradleProject project = gp;
                if (after != before && (StringUtils.isBlank(configuration) || "classpath".equals(configuration))) {
                    project = project.mapBuildscriptConfigurations(
                            conf -> conf.mapDependencies(this::rename, gp.getBuildscript().getMavenRepositories(), ctx), ctx);
                }
                if (!StringUtils.isBlank(configuration)) {
                    return acc.rename(project, before, after, this::rename, ctx);
                }
                return after == before && !isChangedElsewhere(before) ? project : project.mapConfigurations(
                        conf -> conf.mapDependencies(this::rename, gp.getMavenRepositories(), ctx), ctx);
            }

            private Dependency rename(Dependency requested) {
                return depMatcher.matches(requested.getGroupId(), requested.getArtifactId()) ?
                        requested.withGav(requested.getGav().withArtifactId(newArtifactId)) : requested;
            }
        }));
    }

    private JavaIsoVisitor<ExecutionContext> renameDeclarations() {
        return new JavaIsoVisitor<ExecutionContext>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

                return GradleMultiDependency.matcher()
                        .configuration(configuration)
                        .groupId(groupId)
                        .artifactId(artifactId)
                        .get(getCursor())
                        .map(gmd -> gmd.map(gd -> gd.withDeclaredArtifactId(newArtifactId).getTree()))
                        .orElse(m);
            }
        };
    }
}
