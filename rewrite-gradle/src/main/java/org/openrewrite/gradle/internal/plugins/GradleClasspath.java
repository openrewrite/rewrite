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
import org.openrewrite.ExecutionContext;
import org.openrewrite.gradle.internal.Lockfiles;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleDependencyConstraint;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.tree.Dependency;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What each version of Gradle itself puts on the classpath of a build or settings script. From Gradle's distributions.
 */
public final class GradleClasspath {
    private static final String API_VERSION = "org.gradle.plugin.api-version";
    private static final String PINNED = "Pinned to the embedded Kotlin";

    // The version of Gradle that each version of Kotlin, and of the kotlin-dsl plugin, came with
    private static final String[][] KOTLIN = {{"6.0", "1.3.50"}, {"6.1", "1.3.61"}, {"6.3", "1.3.70"}, {"6.4", "1.3.71"}, {"6.5", "1.3.72"},
            {"6.8", "1.4.20"}, {"7.0", "1.4.31"}, {"7.2", "1.5.21"}, {"7.3", "1.5.31"}, {"7.5", "1.6.21"}, {"7.6", "1.7.10"}, {"8.0", "1.8.10"},
            {"8.2", "1.8.20"}, {"8.3", "1.9.0"}, {"8.4", "1.9.10"}, {"8.5", "1.9.20"}, {"8.7", "1.9.22"}, {"8.9", "1.9.23"}, {"8.10", "1.9.24"},
            {"8.11", "2.0.20"}, {"8.12", "2.0.21"}, {"9.0.0", "2.2.0"}, {"9.2.0", "2.2.20"}, {"9.3.0", "2.2.21"}, {"9.4.0", "2.3.0"},
            {"9.5.0", "2.3.20"}, {"9.6.0", "2.3.21"}, {"9.7.0", "2.4.0"}, {"9.8.0", "2.4.10"}, {"9.9.0", "2.4.21"}};
    private static final String[][] KOTLIN_DSL = {{"6.0", "1.3.1"}, {"6.1", "1.3.3"}, {"6.3", "1.3.4"}, {"6.4", "1.3.5"}, {"6.5", "1.3.6"},
            {"6.8", "1.4.9"}, {"7.0", "2.1.4"}, {"7.2", "2.1.6"}, {"7.3", "2.1.7"}, {"7.5", "2.3.3"}, {"7.6", "2.4.1"}, {"8.0", "4.0.6"},
            {"8.1", "4.0.7"}, {"8.2", "4.0.14"}, {"8.3", "4.1.0"}, {"8.4", "4.1.2"}, {"8.5", "4.2.1"}, {"8.7", "4.3.0"}, {"8.8", "4.3.1"},
            {"8.9", "4.4.0"}, {"8.10", "4.5.0"}, {"8.11", "5.1.1"}, {"8.12", "5.1.2"}, {"8.13", "5.2.0"}, {"9.0.0", "6.2.0"}, {"9.2.0", "6.4.1"},
            {"9.3.0", "6.4.2"}, {"9.4.0", "6.5.2"}, {"9.5.0", "6.5.7"}, {"9.6.0", "6.6.4"}, {"9.7.0", "6.7.3"}, {"9.8.0", "6.7.6"}, {"9.9.0", "6.7.13"}};

    private GradleClasspath() {
    }

    /**
     * Changes what one version of Gradle puts on a script's classpath to what another does. A lockfile of the classpath
     * isn't updated if that isn't known.
     */
    public static GradleBuildscript upgradeGradle(GradleBuildscript classpath, String from, String to, ExecutionContext ctx) {
        boolean known = VersionRange.isKnown(from, "6.0", GradleDeclarations.LAST) && VersionRange.isKnown(to, "6.0", GradleDeclarations.LAST);
        if (!known && classpath.getConfigurations().stream().anyMatch(GradleClasspath::hasKotlin)) {
            Lockfiles.unknownClasspath(new IllegalStateException("It is not known which version of Kotlin is part of Gradle " + to + "."), ctx);
        }
        return classpath.mapConfigurations(c -> {
            GradleDependencyConfiguration upgraded = c;
            if (c.getAttributes().containsKey(API_VERSION) && !to.equals(c.getAttributes().get(API_VERSION))) {
                Map<String, String> attributes = new LinkedHashMap<>(c.getAttributes());
                attributes.put(API_VERSION, to);
                upgraded = upgraded.withAttributes(attributes);
            }
            if (known && hasKotlin(c)) {
                upgraded = upgraded
                        .withConstraints(ListUtils.map(c.getConstraints(), k -> pinned(k, to)))
                        .withRequested(ListUtils.map(c.getRequested(), d -> isPartOfGradle(d) ?
                                d.withGav(d.getGav().withVersion(GradleDeclarations.tool(KOTLIN_DSL, to))) : d));
            }
            return upgraded;
        }, ctx);
    }

    private static boolean hasKotlin(GradleDependencyConfiguration c) {
        return c.getConstraints().stream().anyMatch(k -> PINNED.equals(k.getReason())) ||
               c.getRequested().stream().anyMatch(GradleClasspath::isPartOfGradle);
    }

    /**
     * Whether a dependency is the marker of a plugin that comes with Gradle, such as {@code kotlin-dsl}.
     */
    private static boolean isPartOfGradle(Dependency d) {
        return d.getGroupId() != null && d.getGroupId().startsWith("org.gradle.kotlin.");
    }

    private static @Nullable GradleDependencyConstraint pinned(GradleDependencyConstraint constraint, String gradle) {
        if (!PINNED.equals(constraint.getReason()) || !"org.jetbrains.kotlin".equals(constraint.getGroupId())) {
            return constraint;
        } else if (constraint.getArtifactId().startsWith("kotlin-stdlib-jdk") && VersionRange.isAtLeast(gradle, "8.4") ||
                   "kotlin-stdlib-common".equals(constraint.getArtifactId()) && VersionRange.isAtLeast(gradle, "8.5")) {
            return null;
        }
        String kotlin = GradleDeclarations.tool(KOTLIN, gradle);
        return constraint.withStrictVersion(kotlin).withRequiredVersion(constraint.getRequiredVersion() == null ? null : kotlin);
    }
}
