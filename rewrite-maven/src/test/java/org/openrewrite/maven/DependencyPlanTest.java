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
package org.openrewrite.maven;

import org.assertj.core.groups.Tuple;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.openrewrite.ExecutionContext;
import org.openrewrite.HttpSenderExecutionContextView;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.ipc.http.HttpSender;
import org.openrewrite.maven.internal.DependencyPlan;
import org.openrewrite.maven.internal.Wrapper;
import org.openrewrite.maven.table.DependencyExplain;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.test.RecipeQualityValidation;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.test.SourceSpecs;
import org.openrewrite.xml.tree.Xml;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.openrewrite.java.Assertions.mavenProject;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.SourceSpecs.text;

class DependencyPlanTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        // ChangeParentPom caches each changed pom's model behind a SoftReference
        spec.recipeQualityValidation(RecipeQualityValidation.builder().lightweightAccumulators(false).build());
    }

    @Test
    void earlierVersionIsSupersededWhateverTheOrder() {
        rewriteRun(
          spec -> spec
            .recipes(parent("3.4.1"), parent("3.5.9"), parent("3.3.7"), parent("2.7.18"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getVersionBefore,
                DependencyExplain.Row::getPlannedVersion, DependencyExplain.Row::getOutcome)
              .containsExactly(
                tuple("3.4.1", "3.2.0", "3.5.9", "Superseded"),
                tuple("3.5.9", "3.2.0", "3.5.9", "Chosen"),
                tuple("3.3.7", "3.2.0", "3.5.9", "Superseded"),
                tuple("2.7.18", "3.2.0", "3.5.9", "No change"))),
          pomXml(pom("3.2.0"), pom("3.5.9"))
        );
    }

    @Test
    void explainsWhichRecipeAsked() {
        rewriteRun(
          spec -> spec
            .recipes(parent("3.4.1"), parent("3.5.9"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedBy)
              .containsExactly(parent("3.4.1").getInstanceName(), parent("3.5.9").getInstanceName())),
          pomXml(pom("3.2.0"), pom("3.5.9"))
        );
    }

    @Test
    void unmetPreconditionKeepsTheRequestOutOfThePlan() {
        rewriteRun(
          spec -> gated(spec, """
            - org.openrewrite.FindSourceFiles:
                filePattern: "**/*.gradle"
            """, tuple("3.4.1", "Chosen")),
          pomXml(pom("3.2.0"), pom("3.4.1"))
        );
    }

    @Test
    void metPreconditionKeepsTheRequest() {
        rewriteRun(
          spec -> gated(spec, """
            - org.openrewrite.FindSourceFiles:
                filePattern: "**/pom.xml"
            """, tuple("3.4.1", "Superseded"), tuple("3.5.9", "Chosen")),
          pomXml(pom("3.2.0"), pom("3.5.9"))
        );
    }

    @Test
    void preconditionThatDependsOnAFileScannedAfterThePom() {
        rewriteRun(
          spec -> gated(spec, """
            - org.openrewrite.search.RepositoryContainsFile:
                filePattern: "marker.txt"
            """, tuple("3.4.1", "Chosen"), tuple("3.5.9", "Chosen")),
          pomXml(pom("3.2.0"), pom("3.5.9")),
          text("anything", spec -> spec.path("marker.txt"))
        );
    }

    @Test
    void unmetPreconditionThatDependsOnEveryFile() {
        rewriteRun(
          spec -> gated(spec, """
            - org.openrewrite.search.RepositoryContainsFile:
                filePattern: "marker.txt"
            """, tuple("3.4.1", "Chosen")),
          pomXml(pom("3.2.0"), pom("3.4.1")),
          text("anything", spec -> spec.path("other.txt"))
        );
    }

    @Test
    void everyPreconditionAboveTheRecipeCounts() {
        rewriteRun(
          spec -> gated(spec, """
            - org.openrewrite.FindSourceFiles:
                filePattern: "**/pom.xml"
            - org.openrewrite.FindSourceFiles:
                filePattern: "**/*.gradle"
            """, tuple("3.4.1", "Chosen")),
          pomXml(pom("3.2.0"), pom("3.4.1"))
        );
    }

    @Test
    void unmetPreconditionOfAnOuterRecipe() {
        rewriteRun(
          spec -> spec
            .recipeFromYaml(
              """
                type: specs.openrewrite.org/v1beta/recipe
                name: test.Outer
                displayName: Outer
                description: Outer.
                preconditions:
                  - org.openrewrite.FindSourceFiles:
                      filePattern: "**/*.gradle"
                recipeList:
                  - test.Inner
                ---
                type: specs.openrewrite.org/v1beta/recipe
                name: test.Inner
                displayName: Inner
                description: Inner.
                preconditions:
                  - org.openrewrite.FindSourceFiles:
                      filePattern: "**/pom.xml"
                recipeList:
                  - org.openrewrite.maven.UpgradeParentVersion:
                      groupId: org.springframework.boot
                      artifactId: spring-boot-starter-parent
                      newVersion: 3.5.9
                ---
                type: specs.openrewrite.org/v1beta/recipe
                name: test.Migrate
                displayName: Migrate
                description: Migrate.
                recipeList:
                  - org.openrewrite.maven.UpgradeParentVersion:
                      groupId: org.springframework.boot
                      artifactId: spring-boot-starter-parent
                      newVersion: 3.4.1
                  - test.Outer
                """, "test.Migrate")
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getOutcome)
              .containsExactly(tuple("3.4.1", "Chosen"))),
          pomXml(pom("3.2.0"), pom("3.4.1"))
        );
    }

    @Test
    void planningLeavesSingletonAlone() {
        rewriteRun(
          spec -> gated(spec, "- org.openrewrite.Singleton\n",
            tuple("3.4.1", "Superseded"), tuple("3.5.9", "Chosen")),
          pomXml(pom("3.2.0"), pom("3.5.9"))
        );
    }

    /**
     * An ungated upgrade to 3.4.1, then an upgrade to 3.5.9 behind preconditions.
     */
    private static void gated(RecipeSpec spec, String preconditions, Tuple... requestedAndOutcome) {
        spec.recipeFromYaml(
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: test.Migrate
              displayName: Migrate
              description: Migrate.
              recipeList:
                - org.openrewrite.maven.UpgradeParentVersion:
                    groupId: org.springframework.boot
                    artifactId: spring-boot-starter-parent
                    newVersion: 3.4.1
                - test.Gated
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: test.Gated
              displayName: Gated
              description: Gated.
              preconditions:
              %s
              recipeList:
                - org.openrewrite.maven.UpgradeParentVersion:
                    groupId: org.springframework.boot
                    artifactId: spring-boot-starter-parent
                    newVersion: 3.5.9
              """.formatted(preconditions.indent(2)), "test.Migrate")
          .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
            .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getOutcome)
            .containsExactly(requestedAndOutcome));
    }

    @Test
    void retainsTheVersionFromTheLastParentThatManagedIt() {
        rewriteRun(
          spec -> spec
            .recipes(parent("3.5.9"), parent("4.0.1")),
          pomXml(
            """
              <project>
                <parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>2.7.18</version>
                  <relativePath/>
                </parent>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.retry</groupId>
                    <artifactId>spring-retry</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>4.0.1</version>
                  <relativePath/>
                </parent>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.springframework.retry</groupId>
                      <artifactId>spring-retry</artifactId>
                      <version>2.0.12</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.retry</groupId>
                    <artifactId>spring-retry</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @Test
    void skipsAPassedOverParentThatIsNotServed() {
        rewriteRun(
          spec -> {
              ExecutionContext ctx = context();
              HttpSenderExecutionContextView http = HttpSenderExecutionContextView.view(ctx);
              HttpSender sender = http.getHttpSender();
              http.setHttpSender(request -> request.getUrl().getPath().contains("/spring-boot-dependencies/3.5.9/") ?
                new HttpSender.Response(404, null, () -> {
                }) :
                sender.send(request));
              spec
            .recipes(parent("3.4.1"), parent("3.5.9"), parent("4.0.1"))
            .executionContext(ctx);
          },
          pomXml(
            """
              <project>
                <parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>2.7.18</version>
                  <relativePath/>
                </parent>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.retry</groupId>
                    <artifactId>spring-retry</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """,
            """
              <project>
                <parent>
                  <groupId>org.springframework.boot</groupId>
                  <artifactId>spring-boot-starter-parent</artifactId>
                  <version>4.0.1</version>
                  <relativePath/>
                </parent>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.springframework.retry</groupId>
                      <artifactId>spring-retry</artifactId>
                      <version>2.0.11</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.springframework.retry</groupId>
                    <artifactId>spring-retry</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """
          )
        );
    }

    @ValueSource(booleans = {true, false})
    @ParameterizedTest
    void modulesFollowTheirParentInEitherFileOrder(boolean parentFirst) {
        SourceSpecs root = pomXml(rootPom("3.2.0"), rootPom("3.5.9"));
        SourceSpecs module = pomXml(
          """
            <project>
              <parent>
                <groupId>com.mycompany.app</groupId>
                <artifactId>root</artifactId>
                <version>1</version>
              </parent>
              <artifactId>module</artifactId>
              <dependencies>
                <dependency>
                  <groupId>org.springframework</groupId>
                  <artifactId>spring-core</artifactId>
                </dependency>
              </dependencies>
            </project>
            """,
          spec -> spec.path("module/pom.xml").afterRecipe(doc -> assertThat(
            doc.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
              .getPom().getManagedVersion("org.springframework", "spring-core", null, null)).isEqualTo("6.2.15"))
        );
        rewriteRun(
          spec -> spec
            .recipes(parent("3.4.1"), parent("3.5.9"), parent("3.3.7")),
          parentFirst ? new SourceSpecs[]{root, module} : new SourceSpecs[]{module, root}
        );
    }

    private static ExecutionContext context() {
        ExecutionContext ctx = MavenCentralMirrorExtension.withMavenCentralMirror(new InMemoryExecutionContext(t -> {
            throw new AssertionError(t);
        }));
        return ctx;
    }

    private static String rootPom(String parentVersion) {
        return pom(parentVersion)
          .replace("my-app", "root")
          .replace("  <version>1</version>\n", "  <version>1</version>\n  <packaging>pom</packaging>\n  <modules>\n    <module>module</module>\n  </modules>\n");
    }

    @Test
    void dependenciesFollowTheHighestRequest() {
        rewriteRun(
          spec -> spec
            .recipes(dependency("com.google.guava", "guava", "30.1-jre"), dependency("com.google.guava", "*", "32.1.3-jre"),
              dependency("com.google.guava", "guava", "31.1-jre"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getVersionBefore,
                DependencyExplain.Row::getOutcome)
              .containsExactly(
                tuple("30.1-jre", "29.0-jre", "Superseded"),
                tuple("32.1.3-jre", "29.0-jre", "Chosen"),
                tuple("31.1-jre", "29.0-jre", "Superseded"))),
          pomXml(guavaPom("29.0-jre"), guavaPom("32.1.3-jre"))
        );
    }

    @Test
    void explainsAFailedLookup() {
        Recipe unavailable = dependency("com.google.guava", "guava", "32.1.3-jre");
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
        });
        MavenExecutionContextView.view(ctx).setAddLocalRepository(false);
        HttpSenderExecutionContextView http = HttpSenderExecutionContextView.view(ctx);
        HttpSender sender = http.getHttpSender();
        http.setHttpSender(request -> request.getUrl().getPath().contains("/guava/32.1.3-jre/") ?
          new HttpSender.Response(503, null, () -> {
          }) :
          sender.send(request));
        rewriteRun(
          spec -> spec
            .recipes(dependency("com.google.guava", "guava", "30.1-jre"), unavailable)
            .executionContext(ctx)
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getOutcome, DependencyExplain.Row::getReason)
              .containsExactly(
                tuple("30.1-jre", "Chosen", unavailable.getInstanceName() + " may ask for a higher version, but looking up versions failed"),
                tuple("32.1.3-jre", "No change", "Looking up versions failed"))),
          pomXml(guavaPom("29.0-jre"), spec -> spec.after(actual ->
            assertThat(actual).contains("<version>30.1-jre</version>").actual()))
        );
    }

    @Test
    void upgradeInsideAnotherRecipeMayNotHappen() {
        rewriteRun(
          spec -> spec.recipes(
            (Recipe) dependency("com.google.guava", "guava", "30.1-jre"),
            new Wrapper(false, List.of((ScanningRecipe<?>) dependency("com.google.guava", "guava", "32.1.3-jre")))),
          pomXml(guavaPom("29.0-jre"), guavaPom("30.1-jre"))
        );
    }

    @Test
    void upgradeInsideAnotherRecipeIsSuperseded() {
        rewriteRun(
          spec -> spec.recipes(
              new Wrapper(true, List.of((ScanningRecipe<?>) dependency("com.google.guava", "guava", "30.1-jre"))),
              (Recipe) dependency("com.google.guava", "guava", "32.1.3-jre"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getOutcome).contains("Superseded", "Chosen")),
          pomXml(guavaPom("29.0-jre"), guavaPom("32.1.3-jre"))
        );
    }

    @Test
    void everyRenameInsideAnotherRecipeCounts() {
        rewriteRun(
          spec -> spec.recipes(
            (Recipe) dependency("commons-lang", "commons-lang", "2.5"),
            new Wrapper(true, List.of(
              new ChangeDependencyGroupIdAndArtifactId("junit", "junit", "org.junit.vintage", "junit-vintage-engine", "5.9.0", null),
              new ChangeDependencyGroupIdAndArtifactId("commons-lang", "commons-lang", "commons-io", "commons-io", null, null))),
            dependency("commons-lang", "commons-lang", "2.6")),
          pomXml(
            guavaPom("2.4").replace("com.google.guava", "commons-lang").replace("guava", "commons-lang"),
            guavaPom("2.5").replace("com.google.guava", "commons-io").replace("guava", "commons-io"))
        );
    }

    @Test
    void inheritedPropertyFollowsTheHighestRequest() {
        rewriteRun(
          spec -> spec
            .recipes(dependency("com.google.guava", "guava", "30.1-jre"), dependency("com.google.guava", "guava", "32.1.3-jre"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .filteredOn(row -> "Property guava.version".equals(row.getVersionSetBy()))
              .extracting(DependencyExplain.Row::getSourcePath, DependencyExplain.Row::getOutcome)
              .containsExactly(tuple("pom.xml", "Superseded"), tuple("pom.xml", "Chosen"))),
          pomXml(propertyParent("29.0-jre"), propertyParent("32.1.3-jre")),
          mavenProject("child",
            pomXml(
              """
                <project>
                  <parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>root</artifactId>
                    <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>com.google.guava</groupId>
                      <artifactId>guava</artifactId>
                      <version>${guava.version}</version>
                    </dependency>
                  </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void importedBomFollowsTheHighestRequest() {
        rewriteRun(
          spec -> spec
            .recipes(dependency("com.fasterxml.jackson", "jackson-bom", "2.15.4"), unchangedSoFar("2.14.3"), dependency("com.fasterxml.jackson", "jackson-bom", "2.17.2"),
              dependency("com.fasterxml.jackson", "jackson-bom", "2.16.2")),
          pomXml(bomPom("2.14.3"), bomPom("2.17.2"))
        );
    }

    @Test
    void transitiveUpgradeDoesNotAskForVersionsItWillNotWrite() {
        rewriteRun(
          spec -> spec
            .recipes(dependency("com.google.guava", "guava", "30.1-jre"),
              new UpgradeTransitiveDependencyVersion("com.google.guava", "guava", "32.1.3-jre", null, null, null, null, null, null, null, null)),
          pomXml(guavaPom("29.0-jre"), guavaPom("30.1-jre"))
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "2.7.18"})
    void retainsWhatModulesUse(String notServed) {
        ExecutionContext ctx = context();
        HttpSenderExecutionContextView http = HttpSenderExecutionContextView.view(ctx);
        HttpSender sender = http.getHttpSender();
        http.setHttpSender(request -> request.getUrl().getPath().contains("/spring-boot-dependencies/" + notServed + "/") ?
          new HttpSender.Response(404, null, () -> {
          }) :
          sender.send(request));
        rewriteRun(
          spec -> spec.recipes(parent("2.7.18"), parent("3.0.13"), parent("3.5.9")).executionContext(ctx),
          pomXml(
            modulesPom("2.6.7"),
            spec -> spec.after(actual -> assertThat(actual)
              .contains("<version>3.5.9</version>")
              .contains("<artifactId>jolokia-core</artifactId>")
              .contains("<artifactId>mysql-connector-java</artifactId>")
              .actual())
          ),
          mavenProject("child",
            pomXml(
              """
                <project>
                  <parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>root</artifactId>
                    <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>org.jolokia</groupId>
                      <artifactId>jolokia-core</artifactId>
                    </dependency>
                    <dependency>
                      <groupId>mysql</groupId>
                      <artifactId>mysql-connector-java</artifactId>
                      <scope>runtime</scope>
                    </dependency>
                  </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void retainsWhatModulesUseWhenTheNewParentDoesNotResolveYet() {
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
        });
        MavenCentralMirrorExtension.withMavenCentralMirror(ctx);
        // Newer versions of Spring Boot import assertj-bom at this version, which doesn't exist
        String assertj = "    <properties>\n      <assertj.version>3.17.1</assertj.version>\n    </properties>\n  </project>";
        rewriteRun(
          spec -> spec
            .recipes(parent("3.5.9"), new ChangePropertyValue("assertj.version", "3.27.6", null, null))
            .executionContext(ctx),
          pomXml(
            modulesPom("2.6.7").replace("</project>", assertj.stripLeading().indent(2).stripTrailing()),
            spec -> spec.after(actual -> assertThat(actual)
              .contains("<version>3.5.9</version>")
              .contains("<artifactId>jolokia-core</artifactId>")
              .actual())
          ),
          mavenProject("child",
            pomXml(
              """
                <project>
                  <parent>
                    <groupId>com.mycompany.app</groupId>
                    <artifactId>root</artifactId>
                    <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <dependencies>
                    <dependency>
                      <groupId>org.jolokia</groupId>
                      <artifactId>jolokia-core</artifactId>
                    </dependency>
                  </dependencies>
                </project>
                """
            )
          )
        );
    }

    @Test
    void dependencyAddedSinceTheScanGoesStraightToTheHighestRequest() {
        rewriteRun(
          spec -> spec.recipes(
              new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, null, null, null, null, null, null, null),
              dependency("com.google.guava", "guava", "30.1-jre"),
              unchangedSoFar("29.0-jre"),
              dependency("com.google.guava", "*", "32.1.3-jre"),
              dependency("com.google.guava", "guava", "31.1-jre"))
            .cycles(1).expectedCyclesThatMakeChanges(1)
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getPlannedVersion, DependencyExplain.Row::getOutcome)
              .containsExactly(tuple("30.1-jre", "32.1.3-jre", "Superseded"), tuple("32.1.3-jre", "32.1.3-jre", "Chosen"))),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
              </project>
              """,
            guavaPom("32.1.3-jre")
          )
        );
    }

    @Test
    void pluginsFollowTheHighestRequest() {
        rewriteRun(
          spec -> spec.recipes(plugin("3.8.1"), unchangedSoFar("3.8.0"), plugin("3.13.0"), plugin("3.11.0"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getVersionSetBy, DependencyExplain.Row::getOutcome)
              .containsExactly(tuple("3.8.1", "Plugin", "Superseded"), tuple("3.13.0", "Plugin", "Chosen"))),
          pomXml(pluginPom("maven-compiler-plugin", "3.8.0"), pluginPom("maven-compiler-plugin", "3.13.0"))
        );
    }

    @Test
    void pluginUpgradeOnTheOtherSideOfARenameIsNotTheSameRequest() {
        rewriteRun(
          spec -> spec.recipes(plugin("3.8.1"),
            new ChangePluginGroupIdAndArtifactId("org.apache.maven.plugins", "maven-compiler-plugin", null, "maven-jar-plugin", null),
            plugin("3.13.0")),
          pomXml(pluginPom("maven-compiler-plugin", "3.8.0"), pluginPom("maven-jar-plugin", "3.8.1"))
        );
    }

    @Test
    void unmetPreconditionOfALaterPluginUpgrade() {
        rewriteRun(
          spec -> spec.recipeFromYaml(
            """
              type: specs.openrewrite.org/v1beta/recipe
              name: test.Migrate
              displayName: Migrate
              description: Migrate.
              recipeList:
                - org.openrewrite.maven.UpgradePluginVersion:
                    groupId: org.apache.maven.plugins
                    artifactId: maven-compiler-plugin
                    newVersion: 3.8.1
                - test.Gated
              ---
              type: specs.openrewrite.org/v1beta/recipe
              name: test.Gated
              displayName: Gated
              description: Gated.
              preconditions:
                - org.openrewrite.FindSourceFiles:
                    filePattern: "**/*.gradle"
              recipeList:
                - org.openrewrite.maven.UpgradePluginVersion:
                    groupId: org.apache.maven.plugins
                    artifactId: maven-compiler-plugin
                    newVersion: 3.13.0
              """, "test.Migrate"),
          pomXml(pluginPom("maven-compiler-plugin", "3.8.0"), pluginPom("maven-compiler-plugin", "3.8.1"))
        );
    }

    /**
     * Fails if an earlier recipe already wrote another version. Only for a single cycle's edits.
     */
    private static Recipe unchangedSoFar(String version) {
        AtomicBoolean checked = new AtomicBoolean();
        return RewriteTest.toRecipe(() -> new MavenIsoVisitor<>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                if (!checked.getAndSet(true)) {
                    assertThat(document.printAll()).contains(">" + version + "<");
                }
                return document;
            }
        });
    }

    private static UpgradePluginVersion plugin(String version) {
        return new UpgradePluginVersion("org.apache.maven.plugins", "maven-compiler-plugin", version, null, null, null);
    }

    private static String pluginPom(String artifactId, String version) {
        return """
          <project>
            <groupId>com.mycompany.app</groupId>
            <artifactId>my-app</artifactId>
            <version>1</version>
            <build>
              <plugins>
                <plugin>
                  <groupId>org.apache.maven.plugins</groupId>
                  <artifactId>%s</artifactId>
                  <version>%s</version>
                </plugin>
              </plugins>
            </build>
          </project>
          """.formatted(artifactId, version);
    }

    @Test
    void doesNotManageWhatALaterRecipeRemoves() {
        rewriteRun(
          spec -> spec.recipes(manage(), new RemoveManagedDependency("commons-io", "commons-io", null))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows)
              .extracting(DependencyExplain.Row::getRequestedVersion, DependencyExplain.Row::getOutcome, DependencyExplain.Row::getReason)
              .containsExactly(tuple("2.11.0", "Superseded",
                new RemoveManagedDependency("commons-io", "commons-io", null).getInstanceName() + " removes it later"))),
          pomXml(guavaPom("29.0-jre"))
        );
    }

    @Test
    void managesWhatALaterRecipeRenames() {
        rewriteRun(
          spec -> spec.recipes(manage(),
              new ChangeManagedDependencyGroupIdAndArtifactId("commons-io", "commons-io", "commons-codec", "commons-codec", "1.15"),
              new RemoveManagedDependency("commons-io", "commons-io", null))
            .cycles(1).expectedCyclesThatMakeChanges(1),
          pomXml(guavaPom("29.0-jre"), spec -> spec.after(actual -> assertThat(actual)
            .contains("<artifactId>commons-codec</artifactId>").actual()))
        );
    }

    @Test
    void managesWhatAModuleDeclaresUntilItIsRemoved() {
        AtomicBoolean managed = new AtomicBoolean();
        rewriteRun(
          spec -> spec.recipes(manage(),
              RewriteTest.toRecipe(() -> new MavenIsoVisitor<>() {
                  @Override
                  public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                      if (document.printAll().contains("<artifactId>commons-io</artifactId>") && !document.printAll().contains("<parent>")) {
                          managed.set(true);
                      }
                      return document;
                  }
              }),
              new RemoveManagedDependency("commons-io", "commons-io", null))
            .cycles(1).expectedCyclesThatMakeChanges(1),
          pomXml(propertyParent("29.0-jre")),
          mavenProject("child", pomXml(
            """
              <project>
                <parent>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>root</artifactId>
                  <version>1</version>
                </parent>
                <artifactId>child</artifactId>
                <dependencies>
                  <dependency>
                    <groupId>commons-io</groupId>
                    <artifactId>commons-io</artifactId>
                    <version>2.10.0</version>
                  </dependency>
                </dependencies>
              </project>
              """
          ))
        );
        assertThat(managed).isTrue();
    }

    private static AddManagedDependency manage() {
        return new AddManagedDependency("commons-io", "commons-io", "2.11.0", null, null, null, null, null, null, null, null);
    }

    @Test
    void upgradeOnTheOtherSideOfARenameIsNotTheSameRequest() {
        rewriteRun(
          spec -> spec.recipes(
              dependency("commons-lang", "commons-lang", "2.5"),
              new ChangeDependencyGroupIdAndArtifactId("commons-lang", "commons-lang", "commons-io", "commons-io", null, null),
              dependency("commons-lang", "commons-lang", "2.6"))
            .dataTable(DependencyExplain.Row.class, rows -> assertThat(rows).extracting(DependencyExplain.Row::getReason)
              .contains(dependency("commons-lang", "commons-lang", "2.6").getInstanceName() + " asks for a higher version, but " +
                new ChangeDependencyGroupIdAndArtifactId("commons-lang", "commons-lang", "commons-io", "commons-io", null, null).getInstanceName() +
                " replaces the dependency first")),
          pomXml(
            guavaPom("2.4").replace("com.google.guava", "commons-lang").replace("guava", "commons-lang"),
            guavaPom("2.5").replace("com.google.guava", "commons-io").replace("guava", "commons-io"))
        );
    }

    @Test
    void renamesADependencyAddedWhileThePomDoesNotResolve() {
        ExecutionContext ctx = new InMemoryExecutionContext(t -> {
        });
        rewriteRun(
          spec -> spec
            .recipes(
              // Nothing manages the version anymore, so the pom stops resolving
              new RemoveManagedDependency("org.jolokia", "jolokia-core", null),
              new AddDependency("javax.validation", "validation-api", "2.0.1.Final", null, null, null, null, null, null, null, null, null),
              new ChangeDependencyGroupIdAndArtifactId("javax.validation", "validation-api", "jakarta.validation", "jakarta.validation-api", "3.0.2", null))
            // Adding it is unconditional, so a second cycle would add it again
            .cycles(1).expectedCyclesThatMakeChanges(1)
            .executionContext(MavenCentralMirrorExtension.withMavenCentralMirror(ctx)),
          pomXml(
            """
              <project>
                <groupId>com.mycompany.app</groupId>
                <artifactId>my-app</artifactId>
                <version>1</version>
                <dependencyManagement>
                  <dependencies>
                    <dependency>
                      <groupId>org.jolokia</groupId>
                      <artifactId>jolokia-core</artifactId>
                      <version>1.7.2</version>
                    </dependency>
                  </dependencies>
                </dependencyManagement>
                <dependencies>
                  <dependency>
                    <groupId>org.jolokia</groupId>
                    <artifactId>jolokia-core</artifactId>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.after(actual -> assertThat(actual)
              .contains("<artifactId>jakarta.validation-api</artifactId>")
              .doesNotContain("javax.validation")
              .actual())
          )
        );
    }

    private static String modulesPom(String version) {
        return """
          <project>
            <parent>
              <groupId>org.springframework.boot</groupId>
              <artifactId>spring-boot-starter-parent</artifactId>
              <version>%s</version>
              <relativePath/>
            </parent>
            <groupId>com.mycompany.app</groupId>
            <artifactId>root</artifactId>
            <version>1</version>
            <packaging>pom</packaging>
            <modules>
              <module>child</module>
            </modules>
          </project>
          """.formatted(version);
    }

    private static UpgradeDependencyVersion dependency(String groupId, String artifactId, String version) {
        return new UpgradeDependencyVersion(groupId, artifactId, version, null, null, null);
    }

    private static String guavaPom(String version) {
        return """
          <project>
            <groupId>com.mycompany.app</groupId>
            <artifactId>my-app</artifactId>
            <version>1</version>
            <dependencies>
              <dependency>
                <groupId>com.google.guava</groupId>
                <artifactId>guava</artifactId>
                <version>%s</version>
              </dependency>
            </dependencies>
          </project>
          """.formatted(version);
    }

    private static String propertyParent(String version) {
        return """
          <project>
            <groupId>com.mycompany.app</groupId>
            <artifactId>root</artifactId>
            <version>1</version>
            <packaging>pom</packaging>
            <modules>
              <module>child</module>
            </modules>
            <properties>
              <guava.version>%s</guava.version>
            </properties>
          </project>
          """.formatted(version);
    }

    private static String bomPom(String version) {
        return """
          <project>
            <groupId>com.mycompany.app</groupId>
            <artifactId>my-app</artifactId>
            <version>1</version>
            <properties>
              <jackson.version>%s</jackson.version>
            </properties>
            <dependencyManagement>
              <dependencies>
                <dependency>
                  <groupId>com.fasterxml.jackson</groupId>
                  <artifactId>jackson-bom</artifactId>
                  <version>${jackson.version}</version>
                  <type>pom</type>
                  <scope>import</scope>
                </dependency>
              </dependencies>
            </dependencyManagement>
            <dependencies>
              <dependency>
                <groupId>com.fasterxml.jackson.core</groupId>
                <artifactId>jackson-databind</artifactId>
              </dependency>
            </dependencies>
          </project>
          """.formatted(version);
    }

    private static UpgradeParentVersion parent(String version) {
        return new UpgradeParentVersion("org.springframework.boot", "spring-boot-starter-parent", version, null, null);
    }

    private static String pom(String parentVersion) {
        return """
          <project>
            <parent>
              <groupId>org.springframework.boot</groupId>
              <artifactId>spring-boot-starter-parent</artifactId>
              <version>%s</version>
              <relativePath/>
            </parent>
            <groupId>com.mycompany.app</groupId>
            <artifactId>my-app</artifactId>
            <version>1</version>
          </project>
          """.formatted(parentVersion);
    }

    @Test
    void keepsNoTreesOrModelsWhileScanning() {
        rewriteRun(
          spec -> spec
            .recipeQualityValidation(RecipeQualityValidation.builder().build())
            .recipes(
              new UpgradeDependencyVersion("com.google.guava", "guava", "29.0-jre", null, null, null),
              new UpgradeDependencyVersion("com.google.guava", "guava", "30.0-jre", null, null, null),
              new UpgradePluginVersion("org.apache.maven.plugins", "maven-compiler-plugin", "3.13.0", null, null, null),
              new KeepsWhatThePlanKeeps()),
          pomXml(
            """
              <project>
                <groupId>com.example</groupId>
                <artifactId>a</artifactId>
                <version>1</version>
                <dependencies>
                  <dependency>
                    <groupId>com.google.guava</groupId>
                    <artifactId>guava</artifactId>
                    <version>28.0-jre</version>
                  </dependency>
                </dependencies>
              </project>
              """,
            spec -> spec.after(actual -> assertThat(actual).contains("30.0-jre").actual())
          )
        );
    }

    /**
     * Its accumulator is what the plan keeps, so that the check for heavyweight objects in accumulators covers it.
     */
    static class KeepsWhatThePlanKeeps extends ScanningRecipe<List<Object>> {
        @Override
        public String getDisplayName() {
            return "Keeps what the plan keeps";
        }

        @Override
        public String getDescription() {
            return "Keeps what the plan keeps.";
        }

        @Override
        public List<Object> getInitialValue(ExecutionContext ctx) {
            return new ArrayList<>();
        }

        @Override
        public TreeVisitor<?, ExecutionContext> getScanner(List<Object> acc) {
            return new TreeVisitor<>() {
                @Override
                public @Nullable Tree visit(@Nullable Tree tree, ExecutionContext ctx) {
                    acc.clear();
                    for (Field field : DependencyPlan.class.getDeclaredFields()) {
                        // The cycle outlives the plan
                        if (!Modifier.isStatic(field.getModifiers()) && field.getType() != WeakReference.class) {
                            field.setAccessible(true);
                            try {
                                acc.add(field.get(DependencyPlan.current(ctx)));
                            } catch (IllegalAccessException e) {
                                throw new IllegalStateException(e);
                            }
                        }
                    }
                    return tree;
                }
            };
        }
    }
}
