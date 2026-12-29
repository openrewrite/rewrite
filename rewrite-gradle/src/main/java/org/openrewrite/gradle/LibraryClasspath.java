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

import lombok.Value;
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.internal.GradleResolution;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;

import java.nio.file.Path;
import java.util.List;

/**
 * What a JVM project that depends on a published library gets on its runtime classpath: the library and everything it
 * brings in, at the versions and with the files Gradle picks from the metadata each was published with.
 * <p>
 * Gradle's own resolver, which rewrite-gradle bundles, works it out. No Gradle installation, daemon or build script
 * takes part.
 */
@Value
public class LibraryClasspath {

    /**
     * The files that were found, in classpath order. A module can have several, as when another asks for its classifiers,
     * and one published without a file, such as a BOM, has none.
     */
    List<Artifact> artifacts;

    /**
     * Why each module or file that is missing from {@link #getArtifacts()} could not be had. One that can't be had doesn't
     * keep the others from resolving.
     */
    List<String> failures;

    /**
     * A file, and the module it belongs to. Its name doesn't always follow from the module's coordinates, since Gradle
     * module metadata names files freely. Guava's {@code -android} version names its {@code -jre} jar for a standard JVM.
     */
    @Value
    public static class Artifact {
        GroupArtifactVersion module;
        Path file;
    }

    /**
     * @param library        the library to depend on. Its version may be any that a Gradle build can declare.
     * @param repositories   where to look for modules, in order.
     * @param gradleUserHome the directory Gradle keeps downloads in, which later calls reuse. The files of the result are
     *                       inside it.
     * @param ctx            supplies the {@link org.openrewrite.ipc.http.HttpSender} that requests go through.
     */
    public static LibraryClasspath resolve(GroupArtifactVersion library, List<MavenRepository> repositories,
                                           Path gradleUserHome, ExecutionContext ctx) {
        GradleResolution resolution = GradleResolution.bundled();
        if (resolution == null) {
            throw new IllegalStateException("This build of rewrite-gradle lacks the bundled Gradle resolver");
        }
        return resolution.resolveLibrary(library, repositories, gradleUserHome, ctx);
    }
}
