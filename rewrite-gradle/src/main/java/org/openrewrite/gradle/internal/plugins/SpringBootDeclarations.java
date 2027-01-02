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
import static java.util.Collections.emptyList;

/**
 * Which configurations each version of Spring Boot's plugin adds. Found by running each minor version.
 */
class SpringBootDeclarations implements PluginDeclarations {
    @Getter
    private final GroupArtifact module = new GroupArtifact("org.springframework.boot", "spring-boot-gradle-plugin");

    @Override
    public boolean describes(String pluginId) {
        return "org.springframework.boot".equals(pluginId);
    }

    @Override
    public @Nullable List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) {
        // A patch release adds no configurations
        if (!VersionRange.isKnown(version, "2.7.0", "4.2.9999")) {
            return null;
        } else if (!VersionRange.isAtLeast(version, "3.2.0")) {
            return emptyList();
        }
        GradleDependencyConfiguration added = Declared.resolvable("testAndDevelopmentOnly");
        GradleDependencyConfiguration runtimeClasspath = Declared.resolvable("runtimeClasspath");
        GradleDependencyConfiguration testImplementation = Declared.resolvable("testImplementation");
        runtimeClasspath.getExtendsFrom().add(added);
        testImplementation.getExtendsFrom().add(added);
        return asList(added, runtimeClasspath, testImplementation);
    }
}
