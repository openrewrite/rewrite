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

import lombok.Value;
import org.openrewrite.SourceFile;
import org.openrewrite.maven.tree.GroupArtifact;

import java.io.Serializable;
import java.nio.file.Path;
import java.util.Set;

/**
 * A property or catalog version, and what gets its version from it in this project.
 */
@Value
public class VersionSource implements Serializable {
    /**
     * The file that declares it, relative to the repository root like {@link SourceFile#getSourcePath()}.
     */
    Path sourcePath;

    /**
     * The property's name, or the version's alias in a catalog.
     */
    String name;

    /**
     * The dependencies that use this version. A plugin is listed by its marker artifact, {@code id:id.gradle.plugin}.
     */
    Set<GroupArtifact> dependencies;
}
