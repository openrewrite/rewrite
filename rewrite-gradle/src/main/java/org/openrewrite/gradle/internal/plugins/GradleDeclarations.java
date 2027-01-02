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
import org.openrewrite.gradle.marker.GradleProject;

import java.util.ArrayList;
import java.util.List;

/**
 * Which tools the plugins that are part of Gradle run in each version of Gradle. From Gradle's own source code.
 */
final class GradleDeclarations {
    private static final String LAST = "9.9.4";

    // The version of Gradle that each version of a tool came with
    private static final String[][] CHECKSTYLE = {{"6.0", "8.24"}, {"6.1", "8.27"}, {"6.7", "8.35"}, {"6.8", "8.37"},
            {"7.5", "8.45.1"}, {"8.1", "9.3"}, {"9.0.0", "10.24.0"}};
    private static final String[][] PMD = {{"6.0", "6.17.0"}, {"6.1", "6.20.0"}, {"6.3", "6.21.0"}, {"6.5", "6.23.0"}, {"6.7", "6.26.0"},
            {"7.0", "6.31.0"}, {"7.2", "6.36.0"}, {"7.4", "6.39.0"}, {"7.6", "6.48.0"}, {"8.2", "6.55.0"}, {"9.0.0", "7.13.0"}, {"9.6.0", "7.24.0"}};
    private static final String[][] CODENARC = {{"6.0", "1.4"}, {"6.3", "1.5"}, {"6.7", "1.6.1"}, {"6.8", "2.0.0"}, {"8.0", "3.1.0"},
            {"8.2", "3.2.0"}, {"9.0.0", "3.6.0-groovy-4.0"}, {"9.6.0", "3.7.0-groovy-4.0"}};
    private static final String[][] JACOCO = {{"6.0", "0.8.5"}, {"6.8", "0.8.6"}, {"7.1", "0.8.7"}, {"7.5", "0.8.8"}, {"8.2", "0.8.9"},
            {"8.6", "0.8.11"}, {"8.10", "0.8.12"}, {"8.14", "0.8.13"}, {"9.3.0", "0.8.14"}, {"9.8.0", "0.8.15"}};
    private static final String[][] ZINC = {{"7.0", "1.3.5"}, {"7.5", "1.6.1"}, {"8.4", "1.9.3"}, {"8.12", "1.10.4"}, {"9.4.0", "1.12.0"}};
    private static final String[][] JUNIT = {{"8.0", "5.8.2"}, {"9.0.0", "5.12.2"}};

    private GradleDeclarations() {
    }

    /**
     * @return What Gradle declares in a project, or null if that isn't known for this version.
     */
    static @Nullable List<GradleDependencyConfiguration> declaredBy(String version, GradleProject project) {
        if (!VersionRange.isKnown(version, "6.0", LAST)) {
            return null;
        }
        List<GradleDependencyConfiguration> declared = new ArrayList<>();
        declared.add(Declared.resolvable("checkstyle", "com.puppycrawl.tools:checkstyle:" + tool(CHECKSTYLE, version)));
        declared.add(Declared.resolvable("codenarc", "org.codenarc:CodeNarc:" + tool(CODENARC, version)));
        declared.add(Declared.resolvable("jacocoAgent", "org.jacoco:org.jacoco.agent:" + tool(JACOCO, version)));
        declared.add(Declared.resolvable("jacocoAnt", "org.jacoco:org.jacoco.ant:" + tool(JACOCO, version)));
        String pmd = tool(PMD, version);
        declared.add(VersionRange.isAtLeast(version, "9.0.0") ?
                Declared.resolvable("pmd", "net.sourceforge.pmd:pmd-java:" + pmd, "net.sourceforge.pmd:pmd-ant:" + pmd) :
                Declared.resolvable("pmd", "net.sourceforge.pmd:pmd-java:" + pmd));
        if (VersionRange.isAtLeast(version, "7.0")) {
            declared.add(Declared.resolvable("zinc", "org.scala-sbt:zinc_2.13:" + tool(ZINC, version)));
        }
        if (VersionRange.isAtLeast(version, "8.0")) {
            declared.add(Declared.resolvable("testImplementation", "org.junit.jupiter:junit-jupiter:" + tool(JUNIT, version)));
        }
        if (VersionRange.isBetween(version, "6.0", "9.0.0")) {
            for (String sourceSet : new String[]{"main", "test"}) {
                declared.add(Declared.resolvable("incrementalScalaAnalysisFor" + sourceSet));
            }
        }
        if (VersionRange.isAtLeast(version, "8.13") && project.getConfiguration("zinc") != null) {
            declared.add(Declared.resolvable("scalaToolchainRuntimeClasspath"));
        }
        if (VersionRange.isAtLeast(version, "9.9.0") && project.getConfiguration("pmd") != null) {
            for (GradleDependencyConfiguration c : project.getConfigurations()) {
                String sourceSet = "compileClasspath".equals(c.getName()) ? "main" :
                        c.getName().endsWith("CompileClasspath") ? c.getName().substring(0, c.getName().length() - "CompileClasspath".length()) : null;
                if (sourceSet != null) {
                    GradleDependencyConfiguration aux = Declared.resolvable(sourceSet + "PmdAuxClasspath");
                    aux.getExtendsFrom().add(c);
                    declared.add(aux);
                }
            }
        }
        return declared;
    }

    private static String tool(String[][] versions, String gradle) {
        String tool = versions[0][1];
        for (String[] version : versions) {
            if (VersionRange.isAtLeast(gradle, version[0])) {
                tool = version[1];
            }
        }
        return tool;
    }
}
