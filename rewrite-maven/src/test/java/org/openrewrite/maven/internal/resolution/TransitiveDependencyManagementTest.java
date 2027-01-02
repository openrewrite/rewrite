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

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Issue;
import org.openrewrite.marker.BuildTool;
import org.openrewrite.maven.ChangePropertyValue;
import org.openrewrite.maven.MavenConfig;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.UpgradeTransitiveDependencyVersion;
import org.openrewrite.maven.cache.InMemoryMavenPomCache;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.test.RewriteTest;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.maven.internal.resolution.MockMavenRepo.pomPath;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.dependencies;
import static org.openrewrite.maven.internal.resolution.SyntheticHarness.rootPom;

/**
 * The project depends on {@code framework -> connector -> driver:1.0}, and {@code framework} manages {@code driver} to
 * 2.0. By default, Maven 3 resolves {@code driver:1.0} and Maven 4 resolves {@code driver:2.0}, since 4.0.0-beta-5.
 *
 * @see <a href="https://github.com/apache/maven/blob/maven-4.0.0-rc-7/its/core-it-suite/src/test/java/org/apache/maven/it/MavenITmng7982DependencyManagementTransitivityTest.java">Maven's own test of this</a>
 */
@Issue("https://github.com/openrewrite/rewrite/issues/8347")
class TransitiveDependencyManagementTest implements RewriteTest {

    private static final String G = "org.example";

    private final MockMavenRepo repo = new MockMavenRepo();

    @BeforeEach
    void publish() {
        String exclusions = """
          <exclusions>
              <exclusion>
                  <groupId>%s</groupId>
                  <artifactId>excluded</artifactId>
              </exclusion>
          </exclusions>
          """.formatted(G);
        publish("framework", "1.0", manage("driver", "2.0", exclusions) + dependencies(G + ":connector:1.0"));
        publish("connector", "1.0", dependencies(G + ":driver:1.0"));
        for (String version : new String[]{"1.0", "2.0", "3.0"}) {
            publish("driver", version, dependencies(G + ":excluded:1.0"));
        }
        publish("excluded", "1.0", "");
    }

    @AfterEach
    void close() {
        repo.close();
    }

    @CsvSource(nullValues = "null", value = {
      "null,           null,                                                 driver:1.0, true",
      "3.9.16,         null,                                                 driver:1.0, true",
      "3.9.16,         -Dmaven.resolver.dependencyManagerTransitivity=true,  driver:1.0, true",
      "3.10.3,         null,                                                 driver:1.0, true",
      "3.10.3,         -Dmaven.resolver.dependencyManagerTransitivity=true,  driver:2.0, false",
      "4.0.0-alpha-13, null,                                                 driver:1.0, true",
      "4.0.0-beta-5,   null,                                                 driver:2.0, false",
      "4.0.0-rc-7,     null,                                                 driver:2.0, false",
      "4.0.0-rc-7,     -Dmaven.resolver.dependencyManagerTransitivity=false, driver:1.0, true",
      "4.0.0-rc-7,     -Dmaven.maven3Personality=true,                       driver:1.0, true"
    })
    @ParameterizedTest
    void followsTheMavenThatBuildsTheProject(@Nullable String mavenVersion, @Nullable String mavenConfig,
                                             String expected, boolean excludedIsPresent) {
        List<String> resolved = resolve(mavenVersion, mavenConfig, rootPom(dependencies(G + ":framework:1.0")));

        assertThat(resolved).contains("framework:1.0", "connector:1.0", expected);
        assertThat(resolved.contains("excluded:1.0")).isEqualTo(excludedIsPresent);
    }

    @Test
    void projectManagementWinsOverThatOfADependency() {
        assertThat(resolve("4.0.0-rc-7", null, rootPom(manage("driver", "3.0", "") + dependencies(G + ":framework:1.0"))))
          .contains("driver:3.0")
          .doesNotContain("driver:1.0", "driver:2.0");
    }

