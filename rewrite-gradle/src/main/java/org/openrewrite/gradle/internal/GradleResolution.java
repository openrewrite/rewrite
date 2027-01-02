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
package org.openrewrite.gradle.internal;

import org.jspecify.annotations.Nullable;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.LibraryClasspath;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;

import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Resolves a project's dependency configurations with Gradle's own resolver, which rewrite-gradle bundles. No build
 * script or plugin runs: the projects are rebuilt from what their markers declare.
 */
public interface GradleResolution {

    String IMPLEMENTATION = "org.openrewrite.gradle.internal.gradle99.DefaultGradleResolution";

    /**
     * The bundled resolver, or null when rewrite-gradle was built without it, as in an IDE that compiles its sources.
     */
    static @Nullable GradleResolution bundled() {
        return Holder.INSTANCE;
    }

    /**
     * @param project the project whose resolvable configurations to resolve.
     * @param build   the markers of every project of the build by Gradle path, which project dependencies resolve against.
     * @return the resolved configurations by name.
     */
    Map<String, GradleDependencyConfiguration> resolve(GradleProject project, Map<String, GradleProject> build, ExecutionContext ctx);

    /**
     * Resolves a project with its lockfile, updated for some modules as Gradle's {@code --update-locks} does.
     *
     * @param ignored The modules that the build doesn't lock, as {@code group:artifact}.
     */
    Map<String, GradleDependencyConfiguration> resolve(GradleProject project, Map<String, GradleProject> build, String lockfile,
                                                       Collection<String> update, Collection<String> ignored, ExecutionContext ctx);

    /**
     * Updates a project's lockfile as Gradle's {@code --update-locks} does.
     *
     * @param build   The project and every project it depends on, by path.
     * @param added   Configurations to lock that the lockfile doesn't have yet.
     * @param update  The modules to update, as {@code group:artifact}.
     * @param ignored The modules that the build doesn't lock, as {@code group:artifact}.
     * @throws IllegalStateException If a locked configuration doesn't resolve.
     */
    String updateLocks(GradleProject project, Map<String, GradleProject> build, String lockfile, Collection<String> added, Collection<String> update,
                       Collection<String> ignored, ExecutionContext ctx);

    /**
     * Resolves the configurations of a build script's classpath, which resolve against the script's repositories.
     *
     * @return the resolved configurations by name.
     */
    Map<String, GradleDependencyConfiguration> resolveBuildscript(GradleBuildscript buildscript, ExecutionContext ctx);

    /**
     * Resolves the classpath of a build or settings script with its lockfile, updated for some modules as Gradle's
     * {@code --update-locks} does.
     *
     * @param ignored The modules that the script doesn't lock, as {@code group:artifact}.
     */
    Map<String, GradleDependencyConfiguration> resolveBuildscript(GradleBuildscript buildscript, String lockfile, Collection<String> update,
                                                                  Collection<String> ignored, ExecutionContext ctx);

    /**
     * Updates the lockfile of a build or settings script's classpath as Gradle's {@code --update-locks} does.
     *
     * @throws IllegalStateException If a locked configuration doesn't resolve.
     * @see #updateLocks
     */
    String updateBuildscriptLocks(GradleBuildscript buildscript, String lockfile, Collection<String> added, Collection<String> update,
                                  Collection<String> ignored, ExecutionContext ctx);

    /**
     * Resolves what a project that depends on a library gets on its runtime classpath, and downloads it.
     *
     * @see LibraryClasspath#resolve(GroupArtifactVersion, List, Path, ExecutionContext)
     */
    LibraryClasspath resolveLibrary(GroupArtifactVersion library, List<MavenRepository> repositories, Path gradleUserHome, ExecutionContext ctx);

    final class Holder {
        private static final @Nullable GradleResolution INSTANCE = load();

        private Holder() {
        }

        private static @Nullable GradleResolution load() {
            try {
                return (GradleResolution) Class.forName(IMPLEMENTATION).getDeclaredConstructor().newInstance();
            } catch (ClassNotFoundException e) {
                return null;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Could not start the bundled Gradle resolver", e);
            }
        }
    }
}
