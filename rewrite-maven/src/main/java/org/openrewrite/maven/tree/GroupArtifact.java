/*
 * Copyright 2020 the original author or authors.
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

package org.openrewrite.maven.tree;

import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;

import java.io.Serializable;
import java.util.Objects;

@Value
@With
public class GroupArtifact implements Serializable {
    String groupId;
    String artifactId;

    public GroupArtifact(@Nullable String groupId, @Nullable String artifactId) {
        this.groupId = groupId == null ? "" : groupId;
        this.artifactId = artifactId == null ? "" : artifactId;
    }

    /**
     * Whether this, declared as an exclusion, excludes the given dependency. As in Maven and Gradle, each part matches
     * by exact name or a bare {@code *}; a partial wildcard like {@code foo*} excludes nothing.
     */
    public boolean excludes(String groupId, String artifactId) {
        return ("*".equals(this.groupId) || Objects.equals(this.groupId, groupId)) &&
               ("*".equals(this.artifactId) || Objects.equals(this.artifactId, artifactId));
    }
}
