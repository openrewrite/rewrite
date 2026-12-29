/*
 * Copyright 2024 the original author or authors.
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
package org.openrewrite.gradle.trait;

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.DocumentExample;
import org.openrewrite.gradle.ExcludeDependency;
import org.openrewrite.marker.SearchResult;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;

import static org.openrewrite.gradle.Assertions.buildGradle;
import static org.openrewrite.gradle.Assertions.buildGradleKts;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;

class GradleDependencyTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec
          .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().asVisitor(dep ->
            SearchResult.found(dep.getTree(), dep.getResolvedDependency().getGav().toString()))));
    }

    @DocumentExample
    @Test
    void literal() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.google.guava:guava:28.2-jre"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/implementation "com.google.guava:guava:28.2-jre"
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      //"api",
      "implementation",
      "compileOnly",
      "runtimeOnly",
      "testImplementation",
      "testCompileOnly",
      "testRuntimeOnly",
    })
    void methods(String method) {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  %s "com.google.guava:guava:28.2-jre"
              }
              """.formatted(method),
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/%s "com.google.guava:guava:28.2-jre"
              }
              """.formatted(method)
          )
        );
    }

    @Disabled("Need additional plugins to test these methods")
    @ParameterizedTest
    @ValueSource(strings = {
      // Android
      "debugImplementation",
      "releaseImplementation",
      "androidTestImplementation",
      "featureImplementation",
      // Kotlin
      "annotationProcessor",
      "kapt",
      "ksp"
    })
    void methodsFromPlugins(String method) {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  %s "com.google.guava:guava:28.2-jre"
              }
              """.formatted(method),
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/%s "com.google.guava:guava:28.2-jre"
              }
              """.formatted(method)
          )
        );
    }

    @Disabled("Requires at most Java 15")
    @ParameterizedTest
    @ValueSource(strings = {
      "compile", // deprecated
      "runtime", // deprecated
      "testCompile", // deprecated
      "testRuntime" // deprecated
    })
    void decprecatedMethods(String method) {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi("6.9.4")),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  %s "com.google.guava:guava:28.2-jre"
              }
              """.formatted(method),
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/%s "com.google.guava:guava:28.2-jre"
              }
              """.formatted(method)
          )
        );
    }

    @Test
    void resolvedDependencyWithTransitivesAfterReResolution() {
        rewriteRun(
          spec -> spec
            .beforeRecipe(withToolingApi())
            .recipes(
              new ExcludeDependency("commons-logging", "commons-logging", null),
              // marks once, as a later cycle sees the cached transitives through getResolvedDependency() too
              RewriteTest.toRecipe(() -> new GradleDependency.Matcher().asVisitor(dep ->
                dep.getTree().getMarkers().findFirst(SearchResult.class).isPresent() ? dep.getTree() :
                SearchResult.found(dep.getTree(), String.format("shallow: %s, with transitives: %s",
                  dep.getResolvedDependency().findDependency("commons-codec", "commons-codec") != null,
                  dep.getResolvedDependencyWithTransitives().findDependency("commons-codec", "commons-codec") != null))))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "org.apache.httpcomponents:httpclient:4.5.13"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(shallow: true, with transitives: true)~~>*/implementation("org.apache.httpcomponents:httpclient:4.5.13") {
                      exclude group: 'commons-logging', module: 'commons-logging'
                  }
              }
              """
          )
        );
    }

    @Test
    void groovyString() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "com.google.guava:guava:${version}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/implementation "com.google.guava:guava:${version}"
              }
              """
          )
        );
    }

    @Test
    void groovyMapEntry() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation group: "com.google.guava", name: "guava", version: "28.2-jre"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/implementation group: "com.google.guava", name: "guava", version: "28.2-jre"
              }
              """
          )
        );
    }

    @Test
    void versionVariableOfMapNotationInAnyPosition() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().asVisitor(dep ->
              SearchResult.found(dep.getTree(), dep.getVersionVariable())))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = "28.2-jre"
                  failureaccessVersion = "1.0.1"
              }

              dependencies {
                  implementation version: guavaVersion, group: "com.google.guava", name: "guava"
                  implementation([group: "com.google.guava", name: "failureaccess", version: failureaccessVersion])
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              ext {
                  guavaVersion = "28.2-jre"
                  failureaccessVersion = "1.0.1"
              }

              dependencies {
                  /*~~(guavaVersion)~~>*/implementation version: guavaVersion, group: "com.google.guava", name: "guava"
                  /*~~(failureaccessVersion)~~>*/implementation([group: "com.google.guava", name: "failureaccess", version: failureaccessVersion])
              }
              """
          )
        );
    }

    @Test
    void platform() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(platform("com.google.guava:guava:28.2-jre"))
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/implementation(platform("com.google.guava:guava:28.2-jre"))
              }
              """
          )
        );
    }

    @Test
    void enforcedPlatform() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(enforcedPlatform("com.google.guava:guava:28.2-jre"))
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/implementation(enforcedPlatform("com.google.guava:guava:28.2-jre"))
              }
              """
          )
        );
    }

    @Test
    void multiComponentLiterals() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava", "guava", "28.2-jre")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:28.2-jre)~~>*/implementation("com.google.guava", "guava", "28.2-jre")
              }
              """
          )
        );
    }

    @Test
    void withDeclaredGroupIdPreservesGString() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredGroupId("org.example").getTree()))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "com.google.guava:guava:${version}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "org.example:guava:${version}"
              }
              """
          )
        );
    }

    @Test
    void withDeclaredArtifactIdPreservesGString() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredArtifactId("banana").getTree()))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "com.google.guava:guava:${version}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "com.google.guava:banana:${version}"
              }
              """
          )
        );
    }

    @Test
    void withDeclaredVersionCollapsesGString() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredVersion("29.0-jre").getTree()))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "com.google.guava:guava:${version}"
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation "com.google.guava:guava:29.0-jre"
              }
              """
          )
        );
    }

    @Test
    void withDeclaredGroupIdPreservesKotlinStringTemplate() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredGroupId("org.example").getTree()))),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("com.google.guava:guava:${version}")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("org.example:guava:${version}")
              }
              """
          )
        );
    }

    @Test
    void withDeclaredArtifactIdPreservesKotlinStringTemplate() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredArtifactId("banana").getTree()))),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("com.google.guava:guava:${version}")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("com.google.guava:banana:${version}")
              }
              """
          )
        );
    }

    @Test
    void withDeclaredVersionCollapsesKotlinStringTemplate() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredVersion("29.0-jre").getTree()))),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("com.google.guava:guava:${version}")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("com.google.guava:guava:29.0-jre")
              }
              """
          )
        );
    }

    @Test
    void withDeclaredCoordinatesKeepTrailingClosureOfGString() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredGroupId("org.example").withDeclaredArtifactId("banana")
                .withDeclaredVersion("29.0-jre").getTree()))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation("com.google.guava:guava:${version}") {
                      exclude group: "com.google.code.findbugs"
                  }
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  def version = "28.2-jre"
                  implementation("org.example:banana:29.0-jre") {
                      exclude group: "com.google.code.findbugs"
                  }
              }
              """
          )
        );
    }

    @Test
    void withDeclaredCoordinatesKeepTrailingLambdaOfKotlinStringTemplate() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredGroupId("org.example").withDeclaredArtifactId("banana")
                .withDeclaredVersion("29.0-jre").getTree()))),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("com.google.guava:guava:${version}") {
                      exclude(group = "com.google.code.findbugs")
                  }
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  val version = "28.2-jre"
                  implementation("org.example:banana:29.0-jre") {
                      exclude(group = "com.google.code.findbugs")
                  }
              }
              """
          )
        );
    }

    @Test
    void withDeclaredVersionAddsMapEntryBeforeTrailingClosure() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredVersion("29.0-jre").getTree()))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group: "com.google.guava", name: "guava") {
                      exclude group: "com.google.code.findbugs"
                  }
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group: "com.google.guava", name: "guava", version: "29.0-jre") {
                      exclude group: "com.google.code.findbugs"
                  }
              }
              """
          )
        );
    }

    @Test
    void withDeclaredVersionAddsNamedArgumentBeforeTrailingLambda() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.withDeclaredVersion("29.0-jre").getTree()))),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group = "com.google.guava", name = "guava") {
                      exclude(group = "com.google.code.findbugs")
                  }
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group = "com.google.guava", name = "guava", version = "29.0-jre") {
                      exclude(group = "com.google.code.findbugs")
                  }
              }
              """
          )
        );
    }

    @Test
    void removeVersionKeepsTrailingClosureOfMapEntries() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("com.google.guava").artifactId("guava")
              .asVisitor(dep -> dep.removeVersion().getTree()))),
          buildGradle(
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group: "com.google.guava", name: "guava", version: "28.2-jre") {
                      exclude group: "com.google.code.findbugs"
                  }
              }
              """,
            """
              plugins {
                  id "java"
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(group: "com.google.guava", name: "guava") {
                      exclude group: "com.google.code.findbugs"
                  }
              }
              """
          )
        );
    }

    @Test
    void multiComponentLiteralsTwoArgs() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi()),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation("com.google.guava", "guava")
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~(com.google.guava:guava:)~~>*/implementation("com.google.guava", "guava")
              }
              """
          )
        );
    }


    /**
     * The Kotlin DSL `kotlin(module)` helper expands to `org.jetbrains.kotlin:kotlin-$module`, so a recipe
     * targeting those coordinates has to reach a declaration that never writes them out.
     */
    @Test
    void kotlinDslHelper() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("org.jetbrains.kotlin").artifactId("kotlin-stdlib")
              .asVisitor(dep -> SearchResult.found(dep.getTree())))),
          buildGradleKts(
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation(kotlin("stdlib"))
              }
              """,
            """
              plugins {
                  `java-library`
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  /*~~>*/implementation(kotlin("stdlib"))
              }
              """
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"@jar", ":classes@jar", ":classes\\$1"})
    void withDeclaredVersionKeepsTextAfterVersion(String afterVersion) {
        String build = """
          plugins { id "java" }
          repositories { mavenCentral() }

          dependencies {
              def guiceVersion = "4.2.3"
              implementation "com.google.inject:guice:%s"
          }
          """;
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .artifactId("guice")
              .asVisitor(dep -> dep.withDeclaredVersion("5.1.0").getTree()))),
          buildGradle(
            build.formatted("${guiceVersion}" + afterVersion),
            build.formatted("5.1.0" + afterVersion)
          )
        );
    }

    @Test
    void withDeclaredVersionKeepsDollarSlashyDelimiters() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .artifactId("guice")
              .asVisitor(dep -> dep.withDeclaredVersion("5.1.0").getTree()))),
          buildGradle(
            """
              plugins { id "java" }
              repositories { mavenCentral() }

              dependencies {
                  def guiceVersion = "4.2.3"
                  implementation $/com.google.inject:guice:${guiceVersion}/$
              }
              """,
            """
              plugins { id "java" }
              repositories { mavenCentral() }

              dependencies {
                  def guiceVersion = "4.2.3"
                  implementation $/com.google.inject:guice:5.1.0/$
              }
              """
          )
        );
    }

    @Test
    void withDeclaredVersionLeavesInterpolatedArtifactId() {
        rewriteRun(
          spec -> spec.beforeRecipe(withToolingApi())
            .recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher()
              .groupId("org.typelevel")
              .asVisitor(dep -> dep.withDeclaredVersion("2.10.0").getTree()))),
          buildGradle(
            """
              plugins { id "java" }
              repositories { mavenCentral() }

              dependencies {
                  def scalaVersion = "2.13"
                  def catsVersion = "2.9.0"
                  implementation "org.typelevel:cats-core_${scalaVersion}:${catsVersion}"
              }
              """
          )
        );
    }

    @CsvSource(quoteCharacter = '`', delimiter = '|', value = {
      "'com.google.inject:guice:' + v                    | 'g:a:' + v                    | 'com.google.inject:guice:5.1.0'",
      "'com.google.inject:guice:' + v + ':classes@jar'   | 'g:a:' + v + ':classes@jar'   | 'com.google.inject:guice:5.1.0:classes@jar'",
      "'com.google.inject:guice:' + v + '-jre:classes'   | 'g:a:' + v + '-jre:classes'   | 'com.google.inject:guice:5.1.0:classes'",
      "'com.google.inject:guice:' + v + ':' + v          | 'g:a:' + v + ':' + v          | 'com.google.inject:guice:5.1.0:' + v",
      "'com.google.inject:guice:4.2.3:' + v              | 'g:a:4.2.3:' + v              | 'com.google.inject:guice:5.1.0:' + v",
      "platform('com.google.inject:guice:' + v)          | platform('g:a:' + v)          | platform('com.google.inject:guice:5.1.0')",
      "('com.google.inject:guice:' + v) { force = true } | ('g:a:' + v) { force = true } | ('com.google.inject:guice:5.1.0') { force = true }"
    })
    @ParameterizedTest
    void withDeclaredCoordinatesOfConcatenation(String notation, String withGroupAndArtifact, String withVersion) {
        String build = """
          plugins { id "java" }

          dependencies {
              def v = "4.2.3"
              implementation %s
          }
          """;
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().artifactId("guice")
            .asVisitor(dep -> dep.withDeclaredGroupId("g").withDeclaredArtifactId("a").getTree()))),
          buildGradle(build.formatted(notation), build.formatted(withGroupAndArtifact))
        );
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().artifactId("guice")
            .asVisitor(dep -> dep.withDeclaredVersion("5.1.0").getTree()))),
          buildGradle(build.formatted(notation), build.formatted(withVersion))
        );
    }

    @Test
    void withDeclaredCoordinatesLeavesConcatenatedArtifactId() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().groupId("org.typelevel")
            .asVisitor(dep -> dep.withDeclaredGroupId("g").withDeclaredArtifactId("a").withDeclaredVersion("2.10.0").getTree()))),
          buildGradle(
            """
              plugins { id "java" }

              dependencies {
                  def scalaVersion = "2.13"
                  implementation 'org.typelevel:cats-core_' + scalaVersion + ':2.9.0'
              }
              """
          )
        );
    }

    @Test
    void withDeclaredCoordinatesOfKotlinConcatenation() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().artifactId("guice")
            .asVisitor(dep -> dep.withDeclaredGroupId("g").withDeclaredVersion("5.1.0").getTree()))),
          buildGradleKts(
            """
              plugins { `java-library` }

              dependencies {
                  val v = "4.2.3"
                  implementation("com.google.inject:guice:" + v + ":classes")
                  implementation(platform("com.google.inject:guice:" + v))
              }
              """,
            """
              plugins { `java-library` }

              dependencies {
                  val v = "4.2.3"
                  implementation("g:guice:5.1.0:classes")
                  implementation(platform("g:guice:5.1.0"))
              }
              """
          )
        );
    }

    @CsvSource(quoteCharacter = '`', delimiter = '|', value = {
      "'com.google.inject:guice:' + v                  | v",
      "'com.google.inject:guice:' + rootProject.ext.v  | rootProject.ext.v",
      "'com.google.inject:guice:' + property('v')      | v",
      "'com.google.inject:guice:' + properties['v']    | v",
      "'com.google.inject:guice' + v                   | null",
      "'com.google.inject:guice:4.2.3:' + v            | null",
      "'com.google.inject:guice:' + v + ':classes'     | null"
    })
    @ParameterizedTest
    void versionVariableOfConcatenation(String notation, String variable) {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().artifactId("guice").asVisitor(dep ->
            SearchResult.found(dep.getTree(), String.valueOf(dep.getVersionVariable()))))),
          buildGradle(
            """
              plugins { id "java" }

              dependencies {
                  implementation %s
              }
              """.formatted(notation),
            """
              plugins { id "java" }

              dependencies {
                  /*~~(%s)~~>*/implementation %s
              }
              """.formatted(variable, notation)
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
      "'com.google.inject:guice:' + \"${v}:classes\"",
      "'com.google.inject:guice:' + (v + ':classes')"
    })
    void withDeclaredVersionKeepsClassifierWithinOperand(String notation) {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().artifactId("guice")
            .asVisitor(dep -> dep.withDeclaredVersion("5.1.0").getTree()))),
          buildGradle(
            """
              plugins { id "java" }

              dependencies {
                  def v = "4.2.3"
                  implementation %s
              }
              """.formatted(notation)
          )
        );
    }

    @Test
    void withDeclaredCoordinatesLeavesConcatenatedArtifactId() {
        rewriteRun(
          spec -> spec.recipe(RewriteTest.toRecipe(() -> new GradleDependency.Matcher().artifactId("guice")
            .asVisitor(dep -> dep.withDeclaredGroupId("g").withDeclaredArtifactId("a").getTree()))),
          buildGradle(
            """
              plugins { id "java" }

              dependencies {
                  def suffix = "-bom"
                  implementation 'com.google.inject:guice' + suffix + ':5.1.0'
              }
              """
          )
        );
    }
}
