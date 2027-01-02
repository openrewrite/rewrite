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
package org.openrewrite.gradle.marker;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.internal.DependencyPlan;
import org.openrewrite.gradle.internal.GradleResolution;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import static java.util.Collections.singletonMap;

/**
 * Resolves every configuration of an edited project, or of its build script, at once with Gradle's resolver, the first
 * time one of them is read. The configurations a marker update marks for re-resolution share one.
 */
final class ProjectResolution {
    private final String description;
    private final Function<GradleResolution, Map<String, GradleDependencyConfiguration>> resolve;
    private @Nullable Map<String, GradleDependencyConfiguration> resolved;

    /**
     * Why resolution failed, so that each configuration read after the first fails the same way without resolving again.
     */
    private @Nullable Throwable failure;

    private ProjectResolution(String description, Function<GradleResolution, Map<String, GradleDependencyConfiguration>> resolve) {
        this.description = description;
        this.resolve = resolve;
    }

    static ProjectResolution of(GradleProject project, ExecutionContext ctx) {
        // A marker built without a path, as in tests, is the root project
        String path = project.getPath().isEmpty() ? ":" : project.getPath();
        DependencyPlan plan = DependencyPlan.current(ctx);
        DependencyPlan.RestOfBuild restOfBuild = plan == null ? null : plan.restOfBuild(project, ctx);
        return new ProjectResolution("project " + path, resolution -> {
            GradleProject requested = project.withPath(path).withNameToConfiguration(requestedSide(project.getNameToConfiguration()));
            return restOfBuild == null ? resolution.resolve(requested, singletonMap(requested.getPath(), requested), ctx) :
                    restOfBuild.resolve(requested, resolution, ctx);
        });
    }

    static ProjectResolution ofBuildscript(GradleBuildscript buildscript, ExecutionContext ctx) {
        DependencyPlan plan = DependencyPlan.current(ctx);
        DependencyPlan.RestOfBuild restOfBuild = plan == null ? null : plan.restOfBuildscript(ctx);
        return new ProjectResolution("a build script", resolution -> {
            GradleBuildscript requested = buildscript.withNameToConfiguration(requestedSide(buildscript.getNameToConfiguration()));
            return restOfBuild == null ? resolution.resolveBuildscript(requested, ctx) : restOfBuild.resolve(requested, resolution, ctx);
        });
    }

    synchronized GradleDependencyConfiguration configuration(String name) {
        if (resolved == null) {
            GradleResolution resolution = GradleResolution.bundled();
            if (resolution == null) {
                throw new IllegalStateException("rewrite-gradle was built without the bundled Gradle resolver, which resolves " +
                                                "edited Gradle projects again");
            }
            if (failure == null) {
                try {
                    resolved = resolve.apply(resolution);
                } catch (RuntimeException | LinkageError e) {
                    failure = e;
                }
            }
            if (failure != null) {
                throw new IllegalStateException("Gradle could not resolve the dependencies of " + description, failure);
            }
        }
        GradleDependencyConfiguration configuration = resolved.get(name);
        if (configuration == null) {
            throw new IllegalStateException("Gradle did not resolve configuration " + name + " of " + description);
        }
        return configuration;
    }

    /**
     * Copies of the configurations that are not marked for re-resolution, so that reading what they declare does not
     * start a resolution.
     */
    private static Map<String, GradleDependencyConfiguration> requestedSide(Map<String, GradleDependencyConfiguration> configurations) {
        Map<String, GradleDependencyConfiguration> copies = new LinkedHashMap<>();
        for (GradleDependencyConfiguration c : configurations.values()) {
            copies.put(c.getName(), c.withRequested(new ArrayList<>(c.getRequested())));
        }
        // The copies still extend the originals; point them at each other
        Map<String, GradleDependencyConfiguration> untouched = new LinkedHashMap<>();
        return GradleDependencyConfiguration.updateExtendsFrom(copies, untouched);
    }
}
