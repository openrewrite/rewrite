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

import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;
import org.gradle.util.GradleVersion;
import org.jspecify.annotations.Nullable;
import org.openrewrite.maven.tree.GroupArtifactVersion;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Finds the Maven coordinate a project is published under. Reflective because the publishing types are not on the
 * classpath of every build, and differ between Gradle versions.
 */
final class PublishedCoordinate {

    private PublishedCoordinate() {
    }

    static @Nullable GroupArtifactVersion of(Project project) {
        try {
            GroupArtifactVersion published = fromPublishingExtension(project);
            if (published == null && GradleVersion.current().compareTo(GradleVersion.version("7.0")) < 0) {
                published = fromUploadTask(project, "uploadArchives");
                if (published == null) {
                    published = fromUploadTask(project, "install");
                }
            }
            return published;
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    /**
     * {@code maven-publish}, and the plugins that build on it, such as Nebula's and Vanniktech's.
     */
    private static @Nullable GroupArtifactVersion fromPublishingExtension(Project project) throws Exception {
        Object publishing = project.getExtensions().findByName("publishing");
        Object publications = publishing == null ? null : get(publishing, "getPublications");
        if (!(publications instanceof Iterable)) {
            return null;
        }
        List<GroupArtifactVersion> all = new ArrayList<>();
        Map<Object, List<GroupArtifactVersion>> byComponent = new HashMap<>();
        for (Object publication : (Iterable<?>) publications) {
            // An alias points at another publication, as a Gradle plugin's marker artifact does
            if (Boolean.TRUE.equals(get(publication, "isAlias"))) {
                continue;
            }
            GroupArtifactVersion gav = coordinate(
                    get(publication, "getGroupId"), get(publication, "getArtifactId"), get(publication, "getVersion"));
            if (gav == null) {
                continue;
            }
            all.add(gav);
            Object component = get(publication, "getComponent");
            if (component instanceof Provider) {
                component = ((Provider<?>) component).getOrNull();
            }
            if (component != null) {
                byComponent.computeIfAbsent(get(component, "getName"), name -> new ArrayList<>()).add(gav);
            }
        }
        // "kotlin" is what a multiplatform project's consumers depend on; its other components are one per target
        return onlyOne(byComponent.getOrDefault("java", byComponent.getOrDefault("kotlin", all)));
    }

    /**
     * The {@code maven} plugin that Gradle 7 removed, which holds coordinates on the POMs of its upload tasks.
     */
    private static @Nullable GroupArtifactVersion fromUploadTask(Project project, String taskName) throws Exception {
        Task task = project.getTasks().findByName(taskName);
        Object repositories = task == null ? null : get(task, "getRepositories");
        if (!(repositories instanceof Iterable)) {
            return null;
        }
        List<GroupArtifactVersion> all = new ArrayList<>();
        for (Object repository : (Iterable<?>) repositories) {
            Object pom = get(repository, "getPom");
            if (pom == null) {
                continue;
            }
            // These placeholders are what the plugin replaces with the project's own values when it uploads
            Object groupId = get(pom, "getGroupId");
            Object artifactId = get(pom, "getArtifactId");
            Object version = get(pom, "getVersion");
            GroupArtifactVersion gav = coordinate(
                    "unknown".equals(groupId) ? project.getGroup() : groupId,
                    "empty-project".equals(artifactId) ? project.findProperty("archivesBaseName") : artifactId,
                    "0".equals(version) ? project.getVersion() : version);
            if (gav != null) {
                all.add(gav);
            }
        }
        return onlyOne(all);
    }

    private static @Nullable GroupArtifactVersion coordinate(
            @Nullable Object groupId, @Nullable Object artifactId, @Nullable Object version) {
        if (groupId == null || artifactId == null || groupId.toString().isEmpty() || artifactId.toString().isEmpty()) {
            return null;
        }
        return new GroupArtifactVersion(groupId.toString(), artifactId.toString(), version == null ? null : version.toString());
    }

    private static @Nullable GroupArtifactVersion onlyOne(List<GroupArtifactVersion> coordinates) {
        return coordinates.stream().distinct().count() == 1 ? coordinates.get(0) : null;
    }

    private static @Nullable Object get(Object target, String getter) throws Exception {
        try {
            return target.getClass().getMethod(getter).invoke(target);
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }
}
