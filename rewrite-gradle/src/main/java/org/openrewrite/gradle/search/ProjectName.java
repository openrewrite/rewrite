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
package org.openrewrite.gradle.search;

import org.openrewrite.SourceFile;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.java.marker.JavaProject;
import org.openrewrite.maven.tree.GroupArtifactVersion;

/**
 * What the data tables call a Gradle project.
 */
final class ProjectName {

    private ProjectName() {
    }

    /**
     * The published {@code group:artifact} where there is one, as for Maven, and otherwise what Gradle calls the project.
     */
    static String of(SourceFile sourceFile) {
        GradleProject gp = sourceFile.getMarkers().findFirst(GradleProject.class).orElse(null);
        GroupArtifactVersion publication = gp == null ? null : gp.getPublication();
        if (publication != null) {
            return publication.getGroupId() + ":" + publication.getArtifactId();
        }
        String name = sourceFile.getMarkers()
                .findFirst(JavaProject.class)
                .map(JavaProject::getProjectName)
                .orElse("");
        // The root project's path doesn't say which project it is
        return ":".equals(name) && gp != null ? gp.getName() : name;
    }
}
