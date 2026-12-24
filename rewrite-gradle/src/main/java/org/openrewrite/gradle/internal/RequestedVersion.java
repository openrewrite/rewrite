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
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.gradle.marker.GradleSettings;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifact;

public final class RequestedVersion {
    private RequestedVersion() {
    }

    /**
     * The version a configuration already requests of a dependency, or null. The {@code classpath} configuration is
     * the buildscript's.
     */
    public static @Nullable String find(GroupArtifact ga, @Nullable String configuration,
                                        @Nullable GradleProject gradleProject, @Nullable GradleSettings gradleSettings) {
        if (configuration == null) {
            return null;
        }
        GradleDependencyConfiguration found = null;
        if ("classpath".equals(configuration)) {
            if (gradleSettings != null) {
                found = gradleSettings.getBuildscript().getConfiguration(configuration);
            }
            if (found == null && gradleProject != null) {
                found = gradleProject.getBuildscript().getConfiguration(configuration);
            }
        }
        if (found == null && gradleProject != null) {
            found = gradleProject.getConfiguration(configuration);
        }
        Dependency requested = found == null ? null : found.findRequestedDependency(ga.getGroupId(), ga.getArtifactId());
        return requested == null ? null : requested.getVersion();
    }
}