    @Test
    void managementAppliesOnlyBelowTheDependencyThatDeclaresIt() {
        assertThat(resolve("4.0.0-rc-7", null, rootPom(dependencies(G + ":connector:1.0", G + ":framework:1.0"))))
          .contains("driver:1.0")
          .doesNotContain("driver:2.0");
    }

    @Test
    void reResolutionFollowsTheBuildTool() {
        rewriteRun(
          spec -> spec.recipe(new ChangePropertyValue("touched", "true", null, null)).executionContext(ctx()),
          pomXml(
            rootPom("<properties><touched>false</touched></properties>" + dependencies(G + ":framework:1.0")),
            rootPom("<properties><touched>true</touched></properties>" + dependencies(G + ":framework:1.0")),
            spec -> spec
              .markers(new BuildTool(randomId(), BuildTool.Type.Maven, "4.0.0-rc-7"))
              .beforeRecipe(doc -> assertThat(resolved(doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()))
                .contains("driver:1.0"))
              .afterRecipe(doc -> assertThat(resolved(doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()))
                .contains("driver:2.0"))
          )
        );
    }

    @Test
    void transitiveUpgradeOverridesTheManagementOfADependency() {
        rewriteRun(
          spec -> spec
            .recipe(new UpgradeTransitiveDependencyVersion(G, "driver", "3.0", null, null, null, null, null, null, null, null))
            .parser(MavenParser.builder().mavenVersion("4.0.0-rc-7"))
            .executionContext(ctx()),
          pomXml(
            //language=xml
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.example</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencies>
                      <dependency>
                          <groupId>org.example</groupId>
                          <artifactId>framework</artifactId>
                          <version>1.0</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            //language=xml
            """
              <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>org.example</groupId>
                  <artifactId>app</artifactId>
                  <version>1.0</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.example</groupId>
                              <artifactId>driver</artifactId>
                              <version>3.0</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>org.example</groupId>
                          <artifactId>framework</artifactId>
                          <version>1.0</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(doc ->
              assertThat(resolved(doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()))
                .contains("driver:3.0"))
          )
        );
    }

    private List<String> resolve(@Nullable String mavenVersion, @Nullable String mavenConfig, String pom) {
        MavenParser.Builder parser = MavenParser.builder().mavenVersion(mavenVersion);
        if (mavenConfig != null) {
            parser.mavenConfig(MavenConfig.parse(mavenConfig));
        }
        return resolved(parser.build().parse(ctx(), pom)
          .findFirst().orElseThrow()
          .getMarkers().findFirst(MavenResolutionResult.class).orElseThrow());
    }

    private static List<String> resolved(MavenResolutionResult result) {
        return result.getDependencies().get(Scope.Compile).stream()
          .map((ResolvedDependency d) -> d.getArtifactId() + ":" + d.getVersion())
          .toList();
    }

    private ExecutionContext ctx() {
        MavenExecutionContextView ctx = MavenExecutionContextView.view(new InMemoryExecutionContext(t -> {
            throw new AssertionError(t);
        }));
        ctx.setPomCache(new InMemoryMavenPomCache());
        ctx.setAddCentralRepository(false);
        ctx.setAddLocalRepository(false);
        ctx.setRepositories(List.of(repo.repo("mock")));
        HttpSenderExecutionContextView.view(ctx).setHttpSender(new SyntheticHarness.FailFastHttpsSender());
        return ctx;
    }

    private void publish(String artifactId, String version, String body) {
        repo.serve(pomPath(G, artifactId, version, version), MockMavenRepo.pomXml(G, artifactId, version, body));
    }

    private static String manage(String artifactId, String version, String extra) {
        return """
          <dependencyManagement>
              <dependencies>
                  <dependency>
                      <groupId>%s</groupId>
                      <artifactId>%s</artifactId>
                      <version>%s</version>
                      %s
                  </dependency>
              </dependencies>
          </dependencyManagement>
          """.formatted(G, artifactId, version, extra);
    }
}
