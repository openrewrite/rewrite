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
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenSettings;
import org.openrewrite.maven.tree.GroupArtifactVersion;
import org.openrewrite.maven.tree.ResolutionEventListener;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

/**
 * Repositories can't cache the list of a dependency's versions for long, so recipes ask for it only when they need it.
 */
class MetadataLookupsTest implements RewriteTest {
    private final Set<String> lookups = ConcurrentHashMap.newKeySet();

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi()).recipeExecutionContext(countingLookups());
    }

    private ExecutionContext countingLookups() {
        MavenExecutionContextView ctx = MavenExecutionContextView.view(new InMemoryExecutionContext());
        ctx.setMavenSettings(MavenSettings.readMavenSettingsFromDisk(ctx));
        ctx.setResolutionListener(new ResolutionEventListener() {
            @Override
            public void downloadMetadata(GroupArtifactVersion gav) {
                lookups.add(gav.getGroupId() + ":" + gav.getArtifactId());
            }
        });
        return ctx;
    }

    private static String ifUsingJunit(String recipe, String groupId, String artifactId, String version, String versionOption) {
        return """
          type: specs.openrewrite.org/v1beta/recipe
          name: test.IfUsingJunit
          displayName: Upgrade if using JUnit
          description: Upgrade if using JUnit.
          preconditions:
            - org.openrewrite.gradle.search.FindDependency:
                groupId: junit
                artifactId: junit
          recipeList:
            - org.openrewrite.gradle.%s:
                groupId: %s
                artifactId: %s
                %s: %s
          """.formatted(recipe, groupId, artifactId, versionOption, version);
    }

    @Test
    void unmetPrecondition() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            ifUsingJunit("UpgradeDependencyVersion", "org.apache.httpcomponents", "httpclient", "4.5.x", "newVersion"), "test.IfUsingJunit"),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.httpcomponents:httpclient:4.5.10'
              }
              """
          )
        );
        assertThat(lookups).isEmpty();
    }

    @Test
    void unmetPreconditionOfTransitive() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            ifUsingJunit("UpgradeTransitiveDependencyVersion", "commons-codec", "commons-codec", "1.15.x", "version"), "test.IfUsingJunit"),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.httpcomponents:httpclient:4.5.10'
              }
              """
          )
        );
        assertThat(lookups).isEmpty();
    }

    @Test
    void versionGivenByAConstraint() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("org.apache.httpcomponents", "httpclient", "4.5.x", null)),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  constraints {
                      implementation 'org.apache.httpcomponents:httpclient:4.5.10'
                  }
                  implementation 'org.apache.httpcomponents:httpclient'
              }
              """,
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  constraints {
                      implementation 'org.apache.httpcomponents:httpclient:4.5.14'
                  }
                  implementation 'org.apache.httpcomponents:httpclient'
              }
              """
          )
        );
        assertThat(lookups).containsExactly("org.apache.httpcomponents:httpclient");
    }

    @Test
    void metPrecondition() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            ifUsingJunit("UpgradeDependencyVersion", "org.apache.httpcomponents", "httpclient", "4.5.x", "newVersion"), "test.IfUsingJunit"),
          buildGradle(
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.httpcomponents:httpclient:4.5.10'
                  testImplementation 'junit:junit:4.12'
              }
              """,
            """
              plugins { id 'java-library' }
              repositories { mavenCentral() }
              dependencies {
                  implementation 'org.apache.httpcomponents:httpclient:4.5.14'
                  testImplementation 'junit:junit:4.12'
              }
              """
          )
        );
        assertThat(lookups).containsExactly("org.apache.httpcomponents:httpclient");
    }
}
