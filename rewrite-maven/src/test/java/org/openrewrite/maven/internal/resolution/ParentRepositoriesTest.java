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
package org.openrewrite.maven.internal.resolution;

import org.junit.jupiter.api.Test;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Scope;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomPath;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.repositories;

/**
 * The repositories a parent declares take part in resolving the project's dependencies and their transitive
 * dependencies, as in Maven.
 */
class ParentRepositoriesTest {

    private static final String G = "org.example";

    @Test
    void transitiveDependencyResolvesFromARepositoryTheParentDeclares() {
        try (MockMavenRepo parentRepo = new MockMavenRepo();
             MockMavenRepo declaredRepo = new MockMavenRepo()) {
            parentRepo.serve(pomPath(G, "parent", "1", "1"), pomXml(G, "parent", "1",
              "<packaging>pom</packaging>" + repositories("declared=" + declaredRepo.url())));
            declaredRepo.serve(pomPath(G, "x", "1", "1"), pomXml(G, "x", "1", dependencies(G + ":y:1")));
            declaredRepo.serve(pomPath(G, "y", "1", "1"), pomXml(G, "y", "1"));

            SyntheticHarness.Resolution resolution = new SyntheticHarness.Session(
              ctx -> ctx.setRepositories(List.of(parentRepo.repo("parent-repo")))).resolve(
              //language=xml
              """
                <project>
                    <modelVersion>4.0.0</modelVersion>
                    <parent>
                        <groupId>org.example</groupId>
                        <artifactId>parent</artifactId>
                        <version>1</version>
                    </parent>
                    <artifactId>app</artifactId>
                    %s
                </project>
                """.formatted(dependencies(G + ":x:1")));

            assertThat(resolution.errors()).isEmpty();
            assertThat(resolution.marker().getDependencies().get(Scope.Compile))
              .extracting(ResolvedDependency::getArtifactId)
              .containsExactly("x", "y");
            assertThat(declaredRepo.artifactRequests())
              .contains("GET " + pomPath(G, "y", "1", "1"));
        }
    }
}
