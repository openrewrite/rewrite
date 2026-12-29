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
package org.openrewrite.maven.tree;

import com.fasterxml.jackson.annotation.JsonCreator;
import lombok.Value;
import lombok.With;
import org.jspecify.annotations.Nullable;

@Value
@With
public class Parent {
    public static final String DEFAULT_RELATIVE_PATH = "../pom.xml";

    private static final String ILLEGAL_RELATIVE_PATH_CHARS = ":\"<>|?*";

    GroupArtifactVersion gav;

    @Nullable
    String relativePath;

    /**
     * Whether the pom leaves out some of these coordinates, so that they always follow the pom at the relative path.
     */
    boolean inferred;

    @JsonCreator
    public Parent(GroupArtifactVersion gav, @Nullable String relativePath, boolean inferred) {
        this.gav = gav;
        this.relativePath = relativePath;
        this.inferred = inferred;
    }

    public Parent(GroupArtifactVersion gav, @Nullable String relativePath) {
        this(gav, relativePath, false);
    }

    public String getGroupId() {
        return gav.getGroupId();
    }

    public String getArtifactId() {
        return gav.getArtifactId();
    }

    public String getVersion() {
        return gav.getVersion();
    }

    /**
     * Whether a {@code <relativePath>} contains a character that Maven rejects there on every platform (MNG-8129),
     * because it is not allowed in a Windows path. Such a value is usually a {@code groupId:artifactId} entered in place
     * of a path, so it cannot point to a parent pom.
     */
    public static boolean hasIllegalRelativePathCharacter(String relativePath) {
        for (int i = 0; i < relativePath.length(); i++) {
            if (ILLEGAL_RELATIVE_PATH_CHARS.indexOf(relativePath.charAt(i)) >= 0) {
                return true;
            }
        }
        return false;
    }
}
