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
package org.openrewrite.maven;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Scope;

import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class TransitiveReleaseVersionTest {

    @ParameterizedTest
    @ValueSource(strings = {"RELEASE", "26.1.0"})
    void transitiveReleaseVersionIsResolved(String requested) {
        // lib asks for org.jetbrains:annotations by RELEASE, the way Gradle publishes a `latest.release` dependency
        // without version mapping. Maven Central serves org.jetbrains:annotations and its maven-metadata.xml.
        String lib =
          "<project>\n" +
          "  <modelVersion>4.0.0</modelVersion>\n" +
          "  <groupId>com.example</groupId>\n" +
          "  <artifactId>lib</artifactId>\n" +
          "  <version>1.0</version>\n" +
          "  <dependencies>\n" +
          "    <dependency>\n" +
          "      <groupId>org.jetbrains</groupId>\n" +
          "      <artifactId>annotations</artifactId>\n" +
          "      <version>" + requested + "</version>\n" +
          "    </dependency>\n" +
          "  </dependencies>\n" +
          "</project>\n";
        // app only reaches org.jetbrains:annotations through lib, as a recipe bundle reaches it through the recipe jar
        String app =
          "<project>\n" +
          "  <modelVersion>4.0.0</modelVersion>\n" +
          "  <groupId>com.example</groupId>\n" +
          "  <artifactId>app</artifactId>\n" +
          "  <version>1</version>\n" +
          "  <dependencies>\n" +
          "    <dependency>\n" +
          "      <groupId>com.example</groupId>\n" +
          "      <artifactId>lib</artifactId>\n" +
          "      <version>1.0</version>\n" +
          "    </dependency>\n" +
          "  </dependencies>\n" +
          "</project>\n";

        List<SourceFile> parsed = MavenParser.builder().build()
          .parse(new InMemoryExecutionContext(Throwable::printStackTrace), lib, app)
          .collect(Collectors.toList());
        MavenResolutionResult appResult = parsed.stream()
          .map(sf -> sf.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow(IllegalStateException::new))
          .filter(mrr -> "app".equals(mrr.getPom().getArtifactId()))
          .findFirst().orElseThrow(IllegalStateException::new);
        List<ResolvedDependency> runtime = appResult.getDependencies().get(Scope.Runtime);
        System.out.println("[" + requested + "] app runtime classpath: " + runtime.stream()
          .map(d -> d.getGav().toString())
          .collect(Collectors.joining(", ")));

        assertThat(runtime)
          .filteredOn(d -> "annotations".equals(d.getArtifactId()))
          .singleElement()
          .satisfies(d -> assertThat(d.getVersion())
            .as("org.jetbrains:annotations version")
            .matches("\\d+(\\.\\d+)*"));
    }
}
