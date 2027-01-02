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
import org.openrewrite.gradle.internal.DependencyDeclarations;
import org.openrewrite.gradle.internal.SharedDeclarations;
import org.openrewrite.gradle.trait.GradleDependency;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.kotlin.tree.K;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.DependencyNotation;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.groovy.tree.G;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.java.MethodMatcher;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.semver.DependencyMatcher;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Iterator;

@Value
@EqualsAndHashCode(callSuper = false)
public class ChangeDependencyConfiguration extends ScanningRecipe<SharedDeclarations> {
    @Option(displayName = "Group",
            description = "The first part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "com.fasterxml.jackson*")
    String groupId;

    @Option(displayName = "Artifact",
            description = "The second part of a dependency coordinate `com.google.guava:guava:VERSION`. This can be a glob expression.",
            example = "jackson-module*")
    String artifactId;

    @Option(displayName = "New configuration",
            description = "A dependency configuration container.",
            example = "api")
    String newConfiguration;

    @Option(displayName = "Dependency configuration",
            description = "The dependency configuration to search for dependencies in.",
            example = "api",
            required = false)
    @Nullable
    String configuration;

    String displayName = "Change a Gradle dependency configuration";

    @Override
    public String getInstanceNameSuffix() {
        return String.format("`%s:%s` to `%s`", groupId, artifactId, newConfiguration);
    }

    String description = "A common example is the need to change `compile` to `api`/`implementation` as " +
               "[part of the move](https://docs.gradle.org/current/userguide/upgrading_version_6.html) to Gradle 7.x and later. " +
               "A declaration with no coordinates to compare, such as `files('x')`, changes only when every dependency " +
               "(`*:*`) of a named configuration was asked for.";

    @Override
    public Validated<Object> validate() {
        return super.validate().and(DependencyMatcher.build(groupId + ":" + artifactId));
    }

    Duration estimatedEffortPerOccurrence = Duration.ofMinutes(5);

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
                    acc.record(sourceFile, (JavaSourceFile) changeDeclarations().visitNonNull(sourceFile, ctx));
                }
                return tree;
            }
        });
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(SharedDeclarations acc) {
        return Preconditions.check(new IsBuildGradle<>(), new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                if (!(tree instanceof G.CompilationUnit || tree instanceof K.CompilationUnit)) {
                    return tree;
                }
                JavaSourceFile before = (JavaSourceFile) tree;
                JavaSourceFile after = (JavaSourceFile) changeDeclarations().visitNonNull(before, ctx);
                Optional<GradleProject> project = after.getMarkers().findFirst(GradleProject.class);
                if (project.isPresent()) {
                    GradleProject updated = acc.update(project.get(), before, after, ctx);
                    if (updated != project.get()) {
                        after = after.withMarkers(after.getMarkers().setByType(updated));
                    }
                }
                if (after != before) {
                    JavaSourceSet.markDirty(ctx, after);
                }
                return after;
            }
        });
    }

    private JavaIsoVisitor<ExecutionContext> changeDeclarations() {
        return new JavaIsoVisitor<ExecutionContext>() {
            // Still need to be able to change the configuration for project dependencies which are not yet supported by the `GradleDependency.Matcher`
            final MethodMatcher dependencyDsl = new MethodMatcher("DependencyHandlerSpec *(..)");

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation method, ExecutionContext ctx) {
                J.MethodInvocation m = super.visitMethodInvocation(method, ctx);

                boolean kotlin = getCursor().firstEnclosing(K.CompilationUnit.class) != null;
                if (kotlin && !isDependencyDsl(m)) {
                    return m;
                }

                if (matchesDeclarationWithoutCoordinates(m)) {
                    return changeConfiguration(m, ctx);
                }

                GradleDependency.Matcher gradleDependencyMatcher = new GradleDependency.Matcher()
                        .configuration(configuration);

                Optional<GradleDependency> matchedDependency = gradleDependencyMatcher.get(getCursor());
                if (!matchedDependency.isPresent() && !matchesOtherDependency(m)) {
                    return m;
                }


                DependencyMatcher dependencyMatcher = new DependencyMatcher(groupId, artifactId, null);
                if (kotlin && matchedDependency.isPresent()) {
                    return dependencyMatcher.matches(matchedDependency.get().getGroupId(), matchedDependency.get().getArtifactId()) ?
                            changeConfiguration(m) : m;
                }
                List<Expression> args = m.getArguments();
                if (args.get(0) instanceof J.Literal) {
                    J.Literal arg = (J.Literal) args.get(0);
                    if (!(arg.getValue() instanceof String)) {
                        return m;
                    }

                    Dependency dependency = DependencyNotation.parse((String) arg.getValue());
                    if (dependency == null || !dependencyMatcher.matches(dependency.getGroupId(), dependency.getArtifactId())) {
                        return m;
                    }
                } else if (args.get(0) instanceof G.GString) {
                    G.GString gString = (G.GString) args.get(0);
                    List<J> strings = gString.getStrings();
                    if (strings.size() != 2 || !(strings.get(0) instanceof J.Literal) || !(strings.get(1) instanceof G.GString.Value)) {
                        return m;
                    }
                    J.Literal groupArtifact = (J.Literal) strings.get(0);
                    if (!(groupArtifact.getValue() instanceof String)) {
                        return m;
                    }

                    Dependency dependency = DependencyNotation.parse((String) groupArtifact.getValue());
                    if (dependency == null || !dependencyMatcher.matches(dependency.getGroupId(), dependency.getArtifactId())) {
                        return m;
                    }
                } else if (args.get(0) instanceof G.MapEntry) {
                    if (args.size() < 2) {
                        return m;
                    }

                    String groupId = null;
                    String artifactId = null;
                    for (Expression e : args) {
                        if (!(e instanceof G.MapEntry)) {
                            continue;
                        }
                        G.MapEntry arg = (G.MapEntry) e;
                        if (!(arg.getKey() instanceof J.Literal) || !(arg.getValue() instanceof J.Literal)) {
                            continue;
                        }
                        J.Literal key = (J.Literal) arg.getKey();
                        J.Literal value = (J.Literal) arg.getValue();
                        if (!(key.getValue() instanceof String) || !(value.getValue() instanceof String)) {
                            continue;
                        }
                        String keyValue = (String) key.getValue();
                        String valueValue = (String) value.getValue();
                        if ("group".equals(keyValue)) {
                            groupId = valueValue;
                        } else if ("name".equals(keyValue)) {
                            artifactId = valueValue;
                        }
                    }

                    if (artifactId == null || !dependencyMatcher.matches(groupId, artifactId)) {
                        return m;
                    }
                } else if (args.get(0) instanceof G.MapLiteral) {
                    if (args.size() < 2) {
                        return m;
                    }

                    G.MapLiteral map = (G.MapLiteral) args.get(0);
                    String groupId = null;
                    String artifactId = null;
                    for (G.MapEntry arg : map.getElements()) {
                        if (!(arg.getKey() instanceof J.Literal) || !(arg.getValue() instanceof J.Literal)) {
                            continue;
                        }
                        J.Literal key = (J.Literal) arg.getKey();
                        J.Literal value = (J.Literal) arg.getValue();
                        if (!(key.getValue() instanceof String) || !(value.getValue() instanceof String)) {
                            continue;
                        }
                        String keyValue = (String) key.getValue();
                        String valueValue = (String) value.getValue();
                        if ("group".equals(keyValue)) {
                            groupId = valueValue;
                        } else if ("name".equals(keyValue)) {
                            artifactId = valueValue;
                        }
                    }

                    if (artifactId == null || !dependencyMatcher.matches(groupId, artifactId)) {
                        return m;
                    }
                } else if (args.get(0) instanceof J.MethodInvocation) {
                    J.MethodInvocation inner = (J.MethodInvocation) args.get(0);
                    if (!("project".equals(inner.getSimpleName()) || "platform".equals(inner.getSimpleName()) || "enforcedPlatform".equals(inner.getSimpleName()))) {
                        return m;
                    }
                    List<Expression> innerArgs = inner.getArguments();
                    if (!(innerArgs.get(0) instanceof J.Literal)) {
                        return m;
                    }
                    J.Literal value = (J.Literal) innerArgs.get(0);
                    if (!(value.getValue() instanceof String)) {
                        return m;
                    }

                    Dependency dependency;
                    if ("project".equals(inner.getSimpleName())) {
                        dependency = Dependency.builder()
                                .gav(new GroupArtifactVersion("", ((String) value.getValue()).substring(1), null))
                                .build();
                    } else {
                        dependency = DependencyNotation.parse((String) value.getValue());
                    }

                    if (dependency == null || !dependencyMatcher.matches(dependency.getGroupId(), dependency.getArtifactId())) {
                        return m;
                    }
                } else {
                    return m;
                }

                return changeConfiguration(m);
            }

            private J.MethodInvocation changeConfiguration(J.MethodInvocation m) {
                String name = m.getSimpleName();
                String changed = newConfiguration;
                String declared = DependencyDeclarations.configuration(getCursor(), name);
                if (!declared.equals(name)) {
                    // A JVM test suite's own `dependencies` block leaves out the name of the suite
                    int suite = declared.length() - name.length();
                    String withinSuite = newConfiguration.length() <= suite ? "" :
                            Character.toLowerCase(newConfiguration.charAt(suite)) + newConfiguration.substring(suite + 1);
                    if (newConfiguration.equals(DependencyDeclarations.configuration(getCursor(), withinSuite))) {
                        changed = withinSuite;
                    } else if (!StringUtils.isBlank(configuration)) {
                        return m;
                    }
                }
                return changed.equals(name) ? m : m.withName(m.getName().withSimpleName(changed));
            }

            private boolean isDependencyDsl(J.MethodInvocation method) {
                if (method.getSelect() != null) {
                    return false;
                }
                boolean dependencies = false;
                Iterator<Object> path = getCursor().getParentOrThrow().getPath();
                while (path.hasNext()) {
                    Object value = path.next();
                    if (!(value instanceof J.MethodInvocation)) {
                        continue;
                    }
                    J.MethodInvocation enclosing = (J.MethodInvocation) value;
                    if (enclosing.getSelect() != null) {
                        return false;
                    }
                    if (!dependencies) {
                        if (!"dependencies".equals(enclosing.getSimpleName())) {
                            return false;
                        }
                        dependencies = true;
                    } else if (!("subprojects".equals(enclosing.getSimpleName()) ||
                                 "allprojects".equals(enclosing.getSimpleName()) ||
                                 "project".equals(enclosing.getSimpleName()) ||
                                 "buildscript".equals(enclosing.getSimpleName()))) {
                        return false;
                    }
                }
                return dependencies;
            }

            /**
             * {@code files('x')}, {@code gradleApi()}, a variable or a catalog entry has no coordinates to compare, so it
             * matches only a request for every dependency of a named configuration, which is how a removed configuration
             * is migrated.
             */
            private boolean matchesDeclarationWithoutCoordinates(J.MethodInvocation m) {
                if (!"*".equals(groupId) || !"*".equals(artifactId) || !m.getSimpleName().equals(configuration) ||
                    m.getArguments().isEmpty() || !isDependencyDsl(m)) {
                    return false;
                }
                Expression notation = m.getArguments().get(0);
                if (notation instanceof J.MethodInvocation) {
                    String name = ((J.MethodInvocation) notation).getSimpleName();
                    return !"project".equals(name) && !"platform".equals(name) && !"enforcedPlatform".equals(name);
                }
                return notation instanceof J.Identifier || notation instanceof J.FieldAccess;
            }

            private boolean matchesOtherDependency(J.MethodInvocation m) {
                if (!dependencyDsl.matches(m)) {
                    SourceFile source = getCursor().firstEnclosing(SourceFile.class);
                    GradleProject project = source == null ? null : source.getMarkers().findFirst(GradleProject.class).orElse(null);
                    if (!(source instanceof K.CompilationUnit) || project == null ||
                        project.getConfiguration(m.getSimpleName()) == null) {
                        return false;
                    }
                }

                if (m.getArguments().isEmpty() || !(m.getArguments().get(0) instanceof J.MethodInvocation)) {
                    return false;
                }

                J.MethodInvocation inner = (J.MethodInvocation) m.getArguments().get(0);
                if (!("project".equals(inner.getSimpleName()) || "platform".equals(inner.getSimpleName()) || "enforcedPlatform".equals(inner.getSimpleName()))) {
                    return false;
                }

                return StringUtils.isBlank(configuration) || configuration.equals(DependencyDeclarations.configuration(getCursor(), m.getSimpleName()));
            }
        };
    }
}
