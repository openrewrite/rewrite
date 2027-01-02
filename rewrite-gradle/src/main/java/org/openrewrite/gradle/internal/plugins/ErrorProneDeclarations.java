/*
 * Copyright 2027 the original author or authors.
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
package org.openrewrite.gradle.internal.plugins;

import lombok.Getter;
import org.jspecify.annotations.Nullable;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.List;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;

/**
 * Which compiler each version of the Error Prone plugin adds for Java 8. Found by running each of them. The build chooses
 * the version of Error Prone.
 */
class ErrorProneDeclarations implements PluginDeclarations {
    @Getter
    private final GroupArtifact module = new GroupArtifact("net.ltgt.gradle", "gradle-errorprone-plugin");

    @Override
    public boolean describes(String pluginId) {
        return "net.ltgt.errorprone".equals(pluginId);
    }

    @Override
    public @Nullable List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) {
        if (!VersionRange.isKnown(version, "3.0.0", "5.2.0")) {
            return null;
        }
        GradleDependencyConfiguration errorprone = VersionRange.isAtLeast(version, "4.0.0") ?
                Declared.declarable("errorprone") : Declared.resolvable("errorprone");
        return VersionRange.isAtLeast(version, "5.0.0") ? singletonList(errorprone) :
                asList(errorprone, Declared.resolvable("errorproneJavac", "com.google.errorprone:javac:9+181-r4173-1"));
    }
}
