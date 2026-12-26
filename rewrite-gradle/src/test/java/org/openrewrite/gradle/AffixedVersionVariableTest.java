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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Issue;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.properties.Assertions.properties;

/**
 * {@code opentelemetry-extension-incubator} ends at 1.36.0-alpha, while {@code opentelemetry-exporter-prometheus} is
 * published at 1.40.0-alpha.
 */
@Issue("https://github.com/openrewrite/rewrite/issues/10282")
class AffixedVersionVariableTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new UpgradeDependencyVersion("io.opentelemetry", "opentelemetry-api", "1.40.0", null));
    }

    private static String groovy(String variable, String api, String other) {
        return """
          plugins { id 'java' }
          repositories { mavenCentral() }

          def otelVersion = '%s'

          dependencies {
              implementation "io.opentelemetry:opentelemetry-api:%s"
              implementation %s
          }
          """.formatted(variable, api, other);
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "\"io.opentelemetry:opentelemetry-extension-incubator:${otelVersion}-alpha\"",
      "group: 'io.opentelemetry', name: 'opentelemetry-extension-incubator', version: \"${otelVersion}-alpha\"",
      "'io.opentelemetry:opentelemetry-extension-incubator:' + otelVersion + '-alpha'",
      "group: 'io.opentelemetry', name: 'opentelemetry-extension-incubator', version: otelVersion + '-alpha'",
      "'io.opentelemetry:opentelemetry-extension-incubator:' + (otelVersion + '-alpha')",
      "platform('io.opentelemetry:opentelemetry-extension-incubator:' + otelVersion + '-alpha')"
    })
    void keepsVariableWhenAffixedVersionIsNotPublished(String incubator) {
        rewriteRun(
          buildGradle(
            groovy("1.32.0", "${otelVersion}", incubator),
            groovy("1.32.0", "1.40.0", incubator)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "\"io.opentelemetry:opentelemetry-exporter-prometheus:${otelVersion}-alpha\"",
      "group: 'io.opentelemetry', name: 'opentelemetry-exporter-prometheus', version: \"${otelVersion}-alpha\"",
      "'io.opentelemetry:opentelemetry-exporter-prometheus:' + otelVersion + '-alpha'",
      "group: 'io.opentelemetry', name: 'opentelemetry-exporter-prometheus', version: otelVersion + '-alpha'"
    })
    void movesVariableWhenAffixedVersionIsPublished(String prometheus) {
        rewriteRun(
          buildGradle(
            groovy("1.32.0", "${otelVersion}", prometheus),
            groovy("1.40.0", "${otelVersion}", prometheus)
          )
        );
    }

    @Test
    void checksConcatenatedVersionInSecondArgument() {
        String dependencies = """
          plugins { id 'java' }
          repositories { mavenCentral() }
          def otelVersion = '1.32.0'
          dependencies {
              implementation "io.opentelemetry:opentelemetry-api:%s",
                             'io.opentelemetry:opentelemetry-extension-incubator:' + otelVersion + '-alpha'
          }
          """;
        rewriteRun(
          buildGradle(dependencies.formatted("${otelVersion}"), dependencies.formatted("1.40.0"))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "// shared\n                  "})
    void detachesConcatenatedReferenceWhenAffixedVersionIsNotPublished(String comment) {
        String dependencies = """
          plugins { id 'java' }
          repositories { mavenCentral() }
          def otelVersion = '1.32.0'
          dependencies {
              implementation %s
              implementation 'io.opentelemetry:opentelemetry-extension-incubator:' + otelVersion + '-alpha'
          }
          """;
        rewriteRun(
          buildGradle(
            dependencies.formatted("'io.opentelemetry:opentelemetry-api:' + " + comment + "otelVersion"),
            dependencies.formatted(comment.isEmpty() ? "'io.opentelemetry:opentelemetry-api:1.40.0'" :
              "'io.opentelemetry:opentelemetry-api:' + " + comment + "'1.40.0'")
          )
        );
    }

    @Test
    void updatesStrictVersionWhenDetachingConcatenatedReference() {
        String dependencies = """
          plugins { id 'java' }
          repositories { mavenCentral() }
          def otelVersion = '1.32.0'
          dependencies {
              implementation(
                  %s // shared version
              ) {
                  version { strictly('%s') }
              }
              implementation 'io.opentelemetry:opentelemetry-extension-incubator:' + otelVersion + '-alpha'
          }
          """;
        rewriteRun(
          buildGradle(
            dependencies.formatted("'io.opentelemetry:opentelemetry-api:' + otelVersion", "1.32.0"),
            dependencies.formatted("'io.opentelemetry:opentelemetry-api:1.40.0'", "1.40.0")
          )
        );
    }

    @Test
    void checksAffixedVersionOfTargetedDependency() {
        String incubator = "\"io.opentelemetry:opentelemetry-extension-incubator:${otelVersion}-alpha\"";
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.opentelemetry", "opentelemetry-*", "1.40.0", null)),
          buildGradle(
            groovy("1.32.0", "${otelVersion}", incubator),
            groovy("1.32.0", "1.40.0", incubator)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "\"io.opentelemetry:opentelemetry-extension-incubator:$otelVersion-alpha\"",
      "\"io.opentelemetry:opentelemetry-extension-incubator:\" + otelVersion + \"-alpha\"",
      "\"io.opentelemetry\", \"opentelemetry-extension-incubator\", otelVersion + \"-alpha\"",
      "\"io.opentelemetry\", \"opentelemetry-extension-incubator\", version = otelVersion + \"-alpha\""
    })
    void kotlinDsl(String incubator) {
        rewriteRun(
          buildGradleKts(
            """
              plugins { java }
              repositories { mavenCentral() }

              val otelVersion = "1.32.0"

              dependencies {
                  implementation("io.opentelemetry:opentelemetry-api:$otelVersion")
                  implementation(%s)
              }
              """.formatted(incubator),
            """
              plugins { java }
              repositories { mavenCentral() }

              val otelVersion = "1.32.0"

              dependencies {
                  implementation("io.opentelemetry:opentelemetry-api:1.40.0")
                  implementation(%s)
              }
              """.formatted(incubator)
          )
        );
    }

    @Test
    void gradleProperties() {
        rewriteRun(
          properties(
            "otelVersion=1.32.0",
            "otelVersion=1.40.0",
            spec -> spec.path("gradle.properties")
          ),
          buildGradle(
            """
              plugins { id 'java' }
              repositories { mavenCentral() }
              dependencies {
                  implementation "io.opentelemetry:opentelemetry-api:${otelVersion}"
                  implementation "io.opentelemetry:opentelemetry-exporter-prometheus:${otelVersion}-alpha"
              }
              """
          )
        );
    }

    @Test
    void springDependencyManagementEntry() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.4'
              }
              repositories { mavenCentral() }

              def otelVersion = '1.32.0'

              dependencyManagement {
                  dependencies {
                      dependency "io.opentelemetry:opentelemetry-extension-incubator:${otelVersion}-alpha"
                  }
              }
              dependencies {
                  implementation "io.opentelemetry:opentelemetry-api:${otelVersion}"
              }
              """,
            """
              plugins {
                  id 'java'
                  id 'io.spring.dependency-management' version '1.1.4'
              }
              repositories { mavenCentral() }

              def otelVersion = '1.32.0'

              dependencyManagement {
                  dependencies {
                      dependency "io.opentelemetry:opentelemetry-extension-incubator:${otelVersion}-alpha"
                  }
              }
              dependencies {
                  implementation "io.opentelemetry:opentelemetry-api:1.40.0"
              }
              """
          )
        );
    }
}
