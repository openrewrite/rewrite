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

import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the configurations that {@link PluginDeclarations} return.
 */
final class Declared {
    private Declared() {
    }

    /**
     * A configuration that the plugin resolves itself, as it does to run a tool.
     *
     * @param dependencies As {@code group:artifact:version}.
     */
    static GradleDependencyConfiguration resolvable(String name, String... dependencies) {
        List<Dependency> declared = new ArrayList<>();
        for (String dependency : dependencies) {
            String[] gav = dependency.split(":");
            declared.add(Dependency.builder()
                    .gav(new GroupArtifactVersion(gav[0], gav[1], gav[2]))
                    .type("jar")
                    .scope(name)
                    .build());
        }
        return configuration(name, true, declared);
    }

    /**
     * A configuration that only holds dependencies for others.
     */
    static GradleDependencyConfiguration declarable(String name) {
        return configuration(name, false, new ArrayList<>());
    }

    /**
     * @return The configuration, which looks for what a JVM needs to run each dependency.
     */
    static GradleDependencyConfiguration forJavaRuntime(GradleDependencyConfiguration configuration) {
        Map<String, String> attributes = new LinkedHashMap<>(configuration.getAttributes());
        attributes.put("org.gradle.category", "library");
        attributes.put("org.gradle.libraryelements", "jar");
        attributes.put("org.gradle.usage", "java-runtime");
        return configuration.withAttributes(attributes);
    }

    private static GradleDependencyConfiguration configuration(String name, boolean canBeResolved, List<Dependency> declared) {
        return GradleDependencyConfiguration.builder()
                .name(name)
                .isTransitive(true)
                .isCanBeResolved(canBeResolved)
                .isCanBeDeclared(true)
                .extendsFrom(new ArrayList<>())
                .requested(new ArrayList<>())
                .directResolved(new ArrayList<>())
                .constraints(new ArrayList<>())
                .pluginDeclared(declared)
                .attributes(new LinkedHashMap<>())
                .build();
    }
}
