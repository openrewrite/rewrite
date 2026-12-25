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
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.gradle.trait.GradleMultiDependency;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.semver.DependencyMatcher;

import java.util.Optional;

import static java.util.Objects.requireNonNull;

@Value
@EqualsAndHashCode(callSuper = false)
public class RemoveDependency extends ScanningRecipe<SharedDeclarations> {

    @Option(displayName = "Group",
            description = "The first part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "com.fasterxml.jackson*")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The second part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "jackson-module*")
    String artifactId;

    @Option(displayName = "The dependency configuration",
            description = "The dependency configuration to remove from.",
            example = "api",
            required = false)
    @Nullable
    String configuration;

    String displayName = "Remove a Gradle dependency";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s`", groupId, artifactId);
    }

    String description = "Removes a single dependency from the dependencies section of the `build.gradle`.";

    @Override
    public SharedDeclarations getInitialValue(ExecutionContext ctx) {
        return new SharedDeclarations();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(SharedDeclarations acc) {
        return Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (tree instanceof G.CompilationUnit || tree instanceof K.CompilationUnit) {
                    JavaSourceFile sourceFile = (JavaSourceFile) tree;
                    acc.record(sourceFile, sourceFile.getMarkers().findFirst(GradleProject.class).isPresent() ?
                            (JavaSourceFile) removeDeclarations().visitNonNull(sourceFile, ctx) : sourceFile);
                }
                return tree;
            }
        });
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(SharedDeclarations acc) {
        TreeVisitor<?, ExecutionContext> gradleVisitor = Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            final DependencyMatcher depMatcher = requireNonNull(DependencyMatcher.build(groupId + ":" + artifactId).getValue());

            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return sourceFile instanceof G.CompilationUnit || sourceFile instanceof K.CompilationUnit;
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof JavaSourceFile)) {
                    return tree;
                }
                JavaSourceFile before = (JavaSourceFile) tree;
                Optional<GradleProject> project = before.getMarkers().findFirst(GradleProject.class);
                if (!project.isPresent()) {
                    return before;
                }
                JavaSourceFile after = (JavaSourceFile) removeDeclarations().visitNonNull(before, ctx);
                GradleProject updated = after == before ? project.get() : removeRequested(project.get(), ctx);
                updated = acc.update(updated, before, after, ctx);
                if (updated != project.get()) {
                    after = after.withMarkers(after.getMarkers().setByType(updated));
                }
                if (after != before) {
                    JavaSourceSet.markDirty(ctx, after);
                }
                return after;
            }

            private GradleProject removeRequested(GradleProject gp, ExecutionContext ctx) {
                GradleProject project = gp;
                if (StringUtils.isBlank(configuration) || "classpath".equals(configuration)) {
                    project = project.mapBuildscriptConfigurations(
                            conf -> conf.mapDependencies(
                                    requested -> depMatcher.matches(requested.getGroupId(), requested.getArtifactId()) ? null : requested,
                                    gp.getBuildscript().getMavenRepositories(), ctx),
                            ctx);
                }
                if (!StringUtils.isBlank(configuration)) {
                    // Another configuration may still declare it, for those that extend both
                    return project;
                }
                return project.mapConfigurations(
                        conf -> conf.mapDependencies(
                                requested -> depMatcher.matches(requested.getGroupId(), requested.getArtifactId()) ? null : requested,
                                gp.getMavenRepositories(), ctx),
                        ctx);
            }
        });

        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public boolean isAcceptable(SourceFile sourceFile, ExecutionContext ctx) {
                return gradleVisitor.isAcceptable(sourceFile, ctx) || sourceFile instanceof JavaSourceFile;
            }

            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof SourceFile)) {
                    return tree;
                }
                SourceFile sf = (SourceFile) tree;
                if (gradleVisitor.isAcceptable(sf, ctx)) {
                    return gradleVisitor.visit(tree, ctx);
                }
                if (sf instanceof JavaSourceFile) {
                    return JavaSourceSet.updateOnSourceFile(sf,
                            sourceSet -> sourceSet.removeTypesMatching(groupId, artifactId));
                }
                return tree;
            }
        };
    }

    private JavaIsoVisitor<ExecutionContext> removeDeclarations() {
        return new JavaIsoVisitor<ExecutionContext>() {
            final GradleDependency.Matcher gradleDependencyMatcher = new GradleDependency.Matcher()
                    .configuration(configuration)
                    .groupId(groupId)
                    .artifactId(artifactId);
            final GradleMultiDependency.Matcher gradleMultiDependencyMatcher = GradleMultiDependency.matcher()
                    .configuration(configuration)
                    .groupId(groupId)
                    .artifactId(artifactId);

            @Override
            public J.@Nullable Return visitReturn(J.Return return_, ExecutionContext ctx) {
                boolean dependencyInvocation = return_.getExpression() instanceof J.MethodInvocation && gradleDependencyMatcher.get(return_.getExpression(), getCursor()).isPresent();
                J.Return r = super.visitReturn(return_, ctx);
                if (dependencyInvocation && r.getExpression() == null) {
                    //noinspection DataFlowIssue
                    return null;
                }
                return r;
            }

            @Override
            public J.@Nullable MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);
                Optional<GradleMultiDependency> multiDependency = gradleMultiDependencyMatcher.get(getCursor());
                return multiDependency.isPresent() ? multiDependency.get().map(dependency -> null) : m;
            }
        };
    }
}
