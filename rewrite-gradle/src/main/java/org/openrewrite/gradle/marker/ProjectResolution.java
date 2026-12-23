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
import org.openrewrite.gradle.internal.GradleResolution;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.util.Collections.singletonMap;

/**
 * Resolves every configuration of an edited project at once with Gradle's resolver, the first time one of them is read.
 * The configurations of the project that {@link GradleProject#mapConfigurations} marked for re-resolution share one.
 */
final class ProjectResolution {
    private final GradleProject project;
    private final ExecutionContext ctx;
    private @Nullable Map<String, GradleDependencyConfiguration> resolved;
    private @Nullable RuntimeException failure;

    ProjectResolution(GradleProject project, ExecutionContext ctx) {
        this.project = project;
        this.ctx = ctx;
    }

    /**
     * @return the configuration as Gradle resolves it, or null when the bundled resolver is missing or failed, in which
     * case the caller resolves it the old way.
     */
    synchronized @Nullable GradleDependencyConfiguration configuration(String name) {
        GradleResolution resolution = GradleResolution.bundled();
        if (resolution == null || failure != null) {
            return null;
        }
        if (resolved == null) {
            try {
                GradleProject requested = requestedSide(project);
                resolved = resolution.resolve(requested, singletonMap(requested.getPath(), requested), ctx);
            } catch (RuntimeException | LinkageError e) {
                failure = e instanceof RuntimeException ? (RuntimeException) e : new IllegalStateException(e);
                ctx.getOnError().accept(new IllegalStateException("Gradle could not resolve the dependencies of project " +
                                                                  project.getPath() + ", so they were resolved as Maven would", e));
                return null;
            }
        }
        return resolved.get(name);
    }

    /**
     * A copy of the project whose configurations are not marked for re-resolution, so that reading what they declare
     * does not start a resolution.
     */
    private static GradleProject requestedSide(GradleProject project) {
        Map<String, GradleDependencyConfiguration> configurations = new LinkedHashMap<>();
        for (GradleDependencyConfiguration c : project.getNameToConfiguration().values()) {
            configurations.put(c.getName(), c.withRequested(new ArrayList<>(c.getRequested())));
        }
        return project.withNameToConfiguration(configurations);
    }
}
