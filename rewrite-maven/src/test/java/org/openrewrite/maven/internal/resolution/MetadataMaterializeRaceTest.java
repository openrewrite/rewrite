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
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Scope;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomPath;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomXml;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;

class MetadataMaterializeRaceTest {
    private static final String G = "org.example";
    private static final int DEPENDENTS = 40;

    // Sibling dependencies are collected in parallel, so cached metadata for the same artifact is materialized by
    // several threads at once; none of them may read the file while another is rewriting it.
    @Test
    void concurrentCacheHitsForTheSameMetadataResolveTheRange() {
        try (MockMavenRepo repo = new MockMavenRepo()) {
            StringBuilder versions = new StringBuilder();
            for (int v = 0; v < 10; v++) {
                repo.serve(pomPath(G, "lib", "1." + v, "1." + v), pomXml(G, "lib", "1." + v));
                versions.append("<version>1.").append(v).append("</version>");
            }
            repo.serve("/org/example/lib/maven-metadata.xml", """
              <metadata>
                <groupId>org.example</groupId>
                <artifactId>lib</artifactId>
                <versioning><versions>%s</versions></versioning>
              </metadata>
              """.formatted(versions));
            String[] deps = new String[DEPENDENTS];
            for (int i = 1; i <= DEPENDENTS; i++) {
                repo.serve(pomPath(G, "dep-" + i, "1.0", "1.0"),
                  pomXml(G, "dep-" + i, "1.0", dependencies(G + ":lib:[1.0,2." + i + ")")));
                deps[i - 1] = G + ":dep-" + i + ":1.0";
            }

            SyntheticHarness.Session session = new SyntheticHarness.Session(ctx -> {
                ctx.setRepositories(List.of(repo.repo("mock")));
                ctx.setPomCache(new InMemoryMavenPomCache());
            });
            for (int run = 0; run < 30; run++) {
                SyntheticHarness.Resolution resolution = session.resolve(pomXml(G, "app-" + run, "1.0", dependencies(deps)));
                assertThat(resolution.errors()).as("run %d", run).isEmpty();
                assertThat(resolution.marker().getDependencies().get(Scope.Compile))
                  .as("run %d", run)
                  .filteredOn(d -> "lib".equals(d.getArtifactId()))
                  .extracting(ResolvedDependency::getVersion)
                  .containsExactly("1.9");
            }
        }
    }
}
