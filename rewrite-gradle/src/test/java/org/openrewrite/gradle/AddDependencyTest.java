/*
 * Copyright 2022 the original author or authors.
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

import org.intellij.lang.annotations.Language;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.Issue;
import org.openrewrite.gradle.marker.GradleDependencyConfiguration;
import org.openrewrite.gradle.marker.GradleProject;
import org.openrewrite.java.JavaParser;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.TypeValidation;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.gradle.Assertions.*;
import static org.openrewrite.gradle.toolingapi.Assertions.withToolingApi;
import static org.openrewrite.groovy.Assertions.groovy;
import static org.openrewrite.groovy.Assertions.srcMainGroovy;
import static org.openrewrite.java.Assertions.*;
import static org.openrewrite.properties.Assertions.properties;
import static org.openrewrite.toml.Assertions.toml;

@SuppressWarnings("GroovyUnusedAssignment")
class AddDependencyTest implements RewriteTest {
    @Override
    public void defaults(RecipeSpec spec) {
        spec.beforeRecipe(withToolingApi())
          .parser(JavaParser.fromJavaVersion().classpath(
            "junit-jupiter-api",
            "guava",
            "jackson-databind",
            "jackson-core",
            "lombok"));
    }

    @Language("java")
    private final String usingGuavaIntMath = """
            import com.google.common.math.IntMath;
            public class A {
                boolean getMap() {
                    return IntMath.isPrime(5);
                }
            }
      """;

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void onlyIfUsingTestScope(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing)),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void onlyIfUsingTestScopeWithMainSource(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing)),
          mavenProject("project",
            srcMainJava(
              java(
                """
                  public class Main {
                  }
                  """
              )
            ),
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void onlyIfUsingSmokeTestScope(String onlyIfUsing) {
        var addDep = new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, onlyIfUsing, null, null, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
          mavenProject("project",
            srcSmokeTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "test"
                    }
                }
                """,
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "test"
                    }
                }

                dependencies {
                    smokeTestImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void onlyIfUsingCompileScope(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing)),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            ),
            settingsGradle(
              """
                rootProject.name = "project"
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void onlyIfUsingMultipleScopes(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing))
            .typeValidationOptions(TypeValidation.all()
              .classDeclarations(false).identifiers(false).methodDeclarations(false)),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void usedInMultipleSourceSetsUsingExplicitSourceSet(String onlyIfUsing) {
        var addDep = new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, onlyIfUsing, null, null, null, Boolean.TRUE);
        rewriteRun(
          spec -> spec.recipe(addDep)
            .typeValidationOptions(TypeValidation.all()
              .classDeclarations(false).identifiers(false).methodDeclarations(false)),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            srcSmokeTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "test"
                    }
                }
                """,
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "test"
                    }
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void usedInTransitiveSourceSet() {
        var addDep = new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, "com.google.common.math.IntMath", null, null, null, Boolean.TRUE);
        rewriteRun(
          spec -> spec.recipe(addDep)
            .typeValidationOptions(TypeValidation.all()
              .classDeclarations(false).identifiers(false).methodDeclarations(false)),
          mavenProject("project",
            srcSmokeTestJava(
              java(usingGuavaIntMath)
            ),
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "test"
                    }
                }
                """,
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "test"
                    }
                }

                dependencies {
                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyIfNotUsedInATransitive() {
        var addDep = new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, "com.google.common.math.IntMath", null, null, null, Boolean.TRUE);
        rewriteRun(
          spec -> spec.recipe(addDep)
            .typeValidationOptions(TypeValidation.all()
              .classDeclarations(false).identifiers(false).methodDeclarations(false)),
          mavenProject("project",
            srcSmokeTestJava(
              java(usingGuavaIntMath)
            ),
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "main"
                    }
                }
                """,
              """
                plugins {
                    id "java-library"
                    id "com.netflix.nebula.facet" version "10.1.3"
                }

                repositories {
                    mavenCentral()
                }

                facets {
                    smokeTest {
                        parentSourceSet = "main"
                    }
                }

                dependencies {
                    smokeTestImplementation "com.google.guava:guava:29.0-jre"

                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyWithClassifier() {
        var addDep = new AddDependency("io.netty", "netty-tcnative-boringssl-static", "2.0.54.Final", null, "implementation", "com.google.common.math.IntMath", "linux-x86_64", null, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "io.netty:netty-tcnative-boringssl-static:2.0.54.Final:linux-x86_64"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyWithoutVersion() {
        var addDep = new AddDependency("io.netty", "netty-tcnative-boringssl-static", null, null, "implementation", "com.google.common.math.IntMath", null, null, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "io.netty:netty-tcnative-boringssl-static"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyWithoutVersionWithClassifier() {
        // Without a version, classifier must not be present in the result
        var addDep = new AddDependency("io.netty", "netty-tcnative-boringssl-static", null, null, "implementation", "com.google.common.math.IntMath", "linux-x86_64", null, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "io.netty:netty-tcnative-boringssl-static"
                }
                """
            )
          )
        );
    }


    @Test
    void notUsingType() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.collect.ImmutableMap")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              ""
            )
          )
        );
    }

    @Test
    void addInOrder() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "commons-lang:commons-lang:1.0"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                    implementation "commons-lang:commons-lang:1.0"
                }
                """
            )
          )
        );
    }

    @Test
    void addTestDependenciesAfterCompile() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "commons-lang:commons-lang:1.0"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "commons-lang:commons-lang:1.0"

                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void appendAfterLastDependencyWithTrailingComment() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "ch.qos.logback:logback-classic:1.2.11" // pinned for CVE
                    // more to come
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "ch.qos.logback:logback-classic:1.2.11" // pinned for CVE
                    implementation "com.google.guava:guava:29.0-jre"
                    // more to come
                }
                """
            )
          )
        );
    }

    @Test
    void insertAfterDependencyWithTrailingComment() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { // sorted
                    implementation "ch.qos.logback:logback-classic:1.2.11" // pinned for CVE
                    implementation "commons-lang:commons-lang:1.0"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { // sorted
                    implementation "ch.qos.logback:logback-classic:1.2.11" // pinned for CVE
                    implementation "com.google.guava:guava:29.0-jre"
                    implementation "commons-lang:commons-lang:1.0"
                }
                """
            )
          )
        );
    }

    @Test
    void addAfterDependencyWithTrailingCommentKotlin() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradleKts(
              """
                plugins {
                    `java-library`
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation("ch.qos.logback:logback-classic:1.2.11") // pinned for CVE
                    implementation("commons-lang:commons-lang:1.0") /* legacy */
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
                    implementation("ch.qos.logback:logback-classic:1.2.11") // pinned for CVE
                    implementation("commons-lang:commons-lang:1.0") /* legacy */

                    testImplementation("com.google.guava:guava:29.0-jre")
                }
                """
            )
          )
        );
    }

    @Test
    void insertFirstDependencyBelowCommentOnDependenciesLine() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { // sorted
                    implementation "commons-lang:commons-lang:1.0"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { // sorted
                    implementation "com.google.guava:guava:29.0-jre"
                    implementation "commons-lang:commons-lang:1.0"
                }
                """
            )
          )
        );
    }

    @Test
    void addToEmptyDependenciesWithComment() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { // none yet
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { // none yet
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void appendToSingleLineDependenciesWithBlockComment() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { implementation "ch.qos.logback:logback-classic:1.2.11" /* pinned */ }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies { implementation "ch.qos.logback:logback-classic:1.2.11" /* pinned */
                    implementation "com.google.guava:guava:29.0-jre" }
                """
            )
          )
        );
    }

    @Test
    void insertAfterDependencyWithTrailingCommentCrlf() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "ch.qos.logback:logback-classic:1.2.11" // pinned for CVE
                    implementation "commons-lang:commons-lang:1.0"
                }
                """.replace("\n", "\r\n"),
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "ch.qos.logback:logback-classic:1.2.11" // pinned for CVE
                    implementation "com.google.guava:guava:29.0-jre"
                    implementation "commons-lang:commons-lang:1.0"
                }
                """.replace("\n", "\r\n")
            )
          )
        );
    }

    @Test
    void addDependenciesKeepFormatting() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.slf4j:slf4j-api:2.0.7", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "org.openrewrite:rewrite-core:7.40.8"
                    testImplementation "junit:junit:4.12"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "org.openrewrite:rewrite-core:7.40.8"
                    implementation "org.slf4j:slf4j-api:2.0.7"
                    testImplementation "junit:junit:4.12"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyToNewGrouping() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.projectlombok:lombok:1.18.26", "lombok.Value", "annotationProcessor")),
          mavenProject("project",
            srcMainJava(
              java("""
                import lombok.Value;

                @Value
                class A {
                    String b;
                }
                """
              )
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "commons-lang:commons-lang:2.6"

                    testImplementation "junit:junit:4.13"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    annotationProcessor "org.projectlombok:lombok:1.18.26"

                    implementation "commons-lang:commons-lang:2.6"

                    testImplementation "junit:junit:4.13"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependenciesToExistingGrouping() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    testImplementation group: "com.google.guava", name: "guava", version: "29.0-jre"
                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """
            )
          )
        );
    }

    @Test
    void addDependenciesWithoutVersionToExistingGrouping() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    testImplementation group: "com.google.guava", name: "guava"
                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """
            )
          )
        );
    }

    @Test
    void addDependenciesWithClassifierToExistingGrouping() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre:test", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    testImplementation group: "com.google.guava", name: "guava", version: "29.0-jre", classifier: "test"
                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """
            )
          )
        );
    }

    @Test
    void addDependenciesWithoutVersionWithClassifierToExistingGrouping() {
        var addDep = new AddDependency("io.netty", "netty-tcnative-boringssl-static", null, null, "testImplementation", "com.google.common.math.IntMath", "linux-x86_64", null, null, null);
        rewriteRun(
          spec -> spec.recipe(addDep),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    testImplementation group: "io.netty", name: "netty-tcnative-boringssl-static", classifier: "linux-x86_64"
                    def junitVersion = "4.12"
                    testImplementation group: "junit", name: "junit", version: junitVersion
                }
                """
            )
          )
        );
    }

    @Test
    void matchesDependencyDeclarationStyle() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation group: "commons-lang", name: "commons-lang", version: "1.0"

                    testImplementation group: "com.google.guava", name: "guava", version: "29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyUpgradesVersionWhenExistingDependencyHasLowerVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:28.0-jre"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyDoesNotDowngradeExistingDependency() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:28.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyNoChangeWhenExistingDependencyAtSameVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyUpgradesExistingOnSiblingConfiguration() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "api")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:28.0-jre"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyToMainWhenSiblingOnlyFeedsTestClasspaths() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"

                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyToMainWhenSiblingOnlyFeedsCompileClasspath() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    compileOnly "com.google.guava:guava:29.0-jre"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    compileOnly "com.google.guava:guava:29.0-jre"

                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void transitiveDependencyIsDeclaredUnlessAcceptTransitive() {
        @Language("groovy")
        String before = """
          plugins {
              id 'java-library'
          }

          repositories {
              mavenCentral()
          }

          dependencies {
              implementation "com.fasterxml.jackson.core:jackson-databind:2.12.0"
          }
          """;
        rewriteRun(
          spec -> spec.recipe(new AddDependency("com.fasterxml.jackson.core", "jackson-core", "2.12.0", null,
            "implementation", null, null, null, null, null)),
          buildGradle(
            before,
            """
              plugins {
                  id 'java-library'
              }

              repositories {
                  mavenCentral()
              }

              dependencies {
                  implementation "com.fasterxml.jackson.core:jackson-core:2.12.0"
                  implementation "com.fasterxml.jackson.core:jackson-databind:2.12.0"
              }
              """
          )
        );
        rewriteRun(
          spec -> spec.recipe(new AddDependency("com.fasterxml.jackson.core", "jackson-core", "2.12.0", null,
            "implementation", null, null, null, null, true)),
          buildGradle(before)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"api", "compileOnly"})
    void addDependencyToConfiguration(String configuration) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.fasterxml.jackson.core:jackson-core:2.12.0", "com.fasterxml.jackson.core.*", configuration)),
          mavenProject("project",
            srcMainJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    %s "com.fasterxml.jackson.core:jackson-core:2.12.0"
                }
                """.formatted(configuration)
            )
          )
        );
    }

    @Test
    void configurationDependencyNotAddedWhenTypeOnlyInMainSources() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.fasterxml.jackson.core:jackson-core:2.12.0", "com.fasterxml.jackson.core.*", "testRuntimeOnly")),
          mavenProject("project",
            srcMainJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }
                """
            )
          )
        );
    }

    @Test
    void configurationDependencyAddedWhenTypeInTestSources() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.fasterxml.jackson.core:jackson-core:2.12.0", "com.fasterxml.jackson.core.*", "testImplementation")),
          mavenProject("project",
            srcTestJava(
              java(
                """
                  public class A {
                      com.fasterxml.jackson.core.Versioned v;
                  }
                  """
              )
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.fasterxml.jackson.core:jackson-core:2.12.0"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyUpgradesVersionCatalogEntry() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          settingsGradle(
            """
              include "project1"
              """
          ),
          toml(
            """
              [versions]
              guava = "28.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              """,
            """
              [versions]
              guava = "29.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          mavenProject("project1",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation libs.guava
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyLeavesVersionCatalogEntryWhenNotUsingType() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          settingsGradle(
            """
              include "project1"
              """
          ),
          toml(
            """
              [versions]
              guava = "28.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          mavenProject("project1",
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation libs.guava
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyUpgradesVersionInGradleProperties() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          settingsGradle(
            """
              include "project1"
              """
          ),
          properties(
            "guavaVersion=28.0-jre",
            "guavaVersion=29.0-jre",
            spec -> spec.path("gradle.properties")
          ),
          mavenProject("project1",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:${guavaVersion}"
                }
                """
            )
          )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"${guavaVersion}", "${project.guavaVersion}"})
    void addDependencyUpgradesVersionVariable(String versionRef) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                ext {
                    guavaVersion = '28.0-jre'
                }

                dependencies {
                    implementation "com.google.guava:guava:%s"
                }
                """.formatted(versionRef),
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                ext {
                    guavaVersion = '29.0-jre'
                }

                dependencies {
                    implementation "com.google.guava:guava:%s"
                }
                """.formatted(versionRef)
            )
          )
        );
    }

    @ParameterizedTest
    @CsvSource(value = {"null,com.google.common.math.IntMath", "testImplementation,null", "testImplementation,com.google.common.math.IntMath"}, nullValues = "null")
    void addDependencyLeavesUnrelatedConfigurationAlone(@Nullable String configuration, @Nullable String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing, configuration)),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:28.0-jre"
                    compileOnly "com.google.guava:guava:28.0-jre"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:29.0-jre"
                    compileOnly "com.google.guava:guava:28.0-jre"
                }
                """,
              spec -> spec.afterRecipe(cu -> {
                  GradleProject gp = cu.getMarkers().findFirst(GradleProject.class).orElseThrow();
                  assertThat(gp.getConfiguration("compileOnly").findRequestedDependency("com.google.guava", "guava").getVersion())
                    .isEqualTo("28.0-jre");
                  assertThat(gp.getConfiguration("testImplementation").findRequestedDependency("com.google.guava", "guava").getVersion())
                    .isEqualTo("29.0-jre");
              })
            )
          )
        );
    }

    @Test
    void addDependencyLeavesUnrelatedConfigurationAloneKotlinDsl() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradleKts(
              """
                plugins {
                    `java-library`
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation(group = "com.google.guava", name = "guava", version = "28.0-jre")
                    compileOnly("com.google.guava:guava:28.0-jre")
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
                    testImplementation(group = "com.google.guava", name = "guava", version = "29.0-jre")
                    compileOnly("com.google.guava:guava:28.0-jre")
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyLeavesPropertyOnlyBackingUnrelatedConfiguration() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          settingsGradle(
            """
              include "project1"
              """
          ),
          properties(
            "guavaVersion=28.0-jre",
            spec -> spec.path("gradle.properties")
          ),
          mavenProject("project1",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    compileOnly "com.google.guava:guava:${guavaVersion}"
                    testImplementation "com.google.guava:guava:28.0-jre"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    compileOnly "com.google.guava:guava:${guavaVersion}"
                    testImplementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyUpgradesVariableSharedWithUnrelatedConfiguration() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                ext {
                    guavaVersion = '28.0-jre'
                }

                dependencies {
                    testImplementation "com.google.guava:guava:${guavaVersion}"
                    compileOnly "com.google.guava:guava:${guavaVersion}"
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                ext {
                    guavaVersion = '29.0-jre'
                }

                dependencies {
                    testImplementation "com.google.guava:guava:${guavaVersion}"
                    compileOnly "com.google.guava:guava:${guavaVersion}"
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyLeavesVersionCatalogEntryOnlyBackingUnrelatedConfiguration() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          settingsGradle(
            """
              include "project1"
              """
          ),
          toml(
            """
              [versions]
              guava = "28.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          mavenProject("project1",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:28.0-jre"
                    compileOnly libs.guava
                }
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation "com.google.guava:guava:29.0-jre"
                    compileOnly libs.guava
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyUpgradesVersionCatalogEntrySharedWithUnrelatedConfiguration() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          settingsGradle(
            """
              include "project1"
              """
          ),
          toml(
            """
              [versions]
              guava = "28.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              """,
            """
              [versions]
              guava = "29.0-jre"

              [libraries]
              guava = { module = "com.google.guava:guava", version.ref = "guava" }
              """,
            spec -> spec.path("gradle/libs.versions.toml")
          ),
          mavenProject("project1",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    testImplementation libs.guava
                    compileOnly libs.guava
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyLeavesProjectThatDoesNotNeedIt() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("root",
            buildGradle(
              """
                subprojects {
                    apply plugin: 'java-library'

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        testImplementation "com.google.guava:guava:28.0-jre"
                        compileOnly "com.google.guava:guava:28.0-jre"
                    }
                }
                """,
              """
                subprojects {
                    apply plugin: 'java-library'

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        testImplementation "com.google.guava:guava:29.0-jre"
                        compileOnly "com.google.guava:guava:28.0-jre"
                    }
                }
                """
            ),
            settingsGradle(
              """
                include "project1"
                include "project2"
                """
            ),
            mavenProject("project1",
              srcTestJava(
                java(usingGuavaIntMath)
              ),
              buildGradle(
                """
                  dependencies {
                      testImplementation "com.google.guava:guava:28.0-jre"
                  }
                  """,
                """
                  dependencies {
                      testImplementation "com.google.guava:guava:29.0-jre"
                  }
                  """
              )
            ),
            mavenProject("project2",
              buildGradle(
                """
                  dependencies {
                      testImplementation "com.google.guava:guava:28.0-jre"
                  }
                  """
              )
            )
          )
        );
    }

    @Test
    void addDependencyToProjectWithOtherSourceTypes() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "implementation")),
          mavenProject("root",
            buildGradle(
              ""
            ),
            settingsGradle(
              """
                include "project1"
                include "project2"
                """
            ),
            mavenProject("project1",
              srcMainJava(
                java(usingGuavaIntMath)
              ),
              srcMainResources(properties("micronaut.application.name=foo", s -> s.path("application.properties"))),
              buildGradle(
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }
                  """,
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation "com.google.guava:guava:29.0-jre"
                  }
                  """
              )
            ),
            mavenProject("project2",
              srcMainResources(properties("micronaut.application.name=bar", s -> s.path("application.properties"))),
              buildGradle(
                ""
              )
            )
          )
        );
    }

    @Test
    void addDependencyToProjectsThatNeedIt() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "implementation")),
          mavenProject("root",
            buildGradle(
              ""
            ),
            settingsGradle(
              """
                include "project1"
                include "project2"
                """
            ),
            mavenProject("project1",
              srcMainJava(
                java(usingGuavaIntMath)
              ),
              buildGradle(
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }
                  """,
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation "com.google.guava:guava:29.0-jre"
                  }
                  """
              )
            ),
            mavenProject("project2",
              buildGradle(
                ""
              )
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/6833")
    @Test
    void doesNotAddToProjectNotUsingTypeWhenConfigurationIsExplicit() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "implementation")),
          mavenProject("root",
            buildGradle(
              ""
            ),
            settingsGradle(
              """
                include "project1"
                include "project2"
                """
            ),
            mavenProject("project1",
              srcMainJava(
                java(usingGuavaIntMath)
              ),
              buildGradle(
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }
                  """,
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }

                  dependencies {
                      implementation "com.google.guava:guava:29.0-jre"
                  }
                  """
              )
            ),
            mavenProject("project2",
              srcMainJava(
                java(
                  """
                    public class B {
                        String hello() { return "world"; }
                    }
                    """
                )
              ),
              buildGradle(
                """
                  plugins {
                      id 'java-library'
                  }

                  repositories {
                      mavenCentral()
                  }
                  """
              )
            )
          )
        );
    }

    @Test
    void addDynamicVersionDependency() {
        rewriteRun(
          spec -> spec
            .beforeRecipe(withToolingApi())
            .recipe(addDependency("org.openrewrite:rewrite-core:7.39.X", "java.util.Date", "implementation")),
          mavenProject("project",
            srcMainGroovy(
              groovy(
                """
                  import java.util.*

                  class MyClass {
                      static void main(String[] args) {
                          Date date = new Date()
                          System.out.println("Hello world")
                      }
                  }
                  """
              )
            ),
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "org.openrewrite:rewrite-core:7.39.1"
                }
                """,
              spec -> spec.afterRecipe(after -> {
                  Optional<GradleProject> maybeGp = after.getMarkers().findFirst(GradleProject.class);
                  assertThat(maybeGp).isPresent();
                  GradleProject gp = maybeGp.get();
                  GradleDependencyConfiguration compileClasspath = gp.getConfiguration("compileClasspath");
                  assertThat(compileClasspath).isNotNull();
                  assertThat(
                    compileClasspath.getRequested().stream()
                      .filter(dep -> "org.openrewrite".equals(dep.getGroupId()) && "rewrite-core".equals(dep.getArtifactId()) && "7.39.1".equals(dep.getVersion()))
                      .findAny())
                    .as("GradleProject requested dependencies should have been updated with the new version of rewrite-core")
                    .isPresent();
              })
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3209")
    @Test
    void addDependencyWithVariable() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:${guavaVersion}", "com.google.common.math.IntMath", "implementation")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                def guavaVersion = "29.0-jre"
                """,
              """
                plugins {
                    id 'java-library'
                }

                repositories {
                    mavenCentral()
                }

                def guavaVersion = "29.0-jre"

                dependencies {
                    implementation "com.google.guava:guava:${guavaVersion}"
                }
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/3559")
    @Test
    void defaultConfigurationEscaped() {
        String onlyIfUsing = "com.google.common.math.IntMath";
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing, "default")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    'default' "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Issue("https://github.com/openrewrite/rewrite/issues/4094")
    @Test
    void doNotAddToIncorrectBlocks() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", null)),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.5'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    dependencies {
                        dependency "org.openrewrite:rewrite-core:8.0.0"
                    }
                }
                """,
              """
                plugins {
                    id 'java'
                    id 'io.spring.dependency-management' version '1.1.5'
                }

                repositories {
                    mavenCentral()
                }

                dependencyManagement {
                    dependencies {
                        dependency "org.openrewrite:rewrite-core:8.0.0"
                    }
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addUnconditionally() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.apache.logging.log4j:log4j-core:2.22.1")),
          mavenProject("project",
            buildGradle("""
                plugins {
                   id "java-library"
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    implementation 'org.openrewrite:rewrite-core:8.35.0'
                }
                """,
              """
                plugins {
                   id "java-library"
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    implementation "org.apache.logging.log4j:log4j-core:2.22.1"
                    implementation 'org.openrewrite:rewrite-core:8.35.0'
                }
                """,
              spec -> spec.path("build.gradle")
            ))
        );
    }

    @Test
    void addWithExplicitConfigurationAndNoJavaSources() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "implementation")),
          mavenProject("project",
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void addWithNoTypeFilterAndNoJavaSourcesDefaultsToImplementation() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, null)),
          mavenProject("project",
            buildGradle(
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id 'java'
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Issue("https://github.com/moderneinc/customer-requests/issues/792")
    @Nested
    class AddToJVMTestSuite {
        @Test
        void addToJVMSuite() {
            rewriteRun(
              spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre")),
              mavenProject("project",
                srcMainJava(
                  java(usingGuavaIntMath, sourceSpecs -> sourceSet(sourceSpecs, "integrationTest"))),
                buildGradle(
                  //language=groovy
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        implementation "org.apache.logging.log4j:log4j-core:2.22.1"
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite) {
                            }
                        }
                    }
                    """,
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        implementation "org.apache.logging.log4j:log4j-core:2.22.1"
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite) {
                                dependencies {
                                    implementation "com.google.guava:guava:29.0-jre"
                                }
                            }
                        }
                    }
                    """
                )));
        }

        @Test
        void versionSelectorIsResolvedInJvmTestSuite() {
            rewriteRun(
              spec -> spec.recipe(new AddDependency("com.google.guava", "guava", "29.x", "-jre", null, null, null, null, null, null)),
              mavenProject("project",
                srcMainJava(
                  java(usingGuavaIntMath, sourceSpecs -> sourceSet(sourceSpecs, "integrationTest"))),
                buildGradle(
                  //language=groovy
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite) {
                            }
                        }
                    }
                    """,
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite) {
                                dependencies {
                                    implementation "com.google.guava:guava:29.0-jre"
                                }
                            }
                        }
                    }
                    """
                )));
        }

        @Test
        void actNormalForDefaultTestWithoutSuiteDefinition() {
            rewriteRun(
              spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre")),
              mavenProject("project",
                srcMainJava(
                  java(usingGuavaIntMath, sourceSpecs -> sourceSet(sourceSpecs, "test"))),
                buildGradle(
                  //language=groovy
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        implementation "org.apache.logging.log4j:log4j-core:2.22.1"
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite)
                        }
                    }
                    """,
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        implementation "org.apache.logging.log4j:log4j-core:2.22.1"

                        testImplementation "com.google.guava:guava:29.0-jre"
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite)
                        }
                    }
                    """
                )));
        }

        @CsvSource({
          "integrationTestImplementation,implementation",
          "integrationTestCompileOnly,compileOnly",
          "integrationTestRuntimeOnly,runtimeOnly",
          "integrationTestAnnotationProcessor,annotationProcessor"})
        @ParameterizedTest
        void withExplicitConfiguration(String recipeConfiguration, String gradleConfiguration) {
            rewriteRun(
              spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, recipeConfiguration)),
              mavenProject("project",
                srcMainJava(
                  java(usingGuavaIntMath, sourceSpecs -> sourceSet(sourceSpecs, "integrationTest"))),
                buildGradle(
                  //language=groovy
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        implementation "org.apache.logging.log4j:log4j-core:2.22.1"
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite) {
                                dependencies {
                                }
                            }
                        }
                    }
                    """,
                  //language=groovy
                  """
                    plugins {
                        id "java-library"
                        id 'jvm-test-suite'
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        implementation "org.apache.logging.log4j:log4j-core:2.22.1"
                    }

                    testing {
                        suites {
                            integrationTest(JvmTestSuite) {
                                dependencies {
                                    %s "com.google.guava:guava:29.0-jre"
                                }
                            }
                        }
                    }
                    """.formatted(gradleConfiguration)
                )));
        }

        @Test
        void onlyNonDependenciesInDirectDependencyBlock() {
            rewriteRun(
              spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre")),
              mavenProject("project",
                srcMainJava(
                  java(usingGuavaIntMath)
                ),
                buildGradle(
                  """
                    plugins {
                        id "java-library"
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        if (project.hasProperty('x')) {
                            implementation "commons-lang:commons-lang:1.0"
                        }
                    }
                    """,
                  """
                    plugins {
                        id "java-library"
                    }

                    repositories {
                        mavenCentral()
                    }

                    dependencies {
                        if (project.hasProperty('x')) {
                            implementation "commons-lang:commons-lang:1.0"
                        }
                        implementation "com.google.guava:guava:29.0-jre"
                    }
                    """
                )
              )
            );
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"com.google.common.math.*", "com.google.common.math.IntMath"})
    void kotlinDslOnlyIfUsingTestScope(String onlyIfUsing) {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", onlyIfUsing)),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradleKts(
              """
                plugins {
                    `java-library`
                }

                repositories {
                    mavenCentral()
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
                    testImplementation("com.google.guava:guava:29.0-jre")
                }
                """
            )
          )
        );
    }

    @Test
    void kotlinDslMatchesDependencyDeclarationStyle() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcTestJava(
              java(usingGuavaIntMath)
            ),
            buildGradleKts(
              """
                plugins {
                    `java-library`
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation(group = "commons-lang", name = "commons-lang", version = "1.0")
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
                    implementation(group = "commons-lang", name = "commons-lang", version = "1.0")

                    testImplementation(group = "com.google.guava", name = "guava", version = "29.0-jre")
                }
                """
            )
          )
        );
    }

    @Test
    void doNotAddDependencyToFunctionsInKotlinGradle() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.apache.httpcomponents.client5:httpclient5:5.4.x")),
          mavenProject("project",
            buildGradleKts(
              """
                plugins {
                    application
                }
                
                repositories {
                    mavenCentral()
                    maven {
                        url = uri("https://maven.pkg.github.com/some-org/some-repo")
                        credentials {
                            username = System.getenv("GITHUB_PACKAGE_USERNAME") ?: githubPackages().first
                            password = System.getenv("GITHUB_PACKAGE_TOKEN") ?: githubPackages().second
                        }
                    }
                }
                
                dependencies {
                    testImplementation("org.apache.httpcomponents:httpclient:4.5.14")
                }
                
                fun githubPackages(): Pair<String, String> {
                    return Pair("a", "b")
                }
                """,
              """
                plugins {
                    application
                }
                
                repositories {
                    mavenCentral()
                    maven {
                        url = uri("https://maven.pkg.github.com/some-org/some-repo")
                        credentials {
                            username = System.getenv("GITHUB_PACKAGE_USERNAME") ?: githubPackages().first
                            password = System.getenv("GITHUB_PACKAGE_TOKEN") ?: githubPackages().second
                        }
                    }
                }
                
                dependencies {
                    implementation("org.apache.httpcomponents.client5:httpclient5:5.4.4")
                
                    testImplementation("org.apache.httpcomponents:httpclient:4.5.14")
                }
                
                fun githubPackages(): Pair<String, String> {
                    return Pair("a", "b")
                }
                """
            )
          )
        );
    }

    @Test
    void addDependencyDependenciesButNotToFunctionsInKotlinGradle() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.apache.httpcomponents.client5:httpclient5:5.4.x")),
          mavenProject("project",
            buildGradleKts(
              """
                plugins {
                    application
                }
                
                repositories {
                    mavenCentral()
                    maven {
                        url = uri("https://maven.pkg.github.com/some-org/some-repo")
                        credentials {
                            username = System.getenv("GITHUB_PACKAGE_USERNAME") ?: githubPackages().first
                            password = System.getenv("GITHUB_PACKAGE_TOKEN") ?: githubPackages().second
                        }
                    }
                }
                
                fun githubPackages(): Pair<String, String> {
                    return Pair("a", "b")
                }
                """,
              """
                plugins {
                    application
                }
                
                repositories {
                    mavenCentral()
                    maven {
                        url = uri("https://maven.pkg.github.com/some-org/some-repo")
                        credentials {
                            username = System.getenv("GITHUB_PACKAGE_USERNAME") ?: githubPackages().first
                            password = System.getenv("GITHUB_PACKAGE_TOKEN") ?: githubPackages().second
                        }
                    }
                }
                
                fun githubPackages(): Pair<String, String> {
                    return Pair("a", "b")
                }
                
                dependencies {
                    implementation("org.apache.httpcomponents.client5:httpclient5:5.4.4")
                }
                """
            )
          )
        );
    }

    @Test
    void doNotAddDependencyToAppliedScripts() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", null, "implementation")),
          mavenProject("project",
            buildGradle(
              //language=groovy
              """
                plugins {
                    id "java-library"
                }
    
                repositories {
                    mavenCentral()
                }
    
                apply from: "dependencies.gradle"
                """,
              //language=groovy
              """
                plugins {
                    id "java-library"
                }
    
                repositories {
                    mavenCentral()
                }
    
                apply from: "dependencies.gradle"
    
                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            ),
            buildGradle(
              //language=groovy
              """
                dependencies {
                }
                """,
              s -> s.path("dependencies.gradle")
            )
          )
        );
    }


    @Test
    void doesNotThrowWhenScannedConfigurationUnknownToGradleProject() {
        // When the scanner sees a Java file marked with a source set whose corresponding
        // `<sourceSet>Implementation` configuration is not present in the GradleProject marker
        // (e.g. the script doesn't declare that source set, or the GradleProject was built from
        // a script that failed to evaluate fully), the resulting `resolvedConfigurations` mixes
        // known and unknown configuration names. The filter must not NPE on the unknown ones.
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath),
              java(
                """
                  import com.google.common.math.IntMath;
                  public class B {
                      boolean getMap() {
                          return IntMath.isPrime(5);
                      }
                  }
                  """,
                sourceSpecs -> sourceSet(sourceSpecs, "integrationTest")
              )
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"
                }
                """
            )
          )
        );
    }

    @Test
    void doesNotDuplicateCommentsPrecedingTheFollowingDependency() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "implementation")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    /*******************************
                     * Test Dependencies
                     *******************************/

                    testImplementation "junit:junit:4.13.2"
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"

                    /*******************************
                     * Test Dependencies
                     *******************************/

                    testImplementation "junit:junit:4.13.2"
                }
                """
            )
          )
        );
    }

    @Test
    void doesNotDuplicateCommentsWhenInsertingBetweenDependencies() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath", "implementation")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    api "commons-lang:commons-lang:2.6"

                    /*******************************
                     * Test Dependencies
                     *******************************/

                    testImplementation "junit:junit:4.13.2"
                }
                """,
              """
                plugins {
                    id "java-library"
                }

                repositories {
                    mavenCentral()
                }

                dependencies {
                    api "commons-lang:commons-lang:2.6"

                    implementation "com.google.guava:guava:29.0-jre"

                    /*******************************
                     * Test Dependencies
                     *******************************/

                    testImplementation "junit:junit:4.13.2"
                }
                """
            )
          )
        );
    }

    private AddDependency addDependency(@SuppressWarnings("SameParameterValue") String gav) {
        return addDependency(gav, null, null);
    }

    private AddDependency addDependency(String gav, @Nullable String onlyIfUsing) {
        return addDependency(gav, onlyIfUsing, null);
    }

    private AddDependency addDependency(String gav, @Nullable String onlyIfUsing, @Nullable String configuration) {
        String[] gavParts = gav.split(":");
        return new AddDependency(
          gavParts[0], gavParts[1], (gavParts.length < 3) ? null : gavParts[2], null, configuration, onlyIfUsing,
          (gavParts.length < 4) ? null : gavParts[3], null, null, null
        );
    }

    @Test
    void leavesOutVersionWherePlatformManagesItAtASelectedVersion() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.apache.commons:commons-lang3:3.x")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
              }
              """,
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation "org.apache.commons:commons-lang3"
              }
              """
          )
        );
    }

    @Test
    void writesVersionWherePlatformManagesItAtAVersionNotSelected() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.apache.commons:commons-lang3:3.14.0")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
              }
              """,
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation "org.apache.commons:commons-lang3:3.14.0"
              }
              """
          )
        );
    }

    @Test
    void addsToImplementationWhereOnlyTestImplementationDeclaresIt() {
        rewriteRun(
          spec -> spec.recipe(addDependency("com.google.guava:guava:29.0-jre", "com.google.common.math.IntMath")),
          mavenProject("project",
            srcMainJava(
              java(usingGuavaIntMath)
            ),
            buildGradle(
              """
                plugins {
                    id 'java-library'
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    testImplementation 'com.google.guava:guava:28.0-jre'
                }
                """,
              """
                plugins {
                    id 'java-library'
                }
                repositories {
                    mavenCentral()
                }
                dependencies {
                    implementation "com.google.guava:guava:29.0-jre"

                    testImplementation 'com.google.guava:guava:28.0-jre'
                }
                """
            )
          )
        );
    }

    @Test
    void leavesOutVersionWherePlatformManagesItAndLatestReleaseIsRequested() {
        rewriteRun(
          spec -> spec.recipe(addDependency("org.apache.commons:commons-lang3:latest.release")),
          buildGradle(
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
              }
              """,
            """
              plugins {
                  id 'java-library'
              }
              repositories {
                  mavenCentral()
              }
              dependencies {
                  implementation platform('org.springframework.boot:spring-boot-dependencies:3.2.0')
                  implementation "org.apache.commons:commons-lang3"
              }
              """
          )
        );
    }
}
