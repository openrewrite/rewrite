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
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.List;
import java.util.Properties;

import static java.util.Arrays.asList;

/**
 * Which SpotBugs each version of its plugin runs.
 */
class SpotbugsDeclarations implements PluginDeclarations {
    @Getter
    private final GroupArtifact module = new GroupArtifact("com.github.spotbugs.snom", "spotbugs-gradle-plugin");

    @Override
    public boolean describes(String pluginId) {
        return "com.github.spotbugs".equals(pluginId);
    }

    @Override
    public @Nullable List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) throws MavenDownloadingException {
        Properties versions = jar.properties("spotbugs-gradle-plugin.properties");
        String spotbugs = versions == null ? null : versions.getProperty("spotbugs-version");
        String slf4j = versions == null ? null : versions.getProperty("slf4j-version");
        return spotbugs == null || slf4j == null ? null : asList(
                Declared.resolvable("spotbugs", "com.github.spotbugs:spotbugs:" + spotbugs),
                Declared.resolvable("spotbugsSlf4j", "org.slf4j:slf4j-simple:" + slf4j));
    }
}
