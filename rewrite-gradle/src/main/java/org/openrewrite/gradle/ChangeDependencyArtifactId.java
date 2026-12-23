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
import org.openrewrite.gradle.internal.SharedDeclarations;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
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
        return Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile && tree.getMarkers().findFirst(GradleProject.class).isPresent()) {
                    acc.record((JavaSourceFile) tree, (JavaSourceFile) tree);
                }
                return tree;
            }
        });
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(SharedDeclarations acc) {
        return Preconditions.check(new IsBuildGradle<>(), new JavaIsoVisitor<ExecutionContext>() {
            final DependencyMatcher depMatcher = requireNonNull(DependencyMatcher.build(groupId + ":" + artifactId).getValue());

            @SuppressWarnings("NotNullFieldNotInitialized")
            GradleProject gradleProject;

            @Override
            public @Nullable J visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof JavaSourceFile) {
                    JavaSourceFile sf = (JavaSourceFile) tree;
                    Optional<GradleProject> maybeGp = sf.getMarkers().findFirst(GradleProject.class);
                    if (maybeGp.isPresent()) {
                        gradleProject = maybeGp.get();
                        J result = super.visit(tree, ctx);
                        if (result instanceof JavaSourceFile && (result != tree || isChangedElsewhere(sf))) {
                            JavaSourceFile updated = (JavaSourceFile) result;
                            GradleProject changed = updateGradleModel(gradleProject, ctx);
                            return changed == gradleProject ? updated :
                                    updated.withMarkers(updated.getMarkers().setByType(changed));
                        }
                    }
                    return sf;
                }
                return super.visit(tree, ctx);
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

                return GradleMultiDependency.matcher()
                        .groupId(groupId)
                        .artifactId(artifactId)
                        .get(getCursor())
                        .map(gmd -> gmd.map(gd -> gd.withDeclaredArtifactId(newArtifactId).getTree()))
                        .orElse(m);
            }

            private boolean isChangedElsewhere(JavaSourceFile buildFile) {
                return acc.declaredElsewhere(buildFile.getSourcePath()).keySet().stream()
                        .anyMatch(ga -> depMatcher.matches(ga.getGroupId(), ga.getArtifactId()));
            }

            private GradleProject updateGradleModel(GradleProject gp, ExecutionContext ctx) {
                if (!StringUtils.isBlank(configuration)) {
                    if (gp.getConfiguration(configuration) == null) {
                        return gp;
                    }
                    return gp.mapConfiguration(configuration,
                            conf -> conf.mapDependencies(requested -> {
                                if (depMatcher.matches(requested.getGroupId(), requested.getArtifactId())) {
                                    return requested.withGav(requested.getGav().withArtifactId(newArtifactId));
                                }
                                return requested;
                            }, gp.getMavenRepositories(), ctx),
                            ctx);
                }
                return gp.mapConfigurations(
                        conf -> conf.mapDependencies(requested -> {
                            if (depMatcher.matches(requested.getGroupId(), requested.getArtifactId())) {
                                return requested.withGav(requested.getGav().withArtifactId(newArtifactId));
                            }
                            return requested;
                        }, gp.getMavenRepositories(), ctx),
                        ctx);
            }
        });
    }
}
