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
package org.openrewrite.gradle.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.cache.MavenPomCache;
import org.openrewrite.maven.tree.Dependency;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.ResolvedDependency;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Moderne CLI runs recipes on several repositories at once in one process. Each request here waits until every
 * repository has sent one, so the test only passes when their resolutions don't wait for each other.
 */
class GradleResolutionConcurrencyTest {

    private static final int REPOSITORIES = 6;

    @Timeout(120)
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void repositoriesResolveAtTheSameTime(boolean sharedPomCache) throws Exception {
        CountDownLatch allRequested = new CountDownLatch(REPOSITORIES);
        MavenPomCache shared = new InMemoryMavenPomCache();
        ExecutorService threads = Executors.newFixedThreadPool(REPOSITORIES);
        try {
            List<Future<List<ResolvedDependency>>> resolutions = new ArrayList<>();
            for (int i = 0; i < REPOSITORIES; i++) {
                String artifactId = "lib-" + i;
                MavenPomCache cache = sharedPomCache ? shared : new InMemoryMavenPomCache();
                resolutions.add(threads.submit(() -> resolve(artifactId, cache, allRequested)));
            }
            for (int i = 0; i < REPOSITORIES; i++) {
                String artifactId = "lib-" + i;
                assertThat(resolutions.get(i).get()).singleElement().satisfies(d -> {
                    assertThat(d.getArtifactId()).isEqualTo(artifactId);
                    assertThat(d.getDependencies()).singleElement()
                      .satisfies(t -> assertThat(t.getArtifactId()).isEqualTo(artifactId + "-transitive"));
                });
            }
        } finally {
            threads.shutdownNow();
        }
    }

    private static List<ResolvedDependency> resolve(String artifactId, MavenPomCache cache, CountDownLatch allRequested) {
        GradleDependencyConfiguration configuration = GradleDependencyConfiguration.builder()
          .name("implementation")
          .isTransitive(true)
          .isCanBeResolved(true)
          .extendsFrom(emptyList())
          .requested(singletonList(Dependency.builder()
            .gav(new GroupArtifactVersion("com.example", artifactId, "1.0"))
            .scope("implementation")
            .build()))
          .directResolved(emptyList())
          .build();
        ExecutionContext ctx = new InMemoryExecutionContext();
        MavenExecutionContextView.view(ctx).setPomCache(cache);
        HttpSenderExecutionContextView.view(ctx).setHttpSender(request -> {
            String url = request.getUrl().toString();
            // Another repository's request sent here would mean that resolutions mix up their senders
            assertThat(url).contains("/" + artifactId);
            allRequested.countDown();
            try {
                assertThat(allRequested.await(20, TimeUnit.SECONDS)).as("every repository sent a request").isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            String module = url.contains("-transitive") ? artifactId + "-transitive" : artifactId;
            String dependencies = url.contains("-transitive") ? "" : """
              <dependencies>
                  <dependency>
                      <groupId>com.example</groupId>
                      <artifactId>%s-transitive</artifactId>
                      <version>1.0</version>
                  </dependency>
              </dependencies>
              """.formatted(artifactId);
            String pom = """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>1.0</version>
                  %s
              </project>
              """.formatted(module, dependencies);
            return new HttpSender.Response(200, new ByteArrayInputStream(pom.getBytes(UTF_8)), () -> {
            });
        });
        configuration.markForReResolution(singletonList(MavenRepository.MAVEN_CENTRAL), ctx);
        return configuration.getDirectResolved();
    }
}
