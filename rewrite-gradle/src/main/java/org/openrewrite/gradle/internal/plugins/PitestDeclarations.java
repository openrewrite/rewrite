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

import static java.util.Collections.singletonList;

/**
 * Which PIT each version of its plugin runs.
 */
class PitestDeclarations implements PluginDeclarations {
    @Getter
    private final GroupArtifact module = new GroupArtifact("info.solidsoft.gradle.pitest", "gradle-pitest-plugin");

    @Override
    public boolean describes(String pluginId) {
        return "info.solidsoft.pitest".equals(pluginId);
    }

    @Override
    public @Nullable List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) throws MavenDownloadingException {
        String pitest = jar.constant("info.solidsoft.gradle.pitest.PitestPlugin", "DEFAULT_PITEST_VERSION");
        return pitest == null ? null : singletonList(Declared.resolvable("pitest", "org.pitest:pitest-command-line:" + pitest));
    }
}
