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

import java.util.ArrayList;
import java.util.List;

/**
 * Which configurations each version of Kotlin's JVM plugin adds, and what it adds to them. What is the same in all of these
 * versions but for Kotlin's own version isn't listed. Found by running each version.
 */
class KotlinDeclarations implements PluginDeclarations {
    @Getter
    private final GroupArtifact module = new GroupArtifact("org.jetbrains.kotlin", "kotlin-gradle-plugin");

    @Override
    public boolean describes(String pluginId) {
        return "org.jetbrains.kotlin.jvm".equals(pluginId);
    }

    @Override
    public boolean addsToOtherConfigurations() {
        return true;
    }

    @Override
    public @Nullable List<GradleDependencyConfiguration> declaredBy(String version, PluginJar jar) {
        if (!VersionRange.isKnown(version, "1.9.20", "2.5.0")) {
            return null;
        }
        List<GradleDependencyConfiguration> declared = new ArrayList<>();
        declared.add(VersionRange.isAtLeast(version, "2.3.0") ?
                Declared.resolvable("kotlinBuildToolsApiClasspath", kotlin("kotlin-build-tools-impl", version), kotlin("kotlin-build-tools-compat", version)) :
                Declared.resolvable("kotlinBuildToolsApiClasspath", kotlin("kotlin-build-tools-impl", version)));
        declared.add(VersionRange.isAtLeast(version, "2.3.20") ?
                Declared.resolvable("kotlinCompilerClasspath", kotlin("kotlin-build-tools-impl", version), kotlin("kotlin-build-tools-compat", version)) :
                Declared.resolvable("kotlinCompilerClasspath", kotlin("kotlin-compiler-embeddable", version)));
        if (VersionRange.isBetween(version, "2.0.0", "2.1.0")) {
            declared.add(Declared.resolvable("kotlinNativeBundleConfiguration", kotlin("kotlin-native-prebuilt", version)));
        }
        if (VersionRange.isBetween(version, "2.2.0", "2.4.0")) {
            declared.add(Declared.resolvable("kotlinInternalAbiValidation", kotlin("abi-tools", version)));
        }
        if (VersionRange.isBetween(version, "2.2.20", "2.3.0")) {
            declared.add(Declared.forJavaRuntime(Declared.resolvable("kotlinBouncyCastleConfiguration",
                    "org.bouncycastle:bcpg-jdk18on:1.80", "org.bouncycastle:bcpkix-jdk18on:1.80")));
            declared.add(Declared.forJavaRuntime(Declared.resolvable("swiftExportClasspathResolvable",
                    kotlin("swift-export-embeddable", version))));
        }
        if (VersionRange.isAtLeast(version, "2.4.0")) {
            declared.add(Declared.resolvable("kotlinAbiValidationCompatClasspath", kotlin("kotlin-build-tools-compat", version),
                    kotlin("kotlin-build-tools-impl", VersionRange.isAtLeast(version, "2.4.10") ? "2.4.0" : "[2.4.0-Beta2, 2.5.0)")));
        }
        for (String sourceSet : new String[]{"", "test"}) {
            if (!VersionRange.isAtLeast(version, "2.3.0")) {
                declared.add(metadata(sourceSet, "api"));
                declared.add(metadata(sourceSet, "compileOnly"));
                declared.add(metadata(sourceSet, "intransitive"));
                declared.add(extending(metadata(sourceSet, "implementation"), sourceSet.isEmpty() ? "implementation" : "testImplementation"));
            } else if (!VersionRange.isAtLeast(version, "2.5.0")) {
                declared.add(metadata(sourceSet, "implementation"));
            }
        }
        return declared;
    }

    private static String kotlin(String artifactId, String version) {
        return "org.jetbrains.kotlin:" + artifactId + ":" + version;
    }

    private static GradleDependencyConfiguration metadata(String sourceSet, String scope) {
        return Declared.resolvable((sourceSet.isEmpty() ? scope : sourceSet + Character.toUpperCase(scope.charAt(0)) + scope.substring(1)) +
                                   "DependenciesMetadata");
    }

    private static GradleDependencyConfiguration extending(GradleDependencyConfiguration configuration, String extended) {
        configuration.getExtendsFrom().add(Declared.resolvable(extended));
        return configuration;
    }
}
