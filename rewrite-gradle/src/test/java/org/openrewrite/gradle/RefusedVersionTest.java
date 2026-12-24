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
package org.openrewrite.gradle;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.gradle.marker.GradleBuildscript;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.test.RewriteTest;

import java.io.ByteArrayInputStream;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.openrewrite.gradle.Assertions.buildGradle;

/**
 * The repository lists 1.2.0 but refuses to serve it, as JFrog Curation does during a release's cooldown.
 */
class RefusedVersionTest implements RewriteTest {
    private static final List<MavenRepository> REPOSITORIES = List.of(MavenRepository.builder()
      .id("fake").uri("https://repo.invalid/maven2").knownToExist(true).build());

    private static final GradleProject PROJECT = GradleProject.builder()
      .path(":")
      .mavenRepositories(REPOSITORIES)
      .buildscript(GradleBuildscript.builder().mavenRepositories(REPOSITORIES).build())
      .build();

    private ExecutionContext ctx;

    @BeforeEach
    void fakeRepository() {
        ctx = new InMemoryExecutionContext(t -> {
        });
        HttpSender sender = request -> {
            String path = request.getUrl().getPath();
            if (path.endsWith("/maven-metadata.xml")) {
                return response(200, "<metadata><versioning><versions><version>1.0.0</version><version>1.1.0</version>" +
                                     "<version>1.2.0</version></versions></versioning></metadata>");
            }
            Matcher file = Pattern.compile("/com/example/([^/]+)/([^/]+)/[^/]+\\.(pom|jar)$").matcher(path);
            if (!file.find()) {
                return response(404, "");
            }
            return "1.2.0".equals(file.group(2)) ? response(403, "") : response(200, """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>com.example</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
              </project>
              """.formatted(file.group(1), file.group(2)));
        };
        HttpSenderExecutionContextView.view(ctx).setHttpSender(sender);
        MavenExecutionContextView.view(ctx).setMavenSettings(null).setAddCentralRepository(false).setAddLocalRepository(false);
    }

    private static HttpSender.Response response(int code, String body) {
        return new HttpSender.Response(code, new ByteArrayInputStream(body.getBytes()), () -> {
        });
    }

    @Test
    void upgradeSkipsIt() {
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(new UpgradeDependencyVersion("com.example", "lib", "latest.release", null)),
          buildGradle(
            """
              dependencies {
                  implementation 'com.example:lib:1.0.0'
              }
              """,
            """
              dependencies {
                  implementation 'com.example:lib:1.1.0'
              }
              """,
            spec -> spec.markers(PROJECT)
          )
        );
    }

    @Test
    void anExactVersionIsTakenAsGiven() {
        rewriteRun(
          spec -> spec.executionContext(ctx).recipe(new UpgradeDependencyVersion("com.example", "lib", "1.2.0", null)),
          buildGradle(
            """
              dependencies {
                  implementation 'com.example:lib:1.0.0'
              }
              """,
            """
              dependencies {
                  implementation 'com.example:lib:1.2.0'
              }
              """,
            spec -> spec.markers(PROJECT)
          )
        );
    }
}
