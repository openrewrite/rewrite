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
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.List;

import static java.util.Collections.emptyList;

/**
 * Kotlin's compiler plugins. They add nothing but parts of themselves, to configurations that Kotlin's own plugin has.
 */
class KotlinCompilerPluginDeclarations implements PluginDeclarations {
    @Override
    public boolean describes(String pluginId) {
        return pluginId.startsWith("org.jetbrains.kotlin.plugin.");
    }

    @Override
    public GroupArtifact getModule() {
        return new GroupArtifact("org.jetbrains.kotlin", "kotlin-compiler-plugin");
    }

    @Override
    public List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) {
        return emptyList();
    }
}
