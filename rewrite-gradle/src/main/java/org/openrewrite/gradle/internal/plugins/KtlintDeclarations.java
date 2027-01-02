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

/**
 * Which ktlint each version of its plugin runs, and what it runs it with. Found by running each of them.
 */
class KtlintDeclarations implements PluginDeclarations {
    @Getter
    private final GroupArtifact module = new GroupArtifact("org.jlleitschuh.gradle", "ktlint-gradle");

    @Override
    public boolean describes(String pluginId) {
        return "org.jlleitschuh.gradle.ktlint".equals(pluginId);
    }

    @Override
    public @Nullable List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) {
        if (!VersionRange.isKnown(version, "12.1.0", "15.0.1")) {
            return null;
        }
        String ktlint = VersionRange.isAtLeast(version, "13.0.0") ? "1.5.0" : "1.0.1";
        if (VersionRange.isAtLeast(version, "15.0.0")) {
            return asList(
                    forStandardJvm(Declared.resolvable("ktlint", "com.pinterest.ktlint:ktlint-cli:" + ktlint)),
                    forStandardJvm(Declared.resolvable("ktlintRuleset", "com.pinterest.ktlint:ktlint-cli:" + ktlint)),
                    forStandardJvm(Declared.resolvable("ktlintReporter")),
                    Declared.resolvable("ktlintBaselineReporter"));
        }
        // Later versions of ktlint than 1.0.1 need later versions of these two, which the reporters then get as well
        String logging = "io.github.oshai:kotlin-logging:5.1.0";
        String sarif = "io.github.detekt.sarif4k:sarif4k:0.5.0";
        return asList(
                Declared.resolvable("ktlint", "com.pinterest.ktlint:ktlint-cli:" + ktlint, logging, sarif),
                Declared.resolvable("ktlintRuleset", "com.pinterest.ktlint:ktlint-ruleset-standard:" + ktlint),
                Declared.resolvable("ktlintReporter", logging, sarif),
                Declared.resolvable("ktlintBaselineReporter", "com.pinterest.ktlint:ktlint-cli-reporter-baseline:" + ktlint, logging));
    }

    private static GradleDependencyConfiguration forStandardJvm(GradleDependencyConfiguration configuration) {
        GradleDependencyConfiguration forJava = Declared.forJavaRuntime(configuration);
        forJava.getAttributes().put("org.gradle.dependency.bundling", "external");
        forJava.getAttributes().put("org.gradle.jvm.environment", "standard-jvm");
        return forJava;
    }

    @Override
    public boolean resolvesIndependently(String from, String to) {
        return VersionRange.isAtLeast(from, "13.0.0") || !VersionRange.isBetween(to, "13.0.0", "15.0.0");
    }
}
