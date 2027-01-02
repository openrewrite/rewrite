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

import org.jspecify.annotations.Nullable;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.tree.GroupArtifact;

import java.util.List;

/**
 * What a Gradle plugin declares in each project that applies it, for plugins where that changes from version to version in
 * ways their POMs don't say.
 */
public interface PluginDeclarations {

    boolean describes(String pluginId);

    /**
     * @return The module that the plugin is in, which a build script can also have on its classpath.
     */
    GroupArtifact getModule();

    /**
     * @param version A version of the plugin.
     * @param jar     The jar of that version.
     * @return The configurations that the plugin adds or adds to, each with only what the plugin gives it. Ones that are the
     * same in every version can be left out. Null if it isn't known what this version declares.
     */
    @Nullable
    List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) throws MavenDownloadingException;

    /**
     * @return Whether the plugin adds dependencies to configurations that the project also has without it, such as those of
     * the Java plugin. A lockfile from before the plugin was added or removed then doesn't fit the project.
     */
    default boolean addsToOtherConfigurations() {
        return false;
    }

    /**
     * @return Whether the configurations of the new version resolve on their own. What they resolve to can't be worked out if
     * the plugin resolves one like another, as with Gradle's {@code shouldResolveConsistentlyWith}.
     */
    default boolean resolvesIndependently(String from, String to) {
        return true;
    }
}
