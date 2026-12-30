/*
 * Copyright 2025 the original author or authors.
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

import org.junit.jupiter.api.Test;
import org.openrewrite.DocumentExample;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Result;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.JavaParser;
import org.openrewrite.marker.BuildTool;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.ResolvedManagedDependency;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.test.RecipeSpec;
import org.openrewrite.test.RewriteTest;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.openrewrite.Tree.randomId;
import static org.openrewrite.maven.Assertions.pomXml;
import static org.openrewrite.test.RewriteTest.toRecipe;

class UpdateMavenModelTest implements RewriteTest {

    @Override
    public void defaults(RecipeSpec spec) {
        spec.parser(JavaParser.fromJavaVersion()
          .classpath("guava", "jackson-databind"));
    }

    @DocumentExample
    @Test
    void mavenUserPropertiesExistAfterUpdateMavenModel() {
        rewriteRun(
          spec -> spec
            .parser(MavenParser.builder()
              .property("revision", "1.0.0"))
            .recipes(
              new AddDependency("com.google.guava", "guava", "29.0-jre", null, null, true, null, null, null, false, null, null),
              new AddDependency("com.fasterxml.jackson.module", "jackson-module-afterburner", "2.10.5", null, null, true, null, null, null, false, null, null)
            ),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencies>
                      <dependency>
                          <groupId>com.fasterxml.jackson.module</groupId>
                          <artifactId>jackson-module-afterburner</artifactId>
                          <version>2.10.5</version>
                      </dependency>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>29.0-jre</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(p -> {
                var results = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                assertThat(results.getUserProperties().get("revision")).isEqualTo("1.0.0");
                assertThat(results.getPom().getProperties().get("revision")).isEqualTo("1.0.0");
            })
          )
        );
    }

    @Test
    void managedVersionsFollowTheChangeWhenADependencyCanNoLongerBeResolved() {
        rewriteRun(
          spec -> spec
            .recipes(
              // Spring Boot 3 manages Groovy as org.apache.groovy, so groovy-jsr223 is left without a version
              new UpgradeDependencyVersion("org.springframework.boot", "spring-boot-dependencies", "3.0.x", null, null, null),
              // Spring Boot 2.7 manages jaxb-api, Spring Boot 3 doesn't
              new AddDependency("javax.xml.bind", "jaxb-api", "2.3.x", null, "runtime", true, null, null, null, false, null, null)
            )
            .cycles(1)
            .expectedCyclesThatMakeChanges(1),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.boot</groupId>
                              <artifactId>spring-boot-dependencies</artifactId>
                              <version>2.7.7</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
                  <dependencies>
                      <dependency>
                          <groupId>org.codehaus.groovy</groupId>
                          <artifactId>groovy-jsr223</artifactId>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec
              .after(actual -> {
                  assertThat(actual).containsPattern(
                    "<artifactId>jaxb-api</artifactId>\\s*<version>2\\.3\\.1</version>");
                  return actual;
              })
              .afterRecipe(p -> {
                  var result = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                  assertThat(result.getPom().getManagedVersion("org.springframework.boot", "spring-boot", null, null))
                    .startsWith("3.0.");
              })
          )
        );
    }

    @Test
    void buildToolChoosesTheSuperPom() {
        rewriteRun(
          spec -> spec.recipe(new ChangePropertyValue("guava.version", "30.0-jre", null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <guava.version>29.0-jre</guava.version>
                  </properties>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <guava.version>30.0-jre</guava.version>
                  </properties>
              </project>
              """,
            spec -> spec
              .markers(new BuildTool(randomId(), BuildTool.Type.Maven, "3.10.2"))
              .beforeRecipe(p -> assertThat(p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                .getPom().getProperties()).doesNotContainKey("project.build.sourceEncoding"))
              .afterRecipe(p -> {
                  // Maven 3.10's super POM defaults the encoding
                  var result = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                  assertThat(result.getPom().getMavenVersion()).isEqualTo("3.10.2");
                  assertThat(result.getPom().getProperties()).containsEntry("project.build.sourceEncoding", "UTF-8");
              })
          )
        );
    }

    @Test
    void aggregatorKeepsItsModulesWhenReResolved() {
        rewriteRun(
          spec -> spec.recipe(new ChangePropertyValue("app.version", "2", null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>aggregator</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                      <app.version>1</app.version>
                  </properties>
                  <modules>
                      <module>a</module>
                      <module>b</module>
                  </modules>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>aggregator</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                      <app.version>2</app.version>
                  </properties>
                  <modules>
                      <module>a</module>
                      <module>b</module>
                  </modules>
              </project>
              """,
            spec -> spec.afterRecipe(p -> assertThat(p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
              .getPom().getSubprojects()).containsExactly("a", "b"))
          )
        );
    }

    @Test
    void childEditedAfterItsParentSwapsBomSeesTheNewBom() {
        rewriteRun(
          spec -> spec.recipes(
            new ChangeManagedDependencyGroupIdAndArtifactId("io.dropwizard", "dropwizard-dependencies",
              "org.springframework.boot", "spring-boot-dependencies", "3.5.16"),
            new ChangePropertyValue("child.touched", "true", null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>child</module>
                  </modules>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>io.dropwizard</groupId>
                              <artifactId>dropwizard-dependencies</artifactId>
                              <version>4.0.10</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>child</module>
                  </modules>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.boot</groupId>
                              <artifactId>spring-boot-dependencies</artifactId>
                              <version>3.5.16</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <properties>
                      <child.touched>false</child.touched>
                  </properties>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <properties>
                      <child.touched>true</child.touched>
                  </properties>
              </project>
              """,
            spec -> spec.path("child/pom.xml").afterRecipe(p -> {
                ResolvedManagedDependency jacksonCore = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                  .getPom().getDependencyManagement().stream()
                  .filter(dm -> "jackson-core".equals(dm.getArtifactId()))
                  .findFirst().orElseThrow();
                assertThat(jacksonCore.getBomGav()).isNotNull();
                assertThat(jacksonCore.getBomGav().getArtifactId()).isEqualTo("spring-boot-dependencies");
                assertThat(jacksonCore.getRequestedBom()).isNotNull();
                assertThat(jacksonCore.getRequestedBom().getArtifactId()).isEqualTo("spring-boot-dependencies");
            })
          )
        );
    }

    @Test
    void untouchedChildSeesParentEditViaMavenVisitor() {
        AtomicReference<ResolvedManagedDependency> seenOnUntouchedChild = new AtomicReference<>();
        AtomicReference<String> seenParentBom = new AtomicReference<>();
        rewriteRun(
          spec -> spec.recipes(
            new ChangeManagedDependencyGroupIdAndArtifactId("io.dropwizard", "dropwizard-dependencies",
              "org.springframework.boot", "spring-boot-dependencies", "3.5.16"),
            toRecipe(() -> new MavenVisitor<ExecutionContext>() {
                @Override
                public Xml visitDocument(Xml.Document document, ExecutionContext ctx) {
                    if ("child/pom.xml".equals(document.getSourcePath().toString())) {
                        MavenResolutionResult mrr = getResolutionResult();
                        mrr.getPom().getDependencyManagement().stream()
                          .filter(dm -> "jackson-core".equals(dm.getArtifactId()))
                          .findFirst()
                          .ifPresent(seenOnUntouchedChild::set);
                        if (mrr.getParent() != null) {
                            mrr.getParent().getPom().getDependencyManagement().stream()
                              .filter(dm -> "jackson-core".equals(dm.getArtifactId()) && dm.getBomGav() != null)
                              .findFirst()
                              .ifPresent(dm -> seenParentBom.set(dm.getBomGav().getArtifactId()));
                        }
                    }
                    return document;
                }
            })),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>child</module>
                  </modules>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>io.dropwizard</groupId>
                              <artifactId>dropwizard-dependencies</artifactId>
                              <version>4.0.10</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>child</module>
                  </modules>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>org.springframework.boot</groupId>
                              <artifactId>spring-boot-dependencies</artifactId>
                              <version>3.5.16</version>
                              <type>pom</type>
                              <scope>import</scope>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """
          ),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
              </project>
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
        assertThat(seenOnUntouchedChild.get()).isNotNull();
        assertThat(seenOnUntouchedChild.get().getBomGav()).isNotNull();
        assertThat(seenOnUntouchedChild.get().getBomGav().getArtifactId()).isEqualTo("spring-boot-dependencies");
        assertThat(seenParentBom.get()).isEqualTo("spring-boot-dependencies");
    }

    @Test
    void parentEditOfAnEarlierRunOverTheSameContextIsNotTaken() {
        ExecutionContext ctx = new InMemoryExecutionContext(Throwable::printStackTrace);
        MavenExecutionContextView.view(ctx).setAddCentralRepository(false);
        MavenExecutionContextView.view(ctx).setAddLocalRepository(false);
        List<SourceFile> poms = MavenParser.builder().build().parseInputs(List.of(
          Parser.Input.fromString(Paths.get("pom.xml"),
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <properties>
                      <lib.version>1.0</lib.version>
                  </properties>
                  <dependencyManagement>
                      <dependencies>
                          <dependency>
                              <groupId>com.mycompany.app</groupId>
                              <artifactId>lib</artifactId>
                              <version>${lib.version}</version>
                          </dependency>
                      </dependencies>
                  </dependencyManagement>
              </project>
              """),
          Parser.Input.fromString(Paths.get("child/pom.xml"),
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>child</artifactId>
                  <properties>
                      <touched>false</touched>
                  </properties>
              </project>
              """)), null, ctx).collect(toList());
        new ChangePropertyValue("lib.version", "2.0", null, null).run(new InMemoryLargeSourceSet(poms), ctx);

        // A second run over the sources as parsed, whose parent still manages lib at 1.0
        List<Result> results = new ChangePropertyValue("touched", "true", null, null)
          .run(new InMemoryLargeSourceSet(poms), ctx).getChangeset().getAllResults();

        assertThat(results).singleElement().satisfies(result -> assertThat(
          result.getAfter().getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
            .getPom().getDependencyManagement()).singleElement()
          .extracting(ResolvedManagedDependency::getVersion).isEqualTo("1.0"));
    }

    @Test
    void siblingModuleDependencyEditUpdatesDependentModuleGraph() {
        rewriteRun(
          spec -> spec.recipes(
            new UpgradeDependencyVersion("org.slf4j", "slf4j-api", "2.0.16", null, null, null),
            new ChangePropertyValue("moduleA.touched", "true", null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>module-b</module>
                      <module>module-a</module>
                  </modules>
              </project>
              """
          ),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>module-b</artifactId>
                  <dependencies>
                      <dependency>
                          <groupId>org.slf4j</groupId>
                          <artifactId>slf4j-api</artifactId>
                          <version>2.0.12</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>module-b</artifactId>
                  <dependencies>
                      <dependency>
                          <groupId>org.slf4j</groupId>
                          <artifactId>slf4j-api</artifactId>
                          <version>2.0.16</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.path("module-b/pom.xml")
          ),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>module-a</artifactId>
                  <properties>
                      <moduleA.touched>false</moduleA.touched>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.mycompany.app</groupId>
                          <artifactId>module-b</artifactId>
                          <version>1</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
                      <version>1</version>
                  </parent>
                  <artifactId>module-a</artifactId>
                  <properties>
                      <moduleA.touched>true</moduleA.touched>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.mycompany.app</groupId>
                          <artifactId>module-b</artifactId>
                          <version>1</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.path("module-a/pom.xml").afterRecipe(p -> {
                MavenResolutionResult mrr = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                assertThat(mrr.findDependencies("org.slf4j", "slf4j-api", Scope.Compile))
                  .singleElement()
                  .extracting(d -> d.getVersion())
                  .isEqualTo("2.0.16");
            })
          )
        );
    }

    @Test
    void activeProfileBomImportIsAttributed() {
        rewriteRun(
          spec -> spec.parser(MavenParser.builder().activeProfiles("boot")),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>app</artifactId>
                  <version>1</version>
                  <profiles>
                      <profile>
                          <id>boot</id>
                          <dependencyManagement>
                              <dependencies>
                                  <dependency>
                                      <groupId>org.springframework.boot</groupId>
                                      <artifactId>spring-boot-dependencies</artifactId>
                                      <version>3.5.16</version>
                                      <type>pom</type>
                                      <scope>import</scope>
                                  </dependency>
                              </dependencies>
                          </dependencyManagement>
                      </profile>
                  </profiles>
              </project>
              """,
            spec -> spec.afterRecipe(p -> {
                ResolvedManagedDependency jacksonCore = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
                  .getPom().getDependencyManagement().stream()
                  .filter(dm -> "jackson-core".equals(dm.getArtifactId()))
                  .findFirst().orElseThrow();
                assertThat(jacksonCore.getBomGav()).isNotNull();
                assertThat(jacksonCore.getBomGav().getArtifactId()).isEqualTo("spring-boot-dependencies");
                assertThat(jacksonCore.getRequestedBom()).isNotNull();
                assertThat(jacksonCore.getRequestedBom().getArtifactId()).isEqualTo("spring-boot-dependencies");
            })
          )
        );
    }

    @Test
    void removedPropertiesLeaveTheModel() {
        rewriteRun(
          // Moving the compiler plugin to <release> resolves the pom again, then each stale property is removed
          spec -> spec.recipe(new UseMavenCompilerPluginReleaseConfiguration(17)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <maven.compiler.source>1.8</maven.compiler.source>
                      <maven.compiler.target>1.8</maven.compiler.target>
                  </properties>
                  <build>
                      <plugins>
                          <plugin>
                              <groupId>org.apache.maven.plugins</groupId>
                              <artifactId>maven-compiler-plugin</artifactId>
                              <version>3.11.0</version>
                              <configuration>
                                  <source>${maven.compiler.source}</source>
                                  <target>${maven.compiler.target}</target>
                              </configuration>
                          </plugin>
                      </plugins>
                  </build>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <build>
                      <plugins>
                          <plugin>
                              <groupId>org.apache.maven.plugins</groupId>
                              <artifactId>maven-compiler-plugin</artifactId>
                              <version>3.11.0</version>
                              <configuration>
                                  <release>17</release>
                              </configuration>
                          </plugin>
                      </plugins>
                  </build>
              </project>
              """,
            spec -> spec.afterRecipe(p -> assertThat(p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow()
              .getPom().getProperties())
              .doesNotContainKeys("maven.compiler.source", "maven.compiler.target"))
          )
        );
    }

    @Test
    void indirectPropertyIsNotOverwrittenWhenAlreadyUpToDate() {
        rewriteRun(
          spec -> spec.recipe(new UpgradeDependencyVersion("com.google.guava", "guava", "31.1-jre", null, null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>parent</artifactId>
                  <version>1</version>
                  <packaging>pom</packaging>
                  <modules>
                      <module>child</module>
                  </modules>
                  <properties>
                      <base.guava.version>32.1.3-jre</base.guava.version>
                      <guava.version>${base.guava.version}</guava.version>
                  </properties>
              </project>
              """
          ),
          pomXml(
            """
              <project>
                  <parent>
                      <groupId>com.mycompany.app</groupId>
                      <artifactId>parent</artifactId>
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
              """,
            spec -> spec.path("child/pom.xml")
          )
        );
    }

    @Test
    void getResolvedDependencyStillMatchesRequestedByIdentityAfterEdit() {
        rewriteRun(
          spec -> spec.recipe(new ChangePropertyValue("unrelated", "after", null, null)),
          pomXml(
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <unrelated>before</unrelated>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>31.1-jre</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            """
              <project>
                  <groupId>com.mycompany.app</groupId>
                  <artifactId>my-app</artifactId>
                  <version>1</version>
                  <properties>
                      <unrelated>after</unrelated>
                  </properties>
                  <dependencies>
                      <dependency>
                          <groupId>com.google.guava</groupId>
                          <artifactId>guava</artifactId>
                          <version>31.1-jre</version>
                      </dependency>
                  </dependencies>
              </project>
              """,
            spec -> spec.afterRecipe(p -> {
                MavenResolutionResult mrr = p.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                assertThat(mrr.getPom().getRequestedDependencies())
                  .isNotEmpty()
                  .allSatisfy(dep -> assertThat(mrr.getResolvedDependency(dep)).isNotNull());
            })
          )
        );
    }
}
