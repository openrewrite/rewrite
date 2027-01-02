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
package org.openrewrite.gradle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.SourceFile;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;

import java.util.List;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.settingsGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.matchesRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.notComparedWithRealGradle;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.test.SourceSpecs.text;

/**
 * The expected lockfiles are what Gradle 9.9.4 writes with {@code --update-locks}.
 */
class DependencyLockingTest implements RewriteTest {
    private static final String CLASSPATHS = "compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath";

    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .afterRecipe(matchesRealGradle())
          .recipe(new UpgradeDependencyVersion("io.netty", "netty-*", "4.1.142.Final", null));
    }

    private static String lockfile(String project, String... modules) {
        StringBuilder lockfile = new StringBuilder(
          "# This is a Gradle generated file for dependency locking.\n" +
          "# Manual edits can break the build and are not advised.\n" +
          "# This file is expected to be part of source control.\n" +
          "# To regenerate this file, run: ./gradlew " + project + ":dependencies --write-locks\n");
        for (String module : modules) {
            lockfile.append(module).append('=').append(CLASSPATHS).append('\n');
        }
        return lockfile.append("empty=annotationProcessor,testAnnotationProcessor\n").toString();
    }

    private static String[] netty(String version) {
        return new String[]{
          "io.netty:netty-buffer:" + version,
          "io.netty:netty-codec:" + version,
          "io.netty:netty-common:" + version,
          "io.netty:netty-handler:" + version,
          "io.netty:netty-resolver:" + version,
          "io.netty:netty-transport-native-unix-common:" + version,
          "io.netty:netty-transport:" + version
        };
    }

    private static SourceSpecs nettyLockfile(String path, String project) {
        return text(lockfile(project, netty("4.1.130.Final")), lockfile(project, netty("4.1.142.Final")),
          spec -> spec.path(path).noTrim());
    }

    private static SourceSpecs nettyBuild() {
        return buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation 'io.netty:netty-handler:4.1.130.Final'
            }
            """,
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation 'io.netty:netty-handler:4.1.142.Final'
            }
            """
        );
    }

    @DocumentExample
    @Test
    void transitiveDependenciesMoveToo() {
        rewriteRun(
          nettyBuild(),
          nettyLockfile("gradle.lockfile", "")
        );
    }

    @Test
    void lockfileVisitedBeforeBuildFile() {
        rewriteRun(
          nettyLockfile("gradle.lockfile", ""),
          nettyBuild()
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void versionInGradleProperties(boolean lockfileFirst) {
        SourceSpecs build = buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation "io.netty:netty-handler:${nettyVersion}"
            }
            """
        );
        SourceSpecs properties = properties("nettyVersion=4.1.130.Final", "nettyVersion=4.1.142.Final",
          spec -> spec.path("gradle.properties"));
        SourceSpecs lockfile = nettyLockfile("gradle.lockfile", "");
        rewriteRun(lockfileFirst ? new SourceSpecs[]{lockfile, build, properties} : new SourceSpecs[]{build, properties, lockfile});
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void projectDependingOnAnEditedOne(boolean lockfilesFirst) {
        SourceSpecs settings = settingsGradle(
          """
            rootProject.name = 'r'
            include 'lib', 'app'
            """
        );
        SourceSpecs lib = buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                api 'io.netty:netty-handler:4.1.130.Final'
            }
            """,
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                api 'io.netty:netty-handler:4.1.142.Final'
            }
            """,
          spec -> spec.path("lib/build.gradle")
        );
        SourceSpecs app = buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation project(':lib')
            }
            """,
          spec -> spec.path("app/build.gradle")
        );
        SourceSpecs libLock = nettyLockfile("lib/gradle.lockfile", ":lib");
        SourceSpecs appLock = nettyLockfile("app/gradle.lockfile", ":app");
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .beforeRecipe(notComparedWithRealGradle("A project's marker doesn't follow upgrades in the projects it depends on")),
          lockfilesFirst ? new SourceSpecs[]{appLock, libLock, settings, app, lib} :
          new SourceSpecs[]{settings, lib, app, libLock, appLock});
    }

    @Test
    void unrelatedLockedVersionsStay() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .beforeRecipe(notComparedWithRealGradle("A marker resolves again without its project's lockfile")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'commons-io:commons-io:2.+'
                  implementation 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'commons-io:commons-io:2.+'
                  implementation 'io.netty:netty-common:4.1.142.Final'
              }
              """
          ),
          text(
            lockfile("", "commons-io:commons-io:2.11.0", "io.netty:netty-common:4.1.130.Final"),
            lockfile("", "commons-io:commons-io:2.11.0", "io.netty:netty-common:4.1.142.Final"),
            spec -> spec.path("gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void ignoredDependenciesStayOut() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
                  ignoredDependencies.add('io.netty:netty-common')
              }
              dependencies {
                  implementation 'io.netty:netty-resolver:4.1.130.Final'
                  implementation 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
                  ignoredDependencies.add('io.netty:netty-common')
              }
              dependencies {
                  implementation 'io.netty:netty-resolver:4.1.142.Final'
                  implementation 'io.netty:netty-common:4.1.142.Final'
              }
              """
          ),
          text(
            lockfile("", "io.netty:netty-resolver:4.1.130.Final"),
            lockfile("", "io.netty:netty-resolver:4.1.142.Final"),
            spec -> spec.path("gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void eachRecipeUpdatesTheLockfile() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("io.netty", "netty-resolver", "4.1.142.Final", null),
            new UpgradeDependencyVersion("org.slf4j", "slf4j-api", "2.0.9", null)
          ),
          text(
            lockfile("", "io.netty:netty-common:4.1.130.Final", "io.netty:netty-resolver:4.1.130.Final", "org.slf4j:slf4j-api:2.0.7"),
            lockfile("", "io.netty:netty-common:4.1.142.Final", "io.netty:netty-resolver:4.1.142.Final", "org.slf4j:slf4j-api:2.0.9"),
            spec -> spec.path("gradle.lockfile").noTrim()
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'io.netty:netty-resolver:4.1.130.Final'
                  implementation 'org.slf4j:slf4j-api:2.0.7'
              }
              """,
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'io.netty:netty-resolver:4.1.142.Final'
                  implementation 'org.slf4j:slf4j-api:2.0.9'
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyInModulesThatThePreconditionsApplyTo(boolean lockfilesFirst) {
        String upgradeWhereSlf4jIsUsed = """
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.UpgradeWhereUsed
          displayName: Upgrade where used
          description: Upgrade where used.
          recipeList:
            - org.openrewrite.gradle.UpgradeDependencyVersion:
                groupId: org.slf4j
                artifactId: slf4j-api
                newVersion: 2.0.9
            - org.example.UpgradeNetty
          ---
          type: specs.openrewrite.org/v1beta/recipe
          name: org.example.UpgradeNetty
          displayName: Upgrade Netty where SLF4J is used
          description: Upgrade Netty where SLF4J is used.
          preconditions:
            - org.openrewrite.gradle.search.ModuleHasDependency:
                groupIdPattern: org.slf4j
                artifactIdPattern: slf4j-api
          recipeList:
            - org.openrewrite.gradle.UpgradeDependencyVersion:
                groupId: io.netty
                artifactId: netty-*
                newVersion: 4.1.142.Final
          """;
        SourceSpecs settings = settingsGradle("include 'a', 'b'");
        SourceSpecs properties = properties("nettyVersion=4.1.130.Final", spec -> spec.path("gradle.properties"));
        SourceSpecs a = mavenProject("a", buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation "io.netty:netty-common:${nettyVersion}"
                implementation 'org.slf4j:slf4j-api:2.0.7'
            }
            """,
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation "io.netty:netty-common:4.1.142.Final"
                implementation 'org.slf4j:slf4j-api:2.0.9'
            }
            """
        ));
        SourceSpecs b = mavenProject("b", buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation "io.netty:netty-common:${nettyVersion}"
            }
            """
        ));
        // Without the marker of a project, as the preconditions see it
        SourceSpecs aLock = text(
          lockfile(":a", "io.netty:netty-common:4.1.130.Final", "org.slf4j:slf4j-api:2.0.7"),
          lockfile(":a", "io.netty:netty-common:4.1.142.Final", "org.slf4j:slf4j-api:2.0.9"),
          spec -> spec.path("a/gradle.lockfile").noTrim());
        SourceSpecs bLock = text(lockfile(":b", "io.netty:netty-common:4.1.130.Final"), spec -> spec.path("b/gradle.lockfile").noTrim());
        rewriteRun(
          spec -> spec.recipeFromYaml(upgradeWhereSlf4jIsUsed, "org.example.UpgradeWhereUsed"),
          lockfilesFirst ? new SourceSpecs[]{aLock, bLock, settings, properties, a, b} :
          new SourceSpecs[]{settings, properties, a, b, aLock, bLock});
    }

    @Test
    void testFixturesOfAnotherProject() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("io.netty", "netty-common", "4.1.142.Final", null))
            .beforeRecipe(withToolingApi())
            .beforeRecipe(notComparedWithRealGradle("A project's marker doesn't follow upgrades in the projects it depends on")),
          settingsGradle("include 'lib', 'app'"),
          buildGradle(
            """
              plugins {
                  id 'java-library'
                  id 'java-test-fixtures'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  api 'org.slf4j:slf4j-api:2.0.7'
                  testFixturesApi 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              plugins {
                  id 'java-library'
                  id 'java-test-fixtures'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  api 'org.slf4j:slf4j-api:2.0.7'
                  testFixturesApi 'io.netty:netty-common:4.1.142.Final'
              }
              """,
            spec -> spec.path("lib/build.gradle")
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation project(':lib')
                  testImplementation testFixtures(project(':lib'))
              }
              """,
            spec -> spec.path("app/build.gradle")
          ),
          text(
            fixturesLockfile("4.1.130.Final"),
            fixturesLockfile("4.1.142.Final"),
            spec -> spec.path("lib/gradle.lockfile").noTrim()
          ),
          text(
            fixturesUserLockfile("4.1.130.Final"),
            fixturesUserLockfile("4.1.142.Final"),
            spec -> spec.path("app/gradle.lockfile").noTrim()
          )
        );
    }

    private static String fixturesLockfile(String nettyVersion) {
        return """
          # This is a Gradle generated file for dependency locking.
          io.netty:netty-common:%s=testCompileClasspath,testFixturesCompileClasspath,testFixturesRuntimeClasspath,testRuntimeClasspath
          org.slf4j:slf4j-api:2.0.7=compileClasspath,runtimeClasspath,testCompileClasspath,testFixturesCompileClasspath,testFixturesRuntimeClasspath,testRuntimeClasspath
          empty=annotationProcessor,testAnnotationProcessor,testFixturesAnnotationProcessor
          """.formatted(nettyVersion);
    }

    private static String fixturesUserLockfile(String nettyVersion) {
        return """
          # This is a Gradle generated file for dependency locking.
          io.netty:netty-common:%s=testCompileClasspath,testRuntimeClasspath
          org.slf4j:slf4j-api:2.0.7=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath
          empty=annotationProcessor,testAnnotationProcessor
          """.formatted(nettyVersion);
    }

    @Test
    void lockfileThatIsNotOfTheBuild() {
        rewriteRun(
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              /*~~(The lockfile can't be updated, so the dependencies were not changed: it differs from what the build resolves to, such as in org.slf4j:slf4j-api:2.0.7=compileClasspath,runtimeClasspath,testCompileClasspath,testRuntimeClasspath)~~>*/plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'io.netty:netty-common:4.1.130.Final'
              }
              """
          ),
          text(
            lockfile("", "io.netty:netty-common:4.1.130.Final", "org.slf4j:slf4j-api:2.0.7"),
            spec -> spec.path("gradle.lockfile").noTrim()
          )
        );
    }

    @Test
    void coverageReportAggregatedFromOtherProjects() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .beforeRecipe(notComparedWithRealGradle("A project's marker doesn't follow upgrades in the projects it depends on")),
          settingsGradle("include 'lib'"),
          buildGradle(
            """
              plugins {
                  id 'java-library'
                  id 'jacoco-report-aggregation'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  jacocoAggregation project(':lib')
              }
              """
          ),
          buildGradle(
            """
              plugins {
                  id 'java-library'
                  id 'jacoco'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              plugins {
                  id 'java-library'
                  id 'jacoco'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation 'io.netty:netty-common:4.1.142.Final'
              }
              """,
            spec -> spec.path("lib/build.gradle")
          ),
          text(
            aggregated("4.1.130.Final"),
            aggregated("4.1.142.Final"),
            spec -> spec.path("gradle.lockfile").noTrim()
          )
        );
    }

    private static String aggregated(String version) {
        return """
          # This is a Gradle generated file for dependency locking.
          # Manual edits can break the build and are not advised.
          # This file is expected to be part of source control.
          io.netty:netty-common:%s=aggregateCodeCoverageReportResults
          empty=annotationProcessor,compileClasspath,runtimeClasspath,testAnnotationProcessor,testCompileClasspath,testRuntimeClasspath
          """.formatted(version);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void leavesABuildWhoseLockfileCannotBeUpdated(boolean lockfileFirst) {
        SourceSpecs settings = settingsGradle("include 'lib', 'app'");
        // Without its marker, this is a build file that wasn't parsed
        SourceSpecs lib = buildGradle(
          """
            plugins {
                id 'java-library'
            }
            """,
          spec -> spec.path("lib/build.gradle")
        );
        SourceSpecs app = buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation project(':lib')
                implementation 'io.netty:netty-common:4.1.130.Final'
            }
            """,
          """
            /*~~(The lockfile can't be updated, so the dependencies were not changed: The build file of :lib was not parsed)~~>*/plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencyLocking {
                lockAllConfigurations()
            }
            dependencies {
                implementation project(':lib')
                implementation 'io.netty:netty-common:4.1.130.Final'
            }
            """,
          spec -> spec.path("app/build.gradle")
        );
        SourceSpecs lock = text(lockfile(":app", "io.netty:netty-common:4.1.130.Final"), spec -> spec.path("app/gradle.lockfile").noTrim());
        // In the same build, and not locked
        SourceSpecs other = buildGradle(
          """
            plugins {
                id 'java-library'
            }
            repositories {
                mavenCentral()
            }
            dependencies {
                implementation 'io.netty:netty-common:4.1.130.Final'
            }
            """
        );
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .beforeRecipe(DependencyLockingTest::withoutLibMarker)
            .beforeRecipe(notComparedWithRealGradle("The build is left as it was")),
          lockfileFirst ? new SourceSpecs[]{lock, settings, lib, app, other} : new SourceSpecs[]{settings, other, lib, app, lock});
    }

    @Test
    void warnsWhenAnotherRecipeChangedTheDependencies() {
        RemoveDependency remove = new RemoveDependency("commons-io", "commons-io", null);
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipes(
              // Like a custom recipe, which doesn't update lockfiles
              RewriteTest.toRecipe(() -> remove.getVisitor(remove.getInitialValue(new InMemoryExecutionContext()))),
              new UpgradeDependencyVersion("io.netty", "*", "4.1.142.Final", null))
            .beforeRecipe(notComparedWithRealGradle("The lockfile still has what was removed")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'commons-io:commons-io:2.11.0'
                  implementation 'io.netty:netty-common:4.1.130.Final'
              }
              """,
            """
              /*~~(The lockfile was not updated for every change to the dependencies. Run Gradle with --write-locks.)~~>*/plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencyLocking {
                  lockAllConfigurations()
              }
              dependencies {
                  implementation 'io.netty:netty-common:4.1.142.Final'
              }
              """
          ),
          text(
            lockfile("", "commons-io:commons-io:2.11.0", "io.netty:netty-common:4.1.130.Final"),
            lockfile("", "commons-io:commons-io:2.11.0", "io.netty:netty-common:4.1.142.Final"),
            spec -> spec.path("gradle.lockfile").noTrim()
          )
        );
    }

    private static void withoutLibMarker(List<SourceFile> sourceFiles) {
        sourceFiles.replaceAll(s -> s.getSourcePath().startsWith("lib") ?
          s.withMarkers(s.getMarkers().removeByType(GradleProject.class)) : s);
    }
}
